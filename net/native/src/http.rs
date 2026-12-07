use reqwest::{
    Method, Url,
    header::{HeaderMap, HeaderName, HeaderValue},
    redirect::Policy,
};
use serde::{Deserialize, Serialize};
use std::{
    io::Cursor,
    panic::{AssertUnwindSafe, catch_unwind},
    sync::{
        Arc, Mutex, MutexGuard,
        atomic::{AtomicBool, AtomicU32, AtomicUsize, Ordering},
    },
    thread::{self, JoinHandle},
    time::Duration,
};
use tokio::{sync::mpsc, task::JoinSet};
use tokio_stream::wrappers::ReceiverStream;
use tokio_util::sync::CancellationToken;

pub type WakeCallback = unsafe extern "C" fn(*mut std::ffi::c_void);
#[derive(Clone, Copy)]
struct Wake {
    callback: WakeCallback,
    data: *mut std::ffi::c_void,
}
// Registration requires thread-safe callbacks and live userdata until worker join.
unsafe impl Send for Wake {}
unsafe impl Sync for Wake {}

pub const CHUNK_BYTES: usize = 64 * 1024;
const WINDOW_CHUNKS: usize = 4;
const MAX_METADATA: usize = 64 * 1024;

#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum ErrorKind {
    InvalidRequest,
    Timeout,
    Tls,
    Redirect,
    Connection,
    Transport,
    Cancelled,
    Closed,
    Limit,
    Internal,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct NetError {
    pub kind: ErrorKind,
    pub message: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub http_status: Option<u16>,
}
impl NetError {
    pub(crate) fn new(kind: ErrorKind, message: impl Into<String>) -> Self {
        Self {
            kind,
            message: message.into(),
            http_status: None,
        }
    }
    pub(crate) fn cancelled() -> Self {
        Self::new(ErrorKind::Cancelled, "Network operation was cancelled")
    }
    pub(crate) fn invalid(message: impl Into<String>) -> Self {
        Self::new(ErrorKind::InvalidRequest, message)
    }
    pub(crate) fn status(status: u16) -> Self {
        Self {
            kind: ErrorKind::Transport,
            message: format!("WebSocket upgrade returned HTTP {status}"),
            http_status: Some(status),
        }
    }
}
impl From<reqwest::Error> for NetError {
    fn from(error: reqwest::Error) -> Self {
        let mut causes: Vec<&(dyn std::error::Error + 'static)> = vec![&error];
        let mut tls = false;
        // Connectors nest io::Error wrappers; io::Error::source can skip the
        // boxed value itself. Inspect get_ref as well to retain TLS identity.
        for _ in 0..64 {
            let Some(value) = causes.pop() else {
                break;
            };
            if value.is::<rustls::Error>() {
                tls = true;
                break;
            }
            if let Some(inner) = value
                .downcast_ref::<std::io::Error>()
                .and_then(std::io::Error::get_ref)
            {
                causes.push(inner);
            }
            if let Some(source) = value.source() {
                causes.push(source);
            }
        }
        let kind = if error.is_timeout() {
            ErrorKind::Timeout
        } else if error.is_builder() {
            ErrorKind::InvalidRequest
        } else if error.is_redirect() {
            ErrorKind::Redirect
        } else if tls {
            ErrorKind::Tls
        } else if error.is_connect() {
            ErrorKind::Connection
        } else {
            ErrorKind::Transport
        };
        let http_status = error.status().map(|status| status.as_u16());
        Self {
            kind,
            message: error.without_url().to_string(),
            http_status,
        }
    }
}
pub(crate) type Result<T> = std::result::Result<T, NetError>;
pub(crate) fn lock<T>(value: &Mutex<T>) -> MutexGuard<'_, T> {
    value.lock().unwrap_or_else(|e| e.into_inner())
}

#[derive(Clone, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
pub struct ClientConfig {
    pub connect_timeout_ms: u64,
    pub header_timeout_ms: Option<u64>,
    pub read_timeout_ms: u64,
    pub call_timeout_ms: Option<u64>,
    pub maximum_redirects: usize,
    pub maximum_calls: usize,
    pub system_proxy: bool,
    pub proxy: Option<String>,
    pub additional_root_pem: Vec<String>,
}
impl Default for ClientConfig {
    fn default() -> Self {
        Self {
            connect_timeout_ms: 15_000,
            header_timeout_ms: None,
            read_timeout_ms: 60_000,
            call_timeout_ms: None,
            maximum_redirects: 10,
            maximum_calls: 32,
            system_proxy: true,
            proxy: None,
            additional_root_pem: vec![],
        }
    }
}
impl ClientConfig {
    fn validate(&self) -> Result<()> {
        if !(1..=256).contains(&self.maximum_calls)
            || self.maximum_redirects > 32
            || self.connect_timeout_ms == 0
            || self.header_timeout_ms == Some(0)
            || self.read_timeout_ms == 0
            || self.call_timeout_ms == Some(0)
        {
            return Err(NetError::invalid("Invalid network limits or timeout"));
        }
        if self
            .additional_root_pem
            .iter()
            .map(String::len)
            .sum::<usize>()
            > 1024 * 1024
        {
            return Err(NetError::new(
                ErrorKind::Limit,
                "TLS roots exceed their byte budget",
            ));
        }
        Ok(())
    }
    fn transport(&self, raw: bool) -> Result<reqwest::Client> {
        let mut roots = rustls::RootCertStore {
            roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
        };
        for pem in &self.additional_root_pem {
            let certificates = rustls_pemfile::certs(&mut Cursor::new(pem.as_bytes()))
                .collect::<std::result::Result<Vec<_>, _>>()
                .map_err(|_| NetError::invalid("Invalid PEM root certificate"))?;
            if certificates.is_empty() {
                return Err(NetError::invalid("Empty PEM root certificate"));
            }
            for certificate in certificates {
                roots
                    .add(certificate)
                    .map_err(|_| NetError::invalid("Invalid TLS root certificate"))?;
            }
        }
        let tls = rustls::ClientConfig::builder_with_provider(Arc::new(
            rustls::crypto::aws_lc_rs::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .map_err(|_| NetError::invalid("Invalid TLS protocol configuration"))?
        .with_root_certificates(roots)
        .with_no_client_auth();
        let limit = self.maximum_redirects;
        let redirects = if limit == 0 {
            Policy::none()
        } else {
            Policy::custom(move |attempt| {
                if attempt.previous().len() > limit {
                    return attempt.error("Redirect limit exceeded");
                }
                if attempt
                    .previous()
                    .last()
                    .is_some_and(|url| url.scheme() == "https")
                    && attempt.url().scheme() != "https"
                {
                    return attempt.error("HTTPS redirect would downgrade transport");
                }
                attempt.follow()
            })
        };
        let mut builder = reqwest::Client::builder()
            .tls_backend_preconfigured(tls)
            .connect_timeout(Duration::from_millis(self.connect_timeout_ms))
            .pool_max_idle_per_host(4)
            .pool_idle_timeout(Duration::from_secs(30))
            .redirect(redirects);
        if let Some(timeout) = self.call_timeout_ms {
            builder = builder.timeout(Duration::from_millis(timeout));
        }
        if !self.system_proxy || self.proxy.is_some() {
            builder = builder.no_proxy();
        }
        if let Some(proxy) = &self.proxy {
            builder = builder.proxy(reqwest::Proxy::all(proxy).map_err(NetError::from)?);
        }
        if raw {
            builder = builder.no_gzip().no_brotli().no_deflate().no_zstd();
        }
        builder.build().map_err(NetError::from)
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub struct Request {
    pub method: String,
    pub url: String,
    #[serde(default)]
    pub headers: Vec<(String, String)>,
    #[serde(default)]
    pub has_body: bool,
    #[serde(default)]
    pub content_length: Option<u64>,
    #[serde(default)]
    pub raw_response: bool,
    #[serde(default)]
    pub reject_redirects: bool,
}
pub(crate) struct PreparedRequest {
    method: Method,
    pub(crate) url: Url,
    pub(crate) headers: HeaderMap,
    has_body: bool,
    raw: bool,
    reject_redirects: bool,
}
impl Request {
    pub(crate) fn prepare(self) -> Result<PreparedRequest> {
        if self.url.len() > 32 * 1024
            || self
                .headers
                .iter()
                .map(|(n, v)| n.len() + v.len())
                .sum::<usize>()
                > MAX_METADATA
        {
            return Err(NetError::new(
                ErrorKind::Limit,
                "Request metadata exceeds its byte budget",
            ));
        }
        let method = Method::from_bytes(self.method.as_bytes())
            .map_err(|_| NetError::invalid("Invalid HTTP method"))?;
        let url = Url::parse(&self.url).map_err(|_| NetError::invalid("Invalid HTTP URL"))?;
        if self.url.bytes().any(|b| b <= 32 || b == 127)
            || !url.username().is_empty()
            || url.password().is_some()
        {
            return Err(NetError::invalid(
                "HTTP URL must not contain credentials or control characters",
            ));
        }
        if !matches!(url.scheme(), "http" | "https") {
            return Err(NetError::invalid("HTTP requires an http or https URL"));
        }
        if !self.has_body && self.content_length.is_some_and(|n| n != 0) {
            return Err(NetError::invalid("Content length requires a request body"));
        }
        let mut headers = HeaderMap::new();
        for (name, value) in self.headers {
            let name = HeaderName::from_bytes(name.as_bytes())
                .map_err(|_| NetError::invalid("Invalid HTTP header name"))?;
            // HTTP field values use byte strings, matching browser Headers semantics.
            let value = value
                .chars()
                .map(|c| u8::try_from(c as u32))
                .collect::<std::result::Result<Vec<_>, _>>()
                .map_err(|_| NetError::invalid("HTTP header value is not a byte string"))?;
            let value = HeaderValue::from_bytes(&value)
                .map_err(|_| NetError::invalid("Invalid HTTP header value"))?;
            if name == reqwest::header::TRANSFER_ENCODING || name == reqwest::header::CONTENT_LENGTH
            {
                return Err(NetError::invalid(
                    "Body framing is controlled by contentLength",
                ));
            }
            headers.append(name, value);
        }
        if let Some(length) = self.content_length {
            headers.insert(reqwest::header::CONTENT_LENGTH, HeaderValue::from(length));
        }
        Ok(PreparedRequest {
            method,
            url,
            headers,
            has_body: self.has_body,
            raw: self.raw_response,
            reject_redirects: self.reject_redirects,
        })
    }
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ResponseHead {
    pub status: u16,
    pub url: String,
    pub headers: Vec<(String, String)>,
}

pub(crate) struct Shared {
    state: AtomicU32,
    error: Mutex<Option<NetError>>,
    pub(crate) cancel: CancellationToken,
    pub(crate) calls: AtomicUsize,
    maximum_calls: usize,
    call_timeout: Option<Duration>,
    wake: Mutex<Option<Wake>>,
}
impl Shared {
    pub(crate) fn notify(&self) {
        // Never hold a Rust lock while the managed runtime processes a wakeup.
        let callback = *lock(&self.wake);
        if let Some(wake) = callback {
            unsafe {
                (wake.callback)(wake.data);
            }
        }
    }
}
enum Command {
    Start(
        CallCompletion,
        PreparedRequest,
        mpsc::Receiver<Vec<u8>>,
        mpsc::Sender<Vec<u8>>,
    ),
    WebSocket(
        crate::websocket::SocketCompletion,
        crate::websocket::PreparedSocket,
        mpsc::Receiver<crate::WebSocketMessage>,
        mpsc::Sender<crate::websocket::QueuedMessage>,
    ),
    Socket(
        crate::raw::SocketCompletion,
        crate::raw::Channels,
        Option<tokio::net::TcpStream>,
    ),
}

pub struct Client {
    shared: Arc<Shared>,
    commands: mpsc::Sender<Command>,
    worker: Mutex<Option<JoinHandle<()>>>,
}
impl Client {
    /// Callback userdata stays live until finish_close returns true.
    pub(crate) unsafe fn set_waker(
        &self,
        callback: Option<WakeCallback>,
        data: *mut std::ffi::c_void,
    ) {
        *lock(&self.shared.wake) = callback.map(|callback| Wake { callback, data });
    }
    /// State: 0 booting, 1 ready, 2 closing, 3 closed, 4 startup/runtime failure.
    pub fn state(&self) -> u32 {
        self.shared.state.load(Ordering::Acquire)
    }
    pub fn error(&self) -> Option<NetError> {
        lock(&self.shared.error).clone()
    }
    pub fn open(config: ClientConfig) -> Result<Self> {
        config.validate()?;
        let shared = Arc::new(Shared {
            state: AtomicU32::new(0),
            error: Mutex::new(None),
            cancel: CancellationToken::new(),
            calls: AtomicUsize::new(0),
            maximum_calls: config.maximum_calls,
            call_timeout: config.call_timeout_ms.map(Duration::from_millis),
            wake: Mutex::new(None),
        });
        let (commands, receive) = mpsc::channel(config.maximum_calls);
        let state = shared.clone();
        let worker = thread::Builder::new()
            .name("NativeKitNet".into())
            .spawn(move || {
                let result = catch_unwind(AssertUnwindSafe(|| run_worker(&state, receive, config)));
                match result {
                    Ok(Ok(())) => {
                        state.state.store(3, Ordering::Release);
                    }
                    Ok(Err(error)) => {
                        *lock(&state.error) = Some(error);
                        state.state.store(4, Ordering::Release);
                    }
                    Err(_) => {
                        *lock(&state.error) = Some(NetError::new(
                            ErrorKind::Internal,
                            "Network worker panicked",
                        ));
                        state.state.store(4, Ordering::Release);
                    }
                }
                state.cancel.cancel();
                state.notify();
            })
            .map_err(|_| NetError::new(ErrorKind::Internal, "Cannot start network worker"))?;
        Ok(Self {
            shared,
            commands,
            worker: Mutex::new(Some(worker)),
        })
    }
    pub fn start(&self, request: Request) -> Result<Arc<HttpCall>> {
        if self.state() != 1 {
            return Err(self.error().unwrap_or_else(|| {
                NetError::new(ErrorKind::Closed, "Network client is not ready")
            }));
        }
        let request = request.prepare()?;
        self.shared
            .calls
            .fetch_update(Ordering::AcqRel, Ordering::Acquire, |n| {
                (n < self.shared.maximum_calls).then_some(n + 1)
            })
            .map_err(|_| NetError::new(ErrorKind::Limit, "Too many open network calls"))?;
        let (upload, body) = mpsc::channel(WINDOW_CHUNKS);
        let (send, receive) = mpsc::channel(WINDOW_CHUNKS);
        let call = Arc::new(HttpCall {
            shared: self.shared.clone(),
            cancel: self.shared.cancel.child_token(),
            finished: AtomicBool::new(false),
            slot_released: AtomicBool::new(false),
            started: std::time::Instant::now(),
            head: Mutex::new(None),
            error: Mutex::new(None),
            upload: Mutex::new(if request.has_body { Some(upload) } else { None }),
            output: Mutex::new(Output {
                receive,
                pending: Vec::new(),
                offset: 0,
            }),
        });
        self.commands
            .try_send(Command::Start(
                CallCompletion(call.clone()),
                request,
                body,
                send,
            ))
            .map_err(|_| {
                call.finish(Err(NetError::new(
                    ErrorKind::Closed,
                    "Network worker stopped accepting calls",
                )));
                NetError::new(ErrorKind::Closed, "Network worker stopped accepting calls")
            })?;
        Ok(call)
    }
    pub fn cancel(&self) {
        self.shared.cancel.cancel();
        self.shared
            .state
            .compare_exchange(1, 2, Ordering::AcqRel, Ordering::Acquire)
            .ok();
    }
    pub fn start_websocket(
        &self,
        request: crate::WebSocketRequest,
    ) -> Result<Arc<crate::WebSocketCall>> {
        if self.state() != 1 {
            return Err(self.error().unwrap_or_else(|| {
                NetError::new(ErrorKind::Closed, "Network client is not ready")
            }));
        }
        let request = request.prepare()?;
        self.shared
            .calls
            .fetch_update(Ordering::AcqRel, Ordering::Acquire, |n| {
                (n < self.shared.maximum_calls).then_some(n + 1)
            })
            .map_err(|_| NetError::new(ErrorKind::Limit, "Too many open network calls"))?;
        let (call, outgoing, incoming) =
            crate::WebSocketCall::create(self.shared.clone(), &request);
        self.commands
            .try_send(Command::WebSocket(
                crate::websocket::SocketCompletion(call.clone()),
                request,
                outgoing,
                incoming,
            ))
            .map_err(|_| {
                NetError::new(ErrorKind::Closed, "Network worker stopped accepting calls")
            })?;
        Ok(call)
    }
    fn reserve_socket(&self) -> Result<()> {
        if self.state() != 1 {
            return Err(self.error().unwrap_or_else(|| {
                NetError::new(ErrorKind::Closed, "Network client is not ready")
            }));
        }
        self.shared
            .calls
            .fetch_update(Ordering::AcqRel, Ordering::Acquire, |n| {
                (n < self.shared.maximum_calls).then_some(n + 1)
            })
            .map_err(|_| NetError::new(ErrorKind::Limit, "Too many open network calls"))?;
        Ok(())
    }
    pub fn start_socket(&self, options: crate::SocketRequest) -> Result<Arc<crate::SocketCall>> {
        options.validate()?;
        self.reserve_socket()?;
        let (call, channels) = crate::SocketCall::create(self.shared.clone(), options);
        self.commands
            .try_send(Command::Socket(
                crate::raw::SocketCompletion(call.clone()),
                channels,
                None,
            ))
            .map_err(|_| {
                NetError::new(
                    ErrorKind::Closed,
                    "Network worker stopped accepting sockets",
                )
            })?;
        Ok(call)
    }
    /// Reserve capacity before consuming an accepted peer. Full callers leave it queued.
    pub fn accept_socket(
        &self,
        listener: &crate::SocketCall,
    ) -> Result<Option<Arc<crate::SocketCall>>> {
        if !listener.belongs_to(&self.shared) {
            return Err(NetError::invalid(
                "Listener belongs to another network client",
            ));
        }
        self.reserve_socket()?;
        let stream = match listener.take_accepted() {
            Ok(Some(stream)) => stream,
            other => {
                self.shared.calls.fetch_sub(1, Ordering::AcqRel);
                return other.map(|_| None);
            }
        };
        let mut options = listener.options.clone();
        options.kind = crate::SocketKind::Tcp;
        let (call, channels) = crate::SocketCall::create(self.shared.clone(), options);
        self.commands
            .try_send(Command::Socket(
                crate::raw::SocketCompletion(call.clone()),
                channels,
                Some(stream),
            ))
            .map_err(|_| {
                NetError::new(
                    ErrorKind::Closed,
                    "Network worker stopped accepting sockets",
                )
            })?;
        Ok(Some(call))
    }
    /// Nonblocking close polling: true guarantees that the runtime and its thread stopped.
    pub fn finish_close(&self) -> bool {
        self.cancel();
        let mut worker = lock(&self.worker);
        if worker.as_ref().is_some_and(|thread| !thread.is_finished()) {
            return false;
        }
        if let Some(thread) = worker.take() {
            let _ = thread.join();
        }
        true
    }
}
impl Drop for Client {
    fn drop(&mut self) {
        self.cancel();
    }
}

fn run_worker(
    shared: &Arc<Shared>,
    mut receive: mpsc::Receiver<Command>,
    config: ClientConfig,
) -> Result<()> {
    block_worker_sigpipe()?;
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .max_blocking_threads(1)
        .build()
        .map_err(|_| NetError::new(ErrorKind::Internal, "Cannot create network runtime"))?;
    runtime.block_on(async {
        let decoded = config.transport(false)?;
        let raw = config.transport(true)?;
        let mut socket_config = config.clone();
        socket_config.maximum_redirects = 0;
        socket_config.call_timeout_ms = None;
        let sockets = socket_config.transport(true)?;
        let decoded_no_redirects = socket_config.transport(false)?;
        let header_timeout = config.header_timeout_ms.map(Duration::from_millis);
        let read_timeout = Duration::from_millis(config.read_timeout_ms);
        if shared.cancel.is_cancelled() { return Ok(()); }
        shared.state.store(1, Ordering::Release);
        shared.notify();
        let mut tasks = JoinSet::new();
        loop {
            tokio::select! {
                biased;
                _ = shared.cancel.cancelled() => break,
                _ = tasks.join_next(), if !tasks.is_empty() => { shared.notify(); },
                command = receive.recv() => match command {
                    None => break,
                    Some(Command::Start(completion, request, upload, output)) => {
                        let call = completion.0.clone();
                        let transport = match (request.raw, request.reject_redirects) {
                            (true, false) => raw.clone(),
                            (false, false) => decoded.clone(),
                            (true, true) => sockets.clone(),
                            (false, true) => decoded_no_redirects.clone(),
                        };
                        tasks.spawn(async move {
                            let result = tokio::select! {
                                biased;
                                _ = call.cancel.cancelled() => Err(NetError::cancelled()),
                                result = async {
                                    let exchange = exchange(&call, transport, request, upload, output, header_timeout, read_timeout);
                                    match call.shared.call_timeout {
                                        Some(timeout) => tokio::time::timeout(timeout.saturating_sub(call.started.elapsed()), exchange).await
                                            .unwrap_or_else(|_| Err(NetError::new(ErrorKind::Timeout, "HTTP call deadline exceeded"))),
                                        None => exchange.await,
                                    }
                                } => result,
                            };
                            call.finish(result);
                            call.shared.notify();
                            drop(completion);
                        });
                    }
                    Some(Command::WebSocket(completion, request, outgoing, incoming)) => {
                        let call = completion.0.clone();
                        let transport = sockets.clone();
                        tasks.spawn(async move {
                            let result = tokio::select! {
                                biased;
                                _ = call.cancelled() => Err(NetError::cancelled()),
                                result = crate::websocket::exchange(&call, transport, request, outgoing, incoming) => result,
                            };
                            call.finish(result);
                            call.notify();
                            drop(completion);
                        });
                    }
                    Some(Command::Socket(completion, channels, accepted)) => {
                        let call = completion.0.clone();
                        tasks.spawn(async move {
                            let result = tokio::select! {
                                biased;
                                _ = call.cancelled() => Err(NetError::cancelled()),
                                result = crate::raw::exchange(&call, channels, accepted) => result,
                            };
                            call.finish(result); call.notify(); drop(completion);
                        });
                    }
                }
            }
        }
        shared.cancel.cancel();
        receive.close();
        while let Ok(command) = receive.try_recv() {
            match command {
                Command::Start(completion, _, _, _) => completion.0.finish(Err(NetError::cancelled())),
                Command::WebSocket(completion, _, _, _) => completion.0.finish(Err(NetError::cancelled())),
                Command::Socket(completion, _, _) => completion.0.finish(Err(NetError::cancelled())),
            }
        }
        while tasks.join_next().await.is_some() {}
        Ok(())
    })
}

/// Rust executables normally ignore SIGPIPE, but a foreign host need not. Unix
/// vectored socket writes may raise it before reporting EPIPE. Block only this
/// SDK-owned worker (and its subsequently created helper threads), preserving
/// the application's signal handlers and the caller's mask. Keep it blocked
/// until thread exit: restoring the mask could deliver a pending SIGPIPE.
#[cfg(unix)]
fn block_worker_sigpipe() -> Result<()> {
    let mut signals = std::mem::MaybeUninit::<libc::sigset_t>::uninit();
    unsafe {
        if libc::sigemptyset(signals.as_mut_ptr()) != 0
            || libc::sigaddset(signals.as_mut_ptr(), libc::SIGPIPE) != 0
        {
            return Err(NetError::new(
                ErrorKind::Internal,
                "Cannot configure network worker signals",
            ));
        }
        let code = libc::pthread_sigmask(libc::SIG_BLOCK, signals.as_ptr(), std::ptr::null_mut());
        if code != 0 {
            return Err(NetError::new(
                ErrorKind::Internal,
                format!("Cannot block network worker SIGPIPE: {code}"),
            ));
        }
    }
    Ok(())
}

#[cfg(not(unix))]
fn block_worker_sigpipe() -> Result<()> {
    Ok(())
}

struct Output {
    receive: mpsc::Receiver<Vec<u8>>,
    pending: Vec<u8>,
    offset: usize,
}
pub enum Read {
    Bytes(usize),
    Pending,
    End,
}
pub struct HttpCall {
    shared: Arc<Shared>,
    cancel: CancellationToken,
    finished: AtomicBool,
    slot_released: AtomicBool,
    started: std::time::Instant,
    head: Mutex<Option<ResponseHead>>,
    error: Mutex<Option<NetError>>,
    upload: Mutex<Option<mpsc::Sender<Vec<u8>>>>,
    output: Mutex<Output>,
}
impl HttpCall {
    pub(crate) fn release_slot(&self) {
        if !self.slot_released.swap(true, Ordering::AcqRel) {
            self.shared.calls.fetch_sub(1, Ordering::AcqRel);
        }
    }
    pub fn head(&self) -> Option<ResponseHead> {
        lock(&self.head).clone()
    }
    pub fn error(&self) -> Option<NetError> {
        lock(&self.error).clone()
    }
    pub fn is_finished(&self) -> bool {
        self.finished.load(Ordering::Acquire)
    }
    pub fn cancel(&self) {
        self.cancel.cancel();
        lock(&self.upload).take();
    }
    /// False means backpressure; the caller retains ownership of its chunk.
    pub fn try_write(&self, bytes: &[u8]) -> Result<bool> {
        if self.cancel.is_cancelled() || self.is_finished() {
            return Err(self.error().unwrap_or_else(NetError::cancelled));
        }
        if bytes.is_empty() || bytes.len() > CHUNK_BYTES {
            return Err(NetError::invalid("Invalid upload chunk size"));
        }
        let upload = lock(&self.upload);
        let sender = upload
            .as_ref()
            .ok_or_else(|| NetError::new(ErrorKind::Closed, "Request body is closed"))?;
        match sender.try_reserve() {
            Ok(permit) => {
                permit.send(bytes.to_vec());
                Ok(true)
            }
            Err(mpsc::error::TrySendError::Full(_)) => Ok(false),
            Err(mpsc::error::TrySendError::Closed(_)) => Err(NetError::new(
                ErrorKind::Closed,
                "Request body receiver closed",
            )),
        }
    }
    pub fn finish_upload(&self) {
        lock(&self.upload).take();
    }
    pub fn try_read(&self, destination: &mut [u8]) -> Result<Read> {
        if destination.is_empty() {
            return Ok(Read::Bytes(0));
        }
        if self.cancel.is_cancelled() {
            return Err(NetError::cancelled());
        }
        let mut output = lock(&self.output);
        if output.offset == output.pending.len() {
            match output.receive.try_recv() {
                Ok(bytes) => {
                    output.pending = bytes;
                    output.offset = 0;
                }
                Err(mpsc::error::TryRecvError::Empty) => return Ok(Read::Pending),
                // The sender can drop just before the worker publishes a body error.
                // Do not turn that short interval into a successful EOF.
                Err(mpsc::error::TryRecvError::Disconnected) => {
                    return if self.is_finished() {
                        self.error().map_or(Ok(Read::End), Err)
                    } else {
                        Ok(Read::Pending)
                    };
                }
            }
        }
        let count = destination.len().min(output.pending.len() - output.offset);
        destination[..count].copy_from_slice(&output.pending[output.offset..output.offset + count]);
        output.offset += count;
        Ok(Read::Bytes(count))
    }
    fn finish(&self, result: Result<()>) {
        if let Err(error) = result {
            *lock(&self.error) = Some(error);
        }
        lock(&self.upload).take();
        self.finished.store(true, Ordering::Release);
    }
}
impl Drop for HttpCall {
    fn drop(&mut self) {
        self.cancel.cancel();
        self.release_slot();
    }
}
struct CallCompletion(Arc<HttpCall>);
impl Drop for CallCompletion {
    fn drop(&mut self) {
        if !self.0.is_finished() {
            self.0.finish(Err(NetError::new(
                ErrorKind::Internal,
                "HTTP task did not finish",
            )));
        }
    }
}

async fn exchange(
    call: &HttpCall,
    client: reqwest::Client,
    request: PreparedRequest,
    upload: mpsc::Receiver<Vec<u8>>,
    output: mpsc::Sender<Vec<u8>>,
    header_timeout: Option<Duration>,
    read_timeout: Duration,
) -> Result<()> {
    let mut builder = client
        .request(request.method, request.url)
        .headers(request.headers);
    if request.has_body {
        let shared = call.shared.clone();
        let stream = tokio_stream::StreamExt::map(ReceiverStream::new(upload), move |bytes| {
            shared.notify();
            Ok::<_, std::io::Error>(bytes)
        });
        builder = builder.body(reqwest::Body::wrap_stream(stream));
    }
    let sending = builder.send();
    let mut response = match header_timeout {
        Some(timeout) => tokio::time::timeout(timeout, sending)
            .await
            .map_err(|_| NetError::new(ErrorKind::Timeout, "HTTP response headers timed out"))?,
        None => sending.await,
    }
    .map_err(NetError::from)?;
    if request.reject_redirects && matches!(response.status().as_u16(), 301 | 302 | 303 | 307 | 308)
    {
        return Err(NetError::new(
            ErrorKind::Redirect,
            "HTTP redirect was rejected",
        ));
    }
    let headers: Vec<_> = response
        .headers()
        .iter()
        .map(|(name, value)| {
            (
                name.as_str().to_string(),
                value
                    .as_bytes()
                    .iter()
                    .map(|b| char::from(*b))
                    .collect::<String>(),
            )
        })
        .collect();
    let head = ResponseHead {
        status: response.status().as_u16(),
        url: response.url().to_string(),
        headers,
    };
    if serde_json::to_vec(&head)
        .map_err(|_| NetError::new(ErrorKind::Internal, "Cannot encode response metadata"))?
        .len()
        > MAX_METADATA
    {
        return Err(NetError::new(
            ErrorKind::Limit,
            "Response metadata exceeds its byte budget",
        ));
    }
    *lock(&call.head) = Some(head);
    call.shared.notify();
    while let Some(bytes) = tokio::time::timeout(read_timeout, response.chunk())
        .await
        .map_err(|_| NetError::new(ErrorKind::Timeout, "HTTP response body read timed out"))?
        .map_err(NetError::from)?
    {
        if bytes.len() > 32 * 1024 * 1024 {
            return Err(NetError::new(
                ErrorKind::Limit,
                "Transport chunk exceeds its byte budget",
            ));
        }
        for chunk in bytes.chunks(CHUNK_BYTES) {
            if call.cancel.is_cancelled() {
                return Err(NetError::cancelled());
            }
            output
                .send(chunk.to_vec())
                .await
                .map_err(|_| NetError::cancelled())?;
            call.shared.notify();
        }
    }
    Ok(())
}
