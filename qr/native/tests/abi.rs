use nativekit_qr::*;
use std::{ffi::CStr, ptr};

fn encode(payload: &[u8], mode: u32) -> (NkQrCodeInfo, Vec<u8>) {
    let mut info = NkQrCodeInfo::default();
    let mut modules = vec![0; 177 * 177];
    assert_eq!(
        unsafe {
            nk_qr_encode(
                payload.as_ptr(),
                payload.len(),
                mode,
                1,
                &mut info,
                modules.as_mut_ptr(),
                modules.len(),
            )
        },
        QR_OK
    );
    assert_eq!(info.cells, info.size * info.size);
    modules.truncate(info.cells as usize);
    (info, modules)
}
fn raster(info: NkQrCodeInfo, modules: &[u8]) -> (u32, Vec<u8>) {
    let size = info.size as usize;
    let edge = (size + 8) * 5;
    let mut pixels = vec![255; edge * edge];
    for y in 0..size {
        for x in 0..size {
            if modules[y * size + x] != 0 {
                for dy in 0..5 {
                    pixels[(y + 4) * 5 * edge + dy * edge + (x + 4) * 5
                        ..(y + 4) * 5 * edge + dy * edge + (x + 5) * 5]
                        .fill(0);
                }
            }
        }
    }
    (edge as u32, pixels)
}
fn decoder() -> u64 {
    let mut id = 0;
    assert_eq!(unsafe { nk_qr_decoder_create(&mut id) }, QR_OK);
    assert_ne!(id, 0);
    id
}
fn payload(id: u64) -> Vec<u8> {
    let mut info = NkQrResultInfo::default();
    assert_eq!(unsafe { nk_qr_result_info(id, 0, &mut info) }, QR_OK);
    let mut bytes = vec![0; info.bytes as usize];
    assert_eq!(
        unsafe { nk_qr_result_copy(id, 0, bytes.as_mut_ptr(), bytes.len()) },
        QR_OK
    );
    bytes
}

#[test]
fn text_and_binary_round_trip_through_c_buffers_and_owned_results() {
    assert_eq!(nk_qr_abi_version(), 1);
    assert_eq!(size_of::<NkQrCodeInfo>(), 8);
    assert_eq!(size_of::<NkQrResultInfo>(), 40);
    let id = decoder();
    for (bytes, mode) in [("Привет, QR 👋".as_bytes(), 0), (&[0, 255, 128, 42][..], 1)] {
        let (info, modules) = encode(bytes, mode);
        let (edge, pixels) = raster(info, &modules);
        let mut count = 0;
        assert_eq!(
            unsafe {
                nk_qr_decode(
                    id,
                    edge,
                    edge,
                    edge as usize,
                    1,
                    pixels.as_ptr(),
                    pixels.len(),
                    &mut count,
                )
            },
            QR_OK
        );
        assert_eq!(count, 1);
        let mut output = NkQrResultInfo::default();
        assert_eq!(unsafe { nk_qr_result_info(id, 0, &mut output) }, QR_OK);
        assert_eq!(output.bytes as usize, bytes.len());
        assert!(output.corners.iter().all(|v| *v >= 0 && *v < edge as i32));
        let copied = payload(id);
        assert_eq!(copied, bytes);
        let mut short = [91];
        assert_eq!(
            unsafe { nk_qr_result_copy(id, 0, short.as_mut_ptr(), 1) },
            QR_BUFFER_SMALL
        );
        assert_eq!(short, [91]);
        assert_eq!(
            unsafe { nk_qr_result_copy(id, 0, ptr::null_mut(), 0) },
            QR_OK
        );
        let blank = vec![255; pixels.len()];
        assert_eq!(
            unsafe {
                nk_qr_decode(
                    id,
                    edge,
                    edge,
                    edge as usize,
                    1,
                    blank.as_ptr(),
                    blank.len(),
                    &mut count,
                )
            },
            QR_OK
        );
        assert_eq!(count, 0);
        assert_eq!(copied, bytes);
    }
    assert_eq!(nk_qr_decoder_destroy(id), QR_OK);
}

#[test]
fn query_buffers_invalid_utf8_and_bad_flags_are_checked_before_copying() {
    let mut info = NkQrCodeInfo::default();
    let bytes = b"query";
    assert_eq!(
        unsafe {
            nk_qr_encode(
                bytes.as_ptr(),
                bytes.len(),
                0,
                1,
                &mut info,
                ptr::null_mut(),
                0,
            )
        },
        QR_OK
    );
    assert!(info.cells >= 21 * 21);
    let mut short = [9];
    assert_eq!(
        unsafe {
            nk_qr_encode(
                bytes.as_ptr(),
                bytes.len(),
                0,
                1,
                &mut info,
                short.as_mut_ptr(),
                1,
            )
        },
        QR_BUFFER_SMALL
    );
    assert_eq!(short, [9]);
    assert_eq!(
        unsafe { nk_qr_encode([255].as_ptr(), 1, 0, 1, &mut info, ptr::null_mut(), 0) },
        QR_INVALID_ARGUMENT
    );
    assert_eq!(info.cells, 0);
    assert_eq!(
        unsafe { nk_qr_encode(ptr::null(), usize::MAX, 0, 1, &mut info, ptr::null_mut(), 0) },
        QR_INVALID_ARGUMENT
    );
    assert_eq!(
        unsafe { nk_qr_encode(ptr::null(), 0, 5, 1, &mut info, ptr::null_mut(), 0) },
        QR_INVALID_ARGUMENT
    );
    assert_eq!(
        unsafe { nk_qr_encode(ptr::null(), 0, 0, 7, &mut info, ptr::null_mut(), 0) },
        QR_INVALID_ARGUMENT
    );
    assert_eq!(
        unsafe { nk_qr_encode(ptr::null(), 0, 0, 1, ptr::null_mut(), ptr::null_mut(), 0) },
        QR_INVALID_ARGUMENT
    );
    assert_eq!(
        unsafe { nk_qr_decoder_create(ptr::null_mut()) },
        QR_INVALID_ARGUMENT
    );
}

#[test]
fn rgba_padding_and_failed_decode_invalidate_previous_results() {
    let (info, modules) = encode(b"frame", 0);
    let (edge, luma) = raster(info, &modules);
    let stride = edge as usize * 4 + 7;
    let mut rgba = vec![19; stride * edge as usize];
    for y in 0..edge as usize {
        for x in 0..edge as usize {
            rgba[y * stride + x * 4..y * stride + x * 4 + 4]
                .copy_from_slice(&[luma[y * edge as usize + x]; 4]);
            rgba[y * stride + x * 4 + 3] = 255;
        }
    }
    let id = decoder();
    let mut count = 0;
    assert_eq!(
        unsafe {
            nk_qr_decode(
                id,
                edge,
                edge,
                stride,
                4,
                rgba.as_ptr(),
                rgba.len(),
                &mut count,
            )
        },
        QR_OK
    );
    assert_eq!(count, 1);
    assert_eq!(payload(id), b"frame");
    assert_eq!(
        unsafe { nk_qr_decode(id, edge, edge, stride, 4, rgba.as_ptr(), 1, &mut count) },
        QR_INVALID_ARGUMENT
    );
    assert_eq!(count, 0);
    let mut out = NkQrResultInfo::default();
    assert_eq!(
        unsafe { nk_qr_result_info(id, 0, &mut out) },
        QR_INVALID_ARGUMENT
    );
    assert_eq!(
        unsafe { nk_qr_result_copy(id, 0, ptr::null_mut(), 0) },
        QR_INVALID_ARGUMENT
    );
    assert_eq!(
        unsafe {
            nk_qr_decode(
                id,
                0,
                u32::MAX,
                usize::MAX,
                1,
                ptr::null(),
                usize::MAX,
                &mut count,
            )
        },
        QR_INVALID_ARGUMENT
    );
    assert_eq!(
        unsafe { nk_qr_decode(id, 1, 1, 4, 3, rgba.as_ptr(), rgba.len(), &mut count) },
        QR_INVALID_ARGUMENT
    );
    assert_eq!(
        unsafe {
            nk_qr_decode(
                id,
                edge,
                edge,
                stride,
                4,
                rgba.as_ptr(),
                rgba.len(),
                ptr::null_mut(),
            )
        },
        QR_INVALID_ARGUMENT
    );
    assert_eq!(nk_qr_decoder_destroy(id), QR_OK);
}

#[test]
fn handles_move_between_workers_and_destroyed_ids_are_not_reused() {
    let id = decoder();
    let mut info = NkQrResultInfo::default();
    assert_eq!(
        unsafe { nk_qr_result_info(id, 0, &mut info) },
        QR_INVALID_ARGUMENT
    );
    let before = unsafe { CStr::from_ptr(nk_qr_last_error()) }.to_owned();
    let thread = std::thread::spawn(move || {
        let (info, modules) = encode(b"worker", 0);
        let (edge, pixels) = raster(info, &modules);
        let mut count = 0;
        assert_eq!(
            unsafe {
                nk_qr_decode(
                    id,
                    edge,
                    edge,
                    edge as usize,
                    1,
                    pixels.as_ptr(),
                    pixels.len(),
                    &mut count,
                )
            },
            QR_OK
        );
        assert_eq!(count, 1);
        assert_eq!(payload(id), b"worker");
        assert_eq!(nk_qr_decoder_destroy(id), QR_OK);
    });
    thread.join().unwrap();
    assert_eq!(
        unsafe { CStr::from_ptr(nk_qr_last_error()) },
        before.as_c_str()
    );
    assert_eq!(nk_qr_decoder_destroy(id), QR_INVALID_HANDLE);
    let next = decoder();
    assert!(next > id);
    assert_eq!(nk_qr_decoder_destroy(next), QR_OK);
}

#[test]
fn concurrent_disposal_rejects_late_calls_without_reusing_decoder_memory() {
    let id = decoder();
    let barrier = std::sync::Arc::new(std::sync::Barrier::new(5));
    let threads: Vec<_> = (0..4)
        .map(|_| {
            let barrier = barrier.clone();
            std::thread::spawn(move || {
                barrier.wait();
                for _ in 0..50 {
                    let mut count = 0;
                    let status =
                        unsafe { nk_qr_decode(id, 1, 1, 1, 1, [255].as_ptr(), 1, &mut count) };
                    assert!(status == QR_OK || status == QR_INVALID_HANDLE);
                }
            })
        })
        .collect();
    barrier.wait();
    assert_eq!(nk_qr_decoder_destroy(id), QR_OK);
    for thread in threads {
        thread.join().unwrap();
    }
}
