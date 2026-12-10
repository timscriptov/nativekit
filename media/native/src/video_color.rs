//! Bounded codec color metadata (H.264 7.3.2.1 / Annex E; VP9 keyframe header).
use crate::{ErrorKind, MediaError, Result};
use serde::Serialize;

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct VideoColorInfo {
    pub full_range: bool,
    pub primaries: Option<u8>,
    pub transfer: Option<u8>,
    pub matrix: Option<u8>,
}
fn invalid() -> MediaError {
    MediaError::new(ErrorKind::Decode, "Invalid video color header")
}
struct Bits<'a> {
    data: &'a [u8],
    at: usize,
}
impl Bits<'_> {
    fn bits(&mut self, n: usize) -> Result<u32> {
        if n > 32 {
            return Err(invalid());
        }
        let mut out = 0;
        for _ in 0..n {
            let b = *self.data.get(self.at / 8).ok_or_else(invalid)?;
            out = (out << 1) | u32::from((b >> (7 - self.at % 8)) & 1);
            self.at += 1;
        }
        Ok(out)
    }
    fn flag(&mut self) -> Result<bool> {
        Ok(self.bits(1)? != 0)
    }
    fn ue(&mut self) -> Result<u32> {
        let mut zeros = 0;
        while !self.flag()? {
            zeros += 1;
            if zeros > 31 {
                return Err(invalid());
            }
        }
        Ok(((1u32 << zeros) - 1) + self.bits(zeros)?)
    }
    fn se(&mut self) -> Result<i64> {
        let n = i64::from(self.ue()?);
        Ok(if n & 1 != 0 { (n + 1) / 2 } else { -n / 2 })
    }
}
fn sps(nal: &[u8]) -> Result<Option<VideoColorInfo>> {
    if nal.is_empty() || nal[0] & 0x9f != 7 {
        return Err(invalid());
    }
    let mut rbsp = Vec::with_capacity(nal.len());
    let mut zeros = 0;
    for (i, &b) in nal.iter().enumerate().skip(1) {
        if zeros >= 2 && b == 3 {
            if nal.get(i + 1).is_none_or(|b| *b > 3) {
                return Err(invalid());
            }
            zeros = 0;
            continue;
        }
        rbsp.push(b);
        zeros = if b == 0 { zeros + 1 } else { 0 };
    }
    let mut r = Bits { data: &rbsp, at: 0 };
    let profile = r.bits(8)?;
    r.bits(16)?;
    r.ue()?;
    if [
        100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135, 144,
    ]
    .contains(&profile)
    {
        let chroma = r.ue()?;
        if chroma > 3 {
            return Err(invalid());
        }
        if chroma == 3 {
            r.flag()?;
        }
        r.ue()?;
        r.ue()?;
        r.flag()?;
        if r.flag()? {
            for list in 0..if chroma == 3 { 12 } else { 8 } {
                if r.flag()? {
                    let (mut last, mut next) = (8i64, 8i64);
                    for _ in 0..if list < 6 { 16 } else { 64 } {
                        if next != 0 {
                            next = (last + r.se()?).rem_euclid(256);
                        }
                        if next != 0 {
                            last = next;
                        }
                    }
                }
            }
        }
    }
    r.ue()?;
    match r.ue()? {
        0 => {
            r.ue()?;
        }
        1 => {
            r.flag()?;
            r.se()?;
            r.se()?;
            let count = r.ue()?;
            if count > 256 {
                return Err(invalid());
            }
            for _ in 0..count {
                r.se()?;
            }
        }
        2 => {}
        _ => return Err(invalid()),
    }
    r.ue()?;
    r.flag()?;
    r.ue()?;
    r.ue()?;
    if !r.flag()? {
        r.flag()?;
    }
    r.flag()?;
    if r.flag()? {
        for _ in 0..4 {
            r.ue()?;
        }
    }
    if !r.flag()? {
        return Ok(None);
    }
    if r.flag()? && r.bits(8)? == 255 {
        r.bits(16)?;
        r.bits(16)?;
    }
    if r.flag()? {
        r.flag()?;
    }
    if !r.flag()? {
        return Ok(None);
    }
    r.bits(3)?;
    let full_range = r.flag()?;
    let mut color = VideoColorInfo {
        full_range,
        primaries: None,
        transfer: None,
        matrix: None,
    };
    if r.flag()? {
        color.primaries = Some(r.bits(8)? as u8);
        color.transfer = Some(r.bits(8)? as u8);
        color.matrix = Some(r.bits(8)? as u8);
    }
    Ok(Some(color))
}
pub(crate) fn avc_color(data: &[u8]) -> Result<Option<VideoColorInfo>> {
    if data.len() < 7 || data.len() > 1024 || data[0] != 1 {
        return Err(invalid());
    }
    let mut at = 6;
    let mut result = None;
    for _ in 0..data[5] & 31 {
        let bytes = data.get(at..at + 2).ok_or_else(invalid)?;
        let n = u16::from_be_bytes([bytes[0], bytes[1]]) as usize;
        at += 2;
        let value = sps(data.get(at..at + n).ok_or_else(invalid)?)?;
        at += n;
        if let Some(value) = value {
            if result.as_ref().is_some_and(|c| c != &value) {
                return Err(MediaError::new(
                    ErrorKind::Unsupported,
                    "AVC configuration changes color between sequence headers",
                ));
            }
            result = Some(value);
        }
    }
    Ok(result)
}
pub(crate) fn vp9_color(data: &[u8]) -> Result<Option<VideoColorInfo>> {
    let mut r = Bits { data, at: 0 };
    if r.bits(2)? != 2 {
        return Err(invalid());
    }
    let profile = r.bits(1)? | (r.bits(1)? << 1);
    if profile == 3 {
        r.flag()?;
    }
    if r.flag()? || r.flag()? {
        return Err(invalid());
    }
    r.flag()?;
    r.flag()?;
    if r.bits(24)? != 0x498342 {
        return Err(invalid());
    }
    let depth = if profile >= 2 {
        if r.flag()? { 12 } else { 10 }
    } else {
        8
    };
    let cs = r.bits(3)?;
    let full_range = if cs == 7 { true } else { r.flag()? };
    let codes = match cs {
        1 | 3 => Some((6, 6, 6)),
        2 => Some((1, 1, 1)),
        4 => Some((7, 7, 7)),
        5 => Some((9, if depth == 12 { 15 } else { 14 }, 9)),
        7 => Some((1, 13, 0)),
        _ => None,
    };
    Ok(Some(VideoColorInfo {
        full_range,
        primaries: codes.map(|v| v.0),
        transfer: codes.map(|v| v.1),
        matrix: codes.map(|v| v.2),
    }))
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn malformed_headers_are_bounded() {
        for n in 0..1024 {
            let data = vec![0u8; n];
            assert!(avc_color(&data).is_err());
        }
        assert!(vp9_color(&[]).is_err());
    }
}
