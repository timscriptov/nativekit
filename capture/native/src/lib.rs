//! Owned native capture sessions. Android devices run on private workers, not the UI looper.
use std::{
    cell::RefCell,
    collections::HashMap,
    ffi::c_void,
    path::PathBuf,
    sync::{
        Arc, Condvar, Mutex, OnceLock,
        atomic::{AtomicBool, AtomicU8, AtomicU64, Ordering},
    },
    thread::JoinHandle,
};
#[cfg(target_os = "android")]
mod android;
#[cfg(any(target_os = "linux", target_os = "windows"))]
mod desktop;
mod levels;
mod output;
mod packets;
mod pixels;
mod timeline;

type Result<T> = std::result::Result<T, String>;
const RUN: u8 = 0;
const FINISH: u8 = 1;
const CANCEL: u8 = 2;
#[cfg(any(target_os = "linux", target_os = "windows"))]
const COMMITTED: u8 = 3;
static NEXT: AtomicU64 = AtomicU64::new(1);
static FRAME_SERIAL: AtomicU64 = AtomicU64::new(1);
static SESSIONS: OnceLock<Mutex<HashMap<u64, Arc<Session>>>> = OnceLock::new();
thread_local! { static ERROR: RefCell<String>=const {RefCell::new(String::new())}; }
fn lock<T>(value: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    value
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}
fn sessions() -> &'static Mutex<HashMap<u64, Arc<Session>>> {
    SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}
fn session(id: u64) -> Result<Arc<Session>> {
    lock(sessions())
        .get(&id)
        .cloned()
        .ok_or_else(|| "Capture session is closed".into())
}
fn fail(error: String) -> i32 {
    ERROR.with(|e| *e.borrow_mut() = error);
    -1
}
fn guarded(action: impl FnOnce() -> Result<i32>) -> i32 {
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(action)) {
        Ok(Ok(value)) => value,
        Ok(Err(error)) => fail(error),
        Err(_) => fail("Native capture operation failed".into()),
    }
}
#[derive(Default)]
struct Progress {
    started: bool,
    done: bool,
    success: bool,
    duration: u64,
    peak: i32,
    error: String,
    waveform: Vec<i32>,
}
struct Frame {
    width: u32,
    height: u32,
    serial: u64,
    rgba: Vec<u8>,
}
struct Shared {
    command: AtomicU8,
    paused: AtomicBool,
    rotation: AtomicU64,
    progress: Mutex<Progress>,
    complete: Condvar,
    frame: Mutex<Option<Frame>>,
    #[cfg(any(target_os = "linux", target_os = "windows"))]
    publication: Mutex<()>,
}
impl Shared {
    fn new(rotation: u32) -> Self {
        Self {
            command: AtomicU8::new(RUN),
            paused: AtomicBool::new(false),
            rotation: AtomicU64::new(rotation.into()),
            progress: Mutex::new(Progress::default()),
            complete: Condvar::new(),
            frame: Mutex::new(None),
            #[cfg(any(target_os = "linux", target_os = "windows"))]
            publication: Mutex::new(()),
        }
    }
    fn cancelled(&self) -> bool {
        self.command.load(Ordering::Acquire) == CANCEL
    }
    fn cancel(&self) {
        #[cfg(any(target_os = "linux", target_os = "windows"))]
        {
            let _publication = lock(&self.publication);
            if self.command.load(Ordering::Acquire) != COMMITTED {
                self.command.store(CANCEL, Ordering::Release);
            }
        }
        #[cfg(not(any(target_os = "linux", target_os = "windows")))]
        self.command.store(CANCEL, Ordering::Release);
    }
    fn finishing(&self) -> bool {
        self.command.load(Ordering::Acquire) != RUN
    }
    fn active(&self) {
        lock(&self.progress).started = true;
    }
    fn audio(&self, samples: u64, rate: u32, peak: i32, waveform: Vec<i32>) {
        let mut p = lock(&self.progress);
        p.duration = samples.saturating_mul(1000) / u64::from(rate);
        p.peak = peak;
        p.waveform = waveform;
    }
    fn movie(&self, duration: u64, peak: i32, waveform: Vec<i32>) {
        let mut p = lock(&self.progress);
        p.duration = p.duration.max(duration);
        p.peak = peak;
        p.waveform = waveform;
    }
    fn image(&self, width: u32, height: u32, rgba: Vec<u8>) -> Result<()> {
        let serial = FRAME_SERIAL
            .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| {
                n.checked_add(1).filter(|n| *n <= i64::MAX as u64)
            })
            .map_err(|_| "Camera frame identifiers exhausted")?;
        *lock(&self.frame) = Some(Frame {
            width,
            height,
            serial,
            rgba,
        });
        Ok(())
    }
}
struct Session {
    kind: u32,
    shared: Arc<Shared>,
    worker: Mutex<Option<JoinHandle<()>>>,
}
impl Session {
    fn wait(&self) {
        let worker = lock(&self.worker).take();
        if let Some(worker) = worker {
            let _ = worker.join();
        } else {
            let mut p = lock(&self.shared.progress);
            while !p.done {
                p = self
                    .shared
                    .complete
                    .wait(p)
                    .unwrap_or_else(std::sync::PoisonError::into_inner);
            }
        }
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn nk_capture_abi_version() -> u32 {
    1
}

/// kind: 0 preview, 1 microphone/AAC, 2 video. Paths are UTF-8 and are never overwritten.
/// # Safety
/// `path` identifies `length` readable bytes; null is allowed only with length zero.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_capture_open(
    kind: u32,
    path: *const u8,
    length: usize,
    rear: u32,
    rotation: u32,
) -> u64 {
    let mut result = 0;
    let status = guarded(|| {
        if kind > 2
            || !matches!(rotation, 0 | 90 | 180 | 270)
            || length > 32768
            || (length != 0 && path.is_null())
        {
            return Err("Invalid capture request".into());
        }
        let bytes = if length == 0 {
            &[][..]
        } else {
            unsafe { std::slice::from_raw_parts(path, length) }
        };
        if kind != 0 && (bytes.is_empty() || bytes.contains(&0)) {
            return Err("Invalid recording output path".into());
        }
        let path =
            PathBuf::from(std::str::from_utf8(bytes).map_err(|_| "Recording path is not UTF-8")?);
        let mut registry = lock(sessions());
        if registry.len() >= 8 {
            return Err("Too many active capture sessions".into());
        }
        let id = NEXT
            .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| {
                n.checked_add(1).filter(|n| *n <= i64::MAX as u64)
            })
            .map_err(|_| "Capture identifiers exhausted")?;
        let shared = Arc::new(Shared::new(rotation));
        let work = shared.clone();
        let worker = std::thread::Builder::new()
            .name("nativekit-capture".into())
            .spawn(move || {
                let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    #[cfg(target_os = "android")]
                    {
                        if kind == 0 {
                            android::preview(work.clone(), rear != 0)
                        } else if kind == 1 {
                            android::record_audio(work.clone(), &path)
                        } else {
                            android::record_video(work.clone(), &path, rear != 0)
                        }
                    }
                    #[cfg(any(target_os = "linux", target_os = "windows"))]
                    {
                        desktop::run(work.clone(), kind, &path, rear != 0)
                    }
                    #[cfg(not(any(
                        target_os = "android",
                        target_os = "linux",
                        target_os = "windows"
                    )))]
                    {
                        let _ = (kind, path, rear);
                        Err::<(), String>("No capture device driver on this platform".into())
                    }
                }));
                let mut p = lock(&work.progress);
                p.done = true;
                p.peak = 0;
                match result {
                    Ok(Ok(())) => p.success = !work.cancelled(),
                    Ok(Err(e)) => {
                        if !work.cancelled() {
                            p.error = e;
                        }
                    }
                    Err(_) => p.error = "Capture worker failed".into(),
                }
                work.complete.notify_all();
            })
            .map_err(|e| format!("Start capture worker: {e}"))?;
        registry.insert(
            id,
            Arc::new(Session {
                kind,
                shared,
                worker: Mutex::new(Some(worker)),
            }),
        );
        result = id;
        Ok(0)
    });
    if status == 0 { result } else { 0 }
}

/// Writes duration_ms, peak (0..255), and phase (0 opening, 1 active, 2 paused, 3 finished, 4 failed, 5 cancelled).
/// # Safety
/// `out` identifies at least three writable i64 values.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_capture_poll(id: u64, out: *mut i64) -> i32 {
    guarded(|| {
        if out.is_null() {
            return Err("Missing capture progress buffer".into());
        }
        let session = session(id)?;
        let p = lock(&session.shared.progress);
        let phase = if p.done {
            if !p.error.is_empty() {
                4
            } else if p.success {
                3
            } else {
                5
            }
        } else if !p.started {
            0
        } else if session.shared.paused.load(Ordering::Acquire) {
            2
        } else {
            1
        };
        unsafe {
            out.write(p.duration as i64);
            out.add(1).write(i64::from(p.peak));
            out.add(2).write(phase);
        }
        Ok(0)
    })
}

/// # Safety
/// `out` identifies four writable u64 values: width, height, byte count, serial.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_capture_frame_info(id: u64, out: *mut u64) -> i32 {
    guarded(|| {
        if out.is_null() {
            return Err("Missing camera frame description".into());
        }
        let session = session(id)?;
        let frame = lock(&session.shared.frame);
        let Some(frame) = frame.as_ref() else {
            return Ok(0);
        };
        unsafe {
            out.write(frame.width.into());
            out.add(1).write(frame.height.into());
            out.add(2).write(frame.rgba.len() as u64);
            out.add(3).write(frame.serial);
        }
        Ok(1)
    })
}

/// Returns 0 if a newer frame replaced the requested serial, 1 after copying, -1 on invalid input.
/// # Safety
/// `out` identifies `capacity` writable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_capture_frame_copy(
    id: u64,
    serial: u64,
    out: *mut u8,
    capacity: usize,
) -> i32 {
    guarded(|| {
        let session = session(id)?;
        let frame = lock(&session.shared.frame);
        let Some(frame) = frame.as_ref().filter(|f| f.serial == serial) else {
            return Ok(0);
        };
        if out.is_null() || capacity < frame.rgba.len() {
            return Err("Camera frame buffer is too small".into());
        }
        unsafe {
            std::ptr::copy_nonoverlapping(frame.rgba.as_ptr(), out, frame.rgba.len());
        }
        Ok(1)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_capture_pause(id: u64, paused: u32) -> i32 {
    guarded(|| {
        let session = session(id)?;
        if session.kind == 0 || lock(&session.shared.progress).done || session.shared.finishing() {
            return Err("This recording cannot be paused".into());
        }
        session.shared.paused.store(paused != 0, Ordering::Release);
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_capture_rotation(id: u64, rotation: u32) -> i32 {
    guarded(|| {
        if !matches!(rotation, 0 | 90 | 180 | 270) {
            return Err("Invalid camera rotation".into());
        }
        session(id)?
            .shared
            .rotation
            .store(rotation.into(), Ordering::Release);
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_capture_cancel(id: u64) {
    let _ = guarded(|| {
        session(id)?.shared.cancel();
        Ok(0)
    });
}

pub type ClipResult = unsafe extern "C" fn(*mut c_void, u64, *const i32, usize) -> i32;
/// Waits for encoder drain and container finalization. Invoke on a worker dispatcher.
/// # Safety
/// `callback` synchronously copies the borrowed waveform; it must not unwind or retain its pointer.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_capture_finish(
    id: u64,
    callback: Option<ClipResult>,
    context: *mut c_void,
) -> i32 {
    guarded(|| {
        let callback = callback.ok_or("Missing recording result callback")?;
        let session = session(id)?;
        if session.kind == 0 {
            return Err("A preview is not a recording".into());
        }
        let _ = session.shared.command.compare_exchange(
            RUN,
            FINISH,
            Ordering::AcqRel,
            Ordering::Acquire,
        );
        session.wait();
        let (duration, waveform) = {
            let p = lock(&session.shared.progress);
            if !p.success {
                return Err(if p.error.is_empty() {
                    "Recording was cancelled".into()
                } else {
                    p.error.clone()
                });
            }
            (p.duration, p.waveform.clone())
        };
        if unsafe { callback(context, duration, waveform.as_ptr(), waveform.len()) } != 0 {
            return Err("Recording result was rejected".into());
        }
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_capture_close(id: u64) {
    let _ = guarded(|| {
        let session = { lock(sessions()).remove(&id) };
        if let Some(session) = session {
            session.shared.cancel();
            session.wait();
        }
        Ok(0)
    });
}

/// id=0 reads the calling thread's last ABI error. Otherwise reads a worker's device error.
/// # Safety
/// `out` identifies `capacity` writable bytes; the result excludes a terminating zero.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_capture_error(id: u64, out: *mut u8, capacity: usize) -> i32 {
    guarded(|| {
        let text = if id == 0 {
            ERROR.with(|e| e.borrow().clone())
        } else {
            lock(&session(id)?.shared.progress).error.clone()
        };
        if text.len() > capacity || (!text.is_empty() && out.is_null()) {
            return Err("Capture error buffer is too small".into());
        }
        if !text.is_empty() {
            unsafe {
                std::ptr::copy_nonoverlapping(text.as_ptr(), out, text.len());
            }
        }
        Ok(text.len() as i32)
    })
}

pub type ImageResult = unsafe extern "C" fn(*mut c_void, *const u8, usize) -> i32;
/// # Safety
/// `rgba` identifies `length` bytes. `callback` copies its borrowed result synchronously without unwinding.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_capture_jpeg(
    width: u32,
    height: u32,
    rgba: *const u8,
    length: usize,
    callback: Option<ImageResult>,
    context: *mut c_void,
) -> i32 {
    guarded(|| {
        let expected = pixels::rgba_size(width as usize, height as usize)?;
        if rgba.is_null() || length != expected {
            return Err("Invalid JPEG input pixels".into());
        }
        let callback = callback.ok_or("Missing JPEG result callback")?;
        let rgba = unsafe { std::slice::from_raw_parts(rgba, length) };
        let mut encoded = Vec::new();
        jpeg_encoder::Encoder::new(&mut encoded, 90)
            .encode(
                rgba,
                width as u16,
                height as u16,
                jpeg_encoder::ColorType::Rgba,
            )
            .map_err(|e| format!("Encode camera image: {e}"))?;
        if unsafe { callback(context, encoded.as_ptr(), encoded.len()) } != 0 {
            return Err("JPEG result was rejected".into());
        }
        Ok(0)
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    unsafe extern "C" fn image(context: *mut c_void, data: *const u8, len: usize) -> i32 {
        let out = unsafe { &mut *context.cast::<Vec<u8>>() };
        out.extend_from_slice(unsafe { std::slice::from_raw_parts(data, len) });
        0
    }
    #[test]
    fn jpeg_roundtrip_has_correct_channels_dimensions_and_keeps_source_pixels() {
        let rgba = [240, 20, 10, 255].repeat(16);
        let before = rgba.clone();
        let mut encoded = Vec::new();
        assert_eq!(
            unsafe {
                nk_capture_jpeg(
                    4,
                    4,
                    rgba.as_ptr(),
                    rgba.len(),
                    Some(image),
                    (&mut encoded as *mut Vec<u8>).cast(),
                )
            },
            0
        );
        let mut decoder = jpeg_decoder::Decoder::new(encoded.as_slice());
        let pixels = decoder.decode().unwrap();
        assert_eq!(
            (
                decoder.info().unwrap().width,
                decoder.info().unwrap().height
            ),
            (4, 4)
        );
        for rgb in pixels.chunks_exact(3) {
            for (a, b) in rgb.iter().zip([240i32, 20, 10]) {
                assert!((i32::from(*a) - b).abs() < 10);
            }
        }
        assert_eq!(rgba, before);
        assert_eq!(
            unsafe {
                nk_capture_jpeg(
                    4,
                    4,
                    std::ptr::null(),
                    64,
                    Some(image),
                    std::ptr::null_mut(),
                )
            },
            -1
        );
    }
    #[test]
    fn stale_handles_and_invalid_input_cannot_reach_a_device_or_write_memory() {
        assert_eq!(unsafe { nk_capture_open(77, std::ptr::null(), 0, 1, 0) }, 0);
        assert_eq!(
            unsafe { nk_capture_poll(u64::MAX, std::ptr::null_mut()) },
            -1
        );
        assert_eq!(nk_capture_pause(u64::MAX, 1), -1);
        nk_capture_close(u64::MAX);
    }
}

/// Additive desktop probe: ABI version, flags, camera count, microphone count, four reserved words.
/// Flags: photo=1, AAC/M4A=2, H264/AAC MP4=4, audio pause=8, video pause=16, flip=32.
/// # Safety
/// out identifies eight writable u64 words. This probe may instantiate encoders; run on a worker.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_capture_capabilities(out: *mut u64) -> i32 {
    guarded(|| {
        if out.is_null() {
            return Err("Missing capture capability buffer".into());
        }
        #[cfg(any(target_os = "linux", target_os = "windows"))]
        let values = desktop::capabilities()?.0;
        #[cfg(not(any(target_os = "linux", target_os = "windows")))]
        let values = [1u64, 0, 0, 0, 0, 0, 0, 0];
        unsafe {
            std::ptr::copy_nonoverlapping(values.as_ptr(), out, 8);
        }
        Ok(0)
    })
}
/// Exact device/encoder probe manifest. Null out with capacity=0 queries its UTF-8 byte length.
/// # Safety
/// Non-null out identifies capacity writable bytes; caller copies synchronously.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_capture_probe_json(out: *mut u8, capacity: usize) -> i32 {
    guarded(|| {
        #[cfg(any(target_os = "linux", target_os = "windows"))]
        let manifest = desktop::capabilities()?.1;
        #[cfg(not(any(target_os = "linux", target_os = "windows")))]
        let manifest = "{\"abi\":1,\"backend\":\"sdk-platform-permission-owner\"}".to_owned();
        if manifest.len() > 1024 * 1024 {
            return Err("Capture probe manifest exceeds its budget".into());
        }
        if out.is_null() && capacity == 0 {
            return Ok(manifest.len() as i32);
        }
        if out.is_null() || capacity < manifest.len() {
            return Err("Capture probe manifest buffer is too small".into());
        }
        unsafe {
            std::ptr::copy_nonoverlapping(manifest.as_ptr(), out, manifest.len());
        }
        Ok(manifest.len() as i32)
    })
}
