use image::{AnimationDecoder, ImageDecoder, ImageFormat, ImageReader, Limits};
use std::{
    cell::RefCell,
    io::Cursor,
    panic::{catch_unwind, AssertUnwindSafe},
    ptr, slice,
    sync::Arc,
};

#[repr(C)]
pub struct NkLimits {
    max_encoded_bytes: u64,
    max_decode_bytes: u64,
    max_dimension: u32,
    max_frames: u32,
    max_frame_duration_ms: u32,
}
#[repr(C)]
#[derive(Clone, Copy)]
pub struct NkInfo {
    width: u32,
    height: u32,
    animated: u32,
    format: u32,
}
enum Frames {
    Still(Option<Vec<u8>>),
    Animated(image::Frames<'static>),
}
pub struct NkImage {
    info: NkInfo,
    encoded: Arc<[u8]>,
    format: ImageFormat,
    codec_limits: Limits,
    frames: Frames,
    count: u32,
    max_frames: u32,
    max_duration: u32,
    terminal: bool,
}
thread_local! { static ERROR: RefCell<String> = const { RefCell::new(String::new()) }; }
fn fail(message: impl std::fmt::Display) -> i32 {
    ERROR.with(|e| *e.borrow_mut() = message.to_string());
    -1
}
fn guard(f: impl FnOnce() -> Result<i32, String>) -> i32 {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(Ok(v)) => v,
        Ok(Err(e)) => fail(e),
        Err(_) => fail("image decoder panicked"),
    }
}
fn image_error(e: image::ImageError) -> String {
    e.to_string()
}
// Bound metadata before a codec can expand or retain ancillary segments. Compressed pixel
// payload is separately bounded by max_encoded_bytes; malformed framing is left to the codec.
fn check_metadata(data: &[u8], format: ImageFormat, max_frames: u32) -> Result<(), String> {
    const LIMIT: usize = 1024 * 1024;
    let mut total = 0usize;
    let mut frames = 0u32;
    match format {
        ImageFormat::Png => {
            let mut at = 8usize;
            while at.checked_add(12).map_or(false, |end| end <= data.len()) {
                let n = u32::from_be_bytes(data[at..at + 4].try_into().unwrap()) as usize;
                let end = at
                    .checked_add(12)
                    .and_then(|v| v.checked_add(n))
                    .ok_or("PNG chunk overflow")?;
                if end > data.len() {
                    return Err("truncated PNG chunk".into());
                }
                let kind = &data[at + 4..at + 8];
                if kind != b"IDAT" && kind != b"fdAT" {
                    total = total.checked_add(n).ok_or("metadata overflow")?;
                }
                if kind == b"fcTL" {
                    frames = frames.checked_add(1).ok_or("frame count overflow")?;
                }
                if total > LIMIT || frames > max_frames {
                    return Err("metadata or frame count limit exceeded".into());
                }
                at = end;
                if kind == b"IEND" {
                    break;
                }
            }
        }
        ImageFormat::WebP => {
            let mut at = 12usize;
            while at.checked_add(8).map_or(false, |end| end <= data.len()) {
                let kind = &data[at..at + 4];
                let n = u32::from_le_bytes(data[at + 4..at + 8].try_into().unwrap()) as usize;
                let end = at
                    .checked_add(8)
                    .and_then(|v| v.checked_add(n))
                    .and_then(|v| v.checked_add(n & 1))
                    .ok_or("WebP chunk overflow")?;
                if end > data.len() {
                    return Err("truncated WebP chunk".into());
                }
                if kind == b"ANMF" {
                    frames = frames.checked_add(1).ok_or("frame count overflow")?;
                }
                if kind != b"VP8 " && kind != b"VP8L" && kind != b"ANMF" {
                    total = total.checked_add(n).ok_or("metadata overflow")?;
                }
                if total > LIMIT || frames > max_frames {
                    return Err("metadata or frame count limit exceeded".into());
                }
                at = end;
            }
        }
        ImageFormat::Jpeg => {
            let mut at = 2usize;
            while at < data.len() {
                if data[at] != 0xff {
                    at += 1;
                    continue;
                }
                while at < data.len() && data[at] == 0xff {
                    at += 1;
                }
                if at >= data.len() {
                    return Err("truncated JPEG marker".into());
                }
                let marker = data[at];
                at += 1;
                if marker == 0xd9 {
                    break;
                }
                if marker == 0 || marker == 1 || (0xd0..=0xd8).contains(&marker) {
                    continue;
                }
                if at + 2 > data.len() {
                    return Err("truncated JPEG segment".into());
                }
                let n = u16::from_be_bytes([data[at], data[at + 1]]) as usize;
                if n < 2 || at + n > data.len() {
                    return Err("truncated JPEG segment".into());
                }
                if (0xe0..=0xef).contains(&marker) || marker == 0xfe {
                    total += n;
                }
                if total > LIMIT {
                    return Err("metadata limit exceeded".into());
                }
                at += n;
            }
        }
        ImageFormat::Gif => {
            if data.len() < 13 {
                return Err("truncated GIF header".into());
            }
            let packed = data[10];
            let mut at = 13usize;
            if packed & 0x80 != 0 {
                at += 3usize << ((packed & 7) + 1);
            }
            loop {
                if at >= data.len() {
                    return Err("truncated GIF block".into());
                }
                let tag = data[at];
                at += 1;
                if tag == 0x3b {
                    break;
                }
                let metadata = match tag {
                    0x21 => {
                        if at >= data.len() {
                            return Err("truncated GIF extension".into());
                        }
                        at += 1;
                        true
                    }
                    0x2c => {
                        if at + 9 > data.len() {
                            return Err("truncated GIF image".into());
                        }
                        let flags = data[at + 8];
                        at += 9;
                        if flags & 0x80 != 0 {
                            at += 3usize << ((flags & 7) + 1);
                        }
                        if at >= data.len() {
                            return Err("truncated GIF image data".into());
                        }
                        at += 1; // LZW minimum code size
                        frames = frames.checked_add(1).ok_or("frame count overflow")?;
                        false
                    }
                    _ => return Err("invalid GIF block".into()),
                };
                if frames > max_frames {
                    return Err("frame count limit exceeded".into());
                }
                loop {
                    if at >= data.len() {
                        return Err("truncated GIF sub-block".into());
                    }
                    let n = data[at] as usize;
                    at += 1;
                    if n == 0 {
                        break;
                    }
                    at = at.checked_add(n).ok_or("GIF block overflow")?;
                    if at > data.len() {
                        return Err("truncated GIF sub-block".into());
                    }
                    if metadata {
                        total += n;
                        if total > LIMIT {
                            return Err("metadata limit exceeded".into());
                        }
                    }
                }
            }
        }
        _ => {}
    }
    Ok(())
}

#[no_mangle]
pub extern "C" fn nk_image_abi_version() -> u32 {
    1
}

fn rebuild_frames(
    owned: Arc<[u8]>,
    format: ImageFormat,
    codec_limits: Limits,
) -> Result<(Frames, bool), String> {
    let result = match format {
        ImageFormat::Gif => {
            let mut decoder =
                image::codecs::gif::GifDecoder::new(Cursor::new(owned)).map_err(image_error)?;
            decoder.set_limits(codec_limits).map_err(image_error)?;
            (Frames::Animated(decoder.into_frames()), true)
        }
        ImageFormat::Png => {
            let decoder =
                image::codecs::png::PngDecoder::with_limits(Cursor::new(owned), codec_limits)
                    .map_err(image_error)?;
            if decoder.is_apng().map_err(image_error)? {
                (
                    Frames::Animated(decoder.apng().map_err(image_error)?.into_frames()),
                    true,
                )
            } else {
                let rgba = image::DynamicImage::from_decoder(decoder)
                    .map_err(image_error)?
                    .into_rgba8()
                    .into_raw();
                (Frames::Still(Some(rgba)), false)
            }
        }
        ImageFormat::WebP => {
            let mut decoder =
                image::codecs::webp::WebPDecoder::new(Cursor::new(owned)).map_err(image_error)?;
            decoder.set_limits(codec_limits).map_err(image_error)?;
            if decoder.has_animation() {
                (Frames::Animated(decoder.into_frames()), true)
            } else {
                let rgba = image::DynamicImage::from_decoder(decoder)
                    .map_err(image_error)?
                    .into_rgba8()
                    .into_raw();
                (Frames::Still(Some(rgba)), false)
            }
        }
        ImageFormat::Jpeg => {
            let mut reader = ImageReader::with_format(Cursor::new(owned), format);
            reader.limits(codec_limits);
            (
                Frames::Still(Some(
                    reader
                        .decode()
                        .map_err(image_error)?
                        .into_rgba8()
                        .into_raw(),
                )),
                false,
            )
        }
        _ => unreachable!(),
    };
    Ok(result)
}

#[no_mangle]
pub unsafe extern "C" fn nk_image_open(
    data: *const u8,
    len: usize,
    limits: *const NkLimits,
    out: *mut *mut NkImage,
) -> i32 {
    guard(|| {
        if out.is_null() || limits.is_null() || data.is_null() {
            return Err("null argument".into());
        }
        *out = ptr::null_mut();
        let l = &*limits;
        if l.max_encoded_bytes == 0
            || l.max_encoded_bytes > 256 * 1024 * 1024
            || len as u64 > l.max_encoded_bytes
            || len > isize::MAX as usize
            || l.max_decode_bytes == 0
            || l.max_decode_bytes > 2 * 1024 * 1024 * 1024
            || l.max_dimension == 0
            || l.max_dimension > 32768
            || l.max_frames == 0
            || l.max_frames > 100_000
            || l.max_frame_duration_ms == 0
        {
            return Err("invalid limits or encoded size".into());
        }
        let encoded = slice::from_raw_parts(data, len);
        let format = image::guess_format(encoded).map_err(image_error)?;
        let format_id = match format {
            ImageFormat::Png => 1,
            ImageFormat::Jpeg => 2,
            ImageFormat::Gif => 3,
            ImageFormat::WebP => 4,
            _ => return Err("unsupported image format".into()),
        };
        check_metadata(encoded, format, l.max_frames)?;
        let mut codec_limits = Limits::default();
        codec_limits.max_image_width = Some(l.max_dimension);
        codec_limits.max_image_height = Some(l.max_dimension);
        codec_limits.max_alloc = Some(l.max_decode_bytes);
        let mut reader = ImageReader::with_format(Cursor::new(encoded), format);
        reader.limits(codec_limits.clone());
        let (width, height) = reader.into_dimensions().map_err(image_error)?;
        if width == 0 || height == 0 || width > l.max_dimension || height > l.max_dimension {
            return Err("invalid image dimensions".into());
        }
        let pixel_bytes = u64::from(width)
            .checked_mul(u64::from(height))
            .and_then(|v| v.checked_mul(4))
            .ok_or("image dimensions overflow")?;
        // Reserve encoded ownership and eight full-frame workspaces, including compositing.
        let reserved = pixel_bytes
            .checked_mul(8)
            .and_then(|v| v.checked_add(len as u64))
            .ok_or("decode budget overflow")?;
        if reserved > l.max_decode_bytes || pixel_bytes > usize::MAX as u64 {
            return Err("decode budget exceeded".into());
        }
        let owned: Arc<[u8]> = Arc::from(encoded);
        let (frames, animated) = rebuild_frames(owned.clone(), format, codec_limits.clone())?;
        let info = NkInfo {
            width,
            height,
            animated: u32::from(animated),
            format: format_id,
        };
        *out = Box::into_raw(Box::new(NkImage {
            info,
            encoded: owned,
            format,
            codec_limits,
            frames,
            count: 0,
            max_frames: l.max_frames,
            max_duration: l.max_frame_duration_ms,
            terminal: false,
        }));
        Ok(0)
    })
}

/// Additive ABI1 capability. Drop old codec workspaces before rebuilding under the same budget.
#[no_mangle]
pub unsafe extern "C" fn nk_image_decoder_reset(handle: *mut NkImage) -> i32 {
    guard(|| {
        if handle.is_null() {
            return Err("null argument".into());
        }
        let image = &mut *handle;
        image.terminal = true;
        drop(std::mem::replace(&mut image.frames, Frames::Still(None)));
        let (frames, animated) = rebuild_frames(
            image.encoded.clone(),
            image.format,
            image.codec_limits.clone(),
        )?;
        if u32::from(animated) != image.info.animated {
            return Err("reset changed image metadata".into());
        }
        image.frames = frames;
        image.count = 0;
        image.terminal = false;
        Ok(0)
    })
}

#[no_mangle]
pub unsafe extern "C" fn nk_image_get_info(handle: *const NkImage, out: *mut NkInfo) -> i32 {
    guard(|| {
        if handle.is_null() || out.is_null() {
            return Err("null argument".into());
        }
        *out = (*handle).info;
        Ok(0)
    })
}

#[no_mangle]
pub unsafe extern "C" fn nk_image_frame(
    handle: *mut NkImage,
    rgba: *mut u8,
    capacity: usize,
    duration: *mut u32,
) -> i32 {
    guard(|| {
        if handle.is_null() || rgba.is_null() || duration.is_null() {
            return Err("null argument".into());
        }
        let image = &mut *handle;
        if image.terminal {
            return Ok(1);
        }
        let size = (image.info.width as usize)
            .checked_mul(image.info.height as usize)
            .and_then(|v| v.checked_mul(4))
            .ok_or("frame size overflow")?;
        if capacity < size {
            return Err("frame buffer too small".into());
        }
        let (pixels, ms) = match &mut image.frames {
            Frames::Still(bytes) => match bytes.take() {
                Some(v) => (v, 0),
                None => {
                    image.terminal = true;
                    return Ok(1);
                }
            },
            Frames::Animated(frames) => match frames.next() {
                Some(Ok(frame)) => {
                    let (n, d) = frame.delay().numer_denom_ms();
                    let ms = if d == 0 {
                        return Err("invalid frame delay".into());
                    } else {
                        (u64::from(n) + u64::from(d) - 1) / u64::from(d)
                    };
                    if ms > u64::from(image.max_duration) {
                        image.terminal = true;
                        return Err("frame duration limit exceeded".into());
                    }
                    (frame.into_buffer().into_raw(), ms as u32)
                }
                Some(Err(e)) => {
                    image.terminal = true;
                    return Err(image_error(e));
                }
                None => {
                    image.terminal = true;
                    return Ok(1);
                }
            },
        };
        if image.count == image.max_frames {
            image.terminal = true;
            return Err("frame count limit exceeded".into());
        }
        if pixels.len() != size {
            image.terminal = true;
            return Err("unexpected frame dimensions".into());
        }
        ptr::copy_nonoverlapping(pixels.as_ptr(), rgba, size);
        *duration = ms;
        image.count += 1;
        Ok(0)
    })
}

#[no_mangle]
pub unsafe extern "C" fn nk_image_copy_error(out: *mut u8, capacity: usize) -> usize {
    catch_unwind(AssertUnwindSafe(|| {
        ERROR.with(|error| {
            let error = error.borrow();
            let bytes = error.as_bytes();
            if !out.is_null() && capacity > 0 {
                let count = bytes.len().min(capacity - 1);
                ptr::copy_nonoverlapping(bytes.as_ptr(), out, count);
                *out.add(count) = 0;
            }
            bytes.len() + 1
        })
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn nk_image_close(handle: *mut NkImage) -> i32 {
    guard(|| {
        if !handle.is_null() {
            drop(Box::from_raw(handle));
        }
        Ok(0)
    })
}

#[no_mangle]
#[cfg(target_arch = "wasm32")]
pub extern "C" fn nk_image_alloc(length: usize) -> *mut u8 {
    catch_unwind(AssertUnwindSafe(|| {
        if length == 0 || length > 256 * 1024 * 1024 {
            return ptr::null_mut();
        }
        let layout = std::alloc::Layout::from_size_align(length, 8).unwrap();
        unsafe { std::alloc::alloc_zeroed(layout) }
    }))
    .unwrap_or(ptr::null_mut())
}
#[no_mangle]
#[cfg(target_arch = "wasm32")]
pub unsafe extern "C" fn nk_image_free(data: *mut u8, length: usize) -> i32 {
    guard(|| {
        if !data.is_null() {
            if length == 0 || length > 256 * 1024 * 1024 {
                return Err("invalid allocation length".into());
            }
            let layout = std::alloc::Layout::from_size_align(length, 8)
                .map_err(|_| "invalid allocation layout")?;
            std::alloc::dealloc(data, layout);
        }
        Ok(0)
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{ExtendedColorType, ImageEncoder};
    fn limits() -> NkLimits {
        NkLimits {
            max_encoded_bytes: 4096,
            max_decode_bytes: 4096,
            max_dimension: 16,
            max_frames: 3,
            max_frame_duration_ms: 1000,
        }
    }
    #[test]
    fn png_frame_copy_is_bounded_and_close_is_owned() {
        let mut bytes = Vec::new();
        image::codecs::png::PngEncoder::new(&mut bytes)
            .write_image(&[3, 4, 5, 255], 1, 1, ExtendedColorType::Rgba8)
            .unwrap();
        unsafe {
            let mut handle = ptr::null_mut();
            assert_eq!(
                nk_image_open(bytes.as_ptr(), bytes.len(), &limits(), &mut handle),
                0
            );
            let mut info = NkInfo {
                width: 0,
                height: 0,
                animated: 0,
                format: 0,
            };
            assert_eq!(nk_image_get_info(handle, &mut info), 0);
            assert_eq!((info.width, info.height, info.format), (1, 1, 1));
            let mut pixel = [0; 4];
            let mut duration = 1;
            assert!(nk_image_frame(handle, pixel.as_mut_ptr(), 3, &mut duration) < 0);
            assert_eq!(
                nk_image_frame(handle, pixel.as_mut_ptr(), 4, &mut duration),
                0
            );
            assert_eq!(pixel, [3, 4, 5, 255]);
            assert_eq!(duration, 0);
            assert_eq!(
                nk_image_frame(handle, pixel.as_mut_ptr(), 4, &mut duration),
                1
            );
            assert_eq!(nk_image_close(handle), 0);
        }
    }
    #[test]
    fn reset_rebuilds_still_and_animation_with_owned_previous_frames() {
        let mut png = Vec::new();
        image::codecs::png::PngEncoder::new(&mut png)
            .write_image(&[3, 4, 5, 128], 1, 1, ExtendedColorType::Rgba8)
            .unwrap();
        let mut gif = Vec::new();
        {
            let mut encoder = image::codecs::gif::GifEncoder::new(&mut gif);
            for (value, ms) in [(7, 20), (9, 40)] {
                encoder
                    .encode_frame(image::Frame::from_parts(
                        image::RgbaImage::from_raw(1, 1, vec![value, 0, 0, 255]).unwrap(),
                        0,
                        0,
                        image::Delay::from_numer_denom_ms(ms, 1),
                    ))
                    .unwrap();
            }
        }
        for (encoded, expected, delay) in [(png, [3, 4, 5, 128], 0), (gif, [7, 0, 0, 255], 20)] {
            unsafe {
                let mut handle = ptr::null_mut();
                assert_eq!(
                    nk_image_open(encoded.as_ptr(), encoded.len(), &limits(), &mut handle),
                    0
                );
                let mut first = [0; 4];
                let mut ms = 0;
                assert_eq!(nk_image_frame(handle, first.as_mut_ptr(), 4, &mut ms), 0);
                assert_eq!(first, expected);
                assert_eq!(ms, delay);
                let previous = first;
                let mut next = [0; 4];
                while nk_image_frame(handle, next.as_mut_ptr(), 4, &mut ms) == 0 {}
                for _ in 0..3 {
                    assert_eq!(nk_image_decoder_reset(handle), 0);
                    assert_eq!(nk_image_frame(handle, next.as_mut_ptr(), 4, &mut ms), 0);
                    assert_eq!(next, expected);
                    assert_eq!(ms, delay);
                    assert_eq!(previous, expected);
                }
                assert_eq!(nk_image_close(handle), 0);
            }
        }
    }

    #[test]
    fn input_and_decode_limits_fail_before_handle_publication() {
        let mut bytes = Vec::new();
        image::codecs::png::PngEncoder::new(&mut bytes)
            .write_image(&[1, 2, 3, 255], 1, 1, ExtendedColorType::Rgba8)
            .unwrap();
        unsafe {
            let mut handle = ptr::null_mut();
            let mut l = limits();
            l.max_decode_bytes = 16;
            assert!(nk_image_open(bytes.as_ptr(), bytes.len(), &l, &mut handle) < 0);
            assert!(handle.is_null());
            let mut error = [0u8; 128];
            assert!(nk_image_copy_error(error.as_mut_ptr(), error.len()) > 1);
        }
    }
    #[test]
    fn animated_gif_steps_without_collecting_frames() {
        let mut bytes = Vec::new();
        {
            let mut encoder = image::codecs::gif::GifEncoder::new(&mut bytes);
            for value in [7, 9] {
                let rgba = image::RgbaImage::from_raw(1, 1, vec![value, 0, 0, 255]).unwrap();
                encoder
                    .encode_frame(image::Frame::from_parts(
                        rgba,
                        0,
                        0,
                        image::Delay::from_numer_denom_ms(20, 1),
                    ))
                    .unwrap();
            }
        }
        unsafe {
            let mut handle = ptr::null_mut();
            let mut l = limits();
            l.max_frames = 1;
            assert!(nk_image_open(bytes.as_ptr(), bytes.len(), &l, &mut handle) < 0);
            assert!(handle.is_null());
            l.max_frames = 2;
            assert_eq!(
                nk_image_open(bytes.as_ptr(), bytes.len(), &l, &mut handle),
                0
            );
            let mut pixel = [0; 4];
            let mut duration = 0;
            assert_eq!(
                nk_image_frame(handle, pixel.as_mut_ptr(), 4, &mut duration),
                0
            );
            assert_eq!(pixel, [7, 0, 0, 255]);
            assert_eq!(duration, 20);
            assert_eq!(
                nk_image_frame(handle, pixel.as_mut_ptr(), 4, &mut duration),
                0
            );
            assert_eq!(pixel, [9, 0, 0, 255]);
            assert_eq!(
                nk_image_frame(handle, pixel.as_mut_ptr(), 4, &mut duration),
                1
            );
            assert_eq!(nk_image_close(handle), 0);
        }
    }

    #[test]
    fn jpeg_and_lossless_webp_decode_through_the_same_abi() {
        let mut jpeg = Vec::new();
        image::codecs::jpeg::JpegEncoder::new(&mut jpeg)
            .encode(&[10, 20, 30], 1, 1, ExtendedColorType::Rgb8)
            .unwrap();
        let mut webp = Vec::new();
        image::codecs::webp::WebPEncoder::new_lossless(&mut webp)
            .encode(&[10, 20, 30, 255], 1, 1, ExtendedColorType::Rgba8)
            .unwrap();
        for (encoded, expected_format) in [(jpeg, 2), (webp, 4)] {
            unsafe {
                let mut handle = ptr::null_mut();
                assert_eq!(
                    nk_image_open(encoded.as_ptr(), encoded.len(), &limits(), &mut handle),
                    0
                );
                let mut info = NkInfo {
                    width: 0,
                    height: 0,
                    animated: 0,
                    format: 0,
                };
                assert_eq!(nk_image_get_info(handle, &mut info), 0);
                assert_eq!(info.format, expected_format);
                let mut pixel = [0; 4];
                let mut duration = 1;
                assert_eq!(
                    nk_image_frame(handle, pixel.as_mut_ptr(), pixel.len(), &mut duration),
                    0
                );
                assert_eq!(pixel[3], 255);
                assert_eq!(nk_image_close(handle), 0);
            }
        }
    }
}
