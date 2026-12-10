//! VideoToolbox on iOS/macOS. Codec callbacks never borrow application sources.
#![allow(non_snake_case)]
use crate::video_avc::AvcConfig;
use crate::video_decoder::{HardwarePreference, VideoBackend, VideoFrame, VideoFrameOptions};
use crate::video_pixels::{Converter, Plane, Profile};
use crate::{ErrorKind, MediaError, Result, VideoInfo, VideoPacket};
use std::{
    collections::{HashMap, VecDeque},
    ffi::c_void,
    ptr,
    sync::{Arc, Condvar, Mutex, mpsc},
    thread::{self, JoinHandle},
    time::Duration,
};
type Ref = *const c_void;
#[repr(C)]
#[derive(Clone, Copy)]
struct Time {
    value: i64,
    scale: i32,
    flags: u32,
    epoch: i64,
}
impl Time {
    fn new(nanos: i64) -> Self {
        Self {
            value: nanos,
            scale: 1_000_000_000,
            flags: 1,
            epoch: 0,
        }
    }
    fn nanos(self) -> Result<i64> {
        if self.flags & 1 == 0 || self.flags & 0x1c != 0 || self.scale <= 0 || self.epoch != 0 {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Invalid decoded video time",
            ));
        }
        i64::try_from(i128::from(self.value) * 1_000_000_000 / i128::from(self.scale))
            .map_err(|_| MediaError::new(ErrorKind::Limit, "Video time overflow"))
    }
}
#[repr(C)]
struct Timing {
    duration: Time,
    pts: Time,
    dts: Time,
}
#[repr(C)]
struct OutputCallback {
    callback: unsafe extern "C" fn(*mut c_void, *mut c_void, i32, u32, Ref, Time, Time),
    context: *mut c_void,
}

// Retained system frameworks keep static SDK consumers free of linker adapters.
struct Library(*mut c_void);
unsafe impl Send for Library {}
unsafe impl Sync for Library {}
unsafe extern "C" {
    fn dlopen(path: *const i8, flags: i32) -> *mut c_void;
    fn dlsym(handle: *mut c_void, name: *const i8) -> *mut c_void;
    fn dlclose(handle: *mut c_void) -> i32;
}
impl Library {
    fn open(path: &str) -> Result<Self> {
        let p = std::ffi::CString::new(path).unwrap();
        let value = unsafe { dlopen(p.as_ptr(), 6) };
        if value.is_null() {
            Err(MediaError::new(
                ErrorKind::Unsupported,
                "Apple video framework is unavailable",
            ))
        } else {
            Ok(Self(value))
        }
    }
    unsafe fn symbol<T: Copy>(&self, name: &[u8]) -> Result<T> {
        let p = self.address(name)?;
        if std::mem::size_of::<T>() != std::mem::size_of::<Ref>() {
            return Err(MediaError::new(
                ErrorKind::Internal,
                "Invalid Apple API type",
            ));
        }
        Ok(unsafe { std::mem::transmute_copy(&p) })
    }
    fn address(&self, name: &[u8]) -> Result<Ref> {
        let p = unsafe { dlsym(self.0, name.as_ptr().cast()) };
        if p.is_null() {
            Err(MediaError::new(
                ErrorKind::Unsupported,
                "Apple video framework symbol is unavailable",
            ))
        } else {
            Ok(p.cast_const())
        }
    }
}
impl Drop for Library {
    fn drop(&mut self) {
        unsafe {
            dlclose(self.0);
        }
    }
}
macro_rules! functions {
 ($( $lib:literal : fn $name:ident ( $( $arg:ident : $ty:ty ),* ) $( -> $ret:ty )? ; )*)=>{
  struct Functions {$( $name:unsafe extern "C" fn($( $ty ),*) $( -> $ret )?, )*}
  impl Functions {fn load(libs:&[Library;4])->Result<Self>{Ok(Self{$( $name:unsafe{libs[$lib].symbol(concat!(stringify!($name),"\0").as_bytes())?}, )*})}}
  $(unsafe fn $name($( $arg:$ty ),*) $( -> $ret )? {unsafe{(api().functions.$name)($( $arg ),*)}})*
 }
}
functions! {
0: fn CFRetain(value:Ref)->Ref;
0: fn CFRelease(value:Ref);
0: fn CFNumberCreate(allocator:Ref,kind:isize,value:Ref)->Ref;
0: fn CFBooleanGetValue(value:Ref)->u8;
0: fn CFDataCreate(allocator:Ref,bytes:*const u8,length:isize)->Ref;
0: fn CFStringCreateWithCString(allocator:Ref,text:*const i8,encoding:u32)->Ref;
0: fn CFDictionaryCreate(allocator:Ref,keys:*const Ref,values:*const Ref,count:isize,key_callbacks:Ref,value_callbacks:Ref)->Ref;
1: fn CMVideoFormatDescriptionCreateFromH264ParameterSets(allocator:Ref,count:usize,sets:*const *const u8,sizes:*const usize,nal_length:i32,out:*mut Ref)->i32;
1: fn CMVideoFormatDescriptionCreate(allocator:Ref,codec:u32,width:i32,height:i32,extensions:Ref,out:*mut Ref)->i32;
1: fn CMBlockBufferCreateWithMemoryBlock(allocator:Ref,memory:*mut c_void,length:usize,block_allocator:Ref,custom:Ref,offset:usize,data_length:usize,flags:u32,out:*mut Ref)->i32;
1: fn CMBlockBufferReplaceDataBytes(source:Ref,block:Ref,offset:usize,length:usize)->i32;
1: fn CMSampleBufferCreateReady(allocator:Ref,data:Ref,format:Ref,count:isize,timing_count:isize,timing:*const Timing,size_count:isize,sizes:*const usize,out:*mut Ref)->i32;
2: fn VTDecompressionSessionCreate(allocator:Ref,format:Ref,specification:Ref,attributes:Ref,callback:*const OutputCallback,out:*mut Ref)->i32;
2: fn VTDecompressionSessionDecodeFrame(session:Ref,sample:Ref,flags:u32,context:*mut c_void,out_flags:*mut u32)->i32;
2: fn VTDecompressionSessionWaitForAsynchronousFrames(session:Ref)->i32;
2: fn VTDecompressionSessionInvalidate(session:Ref);
2: fn VTSessionCopyProperty(session:Ref,key:Ref,allocator:Ref,out:*mut Ref)->i32;
3: fn CVPixelBufferLockBaseAddress(buffer:Ref,flags:u64)->i32;
3: fn CVPixelBufferUnlockBaseAddress(buffer:Ref,flags:u64)->i32;
3: fn CVPixelBufferGetWidth(buffer:Ref)->usize;
3: fn CVPixelBufferGetHeight(buffer:Ref)->usize;
3: fn CVPixelBufferGetPixelFormatType(buffer:Ref)->u32;
3: fn CVPixelBufferGetPlaneCount(buffer:Ref)->usize;
3: fn CVPixelBufferGetBaseAddressOfPlane(buffer:Ref,plane:usize)->*const u8;
3: fn CVPixelBufferGetBytesPerRowOfPlane(buffer:Ref,plane:usize)->usize;
3: fn CVPixelBufferGetHeightOfPlane(buffer:Ref,plane:usize)->usize;
}
struct Api {
    functions: Functions,
    _libraries: [Library; 4],
    kCFTypeDictionaryKeyCallBacks: Ref,
    kCFTypeDictionaryValueCallBacks: Ref,
    kCFBooleanTrue: Ref,
    kCFBooleanFalse: Ref,
    kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms: Ref,
    kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder: Ref,
    kVTDecompressionPropertyKey_UsingHardwareAcceleratedVideoDecoder: Ref,
    kCVPixelBufferPixelFormatTypeKey: Ref,
    kCVPixelBufferIOSurfacePropertiesKey: Ref,
}
// Immutable API/constants refer to the four libraries retained for process lifetime.
unsafe impl Send for Api {}
unsafe impl Sync for Api {}
static API: std::sync::OnceLock<Result<Api>> = std::sync::OnceLock::new();
impl Api {
    fn load() -> Result<Self> {
        let libs = [
            Library::open("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation")?,
            Library::open("/System/Library/Frameworks/CoreMedia.framework/CoreMedia")?,
            Library::open("/System/Library/Frameworks/VideoToolbox.framework/VideoToolbox")?,
            Library::open("/System/Library/Frameworks/CoreVideo.framework/CoreVideo")?,
        ];
        let functions = Functions::load(&libs)?;
        Ok(Self {
            functions,
            kCFTypeDictionaryKeyCallBacks: libs[0].address(b"kCFTypeDictionaryKeyCallBacks\0")?,
            kCFTypeDictionaryValueCallBacks: libs[0]
                .address(b"kCFTypeDictionaryValueCallBacks\0")?,
            kCFBooleanTrue: unsafe { *(libs[0].address(b"kCFBooleanTrue\0")? as *const Ref) },
            kCFBooleanFalse: unsafe { *(libs[0].address(b"kCFBooleanFalse\0")? as *const Ref) },
            kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms: unsafe {
                *(libs[1]
                    .address(b"kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms\0")?
                    as *const Ref)
            },
            kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder: unsafe {
                *(libs[2].address(
                    b"kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder\0",
                )? as *const Ref)
            },
            kVTDecompressionPropertyKey_UsingHardwareAcceleratedVideoDecoder: unsafe {
                *(libs[2].address(
                    b"kVTDecompressionPropertyKey_UsingHardwareAcceleratedVideoDecoder\0",
                )? as *const Ref)
            },
            kCVPixelBufferPixelFormatTypeKey: unsafe {
                *(libs[3].address(b"kCVPixelBufferPixelFormatTypeKey\0")? as *const Ref)
            },
            kCVPixelBufferIOSurfacePropertiesKey: unsafe {
                *(libs[3].address(b"kCVPixelBufferIOSurfacePropertiesKey\0")? as *const Ref)
            },
            _libraries: libs,
        })
    }
}
fn api() -> &'static Api {
    API.get()
        .and_then(|v| v.as_ref().ok())
        .expect("Apple media API initialized")
}

struct Owned(Ref);
impl Drop for Owned {
    fn drop(&mut self) {
        if !self.0.is_null() {
            unsafe {
                CFRelease(self.0);
            }
        }
    }
}
// CoreVideo buffers are retained and transferred once; their pixel memory is
// accessed only while locked by the serialized SDK reader.
unsafe impl Send for Owned {}
fn status(code: i32, kind: ErrorKind, stage: &str) -> Result<()> {
    if code == 0 {
        Ok(())
    } else {
        Err(MediaError::new(kind, format!("{stage} ({code})")))
    }
}
fn dictionary(entries: &[(Ref, Ref)]) -> Result<Owned> {
    let keys: Vec<_> = entries.iter().map(|e| e.0).collect();
    let values: Vec<_> = entries.iter().map(|e| e.1).collect();
    let value = unsafe {
        CFDictionaryCreate(
            ptr::null(),
            keys.as_ptr(),
            values.as_ptr(),
            entries.len() as isize,
            api().kCFTypeDictionaryKeyCallBacks,
            api().kCFTypeDictionaryValueCallBacks,
        )
    };
    if value.is_null() {
        Err(MediaError::new(
            ErrorKind::Limit,
            "Cannot allocate codec attributes",
        ))
    } else {
        Ok(Owned(value))
    }
}
enum Command {
    Packet(VideoPacket),
    End,
}
struct Decoded {
    image: Owned,
    timestamp: i64,
    duration: u64,
    id: usize,
}
struct Stamp {
    timestamp: i64,
    duration: u64,
}
struct State {
    commands: VecDeque<Command>,
    frames: VecDeque<Decoded>,
    pending: HashMap<usize, Stamp>,
    working: bool,
    reference: Option<i64>,
    watermark: Option<i64>,
    failure: Option<MediaError>,
    closed: bool,
    ended: bool,
}
struct Shared {
    state: Mutex<State>,
    changed: Condvar,
    maximum: usize,
}
impl Shared {
    fn state(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }
    fn check(&self, state: &State) -> Result<()> {
        if let Some(e) = &state.failure {
            Err(e.clone())
        } else if state.closed {
            Err(MediaError::new(
                ErrorKind::Closed,
                "Apple decoder is closed",
            ))
        } else {
            Ok(())
        }
    }
    fn ready(&self, state: &State) -> bool {
        state.frames.front().is_some_and(|frame| {
            (state.ended || state.watermark.is_some_and(|time| frame.timestamp <= time))
                && !state
                    .pending
                    .values()
                    .any(|p| p.timestamp < frame.timestamp)
        })
    }
    fn fail(&self, error: MediaError) {
        let mut s = self.state();
        s.failure.get_or_insert(error);
        self.changed.notify_all();
    }
}
unsafe extern "C" fn output(
    context: *mut c_void,
    source: *mut c_void,
    code: i32,
    _flags: u32,
    image: Ref,
    pts: Time,
    duration: Time,
) {
    let shared = unsafe { &*(context as *const Shared) };
    let mut state = shared.state();
    let original = state
        .pending
        .remove(&(source as usize))
        .map(|p| p.duration)
        .unwrap_or(0);
    if state.closed {
        return;
    }
    if code != 0 {
        state.failure.get_or_insert_with(|| {
            MediaError::new(ErrorKind::Decode, format!("VideoToolbox output ({code})"))
        });
        shared.changed.notify_all();
        return;
    }
    if image.is_null() {
        shared.changed.notify_all();
        return;
    }
    let timestamp = match pts.nanos() {
        Ok(v) => v,
        Err(e) => {
            state.failure.get_or_insert(e);
            shared.changed.notify_all();
            return;
        }
    };
    let duration = duration
        .nanos()
        .ok()
        .and_then(|v| u64::try_from(v).ok())
        .unwrap_or(original);
    while state.frames.len() >= shared.maximum && !state.closed && state.failure.is_none() {
        state = shared
            .changed
            .wait(state)
            .unwrap_or_else(|e| e.into_inner());
    }
    if state.closed || state.failure.is_some() {
        return;
    }
    let retained = unsafe { CFRetain(image) };
    let id = source as usize;
    let at = state
        .frames
        .iter()
        .position(|f| (f.timestamp, f.id) > (timestamp, id))
        .unwrap_or(state.frames.len());
    state.frames.insert(
        at,
        Decoded {
            image: Owned(retained),
            timestamp,
            duration,
            id,
        },
    );
    shared.changed.notify_all();
}
struct Session {
    session: Ref,
    format: Owned,
    avc: Option<AvcConfig>,
}
impl Session {
    fn open(
        info: &VideoInfo,
        preference: HardwarePreference,
        shared: &Arc<Shared>,
    ) -> Result<(Self, Option<bool>)> {
        API.get_or_init(Api::load).as_ref().map_err(Clone::clone)?;
        let mut description = ptr::null();
        let avc = if info.codec == "h264" {
            Some(AvcConfig::from_hex(&info.description_hex)?)
        } else {
            None
        };
        if let Some(config) = &avc {
            let split = |data: &[u8]| -> Vec<usize> {
                let mut out = Vec::new();
                for i in 0..data.len().saturating_sub(3) {
                    if data[i..i + 4] == [0, 0, 0, 1] {
                        out.push(i);
                    }
                }
                out
            };
            let mut sets = Vec::new();
            let mut sizes = Vec::new();
            for data in [&config.sps, &config.pps] {
                let offsets = split(data);
                for (i, &at) in offsets.iter().enumerate() {
                    sets.push(unsafe { data.as_ptr().add(at + 4) });
                    sizes.push(offsets.get(i + 1).copied().unwrap_or(data.len()) - at - 4);
                }
            }
            status(
                unsafe {
                    CMVideoFormatDescriptionCreateFromH264ParameterSets(
                        ptr::null(),
                        sets.len(),
                        sets.as_ptr(),
                        sizes.as_ptr(),
                        config.length_bytes as i32,
                        &mut description,
                    )
                },
                ErrorKind::Unsupported,
                "Create AVC format description",
            )?;
        } else {
            let codec = match info.codec.as_str() {
                "vp8" => u32::from_be_bytes(*b"vp08"),
                "vp9" => u32::from_be_bytes(*b"vp09"),
                _ => {
                    return Err(MediaError::new(
                        ErrorKind::Unsupported,
                        "Apple video codec is unsupported",
                    ));
                }
            };
            let extensions = if info.codec == "vp9" {
                let profile = info
                    .codec_string
                    .split('.')
                    .nth(1)
                    .and_then(|v| v.parse::<u8>().ok())
                    .unwrap_or(0);
                let depth = info
                    .codec_string
                    .split('.')
                    .nth(3)
                    .and_then(|v| v.parse::<u8>().ok())
                    .unwrap_or(8);
                let color = Profile::from_info(info);
                let bytes = [
                    1,
                    0,
                    0,
                    0,
                    profile,
                    10,
                    (depth << 4) | 2 | u8::from(color.full_range),
                    color.primaries,
                    color.transfer,
                    color.matrix,
                    0,
                    0,
                ];
                let key = Owned(unsafe {
                    CFStringCreateWithCString(ptr::null(), c"vpcC".as_ptr(), 0x08000100)
                });
                let data = Owned(unsafe {
                    CFDataCreate(ptr::null(), bytes.as_ptr(), bytes.len() as isize)
                });
                if key.0.is_null() || data.0.is_null() {
                    return Err(MediaError::new(
                        ErrorKind::Limit,
                        "Cannot allocate VP9 configuration",
                    ));
                }
                let atoms = dictionary(&[(key.0, data.0)])?;
                Some(dictionary(&[(
                    api().kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms,
                    atoms.0,
                )])?)
            } else {
                None
            };
            status(
                unsafe {
                    CMVideoFormatDescriptionCreate(
                        ptr::null(),
                        codec,
                        info.width as i32,
                        info.height as i32,
                        extensions.as_ref().map_or(ptr::null(), |v| v.0),
                        &mut description,
                    )
                },
                ErrorKind::Unsupported,
                "Create video format description",
            )?;
        }
        if description.is_null() {
            return Err(MediaError::new(
                ErrorKind::Internal,
                "Video format description is null",
            ));
        }
        let format = Owned(description);
        let pixel = i32::from_be_bytes(if info.color.as_ref().is_some_and(|c| c.full_range) {
            *b"420f"
        } else {
            *b"420v"
        });
        let number = Owned(unsafe { CFNumberCreate(ptr::null(), 3, ptr::addr_of!(pixel).cast()) });
        if number.0.is_null() {
            return Err(MediaError::new(
                ErrorKind::Limit,
                "Cannot allocate pixel format attribute",
            ));
        }
        let surface = dictionary(&[])?;
        let attributes = dictionary(&[
            (api().kCVPixelBufferPixelFormatTypeKey, number.0),
            (api().kCVPixelBufferIOSurfacePropertiesKey, surface.0),
        ])?;
        let enabled = {
            if matches!(preference, HardwarePreference::PreferSoftware) {
                api().kCFBooleanFalse
            } else {
                api().kCFBooleanTrue
            }
        };
        let specification = dictionary(&[(
            api().kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder,
            enabled,
        )])?;
        let callback = OutputCallback {
            callback: output,
            context: Arc::as_ptr(shared).cast_mut().cast(),
        };
        let mut session = ptr::null();
        let mut code = unsafe {
            VTDecompressionSessionCreate(
                ptr::null(),
                format.0,
                specification.0,
                attributes.0,
                &callback,
                &mut session,
            )
        };
        if code != 0 && matches!(preference, HardwarePreference::PreferSoftware) {
            code = unsafe {
                VTDecompressionSessionCreate(
                    ptr::null(),
                    format.0,
                    ptr::null(),
                    attributes.0,
                    &callback,
                    &mut session,
                )
            };
        }
        status(code, ErrorKind::Unsupported, "Create VideoToolbox decoder")?;
        if session.is_null() {
            return Err(MediaError::new(
                ErrorKind::Internal,
                "VideoToolbox session is null",
            ));
        }
        let mut property = ptr::null();
        let hardware = if unsafe {
            VTSessionCopyProperty(
                session,
                api().kVTDecompressionPropertyKey_UsingHardwareAcceleratedVideoDecoder,
                ptr::null(),
                &mut property,
            )
        } == 0
            && !property.is_null()
        {
            let property = Owned(property);
            Some(unsafe { CFBooleanGetValue(property.0) } != 0)
        } else {
            None
        };
        Ok((
            Self {
                session,
                format,
                avc,
            },
            hardware,
        ))
    }
    fn decode(&self, packet: &VideoPacket, id: usize) -> Result<()> {
        let mut block = ptr::null();
        let size = packet.data.len();
        status(
            unsafe {
                CMBlockBufferCreateWithMemoryBlock(
                    ptr::null(),
                    ptr::null_mut(),
                    size,
                    ptr::null(),
                    ptr::null(),
                    0,
                    size,
                    0,
                    &mut block,
                )
            },
            ErrorKind::Limit,
            "Allocate compressed video buffer",
        )?;
        let block = Owned(block);
        status(
            unsafe { CMBlockBufferReplaceDataBytes(packet.data.as_ptr().cast(), block.0, 0, size) },
            ErrorKind::Decode,
            "Copy compressed video buffer",
        )?;
        let duration = i64::try_from(packet.duration_nanos)
            .map_err(|_| MediaError::new(ErrorKind::Limit, "Video duration exceeds signed time"))?;
        let timing = Timing {
            duration: Time::new(duration),
            pts: Time::new(packet.pts_nanos),
            dts: Time::new(packet.dts_nanos),
        };
        let mut sample = ptr::null();
        status(
            unsafe {
                CMSampleBufferCreateReady(
                    ptr::null(),
                    block.0,
                    self.format.0,
                    1,
                    1,
                    &timing,
                    1,
                    &size,
                    &mut sample,
                )
            },
            ErrorKind::Decode,
            "Create compressed video sample",
        )?;
        let sample = Owned(sample);
        let mut flags = 0;
        // Temporal-processing mode permits indefinite buffering until EOS. The
        // SDK instead reorders bounded reference/B-picture groups explicitly.
        status(
            unsafe {
                VTDecompressionSessionDecodeFrame(
                    self.session,
                    sample.0,
                    1,
                    id as *mut c_void,
                    &mut flags,
                )
            },
            ErrorKind::Decode,
            "Decode video sample",
        )
    }
    fn drain(&self) -> Result<()> {
        status(
            unsafe { VTDecompressionSessionWaitForAsynchronousFrames(self.session) },
            ErrorKind::Decode,
            "Drain VideoToolbox frames",
        )
    }
}
impl Drop for Session {
    fn drop(&mut self) {
        unsafe {
            VTDecompressionSessionWaitForAsynchronousFrames(self.session);
            VTDecompressionSessionInvalidate(self.session);
            CFRelease(self.session);
        }
    }
}
pub(crate) struct AppleVideo {
    shared: Arc<Shared>,
    thread: Option<JoinHandle<()>>,
    width: u32,
    height: u32,
    limited: Converter,
    full: Converter,
    maximum_packet: usize,
    hardware: Option<bool>,
    input_ended: bool,
}
impl AppleVideo {
    pub fn open(info: &VideoInfo, options: &VideoFrameOptions) -> Result<Self> {
        let profile = Profile::from_info(info);
        let limited = Converter::new(Profile {
            full_range: false,
            ..profile
        })?;
        let full = Converter::new(Profile {
            full_range: true,
            ..profile
        })?;
        // Two working frames are covered by the common runtime's reservation.
        let shared = Arc::new(Shared {
            state: Mutex::new(State {
                commands: VecDeque::new(),
                frames: VecDeque::new(),
                pending: HashMap::new(),
                working: false,
                reference: None,
                watermark: None,
                failure: None,
                closed: false,
                ended: false,
            }),
            changed: Condvar::new(),
            maximum: options.maximum_buffered_frames + 2,
        });
        let (ready, init) = mpsc::sync_channel(1);
        let state = shared.clone();
        let info = info.clone();
        let preference = options.hardware_preference;
        let width = info.width;
        let height = info.height;
        let thread = thread::Builder::new()
            .name("NativeKit VideoToolbox".into())
            .spawn(move || {
                let (session, hardware) = match Session::open(&info, preference, &state) {
                    Ok(v) => v,
                    Err(e) => {
                        let _ = ready.send(Err(e));
                        return;
                    }
                };
                if ready.send(Ok(hardware)).is_err() {
                    return;
                }
                let mut id = 1usize;
                loop {
                    let command = {
                        let mut s = state.state();
                        while s.commands.is_empty() && !s.closed && s.failure.is_none() {
                            s = state.changed.wait(s).unwrap_or_else(|e| e.into_inner());
                        }
                        if s.closed || s.failure.is_some() {
                            break;
                        }
                        let command = s.commands.pop_front().unwrap();
                        s.working = matches!(&command, Command::Packet(_));
                        command
                    };
                    let result = match command {
                        Command::Packet(packet) => {
                            let reference = match &session.avc {
                                Some(avc) => avc.reference_picture(&packet.data),
                                None => Ok(Some(true)),
                            };
                            let reference = match reference {
                                Ok(v) => v,
                                Err(e) => {
                                    state.fail(e);
                                    break;
                                }
                            };
                            {
                                let mut s = state.state();
                                s.working = false;
                                if reference == Some(true) {
                                    s.watermark = s.reference.replace(packet.pts_nanos);
                                }
                                s.pending.insert(
                                    id,
                                    Stamp {
                                        timestamp: packet.pts_nanos,
                                        duration: packet.duration_nanos,
                                    },
                                );
                            }
                            let result = session.decode(&packet, id);
                            if result.is_err() {
                                state.state().pending.remove(&id);
                            }
                            id = match id.checked_add(1) {
                                Some(id) => id,
                                None => {
                                    state.fail(MediaError::new(
                                        ErrorKind::Limit,
                                        "Video frame identity exhausted",
                                    ));
                                    break;
                                }
                            };
                            result
                        }
                        Command::End => {
                            let result = session.drain();
                            if result.is_ok() {
                                let mut s = state.state();
                                s.ended = true;
                                s.pending.clear();
                                state.changed.notify_all();
                            }
                            result
                        }
                    };
                    if let Err(e) = result {
                        state.fail(e);
                        break;
                    }
                }
                // Unblock callback backpressure before draining during teardown.
                {
                    let mut s = state.state();
                    s.closed = true;
                    state.changed.notify_all();
                }
                drop(session);
            })
            .map_err(|e| MediaError::new(ErrorKind::Limit, e.to_string()))?;
        let mut value = Self {
            shared,
            thread: Some(thread),
            width,
            height,
            limited,
            full,
            maximum_packet: options.demux.maximum_packet_bytes,
            hardware: None,
            input_ended: false,
        };
        value.hardware = init.recv().map_err(|_| {
            MediaError::new(
                ErrorKind::Internal,
                "VideoToolbox worker stopped during initialization",
            )
        })??;
        Ok(value)
    }
    fn convert(&self, frame: Decoded) -> Result<VideoFrame> {
        let image = frame.image.0;
        status(
            unsafe { CVPixelBufferLockBaseAddress(image, 1) },
            ErrorKind::Decode,
            "Lock decoded pixel buffer",
        )?;
        struct Lock(Ref);
        impl Drop for Lock {
            fn drop(&mut self) {
                unsafe {
                    CVPixelBufferUnlockBaseAddress(self.0, 1);
                }
            }
        }
        let _lock = Lock(image);
        if unsafe { CVPixelBufferGetWidth(image) } != self.width as usize
            || unsafe { CVPixelBufferGetHeight(image) } != self.height as usize
        {
            return Err(MediaError::new(
                ErrorKind::FormatChanged,
                "Decoded Apple video dimensions changed",
            ));
        }
        let format = unsafe { CVPixelBufferGetPixelFormatType(image) };
        if ![u32::from_be_bytes(*b"420v"), u32::from_be_bytes(*b"420f")].contains(&format)
            || unsafe { CVPixelBufferGetPlaneCount(image) } != 2
        {
            return Err(MediaError::new(
                ErrorKind::Unsupported,
                "Apple decoder did not provide NV12 planes",
            ));
        }
        let plane = |index| -> Result<(&[u8], usize)> {
            let ptr = unsafe { CVPixelBufferGetBaseAddressOfPlane(image, index) };
            let row = unsafe { CVPixelBufferGetBytesPerRowOfPlane(image, index) };
            let rows = unsafe { CVPixelBufferGetHeightOfPlane(image, index) };
            let len = row
                .checked_mul(rows)
                .filter(|n| *n > 0 && *n <= self.width as usize * self.height as usize * 8)
                .ok_or_else(|| {
                    MediaError::new(ErrorKind::Decode, "Invalid decoded Apple plane size")
                })?;
            if ptr.is_null() {
                return Err(MediaError::new(
                    ErrorKind::Decode,
                    "Decoded Apple plane is null",
                ));
            }
            Ok((unsafe { std::slice::from_raw_parts(ptr, len) }, row))
        };
        let (y, yr) = plane(0)?;
        let (uv, ur) = plane(1)?;
        if uv.len() < 2 {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Truncated decoded chroma",
            ));
        }
        let converter = if format == u32::from_be_bytes(*b"420f") {
            &self.full
        } else {
            &self.limited
        };
        let rgba = converter.yuv420(
            [
                Plane {
                    data: y,
                    row: yr,
                    pixel: 1,
                },
                Plane {
                    data: uv,
                    row: ur,
                    pixel: 2,
                },
                Plane {
                    data: &uv[1..],
                    row: ur,
                    pixel: 2,
                },
            ],
            [0, 0, self.width as usize, self.height as usize],
        )?;
        Ok(VideoFrame {
            rgba,
            timestamp_nanos: frame.timestamp,
            duration_nanos: frame.duration,
        })
    }
}
impl VideoBackend for AppleVideo {
    fn name(&self) -> &'static str {
        "VideoToolbox"
    }
    fn hardware_accelerated(&self) -> Option<bool> {
        self.hardware
    }
    fn can_push(&mut self) -> Result<bool> {
        let s = self.shared.state();
        self.shared.check(&s)?;
        let buffered = s.pending.len() + s.commands.len() + s.frames.len() + usize::from(s.working);
        if buffered >= self.shared.maximum
            && !self.shared.ready(&s)
            && s.pending.is_empty()
            && s.commands.is_empty()
            && !s.working
        {
            return Err(MediaError::new(
                ErrorKind::Limit,
                "Video picture reordering exceeds its frame budget",
            ));
        }
        Ok(!self.input_ended && s.commands.len() < 2 && buffered < self.shared.maximum)
    }
    fn push(&mut self, packet: VideoPacket) -> Result<()> {
        if packet.data.len() > self.maximum_packet {
            return Err(MediaError::new(
                ErrorKind::Limit,
                "Video packet exceeds its limit",
            ));
        }
        let mut s = self.shared.state();
        self.shared.check(&s)?;
        if s.commands.len() >= 2 {
            return Err(MediaError::new(
                ErrorKind::Busy,
                "VideoToolbox input queue is full",
            ));
        }
        s.commands.push_back(Command::Packet(packet));
        self.shared.changed.notify_all();
        Ok(())
    }
    fn finish(&mut self) -> Result<()> {
        let mut s = self.shared.state();
        self.shared.check(&s)?;
        s.commands.push_back(Command::End);
        self.input_ended = true;
        self.shared.changed.notify_all();
        Ok(())
    }
    fn pull(&mut self, wait: u64) -> Result<Option<VideoFrame>> {
        let frame = {
            let mut s = self.shared.state();
            self.shared.check(&s)?;
            if !self.shared.ready(&s) && !s.ended && wait > 0 {
                s = self
                    .shared
                    .changed
                    .wait_timeout(s, Duration::from_nanos(wait.min(5_000_000)))
                    .unwrap_or_else(|e| e.into_inner())
                    .0;
                self.shared.check(&s)?;
            }
            let frame = if self.shared.ready(&s) {
                s.frames.pop_front()
            } else {
                None
            };
            self.shared.changed.notify_all();
            frame
        };
        frame.map(|frame| self.convert(frame)).transpose()
    }
    fn ended(&self) -> bool {
        let s = self.shared.state();
        s.ended && s.frames.is_empty()
    }
}
impl Drop for AppleVideo {
    fn drop(&mut self) {
        {
            let mut s = self.shared.state();
            s.closed = true;
            s.commands.clear();
            s.frames.clear();
            self.shared.changed.notify_all();
        }
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}
