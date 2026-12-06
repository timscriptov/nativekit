use crate::{DecodedCode, ErrorCorrection, QrCode, QrDecoder};
use std::{
    cell::RefCell,
    collections::HashMap,
    ffi::{CString, c_char},
    panic::{AssertUnwindSafe, catch_unwind},
    ptr, slice,
    sync::{Arc, Mutex, OnceLock},
};

pub const QR_OK: i32 = 0;
pub const QR_ERROR: i32 = -1;
pub const QR_INVALID_HANDLE: i32 = -2;
pub const QR_BUFFER_SMALL: i32 = -5;
pub const QR_INVALID_ARGUMENT: i32 = -6;

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub struct NkQrCodeInfo {
    pub size: u32,
    pub cells: u32,
}
#[repr(C)]
#[derive(Clone, Copy, Default)]
pub struct NkQrResultInfo {
    pub bytes: u32,
    pub reserved: u32,
    pub corners: [i32; 8],
}

#[derive(Default)]
struct DecoderState {
    decoder: QrDecoder,
    results: Vec<DecodedCode>,
    failed: bool,
    closed: bool,
}
struct Context {
    state: Mutex<DecoderState>,
}
struct Registry {
    next: u64,
    contexts: HashMap<u64, Arc<Context>>,
}
impl Default for Registry {
    fn default() -> Self {
        Self {
            next: 1,
            contexts: HashMap::new(),
        }
    }
}
static REGISTRY: OnceLock<Mutex<Registry>> = OnceLock::new();
thread_local! { static LAST_ERROR: RefCell<CString> = RefCell::new(CString::default()); }
struct Failure(i32, String);
type Result<T> = std::result::Result<T, Failure>;
fn argument(message: impl std::fmt::Display) -> Failure {
    Failure(QR_INVALID_ARGUMENT, message.to_string())
}
fn last(message: &str) {
    LAST_ERROR.with(|value| {
        *value.borrow_mut() = CString::new(message.replace('\0', " ")).unwrap_or_default()
    });
}
fn boundary(operation: impl FnOnce() -> Result<()>) -> i32 {
    last("");
    match catch_unwind(AssertUnwindSafe(operation)) {
        Ok(Ok(())) => QR_OK,
        Ok(Err(Failure(code, message))) => {
            last(&message);
            code
        }
        Err(_) => {
            last("QR operation panicked");
            QR_ERROR
        }
    }
}
fn find(registry: &Registry, id: u64) -> Result<&Arc<Context>> {
    registry
        .contexts
        .get(&id)
        .ok_or_else(|| Failure(QR_INVALID_HANDLE, "QR decoder is unavailable".into()))
}
fn context(id: u64, operation: impl FnOnce(&mut DecoderState) -> Result<()>) -> i32 {
    boundary(|| {
        // Hold the registry only while looking up an owner. Independent worker decoders
        // do not serialize CPU recognition under a process-wide lock.
        let context = {
            let registry = REGISTRY
                .get_or_init(Default::default)
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            Arc::clone(find(&registry, id)?)
        };
        let mut state = context.state.lock().unwrap_or_else(|e| e.into_inner());
        if state.closed {
            return Err(Failure(QR_INVALID_HANDLE, "QR decoder is closed".into()));
        }
        if state.failed {
            return Err(Failure(QR_ERROR, "QR decoder failed; recreate it".into()));
        }
        match catch_unwind(AssertUnwindSafe(|| operation(&mut state))) {
            Ok(result) => result,
            Err(_) => {
                state.results.clear();
                state.failed = true;
                Err(Failure(
                    QR_ERROR,
                    "QR operation panicked; recreate the decoder".into(),
                ))
            }
        }
    })
}
fn output<T>(address: *mut T) -> Result<()> {
    if address.is_null() || (address as usize) % align_of::<T>() != 0 {
        Err(argument("Invalid QR output buffer"))
    } else {
        Ok(())
    }
}
unsafe fn bytes<'a>(address: *const u8, length: usize) -> Result<&'a [u8]> {
    if length == 0 {
        return Ok(&[]);
    }
    if address.is_null() || length > isize::MAX as usize {
        return Err(argument("Invalid QR input buffer"));
    }
    // SAFETY: the C caller keeps this initialized allocation readable throughout the call.
    Ok(unsafe { slice::from_raw_parts(address, length) })
}
unsafe fn copy(values: &[u8], address: *mut u8, capacity: usize) -> Result<()> {
    if address.is_null() && capacity == 0 {
        return Ok(());
    }
    output(address)?;
    if capacity < values.len() {
        return Err(Failure(
            QR_BUFFER_SMALL,
            "QR output buffer is too small".into(),
        ));
    }
    // SAFETY: caller storage is disjoint from Rust-owned storage and covers values.len().
    unsafe { ptr::copy_nonoverlapping(values.as_ptr(), address, values.len()) };
    Ok(())
}

#[unsafe(no_mangle)]
pub extern "C" fn nk_qr_abi_version() -> u32 {
    1
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_qr_last_error() -> *const c_char {
    LAST_ERROR.with(|value| value.borrow().as_ptr())
}

/// # Safety
/// Input/output allocations are readable/writable for their declared lengths and disjoint.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_qr_encode(
    data: *const u8,
    length: usize,
    mode: u32,
    correction: u32,
    out: *mut NkQrCodeInfo,
    modules: *mut u8,
    capacity: usize,
) -> i32 {
    boundary(|| {
        output(out)?;
        unsafe { out.write(NkQrCodeInfo::default()) };
        let correction = match correction {
            0 => ErrorCorrection::Low,
            1 => ErrorCorrection::Medium,
            2 => ErrorCorrection::Quartile,
            3 => ErrorCorrection::High,
            _ => return Err(argument("Unknown QR error correction level")),
        };
        let maximum = match mode {
            0 => 7089,
            1 => 2953,
            _ => return Err(argument("Unknown QR encoding mode")),
        };
        if length > maximum {
            return Err(argument("QR payload exceeds its byte limit"));
        }
        let data = unsafe { bytes(data, length)? };
        let code = match mode {
            0 => QrCode::text(std::str::from_utf8(data).map_err(argument)?, correction),
            _ => QrCode::binary(data, correction),
        }
        .map_err(|e| argument(format!("QR encoding failed: {e:?}")))?;
        unsafe {
            out.write(NkQrCodeInfo {
                size: code.size() as u32,
                cells: code.modules().len() as u32,
            })
        };
        unsafe { copy(code.modules(), modules, capacity) }
    })
}

/// # Safety
/// out references writable uint64_t storage for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_qr_decoder_create(out: *mut u64) -> i32 {
    boundary(|| {
        output(out)?;
        unsafe { out.write(0) };
        let mut registry = REGISTRY
            .get_or_init(Default::default)
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let id = registry.next;
        registry.next = id
            .checked_add(1)
            .ok_or_else(|| Failure(QR_ERROR, "QR handle space exhausted".into()))?;
        registry.contexts.insert(
            id,
            Arc::new(Context {
                state: Mutex::default(),
            }),
        );
        unsafe { out.write(id) };
        Ok(())
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_qr_decoder_destroy(id: u64) -> i32 {
    boundary(|| {
        let context = {
            let mut registry = REGISTRY
                .get_or_init(Default::default)
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            let context = Arc::clone(find(&registry, id)?);
            registry.contexts.remove(&id);
            context
        };
        // Wait for an in-flight call, then reject calls that looked up the old ID
        // before removal but have not yet acquired this decoder's lock.
        let mut state = context.state.lock().unwrap_or_else(|e| e.into_inner());
        state.closed = true;
        state.results.clear();
        state.decoder = QrDecoder::default();
        Ok(())
    })
}

/// # Safety
/// Pixel bytes and output count remain readable/writable, initialized and disjoint for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_qr_decode(
    id: u64,
    width: u32,
    height: u32,
    stride: usize,
    channels: u32,
    pixels: *const u8,
    length: usize,
    count: *mut u32,
) -> i32 {
    context(id, |state| {
        // Even a rejected input invalidates the previous image's results.
        state.results.clear();
        output(count)?;
        unsafe { count.write(0) };
        if channels != 1 && channels != 4 {
            return Err(argument("QR pixels must be luma8 or straight RGBA8"));
        }
        crate::input(
            width as usize,
            height as usize,
            stride,
            length,
            channels as usize,
        )
        .map_err(|e| argument(format!("Invalid QR image: {e:?}")))?;
        let pixels = unsafe { bytes(pixels, length)? };
        state.results = if channels == 1 {
            state
                .decoder
                .luma(width as usize, height as usize, stride, pixels)
        } else {
            state
                .decoder
                .rgba(width as usize, height as usize, stride, pixels)
        }
        .map_err(|e| argument(format!("QR recognition failed: {e:?}")))?;
        unsafe { count.write(state.results.len() as u32) };
        Ok(())
    })
}

/// # Safety
/// out references writable NkQrResultInfo storage for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_qr_result_info(id: u64, index: u32, out: *mut NkQrResultInfo) -> i32 {
    context(id, |state| {
        output(out)?;
        unsafe { out.write(NkQrResultInfo::default()) };
        let result = state
            .results
            .get(index as usize)
            .ok_or_else(|| argument("QR result index is out of bounds"))?;
        let mut corners = [0; 8];
        for (i, (x, y)) in result.corners.iter().enumerate() {
            corners[i * 2] = *x;
            corners[i * 2 + 1] = *y;
        }
        unsafe {
            out.write(NkQrResultInfo {
                bytes: result.payload.len() as u32,
                reserved: 0,
                corners,
            })
        };
        Ok(())
    })
}
/// # Safety
/// out references capacity writable bytes, disjoint from library-owned storage.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_qr_result_copy(
    id: u64,
    index: u32,
    out: *mut u8,
    capacity: usize,
) -> i32 {
    context(id, |state| {
        let result = state
            .results
            .get(index as usize)
            .ok_or_else(|| argument("QR result index is out of bounds"))?;
        unsafe { copy(&result.payload, out, capacity) }
    })
}
