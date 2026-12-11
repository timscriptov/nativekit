use super::*;
use std::{
    io::Write,
    sync::{Barrier, atomic::AtomicU64},
    thread,
};
static NEXT: AtomicU64 = AtomicU64::new(0);
fn path(suffix: &str) -> std::path::PathBuf {
    std::env::temp_dir().join(format!(
        "capture-desktop-{}-{}.{suffix}",
        std::process::id(),
        NEXT.fetch_add(1, Ordering::Relaxed)
    ))
}
fn wait(ready: impl Fn() -> bool, worker: &mut Running) {
    let deadline = Instant::now() + Duration::from_secs(10);
    while !ready() {
        if worker.worker.as_ref().is_some_and(thread::JoinHandle::is_finished) {
            panic!("capture worker ended before the requested progress: {:?}", worker.join());
        }
        assert!(Instant::now() < deadline, "capture fixture timed out");
        thread::sleep(Duration::from_millis(5));
    }
}
#[test]
fn rgba_rotation_is_an_exact_pixel_permutation() {
    let source = [
        1, 2, 3, 255, 4, 5, 6, 255, 7, 8, 9, 255, 10, 11, 12, 255, 13, 14, 15, 255, 16, 17, 18, 255,
    ];
    let (w, h, rotated) = rotate(3, 2, &source, 90).unwrap();
    assert_eq!((w, h), (2, 3));
    assert_eq!(
        rotated,
        [
            10, 11, 12, 255, 1, 2, 3, 255, 13, 14, 15, 255, 4, 5, 6, 255, 16, 17, 18, 255, 7, 8, 9,
            255
        ]
    );
    assert!(rotate(3, 2, &source[..20], 0).is_err());
}
#[test]
fn cancellation_before_publication_removes_only_staging() {
    let target = path("mp4");
    let owner = Shared::new(0);
    owner.command.store(crate::FINISH, Ordering::Release);
    let mut output = staging::Staging::new(&target).unwrap();
    output.file.write_all(b"complete recording").unwrap();
    owner.cancel();
    assert!(!publish(&owner, &mut output).unwrap());
    drop(output);
    assert!(!target.exists());
}
#[test]
fn overlapping_cancel_waits_for_publication_then_preserves_committed_progress() {
    let target = path("mp4");
    let owner = Arc::new(Shared::new(0));
    owner.command.store(crate::FINISH, Ordering::Release);
    let mut output = staging::Staging::new(&target).unwrap();
    output.file.write_all(b"complete recording").unwrap();
    output.prepare().unwrap();
    let publication = crate::lock(&owner.publication);
    let ready = Arc::new(Barrier::new(2));
    let other = owner.clone();
    let barrier = ready.clone();
    let cancelled = thread::spawn(move || {
        barrier.wait();
        other.cancel();
    });
    ready.wait();
    output.publish().unwrap();
    owner.command.store(crate::COMMITTED, Ordering::Release);
    drop(publication);
    cancelled.join().unwrap();
    assert!(!owner.cancelled());
    assert_eq!(owner.command.load(Ordering::Acquire), crate::COMMITTED);
    drop(output);
    assert_eq!(std::fs::read(&target).unwrap(), b"complete recording");
    std::fs::remove_file(target).unwrap();
}
#[test]
fn cancellation_after_publication_never_deletes_the_final_or_a_foreign_replacement() {
    let target = path("m4a");
    let owner = Shared::new(0);
    owner.command.store(crate::FINISH, Ordering::Release);
    let mut output = staging::Staging::new(&target).unwrap();
    output.file.write_all(b"recording").unwrap();
    assert!(publish(&owner, &mut output).unwrap());
    owner.cancel();
    assert!(!owner.cancelled());
    std::fs::remove_file(&target).unwrap();
    std::fs::write(&target, b"foreign replacement").unwrap();
    drop(output);
    owner.cancel();
    assert_eq!(std::fs::read(&target).unwrap(), b"foreign replacement");
    std::fs::remove_file(target).unwrap();
}

#[test]
#[ignore = "requires fresh GStreamer real synthetic source plugins"]
fn synthetic_pixels_and_track_timestamps_use_one_running_clock() {
    let input = devices::Input::synthetic(true, true, 0, 200_000_000).unwrap();
    let api = input.pipeline.api;
    let mut video = None;
    let mut audio = None;
    let deadline = Instant::now() + Duration::from_secs(5);
    while video.is_none() || audio.is_none() {
        assert!(Instant::now() < deadline);
        api.bus(input.pipeline.pointer).unwrap();
        if video.is_none() {
            video = gst::pull(input.video.as_ref().unwrap(), 5_000_000);
        }
        if audio.is_none() {
            audio = gst::pull(input.audio.as_ref().unwrap(), 5_000_000);
        }
    }
    let video = video.unwrap();
    let audio = audio.unwrap();
    let (w, h, pixels) = rgba(&video, 0).unwrap();
    assert_eq!((w, h), (640, 480));
    assert!(
        pixels
            .chunks_exact(4)
            .all(|p| p == [0x11, 0x22, 0x33, 0xff])
    );
    let v = api.sample_us(video.pointer).unwrap();
    let a = api.sample_us(audio.pointer).unwrap();
    assert!(
        a - v >= 150_000,
        "the deliberate 200ms microphone start offset was lost: audio={a}us video={v}us"
    );
    let timeline = Timeline::new(0);
    assert_eq!(
        timeline.map(a).unwrap().unwrap().us - timeline.map(v).unwrap().unwrap().us,
        a - v
    );
    unsafe extern "C" fn copied(
        context: *mut std::ffi::c_void,
        bytes: *const u8,
        count: usize,
    ) -> i32 {
        if context.is_null() || bytes.is_null() || count > 64 * 1024 * 1024 {
            return -1;
        }
        unsafe {
            (*(context as *mut Vec<u8>))
                .extend_from_slice(std::slice::from_raw_parts(bytes, count));
        }
        0
    }
    let mut jpeg = Vec::<u8>::new();
    assert_eq!(
        unsafe {
            crate::nk_capture_jpeg(
                w,
                h,
                pixels.as_ptr(),
                pixels.len(),
                Some(copied),
                &mut jpeg as *mut Vec<u8> as *mut std::ffi::c_void,
            )
        },
        0
    );
    let mut decoder = jpeg_decoder::Decoder::new(std::io::Cursor::new(jpeg));
    let decoded = decoder.decode().unwrap();
    let info = decoder.info().unwrap();
    assert_eq!((info.width, info.height), (640, 480));
    assert!(
        decoded[..3]
            .iter()
            .zip([17i16, 34, 51])
            .all(|(value, expected)| (i16::from(*value) - expected).abs() <= 5)
    );
    let pcm = audio_sample(&audio).unwrap();
    assert!(!pcm.is_empty());
    assert!(pcm.iter().any(|value| *value != 0));
}

struct Running {
    owner: Arc<Shared>,
    worker: Option<std::thread::JoinHandle<Result<()>>>,
}
impl Running {
    fn join(&mut self) -> Result<()> {
        self.worker.take().unwrap().join().unwrap()
    }
}
impl Drop for Running {
    fn drop(&mut self) {
        if let Some(worker) = self.worker.take() {
            self.owner.cancel();
            let _ = worker.join();
        }
    }
}
fn fixture(target: &Path, kind: u32, pause: bool, audio_offset: u64) -> (u64, u64) {
    let codecs = encode::codecs();
    assert!(!codecs.aac.is_empty(), "{}", codecs.audio_error);
    if kind == 2 {
        assert!(!codecs.h264.is_empty(), "{}", codecs.video_error);
    }
    let owner = Arc::new(Shared::new(0));
    let work = owner.clone();
    let destination = target.to_owned();
    let started = Instant::now();
    let worker = thread::spawn(move || {
        let output = staging::Staging::new(&destination)?;
        let input = devices::Input::synthetic(kind == 2, true, 0, audio_offset)?;
        run_input(work, kind, input, Some(output))
    });
    let mut running = Running {
        owner: owner.clone(),
        worker: Some(worker),
    };
    wait(|| crate::lock(&owner.progress).duration >= 350, &mut running);
    if pause {
        owner.paused.store(true, Ordering::Release);
        thread::sleep(Duration::from_millis(150));
        let before = crate::lock(&owner.progress).duration;
        thread::sleep(Duration::from_millis(250));
        assert_eq!(
            crate::lock(&owner.progress).duration,
            before,
            "paused capture leaked input to an encoder"
        );
        owner.paused.store(false, Ordering::Release);
    }
    wait(|| crate::lock(&owner.progress).duration >= 800, &mut running);
    owner.command.store(crate::FINISH, Ordering::Release);
    running.join().unwrap();
    let duration = crate::lock(&owner.progress).duration;
    let wall = started.elapsed().as_millis() as u64;
    assert!(target.exists());
    assert_eq!(owner.command.load(Ordering::Acquire), crate::COMMITTED);
    owner.cancel();
    assert!(!owner.cancelled());
    (duration, wall)
}
#[test]
#[ignore = "requires fresh GStreamer AAC/H264 plugins and CAPTURE_FIXTURE_DIR; validate with verify-fixtures.py"]
fn synthetic_recording_files_are_real_muxed_fixtures() {
    let directory =
        std::env::var_os("CAPTURE_FIXTURE_DIR").expect("Set an empty CAPTURE_FIXTURE_DIR");
    let directory = std::path::PathBuf::from(directory);
    std::fs::create_dir_all(&directory).unwrap();
    assert!(
        std::fs::read_dir(&directory).unwrap().next().is_none(),
        "Use a new empty fixture directory"
    );
    let mut manifest = String::from("[");
    for (index, (name, kind, pause, offset)) in [
        ("voice.m4a", 1, true, 0),
        ("movie.mp4", 2, true, 0),
        ("skew.mp4", 2, false, 200_000_000),
    ]
    .into_iter()
    .enumerate()
    {
        let target = directory.join(name);
        assert!(!target.exists());
        let (duration, wall) = fixture(&target, kind, pause, offset);
        if pause {
            assert!(
                duration + 250 < wall,
                "pause duration was not removed from the media timeline"
            );
        }
        if index > 0 {
            manifest.push(',');
        }
        manifest.push_str(&format!("{{\"file\":\"{name}\",\"durationMs\":{duration},\"wallMs\":{wall},\"video\":{},\"audioOffsetMs\":{}}}",kind==2,offset/1_000_000));
    }
    manifest.push(']');
    std::fs::write(directory.join("manifest.json"), manifest).unwrap();
}
#[test]
#[ignore = "requires fresh GStreamer sources and codecs"]
fn cancelling_live_input_joins_and_never_publishes_output() {
    let _ = encode::codecs();
    let target = path("mp4");
    let owner = Arc::new(Shared::new(0));
    let work = owner.clone();
    let destination = target.clone();
    let worker = thread::spawn(move || {
        let output = staging::Staging::new(&destination)?;
        let input = devices::Input::synthetic(true, true, 0, 0)?;
        run_input(work, 2, input, Some(output))
    });
    let mut running = Running {
        owner: owner.clone(),
        worker: Some(worker),
    };
    wait(|| crate::lock(&owner.progress).started, &mut running);
    let cancelled = Instant::now();
    owner.cancel();
    running.join().unwrap();
    assert!(cancelled.elapsed() < Duration::from_secs(2));
    assert!(!target.exists());
}
