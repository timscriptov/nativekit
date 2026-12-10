//! Bounded encoded-video source shared by the supplied OS and browser decoders.
use crate::{
    Cancellation, ErrorKind, MediaError, ReadAt, Result,
    source::{Control, Source},
};
use serde::{Deserialize, Serialize};
use std::io::{Seek, SeekFrom};
use symphonia::core::{
    codecs::video::{VideoCodecParameters, well_known::*},
    common::Limit,
    formats::{FormatOptions, FormatReader, SeekMode, SeekTo, TrackType, probe::Hint},
    io::{MediaSourceStream, MediaSourceStreamOptions},
    meta::MetadataOptions,
    packet::Packet,
    units::{TimeBase, Timestamp},
};

#[derive(Clone, Debug, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct VideoOptions {
    pub track_id: Option<u32>,
    pub maximum_source_bytes: u64,
    pub maximum_io_bytes: u64,
    pub maximum_packets: usize,
    pub maximum_packet_bytes: usize,
    pub maximum_width: u32,
    pub maximum_height: u32,
}
impl Default for VideoOptions {
    fn default() -> Self {
        Self {
            track_id: None,
            maximum_source_bytes: 16 * 1024 * 1024 * 1024,
            maximum_io_bytes: 64 * 1024 * 1024,
            maximum_packets: 4096,
            maximum_packet_bytes: 4 * 1024 * 1024,
            maximum_width: 1920,
            maximum_height: 1920,
        }
    }
}
impl VideoOptions {
    pub fn validate(&self) -> Result<()> {
        if self.maximum_source_bytes > i64::MAX as u64
            || self.maximum_io_bytes == 0
            || !(1..=65536).contains(&self.maximum_packets)
            || !(1..=16 * 1024 * 1024).contains(&self.maximum_packet_bytes)
            || !(1..=16384).contains(&self.maximum_width)
            || !(1..=16384).contains(&self.maximum_height)
            || u64::from(self.maximum_width) * u64::from(self.maximum_height) > 64 * 1024 * 1024
        {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Invalid video limits",
            ));
        }
        Ok(())
    }
}
#[derive(Clone, Debug, Serialize)]
pub struct VideoInfo {
    pub track_id: u32,
    pub container: String,
    pub codec: String,
    pub color: Option<crate::VideoColorInfo>,
    pub codec_string: String,
    pub description_hex: String,
    pub width: u32,
    pub height: u32,
    pub duration_nanos: Option<i64>,
    pub first_timestamp_nanos: i64,
    pub position_accuracy_nanos: u64,
    pub maximum_packet_bytes: usize,
}
#[derive(Debug)]
pub struct VideoPacket {
    pub data: Box<[u8]>,
    pub pts_nanos: i64,
    pub dts_nanos: i64,
    pub duration_nanos: u64,
    pub key: bool,
}
pub struct VideoDemuxer {
    format: Option<Box<dyn FormatReader>>,
    options: VideoOptions,
    control: Control,
    cancel: Cancellation,
    info: VideoInfo,
    time_base: TimeBase,
    pending: Option<VideoPacket>,
    failure: Option<MediaError>,
}
fn metadata() -> MetadataOptions {
    MetadataOptions::default()
        .limit_tag_bytes(Limit::Maximum(65536))
        .limit_visual_bytes(Limit::Maximum(0))
}
fn nanos(ticks: i64, base: TimeBase) -> Result<i64> {
    let value = i128::from(ticks) * i128::from(base.numer.get()) * 1_000_000_000
        / i128::from(base.denom.get());
    i64::try_from(value).map_err(|_| {
        MediaError::new(
            ErrorKind::Limit,
            "Video timestamp exceeds signed 64-bit time",
        )
    })
}
fn configuration(params: &VideoCodecParameters) -> Result<(String, String, String)> {
    if params.codec == CODEC_ID_H264 {
        let data = params
            .extra_data
            .iter()
            .find(|extra| extra.id == extra_data::VIDEO_EXTRA_DATA_ID_AVC_DECODER_CONFIG)
            .map(|extra| extra.data.as_ref())
            .ok_or_else(|| {
                MediaError::new(
                    ErrorKind::Unsupported,
                    "H.264 requires an AVC decoder configuration",
                )
            })?;
        if data.len() < 7 || data.len() > 1024 || data[0] != 1 {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Invalid AVC decoder configuration",
            ));
        }
        return Ok((
            "h264".into(),
            format!("avc1.{:02X}{:02X}{:02X}", data[1], data[2], data[3]),
            data.iter().map(|b| format!("{b:02x}")).collect(),
        ));
    }
    if params.codec == CODEC_ID_VP8 {
        return Ok(("vp8".into(), "vp8".into(), String::new()));
    }
    if params.codec == CODEC_ID_VP9 {
        return Ok(("vp9".into(), "vp09.00.10.08".into(), String::new()));
    }
    Err(MediaError::new(
        ErrorKind::Unsupported,
        "Video codec has no supplied decoder configuration",
    ))
}
fn vp9_configuration(data: &[u8]) -> Result<String> {
    let mut at = 0usize;
    let mut bits = |count: usize| -> Result<u32> {
        let mut value = 0;
        for _ in 0..count {
            let byte = *data
                .get(at / 8)
                .ok_or_else(|| MediaError::new(ErrorKind::Decode, "Truncated VP9 header"))?;
            value = (value << 1) | u32::from((byte >> (7 - at % 8)) & 1);
            at += 1;
        }
        Ok(value)
    };
    if bits(2)? != 2 {
        return Err(MediaError::new(
            ErrorKind::Decode,
            "Invalid VP9 frame marker",
        ));
    }
    let profile = bits(1)? | (bits(1)? << 1);
    if profile == 3 && bits(1)? != 0 {
        return Err(MediaError::new(
            ErrorKind::Decode,
            "Invalid VP9 reserved bit",
        ));
    }
    if bits(1)? != 0 || bits(1)? != 0 {
        return Err(MediaError::new(
            ErrorKind::Decode,
            "VP9 must begin with a key frame",
        ));
    }
    bits(2)?;
    if bits(24)? != 0x498342 {
        return Err(MediaError::new(ErrorKind::Decode, "Invalid VP9 sync code"));
    }
    let depth = if profile >= 2 {
        if bits(1)? != 0 { 12 } else { 10 }
    } else {
        8
    };
    Ok(format!("vp09.{profile:02}.10.{depth:02}"))
}
impl VideoDemuxer {
    pub fn open(
        source: Box<dyn ReadAt>,
        options: VideoOptions,
        cancel: Cancellation,
    ) -> Result<Self> {
        options.validate()?;
        let control = Control::new();
        control.begin(options.maximum_io_bytes, options.maximum_packets);
        let source = Source::new(
            source,
            options.maximum_source_bytes,
            control.clone(),
            cancel.clone(),
        )?;
        let stream = MediaSourceStream::new(
            Box::new(source),
            MediaSourceStreamOptions { buffer_len: 65536 },
        );
        let format = symphonia::default::get_probe()
            .probe(&Hint::new(), stream, FormatOptions::default(), metadata())
            .map_err(|e| control.error(e))?;
        let track = if let Some(id) = options.track_id {
            format.tracks().iter().find(|track| track.id == id)
        } else {
            format.default_track(TrackType::Video)
        }
        .ok_or_else(|| MediaError::new(ErrorKind::Unsupported, "No selected video track"))?;
        let params = track
            .codec_params
            .as_ref()
            .and_then(|p| p.video())
            .ok_or_else(|| {
                MediaError::new(ErrorKind::Unsupported, "Selected track is not video")
            })?;
        let (width, height) = (
            u32::from(params.width.unwrap_or(0)),
            u32::from(params.height.unwrap_or(0)),
        );
        if width == 0 || height == 0 {
            return Err(MediaError::new(
                ErrorKind::Unsupported,
                "Video dimensions are unavailable",
            ));
        }
        if width > options.maximum_width || height > options.maximum_height {
            return Err(MediaError::new(
                ErrorKind::Limit,
                "Video dimensions exceed configured limits",
            ));
        }
        let (codec, codec_string, description_hex) = configuration(params)?;
        let color = if params.codec == CODEC_ID_H264 {
            let data = params
                .extra_data
                .iter()
                .find(|extra| extra.id == extra_data::VIDEO_EXTRA_DATA_ID_AVC_DECODER_CONFIG)
                .unwrap();
            crate::video_color::avc_color(data.data.as_ref())?
        } else {
            None
        };
        let time_base = track
            .time_base
            .ok_or_else(|| MediaError::new(ErrorKind::Unsupported, "Video has no time base"))?;
        let info = VideoInfo {
            track_id: track.id,
            container: format.format_info().short_name.into(),
            codec,
            color,
            codec_string,
            description_hex,
            width,
            height,
            duration_nanos: track
                .duration
                .filter(|duration| duration.get() > 0)
                .map(|d| {
                    i64::try_from(d.get())
                        .map_err(|_| {
                            MediaError::new(ErrorKind::Limit, "Video duration exceeds limit")
                        })
                        .and_then(|v| nanos(v, time_base))
                })
                .transpose()?,
            first_timestamp_nanos: 0,
            position_accuracy_nanos: (u64::from(time_base.numer.get()) * 1_000_000_000)
                .div_ceil(u64::from(time_base.denom.get()))
                .max(1000),
            maximum_packet_bytes: options.maximum_packet_bytes,
        };
        let mut value = Self {
            format: Some(format),
            options,
            control,
            cancel,
            info,
            time_base,
            pending: None,
            failure: None,
        };
        let first = value
            .next_inner()?
            .ok_or_else(|| MediaError::new(ErrorKind::Decode, "Video has no encoded frames"))?;
        if !first.key {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Video must begin at a random-access frame",
            ));
        }
        if value.info.codec == "vp9" {
            value.info.codec_string = vp9_configuration(&first.data)?;
            value.info.color = crate::video_color::vp9_color(&first.data)?;
        }
        value.info.first_timestamp_nanos = first.pts_nanos;
        value.pending = Some(first);
        Ok(value)
    }
    pub fn info(&self) -> &VideoInfo {
        &self.info
    }
    fn alive(&self) -> Result<()> {
        if let Some(error) = &self.failure {
            return Err(error.clone());
        }
        if self.cancel.is_cancelled() {
            return Err(MediaError::new(
                ErrorKind::Cancelled,
                "Video source is cancelled",
            ));
        }
        Ok(())
    }
    /// Bounds all encoded reads needed for one backend frame read or seek, including preroll.
    pub fn begin_operation(&self) -> Result<()> {
        self.alive()?;
        self.control
            .begin(self.options.maximum_io_bytes, self.options.maximum_packets);
        Ok(())
    }
    fn packet(&self, packet: Packet) -> Result<VideoPacket> {
        let key = packet.key_frame.ok_or_else(|| {
            MediaError::new(
                ErrorKind::Unsupported,
                "Container lacks video random-access metadata",
            )
        })?;
        Ok(VideoPacket {
            data: packet.data,
            pts_nanos: nanos(packet.pts.get(), self.time_base)?,
            dts_nanos: nanos(packet.dts.get(), self.time_base)?,
            duration_nanos: nanos(
                i64::try_from(packet.dur.get()).map_err(|_| {
                    MediaError::new(ErrorKind::Limit, "Video packet duration exceeds limit")
                })?,
                self.time_base,
            )? as u64,
            key,
        })
    }
    fn next_inner(&mut self) -> Result<Option<VideoPacket>> {
        loop {
            self.control.packet()?;
            let format = self.format.as_mut().expect("live video demuxer");
            let packet = format.next_packet().map_err(|e| self.control.error(e))?;
            format.metadata().skip_to_latest();
            let Some(packet) = packet else {
                return Ok(None);
            };
            if packet.data.len() > self.options.maximum_packet_bytes {
                return Err(MediaError::new(
                    ErrorKind::Limit,
                    "Encoded video packet exceeds byte limit",
                ));
            }
            if packet.track_id != self.info.track_id {
                continue;
            }
            if self.cancel.is_cancelled() {
                return Err(MediaError::new(
                    ErrorKind::Cancelled,
                    "Video source is cancelled",
                ));
            }
            return self.packet(packet).map(Some);
        }
    }
    pub fn next_packet(&mut self) -> Result<Option<VideoPacket>> {
        self.alive()?;
        if let Some(packet) = self.pending.take() {
            return Ok(Some(packet));
        }
        let value = self.next_inner();
        if let Err(error) = &value {
            self.failure = Some(error.clone());
        }
        value
    }
    fn reopen(&mut self) -> Result<()> {
        let mut stream = self.format.take().expect("live video demuxer").into_inner();
        stream
            .seek(SeekFrom::Start(0))
            .map_err(|e| MediaError::new(ErrorKind::Io, e.to_string()))?;
        let format = symphonia::default::get_probe()
            .probe(&Hint::new(), stream, FormatOptions::default(), metadata())
            .map_err(|e| self.control.error(e))?;
        let track = format
            .tracks()
            .iter()
            .find(|t| t.id == self.info.track_id)
            .ok_or_else(|| {
                MediaError::new(
                    ErrorKind::FormatChanged,
                    "Video track changed while reopening",
                )
            })?;
        let params = track
            .codec_params
            .as_ref()
            .and_then(|p| p.video())
            .ok_or_else(|| {
                MediaError::new(
                    ErrorKind::FormatChanged,
                    "Video track changed while reopening",
                )
            })?;
        let (codec, _, description) = configuration(params)?;
        if track.time_base != Some(self.time_base)
            || u32::from(params.width.unwrap_or(0)) != self.info.width
            || u32::from(params.height.unwrap_or(0)) != self.info.height
            || codec != self.info.codec
            || description != self.info.description_hex
        {
            return Err(MediaError::new(
                ErrorKind::FormatChanged,
                "Video configuration changed while reopening",
            ));
        }
        self.format = Some(format);
        Ok(())
    }
    /// Restarts at a random-access frame. The decoding backend discards preroll to the target.
    pub fn seek(&mut self, target_nanos: i64) -> Result<i64> {
        if target_nanos < 0 {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Invalid video seek",
            ));
        }
        self.begin_operation()?;
        self.pending = None;
        let result = (|| {
            if self.info.container == "isomp4" {
                let ticks = i128::from(target_nanos) * i128::from(self.time_base.denom.get())
                    / (i128::from(self.time_base.numer.get()) * 1_000_000_000);
                let ticks = i64::try_from(ticks).map_err(|_| {
                    MediaError::new(ErrorKind::Limit, "Video seek exceeds timeline")
                })?;
                let seeked = self.format.as_mut().expect("live video demuxer").seek(
                    SeekMode::Accurate,
                    SeekTo::Timestamp {
                        ts: Timestamp::new(ticks),
                        track_id: self.info.track_id,
                    },
                );
                match seeked {
                    Ok(_) => (),
                    // A shorter secondary audio track must not prevent seeking a
                    // selected video track to its tail or EOF. Reprobe the same
                    // owned source, preserving this operation's remaining budget.
                    Err(symphonia::core::errors::Error::SeekError(
                        symphonia::core::errors::SeekErrorKind::OutOfRange,
                    )) => self.reopen()?,
                    Err(error) => return Err(self.control.error(error)),
                }
            } else {
                // Matroska cues can select a dependent block. Reprobe from a known key
                // point until the supplied backends gain indexed codec checkpoints.
                self.reopen()?;
            }
            let first = self
                .next_inner()?
                .ok_or_else(|| MediaError::new(ErrorKind::Decode, "No video frame after seek"))?;
            if !first.key {
                return Err(MediaError::new(
                    ErrorKind::Decode,
                    "Video seek did not reach a random-access frame",
                ));
            }
            let actual = first.pts_nanos;
            self.pending = Some(first);
            Ok(actual)
        })();
        if let Err(error) = &result {
            self.failure = Some(error.clone());
        }
        result
    }
}
