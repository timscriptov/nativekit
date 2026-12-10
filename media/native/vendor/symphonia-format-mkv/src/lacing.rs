// Symphonia
// Copyright (c) 2019-2026 The Project Symphonia Developers.
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

use std::collections::{HashMap, VecDeque};

use symphonia_core::errors::{Error, Result, decode_error};
use symphonia_core::io::{BufReader, ReadBytes};

use crate::demuxer::TrackState;
use crate::ebml::{read_signed_vint, read_unsigned_vint};
use crate::segment::{MatroskaTicks, SegmentTicks, SignedTrackTicks, TrackTicks};

enum Lacing {
    None,
    Xiph,
    FixedSize,
    Ebml,
}

fn parse_flags(flags: u8) -> Result<Lacing> {
    match (flags >> 1) & 0b11 {
        0b00 => Ok(Lacing::None),
        0b01 => Ok(Lacing::Xiph),
        0b10 => Ok(Lacing::FixedSize),
        0b11 => Ok(Lacing::Ebml),
        _ => unreachable!(),
    }
}

fn read_ebml_sizes<R: ReadBytes>(mut reader: R, num_frames: usize) -> Result<Vec<u64>> {
    let mut sizes: Vec<u64> = Vec::with_capacity(num_frames);
    for _ in 0..num_frames {
        if let Some(last_size) = sizes.last().copied() {
            let delta = read_signed_vint(&mut reader)?;

            // Do not allow the size to overflow or become negative.
            let Some(size) = last_size.checked_add_signed(delta) else {
                return decode_error("mkv: laced size is invalid");
            };

            sizes.push(size)
        } else {
            let size = read_unsigned_vint(&mut reader)?;
            sizes.push(size);
        }
    }

    Ok(sizes)
}

pub(crate) fn read_xiph_sizes<R: ReadBytes>(mut reader: R, num_frames: usize) -> Result<Vec<u64>> {
    let mut sizes = Vec::with_capacity(num_frames);
    let mut prefixes = 0;
    while sizes.len() < num_frames {
        let byte = reader.read_byte()? as u64;
        if byte == 255 {
            prefixes += 1;
        } else {
            let size = prefixes * 255 + byte;
            prefixes = 0;
            sizes.push(size);
        }
    }

    Ok(sizes)
}

pub(crate) struct Frame {
    pub(crate) key_frame: bool,
    /// The Matroska track number (Symphonia's track ID).
    pub(crate) track_num: u32,
    /// The frame's presentation timestamp.
    pub(crate) pts: SignedTrackTicks,
    /// The frame's duration.
    pub(crate) dur: TrackTicks,
    /// Frame data.
    pub(crate) data: Box<[u8]>,
    pub(crate) trim_start: u64,
    pub(crate) trim_end: u64,
    /// Exact 48 kHz Opus offset within the block; track ticks may be coarser than a packet.
    pub(crate) opus_offset: u64,
}

/// Calculate the PTS of a block. This is the PTS of the first frame in the block.
fn calculate_block_pts(
    cluster_ts: SegmentTicks,
    block_rel_ts: SignedTrackTicks,
    track: &TrackState,
) -> Option<SignedTrackTicks> {
    // Convert the cluster timestamp into Track ticks from Segment ticks.
    let cluster_ts = cluster_ts
        .into_track_ticks(track.track_timestamp_scale)
        .try_into_signed()?;

    cluster_ts.checked_add(block_rel_ts).and_then(|ts| {
        // Codec delay must be converted into Track ticks from Matroska ticks.
        let codec_delay = track.codec_delay.into_track_ticks(track.track_time_base);
        ts.checked_sub_unsigned(codec_delay)
    })
}

/// Iterator-like utility to precisely compute the duration of frames in a block.
struct FrameDurationIter {
    block_dur: TrackTicks,
    num_frames: u64,
    accumulator: u64,
}

impl FrameDurationIter {
    fn new(block_dur: Option<TrackTicks>, track: &TrackState, num_frames: u64) -> Self {
        // If the block duration is known, use it. Otherwise, derive the block duration from the
        // default frame duration if it is known. Otherwise, assume a 0 duration.
        let block_dur = block_dur
            .or_else(|| {
                // Compute the total block duration from the default frame duration. Convert to
                // track ticks after multiplying to maintain as much accuracy as possible. If the
                // multiplication overflows, it won't be possible to calculate the correct duration,
                // so don't.
                track
                    .default_frame_duration
                    .and_then(|frame_dur| {
                        frame_dur
                            .get()
                            .checked_mul(num_frames)
                            .map(MatroskaTicks::from)
                    })
                    .map(|dur| dur.into_track_ticks(track.track_time_base))
            })
            .unwrap_or_default();
        FrameDurationIter {
            block_dur,
            num_frames,
            accumulator: 0,
        }
    }

    fn next(&mut self) -> TrackTicks {
        // Accumulate the remainder after each computation since integer division rounds down.
        self.accumulator = self.accumulator.saturating_add(self.block_dur.get());
        let dur = TrackTicks::from(self.accumulator / self.num_frames);
        self.accumulator %= self.num_frames;
        dur
    }
}

pub(crate) fn extract_frames(
    block: &[u8],
    block_duration: Option<TrackTicks>,
    discard_padding: i64,
    block_key_frame: Option<bool>,
    cluster_ts: SegmentTicks,
    tracks: &HashMap<u32, TrackState>,
    frames: &mut VecDeque<Frame>,
) -> Result<bool> {
    let first_frame = frames.len();
    let mut reader = BufReader::new(block);
    let track_num = read_unsigned_vint(&mut reader)? as u32;
    let block_rel_ts = SignedTrackTicks::from((reader.read_be_u16()? as i16) as i64);
    let flags = reader.read_byte()?;
    let key_frame = block_key_frame.unwrap_or(flags & 0x80 != 0);
    let lacing = parse_flags(flags)?;

    // Get the track associated with the block. It's an error if the track doesn't exist.
    let track = tracks
        .get(&track_num)
        .ok_or(Error::DecodeError("mkv: unvalid track number for block"))?;

    let mut pts = match calculate_block_pts(cluster_ts, block_rel_ts, track) {
        Some(pts) => pts,
        _ => return Ok(false),
    };
    let block_pts = pts;

    match lacing {
        Lacing::None => {
            let data = reader.read_boxed_slice_exact(block.len() - reader.pos() as usize)?;
            let dur = FrameDurationIter::new(block_duration, track, 1).next();
            frames.push_back(Frame {
                key_frame,
                track_num,
                pts,
                data,
                dur,
                trim_start: 0,
                trim_end: 0,
                opus_offset: 0,
            });
        }
        Lacing::Xiph | Lacing::Ebml => {
            // Read number of stored sizes which is actually `number of frames` - 1
            // since size of the last frame is deduced from block size.
            let num_frames = reader.read_byte()? as usize;
            let sizes = match lacing {
                Lacing::Xiph => read_xiph_sizes(&mut reader, num_frames)?,
                Lacing::Ebml => read_ebml_sizes(&mut reader, num_frames)?,
                _ => unreachable!(),
            };

            // The total of all decoded frame sizes should not exceed the block they will be read
            // from.
            let total_laced_size = sizes
                .iter()
                .try_fold(0u64, |acc, &size| acc.checked_add(size));

            match total_laced_size {
                Some(size) if size <= block.len() as u64 => (),
                _ => return decode_error("mkv: total of laced frame sizes exceeds block"),
            }

            let mut dur_it = FrameDurationIter::new(block_duration, track, num_frames as u64 + 1);

            for frame_size in sizes {
                let data = reader.read_boxed_slice_exact(frame_size as usize)?;
                let dur = dur_it.next();

                frames.push_back(Frame {
                    key_frame,
                    track_num,
                    pts,
                    data,
                    dur,
                    trim_start: 0,
                    trim_end: 0,
                    opus_offset: 0,
                });

                // If PTS overflows, end the stream.
                pts = match pts.checked_add_unsigned(dur) {
                    Some(pts) => pts,
                    None => return Ok(false),
                };
            }

            // Size of last frame is not provided so we read to the end of the block.
            let size = block.len() - reader.pos() as usize;
            let data = reader.read_boxed_slice_exact(size)?;
            frames.push_back(Frame {
                key_frame,
                track_num,
                pts,
                data,
                dur: dur_it.next(),
                trim_start: 0,
                trim_end: 0,
                opus_offset: 0,
            });
        }
        Lacing::FixedSize => {
            let num_frames = reader.read_byte()? as usize + 1;
            let total_size = block.len() - reader.pos() as usize;
            if total_size % num_frames != 0 {
                return decode_error("mkv: invalid block size");
            }

            let mut dur_it = FrameDurationIter::new(block_duration, track, num_frames as u64);

            let frame_size = total_size / num_frames;
            for _ in 0..num_frames {
                let data = reader.read_boxed_slice_exact(frame_size)?;
                let dur = dur_it.next();

                frames.push_back(Frame {
                    key_frame,
                    track_num,
                    pts,
                    data,
                    dur,
                    trim_start: 0,
                    trim_end: 0,
                    opus_offset: 0,
                });

                // If PTS overflows, end the stream.
                pts = match pts.checked_add_unsigned(dur) {
                    Some(pts) => pts,
                    None => return Ok(false),
                };
            }
        }
    }

    if track.opus {
        // A Block timestamp applies to its first frame. Opus packet headers supply
        // every following duration even when DefaultDuration/BlockDuration are absent.
        // Preserve the sample offset rather than rounding each 2.5 ms packet to ticks.
        let mut offset = 0u64;
        for frame in frames.iter_mut().skip(first_frame) {
            frame.pts = block_pts;
            frame.opus_offset = offset;
            offset = offset
                .checked_add(opus_duration(&frame.data)?)
                .ok_or(Error::DecodeError("mkv: opus laced duration overflow"))?;
        }
    }
    if track.opus && discard_padding != 0 {
        let mut left = ((u128::from(discard_padding.unsigned_abs()) * 48000 + 500_000_000)
            / 1_000_000_000) as u64;
        let mut apply = |frame: &mut Frame| -> Result<()> {
            let count = left.min(opus_duration(&frame.data)?);
            if discard_padding < 0 {
                frame.trim_start = count;
            } else {
                frame.trim_end = count;
            }
            left -= count;
            Ok(())
        };
        if discard_padding < 0 {
            for frame in frames.iter_mut().skip(first_frame) {
                apply(frame)?;
            }
        } else {
            for frame in frames.iter_mut().skip(first_frame).rev() {
                apply(frame)?;
            }
        }
        if left != 0 {
            return decode_error("mkv: opus discard padding exceeds block duration");
        }
    }

    Ok(true)
}

/// RFC 6716 section 3: duration at the mandatory 48 kHz Opus container clock.
pub(crate) fn opus_duration(data: &[u8]) -> Result<u64> {
    let toc = *data
        .first()
        .ok_or(Error::DecodeError("mkv: empty opus packet"))?;
    let config = toc >> 3;
    let frame = if config >= 16 {
        120 << (config & 3)
    } else if config >= 12 {
        480 << (config & 1)
    } else {
        480 * [1, 2, 4, 6][(config & 3) as usize]
    };
    let count = match toc & 3 {
        0 => 1,
        1 | 2 => 2,
        _ => u64::from(
            *data
                .get(1)
                .ok_or(Error::DecodeError("mkv: truncated opus packet"))?
                & 63,
        ),
    };
    let duration = frame * count;
    if count == 0 || duration > 5760 {
        return decode_error("mkv: invalid opus packet duration");
    }
    Ok(duration)
}

#[cfg(test)]
mod nativekit_tests {
    use super::*;
    #[test]
    fn packet_duration_accepts_all_modes_and_rejects_bad_work_counts() {
        for (data, expected) in [
            (vec![0x00], 480),
            (vec![0x19], 5760),
            (vec![0x60], 480),
            (vec![0x80], 120),
            (vec![0x83, 48], 5760),
        ] {
            assert_eq!(opus_duration(&data).unwrap(), expected);
        }
        for data in [
            vec![],
            vec![0x83],
            vec![0x83, 0],
            vec![0x83, 49],
            vec![0xfb, 7],
        ] {
            assert!(opus_duration(&data).is_err());
        }
    }
}
