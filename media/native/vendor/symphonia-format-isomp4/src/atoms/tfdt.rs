// Symphonia
// Copyright (c) 2019-2026 The Project Symphonia Developers.
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

use crate::atoms::{Atom, AtomHeader, AtomIterator, ReadAtom, Result, decode_error};

#[derive(Debug)]
pub struct TfdtAtom {
    pub base_decode_time: u64,
}

impl Atom for TfdtAtom {
    fn read<R: ReadAtom>(it: &mut AtomIterator<R>, _header: &AtomHeader) -> Result<Self> {
        let (version, flags) = it.read_extended_header()?;
        if flags != 0 || version > 1 {
            return decode_error("isomp4 (tfdt): invalid version or flags");
        }
        let base_decode_time = if version == 0 {
            u64::from(it.read_u32()?)
        } else {
            it.read_u64()?
        };
        if base_decode_time > i64::MAX as u64 {
            return decode_error("isomp4 (tfdt): timestamp overflow");
        }
        Ok(Self { base_decode_time })
    }
}
