//! CPU-only QR encoding and recognition; camera and image codecs belong to the host.
use qrcodegen::{QrCode as Symbol, QrCodeEcc};

mod abi;
pub use abi::*;

#[cfg(target_arch = "wasm32")]
mod wasm;

pub const MAX_EDGE: usize = 16_384;
pub const MAX_PIXELS: usize = 16 * 1024 * 1024;
pub const MAX_CODES: usize = 64;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ErrorCorrection {
    Low,
    Medium,
    Quartile,
    High,
}
impl ErrorCorrection {
    fn native(self) -> QrCodeEcc {
        match self {
            Self::Low => QrCodeEcc::Low,
            Self::Medium => QrCodeEcc::Medium,
            Self::Quartile => QrCodeEcc::Quartile,
            Self::High => QrCodeEcc::High,
        }
    }
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Error {
    DataTooLong,
    InvalidDimensions,
    InvalidStride,
    TruncatedImage,
}

/// Modules are row-major 0/1 values, excluding the quiet zone.
pub struct QrCode {
    size: usize,
    modules: Vec<u8>,
}
impl QrCode {
    pub fn text(text: &str, correction: ErrorCorrection) -> Result<Self, Error> {
        if text.len() > 7_089 {
            return Err(Error::DataTooLong);
        }
        Symbol::encode_text(text, correction.native())
            .map(Self::from_symbol)
            .map_err(|_| Error::DataTooLong)
    }
    pub fn binary(bytes: &[u8], correction: ErrorCorrection) -> Result<Self, Error> {
        if bytes.len() > 2_953 {
            return Err(Error::DataTooLong);
        }
        Symbol::encode_binary(bytes, correction.native())
            .map(Self::from_symbol)
            .map_err(|_| Error::DataTooLong)
    }
    fn from_symbol(symbol: Symbol) -> Self {
        let size = symbol.size() as usize;
        let modules = (0..size * size)
            .map(|i| u8::from(symbol.get_module((i % size) as i32, (i / size) as i32)))
            .collect();
        Self { size, modules }
    }
    pub fn size(&self) -> usize {
        self.size
    }
    pub fn modules(&self) -> &[u8] {
        &self.modules
    }
    pub fn dark(&self, x: usize, y: usize) -> bool {
        x < self.size && y < self.size && self.modules[y * self.size + x] != 0
    }
    /// A lossless grayscale raster, with a white quiet zone in module units.
    pub fn raster(&self, scale: usize, border: usize) -> Result<LumaImage, Error> {
        if scale == 0 {
            return Err(Error::InvalidDimensions);
        }
        let edge = border
            .checked_mul(2)
            .and_then(|b| self.size.checked_add(b))
            .and_then(|n| n.checked_mul(scale))
            .ok_or(Error::InvalidDimensions)?;
        dimensions(edge, edge)?;
        let offset = border.checked_mul(scale).ok_or(Error::InvalidDimensions)?;
        let mut pixels = vec![255; edge * edge];
        for y in 0..self.size {
            for x in 0..self.size {
                if self.dark(x, y) {
                    for row in 0..scale {
                        let begin = (offset + y * scale + row) * edge + offset + x * scale;
                        pixels[begin..begin + scale].fill(0);
                    }
                }
            }
        }
        Ok(LumaImage {
            width: edge,
            height: edge,
            pixels,
        })
    }
}
pub struct LumaImage {
    pub width: usize,
    pub height: usize,
    pub pixels: Vec<u8>,
}
pub struct DecodedCode {
    pub payload: Vec<u8>,
    pub corners: [(i32, i32); 4],
}
impl DecodedCode {
    pub fn text(&self) -> Option<&str> {
        std::str::from_utf8(&self.payload).ok()
    }
}

/// Reuse one decoder on its worker. No camera, file, network or graphics resources are retained.
#[derive(Default)]
pub struct QrDecoder {
    scanner: quircs::Quirc,
    gray: Vec<u8>,
}
impl QrDecoder {
    pub fn luma(
        &mut self,
        width: usize,
        height: usize,
        stride: usize,
        pixels: &[u8],
    ) -> Result<Vec<DecodedCode>, Error> {
        input(width, height, stride, pixels.len(), 1)?;
        self.gray.resize(width * height, 0);
        for y in 0..height {
            self.gray[y * width..(y + 1) * width]
                .copy_from_slice(&pixels[y * stride..y * stride + width]);
        }
        Ok(self.scan(width, height))
    }
    pub fn rgba(
        &mut self,
        width: usize,
        height: usize,
        stride: usize,
        pixels: &[u8],
    ) -> Result<Vec<DecodedCode>, Error> {
        input(width, height, stride, pixels.len(), 4)?;
        self.gray.resize(width * height, 0);
        for y in 0..height {
            for x in 0..width {
                let start = y * stride + x * 4;
                let p = &pixels[start..start + 4];
                let luma = (77 * p[0] as u32 + 150 * p[1] as u32 + 29 * p[2] as u32 + 128) >> 8;
                self.gray[y * width + x] =
                    ((luma * p[3] as u32 + 255 * (255 - p[3] as u32) + 127) / 255) as u8;
            }
        }
        Ok(self.scan(width, height))
    }
    fn scan(&mut self, width: usize, height: usize) -> Vec<DecodedCode> {
        self.scanner
            .identify(width, height, &self.gray)
            .filter_map(|code| {
                let code = code.ok()?;
                let data = code.decode().ok()?;
                Some(DecodedCode {
                    payload: data.payload,
                    corners: code.corners.map(|p| (p.x, p.y)),
                })
            })
            .take(MAX_CODES)
            .collect()
    }
}
fn dimensions(width: usize, height: usize) -> Result<(), Error> {
    if width == 0
        || height == 0
        || width > MAX_EDGE
        || height > MAX_EDGE
        || width.checked_mul(height).is_none_or(|n| n > MAX_PIXELS)
    {
        Err(Error::InvalidDimensions)
    } else {
        Ok(())
    }
}
fn input(
    width: usize,
    height: usize,
    stride: usize,
    length: usize,
    channels: usize,
) -> Result<(), Error> {
    dimensions(width, height)?;
    let row = width
        .checked_mul(channels)
        .ok_or(Error::InvalidDimensions)?;
    if stride < row {
        return Err(Error::InvalidStride);
    }
    let required = (height - 1)
        .checked_mul(stride)
        .and_then(|n| n.checked_add(row))
        .ok_or(Error::InvalidStride)?;
    if length < required {
        return Err(Error::TruncatedImage);
    }
    Ok(())
}
