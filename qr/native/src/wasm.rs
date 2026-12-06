//! Aligned call workspace for the JavaScript adapter. Never exposes decoder-owned storage.
use std::cell::RefCell;

const MAX_SCRATCH: usize = 128 * 1024 * 1024 + 64 * 1024;
thread_local! { static SCRATCH: RefCell<Vec<u64>> = const { RefCell::new(Vec::new()) }; }

/// A pointer remains valid until the next workspace request. The adapter copies results
/// before making another call; native decoder allocations are separate from this buffer.
#[unsafe(no_mangle)]
pub extern "C" fn nk_qr_wasm_buffer(length: u32) -> *mut u8 {
    let length = length as usize;
    if length > MAX_SCRATCH {
        return std::ptr::null_mut();
    }
    let words = length.max(8).div_ceil(8);
    SCRATCH.with(|buffer| {
        let mut buffer = buffer.borrow_mut();
        let additional = words.saturating_sub(buffer.len());
        if buffer.try_reserve_exact(additional).is_err() {
            return std::ptr::null_mut();
        }
        buffer.resize(words, 0);
        buffer.as_mut_ptr().cast()
    })
}
