//! Encoded-video transport used internally by the supplied decoding backends.
use super::*;
use crate::{VideoDemuxer, VideoOptions};
#[repr(C)]
#[derive(Default)]
pub struct NkMediaVideoPacket {
    pub bytes: u64,
    pub pts_nanos: i64,
    pub dts_nanos: i64,
    pub duration_nanos: u64,
    pub key: u64,
    pub end: u64,
}
pub(super) struct VideoSession {
    decoder: Mutex<Option<VideoDemuxer>>,
    cancel: Cancellation,
    info: Vec<u8>,
    maximum_packet_bytes: usize,
}
fn video(id: u64) -> Result<Arc<VideoSession>> {
    registry()
        .videos
        .get(&id)
        .cloned()
        .ok_or_else(|| MediaError::new(ErrorKind::Closed, "Video decoder is closed"))
}
fn access_video<T>(
    session: &VideoSession,
    operation: impl FnOnce(&mut VideoDemuxer) -> Result<T>,
) -> Result<T> {
    let mut guard = session.decoder.try_lock().map_err(|error| match error {
        TryLockError::WouldBlock => MediaError::new(ErrorKind::Busy, "Video decoder is active"),
        _ => MediaError::new(ErrorKind::Internal, "Video decoder failed"),
    })?;
    operation(
        guard
            .as_mut()
            .ok_or_else(|| MediaError::new(ErrorKind::Closed, "Video decoder is closed"))?,
    )
}
/// # Safety
/// Same callback ownership and pointer requirements as nk_media_decoder_open.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_video_open(
    source: *const NkMediaSource,
    options: *const u8,
    length: u64,
    output: *mut u64,
) -> i64 {
    boundary(|| {
        if output.is_null() {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Missing video handle output",
            ));
        }
        unsafe {
            *output = 0;
        }
        if source.is_null() || length > 8192 || (length != 0 && options.is_null()) {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Invalid video open descriptor",
            ));
        }
        let source = unsafe { *source };
        if source.read_at.is_none() {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Missing video source callback",
            ));
        }
        let options: VideoOptions = if length == 0 {
            VideoOptions::default()
        } else {
            serde_json::from_slice(unsafe { std::slice::from_raw_parts(options, length as usize) })
                .map_err(|e| MediaError::new(ErrorKind::InvalidInput, e.to_string()))?
        };
        options.validate()?;
        let _slot = OpenSlot::acquire()?;
        let cancel = Cancellation::default();
        let decoder =
            VideoDemuxer::open(Box::new(CallbackSource(source)), options, cancel.clone())?;
        let maximum_packet_bytes = decoder.info().maximum_packet_bytes;
        let info = serde_json::to_vec(decoder.info())
            .map_err(|e| MediaError::new(ErrorKind::Internal, e.to_string()))?;
        let mut r = registry();
        let id = r.next;
        r.next = id
            .checked_add(1)
            .filter(|n| *n <= i64::MAX as u64)
            .ok_or_else(|| MediaError::new(ErrorKind::Limit, "Media handle space exhausted"))?;
        r.videos.insert(
            id,
            Arc::new(VideoSession {
                decoder: Mutex::new(Some(decoder)),
                cancel,
                info,
                maximum_packet_bytes,
            }),
        );
        unsafe {
            *output = id;
        }
        Ok(0)
    })
}
/// # Safety
/// Output covers capacity writable bytes. Null/short output queries the required JSON length.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_video_info_json(id: u64, output: *mut u8, capacity: u64) -> i64 {
    boundary(|| {
        let session = video(id)?;
        if !output.is_null() && capacity >= session.info.len() as u64 {
            unsafe {
                ptr::copy_nonoverlapping(session.info.as_ptr(), output, session.info.len());
            }
        }
        Ok(session.info.len() as i64)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_media_video_begin(id: u64) -> i64 {
    boundary(|| {
        access_video(video(id)?.as_ref(), |decoder| {
            decoder.begin_operation()?;
            Ok(0)
        })
    })
}
/// # Safety
/// Output covers capacity bytes; read covers one writable descriptor. Capacity must
/// cover maximum_packet_bytes from info, so a short destination never consumes a packet.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_video_read(
    id: u64,
    output: *mut u8,
    capacity: u64,
    read: *mut NkMediaVideoPacket,
) -> i64 {
    boundary(|| {
        if read.is_null() {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Missing video read descriptor",
            ));
        }
        unsafe {
            *read = NkMediaVideoPacket::default();
        }
        let session = video(id)?;
        if output.is_null()
            || capacity < session.maximum_packet_bytes as u64
            || capacity > 16 * 1024 * 1024
        {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Invalid video packet destination",
            ));
        }
        let packet = access_video(&session, |d| d.next_packet())?;
        if let Some(packet) = packet {
            unsafe {
                ptr::copy_nonoverlapping(packet.data.as_ptr(), output, packet.data.len());
                *read = NkMediaVideoPacket {
                    bytes: packet.data.len() as u64,
                    pts_nanos: packet.pts_nanos,
                    dts_nanos: packet.dts_nanos,
                    duration_nanos: packet.duration_nanos,
                    key: packet.key as u64,
                    end: 0,
                };
            }
        } else {
            unsafe {
                (*read).end = 1;
            }
        }
        Ok(0)
    })
}
/// # Safety
/// Actual points to a writable signed timestamp in nanoseconds.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_video_seek(id: u64, nanos: i64, actual: *mut i64) -> i64 {
    boundary(|| {
        if actual.is_null() {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Missing video seek output",
            ));
        }
        let position = access_video(video(id)?.as_ref(), |d| d.seek(nanos))?;
        unsafe {
            *actual = position;
        }
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_media_video_stop(id: u64) -> i64 {
    boundary(|| {
        video(id)?.cancel.cancel();
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_media_video_destroy(id: u64) -> i64 {
    boundary(|| {
        let session = video(id)?;
        let mut guard = match session.decoder.try_lock() {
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
        registry().videos.remove(&id);
        guard.take();
        Ok(0)
    })
}
