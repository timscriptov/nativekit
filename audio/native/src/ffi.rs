//! Byte metadata and copied interleaved Float32 frames; no Rust objects cross the ABI.
use crate::engine::{
    self, AudioError, Config, ErrorKind, Runtime, Stream, StreamRequest, WakeCallback,
};
use std::{
    cell::RefCell,
    collections::HashMap,
    ffi::c_void,
    panic::{AssertUnwindSafe, catch_unwind},
    ptr,
    sync::{Arc, Mutex, OnceLock},
};

type Result<T> = std::result::Result<T, AudioError>;
struct Child {
    runtime: u64,
    stream: Arc<Stream>,
}
struct Tables {
    next: u64,
    runtimes: HashMap<u64, Arc<Runtime>>,
    streams: HashMap<u64, Child>,
}
static TABLES: OnceLock<Mutex<Tables>> = OnceLock::new();
thread_local! { static ERROR: RefCell<Vec<u8>> = const { RefCell::new(Vec::new()) }; }
fn tables() -> std::sync::MutexGuard<'static, Tables> {
    engine::lock(TABLES.get_or_init(|| {
        Mutex::new(Tables {
            next: 1,
            runtimes: HashMap::new(),
            streams: HashMap::new(),
        })
    }))
}
fn id(table: &mut Tables) -> Result<u64> {
    if table.next >= i64::MAX as u64 {
        return Err(AudioError::new(
            ErrorKind::Limit,
            "Audio handle space exhausted",
        ));
    }
    let id = table.next;
    table.next += 1;
    Ok(id)
}
fn runtime(id: u64) -> Result<Arc<Runtime>> {
    tables()
        .runtimes
        .get(&id)
        .cloned()
        .ok_or_else(AudioError::closed)
}
fn stream(id: u64) -> Result<Arc<Stream>> {
    tables()
        .streams
        .get(&id)
        .map(|child| child.stream.clone())
        .ok_or_else(AudioError::closed)
}
fn fail(mut error: AudioError) -> i64 {
    if error.message.len() > 16 * 1024 {
        let mut end = 16 * 1024;
        while !error.message.is_char_boundary(end) {
            end -= 1;
        }
        error.message.truncate(end);
    }
    let bytes = serde_json::to_vec(&error).unwrap_or_else(|_| {
        br#"{"kind":"internal","message":"Cannot encode audio error"}"#.to_vec()
    });
    ERROR.with(|e| *e.borrow_mut() = bytes);
    -2
}
fn boundary(operation: impl FnOnce() -> Result<i64>) -> i64 {
    ERROR.with(|e| e.borrow_mut().clear());
    match catch_unwind(AssertUnwindSafe(operation)) {
        Ok(Ok(value)) => value,
        Ok(Err(error)) => fail(error),
        Err(_) => fail(AudioError::new(
            ErrorKind::Internal,
            "Audio ABI operation panicked",
        )),
    }
}
unsafe fn input<'a>(source: *const u8, length: u64) -> Result<&'a [u8]> {
    if length > 16 * 1024 || length == 0 || source.is_null() {
        return Err(AudioError::invalid("Invalid audio request buffer"));
    }
    Ok(unsafe { std::slice::from_raw_parts(source, length as usize) })
}
unsafe fn copy(bytes: &[u8], destination: *mut u8, capacity: u64) -> Result<i64> {
    if capacity < bytes.len() as u64 {
        return Ok(bytes.len() as i64);
    }
    if !bytes.is_empty() {
        if destination.is_null() {
            return Err(AudioError::invalid("Null audio metadata buffer"));
        }
        unsafe {
            ptr::copy_nonoverlapping(bytes.as_ptr(), destination, bytes.len());
        }
    }
    Ok(bytes.len() as i64)
}

#[unsafe(no_mangle)]
pub extern "C" fn nk_audio_abi_version() -> u32 {
    1
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_audio_error_copy_json(destination: *mut u8, capacity: u64) -> i64 {
    ERROR
        .with(|e| unsafe { copy(&e.borrow(), destination, capacity) })
        .unwrap_or(-2)
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_audio_runtime_create(json: *const u8, length: u64) -> i64 {
    boundary(|| {
        let config: Config = serde_json::from_slice(unsafe { input(json, length)? })
            .map_err(|_| AudioError::invalid("Invalid audio runtime configuration"))?;
        let mut table = tables();
        if table.runtimes.len() >= 16 {
            return Err(AudioError::new(ErrorKind::Limit, "Too many audio runtimes"));
        }
        let id = id(&mut table)?;
        let runtime = Runtime::open(config)?;
        table.runtimes.insert(id, Arc::new(runtime));
        Ok(id as i64)
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_audio_runtime_set_waker(
    id: u64,
    callback: Option<WakeCallback>,
    data: *mut c_void,
) -> i64 {
    boundary(|| {
        unsafe {
            runtime(id)?.set_waker(callback, data);
        }
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_audio_runtime_state(id: u64) -> i64 {
    boundary(|| Ok(runtime(id)?.state() as i64))
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_audio_runtime_now_ns(id: u64) -> i64 {
    boundary(|| Ok(runtime(id)?.now_ns().min(i64::MAX as u64) as i64))
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_audio_runtime_error_copy_json(
    id: u64,
    destination: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| match runtime(id)?.error() {
        None => Ok(0),
        Some(error) => unsafe {
            copy(
                &serde_json::to_vec(&error)
                    .map_err(|_| AudioError::invalid("Cannot encode audio failure"))?,
                destination,
                capacity,
            )
        },
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_audio_devices_copy_json(
    id: u64,
    destination: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| match runtime(id)?.devices_json()? {
        None => Ok(0),
        Some(bytes) => unsafe { copy(&bytes, destination, capacity) },
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_audio_devices_refresh(id: u64) -> i64 {
    boundary(|| {
        runtime(id)?.refresh()?;
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_audio_runtime_close(id: u64) -> i64 {
    boundary(|| Ok(if runtime(id)?.finish_close() { 0 } else { -1 }))
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_audio_runtime_release(id: u64) -> i64 {
    boundary(|| {
        let mut table = tables();
        let Some(runtime) = table.runtimes.get(&id) else {
            return Ok(0);
        };
        if table.streams.values().any(|child| child.runtime == id) {
            return Ok(-1);
        }
        if !runtime.finish_close() {
            return Ok(-1);
        }
        table.runtimes.remove(&id);
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_audio_stream_open(owner: u64, json: *const u8, length: u64) -> i64 {
    boundary(|| {
        let request: StreamRequest = serde_json::from_slice(unsafe { input(json, length)? })
            .map_err(|_| AudioError::invalid("Invalid audio stream request"))?;
        let mut table = tables();
        if table.streams.len() >= 256 {
            return Err(AudioError::new(
                ErrorKind::Limit,
                "Too many audio stream handles",
            ));
        }
        let runtime = table
            .runtimes
            .get(&owner)
            .cloned()
            .ok_or_else(AudioError::closed)?;
        let id = id(&mut table)?;
        let stream = runtime.start(id, request)?;
        table.streams.insert(
            id,
            Child {
                runtime: owner,
                stream,
            },
        );
        Ok(id as i64)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_audio_stream_state(id: u64) -> i64 {
    boundary(|| Ok(stream(id)?.state() as i64))
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_audio_stream_head_copy_json(
    id: u64,
    destination: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| match stream(id)?.head()? {
        None => Ok(0),
        Some(bytes) => unsafe { copy(&bytes, destination, capacity) },
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_audio_stream_stats_copy_json(
    id: u64,
    destination: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| unsafe { copy(&stream(id)?.stats_json()?, destination, capacity) })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_audio_stream_close(id: u64) -> i64 {
    boundary(|| {
        stream(id)?.close();
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_audio_stream_finished(id: u64) -> i64 {
    boundary(|| Ok(i64::from(stream(id)?.finished())))
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_audio_stream_release(id: u64) -> i64 {
    boundary(|| {
        let mut table = tables();
        let Some(child) = table.streams.get(&id) else {
            return Ok(0);
        };
        if !child.stream.finished() {
            return Ok(-1);
        }
        table.streams.remove(&id);
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_audio_output_write(id: u64, samples: *const f32, frames: u64) -> i64 {
    boundary(|| {
        if frames > 16384 || frames != 0 && samples.is_null() {
            return Err(AudioError::invalid("Invalid PCM output buffer"));
        }
        let stream = stream(id)?;
        let channels = stream.channels();
        if channels == 0 {
            stream.head()?;
            return if stream.finished() {
                Err(AudioError::closed())
            } else {
                Ok(0)
            };
        }
        let data = if frames == 0 {
            &[]
        } else {
            unsafe { std::slice::from_raw_parts(samples, frames as usize * channels) }
        };
        Ok(stream.write(data)? as i64)
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_audio_input_read(
    id: u64,
    samples: *mut f32,
    frames: u64,
    position: *mut u64,
    timestamp_ns: *mut u64,
    skipped: *mut u64,
) -> i64 {
    boundary(|| {
        if frames > 16384
            || frames != 0 && samples.is_null()
            || position.is_null()
            || timestamp_ns.is_null()
            || skipped.is_null()
        {
            return Err(AudioError::invalid("Invalid PCM input buffer"));
        }
        unsafe {
            *position = 0;
            *timestamp_ns = 0;
            *skipped = 0;
        }
        let stream = stream(id)?;
        let channels = stream.channels();
        if channels == 0 {
            stream.head()?;
            return if stream.finished() {
                Err(AudioError::closed())
            } else {
                Ok(0)
            };
        }
        let data = if frames == 0 {
            &mut []
        } else {
            unsafe { std::slice::from_raw_parts_mut(samples, frames as usize * channels) }
        };
        let info = stream.read(data)?;
        unsafe {
            *position = info.position;
            *timestamp_ns = info.timestamp_ns;
            *skipped = info.skipped;
        }
        Ok(info.frames as i64)
    })
}

/// SDK integration point. Global references remain valid until all audio runtimes have joined.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_audio_android_initialize(vm: *mut c_void, context: *mut c_void) -> i64 {
    boundary(|| {
        #[cfg(target_os = "android")]
        {
            unsafe {
                engine::initialize_android(vm, context)?;
            }
            Ok(0)
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = (vm, context);
            Err(AudioError::new(
                ErrorKind::Unsupported,
                "Android audio initialization is unavailable on this target",
            ))
        }
    })
}
