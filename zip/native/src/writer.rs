use crate::{CHUNK, Error, Limits, Result, portable_name};
use std::{
    collections::HashSet,
    io::{self, Write},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};
use zip::{
    CompressionMethod, ZipWriter,
    write::{SimpleFileOptions, StreamWriter},
};

#[derive(Clone, Copy, Debug)]
pub enum Compression {
    Stored,
    Deflated,
}

/// A forward-only ZIP64 writer. Output is valid only after `finish` succeeds.
/// Dropping or aborting never writes a central directory to the destination.
pub struct Writer<W: Write> {
    inner: Option<ZipWriter<StreamWriter<GuardedSink<W>>>>,
    blocked: Arc<AtomicBool>,
    discard: Arc<AtomicBool>,
    limits: Limits,
    names: HashSet<String>,
    name_bytes: usize,
    entry_bytes: Option<u64>,
    total_bytes: u64,
}
struct GuardedSink<W: Write> {
    inner: W,
    bytes: u64,
    limit: u64,
    blocked: Arc<AtomicBool>,
    discard: Arc<AtomicBool>,
}
impl<W: Write> GuardedSink<W> {
    fn alive(&self) -> io::Result<()> {
        if self.blocked.load(Ordering::Acquire) {
            Err(io::Error::other("ZIP output is unavailable"))
        } else {
            Ok(())
        }
    }
    fn write_checked(&mut self, data: &[u8]) -> io::Result<usize> {
        self.alive()?;
        let count = data.len().min(CHUNK);
        if count as u64 > self.limit - self.bytes {
            return Err(io::Error::other("ZIP output exceeds its byte limit"));
        }
        let written = self.inner.write(&data[..count])?;
        if written > count || (written == 0 && count != 0) {
            return Err(io::Error::other("Invalid ZIP output write count"));
        }
        self.bytes += written as u64;
        Ok(written)
    }
}
impl<W: Write> Write for GuardedSink<W> {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        // zip-rs finalizes on Drop. Consume its cleanup writes without touching the host.
        if self.discard.load(Ordering::Acquire) {
            return Ok(data.len());
        }
        let result = self.write_checked(data);
        if result.is_err() {
            self.blocked.store(true, Ordering::Release);
        }
        result
    }
    fn flush(&mut self) -> io::Result<()> {
        if self.discard.load(Ordering::Acquire) {
            return Ok(());
        }
        let result = self.alive().and_then(|_| self.inner.flush());
        if result.is_err() {
            self.blocked.store(true, Ordering::Release);
        }
        result
    }
}
impl<W: Write> Writer<W> {
    pub fn new(destination: W, limits: Limits) -> Self {
        let blocked = Arc::new(AtomicBool::new(false));
        let discard = Arc::new(AtomicBool::new(false));
        let sink = GuardedSink {
            inner: destination,
            bytes: 0,
            limit: limits.archive_bytes,
            blocked: Arc::clone(&blocked),
            discard: Arc::clone(&discard),
        };
        Self {
            inner: Some(ZipWriter::new_stream(sink)),
            blocked,
            discard,
            limits,
            names: HashSet::new(),
            name_bytes: 0,
            entry_bytes: None,
            total_bytes: 0,
        }
    }
    fn alive(&self) -> Result<()> {
        if self.inner.is_none() || self.blocked.load(Ordering::Acquire) {
            Err(Error::Closed)
        } else {
            Ok(())
        }
    }
    fn name(&mut self, name: &str, directory: bool) -> Result<String> {
        self.alive()?;
        let mut name = portable_name(name)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "Unsafe ZIP entry name"))?;
        if directory {
            name.push('/');
        }
        let retained = self
            .name_bytes
            .checked_add(name.len())
            .filter(|count| *count <= self.limits.retained_names_bytes);
        if name.len() > self.limits.name_bytes.min(u16::MAX as usize)
            || retained.is_none()
            || self.names.len() >= self.limits.entries
        {
            return Err(Error::Limit("ZIP entry metadata exceeds its limit"));
        }
        if self.names.contains(&name) {
            return Err(io::Error::new(io::ErrorKind::AlreadyExists, "Duplicate ZIP entry").into());
        }
        self.names
            .try_reserve(1)
            .map_err(|_| Error::Limit("Cannot reserve ZIP entry metadata"))?;
        self.name_bytes = retained.unwrap();
        self.names.insert(name.clone());
        Ok(name)
    }
    /// Validation errors leave the writer usable. Any error after output starts is terminal.
    pub fn start_file(&mut self, name: &str, compression: Compression) -> Result<()> {
        let name = self.name(name, false)?;
        let method = match compression {
            Compression::Stored => CompressionMethod::Stored,
            Compression::Deflated => CompressionMethod::Deflated,
        };
        let result = self.inner.as_mut().unwrap().start_file(
            name,
            SimpleFileOptions::default()
                .compression_method(method)
                .large_file(true),
        );
        if result.is_err() {
            self.blocked.store(true, Ordering::Release);
        }
        result?;
        self.entry_bytes = Some(0);
        Ok(())
    }
    pub fn add_directory(&mut self, name: &str) -> Result<()> {
        let name = self.name(name, true)?;
        let result = self.inner.as_mut().unwrap().add_directory(
            name,
            SimpleFileOptions::default().compression_method(CompressionMethod::Stored),
        );
        if result.is_err() {
            self.blocked.store(true, Ordering::Release);
        }
        result?;
        self.entry_bytes = None;
        Ok(())
    }
    pub fn bytes_written(&self) -> u64 {
        self.total_bytes
    }
    /// Cancels construction. The host owns deletion/rollback of any already-written prefix.
    pub fn abort(&mut self) {
        self.blocked.store(true, Ordering::Release);
        self.discard.store(true, Ordering::Release);
        self.inner.take();
    }
    /// Writes the final directory and flushes the destination. Never implicitly called on Drop.
    pub fn finish(mut self) -> Result<W> {
        self.alive()?;
        let mut sink = self.inner.take().unwrap().finish()?.into_inner();
        sink.flush()?;
        Ok(sink.inner)
    }
    fn write_checked(&mut self, data: &[u8]) -> io::Result<usize> {
        self.alive().map_err(io::Error::other)?;
        let entry = self
            .entry_bytes
            .ok_or_else(|| io::Error::other("No open ZIP file entry"))?;
        let count = data.len().min(CHUNK);
        if count as u64 > self.limits.entry_bytes - entry
            || count as u64 > self.limits.total_bytes - self.total_bytes
        {
            return Err(io::Error::other("ZIP content exceeds its byte limit"));
        }
        let written = self.inner.as_mut().unwrap().write(&data[..count])?;
        self.entry_bytes = Some(entry + written as u64);
        self.total_bytes += written as u64;
        Ok(written)
    }
}
impl<W: Write> Write for Writer<W> {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        let result = self.write_checked(data);
        if result.is_err() {
            self.blocked.store(true, Ordering::Release);
        }
        result
    }
    fn flush(&mut self) -> io::Result<()> {
        self.alive().map_err(io::Error::other)?;
        let result = self.inner.as_mut().unwrap().flush();
        if result.is_err() {
            self.blocked.store(true, Ordering::Release);
        }
        result
    }
}
impl<W: Write> Drop for Writer<W> {
    fn drop(&mut self) {
        self.abort();
    }
}
