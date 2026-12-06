//! One native binary for the independently usable graphics, font and QR libraries.
//! Keeping their entry points reachable also permits one Apple static archive,
//! with one copy of the Rust runtime.

use std::ffi::c_void;

#[unsafe(no_mangle)]
pub extern "C" fn nk_runtime_abi_version() -> u32 {
    1
}

/// Resolve an exact UTF-8 ABI symbol. Unknown names return null.
///
/// # Safety
/// `name` must identify `length` readable bytes; it may be null only for length zero.
/// The result has the signature in the corresponding renderer/text/QR C header.
#[cfg(not(target_arch = "wasm32"))]
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_runtime_lookup(name: *const u8, length: usize) -> *const c_void {
    use nativekit_qr::*;
    use nativekit_renderer::native::*;
    use nativekit_text::*;
    if name.is_null() || length == 0 || length > 128 {
        return std::ptr::null();
    }
    let bytes = unsafe { std::slice::from_raw_parts(name, length) };
    macro_rules! symbols {
        ($($function:ident),* $(,)?) => {
            match bytes {
                $(value if value == stringify!($function).as_bytes() => $function as *const c_void,)*
                _ => std::ptr::null(),
            }
        };
    }
    symbols!(
        nk_renderer_abi_version,
        nk_renderer_last_error,
        nk_renderer_create,
        nk_renderer_destroy,
        nk_renderer_resize,
        nk_renderer_attach,
        nk_renderer_detach,
        nk_renderer_upload,
        nk_renderer_remove_image,
        nk_renderer_render,
        nk_renderer_info,
        nk_renderer_read_pixels,
        nk_text_abi_version,
        nk_text_last_error,
        nk_text_create,
        nk_text_destroy,
        nk_text_add_font,
        nk_text_layout,
        nk_text_layout_destroy,
        nk_text_metrics,
        nk_text_glyphs,
        nk_text_boundaries,
        nk_text_caret,
        nk_text_hit,
        nk_text_selection,
        nk_text_glyph,
        nk_text_raster,
        nk_qr_abi_version,
        nk_qr_last_error,
        nk_qr_encode,
        nk_qr_decoder_create,
        nk_qr_decoder_destroy,
        nk_qr_decode,
        nk_qr_result_info,
        nk_qr_result_copy,
    )
}

#[cfg(all(test, not(target_arch = "wasm32")))]
mod tests {
    use super::*;
    #[test]
    fn engines_remain_reachable_through_the_shared_binary() {
        for name in [
            "nk_renderer_abi_version",
            "nk_text_abi_version",
            "nk_qr_abi_version",
        ] {
            let entry = unsafe { nk_runtime_lookup(name.as_ptr(), name.len()) };
            assert!(!entry.is_null());
            let version: extern "C" fn() -> u32 = unsafe { std::mem::transmute(entry) };
            assert_eq!(version(), 1);
        }
        for name in [
            "nk_renderer_create",
            "nk_renderer_render",
            "nk_text_layout",
            "nk_text_glyph",
            "nk_text_raster",
            "nk_qr_encode",
            "nk_qr_decode",
        ] {
            assert!(!unsafe { nk_runtime_lookup(name.as_ptr(), name.len()) }.is_null());
        }
        assert!(unsafe { nk_runtime_lookup(b"unknown".as_ptr(), 7) }.is_null());
        assert!(unsafe { nk_runtime_lookup(std::ptr::null(), 3) }.is_null());
        assert!(unsafe { nk_runtime_lookup(b"x".as_ptr(), 129) }.is_null());
    }
}
