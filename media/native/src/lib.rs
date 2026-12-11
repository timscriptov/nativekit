//! Supplied media decoding engine. Codec backends own their OS decoding resources;
//! no microphone, camera, or speaker stream is opened by this API.
mod opus_pcm;
mod audio;
pub mod ffi;
mod source;
mod video;
#[cfg(target_os = "android")]
mod video_android;
#[cfg(target_vendor = "apple")]
mod video_apple;
#[cfg(any(
    target_os = "android",
    target_vendor = "apple",
    target_os = "windows",
    test
))]
mod video_avc;
mod video_color;
mod video_decoder;
#[cfg(target_os = "linux")]
mod video_gstreamer;
#[cfg(any(
    target_os = "android",
    target_vendor = "apple",
    target_os = "windows",
    test
))]
mod video_pixels;
#[cfg(target_os = "windows")]
mod video_windows;
#[cfg(target_arch = "wasm32")]
mod wasm;

pub use audio::{AudioDecoder, AudioInfo, AudioRead};
use serde::{Deserialize, Serialize};
pub use source::{Cancellation, ReadAt};
pub use video::{VideoDemuxer, VideoInfo, VideoOptions, VideoPacket};
pub use video_color::VideoColorInfo;
pub use video_decoder::{
    HardwarePreference, VideoFrame, VideoFrameDecoder, VideoFrameInfo, VideoFrameOptions,
};

pub type Result<T> = std::result::Result<T, MediaError>;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub enum ErrorKind {
    InvalidInput,
    Unsupported,
    Io,
    Decode,
    Limit,
    Cancelled,
    Closed,
    Busy,
    FormatChanged,
    Internal,
}
#[derive(Debug, Clone, Serialize)]
pub struct MediaError {
    pub kind: ErrorKind,
    pub message: String,
}
impl MediaError {
    pub fn new(kind: ErrorKind, message: impl Into<String>) -> Self {
        Self {
            kind,
            message: message.into(),
        }
    }
}
impl std::fmt::Display for MediaError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        self.message.fmt(f)
    }
}
impl std::error::Error for MediaError {}

/// Limits on SDK buffers and operation work. These are not an allocator sandbox for codecs.
#[derive(Clone, Debug, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct DecodeOptions {
    pub track_id: Option<u32>,
    pub maximum_source_bytes: u64,
    pub maximum_io_bytes: u64,
    pub maximum_packets: usize,
    pub maximum_packet_bytes: usize,
    pub maximum_packet_frames: usize,
    pub maximum_channels: usize,
    pub maximum_sample_rate: u32,
}
impl Default for DecodeOptions {
    fn default() -> Self {
        Self {
            track_id: None,
            maximum_source_bytes: 16 * 1024 * 1024 * 1024,
            maximum_io_bytes: 64 * 1024 * 1024,
            maximum_packets: 4096,
            maximum_packet_bytes: 4 * 1024 * 1024,
            maximum_packet_frames: 65536,
            maximum_channels: 8,
            maximum_sample_rate: 384000,
        }
    }
}
impl DecodeOptions {
    pub fn validate(&self) -> Result<()> {
        if self.maximum_source_bytes > i64::MAX as u64
            || self.maximum_io_bytes == 0
            || self.maximum_packets == 0
            || self.maximum_packets > 65536
            || !(1..=16 * 1024 * 1024).contains(&self.maximum_packet_bytes)
            || !(1..=65536).contains(&self.maximum_packet_frames)
            || !(1..=8).contains(&self.maximum_channels)
            || !(8000..=384000).contains(&self.maximum_sample_rate)
        {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Invalid media limits",
            ));
        }
        Ok(())
    }
}
