use crate::pcm::{self, InputFrame, OutputFrame, Stats};
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    ffi::c_void,
    panic::{AssertUnwindSafe, catch_unwind},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicU32, AtomicUsize, Ordering},
        mpsc,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

pub(crate) type Result<T> = std::result::Result<T, AudioError>;
pub(crate) fn lock<T>(value: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    value.lock().unwrap_or_else(|e| e.into_inner())
}

#[derive(Clone, Copy, Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum ErrorKind {
    InvalidInput,
    Unsupported,
    PermissionDenied,
    NoDevice,
    DeviceBusy,
    DeviceLost,
    Interrupted,
    Closed,
    Limit,
    Backend,
    Internal,
}
#[derive(Clone, Debug, Serialize)]
pub struct AudioError {
    pub kind: ErrorKind,
    pub message: String,
}
impl AudioError {
    pub(crate) fn new(kind: ErrorKind, message: impl Into<String>) -> Self {
        Self {
            kind,
            message: message.into(),
        }
    }
    pub(crate) fn invalid(message: impl Into<String>) -> Self {
        Self::new(ErrorKind::InvalidInput, message)
    }
    pub(crate) fn closed() -> Self {
        Self::new(ErrorKind::Closed, "Audio resource is closed")
    }
}
impl From<cpal::Error> for AudioError {
    fn from(error: cpal::Error) -> Self {
        Self::new(error_kind(error.kind()), error.to_string())
    }
}
fn error_kind(kind: cpal::ErrorKind) -> ErrorKind {
    use cpal::ErrorKind as K;
    match kind {
        K::InvalidInput => ErrorKind::InvalidInput,
        K::UnsupportedConfig | K::UnsupportedOperation => ErrorKind::Unsupported,
        K::PermissionDenied => ErrorKind::PermissionDenied,
        K::DeviceNotAvailable => ErrorKind::DeviceLost,
        K::HostUnavailable => ErrorKind::NoDevice,
        K::DeviceBusy => ErrorKind::DeviceBusy,
        K::DeviceChanged | K::StreamInvalidated => ErrorKind::Interrupted,
        K::ResourceExhausted => ErrorKind::Limit,
        _ => ErrorKind::Backend,
    }
}

#[derive(Clone, Deserialize)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
pub struct Config {
    pub maximum_streams: usize,
    pub maximum_buffer_bytes: usize,
    pub maximum_devices: usize,
    pub host: Option<String>,
}
impl Default for Config {
    fn default() -> Self {
        Self {
            maximum_streams: 8,
            maximum_buffer_bytes: 16 * 1024 * 1024,
            maximum_devices: 64,
            host: None,
        }
    }
}
impl Config {
    fn validate(&self) -> Result<()> {
        if !(1..=64).contains(&self.maximum_streams)
            || !(64 * 1024..=64 * 1024 * 1024).contains(&self.maximum_buffer_bytes)
            || !(1..=256).contains(&self.maximum_devices)
            || self.host.as_ref().is_some_and(|s| s.len() > 64)
        {
            return Err(AudioError::invalid("Invalid audio runtime limits"));
        }
        Ok(())
    }
}

#[derive(Clone, Copy, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum Direction {
    Input,
    Output,
}

#[derive(Clone, Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub struct StreamRequest {
    pub direction: Direction,
    #[serde(default)]
    pub device_id: Option<String>,
    #[serde(default)]
    pub sample_rate: Option<u32>,
    #[serde(default)]
    pub channels: Option<u16>,
    #[serde(default)]
    pub buffer_frames: Option<u32>,
    #[serde(default = "default_queue_frames")]
    pub queue_frames: usize,
}
fn default_queue_frames() -> usize {
    4800
}
impl StreamRequest {
    fn validate(&self) -> Result<()> {
        if self
            .sample_rate
            .is_some_and(|r| !(8000..=384000).contains(&r))
            || self.channels.is_some_and(|c| !(1..=8).contains(&c))
            || self
                .buffer_frames
                .is_some_and(|n| !(16..=65536).contains(&n))
            || !(128..=65536).contains(&self.queue_frames)
            || self
                .device_id
                .as_ref()
                .is_some_and(|s| s.is_empty() || s.len() > 4096)
        {
            return Err(AudioError::invalid("Invalid PCM stream configuration"));
        }
        Ok(())
    }
    fn storage_bytes(&self) -> usize {
        self.queue_frames
            * match self.direction {
                Direction::Input => std::mem::size_of::<InputFrame>(),
                Direction::Output => std::mem::size_of::<OutputFrame>(),
            }
            + 1024
    }
}

pub type WakeCallback = unsafe extern "C" fn(*mut c_void);
#[derive(Clone, Copy)]
struct Wake {
    callback: WakeCallback,
    data: *mut c_void,
}
unsafe impl Send for Wake {}
unsafe impl Sync for Wake {}

struct Shared {
    config: Config,
    origin: Instant,
    state: AtomicU32,
    error: Mutex<Option<AudioError>>,
    stop: AtomicBool,
    active: AtomicUsize,
    bytes: AtomicUsize,
    wake: Mutex<Option<Wake>>,
    thread: Mutex<Option<thread::Thread>>,
    devices: Mutex<Option<Vec<u8>>>,
    refresh: AtomicBool,
}
impl Shared {
    fn notify(&self) {
        let callback = *lock(&self.wake);
        if let Some(wake) = callback {
            unsafe {
                (wake.callback)(wake.data);
            }
        }
    }
    fn unpark(&self) {
        if let Some(thread) = &*lock(&self.thread) {
            thread.unpark();
        }
    }
}

struct PendingOpen(Arc<Stream>);
impl Drop for PendingOpen {
    fn drop(&mut self) {
        if self.0.state() == 0 {
            self.0.finish(None);
        }
    }
}
enum Command {
    Open(u64, PendingOpen),
}
pub struct Runtime {
    shared: Arc<Shared>,
    commands: mpsc::SyncSender<Command>,
    worker: Mutex<Option<JoinHandle<()>>>,
}
impl Runtime {
    pub fn open(config: Config) -> Result<Self> {
        config.validate()?;
        let shared = Arc::new(Shared {
            config: config.clone(),
            origin: Instant::now(),
            state: AtomicU32::new(0),
            error: Mutex::new(None),
            stop: AtomicBool::new(false),
            active: AtomicUsize::new(0),
            bytes: AtomicUsize::new(0),
            wake: Mutex::new(None),
            thread: Mutex::new(None),
            devices: Mutex::new(None),
            refresh: AtomicBool::new(false),
        });
        let (send, receive) = mpsc::sync_channel(config.maximum_streams);
        let state = shared.clone();
        let worker = thread::Builder::new()
            .name("NativeKitAudio".into())
            .spawn(move || {
                *lock(&state.thread) = Some(thread::current());
                match catch_unwind(AssertUnwindSafe(|| run_worker(&state, receive))) {
                    Ok(Ok(())) => {
                        state.state.store(3, Ordering::Release);
                    }
                    Ok(Err(error)) => {
                        *lock(&state.error) = Some(error);
                        state.state.store(4, Ordering::Release);
                    }
                    Err(_) => {
                        *lock(&state.error) = Some(AudioError::new(
                            ErrorKind::Internal,
                            "Audio worker panicked",
                        ));
                        state.state.store(4, Ordering::Release);
                    }
                }
                state.stop.store(true, Ordering::Release);
                state.notify();
            })
            .map_err(|_| AudioError::new(ErrorKind::Limit, "Cannot start audio worker"))?;
        Ok(Self {
            shared,
            commands: send,
            worker: Mutex::new(Some(worker)),
        })
    }
    pub fn state(&self) -> u32 {
        self.shared.state.load(Ordering::Acquire)
    }
    pub fn error(&self) -> Option<AudioError> {
        lock(&self.shared.error).clone()
    }
    pub fn now_ns(&self) -> u64 {
        pcm::nanos(self.shared.origin.elapsed())
    }
    /// Callback userdata remains live until finish_close returns true. Never called by the data callback.
    pub unsafe fn set_waker(&self, callback: Option<WakeCallback>, data: *mut c_void) {
        *lock(&self.shared.wake) = callback.map(|callback| Wake { callback, data });
    }
    pub fn devices_json(&self) -> Result<Option<Vec<u8>>> {
        if let Some(error) = self.error() {
            return Err(error);
        }
        if self.shared.stop.load(Ordering::Acquire) {
            return Err(AudioError::closed());
        }
        Ok(lock(&self.shared.devices).clone())
    }
    pub fn refresh(&self) -> Result<()> {
        self.alive()?;
        self.shared.refresh.store(true, Ordering::Release);
        self.shared.unpark();
        Ok(())
    }
    fn alive(&self) -> Result<()> {
        if let Some(error) = self.error() {
            return Err(error);
        }
        if self.shared.stop.load(Ordering::Acquire) {
            return Err(AudioError::closed());
        }
        Ok(())
    }
    pub(crate) fn start(&self, id: u64, request: StreamRequest) -> Result<Arc<Stream>> {
        request.validate()?;
        self.alive()?;
        let bytes = request.storage_bytes();
        self.shared
            .active
            .fetch_update(Ordering::AcqRel, Ordering::Acquire, |n| {
                (n < self.shared.config.maximum_streams).then_some(n + 1)
            })
            .map_err(|_| AudioError::new(ErrorKind::Limit, "Too many audio streams"))?;
        if self
            .shared
            .bytes
            .fetch_update(Ordering::AcqRel, Ordering::Acquire, |n| {
                n.checked_add(bytes)
                    .filter(|n| *n <= self.shared.config.maximum_buffer_bytes)
            })
            .is_err()
        {
            self.shared.active.fetch_sub(1, Ordering::AcqRel);
            return Err(AudioError::new(
                ErrorKind::Limit,
                "Audio queues exceed their memory budget",
            ));
        }
        let stream = Arc::new(Stream {
            owner: self.shared.clone(),
            bytes,
            request,
            close: AtomicBool::new(false),
            state: AtomicU32::new(0),
            head: Mutex::new(None),
            error: Mutex::new(None),
            io: Mutex::new(None),
            channels: AtomicU32::new(0),
            stats: Arc::new(Stats::new(self.shared.origin)),
        });
        self.commands
            .try_send(Command::Open(id, PendingOpen(stream.clone())))
            .map_err(|_| {
                AudioError::new(ErrorKind::Limit, "Audio command queue is full or closed")
            })?;
        self.shared.unpark();
        Ok(stream)
    }
    pub fn cancel(&self) {
        self.shared.stop.store(true, Ordering::Release);
        self.shared.unpark();
    }
    pub fn finish_close(&self) -> bool {
        self.cancel();
        let mut worker = lock(&self.worker);
        if worker.as_ref().is_some_and(|w| !w.is_finished()) {
            return false;
        }
        if let Some(worker) = worker.take() {
            let _ = worker.join();
        }
        true
    }
}
impl Drop for Runtime {
    fn drop(&mut self) {
        self.cancel();
    }
}

enum Io {
    Output(rtrb::Producer<OutputFrame>),
    Input {
        consumer: rtrb::Consumer<InputFrame>,
        expected: u64,
    },
}
pub(crate) struct Stream {
    owner: Arc<Shared>,
    bytes: usize,
    request: StreamRequest,
    close: AtomicBool,
    state: AtomicU32,
    head: Mutex<Option<Vec<u8>>>,
    error: Mutex<Option<AudioError>>,
    io: Mutex<Option<Io>>,
    channels: AtomicU32,
    stats: Arc<Stats>,
}
impl Drop for Stream {
    fn drop(&mut self) {
        self.owner.bytes.fetch_sub(self.bytes, Ordering::AcqRel);
        self.owner.active.fetch_sub(1, Ordering::AcqRel);
    }
}
pub(crate) struct ReadInfo {
    pub frames: usize,
    pub position: u64,
    pub timestamp_ns: u64,
    pub skipped: u64,
}
impl Stream {
    pub fn state(&self) -> u32 {
        self.state.load(Ordering::Acquire)
    }
    pub fn finished(&self) -> bool {
        self.state() >= 4
    }
    pub fn close(&self) {
        self.close.store(true, Ordering::Release);
        self.owner.unpark();
    }
    pub fn error(&self) -> Option<AudioError> {
        lock(&self.error).clone()
    }
    fn check(&self) -> Result<bool> {
        if let Some(error) = self.error() {
            return Err(error);
        }
        if self.close.load(Ordering::Acquire)
            || self.owner.stop.load(Ordering::Acquire)
            || self.state() >= 3
        {
            return Err(AudioError::closed());
        }
        Ok(self.state() == 1)
    }
    pub fn head(&self) -> Result<Option<Vec<u8>>> {
        if let Some(error) = self.error() {
            return Err(error);
        }
        Ok(lock(&self.head).clone())
    }
    pub fn channels(&self) -> usize {
        self.channels.load(Ordering::Acquire) as usize
    }
    pub fn write(&self, samples: &[f32]) -> Result<usize> {
        if self.request.direction != Direction::Output {
            return Err(AudioError::invalid("Input stream cannot be written"));
        }
        if !self.check()? {
            return Ok(0);
        }
        let channels = self.channels();
        if samples.len() % channels != 0 || samples.iter().any(|v| !v.is_finite()) {
            return Err(AudioError::invalid("PCM must contain finite, whole frames"));
        }
        let mut io = lock(&self.io);
        let Some(Io::Output(producer)) = io.as_mut() else {
            return Err(AudioError::closed());
        };
        let mut frames = 0;
        for samples in samples.chunks_exact(channels) {
            let mut frame = OutputFrame([0.0; 8]);
            frame.0[..channels].copy_from_slice(samples);
            if producer.push(frame).is_err() {
                break;
            }
            frames += 1;
        }
        self.stats
            .submitted
            .fetch_add(frames as u64, Ordering::Release);
        Ok(frames)
    }
    pub fn read(&self, samples: &mut [f32]) -> Result<ReadInfo> {
        if self.request.direction != Direction::Input {
            return Err(AudioError::invalid("Output stream cannot be read"));
        }
        let mut info = ReadInfo {
            frames: 0,
            position: 0,
            timestamp_ns: 0,
            skipped: 0,
        };
        if !self.check()? {
            return Ok(info);
        }
        let channels = self.channels();
        if samples.len() % channels != 0 {
            return Err(AudioError::invalid("PCM buffer must contain whole frames"));
        }
        let mut io = lock(&self.io);
        let Some(Io::Input { consumer, expected }) = io.as_mut() else {
            return Err(AudioError::closed());
        };
        for destination in samples.chunks_exact_mut(channels) {
            let Ok(next) = consumer.peek() else {
                break;
            };
            if info.frames > 0 && next.position != info.position + info.frames as u64 {
                break;
            }
            let frame = consumer.pop().map_err(|_| {
                AudioError::new(ErrorKind::Internal, "PCM queue changed during read")
            })?;
            if info.frames == 0 {
                info.position = frame.position;
                info.timestamp_ns = frame.timestamp_ns;
                info.skipped = frame.position.saturating_sub(*expected);
            }
            destination.copy_from_slice(&frame.samples[..channels]);
            info.frames += 1;
        }
        if info.frames > 0 {
            *expected = info.position + info.frames as u64;
        }
        self.stats
            .processed
            .fetch_add(info.frames as u64, Ordering::Release);
        Ok(info)
    }
    pub fn stats_json(&self) -> Result<Vec<u8>> {
        let s = &self.stats;
        encode(
            &serde_json::json!({"submittedFrames":s.submitted.load(Ordering::Acquire),
            "processedFrames":s.processed.load(Ordering::Acquire),"deviceFrames":s.device_frames.load(Ordering::Acquire),
            "lostFrames":s.lost.load(Ordering::Acquire),"xruns":s.xruns.load(Ordering::Acquire),
            "latencyNanos":s.latency_ns.load(Ordering::Acquire),"clockNanos":s.now_ns()}),
        )
    }
    fn finish(&self, error: Option<AudioError>) {
        lock(&self.io).take();
        if let Some(error) = error {
            *lock(&self.error) = Some(error);
            self.state.store(5, Ordering::Release);
        } else {
            self.state.store(4, Ordering::Release);
        }
    }
}

fn encode(value: &impl Serialize) -> Result<Vec<u8>> {
    let bytes = serde_json::to_vec(value)
        .map_err(|_| AudioError::new(ErrorKind::Internal, "Cannot encode audio metadata"))?;
    if bytes.len() > 256 * 1024 {
        return Err(AudioError::new(
            ErrorKind::Limit,
            "Audio metadata exceeds its byte budget",
        ));
    }
    Ok(bytes)
}

fn catalog(host: &cpal::Host, maximum: usize, generation: u64) -> Result<Vec<u8>> {
    let default_in = host.default_input_device().and_then(|d| d.id().ok());
    let default_out = host.default_output_device().and_then(|d| d.id().ok());
    let mut devices = Vec::new();
    let mut truncated = false;
    for (index, device) in host.devices()?.enumerate() {
        if index >= maximum {
            truncated = true;
            break;
        }
        let id = device.id()?;
        let description = device.description()?;
        let name: String = description.name().chars().take(512).collect();
        if id.to_string().len() > 4096 {
            return Err(AudioError::new(
                ErrorKind::Limit,
                "Audio device ID exceeds its byte budget",
            ));
        }
        devices.push(serde_json::json!({"id":id.to_string(),"name":name,
            "input":device.supports_input(),"output":device.supports_output(),
            "defaultInput":default_in.as_ref()==Some(&id),"defaultOutput":default_out.as_ref()==Some(&id)}));
    }
    encode(
        &serde_json::json!({"generation":generation,"host":format!("{:?}",host.id()),"devices":devices,"truncated":truncated}),
    )
}

struct OwnedStream {
    device: Option<cpal::Stream>,
    stream: Arc<Stream>,
    last_version: u64,
}
impl Drop for OwnedStream {
    fn drop(&mut self) {
        if let Some(device) = self.device.take() {
            let _ = device.pause();
            drop(device);
        }
        let failure = self.stream.stats.failure.load(Ordering::Acquire);
        self.stream
            .finish((failure != 0).then(|| callback_failure(&self.stream.stats, failure)));
    }
}

fn run_worker(shared: &Arc<Shared>, receive: mpsc::Receiver<Command>) -> Result<()> {
    prepare_worker()?;
    #[cfg(target_os = "android")]
    if !ANDROID_CONTEXT.load(Ordering::Acquire) {
        return Err(AudioError::new(
            ErrorKind::Internal,
            "NativeKit Android audio host is not initialized",
        ));
    }
    let host = match &shared.config.host {
        None => cpal::default_host(),
        Some(name) => {
            let id = cpal::available_hosts()
                .into_iter()
                .find(|id| id.name().eq_ignore_ascii_case(name))
                .ok_or_else(|| {
                    AudioError::new(
                        ErrorKind::Unsupported,
                        "Requested audio host is unavailable",
                    )
                })?;
            cpal::host_from_id(id)?
        }
    };
    *lock(&shared.devices) = Some(catalog(&host, shared.config.maximum_devices, 1)?);
    shared.state.store(1, Ordering::Release);
    shared.notify();
    let mut streams = HashMap::<u64, OwnedStream>::new();
    let mut generation = 1u64;
    while !shared.stop.load(Ordering::Acquire) {
        while let Ok(command) = receive.try_recv() {
            match command {
                Command::Open(id, pending) => {
                    let stream = pending.0.clone();
                    if shared.stop.load(Ordering::Acquire) || stream.close.load(Ordering::Acquire) {
                        stream.finish(None);
                    } else {
                        match open_stream(&host, stream.clone()) {
                            Ok(device) => {
                                streams.insert(
                                    id,
                                    OwnedStream {
                                        device: Some(device),
                                        stream,
                                        last_version: 0,
                                    },
                                );
                            }
                            Err(error) => stream.finish(Some(error)),
                        }
                    }
                    shared.notify();
                }
            }
        }
        let mut changed = false;
        streams.retain(|_, owned| {
            let failure = owned.stream.stats.failure.load(Ordering::Acquire);
            if owned.stream.close.load(Ordering::Acquire) || failure != 0 {
                // Drop the OS stream before publishing terminal state. The callback never
                // references managed memory and retains its own ring/stats until OS disposal.
                changed = true;
                return false;
            }
            let version = owned.stream.stats.version.load(Ordering::Acquire);
            if version != owned.last_version {
                changed = true;
                owned.last_version = version;
            }
            true
        });
        if shared.refresh.swap(false, Ordering::AcqRel) {
            generation = generation.saturating_add(1);
            *lock(&shared.devices) =
                Some(catalog(&host, shared.config.maximum_devices, generation)?);
            changed = true;
        }
        if changed {
            shared.notify();
        }
        thread::park_timeout(Duration::from_millis(2));
    }
    streams.clear();
    while let Ok(Command::Open(_, pending)) = receive.try_recv() {
        pending.0.finish(None);
    }
    Ok(())
}

fn select_format(
    device: &cpal::Device,
    request: &StreamRequest,
) -> Result<cpal::SupportedStreamConfig> {
    let default = match request.direction {
        Direction::Input => device.default_input_config(),
        Direction::Output => device.default_output_config(),
    }?;
    let rate = request.sample_rate.unwrap_or(default.sample_rate());
    let channels = request.channels.unwrap_or(default.channels());
    if !(8000..=384000).contains(&rate) || !(1..=8).contains(&channels) {
        return Err(AudioError::new(
            ErrorKind::Unsupported,
            "Device's default PCM format exceeds SDK limits",
        ));
    }
    let configurations: Vec<_> = match request.direction {
        Direction::Input => device.supported_input_configs()?.take(4096).collect(),
        Direction::Output => device.supported_output_configs()?.take(4096).collect(),
    };
    configurations
        .into_iter()
        .filter(|c| {
            c.channels() == channels && c.min_sample_rate() <= rate && c.max_sample_rate() >= rate
        })
        .max_by_key(|c| match c.sample_format() {
            cpal::SampleFormat::F32 => 5,
            cpal::SampleFormat::F64 => 4,
            cpal::SampleFormat::I32 => 3,
            cpal::SampleFormat::I24 => 2,
            cpal::SampleFormat::I16 => 1,
            _ => 0,
        })
        .map(|c| c.with_sample_rate(rate))
        .ok_or_else(|| {
            AudioError::new(
                ErrorKind::Unsupported,
                "Requested PCM rate/channel count is unsupported",
            )
        })
}

fn callback_error(stats: &Stats, error: cpal::Error) {
    match error.kind() {
        cpal::ErrorKind::Xrun => {
            stats.xruns.fetch_add(1, Ordering::Relaxed);
        }
        cpal::ErrorKind::RealtimeDenied => {}
        kind => {
            if !stats.failure_claimed.swap(true, Ordering::AcqRel) {
                if let Some(message) = error.message() {
                    let mut end = message.len().min(stats.failure_message.len());
                    while !message.is_char_boundary(end) {
                        end -= 1;
                    }
                    for (slot, byte) in stats.failure_message.iter().zip(&message.as_bytes()[..end])
                    {
                        slot.store(*byte, Ordering::Relaxed);
                    }
                    stats.failure_length.store(end, Ordering::Relaxed);
                }
                stats
                    .failure
                    .store(error_code(error_kind(kind)), Ordering::Release);
            }
        }
    }
    stats.changed();
}
fn error_code(kind: ErrorKind) -> u32 {
    kind as u32 + 1
}
fn callback_failure(stats: &Stats, code: u32) -> AudioError {
    let kind = [
        ErrorKind::InvalidInput,
        ErrorKind::Unsupported,
        ErrorKind::PermissionDenied,
        ErrorKind::NoDevice,
        ErrorKind::DeviceBusy,
        ErrorKind::DeviceLost,
        ErrorKind::Interrupted,
        ErrorKind::Closed,
        ErrorKind::Limit,
        ErrorKind::Backend,
        ErrorKind::Internal,
    ]
    .get(code.saturating_sub(1) as usize)
    .copied()
    .unwrap_or(ErrorKind::Backend);
    let length = stats.failure_length.load(Ordering::Relaxed);
    let bytes: Vec<u8> = stats.failure_message[..length]
        .iter()
        .map(|b| b.load(Ordering::Relaxed))
        .collect();
    AudioError::new(
        kind,
        if bytes.is_empty() {
            "Audio device stopped; close this stream and reopen it explicitly".into()
        } else {
            String::from_utf8_lossy(&bytes).into_owned()
        },
    )
}

#[cfg(test)]
mod callback_tests {
    use super::*;
    #[test]
    fn callback_errors_are_bounded_utf8_and_preserve_the_first_failure_without_allocation() {
        let stats = Stats::new(Instant::now());
        let message = "Ж".repeat(400);
        let error = cpal::Error::with_message(cpal::ErrorKind::DeviceNotAvailable, message.clone());
        let other = cpal::Error::new(cpal::ErrorKind::PermissionDenied);
        let fatal_probe = Stats::new(Instant::now());
        let allocations = crate::allocation_probe::calls(|| {
            // CPAL can create an owned error message itself. Probe SDK work using
            // borrowed messages so the allocator observes no dependency-owned frees.
            callback_error(
                &stats,
                cpal::Error::with_message(cpal::ErrorKind::Xrun, "temporary"),
            );
            callback_error(
                &fatal_probe,
                cpal::Error::with_message(cpal::ErrorKind::PermissionDenied, "denied"),
            );
        });
        assert_eq!(allocations, 0);
        assert_eq!(
            callback_failure(&fatal_probe, fatal_probe.failure.load(Ordering::Acquire)).message,
            "denied"
        );
        assert_eq!(stats.failure.load(Ordering::Acquire), 0);
        assert_eq!(stats.xruns.load(Ordering::Relaxed), 1);
        callback_error(&stats, error);
        callback_error(&stats, other);
        let failure = callback_failure(&stats, stats.failure.load(Ordering::Acquire));
        assert_eq!(failure.kind, ErrorKind::DeviceLost);
        assert_eq!(failure.message, &message[..512]);
    }
}

fn open_stream(host: &cpal::Host, stream: Arc<Stream>) -> Result<cpal::Stream> {
    let request = &stream.request;
    let device = if let Some(id) = &request.device_id {
        let id = id
            .parse()
            .map_err(|_| AudioError::invalid("Invalid audio device ID"))?;
        host.device_by_id(&id)
    } else {
        match request.direction {
            Direction::Input => host.default_input_device(),
            Direction::Output => host.default_output_device(),
        }
    }
    .ok_or_else(|| AudioError::new(ErrorKind::NoDevice, "No matching audio device"))?;
    let supported = select_format(&device, request)?;
    let format = supported.sample_format();
    let mut config = supported.config();
    if let Some(frames) = request.buffer_frames {
        if let cpal::SupportedBufferSize::Range { min, max } = supported.buffer_size() {
            if frames >= *min && frames <= *max {
                config.buffer_size = cpal::BufferSize::Fixed(frames);
            }
        }
    }
    let rate = config.sample_rate;
    let channels = config.channels;
    stream
        .channels
        .store(u32::from(channels), Ordering::Release);
    macro_rules! build {
        ($sample:ty) => {
            match request.direction {
                Direction::Input => input::<$sample>(&device, config, &stream),
                Direction::Output => output::<$sample>(&device, config, &stream),
            }
        };
    }
    let device_stream = match format {
        cpal::SampleFormat::I8 => build!(i8),
        cpal::SampleFormat::I16 => build!(i16),
        cpal::SampleFormat::I24 => build!(cpal::I24),
        cpal::SampleFormat::I32 => build!(i32),
        cpal::SampleFormat::I64 => build!(i64),
        cpal::SampleFormat::U8 => build!(u8),
        cpal::SampleFormat::U16 => build!(u16),
        cpal::SampleFormat::U32 => build!(u32),
        cpal::SampleFormat::U64 => build!(u64),
        cpal::SampleFormat::F32 => build!(f32),
        cpal::SampleFormat::F64 => build!(f64),
        _ => {
            return Err(AudioError::new(
                ErrorKind::Unsupported,
                "Device sample format is unsupported",
            ));
        }
    }?;
    if stream.close.load(Ordering::Acquire) || stream.owner.stop.load(Ordering::Acquire) {
        return Err(AudioError::closed());
    }
    let head = encode(
        &serde_json::json!({"direction":request.direction,"deviceId":device.id()?.to_string(),
        "sampleRate":rate,"channels":channels,"queueFrames":request.queue_frames,
        "callbackFrames":device_stream.buffer_size().ok(),"hardwareSampleFormat":format.to_string()}),
    )?;
    device_stream.play()?;
    *lock(&stream.head) = Some(head);
    stream.state.store(1, Ordering::Release);
    Ok(device_stream)
}

fn input<T: cpal::SizedSample>(
    device: &cpal::Device,
    config: cpal::StreamConfig,
    stream: &Arc<Stream>,
) -> Result<cpal::Stream>
where
    f32: cpal::FromSample<T>,
{
    let channels = usize::from(config.channels);
    let rate = config.sample_rate;
    let (mut producer, consumer) = rtrb::RingBuffer::new(stream.request.queue_frames);
    *lock(&stream.io) = Some(Io::Input {
        consumer,
        expected: 0,
    });
    let data = stream.stats.clone();
    let errors = stream.stats.clone();
    let mut timeline = pcm::CaptureTimeline::default();
    Ok(device.build_input_stream::<T, _, _>(
        config,
        move |samples, info| {
            let stamp = info.timestamp();
            let delay = pcm::nanos(stamp.callback.duration_since(stamp.capture));
            data.latency_ns.store(delay, Ordering::Relaxed);
            let start = timeline.start(
                data.now_ns().saturating_sub(delay),
                samples.len() / channels,
                rate,
            );
            pcm::capture(&mut producer, samples, channels, rate, start, &data);
        },
        move |error| callback_error(&errors, error),
        Some(Duration::from_secs(2)),
    )?)
}

fn output<T: cpal::SizedSample + cpal::FromSample<f32>>(
    device: &cpal::Device,
    config: cpal::StreamConfig,
    stream: &Arc<Stream>,
) -> Result<cpal::Stream> {
    let channels = usize::from(config.channels);
    let (producer, mut consumer) = rtrb::RingBuffer::new(stream.request.queue_frames);
    *lock(&stream.io) = Some(Io::Output(producer));
    let data = stream.stats.clone();
    let errors = stream.stats.clone();
    Ok(device.build_output_stream::<T, _, _>(
        config,
        move |samples, info| {
            let stamp = info.timestamp();
            data.latency_ns.store(
                pcm::nanos(stamp.playback.duration_since(stamp.callback)),
                Ordering::Relaxed,
            );
            pcm::render(&mut consumer, samples, channels, &data);
        },
        move |error| callback_error(&errors, error),
        Some(Duration::from_secs(2)),
    )?)
}

#[cfg(unix)]
fn prepare_worker() -> Result<()> {
    let mut signals = unsafe { std::mem::zeroed::<libc::sigset_t>() };
    if unsafe { libc::sigemptyset(&mut signals) } != 0
        || unsafe { libc::sigaddset(&mut signals, libc::SIGPIPE) } != 0
        || unsafe { libc::pthread_sigmask(libc::SIG_BLOCK, &signals, std::ptr::null_mut()) } != 0
    {
        return Err(AudioError::new(
            ErrorKind::Internal,
            "Cannot configure audio worker signals",
        ));
    }
    Ok(())
}
#[cfg(not(unix))]
fn prepare_worker() -> Result<()> {
    Ok(())
}

#[cfg(target_os = "android")]
static ANDROID_CONTEXT: AtomicBool = AtomicBool::new(false);
#[cfg(target_os = "android")]
static ANDROID_INITIALIZE: Mutex<()> = Mutex::new(());
/// SDK host owns these global references until every runtime has joined. No application adapter.
#[cfg(target_os = "android")]
pub(crate) unsafe fn initialize_android(vm: *mut c_void, context: *mut c_void) -> Result<()> {
    if vm.is_null() || context.is_null() {
        return Err(AudioError::invalid("Invalid Android audio context"));
    }
    let _guard = lock(&ANDROID_INITIALIZE);
    if ANDROID_CONTEXT.load(Ordering::Acquire) {
        return Err(AudioError::new(
            ErrorKind::InvalidInput,
            "Android audio context is already initialized",
        ));
    }
    unsafe {
        ndk_context::initialize_android_context(vm, context);
    }
    ANDROID_CONTEXT.store(true, Ordering::Release);
    Ok(())
}
