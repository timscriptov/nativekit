//! Internal realtime codec seam. Source-built libopus and OpenH264; no downloaded codec binaries.
use crate::{backend, failure, Budget, Lease, Result, MAX_PACKET};
use bytes::Bytes;
use openh264::{
    encoder::{BitRate, Encoder, EncoderConfig, FrameRate, IntraFramePeriod, Profile},
    formats::{RgbaSliceU8, YUVBuffer, YUVSource},
};
use std::{
    collections::{BTreeMap, VecDeque},
    sync::Arc,
    time::{Duration, Instant},
};
use webrtc::{media::Sample, rtp::packet::Packet};
const MAX_DIM: usize = 1920;
const MAX_AUDIO: usize = 5760;
const REORDER_PACKETS: usize = 32;
const CODEC_FIXED: usize = 512 * 1024;
const DECODE_BYTES_PER_PIXEL: usize = 48;

// Reserve bounded SDK queues/codec bookkeeping before accepting a remote track.
// Pixel-dependent native decoder memory is funded from validated SPS dimensions.
pub fn receiver_storage(mime: &str, maximum: usize) -> Result<usize> {
    if mime.eq_ignore_ascii_case("video/h264") {
        maximum
            .checked_mul(2)
            .and_then(|bytes| bytes.checked_add((REORDER_PACKETS + 2) * MAX_PACKET))
            .and_then(|bytes| bytes.checked_add(CODEC_FIXED))
            .ok_or_else(|| failure("Limit", "Remote H264 storage overflow"))
    } else if mime.eq_ignore_ascii_case("audio/opus") {
        Ok(CODEC_FIXED)
    } else {
        Ok(0)
    }
}

pub struct VideoDecoder {
    // Drop the native allocator and owned RGBA before returning its high-water lease.
    decoder: Option<openh264::decoder::Decoder>,
    latest: Option<VideoFrame>,
    dimensions: Option<(usize, usize)>,
    reservation: Lease,
}
impl VideoDecoder {
    fn approve(&mut self, bytes: &[u8]) -> Result<()> {
        let dimensions = validate_sps(bytes)?;
        let required = dimensions
            .0
            .checked_mul(dimensions.1)
            .and_then(|pixels| pixels.checked_mul(DECODE_BYTES_PER_PIXEL))
            .ok_or_else(|| failure("Limit", "H264 pixel reservation overflow"))?;
        self.reservation.grow(required)?;
        if self.dimensions != Some(dimensions) {
            // Fund first, then free the previous native allocation before creating another.
            // A denied expansion leaves the prior decoder/frame and reservation unchanged.
            self.latest = None;
            drop(self.decoder.take());
            self.dimensions = None;
            self.decoder = Some(openh264::decoder::Decoder::new().map_err(backend)?);
            self.dimensions = Some(dimensions);
        }
        Ok(())
    }
    fn decode(&mut self, access: &[u8], timestamp: u64) -> Result<()> {
        // Scan the assembled Annex-B bytes as well as RTP NAL headers: malformed
        // slice/FU payload must not inject an unbudgeted SPS via an embedded start code.
        let mut sps = None;
        let mut dimensions = None;
        for unit in annexb_units(access)? {
            let kind = avc_nal_kind(unit[0])?;
            if kind == 7 {
                if unit[0] & 0x60 == 0 {
                    return Err(failure("Configuration", "Invalid H264 SPS reference idc"));
                }
                let size = validate_sps(&unit[1..])?;
                if dimensions.is_some_and(|previous| previous != size) {
                    return Err(failure(
                        "Configuration",
                        "Conflicting H264 SPS dimensions in one access unit",
                    ));
                }
                dimensions = Some(size);
                sps = Some(&unit[1..]);
            }
        }
        if let Some(bytes) = sps {
            self.approve(bytes)?;
        }
        let Some(decoder) = self.decoder.as_mut() else {
            return Ok(());
        };
        if let Some(yuv) = decoder.decode(access).map_err(backend)? {
            let (width, height) = yuv.dimensions();
            let required = width
                .checked_mul(height)
                .and_then(|pixels| pixels.checked_mul(DECODE_BYTES_PER_PIXEL));
            if width == 0
                || height == 0
                || width > MAX_DIM
                || height > MAX_DIM
                || required.is_none_or(|bytes| bytes > self.reservation.bytes)
            {
                return Err(failure(
                    "Limit",
                    "Decoded H264 frame exceeded its validated SPS reservation",
                ));
            }
            let mut rgba = vec![0; width * height * 4];
            yuv.write_rgba8(&mut rgba);
            self.latest = Some(VideoFrame {
                rgba,
                width,
                height,
                timestamp,
            });
        }
        Ok(())
    }
}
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
        codec: VideoDecoder,
        packets: BTreeMap<u16, Packet>,
        expected: Option<u16>,
        timestamp: Option<u32>,
        access: Vec<u8>,
        fu: bool,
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
    pub fn new(mime: &str, maximum: usize, budget: Arc<Budget>) -> Result<Self> {
        match mime.to_ascii_lowercase().as_str() {
            "audio/opus" => Ok(Self::Audio {
                decoder: opus::Decoder::new(48000, opus::Channels::Stereo).map_err(backend)?,
                blocks: VecDeque::new(),
                last_sequence: None,
                dropped: 0,
                clock: Clock::default(),
            }),
            "video/h264" => Ok(Self::Video {
                codec: VideoDecoder {
                    decoder: None,
                    latest: None,
                    dimensions: None,
                    reservation: budget.reserve(0)?,
                },
                packets: BTreeMap::new(),
                expected: None,
                timestamp: None,
                access: Vec::with_capacity(maximum.min(65536)),
                fu: false,
                maximum,
                clock: Clock::default(),
            }),
            _ => Ok(Self::Encoded),
        }
    }
    pub fn push(&mut self, packet: Packet) -> Result<()> {
        if packet.payload.len() > MAX_PACKET {
            return Err(failure("Limit", "RTP payload exceeds packet storage bound"));
        }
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
                codec,
                packets,
                expected,
                timestamp,
                access,
                fu,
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
                if packets.len() > REORDER_PACKETS {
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
                    if let Err(error) = append_h264(access, fu, &packet.payload, *maximum) {
                        access.clear();
                        *fu = false;
                        return Err(error);
                    }
                    if packet.header.marker {
                        if !*fu && !access.is_empty() {
                            codec.decode(access, clock.nanos(packet.header.timestamp, 90000))?;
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
        if let Self::Video { codec, .. } = self {
            codec.latest.as_ref()
        } else {
            None
        }
    }
    pub fn drop_video(&mut self) {
        if let Self::Video { codec, .. } = self {
            codec.latest = None;
        }
    }
}
fn annexb_units(bytes: &[u8]) -> Result<Vec<&[u8]>> {
    if !bytes.starts_with(&[0, 0, 0, 1]) {
        return Err(failure("Configuration", "Missing H264 Annex-B prefix"));
    }
    let mut output = Vec::new();
    let mut at = 4;
    loop {
        if output.len() >= 1024 {
            return Err(failure("Limit", "H264 NAL count exceeds access-unit bound"));
        }
        let next = bytes[at..]
            .windows(3)
            .position(|prefix| prefix == [0, 0, 1])
            .map(|offset| at + offset);
        let end = next
            .map(|position| {
                if position > at && bytes[position - 1] == 0 {
                    position - 1
                } else {
                    position
                }
            })
            .unwrap_or(bytes.len());
        let unit = bytes
            .get(at..end)
            .filter(|unit| !unit.is_empty())
            .ok_or_else(|| failure("Configuration", "Empty H264 Annex-B NAL"))?;
        output.push(unit);
        match next {
            Some(position) => {
                at = position + 3;
            }
            None => return Ok(output),
        }
    }
}
// The reservation/SPS model covers AVC only. Subset SPS, SPS extensions and
// coded slice extensions can configure additional codec state; never pass them
// to the native decoder, including when a previously approved decoder is warm.
fn avc_nal_kind(header: u8) -> Result<u8> {
    if header & 0x80 != 0 {
        return Err(failure("Configuration", "Invalid H264 forbidden bit"));
    }
    let kind = header & 31;
    if !(1..=12).contains(&kind) {
        return Err(failure(
            "Configuration",
            "Unsupported H264 configuration or extension NAL",
        ));
    }
    Ok(kind)
}
fn nal(output: &mut Vec<u8>, bytes: &[u8], maximum: usize) -> Result<()> {
    if bytes.is_empty() {
        return Err(failure("Backend", "Empty H264 NAL"));
    }
    let kind = avc_nal_kind(bytes[0])?;
    if output.len().saturating_add(bytes.len() + 4) > maximum {
        return Err(failure("Limit", "H264 assembly exceeded its bound"));
    }
    if kind == 7 {
        if bytes[0] & 0x60 == 0 {
            return Err(failure("Configuration", "Invalid H264 SPS reference idc"));
        }
        validate_sps(&bytes[1..])?;
    }
    output
        .try_reserve_exact(bytes.len() + 4)
        .map_err(|_| failure("Limit", "H264 access-unit allocation failed"))?;
    output.extend_from_slice(&[0, 0, 0, 1]);
    output.extend_from_slice(bytes);
    Ok(())
}
fn append_h264(output: &mut Vec<u8>, fu: &mut bool, payload: &[u8], maximum: usize) -> Result<()> {
    if payload.is_empty() {
        return Err(failure("Backend", "Empty H264 RTP payload"));
    }
    match payload[0] & 31 {
        1..=12 => {
            *fu = false;
            nal(output, payload, maximum)
        }
        24 => {
            let mut offset = 1;
            while offset + 2 <= payload.len() {
                let n = u16::from_be_bytes([payload[offset], payload[offset + 1]]) as usize;
                offset += 2;
                if n == 0 || offset + n > payload.len() {
                    return Err(failure("Backend", "Malformed H264 STAP-A"));
                }
                nal(output, &payload[offset..offset + n], maximum)?;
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
            let header = (payload[0] & 224) | (payload[1] & 31);
            let kind = avc_nal_kind(header)?;
            if kind == 7 {
                return Err(failure(
                    "Configuration",
                    "Fragmented SPS is not accepted by the bounded H264 decoder",
                ));
            }
            if start {
                nal(output, &[header], maximum)?;
                *fu = true;
            }
            if !*fu {
                return Err(failure("Backend", "H264 FU-A lost its start"));
            }
            if output.len() + payload.len() - 2 > maximum {
                return Err(failure("Limit", "H264 fragments exceeded their bound"));
            }
            output
                .try_reserve_exact(payload.len() - 2)
                .map_err(|_| failure("Limit", "H264 fragment allocation failed"))?;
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
            .ok_or_else(|| failure("Configuration", "Truncated H264 SPS"))?;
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
fn hrd(b: &mut Bits) -> Result<()> {
    let cpb = b.ue()?;
    if cpb > 31 {
        return Err(failure("Configuration", "H264 HRD CPB count exceeds 32"));
    }
    b.bits(8)?;
    for _ in 0..=cpb {
        b.ue()?;
        b.ue()?;
        b.bit()?;
    }
    b.bits(20)?;
    Ok(())
}
fn vui(b: &mut Bits, references: u32) -> Result<()> {
    if b.bit()? != 0 {
        let aspect = b.bits(8)?;
        if aspect == 255 {
            if b.bits(16)? == 0 || b.bits(16)? == 0 {
                return Err(failure("Configuration", "Invalid H264 aspect ratio"));
            }
        } else if aspect > 16 {
            return Err(failure("Configuration", "Unsupported H264 aspect ratio"));
        }
    }
    if b.bit()? != 0 {
        b.bit()?;
    }
    if b.bit()? != 0 {
        b.bits(4)?;
        if b.bit()? != 0 {
            b.bits(24)?;
        }
    }
    if b.bit()? != 0 && (b.ue()? > 5 || b.ue()? > 5) {
        return Err(failure("Configuration", "Invalid H264 chroma location"));
    }
    if b.bit()? != 0 {
        if b.bits(32)? == 0 || b.bits(32)? == 0 {
            return Err(failure("Configuration", "Invalid H264 timing info"));
        }
        b.bit()?;
    }
    let nal_hrd = b.bit()? != 0;
    if nal_hrd {
        hrd(b)?;
    }
    let vcl_hrd = b.bit()? != 0;
    if vcl_hrd {
        hrd(b)?;
    }
    if nal_hrd || vcl_hrd {
        b.bit()?;
    }
    b.bit()?;
    if b.bit()? != 0 {
        b.bit()?;
        for _ in 0..4 {
            if b.ue()? > 16 {
                return Err(failure(
                    "Configuration",
                    "H264 VUI bound exceeds supported range",
                ));
            }
        }
        let reorder = b.ue()?;
        let buffering = b.ue()?;
        if buffering > 4 || buffering < references || reorder > buffering {
            return Err(failure(
                "Limit",
                "H264 VUI decoder buffering exceeds four frames",
            ));
        }
    }
    Ok(())
}
/// Validate the complete SPS before native allocation. Budget uses coded (uncropped)
/// progressive 8-bit 4:2:0 dimensions and at most four reference/buffered frames.
fn validate_sps(bytes: &[u8]) -> Result<(usize, usize)> {
    if bytes.len() > 65536 {
        return Err(failure("Limit", "H264 SPS exceeds bound"));
    }
    let mut rbsp = Vec::with_capacity(bytes.len());
    let mut zeros = 0;
    for (index, &byte) in bytes.iter().enumerate() {
        if zeros >= 2 && byte == 3 {
            if bytes.get(index + 1).is_none_or(|next| *next > 3) {
                return Err(failure(
                    "Configuration",
                    "Invalid H264 emulation prevention",
                ));
            }
            zeros = 0;
            continue;
        }
        if zeros >= 2 && byte <= 2 {
            return Err(failure("Configuration", "Unescaped H264 SPS start code"));
        }
        rbsp.push(byte);
        zeros = if byte == 0 { zeros + 1 } else { 0 };
    }
    let mut b = Bits { bytes: rbsp, at: 0 };
    let profile = b.bits(8)?;
    if ![66, 77, 88, 100].contains(&profile) {
        return Err(failure("Configuration", "Unsupported H264 SPS profile"));
    }
    if b.bits(8)? & 3 != 0 {
        return Err(failure("Configuration", "Invalid H264 SPS reserved flags"));
    }
    b.bits(8)?;
    if b.ue()? > 31 {
        return Err(failure("Configuration", "H264 SPS id exceeds 31"));
    }
    if profile == 100 {
        if b.ue()? != 1 || b.ue()? != 0 || b.ue()? != 0 {
            return Err(failure(
                "Configuration",
                "H264 decoder requires 8-bit 4:2:0",
            ));
        }
        if b.bit()? != 0 {
            return Err(failure(
                "Configuration",
                "H264 transform bypass is unsupported",
            ));
        }
        if b.bit()? != 0 {
            for i in 0..8 {
                if b.bit()? != 0 {
                    let mut last = 8;
                    let mut next = 8;
                    for _ in 0..if i < 6 { 16 } else { 64 } {
                        if next != 0 {
                            let delta = b.se()?;
                            if !(-128..=127).contains(&delta) {
                                return Err(failure(
                                    "Configuration",
                                    "Invalid H264 scaling list delta",
                                ));
                            }
                            next = (last + delta + 256) % 256;
                        }
                        last = if next == 0 { last } else { next };
                    }
                }
            }
        }
    }
    if b.ue()? > 12 {
        return Err(failure("Configuration", "Invalid H264 frame number width"));
    }
    let order = b.ue()?;
    if order == 0 {
        if b.ue()? > 12 {
            return Err(failure("Configuration", "Invalid H264 picture order width"));
        }
    } else if order == 1 {
        b.bit()?;
        b.se()?;
        b.se()?;
        let n = b.ue()?;
        if n > 255 {
            return Err(failure("Limit", "H264 SPS cycle bound exceeded"));
        }
        for _ in 0..n {
            b.se()?;
        }
    } else if order > 2 {
        return Err(failure("Configuration", "Invalid H264 picture order"));
    }
    let references = b.ue()?;
    if references > 4 {
        return Err(failure("Limit", "H264 reference frame bound exceeded"));
    }
    b.bit()?;
    let width_mbs = b
        .ue()?
        .checked_add(1)
        .ok_or_else(|| failure("Limit", "H264 width overflow"))?;
    let height_mbs = b
        .ue()?
        .checked_add(1)
        .ok_or_else(|| failure("Limit", "H264 height overflow"))?;
    if width_mbs > MAX_DIM as u32 / 16 || height_mbs > MAX_DIM as u32 / 16 {
        return Err(failure("Limit", "H264 SPS dimensions exceed 1920 pixels"));
    }
    if b.bit()? == 0 {
        return Err(failure(
            "Configuration",
            "H264 decoder requires progressive frames",
        ));
    }
    b.bit()?;
    let width = width_mbs as usize * 16;
    let height = height_mbs as usize * 16;
    if b.bit()? != 0 {
        let horizontal = b
            .ue()?
            .checked_add(b.ue()?)
            .and_then(|value| value.checked_mul(2));
        let vertical = b
            .ue()?
            .checked_add(b.ue()?)
            .and_then(|value| value.checked_mul(2));
        if horizontal.is_none_or(|crop| crop as usize >= width)
            || vertical.is_none_or(|crop| crop as usize >= height)
        {
            return Err(failure("Configuration", "Invalid H264 cropping"));
        }
    }
    if b.bit()? != 0 {
        vui(&mut b, references)?;
    }
    if b.bit()? != 1 {
        return Err(failure("Configuration", "Missing H264 SPS stop bit"));
    }
    while b.at % 8 != 0 {
        if b.bit()? != 0 {
            return Err(failure("Configuration", "Invalid H264 SPS alignment"));
        }
    }
    if b.at != b.bytes.len() * 8 {
        return Err(failure(
            "Configuration",
            "Unexpected H264 SPS trailing data",
        ));
    }
    Ok((width, height))
}

#[cfg(test)]
mod budget_tests {
    use super::*;
    use crate::{AtomicUsize, Ordering};
    use webrtc::rtp::{codecs::h264::H264Payloader, header::Header, packetizer::Payloader};

    #[derive(Clone)]
    struct Sps {
        width_mbs: u32,
        height_mbs: u32,
        references: u32,
        profile: u8,
        chroma: u32,
        depth: u32,
        id: u32,
        frame_number: u32,
        order: u32,
        cycle: u32,
        progressive: bool,
        scaling_delta: Option<i32>,
        buffering: Option<(u32, u32)>,
    }
    impl Default for Sps {
        fn default() -> Self {
            Self {
                width_mbs: 4,
                height_mbs: 3,
                references: 1,
                profile: 66,
                chroma: 1,
                depth: 0,
                id: 0,
                frame_number: 0,
                order: 0,
                cycle: 0,
                progressive: true,
                scaling_delta: None,
                buffering: None,
            }
        }
    }
    fn bit(out: &mut Vec<bool>, value: bool) {
        out.push(value);
    }
    fn bits(out: &mut Vec<bool>, value: u32, count: u32) {
        for shift in (0..count).rev() {
            bit(out, (value >> shift) & 1 != 0);
        }
    }
    fn ue(out: &mut Vec<bool>, value: u32) {
        let encoded = value + 1;
        let count = 32 - encoded.leading_zeros();
        for _ in 1..count {
            bit(out, false);
        }
        bits(out, encoded, count);
    }
    // Independent canonical SPS syntax fixture, including rbsp trailing bits and EBSP escapes.
    fn sps(spec: Sps) -> Vec<u8> {
        let mut out = Vec::new();
        bits(&mut out, spec.profile as u32, 8);
        bits(&mut out, 0, 8);
        bits(&mut out, 31, 8);
        ue(&mut out, spec.id);
        if spec.profile == 100 {
            ue(&mut out, spec.chroma);
            ue(&mut out, spec.depth);
            ue(&mut out, 0);
            bit(&mut out, false);
            bit(&mut out, spec.scaling_delta.is_some());
            if let Some(delta) = spec.scaling_delta {
                for list in 0..8 {
                    bit(&mut out, list == 0);
                    if list == 0 {
                        for entry in 0..16 {
                            let value = if entry == 0 { delta } else { 0 };
                            ue(
                                &mut out,
                                if value <= 0 {
                                    (-value * 2) as u32
                                } else {
                                    (value * 2 - 1) as u32
                                },
                            );
                        }
                    }
                }
            }
        }
        ue(&mut out, spec.frame_number);
        ue(&mut out, spec.order);
        if spec.order == 0 {
            ue(&mut out, 0);
        } else if spec.order == 1 {
            bit(&mut out, false);
            ue(&mut out, 0);
            ue(&mut out, 0);
            ue(&mut out, spec.cycle);
            for _ in 0..spec.cycle {
                ue(&mut out, 0);
            }
        }
        ue(&mut out, spec.references);
        bit(&mut out, false);
        ue(&mut out, spec.width_mbs - 1);
        ue(&mut out, spec.height_mbs - 1);
        bit(&mut out, spec.progressive);
        if !spec.progressive {
            bit(&mut out, false);
        }
        bit(&mut out, true);
        bit(&mut out, false);
        bit(&mut out, spec.buffering.is_some());
        if let Some((reorder, buffering)) = spec.buffering {
            // VUI: no aspect/overscan/video/chroma/timing/HRD/pic-struct, bounded restriction.
            for _ in 0..8 {
                bit(&mut out, false);
            }
            bit(&mut out, true);
            bit(&mut out, true);
            for _ in 0..4 {
                ue(&mut out, 0);
            }
            ue(&mut out, reorder);
            ue(&mut out, buffering);
        }
        bit(&mut out, true);
        while out.len() % 8 != 0 {
            bit(&mut out, false);
        }
        let rbsp: Vec<u8> = out
            .chunks_exact(8)
            .map(|bits| {
                bits.iter()
                    .fold(0u8, |byte, bit| (byte << 1) | u8::from(*bit))
            })
            .collect();
        let mut bytes = Vec::new();
        let mut zeros = 0;
        for byte in rbsp {
            if zeros == 2 && byte <= 3 {
                bytes.push(3);
                zeros = 0;
            }
            bytes.push(byte);
            zeros = if byte == 0 { zeros + 1 } else { 0 };
        }
        bytes
    }
    fn budget(maximum: usize) -> Arc<Budget> {
        Arc::new(Budget {
            used: AtomicUsize::new(0),
            maximum,
        })
    }
    fn decoder(budget: Arc<Budget>) -> VideoDecoder {
        VideoDecoder {
            decoder: None,
            latest: None,
            dimensions: None,
            reservation: budget.reserve(0).unwrap(),
        }
    }
    fn send(receiver: &mut Receiver, width: usize, height: usize, sequence: &mut u16) {
        let mut sender = Sender::video(width, height, 30).unwrap();
        let rgba: Vec<u8> = (0..width * height)
            .flat_map(|_| [30, 150, 210, 255])
            .collect();
        let mut payloader = H264Payloader::default();
        let timestamp = u32::from(*sequence) * 3000;
        for n in 0..4 {
            let Some(sample) = sender.rgba(&rgba, width, height, 4 * 1024 * 1024).unwrap() else {
                continue;
            };
            let packets = payloader.payload(1200, &sample.data).unwrap();
            for (index, payload) in packets.iter().enumerate() {
                receiver
                    .push(Packet {
                        header: Header {
                            sequence_number: *sequence,
                            timestamp: timestamp + n * 3000,
                            marker: index + 1 == packets.len(),
                            ..Default::default()
                        },
                        payload: payload.clone(),
                    })
                    .unwrap();
                *sequence = sequence.wrapping_add(1);
            }
        }
    }

    #[test]
    fn real_decoder_resolution_changes_keep_high_water_and_owned_frames_then_release() {
        let budget = budget(1024 * 1024);
        let mut receiver = Receiver::new("video/H264", 4 * 1024 * 1024, budget.clone()).unwrap();
        let mut sequence = 0;
        send(&mut receiver, 64, 48, &mut sequence);
        assert_eq!(budget.used.load(Ordering::Acquire), 64 * 48 * 48);
        let retained = receiver.video_ref().unwrap().rgba.clone();
        send(&mut receiver, 128, 64, &mut sequence);
        assert_eq!(budget.used.load(Ordering::Acquire), 128 * 64 * 48);
        assert_eq!(
            (
                receiver.video_ref().unwrap().width,
                receiver.video_ref().unwrap().height
            ),
            (128, 64)
        );
        send(&mut receiver, 64, 48, &mut sequence);
        assert_eq!(budget.used.load(Ordering::Acquire), 128 * 64 * 48);
        let frame = receiver.video_ref().unwrap().rgba.clone();
        let Receiver::Video { codec, .. } = &mut receiver else {
            unreachable!()
        };
        let error = codec
            .approve(&sps(Sps {
                width_mbs: 80,
                height_mbs: 45,
                ..Sps::default()
            }))
            .unwrap_err();
        assert_eq!(error.0, "Limit");
        assert_eq!(codec.dimensions, Some((64, 48)));
        assert_eq!(codec.latest.as_ref().unwrap().rgba, frame);
        assert_eq!(budget.used.load(Ordering::Acquire), 128 * 64 * 48);
        assert!(retained
            .chunks_exact(4)
            .all(|p| p[0].abs_diff(30) < 25 && p[1].abs_diff(150) < 25 && p[2].abs_diff(210) < 25));
        drop(receiver);
        assert_eq!(budget.used.load(Ordering::Acquire), 0);
        for _ in 0..3 {
            let mut receiver = decoder(budget.clone());
            receiver.approve(&sps(Sps::default())).unwrap();
            drop(receiver);
            assert_eq!(
                budget.used.load(Ordering::Acquire),
                0,
                "Repeated open/close leaked a decoder reservation"
            );
        }
    }

    #[test]
    fn hostile_sps_is_rejected_before_native_allocation_or_budget_growth() {
        let mut bad = vec![
            Sps {
                references: 5,
                ..Sps::default()
            },
            Sps {
                width_mbs: 121,
                ..Sps::default()
            },
            Sps {
                height_mbs: 121,
                ..Sps::default()
            },
            Sps {
                profile: 100,
                depth: 1,
                ..Sps::default()
            },
            Sps {
                profile: 100,
                chroma: 3,
                ..Sps::default()
            },
            Sps {
                profile: 100,
                scaling_delta: Some(128),
                ..Sps::default()
            },
            Sps {
                progressive: false,
                ..Sps::default()
            },
            Sps {
                frame_number: 13,
                ..Sps::default()
            },
            Sps {
                order: 3,
                ..Sps::default()
            },
            Sps {
                order: 1,
                cycle: 256,
                ..Sps::default()
            },
            Sps {
                id: (1 << 21) - 1,
                ..Sps::default()
            },
            Sps {
                buffering: Some((0, 5)),
                ..Sps::default()
            },
            Sps {
                buffering: Some((3, 2)),
                ..Sps::default()
            },
        ]
        .into_iter()
        .map(sps)
        .collect::<Vec<_>>();
        let valid = sps(Sps::default());
        for end in 0..valid.len() {
            bad.push(valid[..end].to_vec());
        }
        let mut trailing = valid.clone();
        trailing.push(0);
        bad.push(trailing);
        let mut epb = valid.clone();
        epb.extend([0, 0, 3, 4]);
        bad.push(epb);
        let budget = budget(1024 * 1024);
        let mut decoder = decoder(budget.clone());
        for bytes in bad {
            assert!(decoder.approve(&bytes).is_err());
            assert!(decoder.decoder.is_none());
            assert!(decoder.dimensions.is_none());
            assert_eq!(budget.used.load(Ordering::Acquire), 0);
        }
        assert_eq!(
            validate_sps(&sps(Sps {
                profile: 100,
                scaling_delta: Some(0),
                buffering: Some((0, 1)),
                ..Sps::default()
            }))
            .unwrap(),
            (64, 48)
        );
    }

    #[test]
    fn injected_sps_and_nal_count_cannot_bypass_decoder_budget() {
        let budget = budget(1024 * 1024);
        let mut decoder = decoder(budget.clone());
        let mut access = vec![0, 0, 0, 1, 0x65, 0x88, 0, 0, 1, 0x67];
        access.extend(sps(Sps {
            width_mbs: 80,
            height_mbs: 45,
            ..Sps::default()
        }));
        assert_eq!(decoder.decode(&access, 0).unwrap_err().0, "Limit");
        assert!(decoder.decoder.is_none());
        assert_eq!(budget.used.load(Ordering::Acquire), 0);
        let mut access = Vec::new();
        for _ in 0..1025 {
            access.extend([0, 0, 0, 1, 9, 0xf0]);
        }
        assert_eq!(decoder.decode(&access, 0).unwrap_err().0, "Limit");
        assert!(decoder.decoder.is_none());
        assert_eq!(budget.used.load(Ordering::Acquire), 0);
        let mut access = vec![0, 0, 0, 1, 0x67];
        access.extend(sps(Sps::default()));
        access.extend([0, 0, 0, 1, 0x67]);
        access.extend(sps(Sps {
            width_mbs: 8,
            ..Sps::default()
        }));
        assert_eq!(decoder.decode(&access, 0).unwrap_err().0, "Configuration");
        assert!(decoder.decoder.is_none());
        assert_eq!(budget.used.load(Ordering::Acquire), 0);
    }
    #[test]
    fn warm_avc_decoder_rejects_configuration_extensions_before_native_decode() {
        let budget = budget(1024 * 1024);
        let mut receiver = Receiver::new("video/H264", 4 * 1024 * 1024, budget.clone()).unwrap();
        let mut sequence = 0;
        send(&mut receiver, 64, 48, &mut sequence);
        let retained = receiver.video_ref().unwrap().rgba.clone();
        let previous = retained.clone();
        let used = budget.used.load(Ordering::Acquire);
        assert_eq!(used, 64 * 48 * 48);
        for kind in [13u8, 15, 20] {
            let header = 0x60 | kind;
            // Single NAL, STAP-A and a reconstructed FU-A extension are all rejected.
            for payload in [
                vec![header, 0x80],
                vec![0x78, 0, 2, header, 0x80],
                vec![0x7c, 0x80 | kind, 0x80],
            ] {
                let error = receiver
                    .push(Packet {
                        header: Header {
                            sequence_number: sequence,
                            timestamp: u32::from(sequence) * 3000,
                            marker: true,
                            ..Default::default()
                        },
                        payload: Bytes::from(payload),
                    })
                    .unwrap_err();
                sequence = sequence.wrapping_add(1);
                assert_eq!(error.0, "Configuration");
                assert_eq!(budget.used.load(Ordering::Acquire), used);
                assert_eq!(receiver.video_ref().unwrap().rgba, previous);
            }
            let Receiver::Video { codec, .. } = &mut receiver else {
                unreachable!()
            };
            // A hidden Annex-B extension following a valid larger SPS must fail before
            // even approving/funding that SPS or replacing the existing native decoder.
            for prefix in [vec![0, 0, 1], vec![0, 0, 0, 1]] {
                let mut access = vec![0, 0, 0, 1, 0x67];
                access.extend(sps(Sps {
                    width_mbs: 8,
                    height_mbs: 4,
                    ..Sps::default()
                }));
                access.extend(prefix);
                access.extend([header, 0x80]);
                assert_eq!(codec.decode(&access, 0).unwrap_err().0, "Configuration");
                assert!(codec.decoder.is_some());
                assert_eq!(codec.dimensions, Some((64, 48)));
                assert_eq!(codec.latest.as_ref().unwrap().rgba, previous);
                assert_eq!(budget.used.load(Ordering::Acquire), used);
            }
        }
        assert_eq!(
            retained, previous,
            "Previously copied caller frame was mutated"
        );
        drop(receiver);
        assert_eq!(budget.used.load(Ordering::Acquire), 0);
        let mut cold = decoder(budget.clone());
        for kind in [13u8, 15, 20] {
            assert_eq!(
                cold.decode(&[0, 0, 0, 1, 0x60 | kind, 0x80], 0)
                    .unwrap_err()
                    .0,
                "Configuration"
            );
            assert!(cold.decoder.is_none());
            assert_eq!(budget.used.load(Ordering::Acquire), 0);
        }
    }
}
