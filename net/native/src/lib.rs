//! Native network transport. Kotlin owns the public API; this crate owns OS I/O.
//! Calls exchange bounded chunks so a slow reader cannot buffer an entire file.

mod http;
pub use http::*;
pub mod ffi;
mod websocket;
pub use websocket::{
    WebSocketCall, WebSocketClose, WebSocketHead, WebSocketMessage, WebSocketRead, WebSocketRequest,
};
