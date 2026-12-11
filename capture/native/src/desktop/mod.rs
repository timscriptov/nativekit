//! Linux/Windows capture: actual device sources and codec graphs, polled by one owning worker.
mod devices;
mod encode;
mod fragment;
mod gst;
mod staging;
use crate::{
    Result, Shared,
    levels::Levels,
    timeline::{Timeline, sample_time},
};
use std::{
    ffi::c_int,
    path::Path,
    sync::{Arc, atomic::Ordering},
    time::{Duration, Instant},
};
fn dimensions(sample: &gst::Sample) -> Result<(u32, u32)> {
    let api = sample.api;
    let caps = unsafe { (api.sample_caps)(sample.pointer) };
    if caps.is_null() {
        return Err("Camera sample has no negotiated caps".into());
    }
    let structure = unsafe { (api.structure)(caps, 0) };
    let (mut width, mut height): (c_int, c_int) = (0, 0);
    if structure.is_null()
        || unsafe { (api.get_int)(structure, c"width".as_ptr(), &mut width) } == 0
        || unsafe { (api.get_int)(structure, c"height".as_ptr(), &mut height) } == 0
        || width != 640
        || height != 480
    {
        return Err("Camera did not negotiate the requested 640x480 RGBA frame".into());
    }
    Ok((width as u32, height as u32))
}
fn rotate(width: u32, height: u32, source: &[u8], rotation: u32) -> Result<(u32, u32, Vec<u8>)> {
    let length = crate::pixels::rgba_size(width as usize, height as usize)?;
    if source.len() != length {
        return Err("Truncated RGBA capture frame".into());
    }
    let (w, h) = if rotation % 180 == 0 {
        (width, height)
    } else {
        (height, width)
    };
    let mut output = vec![0; length];
    for y in 0..height {
        for x in 0..width {
            let (ox, oy) = match rotation {
                0 => (x, y),
                90 => (height - 1 - y, x),
                180 => (width - 1 - x, height - 1 - y),
                270 => (y, width - 1 - x),
                _ => return Err("Invalid camera rotation".into()),
            };
            let a = ((y * width + x) * 4) as usize;
            let b = ((oy * w + ox) * 4) as usize;
            output[b..b + 4].copy_from_slice(&source[a..a + 4]);
        }
    }
    Ok((w, h, output))
}
fn rgba(sample: &gst::Sample, rotation: u32) -> Result<(u32, u32, Vec<u8>)> {
    let (width, height) = dimensions(sample)?;
    let api = sample.api;
    let buffer = unsafe { (api.sample_buffer)(sample.pointer) };
    if buffer.is_null() {
        return Err("Camera sample has no buffer".into());
    }
    let meta = unsafe { (api.video_meta)(buffer) };
    if meta.is_null() {
        return gst::mapped(sample, 64 * 1024 * 1024, |bytes| {
            rotate(
                width,
                height,
                bytes
                    .get(..640 * 480 * 4)
                    .ok_or("Truncated RGBA camera frame")?,
                rotation,
            )
        });
    }
    let mut map: gst::Map = unsafe { std::mem::zeroed() };
    let mut pointer: gst::P = std::ptr::null_mut();
    let mut stride = 0;
    if unsafe { (api.meta_map)(meta, 0, &mut map, &mut pointer, &mut stride, 1) } == 0 {
        return Err("Map strided camera RGBA plane".into());
    }
    let result = (|| {
        if pointer.is_null() || stride.unsigned_abs() < (width * 4) {
            return Err("Invalid RGBA camera row stride".into());
        }
        if map.data.is_null() || map.size > 64 * 1024 * 1024 {
            return Err("Mapped camera plane exceeds its budget".into());
        }
        let base = map.data as usize;
        let end = base
            .checked_add(map.size)
            .ok_or("RGBA memory range overflow")?;
        let mut bytes = Vec::with_capacity((width * height * 4) as usize);
        for row in 0..height {
            let offset = i64::from(row) * i64::from(stride);
            let address = (pointer as usize)
                .checked_add_signed(
                    isize::try_from(offset).map_err(|_| "RGBA row offset overflow")?,
                )
                .ok_or("RGBA address overflow")?;
            if address < base
                || address
                    .checked_add((width * 4) as usize)
                    .is_none_or(|last| last > end)
            {
                return Err("Camera row lies outside mapped memory".into());
            }
            bytes.extend_from_slice(unsafe {
                std::slice::from_raw_parts(address as *const u8, (width * 4) as usize)
            });
        }
        rotate(width, height, &bytes, rotation)
    })();
    unsafe {
        (api.meta_unmap)(meta, 0, &mut map);
    }
    result
}
fn audio_sample(sample: &gst::Sample) -> Result<Vec<i16>> {
    gst::mapped(sample, 48000 * 2, |bytes| {
        if bytes.is_empty() || bytes.len() % 2 != 0 {
            return Err("Invalid mono S16LE microphone packet".into());
        }
        Ok(bytes
            .chunks_exact(2)
            .map(|p| i16::from_le_bytes([p[0], p[1]]))
            .collect())
    })
}

pub(super) fn run(owner: Arc<Shared>, kind: u32, path: &Path, _rear: bool) -> Result<()> {
    if owner.finishing() {
        return if owner.cancelled() {
            Ok(())
        } else {
            Err("Recording finished before input opened".into())
        };
    }
    let staging = if kind == 0 {
        None
    } else {
        Some(staging::Staging::new(path)?)
    };
    let input = devices::Input::open(kind != 1, kind != 0)?;
    run_input(owner, kind, input, staging)
}
fn run_input(
    owner: Arc<Shared>,
    kind: u32,
    input: devices::Input,
    mut staging: Option<staging::Staging>,
) -> Result<()> {
    if owner.cancelled() {
        return Ok(());
    }
    let orientation = owner.rotation.load(Ordering::Acquire) as u32;
    let mut encoder = if kind == 0 {
        None
    } else {
        let codecs = encode::for_owner(&owner)?;
        if codecs.aac.is_empty() {
            return Err(codecs.audio_error.clone());
        }
        if kind == 2 && codecs.h264.is_empty() {
            return Err(codecs.video_error.clone());
        }
        let (w, h) = if orientation % 180 == 0 {
            (640, 480)
        } else {
            (480, 640)
        };
        Some(encode::Encoder::open(
            &codecs.aac,
            if kind == 2 { Some(&codecs.h264) } else { None },
            w,
            h,
        )?)
    };
    let mut timeline = Timeline::new(0);
    let mut paused = owner.paused.load(Ordering::Acquire);
    if paused {
        timeline.set_paused(0, true)?;
    }
    let mut levels = Levels::default();
    let (mut audio_end, mut video_end) = (0i64, 0i64);
    let (mut audio_raw, mut video_raw) = (None, None);
    let mut last_audio_start = None;
    let (mut last_audio, mut last_video) = (Instant::now(), Instant::now());
    let mut clock_ready = false;
    while !owner.finishing() {
        input.pipeline.api.bus(input.pipeline.pointer)?;
        let now = match input.pipeline.api.running_us(input.pipeline.pointer) {
            Ok(value) => {
                clock_ready = true;
                value
            }
            Err(_error) if !clock_ready && last_audio.elapsed() < Duration::from_secs(5) => {
                std::thread::sleep(Duration::from_millis(2));
                continue;
            }
            Err(error) => return Err(error),
        };
        let next = owner.paused.load(Ordering::Acquire);
        if next != paused {
            timeline.set_paused(now, next)?;
            paused = next;
        }
        if let Some(encoder) = encoder.as_mut() {
            encoder.drain(&mut staging.as_mut().unwrap().file, 0)?;
        }
        if let Some(sink) = input.audio.as_ref() {
            if let Some(sample) = gst::pull(sink, 5_000_000) {
                last_audio = Instant::now();
                let raw = sample.api.sample_us(sample.pointer)?;
                if last_audio_start.is_some_and(|last| raw <= last) {
                    return Err("Microphone running timestamps are not increasing".into());
                }
                last_audio_start = Some(raw);
                let pcm = audio_sample(&sample)?;
                let end = sample_time(raw, pcm.len() as u64, 48000)?;
                audio_raw = Some(end);
                let mut offset = 0;
                while offset < pcm.len() {
                    let span = timeline.audio_span(raw, offset, pcm.len(), 48000, 2048)?;
                    offset = span.offset + span.frames;
                    let Some(time) = span.time else { break };
                    let kept = &pcm[span.offset..offset];
                    let mut bytes = Vec::with_capacity(kept.len() * 2);
                    for value in kept {
                        bytes.extend_from_slice(&value.to_le_bytes());
                    }
                    encoder
                        .as_mut()
                        .ok_or("Missing microphone encoder")?
                        .audio(&bytes, time.us)?;
                    let peak = levels.push(kept, 48000);
                    audio_end = audio_end.max(sample_time(time.us, kept.len() as u64, 48000)?);
                    owner.movie(
                        (audio_end.max(video_end) / 1000) as u64,
                        peak,
                        levels.snapshot(),
                    );
                }
                owner.active();
            }
        }
        if let Some(sink) = input.video.as_ref() {
            if let Some(sample) = gst::pull(sink, if kind == 0 { 10_000_000 } else { 0 }) {
                last_video = Instant::now();
                let raw = sample.api.sample_us(sample.pointer)?;
                if video_raw.is_some_and(|last| raw <= last) {
                    return Err("Camera running timestamps are not increasing".into());
                }
                video_raw = Some(raw);
                let rotation = owner.rotation.load(Ordering::Acquire) as u32;
                if kind == 2 && rotation != orientation {
                    return Err("Recording orientation is fixed for this session".into());
                }
                let (w, h, bytes) = rgba(&sample, rotation)?;
                if kind == 2 {
                    if let Some(time) = timeline.map(raw)? {
                        encoder.as_mut().unwrap().video(&bytes, time.us)?;
                        video_end = video_end.max(time.us + 1_000_000 / 30);
                        owner.movie(
                            (audio_end.max(video_end) / 1000) as u64,
                            levels.peak(),
                            levels.snapshot(),
                        );
                    }
                }
                owner.image(w, h, bytes)?;
                owner.active();
            }
        }
        if (input.audio.is_some() && last_audio.elapsed() > Duration::from_secs(5))
            || (input.video.is_some() && last_video.elapsed() > Duration::from_secs(5))
        {
            return Err("Capture device stopped delivering timestamped input".into());
        }
        let before = match (audio_raw, video_raw) {
            (Some(a), Some(v)) => a.min(v),
            (Some(a), None) if kind == 1 => a,
            (None, Some(v)) if kind == 0 => v,
            _ => 0,
        };
        timeline.reclaim(before)?;
        if kind == 0 {
            std::thread::sleep(Duration::from_millis(2));
        }
    }
    drop(input);
    if owner.cancelled() {
        return Ok(());
    }
    let Some(mut encoder) = encoder else {
        return Ok(());
    };
    if audio_end == 0 || (kind == 2 && video_end == 0) {
        return Err("Recording finished before any active input was captured".into());
    }
    encoder.end()?;
    let deadline = Instant::now() + Duration::from_secs(10);
    while !encoder.ended() {
        if owner.cancelled() {
            return Ok(());
        }
        encoder.drain(&mut staging.as_mut().unwrap().file, 5_000_000)?;
        if Instant::now() >= deadline {
            return Err("Capture encoder/container drain timed out".into());
        }
    }
    encoder.validate_finished(&mut staging.as_mut().unwrap().file)?;
    drop(encoder);
    if owner.cancelled() {
        return Ok(());
    }
    publish(&owner, staging.as_mut().unwrap())?;
    Ok(())
}
fn publish(owner: &Shared, staging: &mut staging::Staging) -> Result<bool> {
    staging.prepare()?;
    let _publication = crate::lock(&owner.publication);
    if owner.cancelled() {
        return Ok(false);
    }
    staging.publish()?;
    owner.command.store(crate::COMMITTED, Ordering::Release);
    Ok(true)
}
fn json(value: &str) -> String {
    let mut out = String::from("\"");
    for c in value.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            c if c < ' ' => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}
pub(super) fn capabilities() -> Result<([u64; 8], String)> {
    let api = gst::api()?;
    let devices = devices::enumerate()?;
    let cameras = devices
        .iter()
        .filter(|d| d.class.starts_with("Video/Source"))
        .count();
    let microphones = devices
        .iter()
        .filter(|d| d.class.starts_with("Audio/Source"))
        .count();
    let codecs = encode::codecs();
    let photo = cameras > 0
        && [
            "decodebin",
            "videoconvert",
            "videoscale",
            "videorate",
            "appsink",
        ]
        .into_iter()
        .all(|name| api.has(name));
    let audio = microphones > 0 && !codecs.aac.is_empty() && api.has("audioresample");
    let video = photo && audio && !codecs.h264.is_empty();
    let flags = (photo as u64)
        | ((audio as u64) << 1)
        | ((video as u64) << 2)
        | ((audio as u64) << 3)
        | ((video as u64) << 4);
    let mut manifest = format!(
        "{{\"abi\":1,\"backend\":\"gstreamer\",\"gstVersion\":{},\"cameraCount\":{cameras},\"microphoneCount\":{microphones},\"flags\":{flags},\"aac\":{},\"h264\":{},\"audioProbeError\":{},\"videoProbeError\":{},\"container\":\"fragmented-mp4\",\"preview\":\"RGBA 640x480 30fps\",\"audio\":\"S16LE mono 48000Hz\",\"deviceProbe\":\"enumerated-not-opened\",\"encoderProbe\":\"real-packet-and-mux\",\"sharedClock\":true,\"pauseBeforeEncoding\":true,\"flip\":false,\"devices\":[",
        json(&api.version_text()),
        json(&codecs.aac),
        json(&codecs.h264),
        json(&codecs.audio_error),
        json(&codecs.video_error)
    );
    for (index, device) in devices.iter().enumerate() {
        if index != 0 {
            manifest.push(',');
        }
        manifest.push_str(&format!(
            "{{\"name\":{},\"class\":{},\"caps\":{}}}",
            json(&device.name),
            json(&device.class),
            json(&device.caps)
        ));
    }
    manifest.push_str("]}");
    Ok((
        [1, flags, cameras as u64, microphones as u64, 0, 0, 0, 0],
        manifest,
    ))
}
#[cfg(test)]
mod tests;
