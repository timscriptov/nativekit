// Symphonia
// Copyright (c) 2019-2026 The Project Symphonia Developers.
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

use symphonia_core::util::bits;

use crate::atoms::{Atom, AtomHeader, AtomIterator, ReadAtom, Result};
use crate::atoms::{decode_error, limits::*};

/// Edit list entry.
#[allow(dead_code)]
#[derive(Debug)]
pub struct ElstEntry {
    segment_duration: u64,
    media_time: i64,
    media_rate_int: i16,
    media_rate_frac: i16,
}

/// Edit list atom.
#[allow(dead_code)]
#[derive(Debug)]
pub struct ElstAtom {
    entries: Vec<ElstEntry>,
}

impl ElstAtom {
    /// A leading empty edit followed by one untrimmed media edit, as written by the
    /// SDK's fragmented MP4 recorder. Other edit shapes retain legacy behavior.
    pub(crate) fn leading_empty(
        &self,
        media_duration: u64,
        movie_scale: u32,
        media_scale: u32,
    ) -> Option<u64> {
        let [empty, media] = self.entries.as_slice() else {
            return None;
        };
        if empty.media_time != -1
            || media.media_time != 0
            || [empty, media]
                .iter()
                .any(|e| (e.media_rate_int, e.media_rate_frac) != (1, 0))
            || empty.segment_duration == 0
            || media_duration == 0
            || u128::from(media.segment_duration) * u128::from(media_scale)
                != u128::from(media_duration) * u128::from(movie_scale)
        {
            return None;
        }
        let scaled = u128::from(empty.segment_duration) * u128::from(media_scale);
        u64::try_from((scaled + u128::from(movie_scale / 2)) / u128::from(movie_scale)).ok()
    }
}

impl Atom for ElstAtom {
    fn read<R: ReadAtom>(it: &mut AtomIterator<R>, _header: &AtomHeader) -> Result<Self> {
        let (version, _) = it.read_extended_header()?;

        if version > 1 {
            return decode_error("isomp4 (elst): invalid tkhd version");
        }

        let entry_count = it.read_u32()?;

        // Limit the maximum initial capacity to prevent malicious files from using all the
        // available memory.
        let mut entries = Vec::with_capacity(MAX_TABLE_INITIAL_CAPACITY.min(entry_count as usize));

        for _ in 0..entry_count {
            let (segment_duration, media_time) = match version {
                0 => (
                    u64::from(it.read_u32()?),
                    i64::from(bits::sign_extend_leq32_to_i32(it.read_u32()?, 32)),
                ),
                1 => (
                    it.read_u64()?,
                    bits::sign_extend_leq64_to_i64(it.read_u64()?, 64),
                ),
                _ => unreachable!(),
            };

            let media_rate_int = bits::sign_extend_leq16_to_i16(it.read_u16()?, 16);
            let media_rate_frac = bits::sign_extend_leq16_to_i16(it.read_u16()?, 16);

            entries.push(ElstEntry {
                segment_duration,
                media_time,
                media_rate_int,
                media_rate_frac,
            });
        }

        Ok(ElstAtom { entries })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn edits() -> ElstAtom {
        ElstAtom {
            entries: vec![
                ElstEntry {
                    segment_duration: 9622,
                    media_time: -1,
                    media_rate_int: 1,
                    media_rate_frac: 0,
                },
                ElstEntry {
                    segment_duration: 29824,
                    media_time: 0,
                    media_rate_int: 1,
                    media_rate_frac: 0,
                },
            ],
        }
    }

    #[test]
    fn converts_leading_empty_edit_to_track_ticks() {
        let edits = edits();
        assert_eq!(edits.leading_empty(29824, 48000, 48000), Some(9622));
        assert_eq!(edits.leading_empty(1864, 48000, 3000), Some(601));
    }

    #[test]
    fn ignores_edits_that_require_trimming_or_a_non_unit_rate() {
        let mut edits = edits();
        assert_eq!(edits.leading_empty(29825, 48000, 48000), None);
        edits.entries[1].media_time = 1;
        assert_eq!(edits.leading_empty(29824, 48000, 48000), None);
        edits.entries[1].media_time = 0;
        edits.entries[1].media_rate_frac = 1;
        assert_eq!(edits.leading_empty(29824, 48000, 48000), None);
    }
}
