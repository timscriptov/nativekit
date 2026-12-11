use super::gst::{self, Object, P};
use crate::Result;
use std::{
    io::Write,
    ptr,
    sync::OnceLock,
    time::{Duration, Instant},
};
const MAX_INPUT: u64 = 8 * 1024 * 1024;
#[derive(Clone, Debug)]
pub(super) struct Codecs {
    pub aac: String,
    pub h264: String,
    pub audio_error: String,
    pub video_error: String,
}
pub(super) struct Encoder {
    // Drop order is deliberate: stop/unref the graph before revoking pad probes.
    pub pipeline: Object,
    audio: Object,
    video: Option<Object>,
    output: Object,
    eos: bool,
    container: super::fragment::Output,
    audio_time: gst::TimingProbe,
    video_time: Option<gst::TimingProbe>,
}
impl Encoder {
    pub fn open(aac: &str, h264: Option<&str>, width: u32, height: u32) -> Result<Self> {
        let api = gst::api()?;
        let mut description = format!(
            "mp4mux name=mux fragment-duration=1000 streamable=true ! appsink name=encoded sync=false max-buffers=16 drop=false enable-last-sample=false appsrc name=pcm is-live=false format=time block=false max-bytes={MAX_INPUT} caps=\"audio/x-raw,format=S16LE,channels=1,rate=48000,layout=interleaved\" ! audioconvert ! {aac} ! aacparse name=audio_timing ! queue max-size-buffers=8 max-size-bytes=1048576 max-size-time=0 ! mux.audio_0"
        );
        if let Some(h264) = h264 {
            description.push_str(&format!(" appsrc name=rgba is-live=false format=time block=false max-bytes={MAX_INPUT} caps=\"video/x-raw,format=RGBA,width={width},height={height},framerate=30/1\" ! videoconvert ! {h264} ! h264parse name=video_timing config-interval=-1 ! video/x-h264,stream-format=avc,alignment=au ! queue max-size-buffers=8 max-size-bytes=8388608 max-size-time=0 ! mux.video_0"));
        }
        let pipeline = api.graph(&description, false)?;
        let audio = pipeline.named(c"pcm")?;
        let video = if h264.is_some() {
            Some(pipeline.named(c"rgba")?)
        } else {
            None
        };
        let output = pipeline.named(c"encoded")?;
        let audio_time = pipeline.named(c"audio_timing")?.observe_encoded_time()?;
        let video_time = if h264.is_some() {
            Some(pipeline.named(c"video_timing")?.observe_encoded_time()?)
        } else {
            None
        };
        let mut encoder = Self {
            pipeline,
            audio,
            video,
            output,
            eos: false,
            container: super::fragment::Output::new(h264.is_some()),
            audio_time,
            video_time,
        };
        encoder.pipeline.start()?;
        Ok(encoder)
    }
    fn push(source: &Object, bytes: &[u8], pts: i64, duration: i64) -> Result<()> {
        if pts < 0 || duration <= 0 || bytes.len() > MAX_INPUT as usize {
            return Err("Invalid encoder input timestamp/buffer".into());
        }
        let api = source.api;
        if unsafe { (api.queued)(source.pointer) }.saturating_add(bytes.len() as u64) > MAX_INPUT {
            return Err("Capture encoder input queue exceeded its budget".into());
        }
        let pts = u64::try_from(pts)
            .unwrap()
            .checked_mul(1000)
            .ok_or("Encoder timestamp overflow")?;
        let duration = u64::try_from(duration)
            .unwrap()
            .checked_mul(1000)
            .ok_or("Encoder duration overflow")?;
        let buffer = unsafe { (api.allocate)(ptr::null_mut(), bytes.len(), ptr::null_mut()) };
        if buffer.is_null() {
            return Err("Allocate capture encoder input".into());
        }
        if unsafe { (api.fill)(buffer, 0, bytes.as_ptr(), bytes.len()) } != bytes.len() {
            unsafe { (api.unref)(buffer as P) }
            return Err("Fill capture encoder input".into());
        }
        unsafe {
            (*buffer).pts = pts;
            (*buffer).dts = pts;
            (*buffer).duration = duration;
            (*buffer).offset = u64::MAX;
            (*buffer).offset_end = u64::MAX;
        }
        let result = unsafe { (api.push)(source.pointer, buffer) };
        if result != 0 {
            return Err(format!("Capture encoder rejected input ({result})"));
        }
        Ok(())
    }
    pub fn audio(&mut self, bytes: &[u8], pts: i64) -> Result<()> {
        Self::push(
            &self.audio,
            bytes,
            pts,
            ((bytes.len() / 2) as i64) * 1_000_000 / 48000,
        )
    }
    pub fn video(&mut self, bytes: &[u8], pts: i64) -> Result<()> {
        Self::push(
            self.video.as_ref().ok_or("Missing video encoder")?,
            bytes,
            pts,
            1_000_000 / 30,
        )
    }
    pub fn drain(&mut self, writer: &mut impl Write, timeout: u64) -> Result<usize> {
        let mut samples = 0;
        while samples < 32 {
            let Some(sample) = gst::pull(&self.output, if samples == 0 { timeout } else { 0 })
            else {
                break;
            };
            let starts = [
                self.audio_time.first()?,
                self.video_time
                    .as_ref()
                    .map(gst::TimingProbe::first)
                    .transpose()?
                    .flatten(),
            ];
            gst::mapped(&sample, 16 * 1024 * 1024, |bytes| {
                self.container.write(bytes, writer, starts)
            })?;
            samples += 1;
        }
        self.eos |= self.pipeline.api.bus(self.pipeline.pointer)?;
        Ok(samples)
    }
    pub fn end(&mut self) -> Result<()> {
        for source in std::iter::once(&self.audio).chain(self.video.iter()) {
            let result = unsafe { (source.api.finish)(source.pointer) };
            if result != 0 {
                return Err(format!("Signal encoder EOS ({result})"));
            }
        }
        Ok(())
    }
    pub fn ended(&self) -> bool {
        self.eos && unsafe { (self.output.api.eos)(self.output.pointer) } != 0
    }
    pub fn validate_finished(&mut self, writer: &mut (impl Write + std::io::Seek)) -> Result<()> {
        if self.ended() {
            self.container.finalize(writer)
        } else {
            Err("Recording muxer produced no complete MP4 output".into())
        }
    }
}
fn verify(aac: &str, h264: Option<&str>, cancel: &dyn Fn() -> bool) -> Result<()> {
    if cancel() {
        return Err("Capture codec probe was cancelled".into());
    }
    let mut encoder = Encoder::open(aac, h264, 640, 480)?;
    let mut output = std::io::Cursor::new(Vec::new());
    for step in 0..4 {
        if cancel() {
            return Err("Capture codec probe was cancelled".into());
        }
        encoder.audio(&[0; 960], step * 10_000)?;
        if h264.is_some() && step < 2 {
            encoder.video(&vec![128; 640 * 480 * 4], step * 33_333)?;
        }
        encoder.drain(&mut output, 0)?;
    }
    encoder.end()?;
    let deadline = Instant::now() + Duration::from_secs(3);
    while !encoder.ended() {
        if cancel() {
            return Err("Capture codec probe was cancelled".into());
        }
        encoder.drain(&mut output, 10_000_000)?;
        if Instant::now() >= deadline {
            return Err("Capture codec/muxer probe timed out".into());
        }
        if output.get_ref().len() > 4 * 1024 * 1024 {
            return Err("Capture codec probe output exceeded budget".into());
        }
    }
    encoder.validate_finished(&mut output)?;
    let output = output.into_inner();
    if !output.windows(4).any(|p| p == b"ftyp") || !output.windows(4).any(|p| p == b"moov") {
        return Err("Capture codec probe did not produce an MP4 header".into());
    }
    Ok(())
}
fn probe(cancel: &dyn Fn() -> bool) -> Result<Codecs> {
    let mut codecs = Codecs {
        aac: String::new(),
        h264: String::new(),
        audio_error: "No AAC encoder/muxer combination is available".into(),
        video_error: "No H.264 encoder/muxer combination is available".into(),
    };
    let Ok(api) = gst::api() else {
        codecs.audio_error = "GStreamer capture is not installed".into();
        return Ok(codecs);
    };
    for candidate in [
        "avenc_aac bitrate=128000",
        "voaacenc bitrate=128000",
        "mfaacenc bitrate=128000",
        "fdkaacenc bitrate=128000",
    ] {
        if cancel() {
            return Err("Capture codec probe was cancelled".into());
        }
        if !api.has(candidate.split_whitespace().next().unwrap()) {
            continue;
        }
        match verify(candidate, None, cancel) {
            Ok(()) => {
                codecs.aac = candidate.into();
                codecs.audio_error.clear();
                break;
            }
            Err(error) => codecs.audio_error = error,
        }
    }
    if codecs.aac.is_empty() {
        return Ok(codecs);
    }
    for candidate in [
        "x264enc tune=zerolatency bframes=0 key-int-max=30 bitrate=2000 speed-preset=ultrafast",
        "openh264enc bitrate=2000000 gop-size=30",
        "mfh264enc bitrate=2000 gop-size=30 bframes=0 low-latency=true",
    ] {
        if cancel() {
            return Err("Capture codec probe was cancelled".into());
        }
        if !api.has(candidate.split_whitespace().next().unwrap()) {
            continue;
        }
        match verify(&codecs.aac, Some(candidate), cancel) {
            Ok(()) => {
                codecs.h264 = candidate.into();
                codecs.video_error.clear();
                break;
            }
            Err(error) => codecs.video_error = error,
        }
    }
    Ok(codecs)
}
static CODECS: OnceLock<Codecs> = OnceLock::new();
pub(super) fn codecs() -> &'static Codecs {
    CODECS.get_or_init(|| probe(&|| false).expect("Uncancelled codec probe"))
}
pub(super) fn for_owner(owner: &crate::Shared) -> Result<Codecs> {
    if let Some(codecs) = CODECS.get() {
        return Ok(codecs.clone());
    }
    let codecs = probe(&|| owner.finishing())?;
    let _ = CODECS.set(codecs.clone());
    Ok(codecs)
}
