use crate::http::{Result, Shared, lock};
use crate::{ErrorKind, NetError, Request};
use futures_util::{SinkExt, StreamExt};
use reqwest::{Url, Version, header::HeaderMap};
use serde::{Deserialize, Serialize};
use std::{
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicU32, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::sync::{Notify, OwnedSemaphorePermit, Semaphore, mpsc};
use tokio_tungstenite::{
    WebSocketStream,
    tungstenite::{
        self, Message,
        protocol::{CloseFrame, Role, WebSocketConfig},
    },
};
use tokio_util::sync::CancellationToken;

#[derive(Clone, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
pub struct WebSocketRequest {
    pub url: String,
    pub headers: Vec<(String, String)>,
    pub protocols: Vec<String>,
    pub open_timeout_ms: u64,
    pub write_timeout_ms: u64,
    pub close_timeout_ms: u64,
    pub maximum_message_bytes: usize,
    pub maximum_queued_messages: usize,
}
impl Default for WebSocketRequest {
    fn default() -> Self {
        Self {
            url: String::new(),
            headers: vec![],
            protocols: vec![],
            open_timeout_ms: 15_000,
            write_timeout_ms: 15_000,
            close_timeout_ms: 5_000,
            maximum_message_bytes: 1024 * 1024,
            maximum_queued_messages: 4,
        }
    }
}
pub(crate) struct PreparedSocket {
    request: WebSocketRequest,
    url: Url,
    headers: HeaderMap,
}
fn token(value: &str) -> bool {
    !value.is_empty()
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"!#$%&'*+-.^_`|~".contains(&b))
}
impl WebSocketRequest {
    pub(crate) fn prepare(self) -> Result<PreparedSocket> {
        if self.open_timeout_ms == 0
            || self.write_timeout_ms == 0
            || self.close_timeout_ms == 0
            || !(1..=16 * 1024 * 1024).contains(&self.maximum_message_bytes)
            || !(1..=64).contains(&self.maximum_queued_messages)
            || self.maximum_message_bytes * self.maximum_queued_messages > 64 * 1024 * 1024
            || self.protocols.len() > 32
            || self.protocols.iter().any(|p| p.len() > 256 || !token(p))
            || self
                .protocols
                .iter()
                .enumerate()
                .any(|(i, p)| self.protocols[..i].contains(p))
        {
            return Err(NetError::invalid(
                "Invalid WebSocket limits or subprotocols",
            ));
        }
        if self.url.bytes().any(|b| b <= 32 || b == 127) {
            return Err(NetError::invalid("Invalid WebSocket URL"));
        }
        let mut url =
            Url::parse(&self.url).map_err(|_| NetError::invalid("Invalid WebSocket URL"))?;
        if !url.username().is_empty() || url.password().is_some() {
            return Err(NetError::invalid(
                "WebSocket URL must not contain credentials",
            ));
        }
        let scheme = match url.scheme() {
            "ws" => "http",
            "wss" => "https",
            _ => return Err(NetError::invalid("Expected ws or wss URL")),
        };
        if url.fragment().is_some() {
            return Err(NetError::invalid(
                "WebSocket URL must not contain a fragment",
            ));
        }
        url.set_scheme(scheme)
            .map_err(|_| NetError::invalid("Invalid WebSocket scheme"))?;
        for (name, _) in &self.headers {
            let name = name.to_ascii_lowercase();
            if matches!(name.as_str(), "host" | "connection" | "upgrade")
                || name.starts_with("sec-websocket-")
            {
                return Err(NetError::invalid(
                    "WebSocket handshake headers are SDK-controlled",
                ));
            }
        }
        let wire = Request {
            url: url.to_string(),
            method: "GET".into(),
            headers: self.headers.clone(),
            has_body: false,
            content_length: None,
            raw_response: true,
            reject_redirects: true,
        }
        .prepare()?;
        Ok(PreparedSocket {
            request: self,
            url: wire.url,
            headers: wire.headers,
        })
    }
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WebSocketHead {
    pub protocol: Option<String>,
    pub headers: Vec<(String, String)>,
}
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WebSocketClose {
    pub code: u16,
    pub reason: String,
    pub was_clean: bool,
}
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum WebSocketMessage {
    Text(String),
    Binary(Vec<u8>),
}
impl WebSocketMessage {
    pub fn bytes(&self) -> &[u8] {
        match self {
            Self::Text(s) => s.as_bytes(),
            Self::Binary(b) => b,
        }
    }
    pub fn kind(&self) -> u32 {
        match self {
            Self::Text(_) => 1,
            Self::Binary(_) => 2,
        }
    }
}
pub enum WebSocketRead {
    Message(WebSocketMessage),
    Pending,
    End,
}
pub(crate) struct QueuedMessage {
    message: WebSocketMessage,
    _permit: OwnedSemaphorePermit,
}
struct Output {
    receive: mpsc::Receiver<QueuedMessage>,
    pending: Option<QueuedMessage>,
}
struct SendState {
    sender: mpsc::Sender<WebSocketMessage>,
    pending: bool,
    result: Option<Result<()>>,
}

pub struct WebSocketCall {
    shared: Arc<Shared>,
    cancel: CancellationToken,
    state: AtomicU32,
    finished: AtomicBool,
    slot_released: AtomicBool,
    started: Instant,
    maximum_message_bytes: usize,
    head: Mutex<Option<WebSocketHead>>,
    error: Mutex<Option<NetError>>,
    close_info: Mutex<Option<WebSocketClose>>,
    close_request: Mutex<Option<CloseFrame>>,
    close_signal: Notify,
    incoming_space: Arc<Semaphore>,
    outgoing: Mutex<SendState>,
    output: Mutex<Output>,
}
impl WebSocketCall {
    pub(crate) fn create(
        shared: Arc<Shared>,
        request: &PreparedSocket,
    ) -> (
        Arc<Self>,
        mpsc::Receiver<WebSocketMessage>,
        mpsc::Sender<QueuedMessage>,
    ) {
        let (send, outgoing) = mpsc::channel(1);
        let (incoming, receive) = mpsc::channel(request.request.maximum_queued_messages);
        let call = Arc::new(Self {
            cancel: shared.cancel.child_token(),
            shared,
            state: AtomicU32::new(0),
            finished: AtomicBool::new(false),
            slot_released: AtomicBool::new(false),
            started: Instant::now(),
            maximum_message_bytes: request.request.maximum_message_bytes,
            head: Mutex::new(None),
            error: Mutex::new(None),
            close_info: Mutex::new(None),
            close_request: Mutex::new(None),
            close_signal: Notify::new(),
            incoming_space: Arc::new(Semaphore::new(request.request.maximum_queued_messages)),
            outgoing: Mutex::new(SendState {
                sender: send,
                pending: false,
                result: None,
            }),
            output: Mutex::new(Output {
                receive,
                pending: None,
            }),
        });
        (call, outgoing, incoming)
    }
    pub fn state(&self) -> u32 {
        self.state.load(Ordering::Acquire)
    }
    pub fn is_finished(&self) -> bool {
        self.finished.load(Ordering::Acquire)
    }
    pub fn head(&self) -> Option<WebSocketHead> {
        lock(&self.head).clone()
    }
    pub fn error(&self) -> Option<NetError> {
        lock(&self.error).clone()
    }
    pub fn close_info(&self) -> Option<WebSocketClose> {
        lock(&self.close_info).clone()
    }
    pub fn abort(&self) {
        self.cancel.cancel();
        self.state
            .compare_exchange(1, 2, Ordering::AcqRel, Ordering::Acquire)
            .ok();
    }
    pub(crate) async fn cancelled(&self) {
        self.cancel.cancelled().await;
    }
    pub(crate) fn notify(&self) {
        self.shared.notify();
    }
    pub fn request_close(&self, code: u16, reason: &str) -> Result<()> {
        if (code != 1000 && !(3000..=4999).contains(&code)) || reason.len() > 123 {
            return Err(NetError::invalid(
                "Invalid portable WebSocket close code or reason",
            ));
        }
        if self.is_finished() {
            return Ok(());
        }
        let mut request = lock(&self.close_request);
        if request.is_none() {
            *request = Some(CloseFrame {
                code: code.into(),
                reason: reason.into(),
            });
            self.state.store(2, Ordering::Release);
            if self.head().is_none() {
                self.cancel.cancel();
            }
            self.close_signal.notify_one();
        }
        Ok(())
    }
    pub fn try_send(&self, message: &WebSocketMessage) -> Result<bool> {
        if self.state() != 1 || self.cancel.is_cancelled() {
            return Err(self
                .error()
                .unwrap_or_else(|| NetError::new(ErrorKind::Closed, "WebSocket is not open")));
        }
        if message.bytes().len() > self.maximum_message_bytes {
            return Err(NetError::new(
                ErrorKind::Limit,
                "WebSocket message exceeds its byte limit",
            ));
        }
        let mut state = lock(&self.outgoing);
        if state.pending {
            return Ok(false);
        }
        let sender = state.sender.clone();
        match sender.try_reserve() {
            Ok(permit) => {
                state.pending = true;
                state.result = None;
                permit.send(message.clone());
                Ok(true)
            }
            Err(mpsc::error::TrySendError::Full(_)) => Ok(false),
            Err(mpsc::error::TrySendError::Closed(_)) => Err(NetError::new(
                ErrorKind::Closed,
                "WebSocket writer is closed",
            )),
        }
    }
    /// False while a previously accepted send is still being flushed.
    pub fn send_finished(&self) -> Result<bool> {
        let state = lock(&self.outgoing);
        match &state.result {
            Some(Ok(())) => Ok(true),
            Some(Err(e)) => Err(e.clone()),
            None => Ok(false),
        }
    }
    fn sent(&self, result: Result<()>) {
        let mut state = lock(&self.outgoing);
        state.pending = false;
        state.result = Some(result);
    }
    fn next_locked(&self, output: &mut Output) -> Result<bool> {
        if output.pending.is_some() {
            return Ok(true);
        }
        let finished = self.is_finished();
        match output.receive.try_recv() {
            Ok(message) => {
                output.pending = Some(message);
                Ok(true)
            }
            Err(_) if finished => self.error().map_or(Ok(false), Err),
            Err(_) => Ok(false),
        }
    }
    /// Peeking and copying require a single logical consumer, as on the Kotlin receive API.
    pub fn message_info(&self) -> Result<Option<(u32, usize)>> {
        let mut output = lock(&self.output);
        if !self.next_locked(&mut output)? {
            return Ok(None);
        }
        Ok(output
            .pending
            .as_ref()
            .map(|queued| (queued.message.kind(), queued.message.bytes().len())))
    }
    pub fn copy_message(&self, destination: &mut [u8]) -> Result<Option<usize>> {
        let mut output = lock(&self.output);
        if !self.next_locked(&mut output)? {
            return Ok(None);
        }
        let message = &output.pending.as_ref().expect("peeked message").message;
        if destination.len() < message.bytes().len() {
            return Err(NetError::new(
                ErrorKind::Limit,
                "WebSocket output buffer is too small",
            ));
        }
        let length = message.bytes().len();
        destination[..length].copy_from_slice(message.bytes());
        output.pending.take();
        Ok(Some(length))
    }
    pub fn try_receive(&self) -> Result<WebSocketRead> {
        let mut output = lock(&self.output);
        let finished = self.is_finished();
        if self.next_locked(&mut output)? {
            return Ok(WebSocketRead::Message(
                output.pending.take().expect("peeked message").message,
            ));
        }
        Ok(if finished {
            WebSocketRead::End
        } else {
            WebSocketRead::Pending
        })
    }
    pub(crate) fn release_slot(&self) {
        if !self.slot_released.swap(true, Ordering::AcqRel) {
            self.shared.calls.fetch_sub(1, Ordering::AcqRel);
        }
    }
    pub(crate) fn finish(&self, result: Result<()>) {
        let error = result.err();
        if let Some(error) = &error {
            *lock(&self.error) = Some(error.clone());
        }
        {
            let mut sending = lock(&self.outgoing);
            if sending.pending {
                sending.pending = false;
                sending.result = Some(Err(error.clone().unwrap_or_else(|| {
                    NetError::new(ErrorKind::Closed, "WebSocket closed before sending")
                })));
            }
        }
        {
            let mut close = lock(&self.close_info);
            match close.as_mut() {
                Some(info) => info.was_clean = error.is_none(),
                None => {
                    *close = Some(WebSocketClose {
                        code: 1006,
                        reason: String::new(),
                        was_clean: false,
                    })
                }
            }
        }
        self.state.store(
            if error
                .as_ref()
                .is_some_and(|e| e.kind != ErrorKind::Cancelled)
            {
                4
            } else {
                3
            },
            Ordering::Release,
        );
        self.finished.store(true, Ordering::Release);
    }
}
impl Drop for WebSocketCall {
    fn drop(&mut self) {
        self.cancel.cancel();
        self.release_slot();
    }
}
pub(crate) struct SocketCompletion(pub Arc<WebSocketCall>);
impl Drop for SocketCompletion {
    fn drop(&mut self) {
        if !self.0.is_finished() {
            self.0.finish(Err(NetError::new(
                ErrorKind::Internal,
                "WebSocket task did not finish",
            )));
        }
    }
}

fn protocol_error(error: tungstenite::Error) -> NetError {
    let kind = if matches!(error, tungstenite::Error::Capacity(_)) {
        ErrorKind::Limit
    } else {
        ErrorKind::Transport
    };
    NetError::new(kind, error.to_string())
}
fn timed_out(message: &str) -> NetError {
    NetError::new(ErrorKind::Timeout, message)
}
fn header<'a>(headers: &'a HeaderMap, name: &str) -> Option<&'a str> {
    let mut values = headers.get_all(name).iter();
    let value = values.next()?.to_str().ok()?;
    if values.next().is_some() {
        None
    } else {
        Some(value.trim())
    }
}
pub(crate) async fn exchange(
    call: &WebSocketCall,
    client: reqwest::Client,
    request: PreparedSocket,
    mut outgoing: mpsc::Receiver<WebSocketMessage>,
    incoming: mpsc::Sender<QueuedMessage>,
) -> Result<()> {
    let options = request.request;
    let key = tungstenite::handshake::client::generate_key();
    let mut builder = client
        .get(request.url)
        .version(Version::HTTP_11)
        .headers(request.headers)
        .header("Connection", "Upgrade")
        .header("Upgrade", "websocket")
        .header("Sec-WebSocket-Key", &key)
        .header("Sec-WebSocket-Version", "13");
    if !options.protocols.is_empty() {
        builder = builder.header("Sec-WebSocket-Protocol", options.protocols.join(", "));
    }
    let open = async {
        let response = builder.send().await.map_err(NetError::from)?;
        if response.status() != 101 {
            return Err(NetError::status(response.status().as_u16()));
        }
        let headers = response.headers();
        if !header(headers, "upgrade").is_some_and(|value| value.eq_ignore_ascii_case("websocket"))
            || !header(headers, "connection").is_some_and(|value| {
                value
                    .split(',')
                    .any(|p| p.trim().eq_ignore_ascii_case("upgrade"))
            })
            || header(headers, "sec-websocket-accept")
                != Some(tungstenite::handshake::derive_accept_key(key.as_bytes()).as_str())
            || headers.contains_key("sec-websocket-extensions")
        {
            return Err(NetError::new(
                ErrorKind::Transport,
                "Invalid WebSocket upgrade response",
            ));
        }
        let protocol = header(headers, "sec-websocket-protocol").map(str::to_owned);
        if protocol
            .as_ref()
            .is_some_and(|p| !options.protocols.contains(p))
        {
            return Err(NetError::new(
                ErrorKind::Transport,
                "Server selected an unrequested WebSocket protocol",
            ));
        }
        let head = WebSocketHead {
            protocol,
            headers: headers
                .iter()
                .map(|(k, v)| {
                    (
                        k.as_str().to_string(),
                        v.as_bytes().iter().map(|b| char::from(*b)).collect(),
                    )
                })
                .collect(),
        };
        if serde_json::to_vec(&head)
            .map_err(|_| NetError::new(ErrorKind::Internal, "Cannot encode WebSocket metadata"))?
            .len()
            > 64 * 1024
        {
            return Err(NetError::new(
                ErrorKind::Limit,
                "WebSocket metadata exceeds its byte limit",
            ));
        }
        let stream = response.upgrade().await.map_err(NetError::from)?;
        Ok((head, stream))
    };
    let (head, stream) = tokio::time::timeout(
        Duration::from_millis(options.open_timeout_ms).saturating_sub(call.started.elapsed()),
        open,
    )
    .await
    .map_err(|_| timed_out("WebSocket opening deadline exceeded"))??;
    let config = WebSocketConfig::default()
        .read_buffer_size(16 * 1024)
        .write_buffer_size(0)
        .max_write_buffer_size(options.maximum_message_bytes + 64 * 1024)
        .max_message_size(Some(options.maximum_message_bytes))
        .max_frame_size(Some(options.maximum_message_bytes.max(125)));
    let mut socket = WebSocketStream::from_raw_socket(stream, Role::Client, Some(config)).await;
    *lock(&call.head) = Some(head);
    call.state
        .compare_exchange(0, 1, Ordering::AcqRel, Ordering::Acquire)
        .ok();
    call.notify();
    let write_timeout = Duration::from_millis(options.write_timeout_ms);
    let mut closing_deadline: Option<tokio::time::Instant> = None;
    loop {
        if closing_deadline.is_none() {
            let close = lock(&call.close_request).take();
            if let Some(close) = close {
                closing_deadline = Some(
                    tokio::time::Instant::now() + Duration::from_millis(options.close_timeout_ms),
                );
                tokio::time::timeout(
                    write_timeout.min(Duration::from_millis(options.close_timeout_ms)),
                    socket.send(Message::Close(Some(close))),
                )
                .await
                .map_err(|_| timed_out("WebSocket close write deadline exceeded"))?
                .map_err(protocol_error)?;
            }
        }
        let capacity = call.incoming_space.available_permits() > 0;
        tokio::select! {
            biased;
            _ = async { if let Some(deadline) = closing_deadline { tokio::time::sleep_until(deadline).await; }
                else { std::future::pending::<()>().await; } } => return Err(timed_out("WebSocket closing deadline exceeded")),
            _ = call.close_signal.notified(), if closing_deadline.is_none() => {},
            send = outgoing.recv(), if closing_deadline.is_none() => {
                let Some(message) = send else { return Err(NetError::new(ErrorKind::Closed, "WebSocket writer ended")); };
                let message = match message { WebSocketMessage::Text(t) => Message::Text(t.into()), WebSocketMessage::Binary(b) => Message::Binary(b.into()) };
                let result = tokio::time::timeout(write_timeout, socket.send(message)).await
                    .map_err(|_| timed_out("WebSocket send deadline exceeded"))?.map_err(protocol_error);
                call.sent(result.clone()); call.notify(); result?;
            },
            _ = call.incoming_space.acquire(), if !capacity && closing_deadline.is_none() => {},
            next = socket.next(), if capacity || closing_deadline.is_some() => {
                match next {
                    Some(Ok(Message::Text(text))) => if closing_deadline.is_none() {
                        let permit = call.incoming_space.clone().try_acquire_owned().map_err(|_| NetError::new(ErrorKind::Internal, "WebSocket queue reservation failed"))?;
                        incoming.try_send(QueuedMessage { message: WebSocketMessage::Text(text.to_string()), _permit: permit }).map_err(|_| NetError::new(ErrorKind::Closed, "WebSocket receiver is closed"))?;
                        call.notify();
                    },
                    Some(Ok(Message::Binary(bytes))) => if closing_deadline.is_none() {
                        let permit = call.incoming_space.clone().try_acquire_owned().map_err(|_| NetError::new(ErrorKind::Internal, "WebSocket queue reservation failed"))?;
                        incoming.try_send(QueuedMessage { message: WebSocketMessage::Binary(bytes.to_vec()), _permit: permit }).map_err(|_| NetError::new(ErrorKind::Closed, "WebSocket receiver is closed"))?;
                        call.notify();
                    },
                    Some(Ok(Message::Close(close))) => {
                        *lock(&call.close_info) = Some(close.map_or(WebSocketClose { code: 1005, reason: String::new(), was_clean: false },
                            |f| WebSocketClose { code: f.code.into(), reason: f.reason.to_string(), was_clean: false }));
                        call.state.store(2, Ordering::Release);
                        match tokio::time::timeout(write_timeout, socket.flush()).await.map_err(|_| timed_out("WebSocket close acknowledgement stalled"))? {
                            Ok(()) | Err(tungstenite::Error::ConnectionClosed) => {},
                            Err(error) => return Err(protocol_error(error)),
                        }
                        // Both close frames are now exchanged. A later TLS/TCP EOF cannot truncate application data.
                        return Ok(());
                    },
                    Some(Ok(Message::Ping(_))) => {
                        tokio::time::timeout(write_timeout, socket.flush()).await.map_err(|_| timed_out("WebSocket pong stalled"))?.map_err(protocol_error)?;
                    },
                    Some(Ok(_)) => {},
                    Some(Err(tungstenite::Error::ConnectionClosed | tungstenite::Error::AlreadyClosed)) | None => return Ok(()),
                    Some(Err(error)) => return Err(protocol_error(error)),
                }
            },
        }
    }
}
