use nativekit_media::ffi::*;
use std::{
    ptr,
    sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering},
};

struct Data {
    bytes: Vec<u8>,
    id: AtomicU64,
    interrupt: AtomicBool,
    busy_read: AtomicI64,
    busy_destroy: AtomicI64,
}
unsafe extern "C" fn read_at(context: usize, position: u64, output: *mut u8, length: u64) -> i64 {
    let data = unsafe { &*(context as *const Data) };
    if data.interrupt.swap(false, Ordering::SeqCst) {
        let id = data.id.load(Ordering::SeqCst);
        let mut read = NkMediaRead::default();
        data.busy_read.store(
            unsafe { nk_media_decoder_read(id, ptr::null_mut(), 0, &mut read) },
            Ordering::SeqCst,
        );
        data.busy_destroy
            .store(nk_media_decoder_destroy(id), Ordering::SeqCst);
        nk_media_decoder_stop(id);
    }
    let position = position as usize;
    if position >= data.bytes.len() {
        return 0;
    }
    let count = (length as usize).min(data.bytes.len() - position);
    unsafe {
        ptr::copy_nonoverlapping(data.bytes.as_ptr().add(position), output, count);
    }
    count as i64
}
fn error() -> serde_json::Value {
    let size = unsafe { nk_media_error_copy_json(ptr::null_mut(), 0) };
    let mut buffer = vec![0; size as usize];
    assert_eq!(
        unsafe { nk_media_error_copy_json(buffer.as_mut_ptr(), size as u64) },
        size
    );
    serde_json::from_slice(&buffer).unwrap()
}
fn wave() -> Vec<u8> {
    let frames = 100000u32;
    let mut data = b"RIFF".to_vec();
    data.extend((frames * 2 + 36).to_le_bytes());
    data.extend(b"WAVEfmt ");
    data.extend(16u32.to_le_bytes());
    data.extend(1u16.to_le_bytes());
    data.extend(1u16.to_le_bytes());
    data.extend(48000u32.to_le_bytes());
    data.extend(96000u32.to_le_bytes());
    data.extend(2u16.to_le_bytes());
    data.extend(16u16.to_le_bytes());
    data.extend(b"data");
    data.extend((frames * 2).to_le_bytes());
    for i in 0..frames {
        data.extend((i as i16).to_le_bytes());
    }
    data
}
#[test]
fn abi_validates_owns_seeks_and_cancels_without_holding_registry_across_callbacks() {
    assert_eq!(nk_media_abi_version(), 1);
    assert_eq!(std::mem::size_of::<NkMediaRead>(), 32);
    let mut handle = 111;
    assert_eq!(
        unsafe { nk_media_decoder_open(ptr::null(), ptr::null(), 0, &mut handle) },
        -1
    );
    assert_eq!(handle, 0);
    assert_eq!(error()["kind"], "InvalidInput");
    let data = Box::new(Data {
        bytes: wave(),
        id: AtomicU64::new(0),
        interrupt: AtomicBool::new(false),
        busy_read: AtomicI64::new(99),
        busy_destroy: AtomicI64::new(99),
    });
    let source = NkMediaSource {
        size: data.bytes.len() as u64,
        context: (&*data as *const Data) as usize,
        read_at: Some(read_at),
    };
    assert_eq!(
        unsafe { nk_media_decoder_open(&source, ptr::null(), 0, &mut handle) },
        0
    );
    data.id.store(handle, Ordering::SeqCst);
    let info_length = unsafe { nk_media_decoder_info_json(handle, ptr::null_mut(), 0) };
    let mut bytes = vec![0; info_length as usize];
    assert_eq!(
        unsafe { nk_media_decoder_info_json(handle, bytes.as_mut_ptr(), bytes.len() as u64) },
        info_length
    );
    let info: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(info["sample_rate"], 48000);
    assert_eq!(info["channels"], 1);
    let mut position = 0;
    assert_eq!(
        unsafe { nk_media_decoder_seek(handle, 7001, &mut position) },
        0
    );
    assert_eq!(position, 7001);
    let mut pcm = [99.0; 257];
    let mut read = NkMediaRead::default();
    assert_eq!(
        unsafe { nk_media_decoder_read(handle, pcm.as_mut_ptr(), pcm.len() as u64, &mut read) },
        0
    );
    assert_eq!(read.position_frames, 7001);
    assert!(read.frames > 0);
    assert_eq!(pcm[0], 7001.0 / 32768.0);
    data.interrupt.store(true, Ordering::SeqCst);
    let mut cancelled = false;
    for _ in 0..1000 {
        let status =
            unsafe { nk_media_decoder_read(handle, pcm.as_mut_ptr(), pcm.len() as u64, &mut read) };
        if status != 0 {
            assert_eq!(error()["kind"], "Cancelled");
            cancelled = true;
            break;
        }
    }
    assert!(cancelled);
    assert_eq!(data.busy_read.load(Ordering::SeqCst), -1);
    assert_eq!(data.busy_destroy.load(Ordering::SeqCst), -1);
    assert_eq!(nk_media_decoder_destroy(handle), 0);
    assert_eq!(nk_media_decoder_stop(handle), -1);
    assert_eq!(error()["kind"], "Closed");
    assert_eq!(nk_media_decoder_destroy(handle), -1);
}
