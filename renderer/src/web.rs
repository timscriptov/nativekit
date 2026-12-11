//! Browser ownership and asynchronous GPU readback around the shared UI renderer.
//! The JavaScript binding is an internal transport for NativeKit's Wasm host.

use crate::{Draw, Presenter, Quad, Renderer};
use js_sys::{Float32Array, Promise, Uint8Array, Uint32Array};
use std::{
    cell::RefCell,
    sync::{
        Arc, Mutex, Weak,
        atomic::{AtomicBool, Ordering},
    },
};
use wasm_bindgen::{JsCast, prelude::*};
use wasm_bindgen_futures::{JsFuture, future_to_promise};
use web_sys::HtmlCanvasElement;

const MAX_BYTES: usize = 64 * 1024 * 1024;
const MAX_DRAWS: usize = 100_000;
const CLOSED: i32 = -2;
const DEVICE_LOST: i32 = -4;
const INVALID: i32 = -6;

fn error(status: i32, message: impl AsRef<str>) -> JsValue {
    let error = js_sys::Error::new(message.as_ref());
    let _ = js_sys::Reflect::set(&error, &"status".into(), &status.into());
    error.into()
}

// Reserve before the first await: two concurrent opens must never configure one canvas.
// Reservations are released even when initialization fails or its result is dropped.
thread_local! {
    static CANVASES: RefCell<Vec<HtmlCanvasElement>> = const { RefCell::new(Vec::new()) };
}

struct CanvasLease(HtmlCanvasElement);
impl CanvasLease {
    fn acquire(canvas: HtmlCanvasElement) -> Result<Self, JsValue> {
        CANVASES.with(|canvases| {
            let mut canvases = canvases.borrow_mut();
            if canvases.contains(&canvas) {
                return Err(error(
                    INVALID,
                    "Canvas already has an active NativeKit renderer",
                ));
            }
            canvases.push(canvas.clone());
            Ok(Self(canvas))
        })
    }
}
impl Drop for CanvasLease {
    fn drop(&mut self) {
        CANVASES.with(|canvases| canvases.borrow_mut().retain(|canvas| canvas != &self.0));
    }
}

#[derive(Default)]
struct Mapping {
    result: Option<Result<(), String>>,
}

#[derive(Default)]
struct Signals {
    closed: AtomicBool,
    failure: Mutex<Option<String>>,
    reads: Mutex<Vec<Weak<()>>>,
}
impl Signals {
    fn check(&self) -> Result<(), JsValue> {
        if self.closed.load(Ordering::Acquire) {
            return Err(error(CLOSED, "Renderer is closed"));
        }
        if let Some(message) = self.failure.lock().unwrap().as_ref() {
            return Err(error(DEVICE_LOST, message));
        }
        Ok(())
    }

    fn fail(&self, message: String) {
        self.failure.lock().unwrap().get_or_insert(message);
    }
}

struct Context {
    renderer: Renderer,
    surface: wgpu::Surface<'static>,
    adapter: wgpu::Adapter,
    _instance: wgpu::Instance,
    presenter: Presenter,
    config: wgpu::SurfaceConfiguration,
    suspended: bool,
    configure_next: bool,
    signals: Arc<Signals>,
    _loss_listener: CanvasLossListener,
    // Drop the reservation after this context's GPU objects and listeners.
    canvas: CanvasLease,
}

struct CanvasLossListener {
    canvas: HtmlCanvasElement,
    callback: Closure<dyn FnMut(web_sys::Event)>,
}
impl CanvasLossListener {
    fn new(canvas: &HtmlCanvasElement, signals: Arc<Signals>) -> Result<Self, JsValue> {
        let callback = Closure::new(move |event: web_sys::Event| {
            // A restored WebGL context has lost its resources; the host must reopen it.
            event.prevent_default();
            signals.fail("Browser GPU context was lost; reopen the renderer".into());
        });
        canvas.add_event_listener_with_callback(
            "webglcontextlost",
            callback.as_ref().unchecked_ref(),
        )?;
        Ok(Self {
            canvas: canvas.clone(),
            callback,
        })
    }
}
impl Drop for CanvasLossListener {
    fn drop(&mut self) {
        let _ = self.canvas.remove_event_listener_with_callback(
            "webglcontextlost",
            self.callback.as_ref().unchecked_ref(),
        );
    }
}
impl Drop for Context {
    fn drop(&mut self) {
        self.signals.closed.store(true, Ordering::Release);
        if self.renderer.adapter_info.backend == wgpu::Backend::BrowserWebGpu {
            // wgpu's browser Surface drop does not unconfigure GPUCanvasContext.
            // Release its reference to the old device even if the DOM canvas is retained.
            if let Ok(Some(context)) = self.canvas.0.get_context("webgpu") {
                if let Ok(unconfigure) = js_sys::Reflect::get(&context, &"unconfigure".into()) {
                    if let Some(unconfigure) = unconfigure.dyn_ref::<js_sys::Function>() {
                        let _ = unconfigure.call0(&context);
                    }
                }
            }
        }
        // Browser work completes through callbacks. Never block its event loop with poll(Wait).
        self.renderer.device.destroy();
    }
}

impl Context {
    async fn create(
        canvas: CanvasLease,
        width: u32,
        height: u32,
        scale: f32,
        backend: u32,
        software: bool,
    ) -> Result<Self, JsValue> {
        let candidates: &[wgpu::Backends] = match backend {
            0 => &[wgpu::Backends::BROWSER_WEBGPU, wgpu::Backends::GL],
            6 => &[wgpu::Backends::GL],
            5 => &[wgpu::Backends::BROWSER_WEBGPU],
            _ => {
                return Err(error(
                    INVALID,
                    "Browser backend must be Auto, WebGPU or WebGL2",
                ));
            }
        };
        let mut failures = Vec::new();
        for &candidate in candidates {
            let instance = wgpu::Instance::new(wgpu::InstanceDescriptor {
                backends: candidate,
                ..wgpu::InstanceDescriptor::new_without_display_handle()
            });
            // WebGL requires a compatible surface. WebGPU is probed first without touching
            // getContext: selecting a canvas context is irreversible, even after a failed open.
            let early_surface = if candidate == wgpu::Backends::GL {
                match instance.create_surface(wgpu::SurfaceTarget::Canvas(canvas.0.clone())) {
                    Ok(surface) => Some(surface),
                    Err(failure) => {
                        failures.push(failure.to_string());
                        continue;
                    }
                }
            } else {
                None
            };
            let adapter = match instance
                .request_adapter(&wgpu::RequestAdapterOptions {
                    compatible_surface: early_surface.as_ref(),
                    power_preference: wgpu::PowerPreference::LowPower,
                    force_fallback_adapter: software,
                    ..Default::default()
                })
                .await
            {
                Ok(adapter) => adapter,
                Err(failure) => {
                    failures.push(failure.to_string());
                    continue;
                }
            };
            let renderer = match Renderer::new(&adapter, width, height, scale).await {
                Ok(renderer) => renderer,
                Err(failure) => {
                    failures.push(failure);
                    continue;
                }
            };
            let surface = match early_surface {
                Some(surface) => surface,
                None => instance
                    .create_surface(wgpu::SurfaceTarget::Canvas(canvas.0.clone()))
                    .map_err(|failure| error(DEVICE_LOST, failure.to_string()))?,
            };
            let caps = surface.get_capabilities(&adapter);
            let mut config = surface
                .get_default_config(&adapter, width, height)
                .ok_or_else(|| error(DEVICE_LOST, "Canvas is incompatible with the renderer"))?;
            config.format = caps
                .formats
                .iter()
                .copied()
                .find(|format| {
                    matches!(
                        format,
                        wgpu::TextureFormat::Bgra8Unorm
                            | wgpu::TextureFormat::Rgba8Unorm
                            | wgpu::TextureFormat::Bgra8UnormSrgb
                            | wgpu::TextureFormat::Rgba8UnormSrgb
                    )
                })
                .ok_or_else(|| error(DEVICE_LOST, "Canvas has no supported SDR format"))?;
            config.present_mode = wgpu::PresentMode::Fifo;
            config.alpha_mode = if caps.alpha_modes.contains(&wgpu::CompositeAlphaMode::Opaque) {
                wgpu::CompositeAlphaMode::Opaque
            } else {
                wgpu::CompositeAlphaMode::Auto
            };
            config.desired_maximum_frame_latency = 2;
            let validation = renderer
                .device
                .push_error_scope(wgpu::ErrorFilter::Validation);
            let presenter = Presenter::new(&renderer.device, config.format);
            surface.configure(&renderer.device, &config);
            if let Some(failure) = validation.pop().await {
                return Err(error(DEVICE_LOST, failure.to_string()));
            }
            let signals = Arc::new(Signals::default());
            let lost = signals.clone();
            renderer
                .device
                .set_device_lost_callback(move |_reason, message| {
                    // Context::drop marks the owner closed before its own destroy.
                    // A destroyed device while the owner is live is still a loss.
                    if !lost.closed.load(Ordering::Acquire) {
                        lost.fail(if message.is_empty() {
                            "Browser GPU device was lost; reopen the renderer".into()
                        } else {
                            message
                        });
                    }
                });
            let uncaptured = signals.clone();
            renderer
                .device
                .on_uncaptured_error(Arc::new(move |failure: wgpu::Error| {
                    uncaptured.fail(failure.to_string());
                }));
            let loss_listener = CanvasLossListener::new(&canvas.0, signals.clone())?;
            return Ok(Self {
                renderer,
                surface,
                adapter,
                _instance: instance,
                canvas,
                presenter,
                config,
                suspended: false,
                configure_next: false,
                signals,
                _loss_listener: loss_listener,
            });
        }
        Err(error(
            DEVICE_LOST,
            format!("No usable browser renderer: {}", failures.join("; ")),
        ))
    }

    fn configure(&mut self) {
        // WebGPU configures canvas dimensions itself; WebGL needs the drawing buffer resized.
        if self.adapter.get_info().backend == wgpu::Backend::Gl {
            self.canvas.0.set_width(self.config.width);
            self.canvas.0.set_height(self.config.height);
        }
        self.surface.configure(&self.renderer.device, &self.config);
        self.configure_next = false;
    }

    fn render(&mut self, clear: u32, draws: &[Draw]) -> Result<u32, JsValue> {
        self.signals.check()?;
        if self.suspended {
            return Ok(2);
        }
        if self.configure_next {
            self.configure();
        }
        // Validate and encode before acquisition: invalid input must not hold a swapchain image.
        let mut encoder = self
            .renderer
            .encode(clear, draws)
            .map_err(|message| error(INVALID, message))?;
        let (frame, suboptimal) = match self.surface.get_current_texture() {
            wgpu::CurrentSurfaceTexture::Success(frame) => (frame, false),
            wgpu::CurrentSurfaceTexture::Suboptimal(frame) => (frame, true),
            wgpu::CurrentSurfaceTexture::Timeout | wgpu::CurrentSurfaceTexture::Occluded => {
                return Ok(1);
            }
            wgpu::CurrentSurfaceTexture::Outdated => {
                self.configure_next = true;
                return Ok(1);
            }
            wgpu::CurrentSurfaceTexture::Lost => {
                self.signals
                    .fail("Browser GPU surface was lost; reopen the renderer".into());
                return Err(error(
                    DEVICE_LOST,
                    "Browser GPU surface was lost; reopen the renderer",
                ));
            }
            wgpu::CurrentSurfaceTexture::Validation => {
                return Err(error(DEVICE_LOST, "Canvas acquisition failed validation"));
            }
        };
        self.presenter.encode(
            &self.renderer.device,
            &mut encoder,
            &self.renderer.output().create_view(&Default::default()),
            &frame.texture.create_view(&Default::default()),
        );
        // WebGPU intentionally returns no submission index, including on success.
        let submission = self.renderer.queue.submit([encoder.finish()]);
        if submission.is_none()
            && self.renderer.adapter_info.backend != wgpu::Backend::BrowserWebGpu
        {
            self.signals.fail("GPU frame submission failed".into());
            return Err(error(DEVICE_LOST, "GPU frame submission failed"));
        }
        self.renderer.queue.present(frame);
        self.configure_next = suboptimal;
        Ok(0)
    }
}

/// Internal Wasm binding. The Kotlin host owns the canvas and this renderer together.
#[wasm_bindgen(js_name = browserAbiVersion)]
pub fn browser_abi_version() -> u32 {
    1
}

#[wasm_bindgen]
pub struct WebRenderer {
    context: RefCell<Option<Context>>,
}

#[wasm_bindgen]
impl WebRenderer {
    /// Dimensions are physical pixels; drawing coordinates are logical pixels (physical / scale).
    /// Omitting canvas_id creates a detached canvas, useful for offscreen rendering and exports.
    pub async fn open(
        canvas_id: Option<String>,
        width: u32,
        height: u32,
        scale: f32,
        backend: u32,
        software: bool,
    ) -> Result<WebRenderer, JsValue> {
        if width == 0 || height == 0 || !scale.is_finite() || scale <= 0. {
            return Err(error(
                INVALID,
                "Initial viewport must be nonzero with a positive scale",
            ));
        }
        let document = web_sys::window()
            .and_then(|window| window.document())
            .ok_or_else(|| error(INVALID, "A browser document is required"))?;
        let element = match canvas_id {
            Some(id) => document
                .get_element_by_id(&id)
                .ok_or_else(|| error(INVALID, "Canvas element was not found"))?,
            None => document.create_element("canvas")?,
        };
        let canvas = element
            .dyn_into::<HtmlCanvasElement>()
            .map_err(|_| error(INVALID, "Renderer target must be a canvas"))?;
        let canvas = CanvasLease::acquire(canvas)?;
        let context = Context::create(canvas, width, height, scale, backend, software).await?;
        Ok(Self {
            context: RefCell::new(Some(context)),
        })
    }

    #[wasm_bindgen(getter)]
    pub fn backend(&self) -> Result<u32, JsValue> {
        self.access(|context| {
            Ok(match context.renderer.adapter_info.backend {
                wgpu::Backend::BrowserWebGpu => 5,
                wgpu::Backend::Gl => 6,
                _ => 0,
            })
        })
    }

    #[wasm_bindgen(getter, js_name = adapterName)]
    pub fn adapter_name(&self) -> Result<String, JsValue> {
        self.access(|context| Ok(context.renderer.adapter_info.name.clone()))
    }

    #[wasm_bindgen(getter, js_name = hardwareAccelerated)]
    pub fn hardware_accelerated(&self) -> Result<Option<bool>, JsValue> {
        self.access(|context| {
            Ok(match context.renderer.adapter_info.device_type {
                wgpu::DeviceType::IntegratedGpu
                | wgpu::DeviceType::DiscreteGpu
                | wgpu::DeviceType::VirtualGpu => Some(true),
                wgpu::DeviceType::Cpu => Some(false),
                wgpu::DeviceType::Other => None,
            })
        })
    }

    #[wasm_bindgen(getter, js_name = maxTextureSize)]
    pub fn max_texture_size(&self) -> Result<u32, JsValue> {
        self.access(|context| Ok(context.renderer.device.limits().max_texture_dimension_2d))
    }

    pub fn resize(&self, width: u32, height: u32, scale: f32) -> Result<(), JsValue> {
        self.access(|context| {
            if !scale.is_finite() || scale <= 0. {
                return Err(error(INVALID, "Viewport scale must be finite and positive"));
            }
            if width == 0 || height == 0 {
                context.suspended = true;
                return Ok(());
            }
            context
                .renderer
                .resize(width, height, scale)
                .map_err(|message| error(INVALID, message))?;
            context.config.width = width;
            context.config.height = height;
            context.suspended = false;
            context.configure_next = true;
            Ok(())
        })
    }

    /// IDs are split into integers so all 64 bits survive the JavaScript boundary.
    pub fn upload(
        &self,
        low: u32,
        high: u32,
        width: u32,
        height: u32,
        mask: bool,
        bytes: &Uint8Array,
    ) -> Result<(), JsValue> {
        let expected = (width as usize)
            .checked_mul(height as usize)
            .and_then(|size| size.checked_mul(if mask { 1 } else { 4 }));
        if expected != Some(bytes.length() as usize) || expected.is_none_or(|size| size > MAX_BYTES)
        {
            return Err(error(INVALID, "Image buffer is invalid or exceeds 64 MiB"));
        }
        self.access(|context| {
            context
                .renderer
                .upload(id(low, high), width, height, mask, &bytes.to_vec())
                .map_err(|message| error(INVALID, message))
        })
    }

    #[wasm_bindgen(js_name = removeImage)]
    pub fn remove_image(&self, low: u32, high: u32) -> Result<(), JsValue> {
        self.access(|context| {
            context.renderer.remove_image(id(low, high));
            Ok(())
        })
    }

    /// Twenty floats (quad then clip) and three integers (image low/high, clip flag) per draw.
    pub fn render(
        &self,
        clear: u32,
        floats: &Float32Array,
        integers: &Uint32Array,
    ) -> Result<u32, JsValue> {
        let count = integers.length() as usize / 3;
        if count > MAX_DRAWS
            || integers.length() as usize != count * 3
            || floats.length() as usize != count * 20
        {
            return Err(error(INVALID, "Invalid draw packet length"));
        }
        let floats = floats.to_vec();
        let integers = integers.to_vec();
        let mut draws = Vec::with_capacity(count);
        for index in 0..count {
            let values = &floats[index * 20..(index + 1) * 20];
            let flags = &integers[index * 3..(index + 1) * 3];
            if flags[2] > 1 {
                return Err(error(INVALID, "Invalid clip flag"));
            }
            let image = id(flags[0], flags[1]);
            draws.push(Draw {
                quad: Quad {
                    rect: values[0..4].try_into().unwrap(),
                    tint: values[4..8].try_into().unwrap(),
                    uv_rect: values[8..12].try_into().unwrap(),
                    shape: values[12..16].try_into().unwrap(),
                },
                image: (image != 0).then_some(image),
                clip: (flags[2] == 1).then(|| values[16..20].try_into().unwrap()),
            });
        }
        self.access(|context| context.render(clear, &draws))
    }

    /// Snapshot is enqueued synchronously, before returning the Promise. No context borrow
    /// survives the await: callers may render, resize or close while mapping is pending.
    #[wasm_bindgen(js_name = readPixels)]
    pub fn read_pixels(&self, signal: Option<web_sys::AbortSignal>) -> Result<Promise, JsValue> {
        if signal.as_ref().is_some_and(web_sys::AbortSignal::aborted) {
            return Err(error(-7, "Pixel snapshot was cancelled"));
        }
        let mut read = self.access(Readback::enqueue)?;
        read.signal = signal;
        Ok(future_to_promise(async move {
            read.finish().await.map(JsValue::from)
        }))
    }

    pub fn close(&self) -> Result<(), JsValue> {
        self.context
            .try_borrow_mut()
            .map_err(|_| error(INVALID, "Renderer call is reentrant"))?
            .take();
        Ok(())
    }
}

impl WebRenderer {
    fn access<T>(
        &self,
        action: impl FnOnce(&mut Context) -> Result<T, JsValue>,
    ) -> Result<T, JsValue> {
        let mut state = self
            .context
            .try_borrow_mut()
            .map_err(|_| error(INVALID, "Renderer call is reentrant"))?;
        let context = state
            .as_mut()
            .ok_or_else(|| error(CLOSED, "Renderer is closed"))?;
        context.signals.check()?;
        action(context)
    }
}

impl Drop for WebRenderer {
    fn drop(&mut self) {
        self.context.get_mut().take();
    }
}

fn id(low: u32, high: u32) -> u64 {
    u64::from(low) | (u64::from(high) << 32)
}

struct Readback {
    buffer: wgpu::Buffer,
    device: wgpu::Device,
    mapping: Arc<Mutex<Mapping>>,
    signals: Arc<Signals>,
    row: usize,
    stride: usize,
    height: usize,
    signal: Option<web_sys::AbortSignal>,
    _pending: Arc<()>,
}
impl Drop for Readback {
    fn drop(&mut self) {
        self.buffer.unmap();
    }
}
impl Readback {
    fn enqueue(context: &mut Context) -> Result<Self, JsValue> {
        let signals = context.signals.clone();
        let mapping = Arc::new(Mutex::new(Mapping::default()));
        let pending = Arc::new(());
        {
            let mut reads = signals.reads.lock().unwrap();
            reads.retain(|read| read.strong_count() > 0);
            if reads.len() >= 4 {
                return Err(error(
                    INVALID,
                    "At most four pixel snapshots may be pending",
                ));
            }
            reads.push(Arc::downgrade(&pending));
        }
        let texture = context.renderer.output();
        let row = texture.width() as usize * 4;
        let stride = row.div_ceil(wgpu::COPY_BYTES_PER_ROW_ALIGNMENT as usize)
            * wgpu::COPY_BYTES_PER_ROW_ALIGNMENT as usize;
        let height = texture.height() as usize;
        let size = stride
            .checked_mul(height)
            .filter(|size| *size <= MAX_BYTES)
            .ok_or_else(|| error(INVALID, "Pixel snapshot exceeds 64 MiB"))?;
        let buffer = context
            .renderer
            .device
            .create_buffer(&wgpu::BufferDescriptor {
                label: Some("NativeKit browser pixel snapshot"),
                size: size as u64,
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
        let submission = context.renderer.queue.submit([encoder.finish()]);
        if submission.is_none()
            && context.renderer.adapter_info.backend != wgpu::Backend::BrowserWebGpu
        {
            return Err(error(DEVICE_LOST, "GPU readback submission failed"));
        }
        let completion = mapping.clone();
        buffer
            .slice(..)
            .map_async(wgpu::MapMode::Read, move |result| {
                let mut state = completion.lock().unwrap();
                state.result = Some(result.map_err(|failure| failure.to_string()));
            });
        Ok(Self {
            buffer,
            device: context.renderer.device.clone(),
            mapping,
            signals,
            row,
            stride,
            height,
            signal: None,
            _pending: pending,
        })
    }

    async fn finish(self) -> Result<Uint8Array, JsValue> {
        let window = web_sys::window().ok_or_else(|| error(CLOSED, "Browser window was closed"))?;
        let clock = window
            .performance()
            .ok_or_else(|| error(INVALID, "Browser clock is unavailable"))?;
        let deadline = clock.now() + 30_000.;
        loop {
            self.signals.check()?;
            if self
                .signal
                .as_ref()
                .is_some_and(web_sys::AbortSignal::aborted)
            {
                return Err(error(-7, "Pixel snapshot was cancelled"));
            }
            // WebGL requires polling wgpu-core. Poll is nonblocking; Wait is forbidden
            // on the browser thread. WebGPU's mapping callback is delivered by the browser.
            self.device
                .poll(wgpu::PollType::Poll)
                .map_err(|failure| error(DEVICE_LOST, failure.to_string()))?;
            let result = self.mapping.lock().unwrap().result.take();
            if let Some(result) = result {
                result.map_err(|message| error(DEVICE_LOST, message))?;
                break;
            }
            if clock.now() >= deadline {
                return Err(error(DEVICE_LOST, "GPU pixel snapshot timed out"));
            }
            let timer = Promise::new(&mut |resolve, reject| {
                if let Err(failure) =
                    window.set_timeout_with_callback_and_timeout_and_arguments_0(&resolve, 4)
                {
                    let _ = reject.call1(&JsValue::UNDEFINED, &failure);
                }
            });
            JsFuture::from(timer).await?;
        }
        self.signals.check()?;
        let view = self
            .buffer
            .slice(..)
            .get_mapped_range()
            .map_err(|failure| error(DEVICE_LOST, failure.to_string()))?;
        let mut pixels = vec![0; self.row * self.height];
        for y in 0..self.height {
            pixels[y * self.row..(y + 1) * self.row]
                .copy_from_slice(&view[y * self.stride..y * self.stride + self.row]);
        }
        Ok(Uint8Array::from(pixels.as_slice()))
    }
}
