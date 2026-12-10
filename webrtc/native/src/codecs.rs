//! Internal realtime codec seam. Source-built libopus and OpenH264; no downloaded codec binaries.
use crate::{backend, failure, Result};
use bytes::Bytes;
use openh264::{
    encoder::{BitRate, Encoder, EncoderConfig, FrameRate, IntraFramePeriod, Profile},
    formats::{RgbaSliceU8, YUVBuffer, YUVSource},
};
use std::{
    collections::{BTreeMap, VecDeque},
    time::{Duration, Instant},
};
use webrtc::{media::Sample, rtp::packet::Packet};
const MAX_DIM: usize = 1920;
const MAX_AUDIO: usize = 5760;
pub enum Sender {
    Audio {
        encoder: opus::Encoder,
        pending: Vec<f32>,
    },
    Video {
        encoder: Encoder,
        width: usize,
        height: usize,
        fps: u32,
        frames: u64,
        previous: Option<Instant>,
    },
}
impl Sender {
    pub fn audio() -> Result<Self> {
        let mut encoder =
            opus::Encoder::new(48000, opus::Channels::Stereo, opus::Application::Voip)
                .map_err(backend)?;
        encoder
            .set_bitrate(opus::Bitrate::Bits(64000))
            .map_err(backend)?;
        Ok(Self::Audio {
            encoder,
            pending: Vec::with_capacity(1920),
        })
    }
    pub fn video(width: usize, height: usize, fps: u32) -> Result<Self> {
        if width == 0
            || height == 0
            || width > MAX_DIM
            || height > MAX_DIM
            || width % 2 != 0
            || height % 2 != 0
            || !(1..=60).contains(&fps)
        {
            return Err(failure(
                "Configuration",
                "H264 video dimensions must be bounded and even",
            ));
        }
        let config = EncoderConfig::new()
            .bitrate(BitRate::from_bps(1_500_000))
            .max_frame_rate(FrameRate::from_hz(fps as f32))
            .profile(Profile::Baseline)
            .intra_frame_period(IntraFramePeriod::from_num_frames(fps * 2))
            .num_threads(1)
            .debug(false);
        let encoder = Encoder::with_api_config(openh264::OpenH264API::from_source(), config)
            .map_err(backend)?;
        Ok(Self::Video {
            encoder,
            width,
            height,
            fps,
            frames: 0,
            previous: None,
        })
    }
    pub fn pcm(&mut self, values: &[f32], channels: usize) -> Result<Vec<Sample>> {
        let Self::Audio { encoder, pending } = self else {
            return Err(failure("Configuration", "Track does not accept PCM"));
        };
        if !(1..=2).contains(&channels)
            || values.is_empty()
            || values.len() % channels != 0
            || values.len() > 4800 * channels
            || values.iter().any(|v| !v.is_finite())
        {
            return Err(failure("Configuration", "Invalid bounded PCM block"));
        }
        let mut output = Vec::with_capacity(5);
        let mut packet = [0u8; 4000];
        for frame in values.chunks_exact(channels) {
            pending.push(frame[0].clamp(-1., 1.));
            pending.push(frame[if channels == 1 { 0 } else { 1 }].clamp(-1., 1.));
            if pending.len() == 1920 {
                let size = encoder
                    .encode_float(pending, &mut packet)
                    .map_err(backend)?;
                pending.clear();
                output.push(Sample {
                    data: Bytes::copy_from_slice(&packet[..size]),
                    duration: Duration::from_millis(20),
                    ..Default::default()
                });
            }
        }
        Ok(output)
    }
    pub fn rgba(
        &mut self,
        rgba: &[u8],
        width: usize,
        height: usize,
        maximum: usize,
    ) -> Result<Option<Sample>> {
        let Self::Video {
            encoder,
            width: max_w,
            height: max_h,
            fps,
            frames,
            previous,
        } = self
        else {
            return Err(failure("Configuration", "Track does not accept RGBA"));
        };
        if width == 0
            || height == 0
            || width > *max_w
            || height > *max_h
            || width % 2 != 0
            || height % 2 != 0
            || rgba.len() != width * height * 4
        {
            return Err(failure(
                "Configuration",
                "Invalid RGBA dimensions for this sender",
            ));
        }
        if *frames % (*fps as u64 * 2) == 0 {
            encoder.force_intra_frame();
        }
        *frames += 1;
        let yuv = YUVBuffer::from_rgba8_source(RgbaSliceU8::new(rgba, (width, height)));
        let frame = encoder.encode(&yuv).map_err(backend)?;
        let mut data = Vec::new();
        frame.write_vec(&mut data);
        if data.len() > maximum {
            return Err(failure(
                "Limit",
                "Encoded H264 access unit exceeds its bound",
            ));
        }
        Ok(if data.is_empty() {
            None
        } else {
            let now = Instant::now();
            let duration = previous
                .replace(now)
                .map(|at| now.saturating_duration_since(at))
                .unwrap_or_else(|| Duration::from_nanos(1_000_000_000 / (*fps as u64)))
                .clamp(Duration::from_micros(1), Duration::from_secs(1));
            Some(Sample {
                data: Bytes::from(data),
                duration,
                ..Default::default()
            })
        })
    }
    pub fn keyframe(&mut self) {
        if let Self::Video { encoder, .. } = self {
            encoder.force_intra_frame();
        }
    }
}
pub struct AudioBlock {
    pub samples: Vec<f32>,
    pub timestamp: u64,
    pub dropped: u64,
}
pub struct VideoFrame {
    pub rgba: Vec<u8>,
    pub width: usize,
    pub height: usize,
    pub timestamp: u64,
}
pub enum Receiver {
    Audio {
        decoder: opus::Decoder,
        blocks: VecDeque<AudioBlock>,
        last_sequence: Option<u16>,
        dropped: u64,
        clock: Clock,
    },
    Video {
        decoder: openh264::decoder::Decoder,
        packets: BTreeMap<u16, Packet>,
        expected: Option<u16>,
        timestamp: Option<u32>,
        access: Vec<u8>,
        fu: bool,
        approved_sps: bool,
        latest: Option<VideoFrame>,
        maximum: usize,
        clock: Clock,
    },
    Encoded,
}
#[derive(Default)]
pub struct Clock {
    previous: Option<u32>,
    ticks: u64,
}
impl Clock {
    fn nanos(&mut self, stamp: u32, rate: u64) -> u64 {
        if let Some(previous) = self.previous {
            let delta = stamp.wrapping_sub(previous);
            if delta < 0x80000000 {
                self.ticks = self.ticks.saturating_add(delta as u64)
            }
        }
        self.previous = Some(stamp);
        self.ticks.saturating_mul(1_000_000_000) / rate
    }
}
impl Receiver {
    pub fn new(mime: &str, maximum: usize) -> Result<Self> {
        match mime.to_ascii_lowercase().as_str() {
            "audio/opus" => Ok(Self::Audio {
                decoder: opus::Decoder::new(48000, opus::Channels::Stereo).map_err(backend)?,
                blocks: VecDeque::new(),
                last_sequence: None,
                dropped: 0,
                clock: Clock::default(),
            }),
            "video/h264" => Ok(Self::Video {
                decoder: openh264::decoder::Decoder::new().map_err(backend)?,
                packets: BTreeMap::new(),
                expected: None,
                timestamp: None,
                access: Vec::with_capacity(65536),
                fu: false,
                approved_sps: false,
                latest: None,
                maximum,
                clock: Clock::default(),
            }),
            _ => Ok(Self::Encoded),
        }
    }
    pub fn push(&mut self, packet: Packet) -> Result<()> {
        match self {
            Self::Encoded => Ok(()),
            Self::Audio {
                decoder,
                blocks,
                last_sequence,
                dropped,
                clock,
            } => {
                if let Some(last) = last_sequence {
                    let gap = packet.header.sequence_number.wrapping_sub(*last);
                    if gap == 0 || gap >= 0x8000 {
                        return Ok(());
                    }
                    if gap > 1 {
                        *dropped = dropped.saturating_add((gap as u64 - 1) * 960);
                    }
                }
                *last_sequence = Some(packet.header.sequence_number);
                let mut samples = vec![0f32; MAX_AUDIO * 2];
                let frames = decoder
                    .decode_float(&packet.payload, &mut samples, false)
                    .map_err(backend)?;
                samples.truncate(frames * 2);
                while blocks.len() >= 4 {
                    if let Some(old) = blocks.pop_front() {
                        *dropped = dropped.saturating_add(old.samples.len() as u64 / 2)
                    }
                }
                blocks.push_back(AudioBlock {
                    samples,
                    timestamp: clock.nanos(packet.header.timestamp, 48000),
                    dropped: *dropped,
                });
                Ok(())
            }
            Self::Video {
                decoder,
                packets,
                expected,
                timestamp,
                access,
                fu,
                approved_sps,
                latest,
                maximum,
                clock,
            } => {
                let sequence = packet.header.sequence_number;
                if let Some(next) = *expected {
                    let delta = sequence.wrapping_sub(next);
                    if delta >= 0x8000 {
                        return Ok(());
                    }
                    if delta > 64 {
                        packets.clear();
                        *expected = Some(sequence);
                        access.clear();
                        *fu = false;
                        *timestamp = None;
                    }
                }
                if expected.is_none() {
                    *expected = Some(sequence)
                }
                packets.insert(sequence, packet);
                if packets.len() > 32 {
                    let next = *expected;
                    let closest = packets
                        .keys()
                        .copied()
                        .min_by_key(|s| s.wrapping_sub(next.unwrap_or(*s)));
                    *expected = closest;
                    access.clear();
                    *fu = false;
                    *timestamp = None;
                }
                while let Some(next) = *expected {
                    let Some(packet) = packets.remove(&next) else {
                        break;
                    };
                    *expected = Some(next.wrapping_add(1));
                    if timestamp.is_some_and(|t| t != packet.header.timestamp) {
                        access.clear();
                        *fu = false;
                    }
                    *timestamp = Some(packet.header.timestamp);
                    if let Err(error) =
                        append_h264(access, fu, &packet.payload, *maximum, approved_sps)
                    {
                        access.clear();
                        *fu = false;
                        return Err(error);
                    }
                    if packet.header.marker {
                        if !*fu && *approved_sps && !access.is_empty() {
                            if let Some(yuv) = decoder.decode(access).map_err(backend)? {
                                let (w, h) = yuv.dimensions();
                                if w > MAX_DIM || h > MAX_DIM {
                                    return Err(failure(
                                        "Limit",
                                        "Decoded H264 frame exceeded its validated SPS bound",
                                    ));
                                }
                                let mut rgba = vec![0; w * h * 4];
                                yuv.write_rgba8(&mut rgba);
                                *latest = Some(VideoFrame {
                                    rgba,
                                    width: w,
                                    height: h,
                                    timestamp: clock.nanos(packet.header.timestamp, 90000),
                                });
                            }
                        }
                        access.clear();
                        *fu = false;
                    }
                }
                Ok(())
            }
        }
    }
    pub fn audio_ref(&self) -> Option<&AudioBlock> {
        if let Self::Audio { blocks, .. } = self {
            blocks.front()
        } else {
            None
        }
    }
    pub fn drop_audio(&mut self) {
        if let Self::Audio { blocks, .. } = self {
            blocks.pop_front();
        }
    }
    pub fn video_ref(&self) -> Option<&VideoFrame> {
        if let Self::Video { latest, .. } = self {
            latest.as_ref()
        } else {
            None
        }
    }
    pub fn drop_video(&mut self) {
        if let Self::Video { latest, .. } = self {
            *latest = None;
        }
    }
}
fn nal(output: &mut Vec<u8>, bytes: &[u8], maximum: usize, approved: &mut bool) -> Result<()> {
    if bytes.is_empty() {
        return Err(failure("Backend", "Empty H264 NAL"));
    }
    if bytes[0] & 31 == 7 {
        validate_sps(&bytes[1..])?;
        *approved = true;
    }
    if output.len().saturating_add(bytes.len() + 4) > maximum {
        return Err(failure("Limit", "H264 assembly exceeded its bound"));
    }
    output.extend_from_slice(&[0, 0, 0, 1]);
    output.extend_from_slice(bytes);
    Ok(())
}
fn append_h264(
    output: &mut Vec<u8>,
    fu: &mut bool,
    payload: &[u8],
    maximum: usize,
    approved: &mut bool,
) -> Result<()> {
    if payload.is_empty() {
        return Err(failure("Backend", "Empty H264 RTP payload"));
    }
    match payload[0] & 31 {
        1..=23 => {
            *fu = false;
            nal(output, payload, maximum, approved)
        }
        24 => {
            let mut offset = 1;
            while offset + 2 <= payload.len() {
                let n = u16::from_be_bytes([payload[offset], payload[offset + 1]]) as usize;
                offset += 2;
                if n == 0 || offset + n > payload.len() {
                    return Err(failure("Backend", "Malformed H264 STAP-A"));
                }
                nal(output, &payload[offset..offset + n], maximum, approved)?;
                offset += n;
            }
            if offset != payload.len() {
                return Err(failure("Backend", "Truncated H264 STAP-A"));
            }
            Ok(())
        }
        28 => {
            if payload.len() < 3 {
                return Err(failure("Backend", "Truncated H264 FU-A"));
            }
            let start = payload[1] & 128 != 0;
            let end = payload[1] & 64 != 0;
            if start {
                let header = (payload[0] & 224) | (payload[1] & 31);
                if header & 31 == 7 {
                    return Err(failure(
                        "Configuration",
                        "Fragmented SPS is not accepted by the bounded H264 decoder",
                    ));
                }
                nal(output, &[header], maximum, approved)?;
                *fu = true;
            }
            if !*fu {
                return Err(failure("Backend", "H264 FU-A lost its start"));
            }
            if output.len() + payload.len() - 2 > maximum {
                return Err(failure("Limit", "H264 fragments exceeded their bound"));
            }
            output.extend_from_slice(&payload[2..]);
            if end {
                *fu = false;
            }
            Ok(())
        }
        _ => Err(failure(
            "Configuration",
            "H264 packetization mode is not supported",
        )),
    }
}
struct Bits {
    bytes: Vec<u8>,
    at: usize,
}
impl Bits {
    fn bit(&mut self) -> Result<u32> {
        let b = *self
            .bytes
            .get(self.at / 8)
            .ok_or_else(|| failure("Backend", "Truncated H264 SPS"))?;
        let v = (b >> (7 - self.at % 8)) & 1;
        self.at += 1;
        Ok(v as u32)
    }
    fn bits(&mut self, n: usize) -> Result<u32> {
        let mut v = 0;
        for _ in 0..n {
            v = (v << 1) | self.bit()?
        }
        Ok(v)
    }
    fn ue(&mut self) -> Result<u32> {
        let mut zeros = 0;
        while self.bit()? == 0 {
            zeros += 1;
            if zeros > 20 {
                return Err(failure("Limit", "H264 SPS integer exceeds bound"));
            }
        }
        Ok(((1u32 << zeros) - 1) + self.bits(zeros)?)
    }
    fn se(&mut self) -> Result<i32> {
        let n = self.ue()?;
        Ok(if n % 2 == 0 {
            -(n as i32 / 2)
        } else {
            (n as i32 + 1) / 2
        })
    }
}
/// Validate dimensions/reference count before handing a network SPS to the codec allocator.
fn validate_sps(bytes: &[u8]) -> Result<()> {
    if bytes.len() > 65536 {
        return Err(failure("Limit", "H264 SPS exceeds bound"));
    }
    let mut rbsp = Vec::with_capacity(bytes.len());
    let mut zeros = 0;
    for &byte in bytes {
        if zeros >= 2 && byte == 3 {
            zeros = 0;
            continue;
        }
        rbsp.push(byte);
        zeros = if byte == 0 { zeros + 1 } else { 0 };
    }
    let mut b = Bits { bytes: rbsp, at: 0 };
    let profile = b.bits(8)?;
    b.bits(16)?;
    b.ue()?;
    if [100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135].contains(&profile) {
        let chroma = b.ue()?;
        if chroma != 1 || b.ue()? != 0 || b.ue()? != 0 {
            return Err(failure(
                "Configuration",
                "H264 decoder requires 8-bit 4:2:0",
            ));
        }
        b.bit()?;
        if b.bit()? != 0 {
            for i in 0..8 {
                if b.bit()? != 0 {
                    let mut last = 8;
                    let mut next = 8;
                    for _ in 0..if i < 6 { 16 } else { 64 } {
                        if next != 0 {
                            next = (last + b.se()? + 256) % 256
                        }
                        last = if next == 0 { last } else { next };
                    }
                }
            }
        }
    }
    b.ue()?;
    let order = b.ue()?;
    if order == 0 {
        b.ue()?;
    } else if order == 1 {
        b.bit()?;
        b.se()?;
        b.se()?;
        let n = b.ue()?;
        if n > 256 {
            return Err(failure("Limit", "H264 SPS cycle bound exceeded"));
        }
        for _ in 0..n {
            b.se()?;
        }
    } else if order > 2 {
        return Err(failure("Configuration", "Invalid H264 picture order"));
    }
    if b.ue()? > 4 {
        return Err(failure("Limit", "H264 reference frame bound exceeded"));
    }
    b.bit()?;
    let width = (b.ue()? + 1) * 16;
    let map_height = b.ue()? + 1;
    let frame = b.bit()?;
    let height = (2 - frame) * map_height * 16;
    if width > MAX_DIM as u32 || height > MAX_DIM as u32 {
        return Err(failure("Limit", "H264 SPS dimensions exceed 1920 pixels"));
    }
    Ok(())
}
