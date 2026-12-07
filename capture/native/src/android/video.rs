use super::{
    audio::Input,
    camera::Camera,
    codec::{Codec, Muxer, VideoEncoder, media, monotonic_us},
};
use crate::{
    Result, Shared,
    levels::Levels,
    output::Output,
    packets::Track,
    timeline::{Timeline, VideoGate, sample_time},
};
use ndk_sys::*;
use std::{
    collections::VecDeque,
    path::Path,
    sync::{Arc, atomic::Ordering},
    time::{Duration, Instant},
};

// Camera must disconnect from the input surface before the encoder and surface are released.
struct Devices {
    camera: Option<Camera>,
    encoder: VideoEncoder,
}
struct Chunk {
    start: i64,
    data: Vec<i16>,
    offset: usize,
}
#[derive(Default)]
struct Pcm {
    chunks: VecDeque<Chunk>,
    frames: usize,
}
impl Pcm {
    fn push(&mut self, start: i64, samples: &[i16], rate: u32) -> Result<()> {
        if self.frames + samples.len() > rate as usize {
            return Err("Audio encoder input stalled".into());
        }
        if !samples.is_empty() {
            self.frames += samples.len();
            self.chunks.push_back(Chunk {
                start,
                data: samples.to_vec(),
                offset: 0,
            });
        }
        Ok(())
    }
    fn oldest(&self, rate: u32, now: i64) -> Result<i64> {
        self.chunks
            .front()
            .map(|c| sample_time(c.start, c.offset as u64, rate))
            .unwrap_or(Ok(now))
    }
    fn feed(
        &mut self,
        codec: &Codec,
        timeline: &Timeline,
        rate: u32,
        stopping: bool,
        written: &mut u64,
        levels: &mut Levels,
        last_us: &mut i64,
    ) -> Result<bool> {
        for _ in 0..8 {
            let ready = loop {
                let Some(chunk) = self.chunks.front_mut() else {
                    break None;
                };
                let span =
                    timeline.audio_span(chunk.start, chunk.offset, chunk.data.len(), rate, 4096)?;
                self.frames -= span.offset - chunk.offset;
                chunk.offset = span.offset;
                if span.frames == 0 {
                    self.chunks.pop_front();
                } else {
                    break Some(span);
                }
            };
            if ready.is_none() && !stopping {
                return Ok(false);
            }
            let index = unsafe { AMediaCodec_dequeueInputBuffer(codec.ptr, 0) };
            if index == AMEDIACODEC_INFO_TRY_AGAIN_LATER as isize {
                return Ok(false);
            }
            if index < 0 {
                return Err(format!("Acquire AAC input ({index})"));
            }
            if self.chunks.is_empty() {
                media(
                    unsafe {
                        AMediaCodec_queueInputBuffer(
                            codec.ptr,
                            index as usize,
                            0,
                            0,
                            (*last_us).max(0) as u64,
                            AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM as u32,
                        )
                    },
                    "Finish AAC input",
                )?;
                return Ok(true);
            }
            let chunk = self.chunks.front_mut().unwrap();
            let span = ready.ok_or("Missing PCM span")?;
            let stamp = span.time.ok_or("Missing audio timestamp")?;
            let mut capacity = 0;
            let buffer =
                unsafe { AMediaCodec_getInputBuffer(codec.ptr, index as usize, &mut capacity) };
            if buffer.is_null() || capacity < 2 {
                return Err("AAC input buffer is unavailable".into());
            }
            let count = span.frames.min(capacity / 2);
            let samples = &chunk.data[chunk.offset..chunk.offset + count];
            for (i, sample) in samples.iter().enumerate() {
                let bytes = sample.to_le_bytes();
                unsafe {
                    buffer.add(i * 2).write(bytes[0]);
                    buffer.add(i * 2 + 1).write(bytes[1]);
                }
            }
            media(
                unsafe {
                    AMediaCodec_queueInputBuffer(
                        codec.ptr,
                        index as usize,
                        0,
                        count * 2,
                        stamp.us as u64,
                        0,
                    )
                },
                "Queue timed AAC input",
            )?;
            levels.push(samples, rate as usize);
            *written += count as u64;
            *last_us = (*last_us).max(sample_time(stamp.us, count as u64, rate)?);
            chunk.offset += count;
            self.frames -= count;
        }
        Ok(false)
    }
}

pub fn record(shared: Arc<Shared>, path: &Path, rear: bool) -> Result<()> {
    if shared.finishing() {
        return Err("No video was recorded".into());
    }
    let mut output = Output::create(path)?;
    let camera = Camera::open(rear, true)?;
    let (width, height) = camera.dimensions();
    let encoder = VideoEncoder::new(width, height)?;
    let orientation = camera.orientation(shared.rotation.load(Ordering::Acquire) as u32);
    let mut devices = Devices {
        camera: Some(camera),
        encoder,
    };
    let start = monotonic_us()?;
    let mut timeline = Timeline::new(start);
    devices
        .camera
        .as_mut()
        .unwrap()
        .start(Some(devices.encoder.surface()))?;
    if shared.finishing() {
        return Err("No video was recorded".into());
    }
    let input = Input::open(&shared)?;
    let rate = input.rate;
    let codec = Codec::aac(rate)?;
    let mut muxer = Muxer::new(&output, true, Some(orientation))?;
    let mut input = Some(input);
    let mut gate = VideoGate::default();
    let mut pcm = Pcm::default();
    let mut levels = Levels::default();
    let (mut samples, mut written) = ([0i16; 960], 0u64);
    let (mut audio_input_eos, mut video_input_eos, mut audio_eos, mut video_eos) =
        (false, false, false, false);
    let (mut last_audio_us, mut last_video_us) = (0i64, 0i64);
    let mut last_audio_packet = None;
    let (mut last_mic, mut last_video) = (Instant::now(), Instant::now());
    let mut last_keyframe_progress = Instant::now();
    let mut last_preview = Instant::now() - Duration::from_secs(1);
    let mut finishing: Option<Instant> = None;
    shared.active();
    loop {
        if shared.cancelled() {
            return Err("Recording was cancelled".into());
        }
        let stopping = shared.finishing();
        let paused = shared.paused.load(Ordering::Acquire);
        let now = monotonic_us()?;
        if !stopping && paused != timeline.paused() {
            timeline.set_paused(now, paused)?;
            if !paused {
                devices.encoder.request_keyframe()?;
                last_keyframe_progress = Instant::now();
                last_mic = Instant::now();
            }
        }
        if stopping || paused {
            drop(input.take());
        }
        if stopping && !video_input_eos {
            drop(devices.camera.take());
            devices.encoder.finish_input()?;
            video_input_eos = true;
        }
        if !stopping && !paused {
            if input.is_none() {
                let next = Input::open(&shared)?;
                if next.rate != rate {
                    return Err("Microphone sample rate changed".into());
                }
                input = Some(next);
            }
            let (count, raw) = input.as_mut().unwrap().read_timed(&mut samples, &shared)?;
            if count > 0 {
                pcm.push(raw, &samples[..count], rate)?;
                last_mic = Instant::now();
            }
        }
        if !audio_input_eos {
            audio_input_eos = pcm.feed(
                &codec,
                &timeline,
                rate,
                stopping,
                &mut written,
                &mut levels,
                &mut last_audio_us,
            )?;
        }
        if !audio_eos {
            audio_eos = muxer.drain(&codec, Track::Audio, |pts, _| {
                if pts < 0 {
                    return Ok(None);
                }
                if last_audio_packet.is_some_and(|last| pts < last) {
                    return Err("AAC encoder reordered timestamps".into());
                }
                last_audio_packet = Some(pts);
                Ok(Some(pts))
            })?;
        }
        if !video_eos {
            video_eos = muxer.drain(&devices.encoder.codec, Track::Video, |pts, flags| {
                last_video = Instant::now();
                let time = gate.map(
                    &timeline,
                    pts,
                    flags & AMEDIACODEC_BUFFER_FLAG_KEY_FRAME as u32 != 0,
                )?;
                if let Some(time) = time {
                    last_video_us = last_video_us.max(time);
                    last_keyframe_progress = Instant::now();
                }
                Ok(time)
            })?;
        }
        shared.movie(
            last_audio_us.max(last_video_us).max(0) as u64 / 1000,
            if paused { 0 } else { levels.peak() },
            levels.snapshot(),
        );
        if audio_eos && video_eos {
            break;
        }
        if (audio_eos || video_eos) && !stopping {
            return Err("Encoder stopped before recording finished".into());
        }
        if !stopping {
            if !paused && last_mic.elapsed() > Duration::from_secs(3) {
                return Err("Microphone stopped supplying samples".into());
            }
            if !paused && last_keyframe_progress.elapsed() > Duration::from_secs(3) {
                return Err("Video encoder supplied no synchronized keyframes".into());
            }
            if last_video.elapsed() > Duration::from_secs(3) {
                return Err("Camera stopped supplying encoded frames".into());
            }
            if last_preview.elapsed() >= Duration::from_millis(40) {
                devices
                    .camera
                    .as_mut()
                    .ok_or("Camera is closed")?
                    .publish(&shared)?;
                last_preview = Instant::now();
            }
        } else if finishing.get_or_insert_with(Instant::now).elapsed() > Duration::from_secs(3) {
            return Err("Recording encoders did not finish".into());
        }
        let floor = pcm.oldest(rate, now)?.min(gate.last_raw().unwrap_or(start));
        timeline.reclaim(floor)?;
        if paused || stopping {
            std::thread::park_timeout(Duration::from_millis(5));
        }
    }
    if shared.cancelled() {
        return Err("Recording was cancelled".into());
    }
    if written == 0 {
        return Err("No audio was recorded".into());
    }
    muxer.finish()?;
    output.commit()?;
    Ok(())
}
