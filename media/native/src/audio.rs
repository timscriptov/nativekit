use crate::{
    Cancellation, DecodeOptions, ErrorKind, MediaError, ReadAt, Result,
    source::{Control, Source},
};
use serde::Serialize;
use std::io::{Seek, SeekFrom};
use symphonia::core::{
    audio::{AudioSpec, Channels},
    codecs::audio::{AudioDecoder as Decoder, AudioDecoderOptions},
    codecs::registry::CodecRegistry,
    common::{Limit, Tier},
    formats::{FormatOptions, FormatReader, SeekMode, SeekTo, TrackType, probe::Hint},
    io::{MediaSourceStream, MediaSourceStreamOptions},
    meta::MetadataOptions,
    units::{TimeBase, Timestamp},
};

fn codecs() -> &'static CodecRegistry {
    static CODECS: std::sync::OnceLock<CodecRegistry> = std::sync::OnceLock::new();
    CODECS.get_or_init(|| {
        let mut codecs = CodecRegistry::new();
        symphonia::default::register_enabled_codecs(&mut codecs);
        codecs.register_audio_decoder_at_tier::<symphonia_opus::OpusDecoder>(Tier::Fallback);
        codecs
    })
}

#[derive(Clone, Debug, Serialize)]
pub struct AudioInfo {
    pub track_id: u32,
    pub container: String,
    pub codec: String,
    pub codec_id: String,
    pub sample_rate: u32,
    pub channels: usize,
    /// Positioned channels use the engine's canonical bit order. Other layouts are explicit.
    pub channel_layout: String,
    pub total_frames: Option<u64>,
    pub duration_nanos: Option<u64>,
    /// First available PCM position; some encoders/containers begin with a timestamp gap.
    pub first_frame: u64,
    /// Timestamp/seek uncertainty in PCM frames. One means sample-precise container timing.
    pub position_accuracy_frames: u64,
}
#[derive(Clone, Copy, Debug, Default)]
pub struct AudioRead {
    pub frames: usize,
    pub position_frames: u64,
    pub position_nanos: u64,
    pub end: bool,
}

pub struct AudioDecoder {
    format: Option<Box<dyn FormatReader>>,
    decoder: Box<dyn Decoder>,
    options: DecodeOptions,
    control: Control,
    cancel: Cancellation,
    spec: AudioSpec,
    info: AudioInfo,
    time_base: TimeBase,
    start_ts: Timestamp,
    opus_delay: u64,
    opus_vorbis_order: bool,
    opus_clip_memory: Vec<f32>,
    pcm: Vec<f32>,
    read_at: usize,
    packet_position: u64,
    next_position: u64,
    decoded_end: u64,
    packet_clock: Option<u64>,
    end: bool,
    failure: Option<MediaError>,
}
impl AudioDecoder {
    pub fn open(
        source: Box<dyn ReadAt>,
        options: DecodeOptions,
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
        let mss = MediaSourceStream::new(
            Box::new(source),
            MediaSourceStreamOptions { buffer_len: 65536 },
        );
        let metadata = MetadataOptions::default()
            .limit_tag_bytes(Limit::Maximum(65536))
            .limit_visual_bytes(Limit::Maximum(0));
        let mut format = symphonia::default::get_probe()
            .probe(&Hint::new(), mss, FormatOptions::default(), metadata)
            .map_err(|e| control.error(e))?;
        let track = if let Some(id) = options.track_id {
            format.tracks().iter().find(|t| t.id == id)
        } else {
            format.default_track(TrackType::Audio)
        }
        .ok_or_else(|| MediaError::new(ErrorKind::Unsupported, "No selected audio track"))?;
        let params = track
            .codec_params
            .as_ref()
            .and_then(|p| p.audio())
            .ok_or_else(|| {
                MediaError::new(ErrorKind::Unsupported, "Selected track is not audio")
            })?;
        if params
            .channels
            .as_ref()
            .is_some_and(|c| c.count() > options.maximum_channels)
            || params
                .sample_rate
                .is_some_and(|r| r > options.maximum_sample_rate)
            || params
                .max_frames_per_packet
                .is_some_and(|n| n > options.maximum_packet_frames as u64)
        {
            return Err(MediaError::new(
                ErrorKind::Limit,
                "Audio track exceeds configured limits",
            ));
        }
        let time_base = track.time_base.ok_or_else(|| {
            MediaError::new(ErrorKind::Unsupported, "Audio track has no time base")
        })?;
        let decoder = codecs()
            .make_audio_decoder(params, &AudioDecoderOptions::default())
            .map_err(|e| control.error(e))?;
        // Ogg granules and MP4 sample tables include Opus encoder pre-skip.
        // Matroska packets already carry sample-precise delay/padding trims.
        let opus_delay = if decoder.codec_info().short_name == "opus"
            && format.format_info().short_name != "matroska"
        {
            params
                .extra_data
                .as_deref()
                .filter(|d| d.len() >= 19 && &d[..8] == b"OpusHead")
                .map_or(0, |d| u64::from(u16::from_le_bytes([d[10], d[11]])))
        } else {
            0
        };
        let opus_vorbis_order = decoder.codec_info().short_name == "opus"
            && params
                .extra_data
                .as_deref()
                .is_some_and(|d| d.len() >= 19 && d[18] == 1);
        let info = AudioInfo {
            track_id: track.id,
            container: format.format_info().short_name.to_owned(),
            codec: decoder.codec_info().short_name.to_owned(),
            codec_id: params.codec.to_string(),
            sample_rate: 0,
            channels: 0,
            channel_layout: String::new(),
            total_frames: track.num_frames.map(|n| n.saturating_sub(opus_delay)),
            duration_nanos: track
                .duration
                .and_then(|d| ticks_nanos(d.get(), time_base))
                .map(|n| n.saturating_sub(opus_delay * 1_000_000_000 / 48000)),
            first_frame: 0,
            position_accuracy_frames: 1,
        };
        let start_ts = track.start_ts;
        // Clear demuxer metadata revisions not consumed by this decoding API.
        format.metadata().skip_to_latest();
        let mut value = Self {
            format: Some(format),
            decoder,
            options,
            control,
            cancel,
            spec: AudioSpec::default(),
            info,
            time_base,
            start_ts,
            opus_delay,
            opus_vorbis_order,
            opus_clip_memory: Vec::new(),
            pcm: Vec::new(),
            read_at: 0,
            packet_position: 0,
            next_position: 0,
            decoded_end: 0,
            packet_clock: None,
            end: false,
            failure: None,
        };
        value.fill()?;
        value.next_position = value.packet_position;
        value.info.first_frame = value.packet_position;
        if value.pcm.is_empty() {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Audio track has no decodable frames",
            ));
        }
        Ok(value)
    }
    pub fn info(&self) -> &AudioInfo {
        &self.info
    }
    pub fn cancellation(&self) -> Cancellation {
        self.cancel.clone()
    }
    fn alive(&self) -> Result<()> {
        if self.cancel.is_cancelled() {
            return Err(MediaError::new(
                ErrorKind::Cancelled,
                "Media decoder is cancelled",
            ));
        }
        if let Some(error) = &self.failure {
            return Err(error.clone());
        }
        Ok(())
    }
    fn fill(&mut self) -> Result<()> {
        self.alive()?;
        self.pcm.clear();
        self.read_at = 0;
        for _ in 0..self.options.maximum_packets {
            self.alive()?;
            self.control.packet()?;
            let Some(packet) = self
                .format
                .as_mut()
                .expect("live demuxer")
                .next_packet()
                .map_err(|e| self.control.error(e))?
            else {
                if self.info.total_frames.is_some_and(|n| self.decoded_end < n) {
                    return Err(MediaError::new(
                        ErrorKind::Decode,
                        "Audio ended before its declared frame count",
                    ));
                }
                self.end = true;
                return Ok(());
            };
            self.format
                .as_mut()
                .expect("live demuxer")
                .metadata()
                .skip_to_latest();
            if packet.data.len() > self.options.maximum_packet_bytes {
                return Err(MediaError::new(
                    ErrorKind::Limit,
                    "Encoded packet exceeds limit",
                ));
            }
            if packet.track_id != self.info.track_id {
                continue;
            }
            let audio = self
                .decoder
                .decode(&packet)
                .map_err(|e| self.control.error(e))?;
            if self.cancel.is_cancelled() {
                return Err(MediaError::new(
                    ErrorKind::Cancelled,
                    "Media decoder is cancelled",
                ));
            }
            let spec = audio.spec();
            let channels = spec.channels().count();
            let decoded_frames = audio.frames();
            if channels == 0
                || channels > self.options.maximum_channels
                || !(8000..=self.options.maximum_sample_rate).contains(&spec.rate())
                || decoded_frames > self.options.maximum_packet_frames
            {
                return Err(MediaError::new(
                    ErrorKind::Limit,
                    "Decoded audio exceeds configured limits",
                ));
            }
            if self.info.sample_rate == 0 {
                self.spec = spec.clone();
                self.info.sample_rate = spec.rate();
                self.info.channels = channels;
                self.info.position_accuracy_frames = (u64::from(self.time_base.numer.get())
                    * u64::from(spec.rate()))
                .div_ceil(u64::from(self.time_base.denom.get()))
                .max(1);
                self.info.channel_layout = match spec.channels() {
                    Channels::Positioned(p) => format!("positioned:{:x}", p.bits()),
                    _ => format!("{:?}", spec.channels()),
                };
            } else if spec != &self.spec {
                return Err(MediaError::new(
                    ErrorKind::FormatChanged,
                    "Audio format changed; reopen the track",
                ));
            }
            // A packet's valid duration can be shorter than the transform codec's output
            // block (notably the last MP4/AAC block). Only use sample-precise timebases;
            // coarse container timestamps must not clip rounded-away audio frames.
            let sample_precise = u64::from(self.time_base.numer.get()) * u64::from(spec.rate())
                == u64::from(self.time_base.denom.get());
            let raw_position = timestamp_frames(
                packet.pts,
                self.start_ts,
                self.time_base,
                self.info.sample_rate,
            )?;
            let is_opus = self.info.codec == "opus";
            let skip = if is_opus && sample_precise {
                self.opus_delay
                    .saturating_sub(raw_position)
                    .max(packet.trim_start.get())
                    .min(decoded_frames as u64) as usize
            } else {
                0
            };
            let mut frames = if sample_precise {
                // Opus' decoder returns the complete packet; other codecs apply their
                // packet trims internally. Never trim Vorbis/AAC a second time.
                decoded_frames.saturating_sub(skip).min(
                    (packet.dur.get().min(usize::MAX as u64) as usize)
                        .saturating_sub(if self.opus_delay > 0 { skip } else { 0 }),
                )
            } else {
                decoded_frames
            };
            let candidate = if is_opus {
                let ts = if sample_precise && self.opus_delay == 0 {
                    packet.pts.saturating_add(packet.trim_start)
                } else {
                    packet.pts
                };
                timestamp_frames(ts, self.start_ts, self.time_base, self.info.sample_rate)?
                    .saturating_sub(self.opus_delay)
            } else {
                raw_position
            };
            // Coarse timestamps are quantized independently for each packet. Keep the
            // sample clock continuous within one timebase tick, while preserving real gaps.
            let position = self
                .packet_clock
                .filter(|expected| {
                    self.info.position_accuracy_frames > 1
                        && expected.abs_diff(candidate) <= self.info.position_accuracy_frames
                })
                .unwrap_or(candidate);
            if let Some(total) = self.info.total_frames {
                frames = frames.min(total.saturating_sub(position).min(usize::MAX as u64) as usize);
                if position >= total {
                    self.end = true;
                    return Ok(());
                }
            }
            if frames == 0 && !is_opus {
                continue;
            }
            self.pcm.resize(decoded_frames * channels, 0.0);
            audio.copy_to_slice_interleaved(&mut self.pcm);
            if self.pcm.iter().any(|x| !x.is_finite()) {
                return Err(MediaError::new(
                    ErrorKind::Decode,
                    "Decoded audio contains non-finite samples",
                ));
            }
            if is_opus {
                self.opus_clip_memory.resize(channels, 0.0);
                crate::opus_pcm::soft_clip(&mut self.pcm, &mut self.opus_clip_memory);
            }
            if frames == 0 {
                self.pcm.clear();
                continue;
            }
            if skip > 0 {
                self.pcm.drain(..skip * channels);
            }
            self.pcm.truncate(frames * channels);
            if self.opus_vorbis_order {
                canonical_opus_channels(&mut self.pcm, channels);
            }
            // PCM output is normalized like the common Audio API, without altering encoded input.
            self.pcm.iter_mut().for_each(|x| *x = x.clamp(-1.0, 1.0));
            self.packet_position = position;
            self.decoded_end = self
                .packet_position
                .checked_add(frames as u64)
                .ok_or_else(|| MediaError::new(ErrorKind::Limit, "Decoded timeline overflow"))?;
            self.packet_clock = Some(self.decoded_end);
            return Ok(());
        }
        Err(MediaError::new(
            ErrorKind::Limit,
            "No audio frames within packet scan limit",
        ))
    }
    pub fn read(&mut self, destination: &mut [f32]) -> Result<AudioRead> {
        self.alive()?;
        if !destination.len().is_multiple_of(self.info.channels)
            || destination.len() / self.info.channels > 65536
        {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "PCM destination must contain whole frames, at most 65536",
            ));
        }
        self.control
            .begin(self.options.maximum_io_bytes, self.options.maximum_packets);
        let result = self.read_inner(destination);
        if let Err(error) = &result {
            self.failure = Some(error.clone());
        }
        result
    }
    fn read_inner(&mut self, destination: &mut [f32]) -> Result<AudioRead> {
        if destination.is_empty() {
            return Ok(AudioRead {
                position_frames: self.next_position,
                position_nanos: frames_nanos(self.next_position, self.info.sample_rate),
                end: self.end && self.read_at == self.pcm.len(),
                frames: 0,
            });
        }
        if self.read_at == self.pcm.len() && !self.end {
            self.fill()?;
        }
        let count = destination.len().min(self.pcm.len() - self.read_at);
        if count == 0 {
            return Ok(AudioRead {
                frames: 0,
                position_frames: self.next_position,
                position_nanos: frames_nanos(self.next_position, self.info.sample_rate),
                end: true,
            });
        }
        let position = self
            .packet_position
            .checked_add((self.read_at / self.info.channels) as u64)
            .ok_or_else(|| MediaError::new(ErrorKind::Limit, "Decoded position overflow"))?;
        destination[..count].copy_from_slice(&self.pcm[self.read_at..self.read_at + count]);
        self.read_at += count;
        let frames = count / self.info.channels;
        self.next_position = position
            .checked_add(frames as u64)
            .ok_or_else(|| MediaError::new(ErrorKind::Limit, "Decoded timeline overflow"))?;
        Ok(AudioRead {
            frames,
            position_frames: position,
            position_nanos: frames_nanos(position, self.info.sample_rate),
            end: false,
        })
    }
    /// Accurate demux seek followed by decoding/discarding the packet prefix. Returns the actual
    /// first available frame, which can be later than requested when the track has a timestamp gap.
    /// A failed seek latches its error; continuing would expose an unknown decoder state.
    pub fn seek(&mut self, frame: u64) -> Result<u64> {
        self.alive()?;
        if frame > i64::MAX as u64 {
            return Err(MediaError::new(
                ErrorKind::InvalidInput,
                "Seek frame is too large",
            ));
        }
        self.control
            .begin(self.options.maximum_io_bytes, self.options.maximum_packets);
        let result = self.seek_inner(frame);
        if let Err(error) = &result {
            self.failure = Some(error.clone());
        }
        result
    }
    fn seek_inner(&mut self, requested: u64) -> Result<u64> {
        let frame = self
            .info
            .total_frames
            .map_or(requested, |n| requested.min(n));
        if self.info.total_frames == Some(frame) {
            self.pcm.clear();
            self.read_at = 0;
            self.next_position = frame;
            self.end = true;
            return Ok(frame);
        }
        // MP4/MKV cursors can lose traversal state at EOF. Opus replay must also
        // reset forward-only WebM demuxers without cues before every seek, even
        // when a prefix of the current decoded packet is still pending.
        // Re-probe the same owned stream; no file copy or new host handle.
        if self.end || self.info.codec == "opus" {
            let mut stream = self.format.take().expect("live demuxer").into_inner();
            stream
                .seek(SeekFrom::Start(0))
                .map_err(|e| self.control.error(e.into()))?;
            let metadata = MetadataOptions::default()
                .limit_tag_bytes(Limit::Maximum(65536))
                .limit_visual_bytes(Limit::Maximum(0));
            let format = symphonia::default::get_probe()
                .probe(&Hint::new(), stream, FormatOptions::default(), metadata)
                .map_err(|e| self.control.error(e))?;
            let track = format
                .tracks()
                .iter()
                .find(|t| t.id == self.info.track_id)
                .ok_or_else(|| {
                    MediaError::new(
                        ErrorKind::FormatChanged,
                        "Audio track changed while reopening its demuxer",
                    )
                })?;
            if track.time_base != Some(self.time_base)
                || track.start_ts != self.start_ts
                || track
                    .codec_params
                    .as_ref()
                    .and_then(|p| p.audio())
                    .is_none_or(|p| p.codec.to_string() != self.info.codec_id)
            {
                return Err(MediaError::new(
                    ErrorKind::FormatChanged,
                    "Audio track changed while reopening its demuxer",
                ));
            }
            self.format = Some(format);
        }
        // Stateful transform codecs require packets before the target for overlap/bit reservoirs.
        // Opus entropy/predictor/noise state is not reconstructible from an arbitrary
        // packet with bit-identical PCM. Replay from the beginning until decoder
        // checkpoints are available; normal per-operation IO/packet limits still apply.
        let preroll = if self.info.codec == "opus" {
            0
        } else {
            frame.saturating_sub(8192)
        }
        .saturating_add(self.opus_delay);
        let ticks = u128::from(preroll) * u128::from(self.time_base.denom.get())
            / (u128::from(self.info.sample_rate) * u128::from(self.time_base.numer.get()));
        let timestamp = i128::from(self.start_ts.get())
            + i128::try_from(ticks)
                .map_err(|_| MediaError::new(ErrorKind::Limit, "Seek timestamp overflow"))?;
        let timestamp = i64::try_from(timestamp)
            .map_err(|_| MediaError::new(ErrorKind::Limit, "Seek timestamp overflow"))?;
        self.format
            .as_mut()
            .expect("live demuxer")
            .seek(
                SeekMode::Accurate,
                SeekTo::Timestamp {
                    ts: Timestamp::new(timestamp),
                    track_id: self.info.track_id,
                },
            )
            .map_err(|e| self.control.error(e))?;
        // Recreate codec state as well: AAC reset does not reset its PNS generator.
        // At nonzero seeks, valid synthesized noise may still differ from decoding from zero.
        self.decoder = codecs()
            .make_audio_decoder(self.decoder.codec_params(), &AudioDecoderOptions::default())
            .map_err(|e| self.control.error(e))?;
        self.end = false;
        self.packet_clock = None;
        self.opus_clip_memory.fill(0.0);
        self.pcm.clear();
        self.read_at = 0;
        // Limit total preroll separately from each packet scan, even for hostile timestamps.
        for _ in 0..self.options.maximum_packets {
            self.fill()?;
            if self.end {
                self.next_position = frame;
                return Ok(frame);
            }
            let end = self
                .packet_position
                .saturating_add((self.pcm.len() / self.info.channels) as u64);
            if end <= frame {
                continue;
            }
            let actual = frame.max(self.packet_position);
            self.read_at = ((actual - self.packet_position) as usize) * self.info.channels;
            self.next_position = actual;
            return Ok(actual);
        }
        Err(MediaError::new(
            ErrorKind::Limit,
            "Seek preroll exceeds packet limit",
        ))
    }
}
fn timestamp_frames(
    timestamp: Timestamp,
    start: Timestamp,
    time_base: TimeBase,
    rate: u32,
) -> Result<u64> {
    let ticks = (i128::from(timestamp.get()) - i128::from(start.get())).max(0) as u128;
    let denominator = u128::from(time_base.denom.get());
    let frames = (ticks * u128::from(time_base.numer.get()) * u128::from(rate) + denominator / 2)
        / denominator;
    u64::try_from(frames)
        .map_err(|_| MediaError::new(ErrorKind::Limit, "Decoded timestamp overflow"))
}
fn ticks_nanos(ticks: u64, time_base: TimeBase) -> Option<u64> {
    u64::try_from(
        u128::from(ticks) * u128::from(time_base.numer.get()) * 1_000_000_000
            / u128::from(time_base.denom.get()),
    )
    .ok()
}
fn frames_nanos(frames: u64, rate: u32) -> u64 {
    (u128::from(frames) * 1_000_000_000 / u128::from(rate)).min(u128::from(u64::MAX)) as u64
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn nanosecond_timestamps_round_to_samples_without_losing_a_frame() {
        let nanos = TimeBase::try_new(1, 1_000_000_000).unwrap();
        assert_eq!(
            timestamp_frames(Timestamp::new(21_333_333), Timestamp::ZERO, nanos, 48000).unwrap(),
            1024
        );
        assert_eq!(
            timestamp_frames(Timestamp::new(21_333_334), Timestamp::ZERO, nanos, 48000).unwrap(),
            1024
        );
        let samples = TimeBase::try_new(1, 48000).unwrap();
        assert_eq!(
            timestamp_frames(Timestamp::new(1025), Timestamp::ZERO, samples, 48000).unwrap(),
            1025
        );
        assert_eq!(
            timestamp_frames(Timestamp::new(-1), Timestamp::ZERO, samples, 48000).unwrap(),
            0
        );
    }
}

// symphonia-opus 0.1.3 exposes family-1 planes in Vorbis order. The Media API
// promises the canonical ascending Position bit order, like its other codecs.
fn canonical_opus_channels(pcm: &mut [f32], channels: usize) {
    let order: &[usize] = match channels {
        3 => &[0, 2, 1],
        5 => &[0, 2, 1, 3, 4],
        6 => &[0, 2, 1, 5, 3, 4],
        7 => &[0, 2, 1, 6, 5, 3, 4],
        8 => &[0, 2, 1, 7, 5, 6, 3, 4],
        _ => return,
    };
    for frame in pcm.chunks_exact_mut(channels) {
        let mut original = [0.0; 8];
        original[..channels].copy_from_slice(frame);
        for (destination, &source) in frame.iter_mut().zip(order) {
            *destination = original[source];
        }
    }
}
