// Symphonia
// Copyright (c) 2019-2026 The Project Symphonia Developers.
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

use crate::atoms::{
    Atom, AtomHeader, AtomIterator, ReadAtom, Result, decode_error,
    limits::MAX_TABLE_INITIAL_CAPACITY,
};

/// Composition time atom.
#[allow(dead_code)]
#[derive(Debug)]
pub struct CttsAtom {
    entries: Vec<(u32, i64)>,
    pub sample_count: u32,
    pub minimum_offset: i64,
}

impl CttsAtom {
    pub fn offset(&self, sample: u32) -> Option<i64> {
        self.entries
            .get(self.entries.partition_point(|(end, _)| *end <= sample))
            .map(|(_, offset)| *offset)
    }
}

impl Atom for CttsAtom {
    fn read<R: ReadAtom>(it: &mut AtomIterator<R>, header: &AtomHeader) -> Result<Self> {
        let (version, flags) = it.read_extended_header()?;
        if version > 1 || flags != 0 {
            return decode_error("isomp4 (ctts): invalid version or flags");
        }
        let count = it.read_u32()?;
        if header
            .data_size()
            .is_some_and(|size| size < 8 + u64::from(count) * 8)
        {
            return decode_error("isomp4 (ctts): entries exceed atom size");
        }
        let mut entries = Vec::with_capacity(MAX_TABLE_INITIAL_CAPACITY.min(count as usize));
        let mut sample_count = 0u32;
        let mut minimum_offset = 0i64;
        for _ in 0..count {
            let samples = it.read_u32()?;
            if samples == 0 {
                return decode_error("isomp4 (ctts): empty sample run");
            }
            sample_count = sample_count.checked_add(samples).ok_or(
                symphonia_core::errors::Error::DecodeError("isomp4 (ctts): sample count overflow"),
            )?;
            let value = it.read_u32()?;
            let offset = if version == 0 {
                i64::from(value)
            } else {
                i64::from(value as i32)
            };
            minimum_offset = minimum_offset.min(offset);
            entries.push((sample_count, offset));
        }
        Ok(Self {
            entries,
            sample_count,
            minimum_offset,
        })
    }
}
