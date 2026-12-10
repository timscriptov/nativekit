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

#[allow(dead_code)]
#[derive(Debug)]
pub struct StssAtom {
    samples: Vec<u32>,
}

impl StssAtom {
    pub fn is_sync(&self, sample: u32) -> bool {
        self.samples.binary_search(&sample).is_ok()
    }
    pub fn previous_sync(&self, sample: u32) -> Option<u32> {
        self.samples
            .get(
                self.samples
                    .partition_point(|s| *s <= sample)
                    .checked_sub(1)?,
            )
            .copied()
    }
    pub fn validate_count(&self, count: u32) -> bool {
        self.samples.last().is_none_or(|last| *last < count)
    }
}

impl Atom for StssAtom {
    fn read<R: ReadAtom>(it: &mut AtomIterator<R>, header: &AtomHeader) -> Result<Self> {
        let (version, flags) = it.read_extended_header()?;
        if version != 0 || flags != 0 {
            return decode_error("isomp4 (stss): invalid version or flags");
        }
        let count = it.read_u32()?;
        if header
            .data_size()
            .is_some_and(|size| size < 8 + u64::from(count) * 4)
        {
            return decode_error("isomp4 (stss): entries exceed atom size");
        }
        let mut samples = Vec::with_capacity(MAX_TABLE_INITIAL_CAPACITY.min(count as usize));
        for _ in 0..count {
            let sample =
                it.read_u32()?
                    .checked_sub(1)
                    .ok_or(symphonia_core::errors::Error::DecodeError(
                        "isomp4 (stss): sample numbers start at one",
                    ))?;
            if samples.last().is_some_and(|last| *last >= sample) {
                return decode_error("isomp4 (stss): unordered sync samples");
            }
            samples.push(sample);
        }
        Ok(Self { samples })
    }
}
