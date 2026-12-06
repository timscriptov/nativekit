//! Font discovery from explicit data, advanced shaping and rasterization shared by native and web hosts.
#[cfg(not(target_arch = "wasm32"))]
mod abi;
mod engine;
#[cfg(not(target_arch = "wasm32"))]
pub use abi::*;
pub use engine::*;
