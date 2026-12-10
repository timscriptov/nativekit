//! Bounded AVC configuration / length-prefixed AU conversion for native codecs.
use crate::{ErrorKind, MediaError, Result};
fn invalid() -> MediaError {
    MediaError::new(ErrorKind::Decode, "Invalid AVC access unit")
}
pub(crate) struct AvcConfig {
    pub length_bytes: usize,
    pub sps: Vec<u8>,
    pub pps: Vec<u8>,
}
impl AvcConfig {
    #[cfg(any(target_vendor = "apple", test))]
    pub fn reference_picture(&self, input: &[u8]) -> Result<Option<bool>> {
        let mut at = 0;
        while at < input.len() {
            let nal = self.nal(input, &mut at)?;
            if matches!(nal[0] & 31, 1 | 5) {
                let mut rbsp = Vec::with_capacity(nal.len().min(64));
                let mut zeros = 0;
                for &b in nal.iter().skip(1).take(64) {
                    if zeros >= 2 && b == 3 {
                        zeros = 0;
                        continue;
                    }
                    rbsp.push(b);
                    zeros = if b == 0 { zeros + 1 } else { 0 };
                }
                let mut bit = 0usize;
                let mut ue = || -> Result<u32> {
                    let read = |at: &mut usize| -> Result<u8> {
                        let b = *rbsp.get(*at / 8).ok_or_else(invalid)?;
                        let v = (b >> (7 - *at % 8)) & 1;
                        *at += 1;
                        Ok(v)
                    };
                    let mut zeros = 0;
                    while read(&mut bit)? == 0 {
                        zeros += 1;
                        if zeros > 31 {
                            return Err(invalid());
                        }
                    }
                    let mut suffix = 0u32;
                    for _ in 0..zeros {
                        suffix = (suffix << 1) | u32::from(read(&mut bit)?);
                    }
                    Ok(((1u32 << zeros) - 1) + suffix)
                };
                ue()?;
                let slice_type = ue()?;
                if slice_type > 9 {
                    return Err(invalid());
                }
                return Ok(Some(slice_type % 5 != 1));
            }
        }
        Ok(None)
    }
    pub fn from_hex(hex: &str) -> Result<Self> {
        if hex.len() > 2048 || !hex.len().is_multiple_of(2) {
            return Err(invalid());
        }
        let mut bytes = Vec::with_capacity(hex.len() / 2);
        for pair in hex.as_bytes().chunks_exact(2) {
            let digit = |b: u8| match b {
                b'0'..=b'9' => Ok(b - b'0'),
                b'a'..=b'f' => Ok(b - b'a' + 10),
                b'A'..=b'F' => Ok(b - b'A' + 10),
                _ => Err(invalid()),
            };
            bytes.push(digit(pair[0])? * 16 + digit(pair[1])?);
        }
        Self::parse(&bytes)
    }
    fn parse(data: &[u8]) -> Result<Self> {
        if data.len() < 7 || data.len() > 1024 || data[0] != 1 {
            return Err(invalid());
        }
        let length_bytes = usize::from(data[4] & 3) + 1;
        if length_bytes == 3 {
            return Err(invalid());
        }
        let mut at = 6;
        let mut sps = Vec::new();
        let mut pps = Vec::new();
        let mut group = |count: usize, kind: u8, out: &mut Vec<u8>| -> Result<()> {
            if count == 0 {
                return Err(invalid());
            }
            for _ in 0..count {
                let n = data.get(at..at + 2).ok_or_else(invalid)?;
                at += 2;
                let n = usize::from(u16::from_be_bytes([n[0], n[1]]));
                let nal = data.get(at..at + n).ok_or_else(invalid)?;
                at += n;
                if nal.is_empty() || nal[0] & 31 != kind {
                    return Err(invalid());
                }
                out.extend_from_slice(&[0, 0, 0, 1]);
                out.extend_from_slice(nal);
            }
            Ok(())
        };
        group(usize::from(data[5] & 31), 7, &mut sps)?;
        // End the mutable borrow of `at` before reading the PPS count.
        drop(group);
        let count = usize::from(*data.get(at).ok_or_else(invalid)?);
        at += 1;
        if count == 0 {
            return Err(invalid());
        }
        for _ in 0..count {
            let n = data.get(at..at + 2).ok_or_else(invalid)?;
            at += 2;
            let n = usize::from(u16::from_be_bytes([n[0], n[1]]));
            let nal = data.get(at..at + n).ok_or_else(invalid)?;
            at += n;
            if nal.is_empty() || nal[0] & 31 != 8 {
                return Err(invalid());
            }
            pps.extend_from_slice(&[0, 0, 0, 1]);
            pps.extend_from_slice(nal);
        }
        Ok(Self {
            length_bytes,
            sps,
            pps,
        })
    }
    #[cfg(any(target_os = "android", target_os = "windows", test))]
    pub fn write_packet(&self, input: &[u8], output: &mut [u8]) -> Result<usize> {
        let mut at = 0;
        let mut required = 0usize;
        while at < input.len() {
            let n = self.nal(input, &mut at)?;
            required = required.checked_add(n.len() + 4).ok_or_else(invalid)?;
        }
        if required == 0 {
            return Err(invalid());
        }
        if required > output.len() {
            return Err(MediaError::new(
                ErrorKind::Limit,
                "AVC access unit exceeds the codec input buffer",
            ));
        }
        at = 0;
        let mut written = 0;
        while at < input.len() {
            let nal = self.nal(input, &mut at)?;
            output[written..written + 4].copy_from_slice(&[0, 0, 0, 1]);
            written += 4;
            output[written..written + nal.len()].copy_from_slice(nal);
            written += nal.len();
        }
        Ok(written)
    }
    fn nal<'a>(&self, data: &'a [u8], at: &mut usize) -> Result<&'a [u8]> {
        let mut size = 0usize;
        for byte in data.get(*at..*at + self.length_bytes).ok_or_else(invalid)? {
            size = (size << 8) | usize::from(*byte);
        }
        *at += self.length_bytes;
        if size == 0 {
            return Err(invalid());
        }
        let end = at.checked_add(size).ok_or_else(invalid)?;
        let nal = data.get(*at..end).ok_or_else(invalid)?;
        *at = end;
        Ok(nal)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn configuration_and_multiple_nals_preserve_payload_and_guards() {
        let cfg = AvcConfig::from_hex("0164001fffe1000267010100026802").unwrap();
        assert_eq!(cfg.sps, [0, 0, 0, 1, 0x67, 1]);
        assert_eq!(cfg.pps, [0, 0, 0, 1, 0x68, 2]);
        let packet = [0, 0, 0, 2, 0x65, 7, 0, 0, 0, 1, 0x41];
        let mut out = [99; 32];
        let n = cfg.write_packet(&packet, &mut out[3..29]).unwrap();
        assert_eq!(n, 11);
        assert_eq!(&out[3..3 + n], &[0, 0, 0, 1, 0x65, 7, 0, 0, 0, 1, 0x41]);
        assert!(out[..3].iter().chain(out[3 + n..].iter()).all(|v| *v == 99));
        let mut short = [42; 10];
        assert_eq!(
            cfg.write_packet(&packet, &mut short).unwrap_err().kind,
            ErrorKind::Limit
        );
        assert_eq!(short, [42; 10]);
        for bytes in [
            &[][..],
            &[0, 0, 0, 0],
            &[0, 0, 0, 5, 1],
            &[0xff, 0xff, 0xff, 0xff],
        ] {
            assert!(cfg.write_packet(bytes, &mut out).is_err());
        }
    }
    #[test]
    fn one_and_two_byte_lengths_expand_without_partial_writes() {
        for length_bytes in [1, 2] {
            let cfg = AvcConfig {
                length_bytes,
                sps: vec![],
                pps: vec![],
            };
            let input = if length_bytes == 1 {
                vec![1, 0x65, 2, 1, 2]
            } else {
                vec![0, 1, 0x65, 0, 2, 1, 2]
            };
            let mut out = [0; 11];
            assert_eq!(cfg.write_packet(&input, &mut out).unwrap(), 11);
            assert_eq!(out, [0, 0, 0, 1, 0x65, 0, 0, 0, 1, 1, 2]);
        }
        assert!(AvcConfig::from_hex("0164001ffee1000267010100026802").is_err());
        assert!(AvcConfig::from_hex("xx").is_err());
    }
    #[test]
    fn picture_groups_distinguish_reference_and_b_slices() {
        let cfg = AvcConfig {
            length_bytes: 1,
            sps: vec![],
            pps: vec![],
        };
        assert_eq!(cfg.reference_picture(&[2, 0x41, 0xc0]).unwrap(), Some(true));
        assert_eq!(
            cfg.reference_picture(&[2, 0x41, 0xa0]).unwrap(),
            Some(false)
        );
        assert_eq!(cfg.reference_picture(&[2, 0x65, 0xb0]).unwrap(), Some(true));
        assert_eq!(
            cfg.reference_picture(&[1, 0x06, 2, 0x41, 0xa0]).unwrap(),
            Some(false)
        );
        assert_eq!(cfg.reference_picture(&[1, 0x67]).unwrap(), None);
        assert!(cfg.reference_picture(&[2, 0x41, 0]).is_err());
    }
}
