//! Shared GPU pipelines used by NativeKit's native and browser renderers.

mod pipelines;
mod presenter;
mod renderer;

pub use pipelines::{Quad, UiPipelines};
pub use presenter::Presenter;
pub use renderer::{Draw, Renderer};

#[cfg(target_arch = "wasm32")]
pub mod web;

#[cfg(not(target_arch = "wasm32"))]
mod adapter_preference;
#[cfg(not(target_arch = "wasm32"))]
mod native_surface;

#[cfg(not(target_arch = "wasm32"))]
pub mod native;
#[cfg(not(target_arch = "wasm32"))]
pub use native_surface::SurfaceDescriptor;
