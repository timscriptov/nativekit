use crate::{Draw, Presenter, Renderer, adapter_preference::AdapterPreference};
use raw_window_handle::*;
use std::{ffi::c_void, num::NonZeroIsize, ptr::NonNull};

#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct SurfaceDescriptor {
    pub kind: u32,
    pub reserved: u32,
    pub display: usize,
    pub window: usize,
    pub screen: i32,
    pub reserved2: u32,
}

impl SurfaceDescriptor {
    pub fn raw(&self) -> Result<Option<(RawDisplayHandle, RawWindowHandle)>, String> {
        if self.reserved != 0 || self.reserved2 != 0 {
            return Err("Reserved surface fields must be zero".into());
        }
        if self.kind == 0 {
            if self.display != 0 || self.window != 0 {
                return Err("Offscreen surface cannot contain native handles".into());
            }
            return Ok(None);
        }
        let pointer = |value: usize| {
            NonNull::new(value as *mut c_void)
                .ok_or_else(|| "Native surface handle is null".to_string())
        };
        let handles = match self.kind {
            1 if cfg!(target_os = "linux") => (
                XlibDisplayHandle::new(Some(pointer(self.display)?), self.screen).into(),
                XlibWindowHandle::new(
                    self.window
                        .try_into()
                        .map_err(|_| "X11 window ID overflow")?,
                )
                .into(),
            ),
            2 if cfg!(target_os = "linux") => (
                WaylandDisplayHandle::new(pointer(self.display)?).into(),
                WaylandWindowHandle::new(pointer(self.window)?).into(),
            ),
            3 if cfg!(target_os = "windows") => (
                WindowsDisplayHandle::new().into(),
                Win32WindowHandle::new(
                    NonZeroIsize::new(self.window as isize).ok_or("Window handle is null")?,
                )
                .into(),
            ),
            4 if cfg!(target_os = "macos") => (
                AppKitDisplayHandle::new().into(),
                AppKitWindowHandle::new(pointer(self.window)?).into(),
            ),
            5 if cfg!(target_os = "ios") => (
                UiKitDisplayHandle::new().into(),
                UiKitWindowHandle::new(pointer(self.window)?).into(),
            ),
            6 if cfg!(target_os = "android") => (
                AndroidDisplayHandle::new().into(),
                AndroidNdkWindowHandle::new(pointer(self.window)?).into(),
            ),
            _ => return Err("Surface kind is unsupported on this platform".into()),
        };
        if self.window == 0 {
            return Err("Native window handle is null".into());
        }
        Ok(Some(handles))
    }
}

/// The host keeps the display alive until destruction and the window until detach.
/// Integers let the provider reconstruct a temporary borrowed display on wgpu's call thread.
#[derive(Debug)]
struct DisplayProvider(SurfaceDescriptor);
impl HasDisplayHandle for DisplayProvider {
    fn display_handle(&self) -> Result<DisplayHandle<'_>, HandleError> {
        let (display, _) = self
            .0
            .raw()
            .map_err(|_| HandleError::Unavailable)?
            .ok_or(HandleError::Unavailable)?;
        // SAFETY: the C ABI contract keeps the native display alive while the instance uses it.
        Ok(unsafe { DisplayHandle::borrow_raw(display) })
    }
}

pub struct NativeSurface {
    instance: wgpu::Instance,
    adapter: wgpu::Adapter,
    target: SurfaceDescriptor,
    surface: Option<wgpu::Surface<'static>>,
    config: Option<wgpu::SurfaceConfiguration>,
    presenter: Option<Presenter>,
    width: u32,
    height: u32,
    suspended: bool,
    detached: bool,
    instance_display: Option<(u32, usize, i32)>,
    configure_next: bool,
}

pub enum FrameStatus {
    Presented,
    Retry,
    Suspended,
}

impl NativeSurface {
    /// All native objects are created and subsequently accessed on the caller's owning thread.
    pub async fn create(
        target: SurfaceDescriptor,
        width: u32,
        height: u32,
        scale: f32,
        backend: u32,
        software: bool,
    ) -> Result<(Self, Renderer), String> {
        if width == 0 || height == 0 || !scale.is_finite() || scale <= 0. {
            return Err("Initial viewport must be nonzero with a positive scale".into());
        }
        target.raw()?;
        let defaults: &[wgpu::Backends] = if cfg!(target_vendor = "apple") {
            &[wgpu::Backends::METAL]
        } else if cfg!(target_os = "windows") {
            &[
                wgpu::Backends::DX12,
                wgpu::Backends::VULKAN,
                wgpu::Backends::GL,
            ]
        } else {
            &[wgpu::Backends::VULKAN, wgpu::Backends::GL]
        };
        let explicit = match backend {
            0 => None,
            1 => Some(wgpu::Backends::VULKAN),
            2 => Some(wgpu::Backends::METAL),
            3 => Some(wgpu::Backends::DX12),
            4 => Some(wgpu::Backends::GL),
            _ => return Err("Unknown renderer backend".into()),
        };
        let candidates = explicit.as_slice();
        let candidates = if explicit.is_some() {
            candidates
        } else {
            defaults
        };
        let mut failures = Vec::new();
        let mut preference = AdapterPreference::new(candidates, explicit.is_none() && !software);
        while let Some((candidate, accept_software)) = preference.next() {
            if (candidate & wgpu::Instance::enabled_backend_features()).is_empty() {
                continue;
            }
            let mut descriptor = wgpu::InstanceDescriptor {
                backends: candidate,
                ..wgpu::InstanceDescriptor::new_without_display_handle()
            };
            if target.kind != 0 {
                descriptor.display = Some(Box::new(DisplayProvider(target)));
            }
            let instance = wgpu::Instance::new(descriptor);
            let surface = match Self::surface(&instance, target) {
                Ok(surface) => surface,
                Err(error) => {
                    failures.push(error);
                    continue;
                }
            };
            let adapter = match instance
                .request_adapter(&wgpu::RequestAdapterOptions {
                    power_preference: wgpu::PowerPreference::LowPower,
                    force_fallback_adapter: software,
                    compatible_surface: surface.as_ref(),
                    ..Default::default()
                })
                .await
            {
                Ok(adapter) => adapter,
                Err(error) => {
                    failures.push(error.to_string());
                    continue;
                }
            };
            if preference.defer(candidate, adapter.get_info().device_type, accept_software) {
                // Release this probe before another backend touches the borrowed window.
                // No device or swapchain is created until a suitable adapter is selected.
                continue;
            }
            let renderer = match Renderer::new(&adapter, width, height, scale).await {
                Ok(renderer) => renderer,
                Err(error) => {
                    failures.push(error);
                    continue;
                }
            };
            let mut state = Self {
                instance,
                adapter,
                target,
                surface,
                config: None,
                presenter: None,
                width,
                height,
                suspended: false,
                detached: false,
                instance_display: if target.kind == 0 {
                    None
                } else {
                    Some((target.kind, target.display, target.screen))
                },
                configure_next: true,
            };
            if let Err(error) = state.configure(&renderer) {
                failures.push(error);
                continue;
            }
            return Ok((state, renderer));
        }
        Err(format!("No usable renderer: {}", failures.join("; ")))
    }

    fn surface(
        instance: &wgpu::Instance,
        target: SurfaceDescriptor,
    ) -> Result<Option<wgpu::Surface<'static>>, String> {
        let Some((display, window)) = target.raw()? else {
            return Ok(None);
        };
        // SAFETY: the caller keeps the described native objects alive until detach/destroy.
        unsafe {
            instance.create_surface_unsafe(wgpu::SurfaceTargetUnsafe::RawHandle {
                raw_display_handle: Some(display),
                raw_window_handle: window,
            })
        }
        .map(Some)
        .map_err(|error| error.to_string())
    }

    fn configure(&mut self, renderer: &Renderer) -> Result<(), String> {
        if self.suspended || self.detached || self.target.kind == 0 {
            return Ok(());
        }
        if self.surface.is_none() {
            self.surface = Self::surface(&self.instance, self.target)?;
        }
        let surface = self.surface.as_ref().ok_or("Surface is detached")?;
        let capabilities = surface.get_capabilities(&self.adapter);
        let mut config = surface
            .get_default_config(&self.adapter, self.width, self.height)
            .ok_or("Surface is incompatible with the renderer")?;
        config.format = [
            wgpu::TextureFormat::Bgra8Unorm,
            wgpu::TextureFormat::Rgba8Unorm,
            wgpu::TextureFormat::Bgra8UnormSrgb,
            wgpu::TextureFormat::Rgba8UnormSrgb,
        ]
        .into_iter()
        .find(|format| capabilities.formats.contains(format))
        .ok_or("Surface has no supported SDR format")?;
        config.present_mode = wgpu::PresentMode::Fifo;
        config.alpha_mode = if capabilities
            .alpha_modes
            .contains(&wgpu::CompositeAlphaMode::Opaque)
        {
            wgpu::CompositeAlphaMode::Opaque
        } else {
            wgpu::CompositeAlphaMode::Auto
        };
        config.desired_maximum_frame_latency = 2;
        if self
            .config
            .as_ref()
            .is_none_or(|old| old.format != config.format)
        {
            self.presenter = Some(Presenter::new(&renderer.device, config.format));
        }
        surface.configure(&renderer.device, &config);
        self.config = Some(config);
        self.configure_next = false;
        Ok(())
    }

    pub fn resize(
        &mut self,
        renderer: &mut Renderer,
        width: u32,
        height: u32,
        scale: f32,
    ) -> Result<(), String> {
        if !scale.is_finite() || scale <= 0. {
            return Err("Viewport scale must be finite and positive".into());
        }
        if width == 0 || height == 0 {
            self.suspended = true;
            return Ok(());
        }
        renderer.resize(width, height, scale)?;
        self.width = width;
        self.height = height;
        self.suspended = false;
        self.configure_next = true;
        self.configure(renderer)
    }

    pub fn detach(&mut self, renderer: &Renderer) -> Result<(), String> {
        let wait = renderer.device.poll(wgpu::PollType::Wait {
            submission_index: None,
            timeout: Some(std::time::Duration::from_secs(30)),
        });
        self.surface = None;
        self.config = None;
        self.presenter = None;
        self.suspended = true;
        self.detached = true;
        wait.map(|_| ()).map_err(|error| error.to_string())
    }

    pub fn attach(&mut self, renderer: &Renderer, target: SurfaceDescriptor) -> Result<(), String> {
        if target.kind == 0 {
            return Err("Attached surface must describe a native window".into());
        }
        if self
            .instance_display
            .is_some_and(|display| display != (target.kind, target.display, target.screen))
        {
            return Err("Changing the display connection requires a new renderer".into());
        }
        let surface = Self::surface(&self.instance, target)?;
        if surface
            .as_ref()
            .is_none_or(|surface| surface.get_capabilities(&self.adapter).formats.is_empty())
        {
            return Err("New surface requires another graphics adapter".into());
        }
        self.surface = surface;
        self.target = target;
        self.config = None;
        self.presenter = None;
        self.suspended = false;
        self.detached = false;
        self.configure_next = true;
        self.configure(renderer)
    }

    pub fn render(
        &mut self,
        renderer: &mut Renderer,
        clear: u32,
        draws: &[Draw],
    ) -> Result<FrameStatus, String> {
        if self.suspended || self.detached {
            return Ok(FrameStatus::Suspended);
        }
        if self.target.kind == 0 {
            renderer.render(clear, draws)?;
            return Ok(FrameStatus::Presented);
        }
        if self.configure_next {
            self.configure(renderer)?;
        }
        let (frame, suboptimal) = match self
            .surface
            .as_ref()
            .ok_or("Surface is detached")?
            .get_current_texture()
        {
            wgpu::CurrentSurfaceTexture::Success(frame) => (frame, false),
            wgpu::CurrentSurfaceTexture::Suboptimal(frame) => (frame, true),
            wgpu::CurrentSurfaceTexture::Timeout | wgpu::CurrentSurfaceTexture::Occluded => {
                return Ok(FrameStatus::Retry);
            }
            wgpu::CurrentSurfaceTexture::Outdated => {
                self.configure_next = true;
                return Ok(FrameStatus::Retry);
            }
            wgpu::CurrentSurfaceTexture::Lost => {
                self.surface = None;
                self.configure_next = true;
                return Ok(FrameStatus::Retry);
            }
            wgpu::CurrentSurfaceTexture::Validation => {
                return Err("Surface acquisition failed validation".into());
            }
        };
        let mut encoder = renderer.encode(clear, draws)?;
        let source = renderer.output().create_view(&Default::default());
        let target = frame.texture.create_view(&Default::default());
        self.presenter
            .as_ref()
            .ok_or("Presentation pipeline is unavailable")?
            .encode(&renderer.device, &mut encoder, &source, &target);
        if renderer.queue.submit([encoder.finish()]).is_none() {
            return Err("Frame submission failed".into());
        }
        renderer.queue.present(frame);
        self.configure_next = suboptimal;
        Ok(FrameStatus::Presented)
    }
}
