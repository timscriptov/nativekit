//! Internal synchronous decoding ABI. Call on an owned decoding worker, never a device callback.
use crate::{
    AudioDecoder, AudioRead, Cancellation, DecodeOptions, ErrorKind, MediaError, ReadAt, Result,
};
use std::{
    cell::RefCell,
    collections::HashMap,
    io,
    panic::{AssertUnwindSafe, catch_unwind},
    ptr,
    sync::{Arc, Mutex, OnceLock, TryLockError},
};
#[path = "video_ffi.rs"]
mod video;
pub use video::*;
#[path = "frame_ffi.rs"]
mod frames;
pub use frames::*;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct NkMediaSource {
    pub size: u64,
    pub context: usize,
    pub read_at: Option<unsafe extern "C" fn(usize, u64, *mut u8, u64) -> i64>,
}
#[repr(C)]
#[derive(Default, Debug)]
pub struct NkMediaRead {
    pub frames: u64,
    pub position_frames: u64,
    pub position_nanos: u64,
    pub end: u64,
}
struct CallbackSource(NkMediaSource);
impl ReadAt for CallbackSource {
    fn size(&self) -> u64 {
        self.0.size
    }
    fn read_at(&mut self, position: u64, destination: &mut [u8]) -> io::Result<usize> {
        let count = unsafe {
            self.0.read_at.unwrap()(
                self.0.context,
                position,
                destination.as_mut_ptr(),
                destination.len() as u64,
            )
        };
        if count < 0 || count as u64 > destination.len() as u64 {
            return Err(io::Error::other(
                "Media source callback failed or returned invalid count",
            ));
        }
        Ok(count as usize)
    }
}
struct Session {
    decoder: Mutex<Option<AudioDecoder>>,
    cancel: Cancellation,
    info: Vec<u8>,
}
struct Registry {
    next: u64,
    pending: usize,
    decoders: HashMap<u64, Arc<Session>>,
    videos: HashMap<u64, Arc<video::VideoSession>>,
    frames: HashMap<u64, Arc<frames::FrameSession>>,
}
static REGISTRY: OnceLock<Mutex<Registry>> = OnceLock::new();
thread_local! { static ERROR: RefCell<Vec<u8>> = const { RefCell::new(Vec::new()) }; }
fn registry() -> std::sync::MutexGuard<'static, Registry> {
    REGISTRY
        .get_or_init(|| {
            Mutex::new(Registry {
                next: 1,
                pending: 0,
                decoders: HashMap::new(),
                videos: HashMap::new(),
                frames: HashMap::new(),
            })
        })
        .lock()
        .unwrap_or_else(|e| e.into_inner())
}
fn lookup(id: u64) -> Result<Arc<Session>> {
    registry()
        .decoders
        .get(&id)
        .cloned()
        .ok_or_else(|| MediaError::new(ErrorKind::Closed, "Media decoder is closed"))
}
fn boundary(operation: impl FnOnce() -> Result<i64>) -> i64 {
    ERROR.with(|s| s.borrow_mut().clear());
    let result = catch_unwind(AssertUnwindSafe(operation)).unwrap_or_else(|_| {
        Err(MediaError::new(
            ErrorKind::Internal,
            "Media decoding panicked",
        ))
    });
    match result {
        Ok(value) => value,
        Err(mut error) => {
            if error.message.len() > 4096 {
                let mut n = 4096;
                while !error.message.is_char_boundary(n) {
                    n -= 1;
                }
                error.message.truncate(n);
            }
            ERROR.with(|s| *s.borrow_mut() = serde_json::to_vec(&error).unwrap_or_default());
            -1
        }
    }
}
fn access<T>(
    session: &Session,
    operation: impl FnOnce(&mut AudioDecoder) -> Result<T>,
) -> Result<T> {
    let mut guard = match session.decoder.try_lock() {
        Ok(guard) => guard,
        Err(TryLockError::WouldBlock) => {
            return Err(MediaError::new(
                ErrorKind::Busy,
                "Media decoder operation already active",
            ));
        }
        Err(TryLockError::Poisoned(_)) => {
            return Err(MediaError::new(ErrorKind::Internal, "Media decoder failed"));
        }
    };
    operation(
        guard
            .as_mut()
            .ok_or_else(|| MediaError::new(ErrorKind::Closed, "Media decoder is closed"))?,
    )
}
struct OpenSlot;
impl OpenSlot {
    fn acquire() -> Result<Self> {
        let mut r = registry();
        if r.pending + r.decoders.len() + r.videos.len() + r.frames.len() >= 64 {
            return Err(MediaError::new(ErrorKind::Limit, "Too many media decoders"));
        }
        r.pending += 1;
        Ok(Self)
    }
}
impl Drop for OpenSlot {
    fn drop(&mut self) {
        registry().pending -= 1;
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn nk_media_abi_version() -> u32 {
    1
}
/// Copy the calling thread's last error JSON; a null output/zero capacity queries its length.
/// # Safety
/// A non-null output points to capacity writable bytes. No NUL terminator is appended.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_error_copy_json(output: *mut u8, capacity: u64) -> i64 {
    ERROR.with(|s| {
        let data = s.borrow();
        if output.is_null() || capacity < data.len() as u64 {
            return data.len() as i64;
        }
        unsafe {
            ptr::copy_nonoverlapping(data.as_ptr(), output, data.len());
        }
        data.len() as i64
    })
}
/// # Safety
/// Pointers cover their descriptors/ranges. The callback never unwinds and stays valid through
/// decoder_destroy. It receives at most 64 KiB and returns 0 only at EOF, or -1 on failure.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_decoder_open(
    source: *const NkMediaSource,
    options: *const u8,
    length: u64,
    output: *mut u64,
) -> i64 {
    boundary(|| {
        if output.is_null() {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Missing decoder handle output",
            ));
        }
        unsafe {
            *output = 0;
        }
        if source.is_null() || length > 8192 || (length != 0 && options.is_null()) {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Invalid media open descriptor",
            ));
        }
        let source = unsafe { *source };
        if source.read_at.is_none() {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Missing media source callback",
            ));
        }
        let options: DecodeOptions = if length == 0 {
            DecodeOptions::default()
        } else {
            serde_json::from_slice(unsafe { std::slice::from_raw_parts(options, length as usize) })
                .map_err(|e| MediaError::new(ErrorKind::InvalidInput, e.to_string()))?
        };
        options.validate()?;
        let _slot = OpenSlot::acquire()?;
        let cancel = Cancellation::default();
        let decoder =
            AudioDecoder::open(Box::new(CallbackSource(source)), options, cancel.clone())?;
        let info = serde_json::to_vec(decoder.info())
            .map_err(|e| MediaError::new(ErrorKind::Internal, e.to_string()))?;
        let mut r = registry();
        let id = r.next;
        r.next = r
            .next
            .checked_add(1)
            .filter(|n| *n <= i64::MAX as u64)
            .ok_or_else(|| MediaError::new(ErrorKind::Limit, "Media handle space exhausted"))?;
        r.decoders.insert(
            id,
            Arc::new(Session {
                decoder: Mutex::new(Some(decoder)),
                cancel,
                info,
            }),
        );
        unsafe {
            *output = id;
        }
        Ok(0)
    })
}
/// # Safety
/// A non-null output covers capacity bytes. Returns JSON byte length; query first, then copy.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_decoder_info_json(
    id: u64,
    output: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| {
        let session = lookup(id)?;
        if !output.is_null() && capacity >= session.info.len() as u64 {
            unsafe {
                ptr::copy_nonoverlapping(session.info.as_ptr(), output, session.info.len());
            }
        }
        Ok(session.info.len() as i64)
    })
}
/// # Safety
/// Output covers sample_capacity writable f32 values, or null for zero. Read descriptor is
/// writable. Operations on one decoder are serialized by its owner; concurrent calls fail Busy.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_decoder_read(
    id: u64,
    output: *mut f32,
    sample_capacity: u64,
    read: *mut NkMediaRead,
) -> i64 {
    boundary(|| {
        if read.is_null() {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Missing media read descriptor",
            ));
        }
        unsafe {
            *read = NkMediaRead::default();
        }
        if sample_capacity > 65536 * 8 || (sample_capacity != 0 && output.is_null()) {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Invalid PCM output range",
            ));
        }
        let session = lookup(id)?;
        let destination = if sample_capacity == 0 {
            &mut []
        } else {
            unsafe { std::slice::from_raw_parts_mut(output, sample_capacity as usize) }
        };
        let AudioRead {
            frames,
            position_frames,
            position_nanos,
            end,
        } = access(&session, |d| d.read(destination))?;
        unsafe {
            *read = NkMediaRead {
                frames: frames as u64,
                position_frames,
                position_nanos,
                end: end as u64,
            };
        }
        Ok(0)
    })
}
/// # Safety
/// Actual points to a writable u64. Seek discards pending decoded PCM and codec state.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_decoder_seek(id: u64, frame: u64, actual: *mut u64) -> i64 {
    boundary(|| {
        if actual.is_null() {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Missing seek output",
            ));
        }
        let session = lookup(id)?;
        let position = access(&session, |d| d.seek(frame))?;
        unsafe {
            *actual = position;
        }
        Ok(0)
    })
}
/// Cooperative cancellation is independent of the decoder lock. It does not abort a blocked
/// host callback; that callback must honor its own owning coroutine/request cancellation.
#[unsafe(no_mangle)]
pub extern "C" fn nk_media_decoder_stop(id: u64) -> i64 {
    boundary(|| {
        lookup(id)?.cancel.cancel();
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_media_decoder_destroy(id: u64) -> i64 {
    boundary(|| {
        let session = lookup(id)?;
        let mut guard = match session.decoder.try_lock() {
            Ok(guard) => guard,
            Err(TryLockError::Poisoned(error)) => error.into_inner(),
            Err(TryLockError::WouldBlock) => {
                return Err(MediaError::new(
                    ErrorKind::Busy,
                    "Media decoder is still active",
                ));
            }
        };
        if guard.is_none() {
            return Err(MediaError::new(
                ErrorKind::Closed,
                "Media decoder is closed",
            ));
        }
        registry().decoders.remove(&id);
        guard.take();
        Ok(0)
    })
}
