use crate::{Result, Shared, levels::Levels, output::Output};
use ndk_sys::*;
use std::{
    collections::VecDeque,
    os::fd::AsRawFd,
    path::Path,
    ptr,
    sync::{Arc, atomic::Ordering},
    time::{Duration, Instant},
};

fn media(code: media_status_t, stage: &str) -> Result<()> {
    if code.0 == 0 {
        Ok(())
    } else {
        Err(format!("{stage} ({})", code.0))
    }
}
fn audio(code: i32, stage: &str) -> Result<()> {
    if code >= 0 {
        Ok(())
    } else {
        Err(format!("{stage} ({code})"))
    }
}
struct Builder(*mut AAudioStreamBuilder);
impl Drop for Builder {
    fn drop(&mut self) {
        unsafe {
            AAudioStreamBuilder_delete(self.0);
        }
    }
}
struct Input {
    stream: *mut AAudioStream,
    rate: u32,
    started: bool,
}
impl Drop for Input {
    fn drop(&mut self) {
        unsafe {
            if self.started {
                AAudioStream_requestStop(self.stream);
            }
            AAudioStream_close(self.stream);
        }
    }
}
impl Input {
    fn open(owner: &Shared) -> Result<Self> {
        let mut last = "Microphone is unavailable".to_owned();
        for performance in [
            AAUDIO_PERFORMANCE_MODE_LOW_LATENCY,
            AAUDIO_PERFORMANCE_MODE_NONE,
        ] {
            if owner.finishing() {
                return Err("Microphone opening was cancelled".into());
            }
            match unsafe { Self::attempt(performance as i32, owner) } {
                Ok(input) => return Ok(input),
                Err(e) => last = e,
            }
        }
        Err(last)
    }
    unsafe fn attempt(performance: i32, owner: &Shared) -> Result<Self> {
        unsafe {
            let mut builder = ptr::null_mut();
            audio(
                AAudio_createStreamBuilder(&mut builder),
                "Create microphone stream",
            )?;
            if builder.is_null() {
                return Err("Microphone stream builder is unavailable".into());
            }
            let builder = Builder(builder);
            AAudioStreamBuilder_setDirection(builder.0, AAUDIO_DIRECTION_INPUT as i32);
            AAudioStreamBuilder_setSharingMode(builder.0, AAUDIO_SHARING_MODE_SHARED as i32);
            AAudioStreamBuilder_setFormat(builder.0, AAUDIO_FORMAT_PCM_I16);
            AAudioStreamBuilder_setSampleRate(builder.0, 48000);
            AAudioStreamBuilder_setChannelCount(builder.0, 1);
            AAudioStreamBuilder_setPerformanceMode(builder.0, performance);
            AAudioStreamBuilder_setBufferCapacityInFrames(builder.0, 3840);
            let mut stream = ptr::null_mut();
            let code = AAudioStreamBuilder_openStream(builder.0, &mut stream);
            if code < 0 {
                if !stream.is_null() {
                    AAudioStream_close(stream);
                }
                return Err(format!("Open microphone ({code})"));
            }
            if stream.is_null() {
                return Err("Microphone returned an empty stream".into());
            }
            let mut input = Self {
                stream,
                rate: AAudioStream_getSampleRate(stream) as u32,
                started: false,
            };
            if AAudioStream_getChannelCount(stream) != 1
                || AAudioStream_getFormat(stream) != AAUDIO_FORMAT_PCM_I16
                || !(8000..=96000).contains(&input.rate)
            {
                return Err("Unsupported microphone PCM format".into());
            }
            if owner.finishing() {
                return Err("Microphone opening was cancelled".into());
            }
            audio(AAudioStream_requestStart(stream), "Start microphone")?;
            input.started = true;
            for _ in 0..10 {
                if owner.finishing() {
                    return Err("Microphone opening was cancelled".into());
                }
                let state = AAudioStream_getState(stream);
                if state == AAUDIO_STREAM_STATE_STARTED as i32 {
                    return Ok(input);
                }
                if state != AAUDIO_STREAM_STATE_STARTING as i32
                    && state != AAUDIO_STREAM_STATE_OPEN as i32
                {
                    return Err(format!("Microphone start state ({state})"));
                }
                let mut next = state;
                let code = AAudioStream_waitForStateChange(stream, state, &mut next, 50_000_000);
                if code < 0 && code != AAUDIO_ERROR_TIMEOUT {
                    return Err(format!("Wait for microphone ({code})"));
                }
            }
            Err("Microphone did not start".into())
        }
    }
    fn read(&mut self, buffer: &mut [i16]) -> Result<usize> {
        unsafe {
            let count = AAudioStream_read(
                self.stream,
                buffer.as_mut_ptr().cast(),
                buffer.len() as i32,
                20_000_000,
            );
            audio(count, "Read microphone")?;
            Ok(count as usize)
        }
    }
}
struct Format(*mut AMediaFormat);
impl Drop for Format {
    fn drop(&mut self) {
        unsafe {
            AMediaFormat_delete(self.0);
        }
    }
}
struct Codec {
    ptr: *mut AMediaCodec,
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
    fn aac(rate: u32) -> Result<Self> {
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
struct Muxer {
    ptr: *mut AMediaMuxer,
    started: bool,
    track: Option<usize>,
    packets: usize,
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
    fn new(output: &Output) -> Result<Self> {
        unsafe {
            let ptr = AMediaMuxer_new(
                output.file.as_raw_fd(),
                OutputFormat::AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4,
            );
            if ptr.is_null() {
                return Err("Create M4A container".into());
            }
            Ok(Self {
                ptr,
                started: false,
                track: None,
                packets: 0,
            })
        }
    }
    fn drain(&mut self, codec: &Codec) -> Result<bool> {
        unsafe {
            loop {
                let mut info: AMediaCodecBufferInfo = std::mem::zeroed();
                let index = AMediaCodec_dequeueOutputBuffer(codec.ptr, &mut info, 0);
                if index == AMEDIACODEC_INFO_TRY_AGAIN_LATER as isize {
                    return Ok(false);
                }
                if index == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED as isize {
                    continue;
                }
                if index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED as isize {
                    if self.started {
                        return Err("AAC output format changed during recording".into());
                    }
                    let format = AMediaCodec_getOutputFormat(codec.ptr);
                    if format.is_null() {
                        return Err("AAC output format is unavailable".into());
                    }
                    let format = Format(format);
                    let track = AMediaMuxer_addTrack(self.ptr, format.0);
                    if track < 0 {
                        return Err(format!("Add M4A audio track ({track})"));
                    }
                    self.track = Some(track as usize);
                    media(AMediaMuxer_start(self.ptr), "Start M4A container")?;
                    self.started = true;
                    continue;
                }
                if index < 0 {
                    return Err(format!("Read AAC encoder ({index})"));
                }
                let result: Result<bool> = (|| {
                    let eos = info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM as u32 != 0;
                    if info.size > 0
                        && info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG as u32 == 0
                    {
                        if info.offset < 0 {
                            return Err("AAC buffer offset is invalid".into());
                        }
                        let mut capacity = 0;
                        let buffer =
                            AMediaCodec_getOutputBuffer(codec.ptr, index as usize, &mut capacity);
                        let end = (info.offset as usize)
                            .checked_add(info.size as usize)
                            .ok_or("AAC buffer size overflow")?;
                        if buffer.is_null() || end > capacity {
                            return Err("AAC buffer is truncated".into());
                        }
                        let track = self.track.ok_or("AAC track was not configured")?;
                        media(
                            AMediaMuxer_writeSampleData(self.ptr, track, buffer, &info),
                            "Write M4A audio",
                        )?;
                        self.packets += 1;
                    }
                    Ok(eos)
                })();
                let released = AMediaCodec_releaseOutputBuffer(codec.ptr, index as usize, false);
                let eos = result?;
                media(released, "Release AAC output")?;
                if eos {
                    return Ok(true);
                }
            }
        }
    }
    fn finish(&mut self) -> Result<()> {
        if !self.started || self.packets == 0 {
            return Err("No audio was recorded".into());
        }
        let code = unsafe { AMediaMuxer_stop(self.ptr) };
        self.started = false;
        media(code, "Finalize M4A container")
    }
}

pub fn record(shared: Arc<Shared>, path: &Path) -> Result<()> {
    if shared.finishing() {
        return Err("No audio was recorded".into());
    }
    let mut output = Output::create(path)?;
    let input = Input::open(&shared)?;
    let rate = input.rate;
    let codec = Codec::aac(rate)?;
    let mut muxer = Muxer::new(&output)?;
    let mut input = Some(input);
    let mut pcm = VecDeque::<i16>::new();
    let mut samples = [0i16; 960];
    let mut written = 0u64;
    let mut levels = Levels::default();
    let mut eos = false;
    let mut finishing: Option<Instant> = None;
    shared.active();
    loop {
        if shared.cancelled() {
            return Err("Recording was cancelled".into());
        }
        let stopping = shared.finishing();
        let paused = shared.paused.load(Ordering::Acquire);
        if stopping || paused {
            drop(input.take());
        } else {
            if input.is_none() {
                let next = Input::open(&shared)?;
                if next.rate != rate {
                    return Err("Microphone sample rate changed".into());
                }
                input = Some(next);
            }
            let count = input.as_mut().unwrap().read(&mut samples)?;
            pcm.extend(samples[..count].iter().copied());
            if pcm.len() > rate as usize {
                return Err("AAC encoder input stalled".into());
            }
        }
        unsafe {
            if !eos && (!pcm.is_empty() || stopping) {
                let index = AMediaCodec_dequeueInputBuffer(codec.ptr, 0);
                if index >= 0 {
                    let mut capacity = 0;
                    let buffer =
                        AMediaCodec_getInputBuffer(codec.ptr, index as usize, &mut capacity);
                    if buffer.is_null() || capacity < 2 {
                        return Err("AAC input buffer is unavailable".into());
                    }
                    let count = pcm.len().min(capacity / 2).min(4096);
                    let chunk: Vec<i16> = pcm.drain(..count).collect();
                    for (i, sample) in chunk.iter().enumerate() {
                        let bytes = sample.to_le_bytes();
                        buffer.add(i * 2).write(bytes[0]);
                        buffer.add(i * 2 + 1).write(bytes[1]);
                    }
                    let end = stopping && pcm.is_empty();
                    let pts = written.saturating_mul(1_000_000) / u64::from(rate);
                    media(
                        AMediaCodec_queueInputBuffer(
                            codec.ptr,
                            index as usize,
                            0,
                            count * 2,
                            pts,
                            if end {
                                AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM as u32
                            } else {
                                0
                            },
                        ),
                        "Queue AAC input",
                    )?;
                    let peak = levels.push(&chunk, rate as usize);
                    written += count as u64;
                    shared.audio(
                        written,
                        rate,
                        if paused { 0 } else { peak },
                        levels.snapshot(),
                    );
                    if end {
                        eos = true;
                    }
                } else if index != AMEDIACODEC_INFO_TRY_AGAIN_LATER as isize {
                    return Err(format!("Acquire AAC input ({index})"));
                }
            }
        }
        if paused {
            shared.audio(written, rate, 0, levels.snapshot());
        }
        if muxer.drain(&codec)? {
            break;
        }
        if stopping {
            let start = finishing.get_or_insert_with(Instant::now);
            if start.elapsed() > Duration::from_secs(3) {
                return Err("AAC encoder did not finish".into());
            }
        }
        if paused || stopping {
            std::thread::park_timeout(Duration::from_millis(5));
        }
    }
    if shared.cancelled() {
        return Err("Recording was cancelled".into());
    }
    muxer.finish()?;
    output.commit()?;
    Ok(())
}
