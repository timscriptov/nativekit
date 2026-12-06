//! Bounded ZIP metadata and owned streaming entry readers. File/camera/network policy belongs to hosts.
use crc32fast::Hasher;
use flate2::read::DeflateDecoder;
use std::{
    fmt,
    io::{self, Read, Seek, SeekFrom, Take},
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
};
use zip::{CompressionMethod, read::Config, unstable::read::ZipIterable};

mod writer;
pub use writer::{Compression, Writer};
mod abi;
pub use abi::*;

#[cfg(target_arch = "wasm32")]
mod wasm;

const CHUNK: usize = 64 * 1024;
pub type Result<T> = std::result::Result<T, Error>;
#[derive(Debug)]
pub enum Error {
    Io(io::Error),
    Format(zip::result::ZipError),
    Limit(&'static str),
    Unsupported(&'static str),
    Closed,
}
impl fmt::Display for Error {
    fn fmt(&self, out: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Io(e) => e.fmt(out),
            Self::Format(e) => e.fmt(out),
            Self::Limit(e) | Self::Unsupported(e) => out.write_str(e),
            Self::Closed => out.write_str("ZIP archive is closed"),
        }
    }
}
impl std::error::Error for Error {}
impl From<io::Error> for Error {
    fn from(value: io::Error) -> Self {
        Self::Io(value)
    }
}
impl From<zip::result::ZipError> for Error {
    fn from(value: zip::result::ZipError) -> Self {
        Self::Format(value)
    }
}

/// A stable input snapshot. Reads may be partial, but zero before the declared end is an error.
/// The Native/Wasm host supplies files or worker-owned Blob ranges without a whole-archive copy.
pub trait ReadAt: Send + Sync {
    fn len(&self) -> io::Result<u64>;
    fn read_at(&self, offset: u64, destination: &mut [u8]) -> io::Result<usize>;
}
#[derive(Clone, Copy, Debug)]
pub struct Limits {
    pub entries: usize,
    pub name_bytes: usize,
    pub retained_names_bytes: usize,
    pub metadata_read_bytes: u64,
    pub archive_bytes: u64,
    pub entry_bytes: u64,
    pub total_bytes: u64,
}
impl Default for Limits {
    fn default() -> Self {
        Self {
            entries: 10_000,
            name_bytes: 4096,
            retained_names_bytes: 4 * 1024 * 1024,
            metadata_read_bytes: 64 * 1024 * 1024,
            archive_bytes: 16 * 1024 * 1024 * 1024,
            entry_bytes: 4 * 1024 * 1024 * 1024,
            total_bytes: 8 * 1024 * 1024 * 1024,
        }
    }
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum EntryKind {
    File,
    Directory,
    Symlink,
}
#[derive(Clone, Debug)]
pub struct Entry {
    pub name: String,
    /// Portable lexical name only. An extracting filesystem must also enforce its root and symlink policy.
    pub safe_name: Option<String>,
    pub kind: EntryKind,
    pub size: u64,
    pub compressed_size: u64,
    pub crc32: u32,
    pub encrypted: bool,
    pub compression: CompressionMethod,
    data_start: u64,
}

struct Cursor<S: ReadAt> {
    source: Arc<S>,
    length: u64,
    position: u64,
    budget: Option<Arc<AtomicU64>>,
}
impl<S: ReadAt> Clone for Cursor<S> {
    fn clone(&self) -> Self {
        Self {
            source: Arc::clone(&self.source),
            length: self.length,
            position: self.position,
            budget: self.budget.clone(),
        }
    }
}
impl<S: ReadAt> Read for Cursor<S> {
    fn read(&mut self, output: &mut [u8]) -> io::Result<usize> {
        if output.is_empty() || self.position >= self.length {
            return Ok(0);
        }
        let count = output
            .len()
            .min(CHUNK)
            .min((self.length - self.position).min(usize::MAX as u64) as usize);
        if let Some(budget) = &self.budget {
            budget
                .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |left| {
                    left.checked_sub(count as u64)
                })
                .map_err(|_| io::Error::other("ZIP metadata read budget exceeded"))?;
        }
        let read = self.source.read_at(self.position, &mut output[..count])?;
        if read == 0 {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "ZIP source was truncated",
            ));
        }
        if read > count {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "ZIP source returned too many bytes",
            ));
        }
        if let Some(budget) = &self.budget {
            budget.fetch_add((count - read) as u64, Ordering::Relaxed);
        }
        self.position += read as u64;
        Ok(read)
    }
}
impl<S: ReadAt> Seek for Cursor<S> {
    fn seek(&mut self, position: SeekFrom) -> io::Result<u64> {
        self.position = match position {
            SeekFrom::Start(value) => Some(value),
            SeekFrom::Current(value) => self.position.checked_add_signed(value),
            SeekFrom::End(value) => self.length.checked_add_signed(value),
        }
        .filter(|value| *value <= i64::MAX as u64)
        .ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::InvalidInput,
                "ZIP seek exceeds signed file range",
            )
        })?;
        Ok(self.position)
    }
}

pub struct Archive<S: ReadAt> {
    source: Arc<S>,
    length: u64,
    entries: Vec<Entry>,
    closed: Arc<AtomicBool>,
}
impl<S: ReadAt> Archive<S> {
    pub fn open(source: Arc<S>, limits: Limits) -> Result<Self> {
        let length = source.len()?;
        if length > limits.archive_bytes || length > i64::MAX as u64 {
            return Err(Error::Limit("ZIP input exceeds its byte limit"));
        }
        let cursor = Cursor {
            source: Arc::clone(&source),
            length,
            position: 0,
            budget: Some(Arc::new(AtomicU64::new(limits.metadata_read_bytes))),
        };
        // The iterable parser avoids allocating an index from an untrusted EOCD entry count.
        let mut archive = ZipIterable::try_new(cursor.clone(), Config::default())?
            .enforce_header_consistency(true);
        if archive.len() > limits.entries {
            return Err(Error::Limit("ZIP contains too many entries"));
        }
        let mut entries = Vec::new();
        entries
            .try_reserve_exact(archive.len())
            .map_err(|_| Error::Limit("Cannot reserve ZIP metadata"))?;
        let mut total = 0u64;
        let mut names = 0usize;
        for value in archive.files()? {
            let file = value?;
            if file.name_raw().len() > limits.name_bytes {
                return Err(Error::Limit("ZIP entry name is too long"));
            }
            let name = file.name()?;
            if name.len() > limits.name_bytes {
                return Err(Error::Limit("Decoded ZIP entry name is too long"));
            }
            names = names
                .checked_add(name.len())
                .filter(|value| *value <= limits.retained_names_bytes)
                .ok_or(Error::Limit("ZIP entry names exceed the metadata limit"))?;
            total = total
                .checked_add(file.size())
                .filter(|value| *value <= limits.total_bytes)
                .ok_or(Error::Limit("ZIP contents exceed the total byte limit"))?;
            if file.size() > limits.entry_bytes {
                return Err(Error::Limit("ZIP entry exceeds its byte limit"));
            }
            let mut local = cursor.clone();
            local.seek(SeekFrom::Start(file.header_start()))?;
            let mut header = [0; 30];
            local.read_exact(&mut header)?;
            if header[..4] != [0x50, 0x4b, 0x03, 0x04] {
                return Err(
                    io::Error::new(io::ErrorKind::InvalidData, "Invalid local ZIP header").into(),
                );
            }
            let filename = u16::from_le_bytes([header[26], header[27]]) as u64;
            let extra = u16::from_le_bytes([header[28], header[29]]) as u64;
            let data_start = file
                .header_start()
                .checked_add(30 + filename + extra)
                .ok_or(Error::Limit("ZIP entry offset overflow"))?;
            if data_start
                .checked_add(file.compressed_size())
                .is_none_or(|end| end > length)
            {
                return Err(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    "ZIP entry extends past the input",
                )
                .into());
            }
            let safe_name = portable_name(&name);
            // Count the second retained spelling too; UI display and extraction names are independent.
            if let Some(safe) = &safe_name {
                names = names
                    .checked_add(safe.len())
                    .filter(|value| *value <= limits.retained_names_bytes)
                    .ok_or(Error::Limit("ZIP entry names exceed the metadata limit"))?;
            }
            entries.push(Entry {
                name: name.into_owned(),
                safe_name,
                kind: if file.is_symlink() {
                    EntryKind::Symlink
                } else if file.is_dir() {
                    EntryKind::Directory
                } else {
                    EntryKind::File
                },
                size: file.size(),
                compressed_size: file.compressed_size(),
                crc32: file.crc32(),
                encrypted: file.encrypted(),
                compression: file.compression(),
                data_start,
            });
        }
        Ok(Self {
            source,
            length,
            entries,
            closed: Arc::new(AtomicBool::new(false)),
        })
    }
    pub fn entries(&self) -> Result<&[Entry]> {
        self.alive()?;
        Ok(&self.entries)
    }
    pub fn open_entry(&self, index: usize) -> Result<EntryReader<S>> {
        self.alive()?;
        let entry = self
            .entries
            .get(index)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "Unknown ZIP entry"))?;
        if entry.encrypted {
            return Err(Error::Unsupported(
                "Encrypted ZIP entries are not supported",
            ));
        }
        let cursor = Cursor {
            source: Arc::clone(&self.source),
            length: self.length,
            position: entry.data_start,
            budget: None,
        };
        let take = cursor.take(entry.compressed_size);
        let body = match entry.compression {
            CompressionMethod::Stored => Body::Stored(take),
            CompressionMethod::Deflated => Body::Deflated(DeflateDecoder::new(take)),
            _ => {
                return Err(Error::Unsupported(
                    "ZIP compression method is not supported",
                ));
            }
        };
        Ok(EntryReader {
            body,
            hash: Hasher::new(),
            expected: entry.clone(),
            count: 0,
            verified: false,
            failed: false,
            closed: Arc::clone(&self.closed),
        })
    }
    fn alive(&self) -> Result<()> {
        if self.closed.load(Ordering::Acquire) {
            Err(Error::Closed)
        } else {
            Ok(())
        }
    }
    pub fn close(&self) {
        self.closed.store(true, Ordering::Release);
    }
}
impl<S: ReadAt> Drop for Archive<S> {
    fn drop(&mut self) {
        self.close();
    }
}

enum Body<S: ReadAt> {
    Stored(Take<Cursor<S>>),
    Deflated(DeflateDecoder<Take<Cursor<S>>>),
}
impl<S: ReadAt> Body<S> {
    fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
        match self {
            Self::Stored(value) => value.read(bytes),
            Self::Deflated(value) => value.read(bytes),
        }
    }
    fn consumed(&self, total: u64) -> u64 {
        match self {
            Self::Stored(value) => total - value.limit(),
            Self::Deflated(value) => value.total_in(),
        }
    }
}
pub struct EntryReader<S: ReadAt> {
    body: Body<S>,
    hash: Hasher,
    expected: Entry,
    count: u64,
    verified: bool,
    failed: bool,
    closed: Arc<AtomicBool>,
}
impl<S: ReadAt> EntryReader<S> {
    /// Integrity is established only after EOF. Dropping a partial reader never implies validation.
    pub fn verified(&self) -> bool {
        self.verified
    }
    pub fn bytes_read(&self) -> u64 {
        self.count
    }
    fn read_checked(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
        if self.failed || self.closed.load(Ordering::Acquire) {
            return Err(io::Error::other("ZIP entry reader is unavailable"));
        }
        if bytes.is_empty() || self.verified {
            return Ok(0);
        }
        let left = self.expected.size - self.count;
        let limit = bytes
            .len()
            .min(CHUNK)
            .min(left.saturating_add(1).min(usize::MAX as u64) as usize);
        let count = self.body.read(&mut bytes[..limit])?;
        if count as u64 > left {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "ZIP entry exceeds its declared size",
            ));
        }
        if count == 0 {
            if self.count != self.expected.size
                || self.hash.clone().finalize() != self.expected.crc32
                || self.body.consumed(self.expected.compressed_size)
                    != self.expected.compressed_size
            {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "ZIP entry length or CRC does not match",
                ));
            }
            self.verified = true;
        } else {
            self.hash.update(&bytes[..count]);
            self.count += count as u64;
        }
        Ok(count)
    }
}
impl<S: ReadAt> Read for EntryReader<S> {
    fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
        let result = self.read_checked(bytes);
        if result.is_err() {
            self.failed = true;
        }
        result
    }
}

/// Conservative portable lexical path. This does not resolve an existing filesystem's symlinks.
pub fn portable_name(name: &str) -> Option<String> {
    if name.is_empty() || name.starts_with(['/', '\\']) || name.contains('\0') {
        return None;
    }
    let mut parts = Vec::new();
    for part in name.split(['/', '\\']) {
        if part.is_empty() || part == "." {
            continue;
        }
        if part == ".."
            || part.ends_with(['.', ' '])
            || part.chars().any(|c| c < ' ' || "<>:\"|?*".contains(c))
        {
            return None;
        }
        let base = part.split('.').next()?.to_ascii_uppercase();
        if matches!(base.as_str(), "CON" | "PRN" | "AUX" | "NUL")
            || ["COM", "LPT"].iter().any(|prefix| {
                base.strip_prefix(prefix).is_some_and(|suffix| {
                    suffix.chars().count() == 1
                        && suffix
                            .chars()
                            .all(|c| ('1'..='9').contains(&c) || "¹²³".contains(c))
                })
            })
        {
            return None;
        }
        parts.push(part);
    }
    if parts.is_empty() {
        None
    } else {
        Some(parts.join("/"))
    }
}
