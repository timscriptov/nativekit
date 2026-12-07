#![cfg(all(target_os = "linux", feature = "system-tests"))]

use nativekit_audio::ffi::*;
use serde_json::{Value, json};
use std::{
    ffi::c_void,
    ptr,
    sync::atomic::{AtomicUsize, Ordering},
    time::{Duration, Instant},
};

fn wait(mut ready: impl FnMut() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(10);
    while !ready() {
        assert!(Instant::now() < deadline, "Audio device or worker stalled");
        std::thread::sleep(Duration::from_millis(2));
    }
}
fn copy_json(mut copy: impl FnMut(*mut u8, u64) -> i64) -> Value {
    let length = copy(ptr::null_mut(), 0);
    if length == -2 {
        panic!("Audio ABI error: {}", error());
    }
    assert!(length > 0, "Missing audio metadata: {length}");
    let mut bytes = vec![0; length as usize];
    assert_eq!(copy(bytes.as_mut_ptr(), bytes.len() as u64), length);
    serde_json::from_slice(&bytes).unwrap()
}
fn error() -> Value {
    copy_json(|p, n| unsafe { nk_audio_error_copy_json(p, n) })
}
fn runtime(config: Value) -> u64 {
    let bytes = config.to_string().into_bytes();
    let handle = unsafe { nk_audio_runtime_create(bytes.as_ptr(), bytes.len() as u64) };
    assert!(handle > 0, "{}", error());
    wait(|| nk_audio_runtime_state(handle as u64) != 0);
    assert_eq!(
        nk_audio_runtime_state(handle as u64),
        1,
        "{}",
        copy_json(|p, n| unsafe { nk_audio_runtime_error_copy_json(handle as u64, p, n) })
    );
    handle as u64
}
fn open(runtime: u64, request: Value) -> u64 {
    let bytes = request.to_string().into_bytes();
    let handle = unsafe { nk_audio_stream_open(runtime, bytes.as_ptr(), bytes.len() as u64) };
    assert!(handle > 0, "{}", error());
    handle as u64
}
fn ready(stream: u64) -> Value {
    wait(|| nk_audio_stream_state(stream) != 0);
    copy_json(|p, n| unsafe { nk_audio_stream_head_copy_json(stream, p, n) })
}
fn close(runtime: u64, streams: &[u64]) {
    wait(|| nk_audio_runtime_close(runtime) == 0);
    if !streams.is_empty() {
        assert_eq!(nk_audio_runtime_release(runtime), -1);
    }
    for stream in streams {
        assert_eq!(nk_audio_stream_finished(*stream), 1);
        assert_eq!(nk_audio_stream_release(*stream), 0);
        assert_eq!(nk_audio_stream_release(*stream), 0);
    }
    assert_eq!(nk_audio_runtime_release(runtime), 0);
}

fn virtual_ids(runtime: u64) -> (String, String) {
    let output = std::env::var("NATIVEKIT_AUDIO_TEST_OUTPUT")
        .expect("Explicit virtual output ID is required");
    let input =
        std::env::var("NATIVEKIT_AUDIO_TEST_INPUT").expect("Explicit virtual input ID is required");
    // The fixture supplies ALSA PulseAudio PCMs bound only to its null sink/monitor.
    assert!(output.starts_with("alsa:nativekit_test_") && output.ends_with("_output"));
    assert!(input.starts_with("alsa:nativekit_test_") && input.ends_with("_input"));
    let devices = copy_json(|p, n| unsafe { nk_audio_devices_copy_json(runtime, p, n) });
    assert_eq!(devices["host"], "Alsa");
    let entries = devices["devices"].as_array().unwrap();
    assert!(
        entries
            .iter()
            .any(|d| d["id"] == output && d["output"] == true)
    );
    assert!(
        entries
            .iter()
            .any(|d| d["id"] == input && d["input"] == true)
    );
    (output, input)
}

struct Observer {
    wakes: AtomicUsize,
    wrong_thread: AtomicUsize,
}
struct Session {
    id: u64,
    streams: Vec<u64>,
    observer: Box<Observer>,
}
impl Session {
    fn new(config: Value) -> Self {
        Self {
            id: runtime(config),
            streams: Vec::new(),
            observer: Box::new(Observer {
                wakes: AtomicUsize::new(0),
                wrong_thread: AtomicUsize::new(0),
            }),
        }
    }
    fn open(&mut self, request: Value) -> u64 {
        let id = open(self.id, request);
        self.streams.push(id);
        id
    }
}
impl Drop for Session {
    fn drop(&mut self) {
        // Assertions may unwind with a live foreign callback. Retain its userdata
        // through worker join, including the failing-test path.
        if nk_audio_runtime_state(self.id) < 0 {
            return;
        }
        while nk_audio_runtime_close(self.id) == -1 {
            std::thread::sleep(Duration::from_millis(1));
        }
        for id in &self.streams {
            nk_audio_stream_release(*id);
        }
        nk_audio_runtime_release(self.id);
    }
}
unsafe extern "C" fn wake(data: *mut c_void) {
    let observer = unsafe { &*data.cast::<Observer>() };
    if std::thread::current().name() != Some("NativeKitAudio") {
        observer.wrong_thread.fetch_add(1, Ordering::SeqCst);
    }
    observer.wakes.fetch_add(1, Ordering::SeqCst);
}

#[test]
fn actual_pcm_output_reaches_a_virtual_input_with_positions_and_bounded_queues() {
    let mut session =
        Session::new(json!({"host":"ALSA","maximumStreams":2,"maximumBufferBytes":8388608}));
    let runtime = session.id;
    assert_eq!(
        unsafe {
            nk_audio_runtime_set_waker(
                runtime,
                Some(wake),
                (&*session.observer as *const Observer).cast_mut().cast(),
            )
        },
        0
    );
    let (output_id, input_id) = virtual_ids(runtime);
    assert_eq!(nk_audio_devices_refresh(runtime), 0);
    wait(|| {
        copy_json(|p, n| unsafe { nk_audio_devices_copy_json(runtime, p, n) })["generation"]
            .as_u64()
            .unwrap()
            >= 2
    });
    let input = session.open(
        json!({"direction":"input","deviceId":input_id,"sampleRate":48000,"channels":2,"bufferFrames":2048,"queueFrames":65536}),
    );
    let input_head = ready(input);
    assert_eq!(input_head["sampleRate"], 48000);
    assert_eq!(input_head["channels"], 2);
    let output = session.open(
        json!({"direction":"output","deviceId":output_id,"sampleRate":48000,"channels":2,"bufferFrames":2048,"queueFrames":8192}),
    );
    let output_head = ready(output);
    assert_eq!(output_head["channels"], 2);
    let mut captured = Vec::new();
    let mut position = 0u64;
    let mut last_input = 0u64;
    let mut timestamp = 0u64;
    let mut written = 0u64;
    let started = Instant::now();
    let mut input_buffer = vec![0.0f32; 8192];
    while started.elapsed() < Duration::from_secs(5) {
        let mut data = vec![0.0f32; 1024];
        for (frame, pair) in data.chunks_exact_mut(2).enumerate() {
            let value =
                (((written + frame as u64) as f32 * std::f32::consts::TAU * 440.0) / 48000.0).sin()
                    * 0.25;
            pair[0] = value;
            pair[1] = -value * 0.5;
        }
        let count = unsafe { nk_audio_output_write(output, data.as_ptr(), 512) };
        assert!(count >= 0, "{}", error());
        written += count as u64;
        let mut first = 0;
        let mut stamp = 0;
        let mut skipped = 0;
        let count = unsafe {
            nk_audio_input_read(
                input,
                input_buffer.as_mut_ptr(),
                4096,
                &mut first,
                &mut stamp,
                &mut skipped,
            )
        };
        assert!(count >= 0, "{}", error());
        if count > 0 {
            assert!(first >= last_input);
            assert!(stamp >= timestamp);
            assert_eq!(skipped, first.saturating_sub(position));
            position = first + count as u64;
            last_input = first;
            timestamp = stamp;
            captured.extend_from_slice(&input_buffer[..count as usize * 2]);
        }
        std::thread::sleep(Duration::from_millis(2));
    }
    assert!(
        written >= 24000,
        "Insufficient device progress: {written}; output={output_head}, stats={}, input={}",
        copy_json(|p, n| unsafe { nk_audio_stream_stats_copy_json(output, p, n) }),
        copy_json(|p, n| unsafe { nk_audio_stream_stats_copy_json(input, p, n) })
    );
    let mut signal = 0;
    let mut energy = 0.0f64;
    let mut channel_error = 0.0f64;
    for pair in captured.chunks_exact(2) {
        if pair[0].abs() > 0.01 {
            signal += 1;
            energy += f64::from(pair[0]).powi(2);
            channel_error += f64::from(pair[1] + pair[0] * 0.5).powi(2);
        }
    }
    assert!(
        signal > 2000,
        "Output did not reach virtual input; captured {} frames",
        captured.len() / 2
    );
    assert!(
        channel_error < energy * 0.02,
        "Stereo frame ordering/conversion changed: {channel_error}/{energy}"
    );
    wait(|| {
        copy_json(|p,n| unsafe { nk_audio_stream_stats_copy_json(output,p,n) })["processedFrames"].as_u64().unwrap() == written
    });
    close(runtime, &[input, output]);
    let observer = &session.observer;
    let wakes = observer.wakes.load(Ordering::SeqCst);
    assert!(wakes > 10);
    assert_eq!(observer.wrong_thread.load(Ordering::SeqCst), 0);
    std::thread::sleep(Duration::from_millis(20));
    assert_eq!(observer.wakes.load(Ordering::SeqCst), wakes);
}

#[test]
fn failed_opens_return_capacity_and_parent_closing_cancels_pending_opens() {
    for iteration in 0..12 {
        let mut session = Session::new(json!({"host":"ALSA","maximumStreams":1}));
        let runtime = session.id;
        let (output, _) = virtual_ids(runtime);
        let bad = session.open(json!({"direction":"output","deviceId":"not-a-device"}));
        wait(|| nk_audio_stream_finished(bad) == 1);
        assert_eq!(nk_audio_stream_state(bad), 5);
        assert_eq!(nk_audio_stream_release(bad), 0);
        let stream =
            session.open(json!({"direction":"output","deviceId":output,"queueFrames":4800}));
        let bytes = br#"{"direction":"output"}"#;
        assert_eq!(
            unsafe { nk_audio_stream_open(runtime, bytes.as_ptr(), bytes.len() as u64) },
            -2
        );
        assert_eq!(error()["kind"], "limit");
        if iteration % 2 == 0 {
            ready(stream);
        }
        close(runtime, &[stream]);
    }
}

#[test]
fn queue_budget_and_pcm_validation_apply_before_accepting_data() {
    let mut session =
        Session::new(json!({"host":"ALSA","maximumStreams":1,"maximumBufferBytes":65536}));
    let runtime = session.id;
    let (output, _) = virtual_ids(runtime);
    let bytes = json!({"direction":"output","deviceId":output,"queueFrames":4800})
        .to_string()
        .into_bytes();
    assert_eq!(
        unsafe { nk_audio_stream_open(runtime, bytes.as_ptr(), bytes.len() as u64) },
        -2
    );
    assert_eq!(error()["kind"], "limit");
    let stream = session.open(
        json!({"direction":"output","deviceId":output,"sampleRate":48000,"channels":2,"queueFrames":128}),
    );
    ready(stream);
    let invalid = [f32::NAN, 0.0];
    assert_eq!(
        unsafe { nk_audio_output_write(stream, invalid.as_ptr(), 1) },
        -2
    );
    assert_eq!(error()["kind"], "invalidInput");
    let stats = copy_json(|p, n| unsafe { nk_audio_stream_stats_copy_json(stream, p, n) });
    assert_eq!(stats["submittedFrames"], 0);
    let data = vec![0.1f32; 32768];
    let count = unsafe { nk_audio_output_write(stream, data.as_ptr(), 16384) };
    assert!(
        (1..=128).contains(&count),
        "Queue did not bound a large write: {count}"
    );
    close(runtime, &[stream]);
}
