//! SDR plane conversion shared by OS decoders. Pointers stay in the OS adapter.
use crate::{ErrorKind, MediaError, Result, VideoInfo};

fn unsupported() -> MediaError {
    MediaError::new(ErrorKind::Unsupported, "Unsupported video color profile")
}
#[derive(Clone, Copy, Debug)]
pub(crate) struct Profile {
    pub full_range: bool,
    pub primaries: u8,
    pub transfer: u8,
    pub matrix: u8,
}
impl Profile {
    pub fn from_info(info: &VideoInfo) -> Self {
        let c = info.color.as_ref();
        let hd = info.height > 576 || c.and_then(|c| c.matrix) == Some(1);
        let known = |v: Option<u8>, fallback| v.filter(|v| *v != 2).unwrap_or(fallback);
        Self {
            full_range: c.is_some_and(|c| c.full_range),
            primaries: known(c.and_then(|c| c.primaries), if hd { 1 } else { 6 }),
            transfer: known(c.and_then(|c| c.transfer), 1),
            matrix: known(c.and_then(|c| c.matrix), if hd { 1 } else { 6 }),
        }
    }
}
pub(crate) struct Plane<'a> {
    pub data: &'a [u8],
    pub row: usize,
    pub pixel: usize,
}
impl Plane<'_> {
    fn at(&self, x: usize, y: usize) -> Result<u8> {
        if self.row == 0 || self.pixel == 0 {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Invalid video plane stride",
            ));
        }
        y.checked_mul(self.row)
            .and_then(|v| x.checked_mul(self.pixel).and_then(|x| v.checked_add(x)))
            .and_then(|at| self.data.get(at).copied())
            .ok_or_else(|| MediaError::new(ErrorKind::Decode, "Video plane is truncated"))
    }
}
type Matrix = [[f64; 3]; 3];
fn inverse(m: Matrix) -> Matrix {
    let [[a, b, c], [d, e, f], [g, h, i]] = m;
    let n = [
        [e * i - f * h, c * h - b * i, b * f - c * e],
        [f * g - d * i, a * i - c * g, c * d - a * f],
        [d * h - e * g, b * g - a * h, a * e - b * d],
    ];
    let determinant = a * n[0][0] + b * n[1][0] + c * n[2][0];
    n.map(|row| row.map(|v| v / determinant))
}
fn multiply(a: Matrix, b: Matrix) -> Matrix {
    std::array::from_fn(|i| std::array::from_fn(|j| (0..3).map(|k| a[i][k] * b[k][j]).sum()))
}
fn rgb_xyz(p: [f64; 6]) -> Matrix {
    let m = std::array::from_fn(|i| {
        std::array::from_fn(|j| match i {
            0 => p[j * 2] / p[j * 2 + 1],
            1 => 1.0,
            _ => (1.0 - p[j * 2] - p[j * 2 + 1]) / p[j * 2 + 1],
        })
    });
    let inv = inverse(m);
    let white = [0.3127 / 0.329, 1.0, (1.0 - 0.3127 - 0.329) / 0.329];
    let scale: [f64; 3] = inv.map(|row| row.into_iter().zip(white).map(|(a, b)| a * b).sum());
    std::array::from_fn(|i| std::array::from_fn(|j| m[i][j] * scale[j]))
}
fn linear(v: f64, transfer: u8) -> f64 {
    match transfer {
        4 => v.signum() * v.abs().powf(2.2),
        5 => v.signum() * v.abs().powf(2.8),
        8 => v,
        13 => {
            if v <= 0.04045 {
                v / 12.92
            } else {
                ((v + 0.055) / 1.055).powf(2.4)
            }
        }
        7 => {
            if v < 0.0912 {
                v / 4.0
            } else {
                ((v + 0.1115) / 1.1115).powf(1.0 / 0.45)
            }
        }
        _ => {
            if v < 0.081 {
                v / 4.5
            } else {
                ((v + 0.099) / 1.099).powf(1.0 / 0.45)
            }
        }
    }
}
fn srgb(v: f64) -> u8 {
    let v = if v <= 0.0031308 {
        v * 12.92
    } else {
        1.055 * v.powf(1.0 / 2.4) - 0.055
    };
    (v * 255.0).round().clamp(0.0, 255.0) as u8
}
pub(crate) struct Converter {
    profile: Profile,
    gamut: Option<Matrix>,
    coefficients: [f64; 3],
    direct: Box<[u8; 4097]>,
    input: Box<[f64; 4097]>,
    output: Box<[u8; 4097]>,
}
impl Converter {
    pub fn new(profile: Profile) -> Result<Self> {
        if !matches!(profile.transfer, 1 | 4 | 5 | 6 | 7 | 8 | 13 | 14 | 15) {
            return Err(unsupported());
        }
        let primary = match profile.primaries {
            1 => [0.64, 0.33, 0.30, 0.60, 0.15, 0.06],
            5 => [0.64, 0.33, 0.29, 0.60, 0.15, 0.06],
            6 => [0.630, 0.340, 0.310, 0.595, 0.155, 0.070],
            9 => [0.708, 0.292, 0.170, 0.797, 0.131, 0.046],
            12 => [0.680, 0.320, 0.265, 0.690, 0.150, 0.060],
            _ => return Err(unsupported()),
        };
        let [kr, kb]: [f64; 2] = match profile.matrix {
            1 => [0.2126, 0.0722],
            5 | 6 => [0.299, 0.114],
            7 => [0.212, 0.087],
            9 => [0.2627, 0.0593],
            _ => return Err(unsupported()),
        };
        let kg = 1.0 - kr - kb;
        Ok(Self {
            profile,
            gamut: if profile.primaries == 1 {
                None
            } else {
                Some(multiply(
                    inverse(rgb_xyz([0.64, 0.33, 0.30, 0.60, 0.15, 0.06])),
                    rgb_xyz(primary),
                ))
            },
            coefficients: [
                2.0 * (1.0 - kr),
                -2.0 * kb * (1.0 - kb) / kg,
                -2.0 * kr * (1.0 - kr) / kg,
            ],
            direct: Box::new(std::array::from_fn(|i| {
                srgb(linear(i as f64 / 4096.0, profile.transfer))
            })),
            input: Box::new(std::array::from_fn(|i| {
                linear(i as f64 / 4096.0 * 3.0 - 1.0, profile.transfer)
            })),
            output: Box::new(std::array::from_fn(|i| srgb(i as f64 / 4096.0))),
        })
    }
    fn rgb(&self, rgb: [f64; 3]) -> [u8; 3] {
        if let Some(matrix) = self.gamut {
            let input = rgb.map(|v| {
                if !(-1.0..=2.0).contains(&v) {
                    linear(v, self.profile.transfer)
                } else {
                    self.input[((v + 1.0) * 4096.0 / 3.0).round() as usize]
                }
            });
            matrix.map(|row| {
                self.output[(row.into_iter().zip(input).map(|(a, b)| a * b).sum::<f64>() * 4096.0)
                    .round()
                    .clamp(0.0, 4096.0) as usize]
            })
        } else {
            rgb.map(|v| self.direct[(v * 4096.0).round().clamp(0.0, 4096.0) as usize])
        }
    }
    pub fn yuv420(&self, planes: [Plane<'_>; 3], crop: [usize; 4]) -> Result<Vec<u8>> {
        let [left, top, width, height] = crop;
        let size = width
            .checked_mul(height)
            .filter(|n| *n > 0 && *n <= 64 * 1024 * 1024)
            .and_then(|n| n.checked_mul(4))
            .ok_or_else(|| MediaError::new(ErrorKind::Limit, "Invalid decoded video dimensions"))?;
        let mut out = vec![0; size];
        let yo = if self.profile.full_range { 0.0 } else { 16.0 };
        let yr = if self.profile.full_range {
            255.0
        } else {
            219.0
        };
        let cr = if self.profile.full_range {
            255.0
        } else {
            224.0
        };
        let kb = match self.profile.matrix {
            1 => 0.0722,
            5 | 6 => 0.114,
            7 => 0.087,
            _ => 0.0593,
        };
        for y in 0..height {
            for x in 0..width {
                let sx = left
                    .checked_add(x)
                    .ok_or_else(|| MediaError::new(ErrorKind::Limit, "Video crop overflow"))?;
                let sy = top
                    .checked_add(y)
                    .ok_or_else(|| MediaError::new(ErrorKind::Limit, "Video crop overflow"))?;
                let yy = (f64::from(planes[0].at(sx, sy)?) - yo) / yr;
                let u = (f64::from(planes[1].at(sx / 2, sy / 2)?) - 128.0) / cr;
                let v = (f64::from(planes[2].at(sx / 2, sy / 2)?) - 128.0) / cr;
                let rgb = self.rgb([
                    yy + self.coefficients[0] * v,
                    yy + self.coefficients[1] * u + self.coefficients[2] * v,
                    yy + 2.0 * (1.0 - kb) * u,
                ]);
                let at = (y * width + x) * 4;
                out[at..at + 3].copy_from_slice(&rgb);
                out[at + 3] = 255;
            }
        }
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn profile() -> Profile {
        Profile {
            full_range: false,
            primaries: 1,
            transfer: 1,
            matrix: 1,
        }
    }
    #[test]
    fn known_bt709_gray_padded_interleaved_and_odd_crop() {
        let c = Converter::new(profile()).unwrap();
        let y = [126; 36];
        let uv = [128; 12];
        let image = c
            .yuv420(
                [
                    Plane {
                        data: &y,
                        row: 6,
                        pixel: 1,
                    },
                    Plane {
                        data: &uv,
                        row: 6,
                        pixel: 2,
                    },
                    Plane {
                        data: &uv[1..],
                        row: 6,
                        pixel: 2,
                    },
                ],
                [1, 1, 3, 3],
            )
            .unwrap();
        assert_eq!(image.len(), 36);
        assert!(image.chunks_exact(4).all(|p| p == [140, 140, 140, 255]));
    }
    #[test]
    fn range_gamut_transfer_and_invalid_planes() {
        for primaries in [1, 5, 6, 9, 12] {
            let c = Converter::new(Profile {
                primaries,
                ..profile()
            })
            .unwrap();
            let rgb = c.rgb([0.5; 3]);
            assert!(rgb.into_iter().all(|v| (138..=140).contains(&v)));
        }
        assert_eq!(
            Converter::new(Profile {
                transfer: 13,
                ..profile()
            })
            .unwrap()
            .rgb([0.5; 3]),
            [128; 3]
        );
        assert_eq!(
            Converter::new(Profile {
                transfer: 8,
                ..profile()
            })
            .unwrap()
            .rgb([0.5; 3]),
            [188; 3]
        );
        assert!(
            Converter::new(Profile {
                transfer: 16,
                ..profile()
            })
            .is_err()
        );
        let c = Converter::new(profile()).unwrap();
        let p = || Plane {
            data: &[128],
            row: 1,
            pixel: 1,
        };
        assert!(c.yuv420([p(), p(), p()], [0, 0, 2, 2]).is_err());
        assert!(c.yuv420([p(), p(), p()], [0, 0, 0, 1]).is_err());
    }
}
