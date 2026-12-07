use super::codec::{Codec, Muxer, media};
use crate::packets::Track;
use crate::{Result, Shared, levels::Levels, output::Output};
use ndk_sys::*;
use std::{
    collections::VecDeque,
    path::Path,
    ptr,
    sync::{Arc, atomic::Ordering},
    time::{Duration, Instant},
};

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
pub(super) struct Input {
    stream: *mut AAudioStream,
    pub(super) rate: u32,
    started: bool,
    origin_us: Option<i64>,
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
    pub(super) fn open(owner: &Shared) -> Result<Self> {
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
                origin_us: None,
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
    pub(super) fn read_timed(
        &mut self,
        buffer: &mut [i16],
        owner: &Shared,
    ) -> Result<(usize, i64)> {
        let count = self.read(buffer)?;
        let completed = super::codec::monotonic_us()?;
        if count == 0 {
            return Ok((0, completed));
        }
        let after = unsafe { AAudioStream_getFramesRead(self.stream) };
        if after < count as i64 {
            return Err("Invalid microphone frame position".into());
        }
        if self.origin_us.is_none() {
            // Prefer the hardware capture clock. Some input backends have no timestamp support.
            for _ in 0..6 {
                let (mut position, mut ns) = (0, 0);
                let code =
                    unsafe { AAudioStream_getTimestamp(self.stream, 1, &mut position, &mut ns) };
                if code == 0 && position >= 0 && ns > 0 {
                    let origin = i128::from(ns) / 1000
                        - i128::from(position) * 1_000_000 / i128::from(self.rate);
                    self.origin_us =
                        Some(i64::try_from(origin).map_err(|_| "Microphone clock overflow")?);
                    break;
                }
                if code == AAUDIO_ERROR_UNIMPLEMENTED || owner.finishing() {
                    break;
                }
                std::thread::park_timeout(Duration::from_millis(5));
            }
            if self.origin_us.is_none() {
                let origin =
                    i128::from(completed) - i128::from(after) * 1_000_000 / i128::from(self.rate);
                self.origin_us =
                    Some(i64::try_from(origin).map_err(|_| "Microphone clock overflow")?);
            }
        }
        let first = crate::timeline::sample_time(
            self.origin_us.unwrap(),
            (after - count as i64) as u64,
            self.rate,
        )?;
        Ok((count, first))
    }
    pub(super) fn read(&mut self, buffer: &mut [i16]) -> Result<usize> {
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
pub fn record(shared: Arc<Shared>, path: &Path) -> Result<()> {
    if shared.finishing() {
        return Err("No audio was recorded".into());
    }
    let mut output = Output::create(path)?;
    let input = Input::open(&shared)?;
    let rate = input.rate;
    let codec = Codec::aac(rate)?;
    let mut muxer = Muxer::new(&output, false, None)?;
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
        if muxer.drain(&codec, Track::Audio, |pts, _| Ok((pts >= 0).then_some(pts)))? {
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
