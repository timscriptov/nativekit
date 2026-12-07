use crate::Result;

pub fn rgba_size(width: usize, height: usize) -> Result<usize> {
    if width == 0 || height == 0 || width > 4096 || height > 4096 {
        return Err("Invalid capture image dimensions".into());
    }
    width
        .checked_mul(height)
        .and_then(|n| n.checked_mul(4))
        .ok_or_else(|| "Image size overflow".into())
}

pub struct Plane<'a> {
    pub data: &'a [u8],
    pub row: usize,
    pub pixel: usize,
}
impl Plane<'_> {
    fn at(&self, x: usize, y: usize) -> Result<i32> {
        if self.row == 0 || self.pixel == 0 {
            return Err("Invalid YUV plane stride".into());
        }
        y.checked_mul(self.row)
            .and_then(|n| x.checked_mul(self.pixel).and_then(|x| n.checked_add(x)))
            .and_then(|n| self.data.get(n))
            .map(|&v| i32::from(v))
            .ok_or_else(|| "Truncated camera plane".into())
    }
}

/** Android YUV_420_888 planes can have padding and overlapping/interleaved chroma. */
pub fn yuv_rgba(
    width: usize,
    height: usize,
    planes: [Plane<'_>; 3],
    rotation: u32,
    mirror: bool,
) -> Result<(u32, u32, Vec<u8>)> {
    if !matches!(rotation, 0 | 90 | 180 | 270) {
        return Err("Invalid camera rotation".into());
    }
    let length = rgba_size(width, height)?;
    let (out_w, out_h) = if rotation % 180 == 0 {
        (width, height)
    } else {
        (height, width)
    };
    let mut out = vec![0u8; length];
    for y in 0..height {
        for x in 0..width {
            let luma = (planes[0].at(x, y)? - 16).max(0);
            let u = planes[1].at(x / 2, y / 2)? - 128;
            let v = planes[2].at(x / 2, y / 2)? - 128;
            let (mut ox, oy) = match rotation {
                90 => (height - 1 - y, x),
                180 => (width - 1 - x, height - 1 - y),
                270 => (y, width - 1 - x),
                _ => (x, y),
            };
            if mirror {
                ox = out_w - 1 - ox;
            }
            let at = (oy * out_w + ox) * 4;
            out[at] = ((298 * luma + 409 * v + 128) >> 8).clamp(0, 255) as u8;
            out[at + 1] = ((298 * luma - 100 * u - 208 * v + 128) >> 8).clamp(0, 255) as u8;
            out[at + 2] = ((298 * luma + 516 * u + 128) >> 8).clamp(0, 255) as u8;
            out[at + 3] = 255;
        }
    }
    Ok((out_w as u32, out_h as u32, out))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn padded_interleaved_planes_rotate_and_mirror_without_touching_input() {
        let y = [16, 235, 99, 99, 81, 145];
        let uv = [128, 128, 9];
        let planes = || {
            [
                Plane {
                    data: &y,
                    row: 4,
                    pixel: 1,
                },
                Plane {
                    data: &uv,
                    row: 3,
                    pixel: 2,
                },
                Plane {
                    data: &uv[1..],
                    row: 3,
                    pixel: 2,
                },
            ]
        };
        let (w, h, plain) = yuv_rgba(2, 2, planes(), 0, false).unwrap();
        assert_eq!((w, h), (2, 2));
        assert_eq!(&plain[..8], &[0, 0, 0, 255, 255, 255, 255, 255]);
        let (_, _, rotated) = yuv_rgba(2, 2, planes(), 90, true).unwrap();
        for (i, j) in [(0, 0), (1, 2), (2, 1), (3, 3)] {
            assert_eq!(&rotated[i * 4..i * 4 + 4], &plain[j * 4..j * 4 + 4]);
        }
        assert_eq!(y, [16, 235, 99, 99, 81, 145]);
        assert!(yuv_rgba(3, 3, planes(), 0, false).is_err());
        assert!(rgba_size(usize::MAX, 10).is_err());
    }
}
