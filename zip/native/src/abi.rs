use crate::{Archive, CHUNK, Compression, EntryReader, Error, Limits, ReadAt, Writer};
use std::{
    cell::RefCell,
    collections::HashMap,
    ffi::{CString, c_char},
    io::{self, Read, Write},
    panic::{AssertUnwindSafe, catch_unwind},
    ptr, slice,
    sync::{Arc, Mutex, OnceLock},
};

pub const ZIP_OK: i32 = 0;
pub const ZIP_INVALID_ARGUMENT: i32 = -1;
pub const ZIP_CLOSED: i32 = -2;
pub const ZIP_IO: i32 = -3;
pub const ZIP_FORMAT: i32 = -4;
pub const ZIP_LIMIT: i32 = -5;
pub const ZIP_UNSUPPORTED: i32 = -6;
pub const ZIP_PANIC: i32 = -127;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct NkZipSource {
    pub size: u64,
    pub context: usize,
    pub read_at: Option<unsafe extern "C" fn(usize, u64, *mut u8, u64) -> i64>,
}
#[repr(C)]
#[derive(Clone, Copy)]
pub struct NkZipSink {
    pub context: usize,
    pub write: Option<unsafe extern "C" fn(usize, *const u8, u64) -> i64>,
    pub flush: Option<unsafe extern "C" fn(usize) -> i32>,
}
#[repr(C)]
#[derive(Clone, Copy)]
pub struct NkZipLimits {
    pub entries: u64,
    pub name_bytes: u64,
    pub retained_names_bytes: u64,
    pub metadata_read_bytes: u64,
    pub archive_bytes: u64,
    pub entry_bytes: u64,
    pub total_bytes: u64,
}
impl Default for NkZipLimits {
    fn default() -> Self {
        let l = Limits::default();
        Self {
            entries: l.entries as u64,
            name_bytes: l.name_bytes as u64,
            retained_names_bytes: l.retained_names_bytes as u64,
            metadata_read_bytes: l.metadata_read_bytes,
            archive_bytes: l.archive_bytes,
            entry_bytes: l.entry_bytes,
            total_bytes: l.total_bytes,
        }
    }
}
#[repr(C)]
#[derive(Default, Debug)]
pub struct NkZipEntryInfo {
    pub size: u64,
    pub compressed_size: u64,
    pub crc32: u32,
    pub compression: u32,
    /// 1 = directory, 2 = symlink, 4 = encrypted, 8 = portable name available.
    pub flags: u32,
    pub name_bytes: u32,
    pub safe_name_bytes: u32,
    pub reserved: u32,
}
struct CallbackSource(NkZipSource);
impl ReadAt for CallbackSource {
    fn len(&self) -> io::Result<u64> {
        Ok(self.0.size)
    }
    fn read_at(&self, offset: u64, output: &mut [u8]) -> io::Result<usize> {
        let count = unsafe {
            (self.0.read_at.unwrap())(
                self.0.context,
                offset,
                output.as_mut_ptr(),
                output.len() as u64,
            )
        };
        if count < 0 {
            Err(io::Error::other("ZIP input callback failed"))
        } else {
            usize::try_from(count).map_err(|_| io::Error::other("Invalid ZIP callback read count"))
        }
    }
}
struct CallbackSink(NkZipSink);
impl Write for CallbackSink {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        let count =
            unsafe { (self.0.write.unwrap())(self.0.context, data.as_ptr(), data.len() as u64) };
        if count < 0 {
            Err(io::Error::other("ZIP output callback failed"))
        } else {
            usize::try_from(count).map_err(|_| io::Error::other("Invalid ZIP callback write count"))
        }
    }
    fn flush(&mut self) -> io::Result<()> {
        if unsafe { (self.0.flush.unwrap())(self.0.context) } == 0 {
            Ok(())
        } else {
            Err(io::Error::other("ZIP flush callback failed"))
        }
    }
}
type ReaderState = Mutex<Option<Archive<CallbackSource>>>;
struct StreamState {
    owner: Arc<ReaderState>,
    body: Mutex<Option<EntryReader<CallbackSource>>>,
}
#[derive(Clone)]
enum Handle {
    Reader(Arc<ReaderState>),
    Stream(Arc<StreamState>),
    Writer(Arc<Mutex<Option<Writer<CallbackSink>>>>),
}
struct Registry {
    next: u64,
    handles: HashMap<u64, Handle>,
}
impl Default for Registry {
    fn default() -> Self {
        Self {
            next: 1,
            handles: HashMap::new(),
        }
    }
}
static REGISTRY: OnceLock<Mutex<Registry>> = OnceLock::new();
thread_local! { static LAST: RefCell<CString> = RefCell::new(CString::default()); }
struct Failure(i32, String);
type Result<T> = std::result::Result<T, Failure>;
impl From<Error> for Failure {
    fn from(error: Error) -> Self {
        let code = match &error {
            Error::Io(_) => ZIP_IO,
            Error::Format(_) => ZIP_FORMAT,
            Error::Limit(_) => ZIP_LIMIT,
            Error::Unsupported(_) => ZIP_UNSUPPORTED,
            Error::Closed => ZIP_CLOSED,
        };
        Self(code, error.to_string())
    }
}
impl From<io::Error> for Failure {
    fn from(error: io::Error) -> Self {
        Self(ZIP_IO, error.to_string())
    }
}
fn argument(message: &str) -> Failure {
    Failure(ZIP_INVALID_ARGUMENT, message.into())
}
fn closed() -> Failure {
    Failure(ZIP_CLOSED, "ZIP handle is unavailable".into())
}
fn last(message: &str) {
    LAST.with(|s| *s.borrow_mut() = CString::new(message.replace('\0', " ")).unwrap_or_default());
}
fn boundary(operation: impl FnOnce() -> Result<()>) -> i32 {
    last("");
    match catch_unwind(AssertUnwindSafe(operation)) {
        Ok(Ok(())) => ZIP_OK,
        Ok(Err(Failure(code, message))) => {
            last(&message);
            code
        }
        Err(_) => {
            last("ZIP operation panicked");
            ZIP_PANIC
        }
    }
}
fn registry() -> &'static Mutex<Registry> {
    REGISTRY.get_or_init(Default::default)
}
fn find(id: u64) -> Result<Handle> {
    registry()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .handles
        .get(&id)
        .cloned()
        .ok_or_else(closed)
}
fn insert(value: Handle) -> Result<u64> {
    let mut registry = registry().lock().unwrap_or_else(|e| e.into_inner());
    let next = registry
        .next
        .checked_add(1)
        .ok_or_else(|| argument("ZIP handle range exhausted"))?;
    registry
        .handles
        .try_reserve(1)
        .map_err(|_| argument("Cannot reserve ZIP handle"))?;
    let id = registry.next;
    registry.next = next;
    registry.handles.insert(id, value);
    Ok(id)
}
fn remove(id: u64) -> Option<Handle> {
    registry()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .handles
        .remove(&id)
}
fn output<T>(address: *mut T) -> Result<()> {
    if address.is_null() || address as usize % align_of::<T>() != 0 {
        Err(argument("Invalid ZIP output address"))
    } else {
        Ok(())
    }
}
unsafe fn descriptor<T: Copy>(address: *const T) -> Result<T> {
    if address.is_null() || address as usize % align_of::<T>() != 0 {
        return Err(argument("Invalid ZIP descriptor address"));
    }
    Ok(unsafe { *address })
}
unsafe fn input<'a>(address: *const u8, length: u64, limit: usize) -> Result<&'a [u8]> {
    if length > limit as u64 || length > isize::MAX as u64 {
        return Err(argument("ZIP input is too large"));
    }
    if length == 0 {
        return Ok(&[]);
    }
    if address.is_null() {
        return Err(argument("Invalid ZIP input address"));
    }
    Ok(unsafe { slice::from_raw_parts(address, length as usize) })
}
fn limits(value: NkZipLimits) -> Result<Limits> {
    Ok(Limits {
        entries: value
            .entries
            .try_into()
            .map_err(|_| argument("ZIP entry count overflows"))?,
        name_bytes: value
            .name_bytes
            .try_into()
            .map_err(|_| argument("ZIP name limit overflows"))?,
        retained_names_bytes: value
            .retained_names_bytes
            .try_into()
            .map_err(|_| argument("ZIP metadata limit overflows"))?,
        metadata_read_bytes: value.metadata_read_bytes,
        archive_bytes: value.archive_bytes,
        entry_bytes: value.entry_bytes,
        total_bytes: value.total_bytes,
    })
}
fn reader(id: u64, operation: impl FnOnce(&Archive<CallbackSource>) -> Result<()>) -> Result<()> {
    let Handle::Reader(owner) = find(id)? else {
        return Err(closed());
    };
    let mut state = owner.lock().unwrap_or_else(|e| e.into_inner());
    let archive = state.as_ref().ok_or_else(closed)?;
    match catch_unwind(AssertUnwindSafe(|| operation(archive))) {
        Ok(value) => value,
        Err(panic) => {
            state.take();
            std::panic::resume_unwind(panic);
        }
    }
}
fn writer(id: u64, operation: impl FnOnce(&mut Writer<CallbackSink>) -> Result<()>) -> Result<()> {
    let Handle::Writer(owner) = find(id)? else {
        return Err(closed());
    };
    let mut state = owner.lock().unwrap_or_else(|e| e.into_inner());
    let active = state.as_mut().ok_or_else(closed)?;
    match catch_unwind(AssertUnwindSafe(|| operation(active))) {
        Ok(value) => value,
        Err(panic) => {
            state.take();
            std::panic::resume_unwind(panic);
        }
    }
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_zip_abi_version() -> u32 {
    1
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_zip_last_error() -> *const c_char {
    LAST.with(|s| s.borrow().as_ptr())
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_zip_reader_open(
    source: *const NkZipSource,
    config: *const NkZipLimits,
    out: *mut u64,
) -> i32 {
    boundary(|| {
        output(out)?;
        unsafe {
            *out = 0;
        }
        let source = unsafe { descriptor(source)? };
        let config = if config.is_null() {
            NkZipLimits::default()
        } else {
            unsafe { descriptor(config)? }
        };
        if source.read_at.is_none() {
            return Err(argument("Missing ZIP input callback"));
        }
        let archive = Archive::open(Arc::new(CallbackSource(source)), limits(config)?)?;
        let id = insert(Handle::Reader(Arc::new(Mutex::new(Some(archive)))))?;
        unsafe {
            *out = id;
        }
        Ok(())
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_zip_reader_destroy(id: u64) -> i32 {
    boundary(|| {
        let Some(value) = find(id).ok() else {
            return Ok(());
        };
        let Handle::Reader(owner) = value else {
            return Err(closed());
        };
        // All stream reads take this owner lock before their body lock. Returning means no
        // callback is running and no later stream can invoke the source context.
        owner.lock().unwrap_or_else(|e| e.into_inner()).take();
        let mut registry = registry().lock().unwrap_or_else(|e| e.into_inner());
        registry.handles.remove(&id);
        registry.handles.retain(
            |_, value| !matches!(value, Handle::Stream(s) if Arc::ptr_eq(&s.owner, &owner)),
        );
        Ok(())
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_zip_entry_count(id: u64, out: *mut u64) -> i32 {
    boundary(|| {
        output(out)?;
        reader(id, |archive| {
            unsafe {
                *out = archive.entries()?.len() as u64;
            }
            Ok(())
        })
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_zip_entry_info_get(
    id: u64,
    index: u64,
    out: *mut NkZipEntryInfo,
) -> i32 {
    boundary(|| {
        output(out)?;
        reader(id, |archive| {
            let entry = archive
                .entries()?
                .get(usize::try_from(index).map_err(|_| argument("ZIP index overflows"))?)
                .ok_or_else(|| argument("Unknown ZIP entry"))?;
            let flags = match entry.kind {
                crate::EntryKind::File => 0,
                crate::EntryKind::Directory => 1,
                crate::EntryKind::Symlink => 2,
            } | if entry.encrypted { 4 } else { 0 }
                | if entry.safe_name.is_some() { 8 } else { 0 };
            unsafe {
                *out = NkZipEntryInfo {
                    size: entry.size,
                    compressed_size: entry.compressed_size,
                    crc32: entry.crc32,
                    compression: entry.compression.to_u16() as u32,
                    flags,
                    name_bytes: entry
                        .name
                        .len()
                        .try_into()
                        .map_err(|_| argument("ZIP name overflows"))?,
                    safe_name_bytes: entry
                        .safe_name
                        .as_ref()
                        .map_or(0, String::len)
                        .try_into()
                        .map_err(|_| argument("ZIP name overflows"))?,
                    reserved: 0,
                };
            }
            Ok(())
        })
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_zip_entry_name(
    id: u64,
    index: u64,
    safe: u32,
    out: *mut u8,
    capacity: u64,
) -> i32 {
    boundary(|| {
        if safe > 1 {
            return Err(argument("Unknown ZIP name kind"));
        }
        reader(id, |archive| {
            let entry = archive
                .entries()?
                .get(usize::try_from(index).map_err(|_| argument("ZIP index overflows"))?)
                .ok_or_else(|| argument("Unknown ZIP entry"))?;
            let text = if safe == 0 {
                &entry.name
            } else {
                entry
                    .safe_name
                    .as_ref()
                    .ok_or_else(|| argument("ZIP name is unsafe"))?
            };
            if capacity < text.len() as u64 {
                return Err(argument("ZIP name buffer is too small"));
            }
            if !text.is_empty() {
                output(out)?;
                unsafe {
                    ptr::copy_nonoverlapping(text.as_ptr(), out, text.len());
                }
            }
            Ok(())
        })
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_zip_entry_open(id: u64, index: u64, out: *mut u64) -> i32 {
    boundary(|| {
        output(out)?;
        unsafe {
            *out = 0;
        }
        let Handle::Reader(owner) = find(id)? else {
            return Err(closed());
        };
        let state = owner.lock().unwrap_or_else(|e| e.into_inner());
        let archive = state.as_ref().ok_or_else(closed)?;
        let body = archive
            .open_entry(usize::try_from(index).map_err(|_| argument("ZIP index overflows"))?)?;
        let stream = insert(Handle::Stream(Arc::new(StreamState {
            owner: Arc::clone(&owner),
            body: Mutex::new(Some(body)),
        })))?;
        unsafe {
            *out = stream;
        }
        Ok(())
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_zip_stream_read(
    id: u64,
    out: *mut u8,
    capacity: u64,
    read: *mut u32,
    verified: *mut u32,
) -> i32 {
    boundary(|| {
        output(read)?;
        output(verified)?;
        unsafe {
            *read = 0;
            *verified = 0;
        }
        if capacity == 0 || capacity > CHUNK as u64 {
            return Err(argument("ZIP stream buffer must contain 1..65536 bytes"));
        }
        output(out)?;
        let Handle::Stream(stream) = find(id)? else {
            return Err(closed());
        };
        let mut owner = stream.owner.lock().unwrap_or_else(|e| e.into_inner());
        owner.as_ref().ok_or_else(closed)?;
        let mut body_state = stream.body.lock().unwrap_or_else(|e| e.into_inner());
        let body = body_state.as_mut().ok_or_else(closed)?;
        let result = catch_unwind(AssertUnwindSafe(|| {
            let count = body.read(unsafe { slice::from_raw_parts_mut(out, capacity as usize) })?;
            unsafe {
                *read = count as u32;
                *verified = u32::from(body.verified());
            }
            Ok(())
        }));
        match result {
            Ok(value) => value,
            Err(panic) => {
                body_state.take();
                owner.take();
                std::panic::resume_unwind(panic)
            }
        }
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_zip_stream_destroy(id: u64) -> i32 {
    boundary(|| match find(id).ok() {
        None => Ok(()),
        Some(Handle::Stream(stream)) => {
            let _owner = stream.owner.lock().unwrap_or_else(|e| e.into_inner());
            stream.body.lock().unwrap_or_else(|e| e.into_inner()).take();
            remove(id);
            Ok(())
        }
        _ => Err(closed()),
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_zip_writer_open(
    sink: *const NkZipSink,
    config: *const NkZipLimits,
    out: *mut u64,
) -> i32 {
    boundary(|| {
        output(out)?;
        unsafe {
            *out = 0;
        }
        let sink = unsafe { descriptor(sink)? };
        let config = if config.is_null() {
            NkZipLimits::default()
        } else {
            unsafe { descriptor(config)? }
        };
        if sink.write.is_none() || sink.flush.is_none() {
            return Err(argument("Missing ZIP output callbacks"));
        }
        let value = Writer::new(CallbackSink(sink), limits(config)?);
        let id = insert(Handle::Writer(Arc::new(Mutex::new(Some(value)))))?;
        unsafe {
            *out = id;
        }
        Ok(())
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_zip_writer_start(
    id: u64,
    name: *const u8,
    length: u64,
    kind: u32,
) -> i32 {
    boundary(|| {
        let bytes = unsafe { input(name, length, u16::MAX as usize)? };
        let name =
            std::str::from_utf8(bytes).map_err(|_| argument("ZIP entry name must be UTF-8"))?;
        if kind > 2 {
            return Err(argument("Unknown ZIP entry kind"));
        }
        writer(id, |writer| {
            match kind {
                0 => writer.start_file(name, Compression::Stored)?,
                1 => writer.start_file(name, Compression::Deflated)?,
                _ => writer.add_directory(name)?,
            };
            Ok(())
        })
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_zip_writer_write(id: u64, bytes: *const u8, length: u64) -> i32 {
    boundary(|| {
        let data = unsafe { input(bytes, length, CHUNK)? };
        writer(id, |writer| {
            writer.write_all(data)?;
            Ok(())
        })
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_zip_writer_finish(id: u64) -> i32 {
    boundary(|| {
        let Handle::Writer(owner) = find(id)? else {
            return Err(closed());
        };
        let mut state = owner.lock().unwrap_or_else(|e| e.into_inner());
        let writer = state.take().ok_or_else(closed)?;
        remove(id);
        writer.finish()?;
        Ok(())
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_zip_writer_destroy(id: u64) -> i32 {
    boundary(|| match find(id).ok() {
        None => Ok(()),
        Some(Handle::Writer(owner)) => {
            let mut state = owner.lock().unwrap_or_else(|e| e.into_inner());
            state.take();
            remove(id);
            Ok(())
        }
        _ => Err(closed()),
    })
}
