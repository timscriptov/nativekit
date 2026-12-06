//! Thread-owned native contexts with a small C ABI. No Rust allocation crosses the boundary.
use crate::{
    Draw, Quad, Renderer,
    native_surface::{FrameStatus, NativeSurface, SurfaceDescriptor},
};
use std::{
    cell::RefCell,
    collections::HashMap,
    ffi::{CString, c_char},
    panic::{AssertUnwindSafe, catch_unwind},
    ptr, slice,
    sync::{
        Arc, Mutex, OnceLock,
        atomic::{AtomicU64, Ordering},
    },
    thread::ThreadId,
};

pub const OK: i32 = 0;
pub const RETRY: i32 = 1;
pub const SUSPENDED: i32 = 2;
pub const ERROR: i32 = -1;
pub const INVALID_HANDLE: i32 = -2;
pub const WRONG_THREAD: i32 = -3;
pub const DEVICE_LOST: i32 = -4;
pub const BUFFER_SMALL: i32 = -5;
pub const INVALID_ARGUMENT: i32 = -6;

#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct Command {
    pub quad: Quad,
    pub image: u64,
    pub clip: [f32; 4],
    pub has_clip: u32,
    pub reserved: u32,
}

#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct Capabilities {
    pub backend: u32,
    pub hardware: u32,
    pub max_texture_size: u32,
    pub name_bytes: u32,
}

struct Context {
    surface: NativeSurface,
    renderer: Renderer,
    owner: ThreadId,
    failure: Arc<Mutex<Option<String>>>,
}
struct Failure(i32, String);
type NativeResult<T> = Result<T, Failure>;
fn error(message: impl std::fmt::Display) -> Failure {
    Failure(ERROR, message.to_string())
}
fn argument(message: impl Into<String>) -> Failure {
    Failure(INVALID_ARGUMENT, message.into())
}
static CONTEXTS: OnceLock<Mutex<HashMap<u64, Context>>> = OnceLock::new();
static NEXT: AtomicU64 = AtomicU64::new(1);
thread_local! { static LAST_ERROR: RefCell<CString> = RefCell::new(CString::default()); }
fn set_error(message: &str) {
    LAST_ERROR.with(|cell| {
        *cell.borrow_mut() = CString::new(message.replace('\0', " ")).unwrap_or_default()
    });
}
fn boundary(operation: impl FnOnce() -> NativeResult<i32>) -> i32 {
    set_error("");
    match catch_unwind(AssertUnwindSafe(operation)) {
        Ok(Ok(status)) => status,
        Ok(Err(Failure(code, message))) => {
            set_error(&message);
            code
        }
        Err(_) => {
            set_error("Renderer operation panicked");
            ERROR
        }
    }
}
fn access(
    handle: u64,
    healthy: bool,
    operation: impl FnOnce(&mut Context) -> NativeResult<i32>,
) -> i32 {
    boundary(|| {
        let mut registry = CONTEXTS
            .get_or_init(Default::default)
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let context = registry
            .get_mut(&handle)
            .ok_or_else(|| Failure(INVALID_HANDLE, "Renderer handle is unavailable".into()))?;
        if context.owner != std::thread::current().id() {
            return Err(Failure(
                WRONG_THREAD,
                "Renderer belongs to another thread".into(),
            ));
        }
        if healthy {
            check_health(context)?;
        }
        let status = match catch_unwind(AssertUnwindSafe(|| operation(context))) {
            Ok(result) => result?,
            Err(_) => {
                *context.failure.lock().unwrap_or_else(|e| e.into_inner()) =
                    Some("Renderer operation panicked; recreate the context".into());
                return Err(Failure(
                    DEVICE_LOST,
                    "Renderer operation panicked; recreate the context".into(),
                ));
            }
        };
        if healthy {
            check_health(context)?;
        }
        Ok(status)
    })
}
fn check_health(context: &Context) -> NativeResult<()> {
    if let Some(message) = context
        .failure
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
    {
        return Err(Failure(DEVICE_LOST, message.clone()));
    }
    Ok(())
}
unsafe fn input<'a, T>(pointer: *const T, count: usize) -> NativeResult<&'a [T]> {
    if count == 0 {
        return Ok(&[]);
    }
    if pointer.is_null()
        || (pointer as usize) % align_of::<T>() != 0
        || count
            .checked_mul(size_of::<T>())
            .is_none_or(|n| n > isize::MAX as usize)
    {
        return Err(argument("Invalid input buffer"));
    }
    // SAFETY: the ABI caller supplies an initialized, readable, correctly sized allocation.
    Ok(unsafe { slice::from_raw_parts(pointer, count) })
}
fn output<T>(pointer: *mut T) -> NativeResult<()> {
    if pointer.is_null() || (pointer as usize) % align_of::<T>() != 0 {
        return Err(argument("Invalid output buffer"));
    }
    Ok(())
}

#[unsafe(no_mangle)]
pub extern "C" fn nk_renderer_abi_version() -> u32 {
    1
}

/// The returned UTF-8 string remains valid until the next API call on this thread.
#[unsafe(no_mangle)]
pub extern "C" fn nk_renderer_last_error() -> *const c_char {
    LAST_ERROR.with(|cell| cell.borrow().as_ptr())
}

/// # Safety
/// Output and descriptor pointers must be valid; described native objects obey the header's lifetime contract.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_renderer_create(
    surface: *const SurfaceDescriptor,
    width: u32,
    height: u32,
    scale: f32,
    backend: u32,
    flags: u32,
    handle: *mut u64,
) -> i32 {
    boundary(|| {
        output(handle)?;
        // SAFETY: output() checked alignment/nullness; the caller owns this output allocation.
        unsafe { handle.write(0) };
        if flags & !1 != 0 {
            return Err(argument("Unknown renderer flags"));
        }
        if width == 0 || height == 0 || !scale.is_finite() || scale <= 0. || backend > 4 {
            return Err(argument("Invalid initial viewport or native backend"));
        }
        let descriptor = if surface.is_null() {
            SurfaceDescriptor::default()
        } else {
            // SAFETY: the caller keeps the initialized descriptor readable for this call.
            *unsafe { input(surface, 1)? }.first().unwrap()
        };
        descriptor.raw().map_err(argument)?;
        let (surface, renderer) = pollster::block_on(NativeSurface::create(
            descriptor,
            width,
            height,
            scale,
            backend,
            flags & 1 != 0,
        ))
        .map_err(error)?;
        let failure = Arc::new(Mutex::new(None));
        let errors = failure.clone();
        renderer.device.on_uncaptured_error(Arc::new(move |value| {
            *errors.lock().unwrap_or_else(|e| e.into_inner()) = Some(format!("GPU error: {value}"));
        }));
        let lost = failure.clone();
        renderer
            .device
            .set_device_lost_callback(move |reason, message| {
                if reason != wgpu::DeviceLostReason::Destroyed {
                    *lost.lock().unwrap_or_else(|e| e.into_inner()) =
                        Some(format!("GPU device lost: {message}"));
                }
            });
        let context = Context {
            surface,
            renderer,
            owner: std::thread::current().id(),
            failure,
        };
        check_health(&context)?;
        let id = NEXT
            .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |value| {
                value.checked_add(1)
            })
            .map_err(|_| error("Renderer handle space exhausted"))?;
        CONTEXTS
            .get_or_init(Default::default)
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(id, context);
        // SAFETY: the output allocation was validated and remains owned by the caller.
        unsafe { handle.write(id) };
        Ok(OK)
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn nk_renderer_destroy(handle: u64) -> i32 {
    boundary(|| {
        let mut registry = CONTEXTS
            .get_or_init(Default::default)
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let context = registry
            .get(&handle)
            .ok_or_else(|| Failure(INVALID_HANDLE, "Renderer handle is unavailable".into()))?;
        if context.owner != std::thread::current().id() {
            return Err(Failure(
                WRONG_THREAD,
                "Renderer belongs to another thread".into(),
            ));
        }
        let mut context = registry.remove(&handle).unwrap();
        let result = context.surface.detach(&context.renderer).map_err(error);
        drop(context);
        result?;
        Ok(OK)
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn nk_renderer_resize(handle: u64, width: u32, height: u32, scale: f32) -> i32 {
    access(handle, true, |context| {
        context
            .surface
            .resize(&mut context.renderer, width, height, scale)
            .map_err(argument)?;
        Ok(OK)
    })
}

/// # Safety
/// The native window remains valid until a successful detach or context destruction. The display lives until destruction.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_renderer_attach(
    handle: u64,
    descriptor: *const SurfaceDescriptor,
) -> i32 {
    access(handle, true, |context| {
        // SAFETY: the ABI caller owns the initialized descriptor.
        let value = *unsafe { input(descriptor, 1)? }.first().unwrap();
        context
            .surface
            .attach(&context.renderer, value)
            .map_err(error)?;
        Ok(OK)
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn nk_renderer_detach(handle: u64) -> i32 {
    access(handle, false, |context| {
        context.surface.detach(&context.renderer).map_err(error)?;
        Ok(OK)
    })
}

/// # Safety
/// Pixel data is readable for length bytes during the call. It is copied into wgpu staging storage before returning.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_renderer_upload(
    handle: u64,
    image: u64,
    width: u32,
    height: u32,
    mask: u32,
    pixels: *const u8,
    length: usize,
) -> i32 {
    access(handle, true, |context| {
        if image == 0 || mask > 1 {
            return Err(argument(
                "Image ID must be nonzero and pixel format must be RGBA8 or coverage8",
            ));
        }
        let expected = (width as usize)
            .checked_mul(height as usize)
            .and_then(|n| n.checked_mul(if mask == 1 { 1 } else { 4 }));
        if expected != Some(length) {
            return Err(argument("Image byte count does not match its dimensions"));
        }
        // SAFETY: the caller owns a readable allocation whose length is passed explicitly.
        let bytes = unsafe { input(pixels, length)? };
        context
            .renderer
            .upload(image, width, height, mask == 1, bytes)
            .map_err(argument)?;
        Ok(OK)
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn nk_renderer_remove_image(handle: u64, image: u64) -> i32 {
    access(handle, true, |context| {
        context.renderer.remove_image(image);
        Ok(OK)
    })
}

/// # Safety
/// Commands must reference count initialized C-layout records that remain readable throughout this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_renderer_render(
    handle: u64,
    clear: u32,
    commands: *const Command,
    count: usize,
) -> i32 {
    access(handle, true, |context| {
        if count > 100_000 {
            return Err(argument("Frame exceeds the command limit"));
        }
        // SAFETY: the caller supplies the initialized command array.
        let commands = unsafe { input(commands, count)? };
        let mut draws = Vec::with_capacity(commands.len());
        for command in commands {
            if command.has_clip > 1 || command.reserved != 0 {
                return Err(argument("Invalid command flags"));
            }
            draws.push(Draw {
                quad: command.quad,
                image: (command.image != 0).then_some(command.image),
                clip: (command.has_clip == 1).then_some(command.clip),
            });
        }
        let status = context
            .surface
            .render(&mut context.renderer, clear, &draws)
            .map_err(error)?;
        context
            .renderer
            .device
            .poll(wgpu::PollType::Poll)
            .map_err(|value| Failure(DEVICE_LOST, value.to_string()))?;
        Ok(match status {
            FrameStatus::Presented => OK,
            FrameStatus::Retry => RETRY,
            FrameStatus::Suspended => SUSPENDED,
        })
    })
}

/// # Safety
/// Capabilities points to one writable record. If name_capacity is nonzero, name points to that many writable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_renderer_info(
    handle: u64,
    capabilities: *mut Capabilities,
    name: *mut u8,
    name_capacity: usize,
) -> i32 {
    access(handle, false, |context| {
        output(capabilities)?;
        let info = &context.renderer.adapter_info;
        let backend = match info.backend {
            wgpu::Backend::Vulkan => 1,
            wgpu::Backend::Metal => 2,
            wgpu::Backend::Dx12 => 3,
            wgpu::Backend::Gl => 4,
            wgpu::Backend::BrowserWebGpu => 5,
            _ => 0,
        };
        let hardware = matches!(
            info.device_type,
            wgpu::DeviceType::IntegratedGpu
                | wgpu::DeviceType::DiscreteGpu
                | wgpu::DeviceType::VirtualGpu
        );
        let bytes = info.name.as_bytes();
        let value = Capabilities {
            backend,
            hardware: hardware as u32,
            max_texture_size: context.renderer.device.limits().max_texture_dimension_2d,
            name_bytes: (bytes.len() + 1)
                .try_into()
                .map_err(|_| error("Renderer name exceeds ABI limits"))?,
        };
        // SAFETY: the caller owns the validated output record.
        unsafe { capabilities.write(value) };
        if name_capacity == 0 {
            return Ok(OK);
        }
        output(name)?;
        if name_capacity < bytes.len() + 1 {
            return Err(Failure(
                BUFFER_SMALL,
                "Renderer name buffer is too small".into(),
            ));
        }
        // SAFETY: the caller supplied enough writable bytes; source and destination cannot overlap.
        unsafe {
            ptr::copy_nonoverlapping(bytes.as_ptr(), name, bytes.len());
            name.add(bytes.len()).write(0);
        }
        Ok(OK)
    })
}

/// # Safety
/// Written points to one writable size_t. Pixels is either null with zero capacity (size query), or a writable buffer.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_renderer_read_pixels(
    handle: u64,
    pixels: *mut u8,
    capacity: usize,
    written: *mut usize,
) -> i32 {
    access(handle, true, |context| {
        output(written)?;
        let texture = context.renderer.output();
        let width = texture.width() as usize;
        let height = texture.height() as usize;
        let row = width
            .checked_mul(4)
            .ok_or_else(|| error("Readback size overflow"))?;
        let size = row
            .checked_mul(height)
            .ok_or_else(|| error("Readback size overflow"))?;
        // SAFETY: the caller owns a writable size_t.
        unsafe { written.write(size) };
        if capacity == 0 && pixels.is_null() {
            return Ok(OK);
        }
        output(pixels)?;
        if capacity < size {
            return Err(Failure(
                BUFFER_SMALL,
                "Pixel readback buffer is too small".into(),
            ));
        }
        let stride = row.div_ceil(wgpu::COPY_BYTES_PER_ROW_ALIGNMENT as usize)
            * wgpu::COPY_BYTES_PER_ROW_ALIGNMENT as usize;
        let buffer = context
            .renderer
            .device
            .create_buffer(&wgpu::BufferDescriptor {
                label: Some("NativeKit pixel readback"),
                size: (stride * height) as u64,
                usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
                mapped_at_creation: false,
            });
        let mut encoder = context
            .renderer
            .device
            .create_command_encoder(&Default::default());
        encoder.copy_texture_to_buffer(
            texture.as_image_copy(),
            wgpu::TexelCopyBufferInfo {
                buffer: &buffer,
                layout: wgpu::TexelCopyBufferLayout {
                    offset: 0,
                    bytes_per_row: Some(stride as u32),
                    rows_per_image: Some(height as u32),
                },
            },
            texture.size(),
        );
        let submission = context
            .renderer
            .queue
            .submit([encoder.finish()])
            .ok_or_else(|| Failure(DEVICE_LOST, "Readback submission failed".into()))?;
        let (tx, rx) = std::sync::mpsc::channel();
        buffer
            .slice(..)
            .map_async(wgpu::MapMode::Read, move |result| {
                let _ = tx.send(result);
            });
        context
            .renderer
            .device
            .poll(wgpu::PollType::Wait {
                submission_index: Some(submission),
                timeout: Some(std::time::Duration::from_secs(30)),
            })
            .map_err(error)?;
        rx.recv_timeout(std::time::Duration::from_secs(5))
            .map_err(error)?
            .map_err(error)?;
        let view = buffer.slice(..).get_mapped_range().map_err(error)?;
        for y in 0..height {
            // SAFETY: output capacity covers every tightly packed row; mapped source rows have the validated stride.
            unsafe {
                ptr::copy_nonoverlapping(view.as_ptr().add(y * stride), pixels.add(y * row), row);
            }
        }
        drop(view);
        buffer.unmap();
        Ok(OK)
    })
}
