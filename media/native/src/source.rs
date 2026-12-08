use crate::{ErrorKind, MediaError, Result};
use std::{
    io::{self, Read, Seek, SeekFrom},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
};
use symphonia::core::io::MediaSource;

/// Read a nonempty range: 1..destination.len(), or 0 at EOF. Serialized by the decoder.
pub trait ReadAt: Send + Sync {
    fn size(&self) -> u64;
    fn read_at(&mut self, position: u64, destination: &mut [u8]) -> io::Result<usize>;
}
#[derive(Clone, Default)]
pub struct Cancellation(Arc<AtomicBool>);
impl Cancellation {
    pub fn cancel(&self) {
        self.0.store(true, Ordering::Release);
    }
    pub fn is_cancelled(&self) -> bool {
        self.0.load(Ordering::Acquire)
    }
}
#[derive(Clone)]
pub(crate) struct Control(Arc<Mutex<State>>);
struct State {
    remaining: u64,
    packets: usize,
    failure: Option<ErrorKind>,
}
impl Control {
    pub fn new() -> Self {
        Self(Arc::new(Mutex::new(State {
            remaining: 0,
            packets: 0,
            failure: None,
        })))
    }
    pub fn begin(&self, limit: u64, packets: usize) {
        let mut s = self.0.lock().unwrap();
        s.remaining = limit;
        s.packets = packets;
        s.failure = None;
    }
    pub fn request(&self, count: usize, cancel: &Cancellation) -> io::Result<usize> {
        let mut s = self.0.lock().unwrap();
        let kind = if cancel.is_cancelled() {
            Some(ErrorKind::Cancelled)
        } else if count > 0 && s.remaining == 0 {
            Some(ErrorKind::Limit)
        } else {
            None
        };
        if let Some(kind) = kind {
            s.failure = Some(kind);
            return Err(io::Error::other(
                "Media operation cancelled or I/O limit reached",
            ));
        }
        Ok((count as u64).min(s.remaining) as usize)
    }
    pub fn consumed(&self, count: usize) {
        self.0.lock().unwrap().remaining -= count as u64;
    }
    pub fn packet(&self) -> Result<()> {
        let mut s = self.0.lock().unwrap();
        if s.packets == 0 {
            return Err(MediaError::new(
                ErrorKind::Limit,
                "Media operation packet limit reached",
            ));
        }
        s.packets -= 1;
        Ok(())
    }
    pub fn error(&self, error: symphonia::core::errors::Error) -> MediaError {
        use symphonia::core::errors::Error;
        let kind = self.0.lock().unwrap().failure.unwrap_or(match &error {
            Error::Unsupported(_) | Error::SeekError(_) => ErrorKind::Unsupported,
            Error::LimitError(_) => ErrorKind::Limit,
            Error::IoError(error) if error.kind() == io::ErrorKind::UnexpectedEof => {
                ErrorKind::Decode
            }
            Error::IoError(_) => ErrorKind::Io,
            Error::ResetRequired => ErrorKind::FormatChanged,
            _ => ErrorKind::Decode,
        });
        MediaError::new(kind, error.to_string())
    }
}
pub(crate) struct Source {
    inner: Box<dyn ReadAt>,
    size: u64,
    position: u64,
    control: Control,
    cancel: Cancellation,
}
impl Source {
    pub fn new(
        inner: Box<dyn ReadAt>,
        maximum: u64,
        control: Control,
        cancel: Cancellation,
    ) -> Result<Self> {
        let size = inner.size();
        if size > maximum {
            return Err(MediaError::new(
                ErrorKind::Limit,
                "Encoded media exceeds source limit",
            ));
        }
        Ok(Self {
            inner,
            size,
            position: 0,
            control,
            cancel,
        })
    }
}
impl Read for Source {
    fn read(&mut self, destination: &mut [u8]) -> io::Result<usize> {
        let count = (destination.len().min(65536) as u64).min(self.size - self.position) as usize;
        let count = self.control.request(count, &self.cancel)?;
        if count == 0 {
            return Ok(0);
        }
        let read = self
            .inner
            .read_at(self.position, &mut destination[..count])?;
        if read > count {
            return Err(io::Error::other("Media source returned invalid read count"));
        }
        if read == 0 {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "Media source ended before its declared size",
            ));
        }
        self.control.consumed(read);
        self.position += read as u64;
        Ok(read)
    }
}
impl Seek for Source {
    fn seek(&mut self, from: SeekFrom) -> io::Result<u64> {
        self.control.request(0, &self.cancel)?;
        let position = match from {
            SeekFrom::Start(n) => i128::from(n),
            SeekFrom::Current(n) => i128::from(self.position) + i128::from(n),
            SeekFrom::End(n) => i128::from(self.size) + i128::from(n),
        };
        if !(0..=i128::from(self.size)).contains(&position) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Media seek outside source",
            ));
        }
        self.position = position as u64;
        Ok(self.position)
    }
}
impl MediaSource for Source {
    fn is_seekable(&self) -> bool {
        true
    }
    fn byte_len(&self) -> Option<u64> {
        Some(self.size)
    }
}
