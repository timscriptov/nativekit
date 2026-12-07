//! SDK-owned PCM device I/O. Managed runtimes never run on the device callback.
mod engine;
pub mod ffi;
mod pcm;

#[cfg(test)]
mod allocation_probe {
    use std::{
        alloc::{GlobalAlloc, Layout, System},
        cell::Cell,
    };
    pub struct Allocator;
    thread_local! {
        static TRACK: Cell<bool> = const { Cell::new(false) };
        static CALLS: Cell<usize> = const { Cell::new(0) };
    }
    fn count() {
        if TRACK.try_with(Cell::get).unwrap_or(false) {
            let _ = CALLS.try_with(|n| n.set(n.get() + 1));
        }
    }
    unsafe impl GlobalAlloc for Allocator {
        unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
            count();
            unsafe { System.alloc(layout) }
        }
        unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
            count();
            unsafe { System.alloc_zeroed(layout) }
        }
        unsafe fn dealloc(&self, pointer: *mut u8, layout: Layout) {
            count();
            unsafe { System.dealloc(pointer, layout) }
        }
        unsafe fn realloc(&self, pointer: *mut u8, layout: Layout, size: usize) -> *mut u8 {
            count();
            unsafe { System.realloc(pointer, layout, size) }
        }
    }
    #[global_allocator]
    static ALLOCATOR: Allocator = Allocator;
    pub fn calls(operation: impl FnOnce()) -> usize {
        struct Guard;
        impl Drop for Guard {
            fn drop(&mut self) {
                TRACK.with(|v| v.set(false));
            }
        }
        CALLS.with(|n| n.set(0));
        TRACK.with(|v| v.set(true));
        let guard = Guard;
        operation();
        drop(guard);
        CALLS.with(Cell::get)
    }
}
