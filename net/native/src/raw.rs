use crate::http::{Result, Shared, lock};
use crate::{CHUNK_BYTES, ErrorKind, NetError, Read};
use serde::{Deserialize, Serialize};
use socket2::{Domain, Protocol, Socket, Type};
use std::{
    net::{IpAddr, SocketAddr, SocketAddrV6},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream, UdpSocket, lookup_host},
    sync::{OwnedSemaphorePermit, Semaphore, mpsc},
};
use tokio_util::sync::CancellationToken;

const MAX_DATAGRAM: usize = 65_507;

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub struct SocketAddress {
    pub host: String,
    pub port: u16,
    #[serde(default)]
    pub scope_id: u32,
}
impl From<SocketAddr> for SocketAddress {
    fn from(value: SocketAddr) -> Self {
        Self {
            host: value.ip().to_string(),
            port: value.port(),
            scope_id: match value {
                SocketAddr::V6(v) => v.scope_id(),
                _ => 0,
            },
        }
    }
}
impl SocketAddress {
    pub(crate) fn validate(&self, destination: bool) -> Result<()> {
        if self.host.is_empty()
            || self.host.len() > 1024
            || self
                .host
                .chars()
                .any(|c| c <= ' ' || c == '\u{7f}' || "[]/@?#%\\".contains(c))
            || destination && self.port == 0
            || self.scope_id != 0 && !matches!(self.host.parse::<IpAddr>(), Ok(IpAddr::V6(_)))
        {
            return Err(NetError::invalid("Invalid socket host, port or IPv6 scope"));
        }
        Ok(())
    }
    async fn resolve(&self) -> Result<Vec<SocketAddr>> {
        if let Ok(ip) = self.host.parse::<IpAddr>() {
            return Ok(vec![match ip {
                IpAddr::V4(v) => SocketAddr::from((v, self.port)),
                IpAddr::V6(v) => SocketAddr::V6(SocketAddrV6::new(v, self.port, 0, self.scope_id)),
            }]);
        }
        let addresses: Vec<_> = lookup_host((self.host.as_str(), self.port))
            .await
            .map_err(io_error)?
            .collect();
        if addresses.is_empty() {
            return Err(NetError::new(
                ErrorKind::Connection,
                "Socket host has no addresses",
            ));
        }
        Ok(addresses)
    }
}

#[derive(Clone, Copy, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum SocketKind {
    Tcp,
    Listener,
    Udp,
}

#[derive(Clone, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
pub struct SocketRequest {
    pub kind: SocketKind,
    pub address: SocketAddress,
    pub open_timeout_ms: u64,
    pub write_timeout_ms: u64,
    pub maximum_queued_chunks: usize,
    pub maximum_pending_accepts: usize,
    pub maximum_datagram_bytes: usize,
    pub backlog: i32,
    pub no_delay: bool,
    pub reuse_address: bool,
    pub ipv6_only: bool,
    pub broadcast: bool,
}
impl Default for SocketRequest {
    fn default() -> Self {
        Self {
            kind: SocketKind::Tcp,
            address: SocketAddress {
                host: String::new(),
                port: 0,
                scope_id: 0,
            },
            open_timeout_ms: 15_000,
            write_timeout_ms: 15_000,
            maximum_queued_chunks: 4,
            maximum_pending_accepts: 8,
            maximum_datagram_bytes: MAX_DATAGRAM,
            backlog: 128,
            no_delay: true,
            reuse_address: false,
            ipv6_only: true,
            broadcast: false,
        }
    }
}
impl SocketRequest {
    pub(crate) fn validate(&self) -> Result<()> {
        self.address.validate(self.kind == SocketKind::Tcp)?;
        if self.open_timeout_ms == 0
            || self.write_timeout_ms == 0
            || self.open_timeout_ms > 86_400_000
            || self.write_timeout_ms > 86_400_000
            || !(1..=64).contains(&self.maximum_queued_chunks)
            || !(1..=256).contains(&self.maximum_pending_accepts)
            || !(1..=MAX_DATAGRAM).contains(&self.maximum_datagram_bytes)
            || !(1..=4096).contains(&self.backlog)
        {
            return Err(NetError::invalid(
                "Invalid socket timeouts or buffer limits",
            ));
        }
        Ok(())
    }
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SocketHead {
    pub kind: SocketKind,
    pub local: SocketAddress,
    pub peer: Option<SocketAddress>,
}
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DatagramInfo {
    pub peer: SocketAddress,
    pub length: usize,
    pub original_length: usize,
    pub truncated: bool,
}
struct Packet {
    bytes: Vec<u8>,
    datagram: Option<DatagramInfo>,
    _permit: OwnedSemaphorePermit,
}
struct Input {
    receive: mpsc::Receiver<Packet>,
    pending: Option<Packet>,
    offset: usize,
}
pub(crate) enum SocketWrite {
    Bytes(Vec<u8>),
    Shutdown,
    Datagram(SocketAddress, Vec<u8>),
}
struct Output {
    send: mpsc::Sender<SocketWrite>,
    pending: bool,
    result: Option<Result<()>>,
}
pub(crate) struct Channels {
    outgoing: mpsc::Receiver<SocketWrite>,
    incoming: mpsc::Sender<Packet>,
    accepts: mpsc::Sender<TcpStream>,
}
pub struct SocketCall {
    shared: Arc<Shared>,
    cancel: CancellationToken,
    finished: AtomicBool,
    slot_released: AtomicBool,
    input_ended: AtomicBool,
    output_ended: AtomicBool,
    head: Mutex<Option<SocketHead>>,
    error: Mutex<Option<NetError>>,
    input: Mutex<Input>,
    output: Mutex<Output>,
    accepted: Mutex<mpsc::Receiver<TcpStream>>,
    incoming_space: Arc<Semaphore>,
    pub(crate) options: SocketRequest,
    started: Instant,
}
impl SocketCall {
    pub(crate) fn create(shared: Arc<Shared>, options: SocketRequest) -> (Arc<Self>, Channels) {
        let (send, outgoing) = mpsc::channel(1);
        let (incoming, receive) = mpsc::channel(options.maximum_queued_chunks);
        let (accepts, accepted) = mpsc::channel(options.maximum_pending_accepts);
        let call = Arc::new(Self {
            cancel: shared.cancel.child_token(),
            shared,
            finished: AtomicBool::new(false),
            slot_released: AtomicBool::new(false),
            input_ended: AtomicBool::new(false),
            output_ended: AtomicBool::new(false),
            head: Mutex::new(None),
            error: Mutex::new(None),
            input: Mutex::new(Input {
                receive,
                pending: None,
                offset: 0,
            }),
            output: Mutex::new(Output {
                send,
                pending: false,
                result: None,
            }),
            accepted: Mutex::new(accepted),
            incoming_space: Arc::new(Semaphore::new(options.maximum_queued_chunks)),
            options,
            started: Instant::now(),
        });
        (
            call,
            Channels {
                outgoing,
                incoming,
                accepts,
            },
        )
    }
    pub fn head(&self) -> Option<SocketHead> {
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
    }
    pub(crate) async fn cancelled(&self) {
        self.cancel.cancelled().await;
    }
    pub(crate) fn notify(&self) {
        self.shared.notify();
    }
    fn require_kind(&self, kind: SocketKind) -> Result<()> {
        if self.options.kind != kind {
            return Err(NetError::invalid("Wrong socket operation for this handle"));
        }
        Ok(())
    }
    fn next_locked(&self, input: &mut Input) -> Result<bool> {
        if input.pending.is_some() {
            return Ok(true);
        }
        // Snapshot completion before polling so the final queued packet cannot
        // arrive between an Empty result and a later terminal-state check.
        let finished = self.is_finished();
        match input.receive.try_recv() {
            Ok(packet) => {
                input.pending = Some(packet);
                input.offset = 0;
                Ok(true)
            }
            Err(_) if finished => self.error().map_or(Ok(false), Err),
            Err(_) => Ok(false),
        }
    }
    pub fn read_tcp(&self, destination: &mut [u8]) -> Result<Read> {
        self.require_kind(SocketKind::Tcp)?;
        if destination.is_empty() {
            return Ok(Read::Bytes(0));
        }
        let mut input = lock(&self.input);
        let ended = self.input_ended.load(Ordering::Acquire);
        if self.next_locked(&mut input)? {
            let packet = input.pending.as_ref().expect("peeked packet");
            let count = destination.len().min(packet.bytes.len() - input.offset);
            destination[..count].copy_from_slice(&packet.bytes[input.offset..input.offset + count]);
            input.offset += count;
            if input.offset == input.pending.as_ref().expect("peeked packet").bytes.len() {
                input.pending.take();
                input.offset = 0;
            }
            return Ok(Read::Bytes(count));
        }
        Ok(if ended { Read::End } else { Read::Pending })
    }
    pub fn datagram_info(&self) -> Result<Option<DatagramInfo>> {
        self.require_kind(SocketKind::Udp)?;
        let mut input = lock(&self.input);
        if !self.next_locked(&mut input)? {
            return Ok(None);
        }
        Ok(input
            .pending
            .as_ref()
            .and_then(|packet| packet.datagram.clone()))
    }
    pub fn read_datagram(&self, destination: &mut [u8]) -> Result<Option<usize>> {
        self.require_kind(SocketKind::Udp)?;
        let mut input = lock(&self.input);
        if !self.next_locked(&mut input)? {
            return Ok(None);
        }
        let packet = input.pending.as_ref().expect("peeked datagram");
        if destination.len() < packet.bytes.len() {
            return Err(NetError::new(
                ErrorKind::Limit,
                "Datagram output buffer is too small",
            ));
        }
        let length = packet.bytes.len();
        destination[..length].copy_from_slice(&packet.bytes);
        input.pending.take();
        Ok(Some(length))
    }
    fn submit(&self, message: SocketWrite) -> Result<bool> {
        if self.cancel.is_cancelled() || self.is_finished() || self.head().is_none() {
            return Err(self
                .error()
                .unwrap_or_else(|| NetError::new(ErrorKind::Closed, "Socket is not open")));
        }
        let mut output = lock(&self.output);
        if output.pending {
            return Ok(false);
        }
        let sender = output.send.clone();
        match sender.try_reserve() {
            Ok(permit) => {
                output.pending = true;
                output.result = None;
                permit.send(message);
                Ok(true)
            }
            Err(mpsc::error::TrySendError::Full(_)) => Ok(false),
            Err(_) => Err(NetError::new(ErrorKind::Closed, "Socket writer is closed")),
        }
    }
    pub fn write_tcp(&self, bytes: &[u8]) -> Result<bool> {
        self.require_kind(SocketKind::Tcp)?;
        if bytes.len() > CHUNK_BYTES {
            return Err(NetError::new(
                ErrorKind::Limit,
                "TCP write exceeds its chunk limit",
            ));
        }
        if self.output_ended.load(Ordering::Acquire) {
            return Err(NetError::new(ErrorKind::Closed, "TCP output is shut down"));
        }
        self.submit(SocketWrite::Bytes(bytes.to_vec()))
    }
    pub fn shutdown_output(&self) -> Result<bool> {
        self.require_kind(SocketKind::Tcp)?;
        if self.output_ended.load(Ordering::Acquire) {
            return Ok(true);
        }
        self.submit(SocketWrite::Shutdown)
    }
    pub fn send_datagram(&self, peer: SocketAddress, bytes: &[u8]) -> Result<bool> {
        self.require_kind(SocketKind::Udp)?;
        peer.validate(true)?;
        if bytes.len() > MAX_DATAGRAM {
            return Err(NetError::new(
                ErrorKind::Limit,
                "Datagram exceeds its portable size limit",
            ));
        }
        self.submit(SocketWrite::Datagram(peer, bytes.to_vec()))
    }
    pub fn send_finished(&self) -> Result<bool> {
        if self.options.kind == SocketKind::Listener {
            return Err(NetError::invalid("Listener has no writer"));
        }
        let output = lock(&self.output);
        match &output.result {
            Some(Ok(())) => Ok(true),
            Some(Err(error)) => Err(error.clone()),
            None => Ok(false),
        }
    }
    fn sent(&self, result: Result<()>) {
        {
            let mut output = lock(&self.output);
            output.pending = false;
            output.result = Some(result);
        }
        self.notify();
    }
    pub(crate) fn take_accepted(&self) -> Result<Option<TcpStream>> {
        self.require_kind(SocketKind::Listener)?;
        if self.cancel.is_cancelled() {
            return Err(NetError::cancelled());
        }
        let finished = self.is_finished();
        match lock(&self.accepted).try_recv() {
            Ok(stream) => Ok(Some(stream)),
            Err(_) if finished => Err(self
                .error()
                .unwrap_or_else(|| NetError::new(ErrorKind::Closed, "TCP listener is closed"))),
            Err(_) => Ok(None),
        }
    }
    pub(crate) fn belongs_to(&self, shared: &Arc<Shared>) -> bool {
        Arc::ptr_eq(&self.shared, shared)
    }
    pub(crate) fn release_slot(&self) {
        if !self.slot_released.swap(true, Ordering::AcqRel) {
            self.shared.calls.fetch_sub(1, Ordering::AcqRel);
        }
    }
    pub(crate) fn finish(&self, result: Result<()>) {
        let error = result.err();
        *lock(&self.error) = error.clone();
        {
            let mut output = lock(&self.output);
            if output.pending {
                output.pending = false;
                output.result = Some(Err(error.unwrap_or_else(|| {
                    NetError::new(ErrorKind::Closed, "Socket closed before writing")
                })));
            }
        }
        self.finished.store(true, Ordering::Release);
    }
}
impl Drop for SocketCall {
    fn drop(&mut self) {
        self.cancel();
        self.release_slot();
    }
}
pub(crate) struct SocketCompletion(pub Arc<SocketCall>);
impl Drop for SocketCompletion {
    fn drop(&mut self) {
        if !self.0.is_finished() {
            self.0.finish(Err(NetError::new(
                ErrorKind::Internal,
                "Socket worker stopped unexpectedly",
            )));
        }
    }
}

fn io_error(error: std::io::Error) -> NetError {
    let kind = if error.kind() == std::io::ErrorKind::TimedOut {
        ErrorKind::Timeout
    } else {
        ErrorKind::Connection
    };
    NetError::new(kind, format!("Socket I/O failed: {error}"))
}
fn timeout(phase: &str) -> NetError {
    NetError::new(
        ErrorKind::Timeout,
        format!("Socket {phase} deadline exceeded"),
    )
}
fn bind_socket(address: SocketAddr, options: &SocketRequest, udp: bool) -> Result<Socket> {
    let socket = Socket::new(
        Domain::for_address(address),
        if udp { Type::DGRAM } else { Type::STREAM },
        Some(if udp { Protocol::UDP } else { Protocol::TCP }),
    )
    .map_err(io_error)?;
    socket.set_nonblocking(true).map_err(io_error)?;
    socket
        .set_reuse_address(options.reuse_address)
        .map_err(io_error)?;
    if address.is_ipv6() {
        socket.set_only_v6(options.ipv6_only).map_err(io_error)?;
    }
    if udp {
        socket.set_broadcast(options.broadcast).map_err(io_error)?;
    }
    socket.bind(&address.into()).map_err(io_error)?;
    Ok(socket)
}
async fn bind(options: &SocketRequest, udp: bool) -> Result<Socket> {
    let mut last = None;
    for address in options.address.resolve().await? {
        match bind_socket(address, options, udp) {
            Ok(socket) => return Ok(socket),
            Err(error) => last = Some(error),
        }
    }
    Err(last.unwrap_or_else(|| NetError::invalid("No socket bind address")))
}
enum Opened {
    Tcp(TcpStream),
    Listener(TcpListener),
    Udp(UdpSocket),
}
async fn open(options: &SocketRequest) -> Result<Opened> {
    Ok(match options.kind {
        SocketKind::Tcp => Opened::Tcp(
            TcpStream::connect(options.address.resolve().await?.as_slice())
                .await
                .map_err(io_error)?,
        ),
        SocketKind::Listener => {
            let socket = bind(options, false).await?;
            socket.listen(options.backlog).map_err(io_error)?;
            Opened::Listener(TcpListener::from_std(socket.into()).map_err(io_error)?)
        }
        SocketKind::Udp => {
            Opened::Udp(UdpSocket::from_std(bind(options, true).await?.into()).map_err(io_error)?)
        }
    })
}
pub(crate) async fn exchange(
    call: &SocketCall,
    channels: Channels,
    accepted: Option<TcpStream>,
) -> Result<()> {
    let opened = match accepted {
        Some(stream) => Opened::Tcp(stream),
        None => tokio::time::timeout(
            Duration::from_millis(call.options.open_timeout_ms)
                .saturating_sub(call.started.elapsed()),
            open(&call.options),
        )
        .await
        .map_err(|_| timeout("open"))??,
    };
    match opened {
        Opened::Tcp(stream) => {
            stream
                .set_nodelay(call.options.no_delay)
                .map_err(io_error)?;
            *lock(&call.head) = Some(SocketHead {
                kind: SocketKind::Tcp,
                local: stream.local_addr().map_err(io_error)?.into(),
                peer: Some(stream.peer_addr().map_err(io_error)?.into()),
            });
            call.notify();
            tcp(call, stream, channels).await
        }
        Opened::Listener(listener) => {
            *lock(&call.head) = Some(SocketHead {
                kind: SocketKind::Listener,
                local: listener.local_addr().map_err(io_error)?.into(),
                peer: None,
            });
            call.notify();
            loop {
                let permit =
                    channels.accepts.reserve().await.map_err(|_| {
                        NetError::new(ErrorKind::Closed, "TCP accept queue is closed")
                    })?;
                let (stream, _) = listener.accept().await.map_err(io_error)?;
                permit.send(stream);
                call.notify();
            }
        }
        Opened::Udp(socket) => {
            *lock(&call.head) = Some(SocketHead {
                kind: SocketKind::Udp,
                local: socket.local_addr().map_err(io_error)?.into(),
                peer: None,
            });
            call.notify();
            udp(call, socket, channels).await
        }
    }
}
async fn tcp(call: &SocketCall, stream: TcpStream, channels: Channels) -> Result<()> {
    let (mut reader, mut writer) = stream.into_split();
    let Channels {
        incoming,
        mut outgoing,
        ..
    } = channels;
    let read = async {
        let mut bytes = vec![0; CHUNK_BYTES];
        loop {
            let permit = call
                .incoming_space
                .clone()
                .acquire_owned()
                .await
                .map_err(|_| NetError::new(ErrorKind::Closed, "TCP input is closed"))?;
            let n = reader.read(&mut bytes).await.map_err(io_error)?;
            if n == 0 {
                call.input_ended.store(true, Ordering::Release);
                call.notify();
                return Ok(());
            }
            incoming
                .send(Packet {
                    bytes: bytes[..n].to_vec(),
                    datagram: None,
                    _permit: permit,
                })
                .await
                .map_err(|_| NetError::new(ErrorKind::Closed, "TCP reader is closed"))?;
            call.notify();
        }
    };
    let write = async {
        while let Some(message) = outgoing.recv().await {
            let end = matches!(message, SocketWrite::Shutdown);
            let operation = async {
                match message {
                    SocketWrite::Bytes(bytes) => writer.write_all(&bytes).await.map_err(io_error),
                    SocketWrite::Shutdown => writer.shutdown().await.map_err(io_error),
                    _ => Err(NetError::invalid("Datagram command on TCP socket")),
                }
            };
            let result = tokio::time::timeout(
                Duration::from_millis(call.options.write_timeout_ms),
                operation,
            )
            .await
            .unwrap_or_else(|_| Err(timeout("write")));
            if end && result.is_ok() {
                call.output_ended.store(true, Ordering::Release);
            }
            call.sent(result.clone());
            result?;
            if end {
                return Ok(());
            }
        }
        Err(NetError::new(ErrorKind::Closed, "TCP output queue closed"))
    };
    let result: Result<((), ())> = tokio::try_join!(read, write);
    result?;
    Ok(())
}
async fn udp(call: &SocketCall, socket: UdpSocket, channels: Channels) -> Result<()> {
    let Channels {
        incoming,
        mut outgoing,
        ..
    } = channels;
    let local_v4 = socket.local_addr().map_err(io_error)?.is_ipv4();
    let read = udp_read(call, &socket, incoming);
    let write = async {
        while let Some(message) = outgoing.recv().await {
            let operation = async {
                let SocketWrite::Datagram(address, bytes) = message else {
                    return Err(NetError::invalid("TCP command on UDP socket"));
                };
                let mut last = None;
                for mut peer in address.resolve().await? {
                    if let SocketAddr::V4(v4) = peer {
                        if !local_v4 && !call.options.ipv6_only {
                            peer = SocketAddr::V6(SocketAddrV6::new(
                                v4.ip().to_ipv6_mapped(),
                                v4.port(),
                                0,
                                0,
                            ));
                        }
                    }
                    if peer.is_ipv4() != local_v4 {
                        continue;
                    }
                    match socket.send_to(&bytes, peer).await {
                        Ok(n) if n == bytes.len() => return Ok(()),
                        Ok(_) => {
                            return Err(NetError::new(
                                ErrorKind::Transport,
                                "Partial UDP datagram write",
                            ));
                        }
                        Err(error) => last = Some(io_error(error)),
                    }
                }
                Err(last.unwrap_or_else(|| {
                    NetError::invalid("UDP destination has no address matching the bound family")
                }))
            };
            let result = tokio::time::timeout(
                Duration::from_millis(call.options.write_timeout_ms),
                operation,
            )
            .await
            .unwrap_or_else(|_| Err(timeout("write")));
            // A rejected datagram must not prevent receiving or sending a later datagram.
            call.sent(result);
        }
        Err(NetError::new(ErrorKind::Closed, "UDP output queue closed"))
    };
    let result: Result<((), ())> = tokio::try_join!(read, write);
    result?;
    Ok(())
}

async fn udp_read(
    call: &SocketCall,
    socket: &UdpSocket,
    incoming: mpsc::Sender<Packet>,
) -> Result<()> {
    // Receive the whole portable IP datagram before applying the caller's prefix limit.
    // This avoids platform-dependent WSAEMSGSIZE versus silent OS truncation.
    let mut bytes = vec![0; 65_536];
    loop {
        let permit = call
            .incoming_space
            .clone()
            .acquire_owned()
            .await
            .map_err(|_| NetError::new(ErrorKind::Closed, "UDP input is closed"))?;
        let (length, peer) = socket.recv_from(&mut bytes).await.map_err(io_error)?;
        let copied = length.min(call.options.maximum_datagram_bytes);
        let info = DatagramInfo {
            peer: peer.into(),
            length: copied,
            original_length: length,
            truncated: copied < length,
        };
        incoming
            .send(Packet {
                bytes: bytes[..copied].to_vec(),
                datagram: Some(info),
                _permit: permit,
            })
            .await
            .map_err(|_| NetError::new(ErrorKind::Closed, "UDP reader is closed"))?;
        call.notify();
    }
}
