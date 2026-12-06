//! Shared GPU pipelines used by NativeKit's native and browser renderers.

mod pipelines;
mod renderer;

pub use pipelines::{Quad, UiPipelines};
pub use renderer::{Draw, Renderer};
