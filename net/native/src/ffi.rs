//! Stable byte-oriented ABI. SDK bindings never pass Rust objects across FFI.
use crate::{
    CHUNK_BYTES, Client, ClientConfig, ErrorKind, HttpCall, NetError, Read, Request, WebSocketCall,
    WebSocketMessage, WebSocketRequest,
};
use std::{
    cell::RefCell,
    collections::HashMap,
    panic::{AssertUnwindSafe, catch_unwind},
    ptr,
    sync::{Arc, Mutex, OnceLock},
};

const PENDING: i64 = -1;
const FAILURE: i64 = -2;
const MAX_CLIENTS: usize = 64;
const MAX_CALLS: usize = 512;
type Result<T> = std::result::Result<T, NetError>;
struct Call {
    client: u64,
    transport: Arc<HttpCall>,
}
struct Socket {
    client: u64,
    transport: Arc<WebSocketCall>,
}
struct RawSocket {
    client: u64,
    transport: Arc<crate::SocketCall>,
}
struct Tables {
    next: u64,
    clients: HashMap<u64, Arc<Client>>,
    calls: HashMap<u64, Call>,
    sockets: HashMap<u64, Socket>,
    raw: HashMap<u64, RawSocket>,
}
impl Default for Tables {
    fn default() -> Self {
        Self {
            next: 1,
            clients: HashMap::new(),
            calls: HashMap::new(),
            sockets: HashMap::new(),
            raw: HashMap::new(),
        }
    }
}
impl Tables {
    fn id(&mut self) -> Result<u64> {
        if self.next >= i64::MAX as u64 {
            return Err(NetError::new(
                ErrorKind::Limit,
                "Network handle space exhausted",
            ));
        }
        let id = self.next;
        self.next += 1;
        Ok(id)
    }
}
static TABLES: OnceLock<Mutex<Tables>> = OnceLock::new();
thread_local! { static ERROR: RefCell<Vec<u8>> = const { RefCell::new(Vec::new()) }; }
fn tables() -> std::sync::MutexGuard<'static, Tables> {
    TABLES
        .get_or_init(|| Mutex::new(Tables::default()))
        .lock()
        .unwrap_or_else(|e| e.into_inner())
}
fn error(mut value: NetError) -> i64 {
    if value.message.len() > 16 * 1024 {
        let mut end = 16 * 1024;
        while !value.message.is_char_boundary(end) {
            end -= 1;
        }
        value.message.truncate(end);
    }
    let bytes = serde_json::to_vec(&value).unwrap_or_else(|_| {
        b"{\"kind\":\"internal\",\"message\":\"Cannot encode native error\"}".to_vec()
    });
    ERROR.with(|slot| *slot.borrow_mut() = bytes);
    FAILURE
}
fn boundary(operation: impl FnOnce() -> Result<i64>) -> i64 {
    ERROR.with(|slot| slot.borrow_mut().clear());
    match catch_unwind(AssertUnwindSafe(operation)) {
        Ok(Ok(value)) => value,
        Ok(Err(value)) => error(value),
        Err(_) => error(NetError::new(
            ErrorKind::Internal,
            "Network ABI operation panicked",
        )),
    }
}
fn client(id: u64) -> Result<Arc<Client>> {
    tables()
        .clients
        .get(&id)
        .cloned()
        .ok_or_else(|| NetError::new(ErrorKind::Closed, "Network client handle is closed"))
}
fn call(id: u64) -> Result<Arc<HttpCall>> {
    tables()
        .calls
        .get(&id)
        .map(|call| call.transport.clone())
        .ok_or_else(|| NetError::new(ErrorKind::Closed, "HTTP call handle is closed"))
}
fn socket(id: u64) -> Result<Arc<WebSocketCall>> {
    tables()
        .sockets
        .get(&id)
        .map(|s| s.transport.clone())
        .ok_or_else(|| NetError::new(ErrorKind::Closed, "WebSocket handle is closed"))
}
fn raw_socket(id: u64) -> Result<Arc<crate::SocketCall>> {
    tables()
        .raw
        .get(&id)
        .map(|s| s.transport.clone())
        .ok_or_else(|| NetError::new(ErrorKind::Closed, "Socket handle is closed"))
}
unsafe fn input<'a>(pointer: *const u8, length: u64, maximum: usize) -> Result<&'a [u8]> {
    if length > maximum as u64 {
        return Err(NetError::new(
            ErrorKind::Limit,
            "Network ABI input exceeds its byte budget",
        ));
    }
    if length == 0 {
        return Ok(&[]);
    }
    if pointer.is_null() {
        return Err(NetError::invalid("Null network input buffer"));
    }
    Ok(unsafe { std::slice::from_raw_parts(pointer, length as usize) })
}
unsafe fn copy(bytes: &[u8], destination: *mut u8, capacity: u64) -> Result<i64> {
    if capacity < bytes.len() as u64 {
        return Ok(bytes.len() as i64);
    }
    if !bytes.is_empty() {
        if destination.is_null() {
            return Err(NetError::invalid("Null network output buffer"));
        }
        unsafe {
            ptr::copy_nonoverlapping(bytes.as_ptr(), destination, bytes.len());
        }
    }
    Ok(bytes.len() as i64)
}
unsafe fn json<T: serde::Serialize>(
    value: Option<T>,
    destination: *mut u8,
    capacity: u64,
) -> Result<i64> {
    let Some(value) = value else {
        return Ok(0);
    };
    let bytes = serde_json::to_vec(&value)
        .map_err(|_| NetError::new(ErrorKind::Internal, "Cannot encode network metadata"))?;
    unsafe { copy(&bytes, destination, capacity) }
}

#[unsafe(no_mangle)]
pub extern "C" fn nk_net_abi_version() -> u32 {
    1
}

/// Caller provides a writable buffer of at least capacity bytes, or null/zero.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_error_copy_json(destination: *mut u8, capacity: u64) -> i64 {
    // Error retrieval must preserve the error between size query and copy.
    match catch_unwind(AssertUnwindSafe(|| {
        ERROR.with(|slot| unsafe { copy(&slot.borrow(), destination, capacity) })
    })) {
        Ok(Ok(value)) => value,
        _ => FAILURE,
    }
}

/// JSON configuration is borrowed for this call only.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_client_create(data: *const u8, length: u64) -> i64 {
    boundary(|| {
        let bytes = unsafe { input(data, length, 2 * 1024 * 1024)? };
        let config: ClientConfig = serde_json::from_slice(bytes)
            .map_err(|_| NetError::invalid("Invalid network client configuration JSON"))?;
        let mut tables = tables();
        if tables.clients.len() >= MAX_CLIENTS {
            return Err(NetError::new(ErrorKind::Limit, "Too many network clients"));
        }
        let id = tables.id()?;
        let client = Arc::new(Client::open(config)?);
        tables.clients.insert(id, client);
        Ok(id as i64)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_client_state(id: u64) -> i64 {
    boundary(|| Ok(client(id)?.state() as i64))
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_client_set_waker(
    id: u64,
    callback: Option<crate::WakeCallback>,
    data: *mut std::ffi::c_void,
) -> i64 {
    boundary(|| {
        unsafe {
            client(id)?.set_waker(callback, data);
        }
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_client_error_copy_json(
    id: u64,
    destination: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| unsafe { json(client(id)?.error(), destination, capacity) })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_client_close(id: u64) -> i64 {
    boundary(|| {
        Ok(if client(id)?.finish_close() {
            0
        } else {
            PENDING
        })
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_client_release(id: u64) -> i64 {
    boundary(|| {
        let mut tables = tables();
        let Some(client) = tables.clients.get(&id) else {
            return Ok(0);
        };
        if !client.finish_close()
            || tables.calls.values().any(|call| call.client == id)
            || tables.sockets.values().any(|socket| socket.client == id)
            || tables.raw.values().any(|socket| socket.client == id)
        {
            return Ok(PENDING);
        }
        tables.clients.remove(&id);
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_http_start(id: u64, data: *const u8, length: u64) -> i64 {
    boundary(|| {
        let bytes = unsafe { input(data, length, 256 * 1024)? };
        let request: Request = serde_json::from_slice(bytes)
            .map_err(|_| NetError::invalid("Invalid HTTP request JSON"))?;
        let mut tables = tables();
        if tables.calls.len() + tables.sockets.len() + tables.raw.len() >= MAX_CALLS {
            return Err(NetError::new(ErrorKind::Limit, "Too many HTTP handles"));
        }
        // Keep lookup/start/registration atomic against client release.
        let client =
            tables.clients.get(&id).cloned().ok_or_else(|| {
                NetError::new(ErrorKind::Closed, "Network client handle is closed")
            })?;
        let handle = tables.id()?;
        let transport = client.start(request)?;
        tables.calls.insert(
            handle,
            Call {
                client: id,
                transport,
            },
        );
        Ok(handle as i64)
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_http_head_copy_json(
    id: u64,
    destination: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| {
        let call = call(id)?;
        if let Some(head) = call.head() {
            return unsafe { json(Some(head), destination, capacity) };
        }
        if let Some(error) = call.error() {
            return Err(error);
        }
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_http_read(id: u64, destination: *mut u8, capacity: u64) -> i64 {
    boundary(|| {
        let call = call(id)?;
        if capacity == 0 {
            return Ok(0);
        }
        if destination.is_null() || capacity > CHUNK_BYTES as u64 {
            return Err(NetError::invalid("Invalid HTTP read buffer"));
        }
        let bytes = unsafe { std::slice::from_raw_parts_mut(destination, capacity as usize) };
        Ok(match call.try_read(bytes)? {
            Read::Bytes(count) => count as i64,
            Read::Pending => PENDING,
            Read::End => 0,
        })
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_http_write(id: u64, source: *const u8, length: u64) -> i64 {
    boundary(|| {
        let call = call(id)?;
        let bytes = unsafe { input(source, length, CHUNK_BYTES)? };
        if bytes.is_empty() {
            return Ok(0);
        }
        Ok(if call.try_write(bytes)? {
            bytes.len() as i64
        } else {
            PENDING
        })
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_http_finish_upload(id: u64) -> i64 {
    boundary(|| {
        call(id)?.finish_upload();
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_http_cancel(id: u64) -> i64 {
    boundary(|| {
        call(id)?.cancel();
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_http_finished(id: u64) -> i64 {
    boundary(|| Ok(if call(id)?.is_finished() { 1 } else { 0 }))
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_http_release(id: u64) -> i64 {
    boundary(|| {
        let mut tables = tables();
        let Some(call) = tables.calls.get(&id) else {
            return Ok(0);
        };
        if !call.transport.is_finished() {
            return Ok(PENDING);
        }
        call.transport.cancel();
        call.transport.release_slot();
        tables.calls.remove(&id);
        Ok(0)
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_ws_start(id: u64, data: *const u8, length: u64) -> i64 {
    boundary(|| {
        let bytes = unsafe { input(data, length, 256 * 1024)? };
        let request: WebSocketRequest = serde_json::from_slice(bytes)
            .map_err(|_| NetError::invalid("Invalid WebSocket request JSON"))?;
        let mut tables = tables();
        if tables.calls.len() + tables.sockets.len() + tables.raw.len() >= MAX_CALLS {
            return Err(NetError::new(ErrorKind::Limit, "Too many network handles"));
        }
        let parent =
            tables.clients.get(&id).cloned().ok_or_else(|| {
                NetError::new(ErrorKind::Closed, "Network client handle is closed")
            })?;
        let handle = tables.id()?;
        let transport = parent.start_websocket(request)?;
        tables.sockets.insert(
            handle,
            Socket {
                client: id,
                transport,
            },
        );
        Ok(handle as i64)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_ws_state(id: u64) -> i64 {
    boundary(|| Ok(socket(id)?.state() as i64))
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_ws_head_copy_json(
    id: u64,
    destination: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| {
        let socket = socket(id)?;
        if let Some(head) = socket.head() {
            return unsafe { json(Some(head), destination, capacity) };
        }
        if let Some(error) = socket.error() {
            return Err(error);
        }
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_ws_message_info_copy_json(
    id: u64,
    destination: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| {
        let info = socket(id)?
            .message_info()?
            .map(|(kind, length)| serde_json::json!({"kind":kind,"length":length}));
        unsafe { json(info, destination, capacity) }
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_ws_message_read(
    id: u64,
    destination: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| {
        if capacity > 16 * 1024 * 1024 || capacity != 0 && destination.is_null() {
            return Err(NetError::invalid("Invalid WebSocket read buffer"));
        }
        let bytes = if capacity == 0 {
            &mut []
        } else {
            unsafe { std::slice::from_raw_parts_mut(destination, capacity as usize) }
        };
        Ok(socket(id)?
            .copy_message(bytes)?
            .map_or(PENDING, |length| length as i64))
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_ws_send_start(
    id: u64,
    kind: u32,
    source: *const u8,
    length: u64,
) -> i64 {
    boundary(|| {
        let bytes = unsafe { input(source, length, 16 * 1024 * 1024)? };
        let message = match kind {
            1 => WebSocketMessage::Text(
                std::str::from_utf8(bytes)
                    .map_err(|_| NetError::invalid("Invalid WebSocket text UTF-8"))?
                    .into(),
            ),
            2 => WebSocketMessage::Binary(bytes.to_vec()),
            _ => return Err(NetError::invalid("Invalid WebSocket message kind")),
        };
        Ok(if socket(id)?.try_send(&message)? {
            0
        } else {
            PENDING
        })
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_ws_send_finished(id: u64) -> i64 {
    boundary(|| {
        Ok(if socket(id)?.send_finished()? {
            1
        } else {
            PENDING
        })
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_ws_close(
    id: u64,
    code: u32,
    reason: *const u8,
    length: u64,
) -> i64 {
    boundary(|| {
        let bytes = unsafe { input(reason, length, 123)? };
        let text = std::str::from_utf8(bytes)
            .map_err(|_| NetError::invalid("Invalid WebSocket close reason UTF-8"))?;
        let code =
            u16::try_from(code).map_err(|_| NetError::invalid("Invalid WebSocket close code"))?;
        socket(id)?.request_close(code, text)?;
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_ws_abort(id: u64) -> i64 {
    boundary(|| {
        socket(id)?.abort();
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_ws_close_info_copy_json(
    id: u64,
    destination: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| unsafe { json(socket(id)?.close_info(), destination, capacity) })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_ws_finished(id: u64) -> i64 {
    boundary(|| Ok(if socket(id)?.is_finished() { 1 } else { 0 }))
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_ws_release(id: u64) -> i64 {
    boundary(|| {
        let mut tables = tables();
        let Some(socket) = tables.sockets.get(&id) else {
            return Ok(0);
        };
        if !socket.transport.is_finished() {
            return Ok(PENDING);
        }
        socket.transport.abort();
        socket.transport.release_slot();
        tables.sockets.remove(&id);
        Ok(0)
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_socket_open(id: u64, data: *const u8, length: u64) -> i64 {
    boundary(|| {
        let bytes = unsafe { input(data, length, 64 * 1024)? };
        let request: crate::SocketRequest = serde_json::from_slice(bytes)
            .map_err(|_| NetError::invalid("Invalid socket configuration JSON"))?;
        let mut tables = tables();
        if tables.calls.len() + tables.sockets.len() + tables.raw.len() >= MAX_CALLS {
            return Err(NetError::new(ErrorKind::Limit, "Too many network handles"));
        }
        let client =
            tables.clients.get(&id).cloned().ok_or_else(|| {
                NetError::new(ErrorKind::Closed, "Network client handle is closed")
            })?;
        let handle = tables.id()?;
        let transport = client.start_socket(request)?;
        tables.raw.insert(
            handle,
            RawSocket {
                client: id,
                transport,
            },
        );
        Ok(handle as i64)
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_socket_head_copy_json(
    id: u64,
    destination: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| {
        let call = raw_socket(id)?;
        if let Some(head) = call.head() {
            return unsafe { json(Some(head), destination, capacity) };
        }
        if let Some(error) = call.error() {
            return Err(error);
        }
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_socket_cancel(id: u64) -> i64 {
    boundary(|| {
        raw_socket(id)?.cancel();
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_socket_finished(id: u64) -> i64 {
    boundary(|| Ok(if raw_socket(id)?.is_finished() { 1 } else { 0 }))
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_socket_release(id: u64) -> i64 {
    boundary(|| {
        let mut tables = tables();
        let Some(socket) = tables.raw.get(&id) else {
            return Ok(0);
        };
        if !socket.transport.is_finished() {
            return Ok(PENDING);
        }
        socket.transport.cancel();
        socket.transport.release_slot();
        tables.raw.remove(&id);
        Ok(0)
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_tcp_accept(id: u64) -> i64 {
    boundary(|| {
        let mut tables = tables();
        if tables.calls.len() + tables.sockets.len() + tables.raw.len() >= MAX_CALLS {
            return Err(NetError::new(ErrorKind::Limit, "Too many network handles"));
        }
        let listener = tables
            .raw
            .get(&id)
            .ok_or_else(|| NetError::new(ErrorKind::Closed, "TCP listener handle is closed"))?;
        let parent = listener.client;
        let client =
            tables.clients.get(&parent).cloned().ok_or_else(|| {
                NetError::new(ErrorKind::Closed, "Network client handle is closed")
            })?;
        // Allocate the monotonic ID before consuming a peer so exhaustion cannot lose it.
        let handle = tables.id()?;
        let transport = match client
            .accept_socket(&tables.raw.get(&id).expect("looked up listener").transport)?
        {
            Some(call) => call,
            None => return Ok(PENDING),
        };
        tables.raw.insert(
            handle,
            RawSocket {
                client: parent,
                transport,
            },
        );
        Ok(handle as i64)
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_tcp_read(id: u64, destination: *mut u8, capacity: u64) -> i64 {
    boundary(|| {
        let call = raw_socket(id)?;
        if capacity > CHUNK_BYTES as u64 || capacity != 0 && destination.is_null() {
            return Err(NetError::invalid("Invalid TCP read buffer"));
        }
        let bytes = if capacity == 0 {
            &mut []
        } else {
            unsafe { std::slice::from_raw_parts_mut(destination, capacity as usize) }
        };
        Ok(match call.read_tcp(bytes)? {
            Read::Bytes(n) => n as i64,
            Read::Pending => PENDING,
            Read::End => 0,
        })
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_tcp_write(id: u64, source: *const u8, length: u64) -> i64 {
    boundary(|| {
        let bytes = unsafe { input(source, length, CHUNK_BYTES)? };
        Ok(if raw_socket(id)?.write_tcp(bytes)? {
            bytes.len() as i64
        } else {
            PENDING
        })
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_socket_write_finished(id: u64) -> i64 {
    boundary(|| {
        Ok(if raw_socket(id)?.send_finished()? {
            1
        } else {
            PENDING
        })
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_net_tcp_shutdown_output(id: u64) -> i64 {
    boundary(|| {
        Ok(if raw_socket(id)?.shutdown_output()? {
            0
        } else {
            PENDING
        })
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_udp_send(
    id: u64,
    address: *const u8,
    address_length: u64,
    source: *const u8,
    length: u64,
) -> i64 {
    boundary(|| {
        let address: crate::SocketAddress =
            serde_json::from_slice(unsafe { input(address, address_length, 8 * 1024)? })
                .map_err(|_| NetError::invalid("Invalid UDP destination JSON"))?;
        let bytes = unsafe { input(source, length, 65_507)? };
        Ok(if raw_socket(id)?.send_datagram(address, bytes)? {
            0
        } else {
            PENDING
        })
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_udp_message_info_copy_json(
    id: u64,
    destination: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| unsafe { json(raw_socket(id)?.datagram_info()?, destination, capacity) })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_net_udp_message_read(
    id: u64,
    destination: *mut u8,
    capacity: u64,
) -> i64 {
    boundary(|| {
        if capacity > 65_507 || capacity != 0 && destination.is_null() {
            return Err(NetError::invalid("Invalid UDP read buffer"));
        }
        let bytes = if capacity == 0 {
            &mut []
        } else {
            unsafe { std::slice::from_raw_parts_mut(destination, capacity as usize) }
        };
        Ok(raw_socket(id)?
            .read_datagram(bytes)?
            .map_or(PENDING, |n| n as i64))
    })
}
