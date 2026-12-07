use crate::{
    Result,
    output::Output,
    packets::{PendingPackets, Track},
};
use ndk_sys::*;
use std::{os::fd::AsRawFd, ptr};

pub(super) fn media(code: media_status_t, stage: &str) -> Result<()> {
    if code.0 == 0 {
        Ok(())
    } else {
        Err(format!("{stage} ({})", code.0))
    }
}
pub(super) struct Format(pub(super) *mut AMediaFormat);
impl Drop for Format {
    fn drop(&mut self) {
        unsafe {
            AMediaFormat_delete(self.0);
        }
    }
}
pub(super) struct Codec {
    pub(super) ptr: *mut AMediaCodec,
    started: bool,
}
impl Drop for Codec {
    fn drop(&mut self) {
        unsafe {
            if self.started {
                AMediaCodec_stop(self.ptr);
            }
            AMediaCodec_delete(self.ptr);
        }
    }
}
impl Codec {
    pub(super) fn aac(rate: u32) -> Result<Self> {
        unsafe {
            let ptr = AMediaCodec_createEncoderByType(c"audio/mp4a-latm".as_ptr());
            if ptr.is_null() {
                return Err("AAC encoder is unavailable".into());
            }
            let mut codec = Self {
                ptr,
                started: false,
            };
            let format = AMediaFormat_new();
            if format.is_null() {
                return Err("Create AAC format".into());
            }
            let format = Format(format);
            AMediaFormat_setString(format.0, c"mime".as_ptr(), c"audio/mp4a-latm".as_ptr());
            AMediaFormat_setInt32(format.0, c"sample-rate".as_ptr(), rate as i32);
            AMediaFormat_setInt32(format.0, c"channel-count".as_ptr(), 1);
            AMediaFormat_setInt32(format.0, c"bitrate".as_ptr(), 64000);
            AMediaFormat_setInt32(format.0, c"aac-profile".as_ptr(), 2);
            AMediaFormat_setInt32(format.0, c"max-input-size".as_ptr(), 8192);
            media(
                AMediaCodec_configure(
                    ptr,
                    format.0,
                    ptr::null_mut(),
                    ptr::null_mut(),
                    AMEDIACODEC_CONFIGURE_FLAG_ENCODE as u32,
                ),
                "Configure AAC encoder",
            )?;
            media(AMediaCodec_start(ptr), "Start AAC encoder")?;
            codec.started = true;
            Ok(codec)
        }
    }
}

pub(super) struct Muxer {
    ptr: *mut AMediaMuxer,
    started: bool,
    video: bool,
    tracks: [Option<usize>; 2],
    packets: [usize; 2],
    last_pts: [Option<i64>; 2],
    pending: PendingPackets,
}
impl Drop for Muxer {
    fn drop(&mut self) {
        unsafe {
            if self.started {
                AMediaMuxer_stop(self.ptr);
            }
            AMediaMuxer_delete(self.ptr);
        }
    }
}
impl Muxer {
    pub fn new(output: &Output, video: bool, rotation: Option<u32>) -> Result<Self> {
        unsafe {
            let ptr = AMediaMuxer_new(
                output.file.as_raw_fd(),
                OutputFormat::AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4,
            );
            if ptr.is_null() {
                return Err("Create MP4 container".into());
            }
            let muxer = Self {
                ptr,
                started: false,
                video,
                tracks: [None; 2],
                packets: [0; 2],
                last_pts: [None; 2],
                pending: PendingPackets::default(),
            };
            if let Some(rotation) = rotation {
                media(
                    AMediaMuxer_setOrientationHint(ptr, rotation as i32),
                    "Set recording orientation",
                )?;
            }
            Ok(muxer)
        }
    }
    fn format(&mut self, track: Track, format: &Format) -> Result<()> {
        unsafe {
            let index = track as usize;
            if self.started || self.tracks[index].is_some() {
                return Err("Encoder output format changed during recording".into());
            }
            let id = AMediaMuxer_addTrack(self.ptr, format.0);
            if id < 0 {
                return Err(format!("Add MP4 track ({id})"));
            }
            self.tracks[index] = Some(id as usize);
            if self.tracks[0].is_some() && (!self.video || self.tracks[1].is_some()) {
                media(AMediaMuxer_start(self.ptr), "Start MP4 container")?;
                self.started = true;
                while let Some(packet) = self.pending.pop() {
                    self.write(packet.track, packet.pts, packet.flags, &packet.data)?;
                }
            }
            Ok(())
        }
    }
    fn write(&mut self, track: Track, pts: i64, flags: u32, data: &[u8]) -> Result<()> {
        let index = track as usize;
        if pts < 0 || self.last_pts[index].is_some_and(|last| pts < last) {
            return Err("Encoder returned non-monotonic MP4 timestamps".into());
        }
        if !self.started {
            return self.pending.push(track, pts, flags, data);
        }
        let info = AMediaCodecBufferInfo {
            offset: 0,
            size: i32::try_from(data.len()).map_err(|_| "Encoded packet is too large")?,
            presentationTimeUs: pts,
            flags,
        };
        media(
            unsafe {
                AMediaMuxer_writeSampleData(
                    self.ptr,
                    self.tracks[index].ok_or("MP4 track is not configured")?,
                    data.as_ptr(),
                    &info,
                )
            },
            "Write MP4 sample",
        )?;
        self.last_pts[index] = Some(pts);
        self.packets[index] += 1;
        Ok(())
    }
    pub fn drain(
        &mut self,
        codec: &Codec,
        track: Track,
        mut timestamp: impl FnMut(i64, u32) -> Result<Option<i64>>,
    ) -> Result<bool> {
        unsafe {
            // Bound each pass so cancellation and microphone reads cannot be starved by an encoder.
            for _ in 0..128 {
                let mut info: AMediaCodecBufferInfo = std::mem::zeroed();
                let index = AMediaCodec_dequeueOutputBuffer(codec.ptr, &mut info, 0);
                if index == AMEDIACODEC_INFO_TRY_AGAIN_LATER as isize {
                    return Ok(false);
                }
                if index == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED as isize {
                    continue;
                }
                if index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED as isize {
                    let format = AMediaCodec_getOutputFormat(codec.ptr);
                    if format.is_null() {
                        return Err("Encoder output format is unavailable".into());
                    }
                    self.format(track, &Format(format))?;
                    continue;
                }
                if index < 0 {
                    return Err(format!("Read recording encoder ({index})"));
                }
                let result: Result<bool> = (|| {
                    if info.size < 0 || info.offset < 0 {
                        return Err("Invalid encoded buffer range".into());
                    }
                    if info.size > 0
                        && info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG as u32 == 0
                    {
                        let mut capacity = 0;
                        let buffer =
                            AMediaCodec_getOutputBuffer(codec.ptr, index as usize, &mut capacity);
                        let end = (info.offset as usize)
                            .checked_add(info.size as usize)
                            .ok_or("Encoder buffer size overflow")?;
                        if buffer.is_null()
                            || end > capacity
                            || info.size as usize > 8 * 1024 * 1024
                        {
                            return Err("Encoded buffer is truncated or too large".into());
                        }
                        if let Some(pts) = timestamp(info.presentationTimeUs, info.flags)? {
                            let data = std::slice::from_raw_parts(
                                buffer.add(info.offset as usize),
                                info.size as usize,
                            );
                            self.write(
                                track,
                                pts,
                                info.flags & !(AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM as u32),
                                data,
                            )?;
                        }
                    }
                    Ok(info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM as u32 != 0)
                })();
                let release = AMediaCodec_releaseOutputBuffer(codec.ptr, index as usize, false);
                let eos = result?;
                media(release, "Release recording output")?;
                if eos {
                    return Ok(true);
                }
            }
            Ok(false)
        }
    }
    pub fn finish(&mut self) -> Result<()> {
        if !self.started || self.packets[0] == 0 || self.video && self.packets[1] == 0 {
            return Err("No complete recording tracks were produced".into());
        }
        let code = unsafe { AMediaMuxer_stop(self.ptr) };
        self.started = false;
        media(code, "Finalize MP4 container")
    }
}

struct Surface(*mut ANativeWindow);
impl Drop for Surface {
    fn drop(&mut self) {
        unsafe {
            ANativeWindow_release(self.0);
        }
    }
}
pub(super) struct VideoEncoder {
    pub codec: Codec,
    surface: Surface,
}
impl VideoEncoder {
    pub fn new(width: i32, height: i32) -> Result<Self> {
        unsafe {
            let ptr = AMediaCodec_createEncoderByType(c"video/avc".as_ptr());
            if ptr.is_null() {
                return Err("H.264 encoder is unavailable".into());
            }
            let mut codec = Codec {
                ptr,
                started: false,
            };
            let format = AMediaFormat_new();
            if format.is_null() {
                return Err("Create H.264 format".into());
            }
            let format = Format(format);
            AMediaFormat_setString(format.0, c"mime".as_ptr(), c"video/avc".as_ptr());
            for (key, value) in [
                (c"width", width),
                (c"height", height),
                (c"bitrate", 2_000_000),
                (c"frame-rate", 30),
                (c"i-frame-interval", 1),
                (c"color-format", 0x7f000789),
                (c"profile", 1),
                (c"max-bframes", 0),
            ] {
                AMediaFormat_setInt32(format.0, key.as_ptr(), value);
            }
            media(
                AMediaCodec_configure(
                    ptr,
                    format.0,
                    ptr::null_mut(),
                    ptr::null_mut(),
                    AMEDIACODEC_CONFIGURE_FLAG_ENCODE as u32,
                ),
                "Configure H.264 encoder",
            )?;
            let mut surface = ptr::null_mut();
            media(
                AMediaCodec_createInputSurface(ptr, &mut surface),
                "Create H.264 camera surface",
            )?;
            if surface.is_null() {
                return Err("H.264 input surface is unavailable".into());
            }
            let surface = Surface(surface);
            media(AMediaCodec_start(ptr), "Start H.264 encoder")?;
            codec.started = true;
            Ok(Self { codec, surface })
        }
    }
    pub fn surface(&self) -> *mut ANativeWindow {
        self.surface.0
    }
    pub fn request_keyframe(&self) -> Result<()> {
        unsafe {
            let format = AMediaFormat_new();
            if format.is_null() {
                return Err("Create encoder parameters".into());
            }
            let format = Format(format);
            AMediaFormat_setInt32(format.0, c"request-sync".as_ptr(), 0);
            media(
                AMediaCodec_setParameters(self.codec.ptr, format.0),
                "Request recording keyframe",
            )
        }
    }
    pub fn finish_input(&self) -> Result<()> {
        media(
            unsafe { AMediaCodec_signalEndOfInputStream(self.codec.ptr) },
            "Finish H.264 input",
        )
    }
}

pub(super) fn monotonic_us() -> Result<i64> {
    unsafe {
        let mut time: timespec = std::mem::zeroed();
        if clock_gettime(1, &mut time) != 0 {
            return Err("Read recording clock".into());
        }
        time.tv_sec
            .checked_mul(1_000_000)
            .and_then(|v| v.checked_add(time.tv_nsec / 1000))
            .ok_or_else(|| "Recording clock overflow".into())
    }
}
