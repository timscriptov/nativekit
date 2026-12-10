//! Android API24+ MediaCodec + ordered ImageReader, no Java/JVM decoder adapter.
use crate::video_avc::AvcConfig;
use crate::video_decoder::{HardwarePreference, VideoBackend, VideoFrame, VideoFrameOptions};
use crate::video_pixels::{Converter, Plane, Profile};
use crate::{ErrorKind, MediaError, Result, VideoInfo, VideoPacket};
use ndk_sys::*;
use std::{collections::VecDeque, ptr, time::Duration};

fn status(code: media_status_t, stage: &str) -> Result<()> {
    if code.0 == 0 {
        Ok(())
    } else {
        Err(MediaError::new(
            ErrorKind::Decode,
            format!("{stage} ({})", code.0),
        ))
    }
}
struct Format(*mut AMediaFormat);
impl Format {
    fn int(&self, name: &std::ffi::CStr) -> Option<i32> {
        let mut n = 0;
        if unsafe { AMediaFormat_getInt32(self.0, name.as_ptr(), &mut n) } {
            Some(n)
        } else {
            None
        }
    }
}
impl Drop for Format {
    fn drop(&mut self) {
        unsafe {
            AMediaFormat_delete(self.0);
        }
    }
}
struct Image(*mut AImage);
impl Drop for Image {
    fn drop(&mut self) {
        unsafe {
            AImage_delete(self.0);
        }
    }
}
#[derive(Clone, Copy)]
struct Stamp {
    micros: i64,
    duration: u64,
}
pub(crate) struct AndroidVideo {
    codec: *mut AMediaCodec,
    reader: *mut AImageReader,
    started: bool,
    software: Option<bool>,
    width: u32,
    height: u32,
    maximum_packet: usize,
    maximum_frames: usize,
    input_slot: Option<usize>,
    input_ended: bool,
    output_ended: bool,
    shift: Option<i128>,
    maximum_pts: i64,
    submitted: VecDeque<Stamp>,
    rendered: VecDeque<Stamp>,
    avc: Option<AvcConfig>,
    profile: Profile,
    converter: Converter,
}
// Every NDK call is made by the serialized SDK decoder worker. No application
// callback is installed on codec/ImageReader threads; buffers are copied before release.
unsafe impl Send for AndroidVideo {}
impl AndroidVideo {
    pub fn open(info: &VideoInfo, options: &VideoFrameOptions) -> Result<Self> {
        let profile = Profile::from_info(info);
        let converter = Converter::new(profile)?;
        let (mime, names) = match info.codec.as_str() {
            "h264" => (
                c"video/avc",
                [c"c2.android.avc.decoder", c"OMX.google.h264.decoder"],
            ),
            "vp8" => (
                c"video/x-vnd.on2.vp8",
                [c"c2.android.vp8.decoder", c"OMX.google.vp8.decoder"],
            ),
            "vp9" => (
                c"video/x-vnd.on2.vp9",
                [c"c2.android.vp9.decoder", c"OMX.google.vp9.decoder"],
            ),
            _ => {
                return Err(MediaError::new(
                    ErrorKind::Unsupported,
                    "Android video codec is unsupported",
                ));
            }
        };
        let avc = if info.codec == "h264" {
            Some(AvcConfig::from_hex(&info.description_hex)?)
        } else {
            None
        };
        let mut codec = ptr::null_mut();
        let mut software = None;
        if matches!(
            options.hardware_preference,
            HardwarePreference::PreferSoftware
        ) {
            for name in names {
                codec = unsafe { AMediaCodec_createCodecByName(name.as_ptr()) };
                if !codec.is_null() {
                    software = Some(false);
                    break;
                }
            }
        }
        if codec.is_null() {
            codec = unsafe { AMediaCodec_createDecoderByType(mime.as_ptr()) };
        }
        if codec.is_null() {
            return Err(MediaError::new(
                ErrorKind::Unsupported,
                "Android decoder is unavailable",
            ));
        }
        let mut value = Self {
            codec,
            reader: ptr::null_mut(),
            started: false,
            software,
            width: info.width,
            height: info.height,
            maximum_packet: options.demux.maximum_packet_bytes,
            maximum_frames: options.maximum_buffered_frames,
            input_slot: None,
            input_ended: false,
            output_ended: false,
            shift: None,
            maximum_pts: 0,
            submitted: VecDeque::new(),
            rendered: VecDeque::new(),
            avc,
            profile,
            converter,
        };
        unsafe {
            status(
                AImageReader_new(
                    info.width as i32,
                    info.height as i32,
                    35,
                    (options.maximum_buffered_frames + 1) as i32,
                    &mut value.reader,
                ),
                "Create decoded image reader",
            )?;
            if value.reader.is_null() {
                return Err(MediaError::new(ErrorKind::Internal, "Image reader is null"));
            }
            let mut surface = ptr::null_mut();
            status(
                AImageReader_getWindow(value.reader, &mut surface),
                "Get decoded image surface",
            )?;
            if surface.is_null() {
                return Err(MediaError::new(
                    ErrorKind::Internal,
                    "Decoded image surface is null",
                ));
            }
            let format = Format(AMediaFormat_new());
            if format.0.is_null() {
                return Err(MediaError::new(
                    ErrorKind::Limit,
                    "Cannot allocate codec format",
                ));
            }
            AMediaFormat_setString(format.0, c"mime".as_ptr(), mime.as_ptr());
            AMediaFormat_setInt32(format.0, c"width".as_ptr(), info.width as i32);
            AMediaFormat_setInt32(format.0, c"height".as_ptr(), info.height as i32);
            AMediaFormat_setInt32(
                format.0,
                c"max-input-size".as_ptr(),
                (options.demux.maximum_packet_bytes * 4 + 4096) as i32,
            );
            AMediaFormat_setInt32(format.0, c"color-format".as_ptr(), 0x7f420888);
            AMediaFormat_setInt32(
                format.0,
                c"color-range".as_ptr(),
                if profile.full_range { 1 } else { 2 },
            );
            if let Some(avc) = &value.avc {
                AMediaFormat_setBuffer(
                    format.0,
                    c"csd-0".as_ptr(),
                    avc.sps.as_ptr().cast(),
                    avc.sps.len(),
                );
                AMediaFormat_setBuffer(
                    format.0,
                    c"csd-1".as_ptr(),
                    avc.pps.as_ptr().cast(),
                    avc.pps.len(),
                );
            }
            status(
                AMediaCodec_configure(codec, format.0, surface, ptr::null_mut(), 0),
                "Configure video decoder",
            )?;
            status(AMediaCodec_start(codec), "Start video decoder")?;
            value.started = true;
        }
        Ok(value)
    }
    fn format_changed(&mut self) -> Result<()> {
        let format = Format(unsafe { AMediaCodec_getOutputFormat(self.codec) });
        if format.0.is_null() {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Decoder output format is null",
            ));
        }
        let mut profile = self.profile;
        match format.int(c"color-standard") {
            Some(1) => {
                profile.primaries = 1;
                profile.matrix = 1;
            }
            Some(2) => {
                profile.primaries = 5;
                profile.matrix = 5;
            }
            Some(4) => {
                profile.primaries = 6;
                profile.matrix = 6;
            }
            Some(6) => {
                profile.primaries = 9;
                profile.matrix = 9;
            }
            _ => {}
        }
        match format.int(c"color-range") {
            Some(1) => profile.full_range = true,
            Some(2) => profile.full_range = false,
            _ => {}
        }
        match format.int(c"color-transfer") {
            Some(1) => profile.transfer = 8,
            Some(6 | 7) => {
                return Err(MediaError::new(
                    ErrorKind::Unsupported,
                    "HDR decoded output is unsupported",
                ));
            }
            // Android's SDR enum does not distinguish all SDR transfer curves.
            Some(3) | None => {}
            Some(_) => {
                return Err(MediaError::new(
                    ErrorKind::Unsupported,
                    "Unknown decoded transfer curve",
                ));
            }
        }
        self.converter = Converter::new(profile)?;
        Ok(())
    }
    fn image(&mut self) -> Result<Option<VideoFrame>> {
        if self.rendered.is_empty() {
            return Ok(None);
        }
        let mut image = ptr::null_mut();
        let code = unsafe { AImageReader_acquireNextImage(self.reader, &mut image) };
        if code == media_status_t::AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE {
            return Ok(None);
        }
        status(code, "Acquire decoded video image")?;
        if image.is_null() {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Decoder produced an empty image",
            ));
        }
        let image = Image(image);
        let (mut width, mut height, mut format, mut count, mut timestamp) = (0, 0, 0, 0, 0i64);
        let mut crop = AImageCropRect {
            left: 0,
            top: 0,
            right: 0,
            bottom: 0,
        };
        unsafe {
            status(AImage_getWidth(image.0, &mut width), "Read decoded width")?;
            status(
                AImage_getHeight(image.0, &mut height),
                "Read decoded height",
            )?;
            status(
                AImage_getFormat(image.0, &mut format),
                "Read decoded pixel format",
            )?;
            status(
                AImage_getNumberOfPlanes(image.0, &mut count),
                "Read decoded planes",
            )?;
            status(AImage_getCropRect(image.0, &mut crop), "Read decoded crop")?;
            status(
                AImage_getTimestamp(image.0, &mut timestamp),
                "Read decoded timestamp",
            )?;
        }
        if format != 35 || count != 3 {
            return Err(MediaError::new(
                ErrorKind::Unsupported,
                "Decoder did not supply YUV420 planes",
            ));
        }
        if crop.left < 0
            || crop.top < 0
            || crop.right > width
            || crop.bottom > height
            || crop.right - crop.left != self.width as i32
            || crop.bottom - crop.top != self.height as i32
        {
            return Err(MediaError::new(
                ErrorKind::FormatChanged,
                "Decoded video crop or dimensions changed",
            ));
        }
        let expected = *self.rendered.front().unwrap();
        let nanos = expected.micros.checked_mul(1000).ok_or_else(|| {
            MediaError::new(
                ErrorKind::Limit,
                "Decoded timestamp exceeds nanosecond range",
            )
        })?;
        if timestamp != nanos {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "ImageReader changed decoded frame order or timestamp",
            ));
        }
        let mut planes = Vec::with_capacity(3);
        for index in 0..3 {
            let (mut data, mut length, mut row, mut pixel) = (ptr::null_mut(), 0, 0, 0);
            unsafe {
                status(
                    AImage_getPlaneData(image.0, index, &mut data, &mut length),
                    "Read decoded plane",
                )?;
                status(
                    AImage_getPlaneRowStride(image.0, index, &mut row),
                    "Read decoded row stride",
                )?;
                status(
                    AImage_getPlanePixelStride(image.0, index, &mut pixel),
                    "Read decoded pixel stride",
                )?;
            }
            if data.is_null() || length <= 0 || row <= 0 || pixel <= 0 {
                return Err(MediaError::new(ErrorKind::Decode, "Invalid decoded plane"));
            }
            planes.push(Plane {
                data: unsafe { std::slice::from_raw_parts(data, length as usize) },
                row: row as usize,
                pixel: pixel as usize,
            });
        }
        let rgba = self.converter.yuv420(
            planes
                .try_into()
                .map_err(|_| MediaError::new(ErrorKind::Internal, "Invalid plane count"))?,
            [
                crop.left as usize,
                crop.top as usize,
                self.width as usize,
                self.height as usize,
            ],
        )?;
        self.rendered.pop_front();
        let timestamp_nanos =
            i64::try_from(i128::from(nanos) - self.shift.unwrap_or(0)).map_err(|_| {
                MediaError::new(ErrorKind::Limit, "Decoded timestamp exceeds signed range")
            })?;
        Ok(Some(VideoFrame {
            rgba,
            timestamp_nanos,
            duration_nanos: expected.duration,
        }))
    }
}
impl VideoBackend for AndroidVideo {
    fn name(&self) -> &'static str {
        "MediaCodec"
    }
    fn hardware_accelerated(&self) -> Option<bool> {
        self.software
    }
    fn position_accuracy_nanos(&self) -> u64 {
        1000
    }
    fn can_push(&mut self) -> Result<bool> {
        if self.input_ended || self.submitted.len() >= 64 {
            return Ok(false);
        }
        if self.input_slot.is_some() {
            return Ok(true);
        }
        let slot = unsafe { AMediaCodec_dequeueInputBuffer(self.codec, 0) };
        if slot >= 0 {
            self.input_slot = Some(slot as usize);
            Ok(true)
        } else if slot == -1 {
            Ok(false)
        } else {
            Err(MediaError::new(
                ErrorKind::Decode,
                format!("Dequeue video input ({slot})"),
            ))
        }
    }
    fn push(&mut self, packet: VideoPacket) -> Result<()> {
        if packet.data.len() > self.maximum_packet {
            return Err(MediaError::new(
                ErrorKind::Limit,
                "Encoded video packet exceeds its limit",
            ));
        }
        let slot = self
            .input_slot
            .take()
            .ok_or_else(|| MediaError::new(ErrorKind::Busy, "Codec input is unavailable"))?;
        let shift = *self.shift.get_or_insert_with(|| {
            let low = i128::from(packet.pts_nanos.min(packet.dts_nanos).min(0));
            (-low + 999) / 1000 * 1000
        });
        let micros = i64::try_from((i128::from(packet.pts_nanos) + shift) / 1000)
            .ok()
            .filter(|v| *v >= 0 && *v <= i64::MAX / 1000)
            .ok_or_else(|| {
                MediaError::new(ErrorKind::Limit, "Video timestamp exceeds codec range")
            })?;
        let mut capacity = 0;
        let buffer = unsafe { AMediaCodec_getInputBuffer(self.codec, slot, &mut capacity) };
        if buffer.is_null() || capacity == 0 {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Codec input buffer is null",
            ));
        }
        let output = unsafe { std::slice::from_raw_parts_mut(buffer, capacity) };
        let size = if let Some(avc) = &self.avc {
            avc.write_packet(&packet.data, output)?
        } else {
            if packet.data.len() > output.len() {
                return Err(MediaError::new(
                    ErrorKind::Limit,
                    "Packet exceeds codec input buffer",
                ));
            }
            output[..packet.data.len()].copy_from_slice(&packet.data);
            packet.data.len()
        };
        status(
            unsafe { AMediaCodec_queueInputBuffer(self.codec, slot, 0, size, micros as u64, 0) },
            "Queue video input",
        )?;
        self.maximum_pts = self.maximum_pts.max(micros);
        self.submitted.push_back(Stamp {
            micros,
            duration: packet.duration_nanos,
        });
        Ok(())
    }
    fn finish(&mut self) -> Result<()> {
        let slot = self
            .input_slot
            .take()
            .ok_or_else(|| MediaError::new(ErrorKind::Busy, "Codec EOS input is unavailable"))?;
        status(
            unsafe {
                AMediaCodec_queueInputBuffer(self.codec, slot, 0, 0, self.maximum_pts as u64 + 1, 4)
            },
            "Queue video EOS",
        )?;
        self.input_ended = true;
        Ok(())
    }
    fn pull(&mut self, wait_nanos: u64) -> Result<Option<VideoFrame>> {
        if let Some(frame) = self.image()? {
            return Ok(Some(frame));
        }
        if self.rendered.len() >= self.maximum_frames || self.output_ended {
            if wait_nanos > 0 {
                std::thread::sleep(Duration::from_nanos(wait_nanos.min(5_000_000)));
            }
            return self.image();
        }
        let mut info: AMediaCodecBufferInfo = unsafe { std::mem::zeroed() };
        let slot = unsafe {
            AMediaCodec_dequeueOutputBuffer(
                self.codec,
                &mut info,
                (wait_nanos / 1000).min(5000) as i64,
            )
        };
        if slot == -2 {
            self.format_changed()?;
            return Ok(None);
        }
        if slot == -1 || slot == -3 {
            return Ok(None);
        }
        if slot < 0 {
            return Err(MediaError::new(
                ErrorKind::Decode,
                format!("Dequeue decoded video ({slot})"),
            ));
        }
        let slot = slot as usize;
        if info.flags & 4 != 0 {
            self.output_ended = true;
        }
        let stamp = if info.flags & 2 == 0 {
            self.submitted
                .iter()
                .position(|v| v.micros == info.presentationTimeUs)
                .and_then(|i| self.submitted.remove(i))
        } else {
            None
        };
        if let Some(stamp) = stamp {
            let timestamp = stamp
                .micros
                .checked_mul(1000)
                .ok_or_else(|| MediaError::new(ErrorKind::Limit, "Decoded timestamp overflow"))?;
            status(
                unsafe { AMediaCodec_releaseOutputBufferAtTime(self.codec, slot, timestamp) },
                "Render decoded image",
            )?;
            self.rendered.push_back(stamp);
        } else {
            status(
                unsafe { AMediaCodec_releaseOutputBuffer(self.codec, slot, false) },
                "Release decoded buffer",
            )?;
            if info.flags & (2 | 4) == 0 {
                return Err(MediaError::new(
                    ErrorKind::Decode,
                    "Decoder produced an unknown timestamp",
                ));
            }
        }
        self.image()
    }
    fn ended(&self) -> bool {
        self.output_ended && self.rendered.is_empty()
    }
}
impl Drop for AndroidVideo {
    fn drop(&mut self) {
        unsafe {
            if self.started {
                AMediaCodec_stop(self.codec);
            }
            AMediaCodec_delete(self.codec);
            if !self.reader.is_null() {
                AImageReader_delete(self.reader);
            }
        }
    }
}
