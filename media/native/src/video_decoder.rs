//! Owned frame decoder shared by native OS adapters. Sources stay on the calling worker.
use crate::{
    Cancellation, ErrorKind, MediaError, ReadAt, Result, VideoDemuxer, VideoInfo, VideoOptions,
};
use serde::{Deserialize, Serialize};
use std::time::{Duration, Instant};

#[derive(Clone, Copy, Debug, Default, Deserialize)]
pub enum HardwarePreference {
    #[default]
    Automatic,
    PreferHardware,
    PreferSoftware,
}
#[derive(Clone, Debug, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct VideoFrameOptions {
    pub demux: VideoOptions,
    pub maximum_buffered_frames: usize,
    pub hardware_preference: HardwarePreference,
}
impl Default for VideoFrameOptions {
    fn default() -> Self {
        Self {
            demux: VideoOptions::default(),
            maximum_buffered_frames: 4,
            hardware_preference: HardwarePreference::Automatic,
        }
    }
}
impl VideoFrameOptions {
    pub fn validate(&self) -> Result<()> {
        self.demux.validate()?;
        if !(1..=16).contains(&self.maximum_buffered_frames) {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Invalid decoded frame queue limit",
            ));
        }
        Ok(())
    }
}
#[derive(Clone, Debug, Serialize)]
pub struct VideoFrameInfo {
    #[serde(flatten)]
    pub video: VideoInfo,
    pub backend: &'static str,
    pub hardware_accelerated: Option<bool>,
}
#[derive(Debug)]
pub struct VideoFrame {
    pub rgba: Vec<u8>,
    pub timestamp_nanos: i64,
    pub duration_nanos: u64,
}
pub(crate) trait VideoBackend: Send {
    fn name(&self) -> &'static str;
    fn hardware_accelerated(&self) -> Option<bool> {
        None
    }
    fn position_accuracy_nanos(&self) -> u64 {
        1
    }
    fn can_push(&mut self) -> Result<bool>;
    fn push(&mut self, packet: crate::VideoPacket) -> Result<()>;
    fn finish(&mut self) -> Result<()>;
    fn pull(&mut self, wait_nanos: u64) -> Result<Option<VideoFrame>>;
    fn ended(&self) -> bool;
}
fn backend(info: &VideoInfo, options: &VideoFrameOptions) -> Result<Box<dyn VideoBackend>> {
    #[cfg(target_os = "linux")]
    {
        return Ok(Box::new(crate::video_gstreamer::GstreamerVideo::open(
            info, options,
        )?));
    }
    #[cfg(target_os = "android")]
    {
        return Ok(Box::new(crate::video_android::AndroidVideo::open(
            info, options,
        )?));
    }
    #[cfg(target_vendor = "apple")]
    {
        return Ok(Box::new(crate::video_apple::AppleVideo::open(
            info, options,
        )?));
    }
    #[cfg(target_os = "windows")]
    {
        return Ok(Box::new(crate::video_windows::WindowsVideo::open(
            info, options,
        )?));
    }
    #[cfg(not(any(
        target_os = "linux",
        target_os = "android",
        target_vendor = "apple",
        target_os = "windows"
    )))]
    {
        let _ = (info, options);
        Err(MediaError::new(
            ErrorKind::Unsupported,
            "Native video frame decoding is unavailable on this host",
        ))
    }
}
pub struct VideoFrameDecoder {
    demux: VideoDemuxer,
    backend: Option<Box<dyn VideoBackend>>,
    options: VideoFrameOptions,
    cancel: Cancellation,
    info: VideoFrameInfo,
    pending: Option<VideoFrame>,
    input_ended: bool,
    failure: Option<MediaError>,
}
impl VideoFrameDecoder {
    pub fn open(
        source: Box<dyn ReadAt>,
        options: VideoFrameOptions,
        cancel: Cancellation,
    ) -> Result<Self> {
        options.validate()?;
        let demux = VideoDemuxer::open(source, options.demux.clone(), cancel.clone())?;
        let driver = backend(demux.info(), &options)?;
        let mut video = demux.info().clone();
        video.position_accuracy_nanos = video
            .position_accuracy_nanos
            .max(driver.position_accuracy_nanos());
        let info = VideoFrameInfo {
            video,
            backend: driver.name(),
            hardware_accelerated: driver.hardware_accelerated(),
        };
        Ok(Self {
            demux,
            backend: Some(driver),
            options,
            cancel,
            info,
            pending: None,
            input_ended: false,
            failure: None,
        })
    }
    pub fn info(&self) -> &VideoFrameInfo {
        &self.info
    }
    fn check(&self) -> Result<()> {
        if let Some(error) = &self.failure {
            return Err(error.clone());
        }
        if self.cancel.is_cancelled() {
            return Err(MediaError::new(
                ErrorKind::Cancelled,
                "Video decoder cancelled",
            ));
        }
        Ok(())
    }
    fn fail<T>(&mut self, result: Result<T>) -> Result<T> {
        if let Err(error) = &result {
            self.failure = Some(error.clone());
        }
        result
    }
    fn next_frame(&mut self, deadline: Instant) -> Result<Option<VideoFrame>> {
        loop {
            self.check()?;
            if Instant::now() >= deadline {
                return Err(MediaError::new(
                    ErrorKind::Limit,
                    "Video decode operation timed out",
                ));
            }
            let driver = self
                .backend
                .as_mut()
                .ok_or_else(|| MediaError::new(ErrorKind::Closed, "Video backend is closed"))?;
            if let Some(frame) = driver.pull(0)? {
                return Ok(Some(frame));
            }
            if self.input_ended && driver.ended() {
                return Ok(None);
            }
            if !self.input_ended && driver.can_push()? {
                match self.demux.next_packet()? {
                    Some(packet) => driver.push(packet)?,
                    None => {
                        driver.finish()?;
                        self.input_ended = true;
                    }
                }
            } else if let Some(frame) = driver.pull(5_000_000)? {
                return Ok(Some(frame));
            }
        }
    }
    pub fn read(&mut self) -> Result<Option<VideoFrame>> {
        self.check()?;
        if let Some(frame) = self.pending.take() {
            return Ok(Some(frame));
        }
        let result = self
            .demux
            .begin_operation()
            .and_then(|_| self.next_frame(Instant::now() + Duration::from_secs(30)));
        self.fail(result)
    }
    pub fn seek(&mut self, nanos: i64) -> Result<i64> {
        if nanos < 0 {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Negative video seek",
            ));
        }
        self.check()?;
        let result = (|| {
            self.pending = None;
            self.backend.take(); // joins the old codec pipeline before replacing it
            self.demux.seek(nanos)?;
            self.backend = Some(backend(self.demux.info(), &self.options)?);
            self.input_ended = false;
            let deadline = Instant::now() + Duration::from_secs(30);
            while let Some(frame) = self.next_frame(deadline)? {
                if frame.timestamp_nanos >= 0
                    && (frame.timestamp_nanos >= nanos
                        || nanos.abs_diff(frame.timestamp_nanos)
                            <= self.info.video.position_accuracy_nanos)
                {
                    let actual = frame.timestamp_nanos;
                    self.pending = Some(frame);
                    return Ok(actual);
                }
            }
            Ok(nanos)
        })();
        self.fail(result)
    }
}
