//! Worker-only host callbacks. The JS adapter supplies synchronous Blob range reads and
//! bounded output windows; no shared memory, browser filesystem permission or JS object
//! is retained inside Rust. Host IDs live until the corresponding owner is destroyed.
use crate::{NkZipLimits, NkZipSink, NkZipSource, nk_zip_reader_open, nk_zip_writer_open};
use std::cell::RefCell;

#[link(wasm_import_module = "nativekit_zip_host")]
unsafe extern "C" {
    fn read_blob(id: u32, position: u64, destination: *mut u8, length: u32) -> i32;
    fn write_output(id: u32, source: *const u8, length: u32) -> i32;
    fn flush_output(id: u32) -> i32;
}
unsafe extern "C" fn read_at(
    context: usize,
    position: u64,
    destination: *mut u8,
    length: u64,
) -> i64 {
    if length > 65536 {
        return -1;
    }
    unsafe { read_blob(context as u32, position, destination, length as u32) as i64 }
}
unsafe extern "C" fn write(context: usize, source: *const u8, length: u64) -> i64 {
    if length > 65536 {
        return -1;
    }
    unsafe { write_output(context as u32, source, length as u32) as i64 }
}
unsafe extern "C" fn flush(context: usize) -> i32 {
    unsafe { flush_output(context as u32) }
}
thread_local! { static WORKSPACE: RefCell<Vec<u64>> = const { RefCell::new(Vec::new()) }; }
/// Eight-byte aligned call workspace. Contents are valid until the next request.
#[unsafe(no_mangle)]
pub extern "C" fn nk_zip_wasm_buffer(length: u32) -> *mut u8 {
    if length > 128 * 1024 {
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
/// # Safety
/// The descriptor and output obey the C ABI pointer contract. Blob ID remains live until
/// reader_destroy returns; host callbacks must catch JS errors and return a negative value.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_zip_wasm_open_blob(
    id: u32,
    size: u64,
    limits: *const NkZipLimits,
    out: *mut u64,
) -> i32 {
    let source = NkZipSource {
        size,
        context: id as usize,
        read_at: Some(read_at),
    };
    unsafe {
        nk_zip_reader_open(
            if id == 0 { std::ptr::null() } else { &source },
            limits,
            out,
        )
    }
}
/// # Safety
/// Output ID remains live until writer_finish/destroy returns. Host write callbacks enforce
/// their output window and are drained between operations before receiving more input.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_zip_wasm_open_output(
    id: u32,
    limits: *const NkZipLimits,
    out: *mut u64,
) -> i32 {
    let sink = NkZipSink {
        context: id as usize,
        write: Some(write),
        flush: Some(flush),
    };
    unsafe { nk_zip_writer_open(if id == 0 { std::ptr::null() } else { &sink }, limits, out) }
}
