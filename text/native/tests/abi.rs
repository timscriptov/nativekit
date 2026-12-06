use nativekit_text::*;
use std::{ffi::CStr, ptr};
fn check(status: i32) {
    assert_eq!(
        status,
        TEXT_OK,
        "{}",
        unsafe { CStr::from_ptr(nk_text_last_error()) }.to_string_lossy()
    );
}
struct Engine(u64);
impl Drop for Engine {
    fn drop(&mut self) {
        check(nk_text_destroy(self.0));
    }
}
fn open() -> Engine {
    unsafe {
        let mut id = 0;
        check(nk_text_create(b"ru".as_ptr(), 2, &mut id));
        let e = Engine(id);
        let font = include_bytes!("../../src/resources/fonts/Inter.ttf");
        let mut faces = 0;
        check(nk_text_add_font(id, font.as_ptr(), font.len(), &mut faces));
        assert!(faces > 0);
        e
    }
}
fn layout(engine: u64, text: &str) -> u64 {
    unsafe {
        let mut id = 0;
        check(nk_text_layout(
            engine,
            text.as_ptr(),
            text.len(),
            ptr::null(),
            0,
            ptr::null(),
            &mut id,
        ));
        id
    }
}
#[test]
fn header_layout_and_ownership_are_stable_across_native_calls() {
    unsafe {
        assert_eq!(size_of::<TextStyle>(), 32);
        assert_eq!(size_of::<TextMetrics>(), 24);
        assert_eq!(size_of::<TextGlyph>(), 24);
        assert_eq!(size_of::<TextCaret>(), 20);
        assert_eq!(size_of::<GlyphInfo>(), 24);
        assert_eq!(nk_text_abi_version(), 1);
        let e = open();
        let l = layout(e.0, "Привет 😀e\u{301}");
        let mut metrics = TextMetrics::default();
        check(nk_text_metrics(e.0, l, &mut metrics));
        assert!(metrics.width > 0.);
        assert_eq!(metrics.utf16_len, 11);
        let mut count = 0;
        check(nk_text_boundaries(e.0, l, ptr::null_mut(), 0, &mut count));
        let mut boundaries = vec![0; count];
        check(nk_text_boundaries(
            e.0,
            l,
            boundaries.as_mut_ptr(),
            boundaries.len(),
            &mut count,
        ));
        assert!(!boundaries.contains(&8));
        assert!(!boundaries.contains(&10));
        let mut caret = TextCaret::default();
        check(nk_text_hit(e.0, l, metrics.width, 10., &mut caret));
        assert!(boundaries.contains(&caret.offset));
        let mut glyphs = vec![TextGlyph::default(); metrics.glyphs as usize];
        check(nk_text_glyphs(
            e.0,
            l,
            glyphs.as_mut_ptr(),
            glyphs.len(),
            &mut count,
        ));
        let mut info = GlyphInfo::default();
        check(nk_text_glyph(
            e.0,
            glyphs[0].id,
            &mut info,
            ptr::null_mut(),
            0,
        ));
        let mut pixels = vec![0; info.bytes as usize];
        check(nk_text_glyph(
            e.0,
            glyphs[0].id,
            &mut info,
            pixels.as_mut_ptr(),
            pixels.len(),
        ));
        assert!(pixels.iter().any(|&v| v > 0));
        let ctx = e.0;
        std::thread::spawn(move || {
            let mut info = TextMetrics::default();
            assert_eq!(nk_text_metrics(ctx, l, &mut info), TEXT_WRONG_THREAD);
            assert_eq!(nk_text_destroy(ctx), TEXT_WRONG_THREAD);
        })
        .join()
        .unwrap();
        check(nk_text_metrics(e.0, l, &mut metrics));
        let other = open();
        assert_eq!(
            nk_text_metrics(other.0, l, &mut metrics),
            TEXT_INVALID_HANDLE
        );
        check(nk_text_layout_destroy(e.0, l));
        assert_eq!(nk_text_metrics(e.0, l, &mut metrics), TEXT_INVALID_HANDLE);
        let id = e.0;
        drop(e);
        assert_eq!(nk_text_destroy(id), TEXT_INVALID_HANDLE);
    }
}
#[test]
fn malformed_arguments_do_not_poison_a_healthy_engine() {
    unsafe {
        assert_eq!(
            nk_text_create(ptr::null(), 0, ptr::null_mut()),
            TEXT_INVALID_ARGUMENT
        );
        let e = open();
        let mut l = 99;
        assert_eq!(
            nk_text_layout(e.0, [0xff].as_ptr(), 1, ptr::null(), 0, ptr::null(), &mut l),
            TEXT_INVALID_ARGUMENT
        );
        assert_eq!(l, 0);
        let invalid = TextStyle {
            scale: f32::NAN,
            ..Default::default()
        };
        assert_eq!(
            nk_text_layout(e.0, b"test".as_ptr(), 4, ptr::null(), 0, &invalid, &mut l),
            TEXT_INVALID_ARGUMENT
        );
        let l = layout(e.0, "healthy");
        let mut info = TextMetrics::default();
        assert_eq!(
            nk_text_metrics(e.0, l, ptr::null_mut()),
            TEXT_INVALID_ARGUMENT
        );
        check(nk_text_metrics(e.0, l, &mut info));
        let mut caret = TextCaret::default();
        assert_eq!(
            nk_text_hit(e.0, l, f32::NAN, 0., &mut caret),
            TEXT_INVALID_ARGUMENT
        );
        let font = include_bytes!("../../src/resources/fonts/Inter.ttf");
        let mut faces = 0;
        assert_eq!(
            nk_text_add_font(e.0, font.as_ptr(), font.len(), &mut faces),
            TEXT_INVALID_ARGUMENT
        );
    }
}
#[test]
fn size_queries_and_failed_copies_keep_the_cached_raster_available() {
    unsafe {
        let e = open();
        let l = layout(e.0, "Тест");
        let mut info = BitmapInfo::default();
        check(nk_text_raster(
            e.0,
            l,
            0x8064c832,
            4,
            &mut info,
            ptr::null_mut(),
            0,
        ));
        assert!(info.bytes > 4);
        let mut small = [123u8; 1];
        assert_eq!(
            nk_text_raster(e.0, l, 0x8064c832, 4, &mut info, small.as_mut_ptr(), 1),
            TEXT_BUFFER_SMALL
        );
        assert_eq!(small, [123]);
        let mut out = vec![0; info.bytes as usize];
        check(nk_text_raster(
            e.0,
            l,
            0x8064c832,
            4,
            &mut info,
            out.as_mut_ptr(),
            out.len(),
        ));
        assert!(out.chunks_exact(4).any(|p| p[3] > 0));
        assert!(out.chunks_exact(4).all(|p| p[3] <= 128));
        check(nk_text_layout_destroy(e.0, l));
        assert_eq!(
            nk_text_raster(e.0, l, 0, 0, &mut info, ptr::null_mut(), 0),
            TEXT_INVALID_HANDLE
        );
    }
}
