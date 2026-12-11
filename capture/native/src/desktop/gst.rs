//! Public GStreamer 1.x ABI. The owning SDK packages real plugins; this module builds the graphs.
use crate::Result;
use std::{
    ffi::{CStr, CString, c_char, c_int, c_ulong, c_void},
    ptr,
    sync::{Arc, Mutex, OnceLock},
};
pub(super) type P = *mut c_void;
#[repr(C)]
pub(super) struct MiniObject {
    pub type_: usize,
    pub refs: c_int,
    pub lock: c_int,
    pub flags: u32,
    pub copy: P,
    pub dispose: P,
    pub free: P,
    pub private_uint: u32,
    pub private_ptr: P,
}
#[repr(C)]
pub(super) struct Buffer {
    pub mini: MiniObject,
    pub pool: P,
    pub pts: u64,
    pub dts: u64,
    pub duration: u64,
    pub offset: u64,
    pub offset_end: u64,
}
#[repr(C)]
pub(super) struct Map {
    pub memory: P,
    pub flags: u32,
    pub data: *mut u8,
    pub size: usize,
    pub maximum: usize,
    pub user: [P; 4],
    pub reserved: [P; 4],
}
// Public ABI prefixes only; checked against packaged C headers by gstreamer_abi.c.
#[repr(C)]
struct ProbeInfo {
    type_: u32,
    id: c_ulong,
    data: P,
}
#[repr(C)]
struct EventPrefix {
    mini: MiniObject,
    type_: u32,
}
#[repr(C)]
struct GError {
    domain: u32,
    code: c_int,
    message: *mut c_char,
}
#[repr(C)]
struct Message {
    mini: MiniObject,
    type_: u32,
    timestamp: u64,
    src: P,
    seqnum: u32,
}
#[repr(C)]
pub(super) struct List {
    pub data: P,
    pub next: *mut List,
    pub prev: *mut List,
}
struct Library(usize);
#[cfg(target_os = "linux")]
#[link(name = "dl")]
unsafe extern "C" {
    fn dlopen(name: *const c_char, flags: c_int) -> P;
    fn dlsym(handle: P, name: *const c_char) -> P;
    fn dlclose(handle: P) -> c_int;
}
#[cfg(target_os = "windows")]
#[link(name = "kernel32")]
unsafe extern "system" {
    fn LoadLibraryExW(name: *const u16, file: P, flags: u32) -> P;
    fn GetProcAddress(module: P, name: *const c_char) -> P;
    fn FreeLibrary(module: P) -> c_int;
}
impl Library {
    fn open(name: &str) -> Result<Self> {
        #[cfg(target_os = "linux")]
        let handle = unsafe { dlopen(CString::new(name).unwrap().as_ptr(), 2) };
        #[cfg(target_os = "windows")]
        let handle = {
            let name: Vec<u16> = name.encode_utf16().chain(Some(0)).collect();
            unsafe { LoadLibraryExW(name.as_ptr(), ptr::null_mut(), 0x1000) }
        };
        if handle.is_null() {
            Err(format!("GStreamer capture library is not packaged: {name}"))
        } else {
            Ok(Self(handle as usize))
        }
    }
    unsafe fn symbol<T: Copy>(&self, name: &CStr) -> Result<T> {
        #[cfg(target_os = "linux")]
        let value = unsafe { dlsym(self.0 as P, name.as_ptr()) };
        #[cfg(target_os = "windows")]
        let value = unsafe { GetProcAddress(self.0 as P, name.as_ptr()) };
        if value.is_null() {
            return Err(format!(
                "GStreamer capture ABI is missing {}",
                name.to_string_lossy()
            ));
        }
        Ok(unsafe { std::mem::transmute_copy(&value) })
    }
}
impl Drop for Library {
    fn drop(&mut self) {
        unsafe {
            #[cfg(target_os = "linux")]
            dlclose(self.0 as P);
            #[cfg(target_os = "windows")]
            FreeLibrary(self.0 as P);
        }
    }
}
pub(super) struct Api {
    _libraries: [Library; 5],
    init: unsafe extern "C" fn(*mut c_int, *mut *mut *mut c_char, *mut *mut GError) -> c_int,
    version: unsafe extern "C" fn(*mut u32, *mut u32, *mut u32, *mut u32),
    parse: unsafe extern "C" fn(*const c_char, *mut *mut GError) -> P,
    parse_bin: unsafe extern "C" fn(*const c_char, c_int, *mut *mut GError) -> P,
    pub pipeline: unsafe extern "C" fn(*const c_char) -> P,
    pub add: unsafe extern "C" fn(P, P) -> c_int,
    pub link: unsafe extern "C" fn(P, P) -> c_int,
    static_pad: unsafe extern "C" fn(P, *const c_char) -> P,
    probe_add: unsafe extern "C" fn(
        P,
        u32,
        Option<unsafe extern "C" fn(P, *mut ProbeInfo, P) -> c_int>,
        P,
        Option<unsafe extern "C" fn(P)>,
    ) -> c_ulong,
    probe_remove: unsafe extern "C" fn(P, c_ulong),
    event_segment: unsafe extern "C" fn(P, *mut P),
    segment_copy: unsafe extern "C" fn(P) -> P,
    segment_free: unsafe extern "C" fn(P),
    running_full: unsafe extern "C" fn(P, c_int, u64, *mut u64) -> c_int,
    #[cfg(test)]
    source_offset: unsafe extern "C" fn(P, i64),
    ghost_pad: unsafe extern "C" fn(*const c_char, P) -> P,
    add_pad: unsafe extern "C" fn(P, P) -> c_int,
    pub by_name: unsafe extern "C" fn(P, *const c_char) -> P,
    pub state: unsafe extern "C" fn(P, c_int) -> c_int,
    pub get_state: unsafe extern "C" fn(P, *mut c_int, *mut c_int, u64) -> c_int,
    pub object_unref: unsafe extern "C" fn(P),
    pub unref: unsafe extern "C" fn(P),
    pub set: unsafe extern "C" fn(P, *const c_char, ...),
    find_property: unsafe extern "C" fn(P, *const c_char) -> P,
    pub pull: unsafe extern "C" fn(P, u64) -> P,
    pub eos: unsafe extern "C" fn(P) -> c_int,
    pub sample_buffer: unsafe extern "C" fn(P) -> *mut Buffer,
    pub sample_caps: unsafe extern "C" fn(P) -> P,
    sample_segment: unsafe extern "C" fn(P) -> P,
    to_running: unsafe extern "C" fn(P, c_int, u64) -> u64,
    pub structure: unsafe extern "C" fn(P, u32) -> P,
    pub get_int: unsafe extern "C" fn(P, *const c_char, *mut c_int) -> c_int,
    pub map: unsafe extern "C" fn(*mut Buffer, *mut Map, u32) -> c_int,
    pub unmap: unsafe extern "C" fn(*mut Buffer, *mut Map),
    pub video_meta: unsafe extern "C" fn(*mut Buffer) -> P,
    pub meta_map: unsafe extern "C" fn(P, u32, *mut Map, *mut P, *mut c_int, u32) -> c_int,
    pub meta_unmap: unsafe extern "C" fn(P, u32, *mut Map) -> c_int,
    pub allocate: unsafe extern "C" fn(P, usize, P) -> *mut Buffer,
    pub fill: unsafe extern "C" fn(*mut Buffer, usize, *const u8, usize) -> usize,
    pub push: unsafe extern "C" fn(P, *mut Buffer) -> c_int,
    pub finish: unsafe extern "C" fn(P) -> c_int,
    pub queued: unsafe extern "C" fn(P) -> u64,
    clock: unsafe extern "C" fn(P) -> P,
    clock_time: unsafe extern "C" fn(P) -> u64,
    base_time: unsafe extern "C" fn(P) -> u64,
    bus: unsafe extern "C" fn(P) -> P,
    message: unsafe extern "C" fn(P, u64, u32) -> P,
    parse_error: unsafe extern "C" fn(P, *mut *mut GError, *mut *mut c_char),
    pub monitor_new: unsafe extern "C" fn() -> P,
    pub monitor_filter: unsafe extern "C" fn(P, *const c_char, P) -> u32,
    pub monitor_start: unsafe extern "C" fn(P) -> c_int,
    pub monitor_stop: unsafe extern "C" fn(P),
    pub monitor_devices: unsafe extern "C" fn(P) -> *mut List,
    pub device_class: unsafe extern "C" fn(P) -> *mut c_char,
    pub device_name: unsafe extern "C" fn(P) -> *mut c_char,
    pub device_caps: unsafe extern "C" fn(P) -> P,
    pub device_create: unsafe extern "C" fn(P, *const c_char) -> P,
    pub caps_string: unsafe extern "C" fn(P) -> *mut c_char,
    pub factory: unsafe extern "C" fn(*const c_char) -> P,
    factory_create: unsafe extern "C" fn(P, *const c_char) -> P,
    pub list_free: unsafe extern "C" fn(*mut List),
    pub free: unsafe extern "C" fn(P),
    error_free: unsafe extern "C" fn(*mut GError),
}
impl Api {
    fn load() -> Result<Self> {
        #[cfg(target_os = "linux")]
        let names = [
            "libgstreamer-1.0.so.0",
            "libgstapp-1.0.so.0",
            "libgstvideo-1.0.so.0",
            "libglib-2.0.so.0",
            "libgobject-2.0.so.0",
        ];
        #[cfg(target_os = "windows")]
        let names = [
            "libgstreamer-1.0-0.dll",
            "libgstapp-1.0-0.dll",
            "libgstvideo-1.0-0.dll",
            "libglib-2.0-0.dll",
            "libgobject-2.0-0.dll",
        ];
        let [gst, app, video, glib, object] = [
            Library::open(names[0])?,
            Library::open(names[1])?,
            Library::open(names[2])?,
            Library::open(names[3])?,
            Library::open(names[4])?,
        ];
        macro_rules! s {
            ($lib:ident,$name:literal) => {
                unsafe { $lib.symbol($name)? }
            };
        }
        let api = Self {
            init: s!(gst, c"gst_init_check"),
            version: s!(gst, c"gst_version"),
            parse: s!(gst, c"gst_parse_launch"),
            parse_bin: s!(gst, c"gst_parse_bin_from_description"),
            pipeline: s!(gst, c"gst_pipeline_new"),
            add: s!(gst, c"gst_bin_add"),
            link: s!(gst, c"gst_element_link"),
            static_pad: s!(gst, c"gst_element_get_static_pad"),
            probe_add: s!(gst, c"gst_pad_add_probe"),
            probe_remove: s!(gst, c"gst_pad_remove_probe"),
            event_segment: s!(gst, c"gst_event_parse_segment"),
            segment_copy: s!(gst, c"gst_segment_copy"),
            segment_free: s!(gst, c"gst_segment_free"),
            running_full: s!(gst, c"gst_segment_to_running_time_full"),
            #[cfg(test)]
            source_offset: s!(gst, c"gst_pad_set_offset"),
            ghost_pad: s!(gst, c"gst_ghost_pad_new"),
            add_pad: s!(gst, c"gst_element_add_pad"),
            by_name: s!(gst, c"gst_bin_get_by_name"),
            state: s!(gst, c"gst_element_set_state"),
            get_state: s!(gst, c"gst_element_get_state"),
            object_unref: s!(gst, c"gst_object_unref"),
            unref: s!(gst, c"gst_mini_object_unref"),
            set: s!(object, c"g_object_set"),
            find_property: s!(object, c"g_object_class_find_property"),
            pull: s!(app, c"gst_app_sink_try_pull_sample"),
            eos: s!(app, c"gst_app_sink_is_eos"),
            sample_buffer: s!(gst, c"gst_sample_get_buffer"),
            sample_caps: s!(gst, c"gst_sample_get_caps"),
            sample_segment: s!(gst, c"gst_sample_get_segment"),
            to_running: s!(gst, c"gst_segment_to_running_time"),
            structure: s!(gst, c"gst_caps_get_structure"),
            get_int: s!(gst, c"gst_structure_get_int"),
            map: s!(gst, c"gst_buffer_map"),
            unmap: s!(gst, c"gst_buffer_unmap"),
            video_meta: s!(video, c"gst_buffer_get_video_meta"),
            meta_map: s!(video, c"gst_video_meta_map"),
            meta_unmap: s!(video, c"gst_video_meta_unmap"),
            allocate: s!(gst, c"gst_buffer_new_allocate"),
            fill: s!(gst, c"gst_buffer_fill"),
            push: s!(app, c"gst_app_src_push_buffer"),
            finish: s!(app, c"gst_app_src_end_of_stream"),
            queued: s!(app, c"gst_app_src_get_current_level_bytes"),
            clock: s!(gst, c"gst_element_get_clock"),
            clock_time: s!(gst, c"gst_clock_get_time"),
            base_time: s!(gst, c"gst_element_get_base_time"),
            bus: s!(gst, c"gst_element_get_bus"),
            message: s!(gst, c"gst_bus_timed_pop_filtered"),
            parse_error: s!(gst, c"gst_message_parse_error"),
            monitor_new: s!(gst, c"gst_device_monitor_new"),
            monitor_filter: s!(gst, c"gst_device_monitor_add_filter"),
            monitor_start: s!(gst, c"gst_device_monitor_start"),
            monitor_stop: s!(gst, c"gst_device_monitor_stop"),
            monitor_devices: s!(gst, c"gst_device_monitor_get_devices"),
            device_class: s!(gst, c"gst_device_get_device_class"),
            device_name: s!(gst, c"gst_device_get_display_name"),
            device_caps: s!(gst, c"gst_device_get_caps"),
            device_create: s!(gst, c"gst_device_create_element"),
            caps_string: s!(gst, c"gst_caps_to_string"),
            factory: s!(gst, c"gst_element_factory_find"),
            factory_create: s!(gst, c"gst_element_factory_create"),
            list_free: s!(glib, c"g_list_free"),
            free: s!(glib, c"g_free"),
            error_free: s!(glib, c"g_error_free"),
            _libraries: [gst, app, video, glib, object],
        };
        let (mut major, mut minor, mut micro, mut nano) = (0, 0, 0, 0);
        unsafe {
            (api.version)(&mut major, &mut minor, &mut micro, &mut nano);
        }
        if major != 1 || minor < 18 {
            return Err("GStreamer capture requires version 1.18 or newer".into());
        }
        let mut error = ptr::null_mut();
        if unsafe { (api.init)(ptr::null_mut(), ptr::null_mut(), &mut error) } == 0 {
            return Err(api.error(error, "Initialize GStreamer capture"));
        }
        if !error.is_null() {
            unsafe { (api.error_free)(error) }
        }
        Ok(api)
    }
    fn error(&self, error: *mut GError, stage: &str) -> String {
        let text = if error.is_null() {
            "unknown GStreamer error".into()
        } else {
            let p = unsafe { (*error).message };
            let text = if p.is_null() {
                "unknown GStreamer error".into()
            } else {
                unsafe { CStr::from_ptr(p) }
                    .to_string_lossy()
                    .chars()
                    .take(768)
                    .collect::<String>()
            };
            unsafe { (self.error_free)(error) }
            text
        };
        format!("{stage}: {text}")
    }
    pub fn graph(&'static self, description: &str, bin: bool) -> Result<Object> {
        let text = CString::new(description).map_err(|_| "Invalid capture graph")?;
        let mut error = ptr::null_mut();
        let value = unsafe {
            if bin {
                (self.parse_bin)(text.as_ptr(), 1, &mut error)
            } else {
                (self.parse)(text.as_ptr(), &mut error)
            }
        };
        if !error.is_null() {
            if !value.is_null() {
                unsafe { (self.object_unref)(value) }
            }
            return Err(self.error(error, "Build capture graph"));
        }
        Object::new(self, value)
    }
    #[cfg(test)]
    pub fn offset_source(&self, element: P, offset: u64) -> Result<()> {
        let offset = i64::try_from(offset).map_err(|_| "Synthetic source offset overflow")?;
        let pad = unsafe { (self.static_pad)(element, c"src".as_ptr()) };
        if pad.is_null() {
            return Err("Synthetic source has no output pad".into());
        }
        // A pad offset shifts the SEGMENT running time. A live test source's
        // timestamp-offset can be rebased away by GstBaseSrc's first-buffer sync.
        // https://gstreamer.freedesktop.org/documentation/gstreamer/gstpad.html#gst_pad_set_offset
        unsafe {
            (self.source_offset)(pad, offset);
            (self.object_unref)(pad);
        }
        Ok(())
    }
    pub fn input_bin(&'static self, description: &str, first: &CStr) -> Result<Object> {
        let text = CString::new(description).map_err(|_| "Invalid capture graph")?;
        let mut error = ptr::null_mut();
        let pointer = unsafe { (self.parse_bin)(text.as_ptr(), 0, &mut error) };
        if !error.is_null() {
            if !pointer.is_null() {
                unsafe { (self.object_unref)(pointer) }
            }
            return Err(self.error(error, "Build capture input graph"));
        }
        let graph = Object::new(self, pointer)?;
        let input = graph.named(first)?;
        let pad = unsafe { (self.static_pad)(input.pointer, c"sink".as_ptr()) };
        if pad.is_null() {
            return Err("Capture converter has no static sink pad".into());
        }
        let ghost = unsafe { (self.ghost_pad)(c"sink".as_ptr(), pad) };
        unsafe { (self.object_unref)(pad) }
        if ghost.is_null() {
            return Err("Create capture input ghost pad".into());
        }
        if unsafe { (self.add_pad)(graph.pointer, ghost) } == 0 {
            unsafe { (self.object_unref)(ghost) }
            return Err("Attach capture input ghost pad".into());
        }
        Ok(graph)
    }
    pub fn property(&self, element: P, name: &CStr) -> bool {
        unsafe {
            let class = *(element as *const P);
            !(self.find_property)(class, name.as_ptr()).is_null()
        }
    }
    pub fn has(&self, name: &str) -> bool {
        let Ok(name) = CString::new(name) else {
            return false;
        };
        let value = unsafe { (self.factory)(name.as_ptr()) };
        if value.is_null() {
            false
        } else {
            let element = unsafe { (self.factory_create)(value, ptr::null()) };
            unsafe { (self.object_unref)(value) }
            if element.is_null() {
                false
            } else {
                unsafe { (self.object_unref)(element) }
                true
            }
        }
    }
    pub fn string(&self, value: *mut c_char) -> String {
        if value.is_null() {
            return String::new();
        }
        let text = unsafe { CStr::from_ptr(value) }
            .to_string_lossy()
            .chars()
            .take(8192)
            .collect();
        unsafe { (self.free)(value as P) }
        text
    }
    pub fn version_text(&self) -> String {
        let (mut a, mut b, mut c, mut d) = (0, 0, 0, 0);
        unsafe { (self.version)(&mut a, &mut b, &mut c, &mut d) }
        format!("{a}.{b}.{c}.{d}")
    }
    pub fn running_us(&self, pipeline: P) -> Result<i64> {
        let clock = unsafe { (self.clock)(pipeline) };
        if clock.is_null() {
            return Err("Capture pipeline has no shared clock".into());
        }
        let time = unsafe { (self.clock_time)(clock) };
        unsafe { (self.object_unref)(clock) }
        let base = unsafe { (self.base_time)(pipeline) };
        if time == u64::MAX || base == u64::MAX || time < base {
            return Err("Capture pipeline clock is not running".into());
        }
        i64::try_from((time - base) / 1000).map_err(|_| "Capture clock overflow".into())
    }
    pub fn sample_us(&self, sample: P) -> Result<i64> {
        let buffer = unsafe { (self.sample_buffer)(sample) };
        if buffer.is_null() {
            return Err("Capture sample has no buffer".into());
        }
        let segment = unsafe { (self.sample_segment)(sample) };
        let pts = unsafe { (*buffer).pts };
        if segment.is_null() || pts == u64::MAX {
            return Err("Capture sample has no running timestamp".into());
        }
        let time = unsafe { (self.to_running)(segment, 3, pts) };
        if time == u64::MAX {
            return Err("Capture sample timestamp is outside its segment".into());
        }
        i64::try_from(time / 1000).map_err(|_| "Capture timestamp overflow".into())
    }
    pub fn bus(&self, pipeline: P) -> Result<bool> {
        let bus = unsafe { (self.bus)(pipeline) };
        if bus.is_null() {
            return Err("Capture graph has no bus".into());
        }
        let message = unsafe { (self.message)(bus, 0, 3) };
        unsafe { (self.object_unref)(bus) }
        if message.is_null() {
            return Ok(false);
        }
        let kind = unsafe { (*(message as *const Message)).type_ };
        let result = if kind == 2 {
            let mut error = ptr::null_mut();
            let mut debug = ptr::null_mut();
            unsafe {
                (self.parse_error)(message, &mut error, &mut debug);
                if !debug.is_null() {
                    (self.free)(debug as P)
                }
            }
            Err(self.error(error, "GStreamer capture"))
        } else {
            Ok(kind == 1)
        };
        unsafe { (self.unref)(message) }
        result
    }
}
static API: OnceLock<Result<Api>> = OnceLock::new();
pub(super) fn api() -> Result<&'static Api> {
    API.get_or_init(Api::load).as_ref().map_err(Clone::clone)
}
pub(super) struct Object {
    pub api: &'static Api,
    pub pointer: P,
    pub pipeline: bool,
}
impl Object {
    pub fn new(api: &'static Api, pointer: P) -> Result<Self> {
        if pointer.is_null() {
            Err("GStreamer capture returned an empty object".into())
        } else {
            Ok(Self {
                api,
                pointer,
                pipeline: false,
            })
        }
    }
    pub fn named(&self, name: &CStr) -> Result<Self> {
        Self::new(self.api, unsafe {
            (self.api.by_name)(self.pointer, name.as_ptr())
        })
    }
    pub fn start(&mut self) -> Result<()> {
        self.pipeline = true;
        if unsafe { (self.api.state)(self.pointer, 4) } == 0 {
            Err("Start GStreamer capture graph failed".into())
        } else {
            Ok(())
        }
    }
}
impl Drop for Object {
    fn drop(&mut self) {
        unsafe {
            if self.pipeline {
                (self.api.state)(self.pointer, 1);
                let mut state = 0;
                let mut pending = 0;
                (self.api.get_state)(self.pointer, &mut state, &mut pending, 500_000_000);
            }
            (self.api.object_unref)(self.pointer)
        }
    }
}
struct SavedSegment {
    api: &'static Api,
    pointer: usize,
}
impl Drop for SavedSegment {
    fn drop(&mut self) {
        unsafe { (self.api.segment_free)(self.pointer as P) }
    }
}
#[derive(Default)]
struct ProbeState {
    segment: Option<SavedSegment>,
    first: Option<i128>,
    error: Option<&'static str>,
}
struct ProbeContext {
    api: &'static Api,
    state: Mutex<ProbeState>,
}
unsafe extern "C" fn encoded_time(_pad: P, info: *mut ProbeInfo, context: P) -> c_int {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| unsafe {
        observe_encoded_time(info, context)
    }));
    if let Ok(value) = result {
        return value;
    }
    if !context.is_null() {
        let context = unsafe { &*context.cast::<ProbeContext>() };
        crate::lock(&context.state).error = Some("Encoded timestamp observer failed");
    }
    1 // Never unwind through the C streaming callback.
}
unsafe fn observe_encoded_time(info: *mut ProbeInfo, context: P) -> c_int {
    // GstHook owns its destroy_notify context through the last in-flight hook reference.
    // No application callback or owner pointer enters this streaming-thread probe.
    if info.is_null() || context.is_null() {
        return 1;
    }
    let context = unsafe { &*context.cast::<ProbeContext>() };
    let info = unsafe { &*info };
    if info.data.is_null() {
        return 1;
    }
    let mut state = crate::lock(&context.state);
    if state.first.is_some() || state.error.is_some() {
        return 1;
    }
    if info.type_ & 64 != 0 {
        let event = unsafe { &*info.data.cast::<EventPrefix>() };
        if event.type_ == 0x460e {
            // GST_EVENT_SEGMENT = (70 << 8) | DOWNSTREAM | SERIALIZED | STICKY
            let mut segment = ptr::null_mut();
            unsafe { (context.api.event_segment)(info.data, &mut segment) };
            if segment.is_null() {
                state.error = Some("Encoded stream has no time segment");
            } else {
                let copy = unsafe { (context.api.segment_copy)(segment) };
                if copy.is_null() {
                    state.error = Some("Copy encoded stream segment");
                } else {
                    state.segment = Some(SavedSegment {
                        api: context.api,
                        pointer: copy as usize,
                    });
                }
            }
        }
    } else if info.type_ & 16 != 0 {
        let buffer = unsafe { &*info.data.cast::<Buffer>() };
        let timestamp = if buffer.dts != u64::MAX {
            buffer.dts
        } else {
            buffer.pts
        };
        // Codec header-only buffers can precede the first timestamped access unit.
        if timestamp != u64::MAX {
            if let Some(segment) = state.segment.as_ref() {
                let mut magnitude = 0;
                let sign = unsafe {
                    (context.api.running_full)(segment.pointer as P, 3, timestamp, &mut magnitude)
                };
                if sign == 1 || sign == -1 {
                    state.first = Some(i128::from(magnitude) * i128::from(sign));
                } else {
                    state.error = Some("Encoded DTS cannot be mapped to its running-time segment");
                }
            } else {
                state.error = Some("Encoded access unit arrived before its segment");
            }
        }
    }
    1 // GST_PAD_PROBE_OK: observe only; preserve buffers and events unchanged.
}
unsafe extern "C" fn release_encoded_time(context: P) {
    if !context.is_null() {
        drop(unsafe { Arc::from_raw(context.cast::<ProbeContext>()) });
    }
}
pub(super) struct TimingProbe {
    pad: Object,
    id: c_ulong,
    context: Arc<ProbeContext>,
}
impl TimingProbe {
    pub fn first(&self) -> Result<Option<i128>> {
        let state = crate::lock(&self.context.state);
        if let Some(error) = state.error {
            return Err(error.into());
        }
        Ok(state.first)
    }
}
impl Drop for TimingProbe {
    fn drop(&mut self) {
        // Removing the hook revokes new invocations; GStreamer retains the context until
        // in-flight invocations release it, then calls release_encoded_time exactly once.
        unsafe { (self.pad.api.probe_remove)(self.pad.pointer, self.id) }
    }
}
impl Object {
    pub fn observe_encoded_time(&self) -> Result<TimingProbe> {
        let pad = Object::new(self.api, unsafe {
            (self.api.static_pad)(self.pointer, c"src".as_ptr())
        })?;
        let context = Arc::new(ProbeContext {
            api: self.api,
            state: Mutex::new(ProbeState::default()),
        });
        let retained = Arc::into_raw(context.clone()) as P;
        let id = unsafe {
            (self.api.probe_add)(
                pad.pointer,
                16 | 64,
                Some(encoded_time),
                retained,
                Some(release_encoded_time),
            )
        };
        if id == 0 {
            unsafe { release_encoded_time(retained) };
            return Err("Install encoded running-time probe".into());
        }
        Ok(TimingProbe { pad, id, context })
    }
}
pub(super) struct Sample {
    pub api: &'static Api,
    pub pointer: P,
}
impl Drop for Sample {
    fn drop(&mut self) {
        unsafe { (self.api.unref)(self.pointer) }
    }
}
pub(super) fn pull(sink: &Object, timeout: u64) -> Option<Sample> {
    let pointer = unsafe { (sink.api.pull)(sink.pointer, timeout) };
    if pointer.is_null() {
        None
    } else {
        Some(Sample {
            api: sink.api,
            pointer,
        })
    }
}
pub(super) fn mapped<T>(
    sample: &Sample,
    maximum: usize,
    action: impl FnOnce(&[u8]) -> Result<T>,
) -> Result<T> {
    let buffer = unsafe { (sample.api.sample_buffer)(sample.pointer) };
    if buffer.is_null() {
        return Err("Capture sample has no pixels/PCM".into());
    }
    let mut map: Map = unsafe { std::mem::zeroed() };
    if unsafe { (sample.api.map)(buffer, &mut map, 1) } == 0 {
        return Err("Map capture sample failed".into());
    }
    let result = if map.data.is_null() || map.size > maximum {
        Err("Capture sample exceeds its buffer budget".into())
    } else {
        action(unsafe { std::slice::from_raw_parts(map.data, map.size) })
    };
    unsafe { (sample.api.unmap)(buffer, &mut map) }
    result
}
