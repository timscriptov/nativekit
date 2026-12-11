//! Optional Linux GStreamer 1.x backend. Dynamic loading keeps Root usable without it.
//! Bindings below describe public GStreamer ABI, checked by tests/gstreamer_abi.c.
use super::video_decoder::{HardwarePreference, VideoBackend, VideoFrame, VideoFrameOptions};
use crate::{ErrorKind, MediaError, Result, VideoInfo, VideoPacket};
use std::{
    ffi::{CStr, CString, c_char, c_int, c_void},
    ptr,
    sync::OnceLock,
};
type P = *mut c_void;
// Public GLib GValueArray prefix; values themselves stay opaque and are copied
// by GLib. C layout is checked by tests/gstreamer_abi.c on both 64-bit targets.
#[repr(C)]
struct ValueArray { n_values: u32, values: P, n_preallocated: u32 }
#[repr(C)]
struct MiniObject {
    type_: usize,
    refs: c_int,
    lock: c_int,
    flags: u32,
    copy: P,
    dispose: P,
    free: P,
    private_uint: u32,
    private_ptr: P,
}
#[repr(C)]
struct Buffer {
    mini: MiniObject,
    pool: P,
    pts: u64,
    dts: u64,
    duration: u64,
    offset: u64,
    offset_end: u64,
}
#[repr(C)]
struct MapInfo {
    memory: P,
    flags: u32,
    data: *mut u8,
    size: usize,
    maximum: usize,
    user: [P; 4],
    reserved: [P; 4],
}
#[repr(C)]
struct GError {
    domain: u32,
    code: c_int,
    message: *mut c_char,
}
#[repr(C)]
struct Colorimetry {
    range: c_int,
    matrix: c_int,
    transfer: c_int,
    primaries: c_int,
}
#[link(name = "dl")]
unsafe extern "C" {
    fn dlopen(name: *const c_char, flags: c_int) -> P;
    fn dlsym(handle: P, name: *const c_char) -> P;
    fn dlclose(handle: P) -> c_int;
}
struct Library(usize);
impl Library {
    fn open(name: &CStr) -> Result<Self> {
        let handle = unsafe { dlopen(name.as_ptr(), 2) };
        if handle.is_null() {
            return Err(MediaError::new(
                ErrorKind::Unsupported,
                "GStreamer 1.x libraries are not installed",
            ));
        }
        Ok(Self(handle as usize))
    }
    unsafe fn symbol<T: Copy>(&self, name: &CStr) -> Result<T> {
        let address = unsafe { dlsym(self.0 as P, name.as_ptr()) };
        if address.is_null() {
            return Err(MediaError::new(
                ErrorKind::Unsupported,
                "GStreamer library is missing a required entry point",
            ));
        }
        assert_eq!(size_of::<T>(), size_of::<P>());
        Ok(unsafe { std::mem::transmute_copy(&address) })
    }
}
impl Drop for Library {
    fn drop(&mut self) {
        unsafe {
            dlclose(self.0 as P);
        }
    }
}
struct Api {
    _libraries: [Library; 5],
    init: unsafe extern "C" fn(*mut c_int, *mut *mut *mut c_char, *mut *mut GError) -> c_int,
    version: unsafe extern "C" fn(*mut u32, *mut u32, *mut u32, *mut u32),
    parse: unsafe extern "C" fn(*const c_char, *mut *mut GError) -> P,
    by_name: unsafe extern "C" fn(P, *const c_char) -> P,
    state: unsafe extern "C" fn(P, c_int) -> c_int,
    object_unref: unsafe extern "C" fn(P),
    unref: unsafe extern "C" fn(P),
    caps: unsafe extern "C" fn(*const c_char) -> P,
    set_caps: unsafe extern "C" fn(P, P),
    push: unsafe extern "C" fn(P, *mut Buffer) -> c_int,
    finish: unsafe extern "C" fn(P) -> c_int,
    queued: unsafe extern "C" fn(P) -> u64,
    pull: unsafe extern "C" fn(P, u64) -> P,
    eos: unsafe extern "C" fn(P) -> c_int,
    allocate: unsafe extern "C" fn(P, usize, P) -> *mut Buffer,
    fill: unsafe extern "C" fn(*mut Buffer, usize, *const u8, usize) -> usize,
    sample_buffer: unsafe extern "C" fn(P) -> *mut Buffer,
    sample_caps: unsafe extern "C" fn(P) -> P,
    structure: unsafe extern "C" fn(P, u32) -> P,
    get_int: unsafe extern "C" fn(P, *const c_char, *mut c_int) -> c_int,
    get_string: unsafe extern "C" fn(P, *const c_char) -> *const c_char,
    map: unsafe extern "C" fn(*mut Buffer, *mut MapInfo, u32) -> c_int,
    unmap: unsafe extern "C" fn(*mut Buffer, *mut MapInfo),
    video_meta: unsafe extern "C" fn(*mut Buffer) -> P,
    meta_map: unsafe extern "C" fn(P, u32, *mut MapInfo, *mut P, *mut c_int, u32) -> c_int,
    meta_unmap: unsafe extern "C" fn(P, u32, *mut MapInfo) -> c_int,
    color_parse: unsafe extern "C" fn(*mut Colorimetry, *const c_char) -> c_int,
    color_string: unsafe extern "C" fn(*const Colorimetry) -> *mut c_char,
    matrix_iso: unsafe extern "C" fn(u32) -> c_int,
    transfer_iso: unsafe extern "C" fn(u32) -> c_int,
    primaries_iso: unsafe extern "C" fn(u32) -> c_int,
    bus: unsafe extern "C" fn(P) -> P,
    message: unsafe extern "C" fn(P, u64, u32) -> P,
    parse_error: unsafe extern "C" fn(P, *mut *mut GError, *mut *mut c_char),
    factory_metadata: unsafe extern "C" fn(P, *const c_char) -> *const c_char,
    factory_type: unsafe extern "C" fn() -> usize,
    value_holds: unsafe extern "C" fn(P, usize) -> c_int,
    value_object: unsafe extern "C" fn(P) -> P,
    array_new: unsafe extern "C" fn(u32) -> *mut ValueArray,
    array_get: unsafe extern "C" fn(*mut ValueArray, u32) -> P,
    array_append: unsafe extern "C" fn(*mut ValueArray, P) -> *mut ValueArray,
    connect: unsafe extern "C" fn(
        P,
        *const c_char,
        Option<unsafe extern "C" fn()>,
        P,
        Option<unsafe extern "C" fn(P, P)>,
        u32,
    ) -> usize,
    error_free: unsafe extern "C" fn(*mut GError),
    free: unsafe extern "C" fn(P),
}
impl Api {
    fn load() -> Result<Self> {
        let gst = Library::open(c"libgstreamer-1.0.so.0")?;
        let app = Library::open(c"libgstapp-1.0.so.0")?;
        let video = Library::open(c"libgstvideo-1.0.so.0")?;
        let glib = Library::open(c"libglib-2.0.so.0")?;
        let object = Library::open(c"libgobject-2.0.so.0")?;
        macro_rules! s {
            ($lib:ident,$name:literal) => {
                unsafe { $lib.symbol($name)? }
            };
        }
        let api = Self {
            init: s!(gst, c"gst_init_check"),
            version: s!(gst, c"gst_version"),
            parse: s!(gst, c"gst_parse_launch"),
            by_name: s!(gst, c"gst_bin_get_by_name"),
            state: s!(gst, c"gst_element_set_state"),
            object_unref: s!(gst, c"gst_object_unref"),
            unref: s!(gst, c"gst_mini_object_unref"),
            caps: s!(gst, c"gst_caps_from_string"),
            set_caps: s!(app, c"gst_app_src_set_caps"),
            push: s!(app, c"gst_app_src_push_buffer"),
            finish: s!(app, c"gst_app_src_end_of_stream"),
            queued: s!(app, c"gst_app_src_get_current_level_bytes"),
            pull: s!(app, c"gst_app_sink_try_pull_sample"),
            eos: s!(app, c"gst_app_sink_is_eos"),
            allocate: s!(gst, c"gst_buffer_new_allocate"),
            fill: s!(gst, c"gst_buffer_fill"),
            sample_buffer: s!(gst, c"gst_sample_get_buffer"),
            sample_caps: s!(gst, c"gst_sample_get_caps"),
            structure: s!(gst, c"gst_caps_get_structure"),
            get_int: s!(gst, c"gst_structure_get_int"),
            get_string: s!(gst, c"gst_structure_get_string"),
            map: s!(gst, c"gst_buffer_map"),
            unmap: s!(gst, c"gst_buffer_unmap"),
            video_meta: s!(video, c"gst_buffer_get_video_meta"),
            meta_map: s!(video, c"gst_video_meta_map"),
            meta_unmap: s!(video, c"gst_video_meta_unmap"),
            color_parse: s!(video, c"gst_video_colorimetry_from_string"),
            color_string: s!(video, c"gst_video_colorimetry_to_string"),
            matrix_iso: s!(video, c"gst_video_color_matrix_from_iso"),
            transfer_iso: s!(video, c"gst_video_transfer_function_from_iso"),
            primaries_iso: s!(video, c"gst_video_color_primaries_from_iso"),
            bus: s!(gst, c"gst_element_get_bus"),
            message: s!(gst, c"gst_bus_timed_pop_filtered"),
            parse_error: s!(gst, c"gst_message_parse_error"),
            factory_metadata: s!(gst, c"gst_element_factory_get_metadata"),
            factory_type: s!(gst, c"gst_element_factory_get_type"),
            value_holds: s!(object, c"g_type_check_value_holds"),
            value_object: s!(object, c"g_value_get_object"),
            array_new: s!(object, c"g_value_array_new"),
            array_get: s!(object, c"g_value_array_get_nth"),
            array_append: s!(object, c"g_value_array_append"),
            connect: s!(gst, c"g_signal_connect_data"),
            error_free: s!(glib, c"g_error_free"),
            free: s!(glib, c"g_free"),
            _libraries: [gst, app, video, glib, object],
        };
        let (mut major, mut minor, mut micro, mut nano) = (0, 0, 0, 0);
        unsafe {
            (api.version)(&mut major, &mut minor, &mut micro, &mut nano);
        }
        if major != 1 || minor < 18 {
            return Err(MediaError::new(
                ErrorKind::Unsupported,
                "GStreamer 1.18 or newer is required",
            ));
        }
        let mut error = ptr::null_mut();
        if unsafe { (api.init)(ptr::null_mut(), ptr::null_mut(), &mut error) } == 0 {
            return Err(api.take_error(error, ErrorKind::Unsupported));
        }
        if !error.is_null() {
            unsafe {
                (api.error_free)(error);
            }
        }
        Ok(api)
    }
    fn take_error(&self, error: *mut GError, kind: ErrorKind) -> MediaError {
        let text = if error.is_null() {
            "GStreamer video operation failed".to_owned()
        } else {
            let value = unsafe { &*error };
            let message = if value.message.is_null() {
                "GStreamer video operation failed".into()
            } else {
                unsafe { CStr::from_ptr(value.message) }
                    .to_string_lossy()
                    .chars()
                    .take(1024)
                    .collect()
            };
            unsafe {
                (self.error_free)(error);
            }
            message
        };
        MediaError::new(kind, text)
    }
}
static API: OnceLock<Result<Api>> = OnceLock::new();
// Packets already contain complete access units and authoritative container PTS.
// Inserting h264parse again rewrites legal signed CTS timestamps. Keep automatic
// decoder selection, but skip parsers for these already parsed video packets.
unsafe extern "C" fn select_decoder(_bin: P, _pad: P, _caps: P, factory: P, context: P) -> c_int {
    let api = unsafe { &*(context as *const Api) };
    let class = unsafe { (api.factory_metadata)(factory, c"klass".as_ptr()) };
    if !class.is_null()
        && unsafe { CStr::from_ptr(class) }
            .to_bytes()
            .windows(6)
            .any(|s| s == b"Parser")
    {
        2
    } else {
        0
    }
}
// Metadata is a selection hint, not proof that the selected decoder actually
// ran on hardware. Unknown factories and software remain valid fallback choices.
fn hardware_video_decoder(klass: &[u8]) -> bool {
    let mut decoder = false; let mut video = false; let mut hardware = false;
    for component in klass.split(|byte| *byte == b'/') {
        decoder |= component == b"Decoder";
        video |= component == b"Video";
        hardware |= component == b"Hardware";
    }
    decoder && video && hardware
}

// decodebin owns the returned copy; NULL means keep its original rank order.
// This callback is process-pinned (userdata is the OnceLock Api) and performs
// no Rust allocation or panicking operations across the C ABI boundary.
unsafe extern "C" fn sort_hardware_first(_bin: P, _pad: P, _caps: P, input: *mut ValueArray, context: P) -> *mut ValueArray {
    if input.is_null() || context.is_null() { return ptr::null_mut(); }
    let api = unsafe { &*(context as *const Api) };
    let sort = SortApi { factory_type: api.factory_type, value_holds: api.value_holds,
        value_object: api.value_object, factory_metadata: api.factory_metadata,
        array_new: api.array_new, array_get: api.array_get, array_append: api.array_append };
    unsafe { sort_factories(input, &sort) }
}
struct SortApi {
    factory_type: unsafe extern "C" fn() -> usize,
    value_holds: unsafe extern "C" fn(P, usize) -> c_int,
    value_object: unsafe extern "C" fn(P) -> P,
    factory_metadata: unsafe extern "C" fn(P, *const c_char) -> *const c_char,
    array_new: unsafe extern "C" fn(u32) -> *mut ValueArray,
    array_get: unsafe extern "C" fn(*mut ValueArray, u32) -> P,
    array_append: unsafe extern "C" fn(*mut ValueArray, P) -> *mut ValueArray,
}
unsafe fn sort_factories(input: *mut ValueArray, api: &SortApi) -> *mut ValueArray {
    if input.is_null() { return ptr::null_mut(); }
    let count = unsafe { (*input).n_values };
    if count == 0 || count > 4096 || unsafe { (*input).values.is_null() } { return ptr::null_mut(); }
    let factory_type = unsafe { (api.factory_type)() };
    if factory_type == 0 { return ptr::null_mut(); }
    let mut saw_other = false; let mut needs_sort = false;
    for index in 0..count {
        let value = unsafe { (api.array_get)(input, index) };
        if value.is_null() || unsafe { (api.value_holds)(value, factory_type) } == 0 { return ptr::null_mut(); }
        let factory = unsafe { (api.value_object)(value) };
        if factory.is_null() { return ptr::null_mut(); }
        let klass = unsafe { (api.factory_metadata)(factory, c"klass".as_ptr()) };
        let hardware = !klass.is_null() && hardware_video_decoder(unsafe { CStr::from_ptr(klass) }.to_bytes());
        if hardware && saw_other { needs_sort = true; }
        if !hardware { saw_other = true; }
    }
    if !needs_sort { return ptr::null_mut(); }
    let output = unsafe { (api.array_new)(count) };
    if output.is_null() { return ptr::null_mut(); }
    for select_hardware in [true, false] {
        for index in 0..count {
            let value = unsafe { (api.array_get)(input, index) };
            let factory = unsafe { (api.value_object)(value) };
            let klass = unsafe { (api.factory_metadata)(factory, c"klass".as_ptr()) };
            let hardware = !klass.is_null() && hardware_video_decoder(unsafe { CStr::from_ptr(klass) }.to_bytes());
            if hardware == select_hardware { unsafe { (api.array_append)(output, value); } }
        }
    }
    output
}
struct Mini<'a> {
    api: &'a Api,
    value: P,
}
impl Drop for Mini<'_> {
    fn drop(&mut self) {
        if !self.value.is_null() {
            unsafe {
                (self.api.unref)(self.value);
            }
        }
    }
}
pub(crate) struct GstreamerVideo {
    api: &'static Api,
    pipeline: P,
    source: P,
    sink: P,
    bus: P,
    width: u32,
    height: u32,
    maximum_packet_bytes: usize,
    shift: Option<i128>,
    input_ended: bool,
}
// Every operation is serialized by VideoFrameDecoder/its FFI mutex. GStreamer objects
// are thread safe; no application callback is invoked by its streaming threads.
unsafe impl Send for GstreamerVideo {}
impl GstreamerVideo {
    fn encoded_color(api: &Api, info: &VideoInfo) -> Result<String> {
        let mut color: Colorimetry = unsafe { std::mem::zeroed() };
        let hd = info.color.as_ref().and_then(|c| c.matrix) == Some(1) || info.height > 576;
        if unsafe { (api.color_parse)(&mut color, if hd { c"bt709" } else { c"bt601" }.as_ptr()) }
            == 0
        {
            return Err(MediaError::new(
                ErrorKind::Internal,
                "Cannot initialize video color defaults",
            ));
        }
        if let Some(value) = &info.color {
            if matches!(value.transfer, Some(16 | 18)) {
                return Err(MediaError::new(
                    ErrorKind::Unsupported,
                    "HDR video output is not supported",
                ));
            }
            color.range = if value.full_range { 1 } else { 2 };
            for (slot, code, convert) in [
                (&mut color.matrix, value.matrix, api.matrix_iso),
                (&mut color.transfer, value.transfer, api.transfer_iso),
                (&mut color.primaries, value.primaries, api.primaries_iso),
            ] {
                if let Some(code) = code {
                    let parsed = unsafe { convert(u32::from(code)) };
                    if parsed != 0 {
                        *slot = parsed;
                    }
                }
            }
        }
        let text = unsafe { (api.color_string)(&color) };
        if text.is_null() {
            return Err(MediaError::new(
                ErrorKind::Internal,
                "Cannot encode video color metadata",
            ));
        }
        let result = unsafe { CStr::from_ptr(text) }
            .to_string_lossy()
            .into_owned();
        unsafe {
            (api.free)(text.cast());
        }
        Ok(result)
    }
    pub fn open(info: &VideoInfo, options: &VideoFrameOptions) -> Result<Self> {
        let api = API.get_or_init(Api::load).as_ref().map_err(Clone::clone)?;
        let software = matches!(
            options.hardware_preference,
            HardwarePreference::PreferSoftware
        );
        let (caps, decode) = match info.codec_string.as_str() {
            s if s.starts_with("avc1.") => (
                format!(
                    "video/x-h264,stream-format=(string)avc,alignment=(string)au,parsed=(boolean)true,codec_data=(buffer){},width=(int){},height=(int){}",
                    info.description_hex, info.width, info.height
                ),
                if software {
                    "avdec_h264"
                } else {
                    "decodebin name=nativekit_decode"
                },
            ),
            "vp8" => (
                format!(
                    "video/x-vp8,width=(int){},height=(int){}",
                    info.width, info.height
                ),
                if software {
                    "vp8dec"
                } else {
                    "decodebin name=nativekit_decode"
                },
            ),
            s if s.starts_with("vp09.") => (
                format!(
                    "video/x-vp9,width=(int){},height=(int){}",
                    info.width, info.height
                ),
                if software {
                    "vp9dec"
                } else {
                    "decodebin name=nativekit_decode"
                },
            ),
            _ => {
                return Err(MediaError::new(
                    ErrorKind::Unsupported,
                    "Video codec is unsupported by this backend",
                ));
            }
        };
        let caps = format!(
            "{caps},colorimetry=(string){}",
            Self::encoded_color(api, info)?
        );
        let desc=CString::new(format!("appsrc name=nativekit_source format=time is-live=false block=false max-bytes={} ! {} ! videoconvert gamma-mode=remap primaries-mode=fast ! video/x-raw,format=RGBA,colorimetry=sRGB ! appsink name=nativekit_sink sync=false async=false max-buffers={} drop=false wait-on-eos=false",options.demux.maximum_packet_bytes*2,decode,options.maximum_buffered_frames)).unwrap();
        let mut error = ptr::null_mut();
        let pipeline = unsafe { (api.parse)(desc.as_ptr(), &mut error) };
        if !error.is_null() || pipeline.is_null() {
            if !pipeline.is_null() {
                unsafe {
                    (api.object_unref)(pipeline);
                }
            }
            return Err(api.take_error(error, ErrorKind::Unsupported));
        }
        let mut result = Self {
            api,
            pipeline,
            source: ptr::null_mut(),
            sink: ptr::null_mut(),
            bus: ptr::null_mut(),
            width: info.width,
            height: info.height,
            maximum_packet_bytes: options.demux.maximum_packet_bytes,
            shift: None,
            input_ended: false,
        };
        unsafe {
            result.source = (api.by_name)(pipeline, c"nativekit_source".as_ptr());
            result.sink = (api.by_name)(pipeline, c"nativekit_sink".as_ptr());
            result.bus = (api.bus)(pipeline);
        }
        if result.source.is_null() || result.sink.is_null() || result.bus.is_null() {
            return Err(MediaError::new(
                ErrorKind::Internal,
                "Incomplete video pipeline",
            ));
        }
        let caps = CString::new(caps).unwrap();
        let caps = Mini {
            api,
            value: unsafe { (api.caps)(caps.as_ptr()) },
        };
        if caps.value.is_null() {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Invalid encoded video caps",
            ));
        }
        unsafe {
            (api.set_caps)(result.source, caps.value);
        }
        if !software {
            let decoder = unsafe { (api.by_name)(pipeline, c"nativekit_decode".as_ptr()) };
            if decoder.is_null() {
                return Err(MediaError::new(
                    ErrorKind::Internal,
                    "Automatic video decoder is missing",
                ));
            }
            let callback: unsafe extern "C" fn() = unsafe {
                std::mem::transmute(select_decoder as unsafe extern "C" fn(P, P, P, P, P) -> c_int)
            };
            let connected = unsafe {
                (api.connect)(
                    decoder,
                    c"autoplug-select".as_ptr(),
                    Some(callback),
                    api as *const Api as P,
                    None,
                    0,
                )
            };
            let sorted = if matches!(options.hardware_preference, HardwarePreference::PreferHardware) {
                let callback: unsafe extern "C" fn() = unsafe {
                    std::mem::transmute(sort_hardware_first as unsafe extern "C" fn(P, P, P, *mut ValueArray, P) -> *mut ValueArray)
                };
                unsafe { (api.connect)(decoder, c"autoplug-sort".as_ptr(), Some(callback), api as *const Api as P, None, 0) }
            } else { 1 };
            unsafe {
                (api.object_unref)(decoder);
            }
            if connected == 0 || sorted == 0 {
                return Err(MediaError::new(
                    ErrorKind::Unsupported,
                    "Cannot configure automatic video decoding",
                ));
            }
        }
        if unsafe { (api.state)(pipeline, 4) } == 0 {
            return Err(MediaError::new(
                ErrorKind::Unsupported,
                "Cannot start video decoder",
            ));
        }
        Ok(result)
    }
    fn check_bus(&self) -> Result<()> {
        let message = Mini {
            api: self.api,
            value: unsafe { (self.api.message)(self.bus, 0, 2) },
        };
        if !message.value.is_null() {
            let mut error = ptr::null_mut();
            let mut debug = ptr::null_mut();
            unsafe {
                (self.api.parse_error)(message.value, &mut error, &mut debug);
                if !debug.is_null() {
                    (self.api.free)(debug.cast());
                }
            }
            return Err(self.api.take_error(error, ErrorKind::Decode));
        }
        Ok(())
    }
    fn sample(&self, sample: P) -> Result<VideoFrame> {
        let api = self.api;
        let caps = unsafe { (api.sample_caps)(sample) };
        let buffer = unsafe { (api.sample_buffer)(sample) };
        if caps.is_null() || buffer.is_null() {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Video sample has no buffer or caps",
            ));
        }
        let structure = unsafe { (api.structure)(caps, 0) };
        let (mut width, mut height) = (0, 0);
        if structure.is_null()
            || unsafe { (api.get_int)(structure, c"width".as_ptr(), &mut width) } == 0
            || unsafe { (api.get_int)(structure, c"height".as_ptr(), &mut height) } == 0
            || width != self.width as i32
            || height != self.height as i32
        {
            return Err(MediaError::new(
                ErrorKind::FormatChanged,
                "Video dimensions changed",
            ));
        }
        let format = unsafe { (api.get_string)(structure, c"format".as_ptr()) };
        if format.is_null() || unsafe { CStr::from_ptr(format) }.to_bytes() != b"RGBA" {
            return Err(MediaError::new(
                ErrorKind::FormatChanged,
                "Video pixel format changed",
            ));
        }
        let timestamp = unsafe { (*buffer).pts };
        let duration = unsafe { (*buffer).duration };
        if timestamp == u64::MAX {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Decoded video timestamp is missing",
            ));
        }
        let timestamp =
            i64::try_from(i128::from(timestamp) - self.shift.unwrap_or(0)).map_err(|_| {
                MediaError::new(ErrorKind::Limit, "Video timestamp exceeds signed time")
            })?;
        let rgba = unsafe { self.copy_frame(buffer)? };
        Ok(VideoFrame {
            rgba,
            timestamp_nanos: timestamp,
            duration_nanos: if duration == u64::MAX { 0 } else { duration },
        })
    }
    unsafe fn copy_frame(&self, buffer: *mut Buffer) -> Result<Vec<u8>> {
        let mut map: MapInfo = unsafe { std::mem::zeroed() };
        let meta = unsafe { (self.api.video_meta)(buffer) };
        let mut data = ptr::null_mut();
        let mut stride = (self.width * 4) as c_int;
        let ok = if meta.is_null() {
            unsafe { (self.api.map)(buffer, &mut map, 1) }
        } else {
            unsafe { (self.api.meta_map)(meta, 0, &mut map, &mut data, &mut stride, 1) }
        };
        if ok == 0 {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Cannot map decoded video frame",
            ));
        }
        if meta.is_null() {
            data = map.data.cast();
        }
        let result = (|| {
            let row = self.width as usize * 4;
            if map.data.is_null() || data.is_null() || (stride.unsigned_abs() as usize) < row {
                return Err(MediaError::new(
                    ErrorKind::Decode,
                    "Invalid video frame stride",
                ));
            }
            let start = map.data as usize as i128;
            let end = start + map.size as i128;
            let mut out = vec![0u8; row * self.height as usize];
            for y in 0..self.height as usize {
                let at = data as usize as i128 + y as i128 * i128::from(stride);
                if at < start || at + row as i128 > end {
                    return Err(MediaError::new(
                        ErrorKind::Decode,
                        "Video plane exceeds mapped storage",
                    ));
                }
                unsafe {
                    ptr::copy_nonoverlapping(
                        at as usize as *const u8,
                        out.as_mut_ptr().add(y * row),
                        row,
                    );
                }
            }
            Ok(out)
        })();
        unsafe {
            if meta.is_null() {
                (self.api.unmap)(buffer, &mut map);
            } else {
                (self.api.meta_unmap)(meta, 0, &mut map);
            }
        }
        result
    }
}
impl VideoBackend for GstreamerVideo {
    fn name(&self) -> &'static str {
        "GStreamer"
    }
    fn can_push(&mut self) -> Result<bool> {
        self.check_bus()?;
        Ok(unsafe { (self.api.queued)(self.source) } < self.maximum_packet_bytes as u64)
    }
    fn push(&mut self, packet: VideoPacket) -> Result<()> {
        self.check_bus()?;
        let shift = *self
            .shift
            .get_or_insert(-i128::from(packet.pts_nanos.min(packet.dts_nanos).min(0)));
        let time = |n: i64| -> Result<u64> {
            u64::try_from(i128::from(n) + shift)
                .ok()
                .filter(|v| *v != u64::MAX)
                .ok_or_else(|| {
                    MediaError::new(
                        ErrorKind::Limit,
                        "Video timestamp cannot be represented by this decoder",
                    )
                })
        };
        let pts = time(packet.pts_nanos)?;
        let dts = time(packet.dts_nanos)?;
        let buffer =
            unsafe { (self.api.allocate)(ptr::null_mut(), packet.data.len(), ptr::null_mut()) };
        if buffer.is_null() {
            return Err(MediaError::new(
                ErrorKind::Limit,
                "Cannot allocate encoded video buffer",
            ));
        }
        let mut owned = Mini {
            api: self.api,
            value: buffer.cast(),
        };
        if unsafe { (self.api.fill)(buffer, 0, packet.data.as_ptr(), packet.data.len()) }
            != packet.data.len()
        {
            return Err(MediaError::new(
                ErrorKind::Internal,
                "Cannot copy encoded video packet",
            ));
        }
        unsafe {
            (*buffer).pts = pts;
            (*buffer).dts = dts;
            (*buffer).duration = packet.duration_nanos;
            if !packet.key {
                // GST_BUFFER_FLAG_DELTA_UNIT = GST_MINI_OBJECT_FLAG_LAST << 9.
                (*buffer).mini.flags |= 1 << 13;
            }
        }
        owned.value = ptr::null_mut(); // gst_app_src_push_buffer always takes ownership
        if unsafe { (self.api.push)(self.source, buffer) } != 0 {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Video pipeline rejected an encoded packet",
            ));
        }
        Ok(())
    }
    fn finish(&mut self) -> Result<()> {
        self.input_ended = true;
        if unsafe { (self.api.finish)(self.source) } != 0 {
            return Err(MediaError::new(
                ErrorKind::Decode,
                "Cannot drain video decoder",
            ));
        }
        Ok(())
    }
    fn pull(&mut self, wait: u64) -> Result<Option<VideoFrame>> {
        self.check_bus()?;
        let sample = Mini {
            api: self.api,
            value: unsafe { (self.api.pull)(self.sink, wait) },
        };
        if sample.value.is_null() {
            self.check_bus()?;
            Ok(None)
        } else {
            self.sample(sample.value).map(Some)
        }
    }
    fn ended(&self) -> bool {
        self.input_ended && unsafe { (self.api.eos)(self.sink) } != 0
    }
}
impl Drop for GstreamerVideo {
    fn drop(&mut self) {
        unsafe {
            if !self.pipeline.is_null() {
                (self.api.state)(self.pipeline, 1);
            }
            for object in [self.source, self.sink, self.bus, self.pipeline] {
                if !object.is_null() {
                    (self.api.object_unref)(object);
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn public_abi_layout() {
        assert_eq!(size_of::<MiniObject>(), 64);
        assert_eq!(size_of::<Buffer>(), 112);
        assert_eq!(std::mem::offset_of!(Buffer, pts), 72);
        assert_eq!(size_of::<MapInfo>(), 104);
        assert_eq!(std::mem::offset_of!(MapInfo, data), 16);
        assert_eq!(size_of::<ValueArray>(), 24);
        assert_eq!(std::mem::offset_of!(ValueArray, values), 8);
        assert_eq!(std::mem::offset_of!(ValueArray, n_preallocated), 16);
    }
    // These are tiny GValueArray doubles, not a GStreamer capability claim.
    // They exercise the same borrowed-input/owned-output callback implementation.
    unsafe extern "C" fn fake_type() -> usize { 1 }
    unsafe extern "C" fn fake_holds(value:P, _ty:usize) -> c_int { (!value.is_null()) as c_int }
    unsafe extern "C" fn fake_object(value:P) -> P { unsafe { *(value as *mut P) } }
    unsafe extern "C" fn fake_metadata(factory:P, _key:*const c_char) -> *const c_char { factory.cast() }
    unsafe extern "C" fn fake_new(_size:u32) -> *mut ValueArray {
        let values = Box::into_raw(Box::new(Vec::<P>::new())).cast();
        Box::into_raw(Box::new(ValueArray { n_values:0, values, n_preallocated:0 }))
    }
    unsafe extern "C" fn fake_get(array:*mut ValueArray, index:u32) -> P {
        unsafe { ((*array).values as *mut P).add(index as usize).cast() }
    }
    unsafe extern "C" fn fake_append(array:*mut ValueArray, value:P) -> *mut ValueArray {
        unsafe { (&mut *((*array).values as *mut Vec<P>)).push(*(value as *mut P)); }
        array
    }
    #[test]
    fn preference_sorts_a_copy_stably_and_keeps_software_fallback() {
        let api = SortApi { factory_type:fake_type, value_holds:fake_holds, value_object:fake_object,
            factory_metadata:fake_metadata, array_new:fake_new, array_get:fake_get, array_append:fake_append };
        let mut values: Vec<P> = [c"Codec/Decoder/Video/Software", c"Codec/Decoder/Video/Hardware",
            c"Unknown", c"Video/Hardware/Decoder"].iter().map(|x| x.as_ptr() as P).collect();
        let original = values.clone();
        let mut input = ValueArray { n_values:values.len() as u32, values:values.as_mut_ptr().cast(), n_preallocated:values.len() as u32 };
        let result = unsafe { sort_factories(&mut input, &api) };
        assert!(!result.is_null());
        let output = unsafe { Box::from_raw(result) };
        let ordered = unsafe { Box::from_raw(output.values as *mut Vec<P>) };
        assert_eq!(&*ordered, &vec![original[1], original[3], original[0], original[2]]);
        assert_eq!(values, original);
        let mut software_only = vec![original[0], original[2]];
        let mut no_change = ValueArray { n_values:2, values:software_only.as_mut_ptr().cast(), n_preallocated:2 };
        assert!(unsafe { sort_factories(&mut no_change, &api) }.is_null());
        no_change.n_values = 4097;
        assert!(unsafe { sort_factories(&mut no_change, &api) }.is_null());
    }
    #[test]
    fn hardware_metadata_requires_exact_video_decoder_tokens() {
        assert!(hardware_video_decoder(b"Codec/Decoder/Video/Hardware"));
        assert!(hardware_video_decoder(b"Hardware/Video/Decoder"));
        assert!(!hardware_video_decoder(b"Codec/Decoder/Audio/Hardware"));
        assert!(!hardware_video_decoder(b"Codec/Decoder/Video/Software"));
        assert!(!hardware_video_decoder(b"Codec/Decoder/Video/HardwareEmulation"));
    }
}
