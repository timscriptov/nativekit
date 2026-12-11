//! Owned native WebRTC transport. Device/codec bridging belongs to this SDK module, not applications.
//! No logger, telemetry, default signaling endpoint, STUN server or TURN credentials are installed.
mod codecs;
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, VecDeque},
    sync::{
        atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
        Arc, Mutex, OnceLock,
    },
    time::Duration,
};
use tokio::{runtime::Runtime, task::JoinHandle};
use webrtc::{
    api::{
        interceptor_registry::register_default_interceptors, media_engine::MediaEngine, APIBuilder,
    },
    ice_transport::{ice_candidate::RTCIceCandidateInit, ice_server::RTCIceServer},
    interceptor::registry::Registry,
    peer_connection::{
        configuration::RTCConfiguration, offer_answer_options::RTCOfferOptions,
        policy::ice_transport_policy::RTCIceTransportPolicy,
        sdp::session_description::RTCSessionDescription, RTCPeerConnection,
    },
    rtp_transceiver::{
        rtp_codec::{RTCRtpCodecCapability, RTPCodecType}, rtp_sender::RTCRtpSender,
        rtp_transceiver_direction::RTCRtpTransceiverDirection, RTCRtpTransceiver,
        RTCRtpTransceiverInit,
    },
    track::track_local::{track_local_static_sample::TrackLocalStaticSample, TrackLocal},
    util::marshal::Marshal,
};
const MAX_JSON: usize = 1024 * 1024;
const MAX_JOBS: usize = 1024;
const MAX_PACKET: usize = 65535;
const PACKETS: usize = 64;
static NEXT: AtomicU64 = AtomicU64::new(1);
fn next() -> u64 {
    NEXT.fetch_add(1, Ordering::Relaxed)
}
fn executor() -> &'static Runtime {
    static R: OnceLock<Runtime> = OnceLock::new();
    R.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .max_blocking_threads(2)
            .thread_stack_size(1024 * 1024)
            .enable_all()
            .thread_name("nativekit-webrtc")
            .build()
            .expect("WebRTC executor")
    })
}
// dtls 0.17.3 constructs WebPki verifiers with the process-default builder and
// exposes no per-connection provider. Cargo features are additive: Root also
// enables aws_lc_rs, so rustls cannot infer a unique provider from features.
// Install the standalone backend's existing ring choice only when no owner has
// selected a default. install_default is atomic; a racing app/SDK initializer
// wins normally, and we never replace its provider. Net's explicit TLS provider
// is independent of this fallback.
fn ensure_crypto_provider() {
    if rustls::crypto::CryptoProvider::get_default().is_none() {
        let _ = rustls::crypto::ring::default_provider().install_default();
    }
}
fn lock<T>(value: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    value.lock().unwrap_or_else(|e| e.into_inner())
}
#[derive(Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Options {
    maximum_peers: usize,
    maximum_tracks_per_peer: usize,
    event_capacity: usize,
    maximum_encoded_frame_bytes: usize,
    maximum_buffer_bytes: usize,
}
struct Budget {
    used: AtomicUsize,
    maximum: usize,
}
struct Lease {
    budget: Arc<Budget>,
    bytes: usize,
}
impl Drop for Lease {
    fn drop(&mut self) {
        self.budget.used.fetch_sub(self.bytes, Ordering::AcqRel);
    }
}
impl Lease {
    // Codec high-water reservations only grow while the native allocator is alive.
    // Failed growth leaves both the owner's usage and this lease unchanged.
    fn grow(&mut self, bytes: usize) -> Result<()> {
        if bytes > self.bytes {
            self.budget.acquire(bytes - self.bytes)?;
            self.bytes = bytes;
        }
        Ok(())
    }
}
impl Budget {
    fn reserve(self: &Arc<Self>, bytes: usize) -> Result<Lease> {
        self.acquire(bytes)?;
        Ok(Lease {
            budget: self.clone(),
            bytes,
        })
    }
    fn acquire(&self, bytes: usize) -> Result<()> {
        let mut used = self.used.load(Ordering::Acquire);
        loop {
            let next = used
                .checked_add(bytes)
                .filter(|n| *n <= self.maximum)
                .ok_or_else(|| failure("Limit", "WebRTC buffer budget exceeded"))?;
            match self
                .used
                .compare_exchange_weak(used, next, Ordering::AcqRel, Ordering::Acquire)
            {
                Ok(_) => return Ok(()),
                Err(value) => used = value,
            }
        }
    }
}
struct Owner {
    budget: Arc<Budget>,
    options: Options,
    peers: tokio::sync::Mutex<BTreeMap<u64, Arc<Peer>>>,
    closed: AtomicBool,
}
struct Local {
    track: Arc<TrackLocalStaticSample>,
    sender: Arc<RTCRtpSender>,
    enabled: AtomicBool,
    codec: Mutex<Option<codecs::Sender>>,
    _lease: Lease,
}
struct PacketQueue {
    packets: VecDeque<Vec<u8>>,
    dropped: u64,
    decoder: codecs::Receiver,
    _lease: Lease,
}
#[derive(Clone, Copy, PartialEq, Eq)]
enum ReceiveMode { Automatic, Decoded, Rtp }
struct Peer {
    budget: Arc<Budget>,
    pc: Arc<RTCPeerConnection>,
    events: Mutex<VecDeque<Value>>,
    locals: tokio::sync::Mutex<BTreeMap<String, Arc<Local>>>,
    remote: Mutex<BTreeMap<String, PacketQueue>>,
    tasks: Mutex<BTreeMap<String, JoinHandle<()>>>,
    closed: AtomicBool,
    overflow: AtomicBool,
    options: Options,
    serial: tokio::sync::Mutex<()>,
    close_gate: tokio::sync::Mutex<()>,
    receive_mode: ReceiveMode,
}
fn owners() -> &'static Mutex<BTreeMap<u64, Arc<Owner>>> {
    static O: OnceLock<Mutex<BTreeMap<u64, Arc<Owner>>>> = OnceLock::new();
    O.get_or_init(Default::default)
}
struct Job {
    runtime: u64,
    peer: u64,
    reply: Mutex<Option<Vec<u8>>>,
    task: Mutex<Option<JoinHandle<()>>>,
}
fn jobs() -> &'static Mutex<BTreeMap<u64, Arc<Job>>> {
    static J: OnceLock<Mutex<BTreeMap<u64, Arc<Job>>>> = OnceLock::new();
    J.get_or_init(Default::default)
}
#[derive(Debug)]
struct Failure(&'static str, String);
type Result<T> = std::result::Result<T, Failure>;
fn failure(kind: &'static str, message: &str) -> Failure {
    Failure(kind, message.chars().take(4096).collect())
}
fn backend(error: impl std::fmt::Display) -> Failure {
    failure("Backend", &error.to_string())
}
// Keep the full MediaEngine for encoded/RTP passthrough. Only a transceiver
// carrying an SDK-owned PCM/RGBA sender is constrained to its decoded codec.
async fn prefer_decoded_codec(transceiver: &RTCRtpTransceiver) -> Result<()> {
    let mime = match transceiver.kind() {
        RTPCodecType::Audio => "audio/opus",
        RTPCodecType::Video => "video/h264",
        _ => return Err(failure("Configuration", "Unsupported media kind")),
    };
    let sender = transceiver.sender().await;
    let mut codecs = sender.get_parameters().await.rtp_parameters.codecs;
    codecs.retain(|codec| {
        if !codec.capability.mime_type.eq_ignore_ascii_case(mime) {
            return false;
        }
        if transceiver.kind() != RTPCodecType::Video {
            return true;
        }
        // The SDK encoder is OpenH264 Baseline and its RTP packetizer can
        // emit FU-A, which requires non-interleaved packetization mode 1.
        // Do not advertise mode 0 or a High-profile format for this sender.
        let parameters = &codec.capability.sdp_fmtp_line;
        let value = |name: &str| parameters.split(';').filter_map(|part| part.trim().split_once('='))
            .find_map(|(key, value)| key.trim().eq_ignore_ascii_case(name).then_some(value.trim()));
        let Some(profile) = value("profile-level-id") else { return false };
        value("packetization-mode") == Some("1")
            && profile.len() == 6
            && profile.bytes().all(|c| c.is_ascii_hexdigit())
            && (profile[..4].eq_ignore_ascii_case("4200") || profile[..4].eq_ignore_ascii_case("42e0"))
    });
    if codecs.is_empty() {
        return Err(failure("Unavailable", "No compatible decoded media codec"));
    }
    transceiver.set_codec_preferences(codecs).await.map_err(backend)
}
fn unavailable(message: &str) -> Failure {
    failure("Unavailable", message)
}
fn string<'a>(v: &'a Value, key: &str) -> Result<&'a str> {
    v.get(key)
        .and_then(Value::as_str)
        .filter(|s| s.len() <= 16384 && !s.contains('\0'))
        .ok_or_else(|| failure("Configuration", "Missing or invalid bounded string"))
}
fn owner(id: u64) -> Result<Arc<Owner>> {
    lock(owners())
        .get(&id)
        .cloned()
        .ok_or_else(|| failure("Closed", "WebRTC runtime is closed"))
}
fn spawn_job(
    runtime: u64,
    peer: u64,
    future: impl std::future::Future<Output = Result<Value>> + Send + 'static,
) -> u64 {
    let mut all = lock(jobs());
    if runtime != 0 && !lock(owners()).contains_key(&runtime) {
        return 0;
    }
    if all.len()
        >= if runtime == 0 {
            MAX_JOBS + 4160
        } else {
            MAX_JOBS
        }
    {
        return 0;
    }
    let id = next();
    let job = Arc::new(Job {
        runtime,
        peer,
        reply: Mutex::new(None),
        task: Mutex::new(None),
    });
    all.insert(id, job.clone());
    drop(all);
    let output = job.clone();
    let handle = executor().spawn(async move {
        let response = match future.await {
            Ok(value) => json!({"ok":true,"value":value}),
            Err(e) => json!({"ok":false,"kind":e.0,"message":e.1}),
        };
        let mut bytes = serde_json::to_vec(&response).unwrap_or_default();
        if bytes.len() > MAX_JSON {
            bytes = br#"{"ok":false,"kind":"Limit","message":"WebRTC reply exceeds its bound"}"#
                .to_vec();
        }
        *lock(&output.reply) = Some(bytes);
    });
    *lock(&job.task) = Some(handle);
    id
}
async fn cancel_owned_jobs(runtime: u64, peer: Option<u64>) {
    let owned = {
        let mut all = lock(jobs());
        let ids: Vec<_> = all
            .iter()
            .filter(|(_, job)| job.runtime == runtime && peer.is_none_or(|id| job.peer == id))
            .map(|(id, _)| *id)
            .collect();
        ids.into_iter()
            .filter_map(|id| all.remove(&id))
            .collect::<Vec<_>>()
    };
    for job in &owned {
        if job.peer != 0 {
            if let Some(task) = lock(&job.task).as_ref() {
                task.abort();
            }
        }
    }
    for job in owned {
        let task = lock(&job.task).take();
        if let Some(task) = task {
            let _ = task.await;
        }
    }
}
impl Peer {
    fn enqueue(self: &Arc<Self>, event: Value) {
        if self.closed.load(Ordering::Acquire) {
            return;
        }
        let mut queue = lock(&self.events);
        if event["type"] == "state" {
            if let Some(existing) = queue.iter_mut().find(|e| e["type"] == "state") {
                *existing = event;
                return;
            }
        }
        if queue.len() >= self.options.event_capacity {
            self.overflow.store(true, Ordering::Release);
            drop(queue);
            let p = self.clone();
            executor().spawn(async move {
                p.close().await;
            });
            return;
        }
        queue.push_back(event);
    }
    fn state(&self) -> Value {
        json!({"connection":self.pc.connection_state().to_string(),"ice":self.pc.ice_connection_state().to_string(),"gathering":self.pc.ice_gathering_state().to_string(),"signaling":self.pc.signaling_state().to_string()})
    }
    async fn close(&self) {
        let _gate = self.close_gate.lock().await;
        if self.closed.swap(true, Ordering::AcqRel) {
            return;
        }
        let tasks = std::mem::take(&mut *lock(&self.tasks));
        for task in tasks.values() {
            task.abort()
        }
        for task in tasks.into_values() {
            let _ = task.await;
        }
        let _ = self.pc.close().await;
        self.locals.lock().await.clear();
        lock(&self.remote).clear();
        lock(&self.events).clear();
    }
}
impl Owner {
    async fn peer(&self, id: u64) -> Result<Arc<Peer>> {
        if self.closed.load(Ordering::Acquire) {
            return Err(failure("Closed", "WebRTC runtime is closed"));
        }
        self.peers
            .lock()
            .await
            .get(&id)
            .filter(|p| !p.closed.load(Ordering::Acquire))
            .cloned()
            .ok_or_else(|| failure("Closed", "Peer connection is closed"))
    }
    async fn create(&self, v: &Value) -> Result<Value> {
        let mut peers = self.peers.lock().await;
        if self.closed.load(Ordering::Acquire) {
            return Err(failure("Closed", "WebRTC runtime is closed"));
        }
        if peers.len() >= self.options.maximum_peers {
            return Err(failure("Limit", "Peer connection limit exceeded"));
        }
        let mode = match v["configuration"]["receiveMode"].as_str().unwrap_or("automatic") {
            "automatic" => ReceiveMode::Automatic,
            "decoded" => ReceiveMode::Decoded,
            "rtp" => ReceiveMode::Rtp,
            _ => return Err(failure("Configuration", "Unknown receive mode")),
        };
        let mut m = MediaEngine::default();
        m.register_default_codecs().map_err(backend)?;
        let registry = register_default_interceptors(Registry::new(), &mut m).map_err(backend)?;
        let api = APIBuilder::new()
            .with_media_engine(m)
            .with_interceptor_registry(registry)
            .build();
        let c = &v["configuration"];
        let servers: Vec<RTCIceServer> =
            serde_json::from_value(c["iceServers"].clone()).map_err(backend)?;
        if servers.len() > 32 || servers.iter().any(|s| s.urls.len() > 16) {
            return Err(failure("Configuration", "ICE server limit exceeded"));
        }
        let config = RTCConfiguration {
            ice_servers: servers,
            ice_transport_policy: if c["relayOnly"].as_bool() == Some(true) {
                RTCIceTransportPolicy::Relay
            } else {
                RTCIceTransportPolicy::All
            },
            ..Default::default()
        };
        // Before peer/DTLS construction or any spawned transport task can use Rustls.
        ensure_crypto_provider();
        let pc = Arc::new(api.new_peer_connection(config).await.map_err(backend)?);
        let peer = Arc::new(Peer {
            budget: self.budget.clone(),
            pc: pc.clone(),
            events: Mutex::new(VecDeque::new()),
            locals: Default::default(),
            remote: Default::default(),
            tasks: Default::default(),
            closed: AtomicBool::new(false),
            overflow: AtomicBool::new(false),
            options: self.options.clone(),
            serial: Default::default(),
            close_gate: Default::default(),
            receive_mode: mode,
        });
        let weak = Arc::downgrade(&peer);
        pc.on_ice_candidate(Box::new(move |candidate| {
            let weak = weak.clone();
            Box::pin(async move {
                if let Some(p) = weak.upgrade() {
                    let value = match candidate {
                        Some(c) => match c.to_json() {
                            Ok(v) => serde_json::to_value(v).unwrap_or(Value::Null),
                            Err(_) => return,
                        },
                        None => Value::Null,
                    };
                    p.enqueue(json!({"type":"ice","candidate":value}));
                }
            })
        }));
        let weak = Arc::downgrade(&peer);
        pc.on_ice_gathering_state_change(Box::new(move |_| {
            let weak = weak.clone();
            Box::pin(async move {
                if let Some(p) = weak.upgrade() {
                    let mut state = p.state();
                    state["type"] = json!("state");
                    p.enqueue(state);
                }
            })
        }));
        let weak = Arc::downgrade(&peer);
        pc.on_peer_connection_state_change(Box::new(move |_| {
            let weak = weak.clone();
            Box::pin(async move {
                if let Some(p) = weak.upgrade() {
                    let mut state = p.state();
                    state["type"] = json!("state");
                    p.enqueue(state);
                }
            })
        }));
        let weak = Arc::downgrade(&peer);
        pc.on_ice_connection_state_change(Box::new(move |_| {
            let weak = weak.clone();
            Box::pin(async move {
                if let Some(p) = weak.upgrade() {
                    let mut state = p.state();
                    state["type"] = json!("state");
                    p.enqueue(state);
                }
            })
        }));
        let weak = Arc::downgrade(&peer);
        pc.on_signaling_state_change(Box::new(move |_| {
            let weak = weak.clone();
            Box::pin(async move {
                if let Some(p) = weak.upgrade() {
                    let mut state = p.state();
                    state["type"] = json!("state");
                    p.enqueue(state);
                }
            })
        }));
        let weak = Arc::downgrade(&peer);
        pc.on_negotiation_needed(Box::new(move || {
            let weak = weak.clone();
            Box::pin(async move {
                if let Some(p) = weak.upgrade() {
                    p.enqueue(json!({"type":"negotiationNeeded"}));
                }
            })
        }));
        let weak = Arc::downgrade(&peer);
        pc.on_track(Box::new(move|track,_,_|{let weak=weak.clone();Box::pin(async move{
            let Some(p)=weak.upgrade()else{return};let id=next().to_string();
            // Bound remote tracks before spawning their independently cancellable RTP readers.
            let local_count=p.locals.lock().await.len();
            let mime=track.codec().capability.mime_type;
            let video=mime.eq_ignore_ascii_case("video/h264");
            let reserve = match (if p.receive_mode == ReceiveMode::Rtp { Ok(0) } else { codecs::receiver_storage(&mime, p.options.maximum_encoded_frame_bytes) }).and_then(|bytes| bytes.checked_add(PACKETS * MAX_PACKET).ok_or_else(|| failure("Limit", "Remote RTP storage overflow"))) {
                Ok(bytes) => bytes, Err(e) => { p.enqueue(json!({"type":"error","kind":e.0,"message":e.1})); return; }
            };
            let lease=match p.budget.reserve(reserve){Ok(v)=>v,Err(e)=>{p.enqueue(json!({"type":"error","kind":e.0,"message":e.1}));return}};
            let decoder=if p.receive_mode == ReceiveMode::Rtp { codecs::Receiver::Encoded } else { match codecs::Receiver::new(&mime,p.options.maximum_encoded_frame_bytes,p.budget.clone()){Ok(v)=>v,Err(e)=>{p.enqueue(json!({"type":"error","kind":e.0,"message":e.1}));return}} };
            {let mut queues=lock(&p.remote);if queues.len()+local_count>=p.options.maximum_tracks_per_peer{drop(queues);p.enqueue(json!({"type":"error","kind":"Limit","message":"Remote track limit exceeded"}));let p=p.clone();executor().spawn(async move{p.close().await;});return}queues.insert(id.clone(),PacketQueue{packets:VecDeque::new(),dropped:0,decoder,_lease:lease});}
            p.enqueue(json!({"type":"track","track":id,"kind":track.kind().to_string().to_lowercase(),"local":false,"label":track.id()}));
            let task_id=id.clone();let weak=Arc::downgrade(&p);let task=executor().spawn(async move{
                let mut keyframe=tokio::time::interval(Duration::from_secs(2));
                loop {
                    let (packet,_)=tokio::select!{value=track.read_rtp()=>match value{Ok(v)=>v,Err(_)=>break},_=keyframe.tick(),if video=>{
                        if let Some(p)=weak.upgrade(){let _=p.pc.write_rtcp(&[Box::new(webrtc::rtcp::payload_feedbacks::picture_loss_indication::PictureLossIndication{sender_ssrc:0,media_ssrc:track.ssrc()})]).await;}continue;
                    }};
                    let Some(p)=weak.upgrade()else{break};if p.closed.load(Ordering::Acquire){break}
                    if let Ok(bytes)=packet.marshal(){if bytes.len()>MAX_PACKET{continue}let mut remote=lock(&p.remote);let Some(q)=remote.get_mut(&id)else{break};if q.packets.len()>=PACKETS{q.packets.pop_front();q.dropped+=1;}q.packets.push_back(bytes.to_vec());
                        if let Err(e)=q.decoder.push(packet){if e.0=="Limit"||e.0=="Configuration"{remote.remove(&id);drop(remote);p.enqueue(json!({"type":"error","kind":e.0,"message":e.1}));break;}q.dropped+=1;}
                    }
                }
                if let Some(p)=weak.upgrade(){p.enqueue(json!({"type":"trackEnded","track":id}));}
            });{let mut tasks=lock(&p.tasks);tasks.retain(|_,t|!t.is_finished());tasks.insert(task_id,task);}
        })}));
        let id = next();
        let mut state = peer.state();
        state["id"] = json!(id);
        peers.insert(id, peer);
        Ok(state)
    }
    async fn request(self: Arc<Self>, v: Value) -> Result<Value> {
        let op = string(&v, "op")?;
        if op == "peer" {
            return self.create(&v).await;
        }
        if op == "capabilities" {
            return Ok(json!({"receiveModes":["automatic","decoded","rtp"],"decodedCodecs":["audio/opus","video/H264"]}));
        }
        if op == "devices" {
            return Err(unavailable(
                "Native device enumeration requires the SDK audio/capture bridge",
            ));
        }
        let id = v["peer"]
            .as_u64()
            .ok_or_else(|| failure("Configuration", "Missing peer handle"))?;
        if op == "closePeer" {
            if let Some(p) = self.peers.lock().await.remove(&id) {
                p.close().await
            }
            return Ok(Value::Null);
        }
        let p = self.peer(id).await?;
        let _serial = p.serial.lock().await;
        if p.closed.load(Ordering::Acquire) {
            return Err(failure("Closed", "Peer connection is closed"));
        }
        match op {
            "offer" => {
                if p.receive_mode == ReceiveMode::Decoded {
                    for kind in [RTPCodecType::Audio, RTPCodecType::Video] {
                        if !p.pc.get_transceivers().await.iter().any(|t| t.kind() == kind) {
                            p.pc.add_transceiver_from_kind(kind, Some(RTCRtpTransceiverInit {
                                direction: RTCRtpTransceiverDirection::Recvonly,
                                send_encodings: Vec::new(),
                            })).await.map_err(backend)?;
                        }
                    }
                    for transceiver in p.pc.get_transceivers().await { if transceiver.direction().has_recv() { prefer_decoded_codec(&transceiver).await?; } }
                }
                serde_json::to_value(
                p.pc.create_offer(Some(RTCOfferOptions {
                    ice_restart: v["iceRestart"].as_bool().unwrap_or(false),
                    ..Default::default()
                }))
                .await
                .map_err(backend)?,
            )
            .map_err(backend)
            },
            "answer" => {
                if p.receive_mode == ReceiveMode::Decoded {
                    for transceiver in p.pc.get_transceivers().await { if transceiver.direction().has_recv() { prefer_decoded_codec(&transceiver).await?; } }
                }
                serde_json::to_value(p.pc.create_answer(None).await.map_err(backend)?).map_err(backend)
            },
            "localDescription" => {
                let d: RTCSessionDescription =
                    serde_json::from_value(v["description"].clone()).map_err(backend)?;
                p.pc.set_local_description(d).await.map_err(backend)?;
                serde_json::to_value(p.pc.local_description().await).map_err(backend)
            }
            "remoteDescription" => {
                let d: RTCSessionDescription =
                    serde_json::from_value(v["description"].clone()).map_err(backend)?;
                p.pc.set_remote_description(d).await.map_err(backend)?;
                Ok(Value::Null)
            }
            "ice" => {
                let c = if v["candidate"].is_null() {
                    RTCIceCandidateInit::default()
                } else {
                    serde_json::from_value(v["candidate"].clone()).map_err(backend)?
                };
                p.pc.add_ice_candidate(c).await.map_err(backend)?;
                Ok(Value::Null)
            }
            "restartIce" => {
                p.pc.restart_ice().await.map_err(backend)?;
                Ok(Value::Null)
            }
            "state" => Ok(p.state()),
            "stats" => serde_json::to_value(p.pc.get_stats().await).map_err(backend),
            "activate" => Ok(json!(true)),
            "addEncoded" | "addAudio" | "addVideo" => {
                let mut locals = p.locals.lock().await;
                if locals.len() + lock(&p.remote).len() >= p.options.maximum_tracks_per_peer {
                    return Err(failure("Limit", "Track limit exceeded"));
                }
                let mime = if op == "addAudio" {
                    "audio/opus"
                } else if op == "addVideo" {
                    "video/H264"
                } else {
                    string(&v, "codec")?
                };
                let (clock, channels, kind) = match mime {
                    "audio/opus" => (48000, 2, "audio"),
                    "video/VP8" | "video/H264" => (90000, 0, "video"),
                    _ => return Err(failure("Configuration", "Unsupported codec")),
                };
                let width = v["width"].as_u64().unwrap_or(1280) as usize;
                let height = v["height"].as_u64().unwrap_or(720) as usize;
                if op == "addVideo" && (width > 1920 || height > 1920) {
                    return Err(failure("Limit", "H264 sender dimension bound exceeded"));
                }
                let lease = p.budget.reserve(if op == "addVideo" {
                    width * height * 48 + p.options.maximum_encoded_frame_bytes * 2
                } else {
                    512 * 1024
                })?;
                let codec = if op == "addAudio" {
                    Some(codecs::Sender::audio()?)
                } else if op == "addVideo" {
                    Some(codecs::Sender::video(
                        width,
                        height,
                        v["frameRate"].as_u64().unwrap_or(30) as u32,
                    )?)
                } else {
                    None
                };
                let id = next().to_string();
                let track = Arc::new(TrackLocalStaticSample::new(
                    RTCRtpCodecCapability {
                        mime_type: mime.into(),
                        clock_rate: clock,
                        channels,
                        ..Default::default()
                    },
                    id.clone(),
                    "nativekit".into(),
                ));
                let sender =
                    p.pc.add_track(track.clone() as Arc<dyn TrackLocal + Send + Sync>)
                        .await
                        .map_err(backend)?;
                let mut selected = None;
                for transceiver in p.pc.get_transceivers().await {
                    if Arc::ptr_eq(&transceiver.sender().await, &sender) {
                        selected = Some(transceiver);
                        break;
                    }
                }
                let configured = match selected {
                    // add_track may reuse a previously raw transceiver. Clear its
                    // preferences so encoded passthrough keeps its codecs.
                    Some(transceiver) if op == "addEncoded" => transceiver
                        .set_codec_preferences(Vec::new())
                        .await
                        .map_err(backend),
                    Some(transceiver) => prefer_decoded_codec(&transceiver).await,
                    None => Err(failure("Backend", "Local media transceiver is unavailable")),
                };
                if let Err(error) = configured {
                    let _ = p.pc.remove_track(&sender).await;
                    return Err(error);
                }
                let local = Arc::new(Local {
                    track,
                    sender: sender.clone(),
                    enabled: AtomicBool::new(true),
                    codec: Mutex::new(codec),
                    _lease: lease,
                });
                let drain = sender.clone();
                let weak = Arc::downgrade(&local);
                let task=executor().spawn(async move{while let Ok((packets,_))=drain.read_rtcp().await{for packet in packets{if packet.as_any().is::<webrtc::rtcp::payload_feedbacks::picture_loss_indication::PictureLossIndication>(){if let Some(local)=weak.upgrade(){if let Some(codec)=lock(&local.codec).as_mut(){codec.keyframe()}}}}}});
                {
                    let mut tasks = lock(&p.tasks);
                    tasks.retain(|_, t| !t.is_finished());
                    tasks.insert(id.clone(), task);
                }
                locals.insert(id.clone(), local);
                Ok(json!({"id":id,"kind":kind,"local":true,"label":mime}))
            }
            "removeTrack" => {
                let id = string(&v, "track")?;
                let task = lock(&p.tasks).remove(id);
                if let Some(task) = task {
                    task.abort();
                    let _ = task.await;
                }
                if let Some(local) = p.locals.lock().await.remove(id) {
                    p.pc.remove_track(&local.sender).await.map_err(backend)?;
                    lock(&local.codec).take();
                }
                lock(&p.remote).remove(id);
                Ok(Value::Null)
            }
            "enabled" => {
                let id = string(&v, "track")?;
                if let Some(local) = p.locals.lock().await.get(id) {
                    local
                        .enabled
                        .store(v["enabled"].as_bool().unwrap_or(true), Ordering::Release);
                    Ok(Value::Null)
                } else {
                    Err(failure("Configuration", "Track is not a local sender"))
                }
            }
            "addDevice" | "replaceDevice" => Err(unavailable(
                "Use the SDK-owned Audio/Capture bindings for native devices",
            )),
            _ => Err(failure("Configuration", "Unknown WebRTC operation")),
        }
    }
    async fn close(&self) {
        if self.closed.swap(true, Ordering::AcqRel) {
            return;
        }
        let peers = std::mem::take(&mut *self.peers.lock().await);
        for p in peers.values() {
            p.close().await
        }
    }
}
/// All input pointers are borrowed for this call only. Output pointers must address capacity writable bytes.
unsafe fn input<'a>(ptr: *const u8, len: usize, maximum: usize) -> Option<&'a [u8]> {
    if len > maximum || (ptr.is_null() && len != 0) {
        None
    } else if len == 0 {
        Some(&[])
    } else {
        Some(std::slice::from_raw_parts(ptr, len))
    }
}
unsafe fn copy(value: &[u8], out: *mut u8, capacity: usize) -> i64 {
    if capacity >= value.len() && !out.is_null() {
        std::ptr::copy_nonoverlapping(value.as_ptr(), out, value.len());
    }
    value.len() as i64
}
fn guarded<T: Default>(f: impl FnOnce() -> T) -> T {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)).unwrap_or_default()
}
#[no_mangle]
pub unsafe extern "C" fn nk_webrtc_open(ptr: *const u8, len: usize) -> u64 {
    guarded(|| {
        let Some(bytes) = input(ptr, len, MAX_JSON) else {
            return 0;
        };
        let Ok(options) = serde_json::from_slice::<Options>(bytes) else {
            return 0;
        };
        if !(1..=64).contains(&options.maximum_peers)
            || !(1..=32).contains(&options.maximum_tracks_per_peer)
            || !(8..=4096).contains(&options.event_capacity)
            || !(1024..=16 * 1024 * 1024).contains(&options.maximum_encoded_frame_bytes)
            || !(1024 * 1024..=1024 * 1024 * 1024).contains(&options.maximum_buffer_bytes)
        {
            return 0;
        }
        let mut all = lock(owners());
        if all.len() >= 64 {
            return 0;
        }
        let id = next();
        all.insert(
            id,
            Arc::new(Owner {
                budget: Arc::new(Budget {
                    used: AtomicUsize::new(0),
                    maximum: options.maximum_buffer_bytes,
                }),
                options,
                peers: Default::default(),
                closed: AtomicBool::new(false),
            }),
        );
        id
    })
}
#[no_mangle]
pub unsafe extern "C" fn nk_webrtc_request(runtime: u64, ptr: *const u8, len: usize) -> u64 {
    guarded(|| {
        let Ok(owner) = owner(runtime) else { return 0 };
        let Some(bytes) = input(ptr, len, MAX_JSON) else {
            return 0;
        };
        let Ok(value) = serde_json::from_slice::<Value>(bytes) else {
            return 0;
        };
        let peer = value["peer"].as_u64().unwrap_or(0);
        let lease = match owner.budget.reserve(len * 2) {
            Ok(v) => v,
            Err(_) => return 0,
        };
        spawn_job(runtime, peer, async move {
            let _lease = lease;
            owner.request(value).await
        })
    })
}
#[no_mangle]
pub unsafe extern "C" fn nk_webrtc_job_poll(job: u64, out: *mut u8, capacity: usize) -> i64 {
    guarded(|| {
        let Some(job) = lock(jobs()).get(&job).cloned() else {
            return -2;
        };
        let reply = lock(&job.reply);
        match &*reply {
            Some(bytes) => copy(bytes, out, capacity),
            None => -1,
        }
    })
}
#[no_mangle]
pub extern "C" fn nk_webrtc_job_cancel(id: u64) {
    guarded(|| {
        if let Some(job) = lock(jobs()).get(&id) {
            if job.peer != 0 {
                if let Some(task) = lock(&job.task).as_ref() {
                    task.abort()
                }
            }
            *lock(&job.reply) = Some(
                br#"{"ok":false,"kind":"Closed","message":"WebRTC operation cancelled"}"#.to_vec(),
            );
        }
    })
}
#[no_mangle]
pub extern "C" fn nk_webrtc_job_release(id: u64) -> i32 {
    guarded(|| {
        let mut all = lock(jobs());
        let Some(job) = all.get(&id) else { return 1 };
        if lock(&job.task).as_ref().is_some_and(|t| !t.is_finished()) {
            return 0;
        }
        all.remove(&id);
        1
    })
}
#[no_mangle]
pub extern "C" fn nk_webrtc_peer_close(runtime: u64, peer: u64) -> u64 {
    guarded(|| {
        let Ok(owner) = owner(runtime) else { return 0 };
        spawn_job(0, 0, async move {
            cancel_owned_jobs(runtime, Some(peer)).await;
            if let Some(p) = owner.peers.lock().await.remove(&peer) {
                p.close().await
            }
            Ok(Value::Null)
        })
    })
}
#[no_mangle]
pub extern "C" fn nk_webrtc_close(runtime: u64) -> u64 {
    guarded(|| {
        let Some(owner) = lock(owners()).remove(&runtime) else {
            return 0;
        };
        spawn_job(0, 0, async move {
            cancel_owned_jobs(runtime, None).await;
            owner.close().await;
            Ok(Value::Null)
        })
    })
}
#[no_mangle]
pub unsafe extern "C" fn nk_webrtc_event(
    runtime: u64,
    peer: u64,
    out: *mut u8,
    capacity: usize,
) -> i64 {
    guarded(|| {
        let Ok(owner) = owner(runtime) else { return -2 };
        let Ok(peers) = owner.peers.try_lock() else {
            return 0;
        };
        let Some(p) = peers.get(&peer) else { return -2 };
        if p.overflow.load(Ordering::Acquire) {
            return copy(br#"{"type":"error","kind":"Limit","message":"Native signaling queue overflowed; peer closed"}"#,out,capacity);
        }
        let mut events = lock(&p.events);
        let Some(event) = events.front() else {
            return 0;
        };
        let Ok(bytes) = serde_json::to_vec(event) else {
            return -2;
        };
        let n = copy(&bytes, out, capacity);
        if capacity >= bytes.len() && !out.is_null() {
            events.pop_front();
        }
        n
    })
}
#[no_mangle]
pub unsafe extern "C" fn nk_webrtc_write_encoded(
    runtime: u64,
    peer: u64,
    track: *const u8,
    track_len: usize,
    bytes: *const u8,
    len: usize,
    nanos: u64,
) -> u64 {
    guarded(|| {
        let Ok(owner) = owner(runtime) else { return 0 };
        let Some(id) = input(track, track_len, 256)
            .and_then(|b| std::str::from_utf8(b).ok())
            .map(str::to_owned)
        else {
            return 0;
        };
        let Some(data) = input(bytes, len, owner.options.maximum_encoded_frame_bytes)
            .filter(|b| !b.is_empty())
            .map(bytes::Bytes::copy_from_slice)
        else {
            return 0;
        };
        if nanos == 0 || nanos > 1_000_000_000 {
            return 0;
        }
        spawn_job(runtime, peer, async move {
            let p = owner.peer(peer).await?;
            let local = p
                .locals
                .lock()
                .await
                .get(&id)
                .cloned()
                .ok_or_else(|| failure("Closed", "Encoded track is closed"))?;
            if local.enabled.load(Ordering::Acquire) {
                local
                    .track
                    .write_sample(&webrtc::media::Sample {
                        data,
                        duration: Duration::from_nanos(nanos),
                        ..Default::default()
                    })
                    .await
                    .map_err(backend)?;
            }
            Ok(Value::Null)
        })
    })
}
#[no_mangle]
pub unsafe extern "C" fn nk_webrtc_read_rtp(
    runtime: u64,
    peer: u64,
    track: *const u8,
    track_len: usize,
    out: *mut u8,
    capacity: usize,
) -> i64 {
    guarded(|| {
        let Ok(owner) = owner(runtime) else { return -2 };
        let Some(id) = input(track, track_len, 256).and_then(|b| std::str::from_utf8(b).ok())
        else {
            return -2;
        };
        let Ok(peers) = owner.peers.try_lock() else {
            return 0;
        };
        let Some(p) = peers.get(&peer) else { return -2 };
        let mut all = lock(&p.remote);
        let Some(q) = all.get_mut(id) else { return -2 };
        let Some(packet) = q.packets.front() else {
            return 0;
        };
        let mut bytes = Vec::with_capacity(packet.len() + 8);
        bytes.extend_from_slice(&q.dropped.to_le_bytes());
        bytes.extend_from_slice(packet);
        let n = copy(&bytes, out, capacity);
        if capacity >= bytes.len() && !out.is_null() {
            q.packets.pop_front();
        }
        n
    })
}

#[no_mangle]
pub extern "C" fn nk_webrtc_abi_version() -> u32 {
    1
}

#[no_mangle]
pub unsafe extern "C" fn nk_webrtc_write_audio(
    runtime: u64,
    peer: u64,
    track: *const u8,
    track_len: usize,
    samples: *const f32,
    count: usize,
    channels: usize,
) -> u64 {
    guarded(|| {
        let Ok(owner) = owner(runtime) else { return 0 };
        let Some(id) = input(track, track_len, 256)
            .and_then(|b| std::str::from_utf8(b).ok())
            .map(str::to_owned)
        else {
            return 0;
        };
        if !(1..=2).contains(&channels)
            || count == 0
            || count > 4800 * channels
            || count % channels != 0
            || samples.is_null()
        {
            return 0;
        }
        let Ok(lease) = owner.budget.reserve(count * 4) else {
            return 0;
        };
        let data = std::slice::from_raw_parts(samples, count).to_vec();
        spawn_job(runtime, peer, async move {
            let _lease = lease;
            let p = owner.peer(peer).await?;
            let local = p
                .locals
                .lock()
                .await
                .get(&id)
                .cloned()
                .ok_or_else(|| failure("Closed", "Audio track is closed"))?;
            let output = {
                let mut codec = lock(&local.codec);
                codec
                    .as_mut()
                    .ok_or_else(|| failure("Configuration", "Track has no PCM encoder"))?
                    .pcm(&data, channels)?
            };
            if local.enabled.load(Ordering::Acquire) {
                for sample in output {
                    local.track.write_sample(&sample).await.map_err(backend)?;
                }
            }
            Ok(json!(true))
        })
    })
}
#[no_mangle]
pub unsafe extern "C" fn nk_webrtc_write_video(
    runtime: u64,
    peer: u64,
    track: *const u8,
    track_len: usize,
    rgba: *const u8,
    len: usize,
    width: usize,
    height: usize,
) -> u64 {
    guarded(|| {
        let Ok(owner) = owner(runtime) else { return 0 };
        let Some(id) = input(track, track_len, 256)
            .and_then(|b| std::str::from_utf8(b).ok())
            .map(str::to_owned)
        else {
            return 0;
        };
        if width == 0
            || height == 0
            || width > 1920
            || height > 1920
            || width % 2 != 0
            || height % 2 != 0
            || len != width * height * 4
        {
            return 0;
        }
        let Ok(lease) = owner.budget.reserve(len) else {
            return 0;
        };
        let Some(data) = input(rgba, len, 1920 * 1920 * 4).map(<[u8]>::to_vec) else {
            return 0;
        };
        spawn_job(runtime, peer, async move {
            let _lease = lease;
            let p = owner.peer(peer).await?;
            let local = p
                .locals
                .lock()
                .await
                .get(&id)
                .cloned()
                .ok_or_else(|| failure("Closed", "Video track is closed"))?;
            let output = {
                let mut codec = lock(&local.codec);
                codec
                    .as_mut()
                    .ok_or_else(|| failure("Configuration", "Track has no RGBA encoder"))?
                    .rgba(&data, width, height, p.options.maximum_encoded_frame_bytes)?
            };
            if local.enabled.load(Ordering::Acquire) {
                if let Some(sample) = output {
                    local.track.write_sample(&sample).await.map_err(backend)?;
                }
            }
            Ok(Value::Null)
        })
    })
}
#[no_mangle]
pub unsafe extern "C" fn nk_webrtc_read_audio(
    runtime: u64,
    peer: u64,
    track: *const u8,
    track_len: usize,
    out: *mut u8,
    capacity: usize,
) -> i64 {
    guarded(|| {
        let Ok(owner) = owner(runtime) else { return -2 };
        let Some(id) = input(track, track_len, 256).and_then(|b| std::str::from_utf8(b).ok())
        else {
            return -2;
        };
        let Ok(peers) = owner.peers.try_lock() else {
            return 0;
        };
        let Some(p) = peers.get(&peer) else { return -2 };
        let mut all = lock(&p.remote);
        let Some(q) = all.get_mut(id) else { return -2 };
        let Some(block) = q.decoder.audio_ref() else {
            return 0;
        };
        let length = 32 + block.samples.len() * 4;
        if capacity >= length && !out.is_null() {
            let dst = std::slice::from_raw_parts_mut(out, length);
            dst[0..4].copy_from_slice(&2u32.to_le_bytes());
            dst[4..8].copy_from_slice(&48000u32.to_le_bytes());
            dst[8..16].copy_from_slice(&block.timestamp.to_le_bytes());
            dst[16..24].copy_from_slice(&block.dropped.to_le_bytes());
            dst[24..28].copy_from_slice(&(block.samples.len() as u32).to_le_bytes());
            dst[28..32].fill(0);
            for (i, sample) in block.samples.iter().enumerate() {
                dst[32 + i * 4..36 + i * 4].copy_from_slice(&sample.to_le_bytes());
            }
            q.decoder.drop_audio();
        }
        length as i64
    })
}
#[no_mangle]
pub unsafe extern "C" fn nk_webrtc_read_video(
    runtime: u64,
    peer: u64,
    track: *const u8,
    track_len: usize,
    out: *mut u8,
    capacity: usize,
) -> i64 {
    guarded(|| {
        let Ok(owner) = owner(runtime) else { return -2 };
        let Some(id) = input(track, track_len, 256).and_then(|b| std::str::from_utf8(b).ok())
        else {
            return -2;
        };
        let Ok(peers) = owner.peers.try_lock() else {
            return 0;
        };
        let Some(p) = peers.get(&peer) else { return -2 };
        let mut all = lock(&p.remote);
        let Some(q) = all.get_mut(id) else { return -2 };
        let Some(frame) = q.decoder.video_ref() else {
            return 0;
        };
        let length = 16 + frame.rgba.len();
        if capacity >= length && !out.is_null() {
            let dst = std::slice::from_raw_parts_mut(out, length);
            dst[0..4].copy_from_slice(&(frame.width as u32).to_le_bytes());
            dst[4..8].copy_from_slice(&(frame.height as u32).to_le_bytes());
            dst[8..16].copy_from_slice(&frame.timestamp.to_le_bytes());
            dst[16..].copy_from_slice(&frame.rgba);
            q.decoder.drop_video();
        }
        length as i64
    })
}

#[cfg(test)]
mod conformance;
