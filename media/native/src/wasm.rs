//! Worker/host synchronous byte source; no shared memory or browser permission is required.
use crate::ffi::{NkMediaSource, nk_media_decoder_open};
use std::cell::RefCell;
#[link(wasm_import_module = "nativekit_media_host")]
unsafe extern "C" {
    fn read_at(id: u32, position: u64, destination: *mut u8, length: u32) -> i32;
}
unsafe extern "C" fn read(context: usize, position: u64, destination: *mut u8, length: u64) -> i64 {
    if length > 65536 {
        return -1;
    }
    unsafe { read_at(context as u32, position, destination, length as u32) as i64 }
}
thread_local! { static WORKSPACE: RefCell<Vec<u64>> = const { RefCell::new(Vec::new()) }; }
thread_local! { static VIDEO_WORKSPACE: RefCell<Vec<u64>> = const { RefCell::new(Vec::new()) }; }
#[unsafe(no_mangle)]
pub extern "C" fn nk_media_wasm_video_buffer(length: u32) -> *mut u8 {
    if length > 16 * 1024 * 1024 + 8256 {
        return std::ptr::null_mut();
    }
    VIDEO_WORKSPACE.with(|storage| {
        let mut storage = storage.borrow_mut();
        let size = length.max(8).div_ceil(8) as usize;
        let extra = size.saturating_sub(storage.len());
        if storage.try_reserve_exact(extra).is_err() {
            return std::ptr::null_mut();
        }
        storage.resize(size, 0);
        storage.as_mut_ptr().cast()
    })
}
/// # Safety
/// Source identifier, options and output follow nk_media_video_open requirements.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_wasm_video_open(
    id: u32,
    size: u64,
    options: *const u8,
    length: u32,
    output: *mut u64,
) -> i64 {
    let source = NkMediaSource {
        size,
        context: id as usize,
        read_at: Some(read),
    };
    unsafe {
        crate::ffi::nk_media_video_open(
            if id == 0 { std::ptr::null() } else { &source },
            options,
            length as u64,
            output,
        )
    }
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_media_wasm_buffer(length: u32) -> *mut u8 {
    if length > 65536 * 8 * 4 + 8192 + 64 {
        return std::ptr::null_mut();
    }
    WORKSPACE.with(|storage| {
        let mut storage = storage.borrow_mut();
        let size = length.max(8).div_ceil(8) as usize;
        let extra = size.saturating_sub(storage.len());
        if storage.try_reserve_exact(extra).is_err() {
            return std::ptr::null_mut();
        }
        storage.resize(size, 0);
        storage.as_mut_ptr().cast()
    })
}
/// # Safety
/// The byte source ID and options/output pointers remain valid as required by the C ABI.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_media_wasm_open(
    id: u32,
    size: u64,
    options: *const u8,
    length: u32,
    output: *mut u64,
) -> i64 {
    let source = NkMediaSource {
        size,
        context: id as usize,
        read_at: Some(read),
    };
    unsafe {
        nk_media_decoder_open(
            if id == 0 { std::ptr::null() } else { &source },
            options,
            length as u64,
            output,
        )
    }
}
