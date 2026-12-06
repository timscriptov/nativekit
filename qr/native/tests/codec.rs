use nativekit_qr::{Error, ErrorCorrection as E, QrCode, QrDecoder};

#[test]
fn unicode_payloads_and_binary_data_round_trip_at_each_correction_level() {
    let mut scanner = QrDecoder::default();
    let value = "TeleMesh — Привет 👋 https://example.test/qr?key=abc123";
    for correction in [E::Low, E::Medium, E::Quartile, E::High] {
        let code = QrCode::text(value, correction).unwrap();
        assert!((21..=177).contains(&code.size()));
        assert_eq!((code.size() - 21) % 4, 0);
        assert_eq!(code.modules().len(), code.size() * code.size());
        let image = code.raster(5, 4).unwrap();
        let values = scanner
            .luma(image.width, image.height, image.width, &image.pixels)
            .unwrap();
        assert_eq!(values.len(), 1);
        assert_eq!(values[0].text(), Some(value));
        for (x, y) in values[0].corners {
            assert!(x >= 0 && (x as usize) < image.width && y >= 0 && (y as usize) < image.height);
        }
    }
    let bytes = [0, 0xff, 0x80, 1, 2, 0x7f];
    let image = QrCode::binary(&bytes, E::High)
        .unwrap()
        .raster(6, 4)
        .unwrap();
    let decoded = scanner
        .luma(image.width, image.height, image.width, &image.pixels)
        .unwrap();
    assert_eq!(decoded[0].payload, bytes);
    assert_eq!(decoded[0].text(), None);
}

#[test]
fn rgba_stride_and_alpha_are_applied_before_recognition() {
    let value = "tmesh://login/αβγ";
    let image = QrCode::text(value, E::Medium)
        .unwrap()
        .raster(4, 4)
        .unwrap();
    let stride = image.width * 4 + 19;
    let mut rgba = vec![0x7f; stride * image.height];
    for y in 0..image.height {
        for x in 0..image.width {
            let start = y * stride + x * 4;
            let dark = image.pixels[y * image.width + x] == 0;
            rgba[start..start + 4].copy_from_slice(if dark {
                &[0, 0, 0, 255]
            } else {
                &[0, 0, 0, 0]
            });
        }
    }
    let mut scanner = QrDecoder::default();
    let decoded = scanner
        .rgba(image.width, image.height, stride, &rgba)
        .unwrap();
    assert_eq!(decoded[0].text(), Some(value));
    assert_eq!(rgba[image.width * 4], 0x7f); // Row padding is not interpreted as another pixel.
}

#[test]
fn multiple_codes_and_reused_decoder_do_not_keep_pixels_from_a_previous_frame() {
    let a = QrCode::text("first", E::Medium)
        .unwrap()
        .raster(5, 4)
        .unwrap();
    let b = QrCode::text("second", E::Medium)
        .unwrap()
        .raster(5, 4)
        .unwrap();
    let width = a.width + b.width;
    let height = a.height.max(b.height);
    let mut pixels = vec![255; width * height];
    for y in 0..a.height {
        pixels[y * width..y * width + a.width]
            .copy_from_slice(&a.pixels[y * a.width..(y + 1) * a.width]);
    }
    for y in 0..b.height {
        pixels[y * width + a.width..y * width + a.width + b.width]
            .copy_from_slice(&b.pixels[y * b.width..(y + 1) * b.width]);
    }
    let mut scanner = QrDecoder::default();
    let decoded = scanner.luma(width, height, width, &pixels).unwrap();
    let mut texts: Vec<_> = decoded.iter().map(|v| v.text().unwrap()).collect();
    texts.sort();
    assert_eq!(texts, ["first", "second"]);
    assert!(scanner.luma(32, 32, 32, &[255; 1024]).unwrap().is_empty());
    let decoded = scanner.luma(a.width, a.height, a.width, &a.pixels).unwrap();
    assert_eq!(decoded[0].text(), Some("first"));
}

#[test]
fn impossible_sizes_strides_and_capacity_fail_without_allocating_large_images() {
    let mut scanner = QrDecoder::default();
    assert_eq!(
        scanner.luma(0, 1, 1, &[]).err(),
        Some(Error::InvalidDimensions)
    );
    assert_eq!(
        scanner.luma(usize::MAX, 1, usize::MAX, &[]).err(),
        Some(Error::InvalidDimensions)
    );
    assert_eq!(
        scanner.luma(10, 10, 9, &[0; 100]).err(),
        Some(Error::InvalidStride)
    );
    assert_eq!(
        scanner.rgba(2, 2, usize::MAX, &[]).err(),
        Some(Error::InvalidStride)
    );
    assert_eq!(
        scanner.rgba(2, 2, 8, &[0; 15]).err(),
        Some(Error::TruncatedImage)
    );
    assert_eq!(
        QrCode::binary(&vec![0; 2_954], E::Low).err(),
        Some(Error::DataTooLong)
    );
    assert_eq!(
        QrCode::text(&"1".repeat(7_090), E::Low).err(),
        Some(Error::DataTooLong)
    );
    let code = QrCode::text("small", E::Low).unwrap();
    assert_eq!(
        code.raster(usize::MAX, 4).err(),
        Some(Error::InvalidDimensions)
    );
    assert_eq!(code.raster(0, 4).err(), Some(Error::InvalidDimensions));
}
