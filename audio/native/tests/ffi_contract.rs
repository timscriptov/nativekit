use nativekit_audio::ffi::*;
use std::{
    ptr,
    sync::{Arc, Barrier},
};

#[test]
fn unsupported_host_failure_can_be_inspected_closed_and_released() {
    let request = br#"{"host":"not-a-system-audio-host"}"#;
    let runtime = unsafe { nk_audio_runtime_create(request.as_ptr(), request.len() as u64) };
    assert!(runtime > 0);
    let runtime = runtime as u64;
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
    while nk_audio_runtime_state(runtime) == 0 {
        assert!(std::time::Instant::now() < deadline);
        std::thread::sleep(std::time::Duration::from_millis(1));
    }
    assert_eq!(nk_audio_runtime_state(runtime), 4);
    let length = unsafe { nk_audio_runtime_error_copy_json(runtime, ptr::null_mut(), 0) };
    let mut bytes = vec![0; usize::try_from(length).unwrap()];
    assert_eq!(
        unsafe {
            nk_audio_runtime_error_copy_json(runtime, bytes.as_mut_ptr(), bytes.len() as u64)
        },
        length
    );
    let failure: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(failure["kind"], "unsupported");
    while nk_audio_runtime_close(runtime) == -1 {
        assert!(std::time::Instant::now() < deadline);
        std::thread::sleep(std::time::Duration::from_millis(1));
    }
    assert_eq!(nk_audio_runtime_release(runtime), 0);
}

fn error() -> serde_json::Value {
    let length = unsafe { nk_audio_error_copy_json(ptr::null_mut(), 0) };
    assert!(length > 0);
    let mut bytes = vec![0; length as usize];
    assert_eq!(
        unsafe { nk_audio_error_copy_json(bytes.as_mut_ptr(), bytes.len() as u64) },
        length
    );
    serde_json::from_slice(&bytes).unwrap()
}

#[test]
fn malformed_input_and_missing_handles_return_bounded_structured_errors() {
    assert_eq!(nk_audio_abi_version(), 1);
    for data in [
        b"{} invalid".as_slice(),
        b"{\"maximumStreams\":0}".as_slice(),
        b"{\"unexpected\":1}".as_slice(),
    ] {
        assert_eq!(
            unsafe { nk_audio_runtime_create(data.as_ptr(), data.len() as u64) },
            -2
        );
        assert_eq!(error()["kind"], "invalidInput");
    }
    assert_eq!(unsafe { nk_audio_runtime_create(ptr::null(), 8) }, -2);
    assert_eq!(error()["kind"], "invalidInput");
    assert_eq!(nk_audio_runtime_state(u64::MAX), -2);
    assert_eq!(error()["kind"], "closed");
    assert_eq!(nk_audio_runtime_release(u64::MAX), 0);
    assert_eq!(nk_audio_stream_release(u64::MAX), 0);
    assert_eq!(unsafe { nk_audio_output_write(1, ptr::null(), 16385) }, -2);
    assert_eq!(error()["kind"], "invalidInput");
}

#[test]
fn error_slots_are_thread_local_and_querying_the_size_preserves_the_error() {
    let barrier = Arc::new(Barrier::new(2));
    let threads: Vec<_> = (0..2)
        .map(|id| {
            let barrier = barrier.clone();
            std::thread::spawn(move || {
                if id == 0 {
                    assert_eq!(nk_audio_runtime_state(u64::MAX), -2);
                } else {
                    assert_eq!(unsafe { nk_audio_runtime_create(ptr::null(), 1) }, -2);
                }
                barrier.wait();
                assert_eq!(
                    error()["kind"],
                    if id == 0 { "closed" } else { "invalidInput" }
                );
                assert!(unsafe { nk_audio_error_copy_json(ptr::null_mut(), 0) } > 0);
                assert_eq!(
                    error()["kind"],
                    if id == 0 { "closed" } else { "invalidInput" }
                );
            })
        })
        .collect();
    for thread in threads {
        thread.join().unwrap();
    }
}
