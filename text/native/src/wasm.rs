use std::cell::RefCell;

thread_local! { static WORKSPACE: RefCell<Vec<u64>> = const { RefCell::new(Vec::new()) }; }

/// Eight-byte aligned, instance-owned scratch storage. Never retain across calls.
#[unsafe(no_mangle)]
pub extern "C" fn nk_text_wasm_buffer(length: u32) -> *mut u8 {
    if length > 32 * 1024 * 1024 + 65536 {
        return std::ptr::null_mut();
    }
    WORKSPACE.with(|storage| {
        let mut storage = storage.borrow_mut();
        let words = length.max(8).div_ceil(8) as usize;
        let additional = words.saturating_sub(storage.len());
        if storage.try_reserve_exact(additional).is_err() {
            return std::ptr::null_mut();
        }
        storage.resize(words, 0);
        storage.as_mut_ptr().cast()
    })
}
