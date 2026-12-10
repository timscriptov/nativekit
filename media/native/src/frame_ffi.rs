//! Complete native RGBA frames. Encoded transport remains separate for WebCodecs.
use super::*;
use crate::{VideoFrameDecoder, VideoFrameOptions};
#[repr(C)]
#[derive(Default)]
pub struct NkMediaVideoFrameRead {
    pub bytes: u64,
    pub timestamp_nanos: i64,
    pub duration_nanos: u64,
    pub end: u64,
}
pub(super) struct FrameSession {
    decoder: Mutex<Option<VideoFrameDecoder>>,
    cancel: Cancellation,
    info: Vec<u8>,
    frame_bytes: usize,
}
fn session(id: u64) -> Result<Arc<FrameSession>> {
    registry()
        .frames
        .get(&id)
        .cloned()
        .ok_or_else(|| MediaError::new(ErrorKind::Closed, "Video frame decoder is closed"))
}
fn access_frame<T>(
    s: &FrameSession,
    f: impl FnOnce(&mut VideoFrameDecoder) -> Result<T>,
) -> Result<T> {
    let mut guard = s.decoder.try_lock().map_err(|e| match e {
        TryLockError::WouldBlock => MediaError::new(ErrorKind::Busy, "Video decoder is active"),
        _ => MediaError::new(ErrorKind::Internal, "Video decoder failed"),
    })?;
    f(guard
        .as_mut()
        .ok_or_else(|| MediaError::new(ErrorKind::Closed, "Video decoder is closed"))?)
}
/// # Safety
/// The descriptor and output are valid for this call. The source callback/context
/// remain valid until destroy; callbacks are serialized on the calling thread.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_frame_decoder_open(
    source: *const NkMediaSource,
    options: *const u8,
    length: u64,
    output: *mut u64,
) -> i64 {
    boundary(|| {
        if output.is_null() {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Missing frame decoder output",
            ));
        }
        unsafe {
            *output = 0;
        }
        if source.is_null() || length > 8192 || (length != 0 && options.is_null()) {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Invalid frame decoder descriptor",
            ));
        }
        let source = unsafe { *source };
        if source.read_at.is_none() {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Missing frame source callback",
            ));
        }
        let options: VideoFrameOptions = if length == 0 {
            VideoFrameOptions::default()
        } else {
            serde_json::from_slice(unsafe { std::slice::from_raw_parts(options, length as usize) })
                .map_err(|e| MediaError::new(ErrorKind::InvalidInput, e.to_string()))?
        };
        options.validate()?;
        let _slot = OpenSlot::acquire()?;
        let cancel = Cancellation::default();
        let decoder =
            VideoFrameDecoder::open(Box::new(CallbackSource(source)), options, cancel.clone())?;
        let frame_bytes =
            decoder.info().video.width as usize * decoder.info().video.height as usize * 4;
        let info = serde_json::to_vec(decoder.info())
            .map_err(|e| MediaError::new(ErrorKind::Internal, e.to_string()))?;
        let mut r = registry();
        let id = r.next;
        r.next = id
            .checked_add(1)
            .filter(|n| *n <= i64::MAX as u64)
            .ok_or_else(|| MediaError::new(ErrorKind::Limit, "Media handle space exhausted"))?;
        r.frames.insert(
            id,
            Arc::new(FrameSession {
                decoder: Mutex::new(Some(decoder)),
                cancel,
                info,
                frame_bytes,
            }),
        );
        unsafe {
            *output = id;
        }
        Ok(0)
    })
}
/// # Safety
/// Output covers capacity writable bytes; null/short output queries the required length.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_frame_decoder_info_json(
    id: u64,
    output: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| {
        let s = session(id)?;
        if !output.is_null() && capacity >= s.info.len() as u64 {
            unsafe {
                ptr::copy_nonoverlapping(s.info.as_ptr(), output, s.info.len());
            }
        }
        Ok(s.info.len() as i64)
    })
}
/// # Safety
/// Output covers capacity bytes and read is writable. Short output is rejected
/// before consuming a frame. A successful read copies one complete packed RGBA8 frame.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_frame_decoder_read(
    id: u64,
    output: *mut u8,
    capacity: u64,
    read: *mut NkMediaVideoFrameRead,
) -> i64 {
    boundary(|| {
        if read.is_null() {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Missing frame read output",
            ));
        }
        unsafe {
            *read = NkMediaVideoFrameRead::default();
        }
        let s = session(id)?;
        if output.is_null() || capacity < s.frame_bytes as u64 {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Video frame destination is too short",
            ));
        }
        match access_frame(&s, |d| d.read())? {
            Some(frame) => {
                if frame.rgba.len() != s.frame_bytes {
                    return Err(MediaError::new(
                        ErrorKind::Internal,
                        "Invalid video frame size",
                    ));
                }
                unsafe {
                    ptr::copy_nonoverlapping(frame.rgba.as_ptr(), output, s.frame_bytes);
                    *read = NkMediaVideoFrameRead {
                        bytes: s.frame_bytes as u64,
                        timestamp_nanos: frame.timestamp_nanos,
                        duration_nanos: frame.duration_nanos,
                        end: 0,
                    };
                }
            }
            None => unsafe {
                (*read).end = 1;
            },
        }
        Ok(0)
    })
}
/// # Safety
/// Actual points to a writable signed timestamp in nanoseconds.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_frame_decoder_seek(id: u64, nanos: i64, actual: *mut i64) -> i64 {
    boundary(|| {
        if actual.is_null() {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Missing video seek output",
            ));
        }
        let value = access_frame(session(id)?.as_ref(), |d| d.seek(nanos))?;
        unsafe {
            *actual = value;
        }
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_media_frame_decoder_stop(id: u64) -> i64 {
    boundary(|| {
        session(id)?.cancel.cancel();
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_media_frame_decoder_destroy(id: u64) -> i64 {
    boundary(|| {
        let s = session(id)?;
        let mut guard = match s.decoder.try_lock() {
            Ok(v) => v,
            Err(TryLockError::Poisoned(e)) => e.into_inner(),
            Err(_) => return Err(MediaError::new(ErrorKind::Busy, "Video decoder is active")),
        };
        if guard.is_none() {
            return Err(MediaError::new(
                ErrorKind::Closed,
                "Video decoder is closed",
            ));
        }
        registry().frames.remove(&id);
        guard.take();
        Ok(0)
    })
}
