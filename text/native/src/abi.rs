use crate::*;
use std::{
    cell::RefCell,
    collections::HashMap,
    ffi::{CString, c_char},
    panic::{AssertUnwindSafe, catch_unwind},
    ptr, slice,
    sync::{Mutex, OnceLock},
    thread::ThreadId,
};
pub const TEXT_OK: i32 = 0;
pub const TEXT_ERROR: i32 = -1;
pub const TEXT_INVALID_HANDLE: i32 = -2;
pub const TEXT_WRONG_THREAD: i32 = -3;
pub const TEXT_BUFFER_SMALL: i32 = -5;
pub const TEXT_INVALID_ARGUMENT: i32 = -6;
struct Failure(i32, String);
type Result<T> = std::result::Result<T, Failure>;
fn error(message: impl std::fmt::Display) -> Failure {
    Failure(TEXT_ERROR, message.to_string())
}
fn arg(message: impl Into<String>) -> Failure {
    Failure(TEXT_INVALID_ARGUMENT, message.into())
}
fn stale() -> Failure {
    Failure(TEXT_INVALID_HANDLE, "Text handle is unavailable".into())
}
struct Context {
    engine: TextEngine,
    owner: ThreadId,
    failed: bool,
    raster: Option<((u64, u32, u32), TextBitmap)>,
}
struct Layout {
    owner: u64,
    value: TextLayout,
}
struct State {
    next: u64,
    contexts: HashMap<u64, Context>,
    layouts: HashMap<u64, Layout>,
}
impl Default for State {
    fn default() -> Self {
        Self {
            next: 1,
            contexts: HashMap::new(),
            layouts: HashMap::new(),
        }
    }
}
impl State {
    fn id(&mut self) -> Result<u64> {
        let id = self.next;
        self.next = self
            .next
            .checked_add(1)
            .ok_or_else(|| error("Text handle space exhausted"))?;
        Ok(id)
    }
    fn layout(&self, ctx: u64, id: u64) -> Result<&TextLayout> {
        let l = self.layouts.get(&id).ok_or_else(stale)?;
        if l.owner != ctx {
            return Err(stale());
        }
        Ok(&l.value)
    }
}
static STATE: OnceLock<Mutex<State>> = OnceLock::new();
thread_local! {static LAST_ERROR:RefCell<CString>=RefCell::new(CString::default());}
fn last(message: &str) {
    LAST_ERROR
        .with(|c| *c.borrow_mut() = CString::new(message.replace('\0', " ")).unwrap_or_default());
}
fn boundary(operation: impl FnOnce() -> Result<()>) -> i32 {
    last("");
    match catch_unwind(AssertUnwindSafe(operation)) {
        Ok(Ok(())) => TEXT_OK,
        Ok(Err(Failure(code, message))) => {
            last(&message);
            code
        }
        Err(_) => {
            last("Text operation panicked");
            TEXT_ERROR
        }
    }
}
fn context(id: u64, allow_failed: bool, operation: impl FnOnce(&mut State) -> Result<()>) -> i32 {
    boundary(|| {
        let mut state = STATE
            .get_or_init(Default::default)
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let ctx = state.contexts.get(&id).ok_or_else(stale)?;
        if ctx.owner != std::thread::current().id() {
            return Err(Failure(
                TEXT_WRONG_THREAD,
                "Text engine belongs to another thread".into(),
            ));
        }
        if ctx.failed && !allow_failed {
            return Err(error("Text engine failed; recreate it"));
        }
        match catch_unwind(AssertUnwindSafe(|| operation(&mut state))) {
            Ok(value) => value,
            Err(_) => {
                if let Some(ctx) = state.contexts.get_mut(&id) {
                    ctx.failed = true;
                }
                Err(error("Text operation panicked; recreate the engine"))
            }
        }
    })
}
fn output<T>(p: *mut T) -> Result<()> {
    if p.is_null() || (p as usize) % align_of::<T>() != 0 {
        Err(arg("Invalid output buffer"))
    } else {
        Ok(())
    }
}
unsafe fn input<'a, T>(p: *const T, n: usize) -> Result<&'a [T]> {
    if n == 0 {
        return Ok(&[]);
    }
    if p.is_null()
        || (p as usize) % align_of::<T>() != 0
        || n.checked_mul(size_of::<T>())
            .is_none_or(|v| v > isize::MAX as usize)
    {
        return Err(arg("Invalid input buffer"));
    }
    // SAFETY: the C caller provides readable initialized storage for the declared length.
    Ok(unsafe { slice::from_raw_parts(p, n) })
}
unsafe fn string<'a>(p: *const u8, n: usize, max: usize) -> Result<&'a str> {
    if n > max {
        return Err(arg("Text input exceeds its byte limit"));
    }
    // SAFETY: the caller keeps the UTF-8 allocation readable during this call.
    std::str::from_utf8(unsafe { input(p, n)? }).map_err(|e| arg(e.to_string()))
}
unsafe fn copy<T: Copy>(
    values: &[T],
    dest: *mut T,
    capacity: usize,
    written: *mut usize,
) -> Result<()> {
    output(written)?;
    // SAFETY: written references writable size_t storage supplied by the caller.
    unsafe {
        written.write(values.len());
    }
    if dest.is_null() && capacity == 0 {
        return Ok(());
    }
    output(dest)?;
    if capacity < values.len() {
        return Err(Failure(
            TEXT_BUFFER_SMALL,
            "Text output buffer is too small".into(),
        ));
    }
    // SAFETY: output capacity covers the source records, and caller storage is disjoint from Rust-owned storage.
    unsafe {
        ptr::copy_nonoverlapping(values.as_ptr(), dest, values.len());
    }
    Ok(())
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_text_abi_version() -> u32 {
    1
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_text_last_error() -> *const c_char {
    LAST_ERROR.with(|c| c.borrow().as_ptr())
}
/// # Safety
/// UTF-8 locale and the output handle remain readable/writable for the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_text_create(locale: *const u8, length: usize, out: *mut u64) -> i32 {
    boundary(|| {
        output(out)?;
        unsafe { out.write(0) };
        let locale = unsafe { string(locale, length, 64)? };
        let engine = TextEngine::new(locale).map_err(error)?;
        let mut state = STATE
            .get_or_init(Default::default)
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let id = state.id()?;
        state.contexts.insert(
            id,
            Context {
                engine,
                owner: std::thread::current().id(),
                failed: false,
                raster: None,
            },
        );
        unsafe { out.write(id) };
        Ok(())
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_text_destroy(ctx: u64) -> i32 {
    context(ctx, true, |state| {
        state.layouts.retain(|_, l| l.owner != ctx);
        state.contexts.remove(&ctx);
        Ok(())
    })
}
/// # Safety
/// Font bytes and output count reference caller-owned readable/writable allocations.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_text_add_font(
    ctx: u64,
    data: *const u8,
    length: usize,
    faces: *mut u32,
) -> i32 {
    context(ctx, false, |state| {
        output(faces)?;
        unsafe { faces.write(0) };
        if length > 32 * 1024 * 1024 {
            return Err(arg("Font data exceeds its byte limit"));
        }
        if state.layouts.values().any(|l| l.owner == ctx) {
            return Err(arg("Register fonts before creating layouts"));
        }
        let bytes = unsafe { input(data, length)? };
        let count = state
            .contexts
            .get_mut(&ctx)
            .unwrap()
            .engine
            .add_font(bytes)
            .map_err(arg)?;
        unsafe { faces.write(count) };
        Ok(())
    })
}
/// # Safety
/// Input text/family/style and output handle point to valid storage for the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_text_layout(
    ctx: u64,
    text: *const u8,
    length: usize,
    family: *const u8,
    family_length: usize,
    style: *const TextStyle,
    out: *mut u64,
) -> i32 {
    context(ctx, false, |state| {
        output(out)?;
        unsafe { out.write(0) };
        if state.layouts.values().filter(|l| l.owner == ctx).count() >= 4096
            || state
                .layouts
                .values()
                .filter(|l| l.owner == ctx)
                .map(|l| l.value.text.len())
                .sum::<usize>()
                + length
                > 8 * 1024 * 1024
        {
            return Err(arg("Layout capacity exceeded"));
        }
        let text = unsafe { string(text, length, 262144)? };
        let family = unsafe { string(family, family_length, 256)? };
        let style = if style.is_null() {
            TextStyle::default()
        } else {
            (unsafe { input(style, 1)? })[0]
        };
        let layout = state
            .contexts
            .get_mut(&ctx)
            .unwrap()
            .engine
            .layout(text, family, style)
            .map_err(arg)?;
        let id = state.id()?;
        state.layouts.insert(
            id,
            Layout {
                owner: ctx,
                value: layout,
            },
        );
        unsafe { out.write(id) };
        Ok(())
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_text_layout_options(
    ctx: u64,
    text: *const u8,
    length: usize,
    family: *const u8,
    family_length: usize,
    style: *const TextStyle,
    options: *const u8,
    options_length: usize,
    out: *mut u64,
) -> i32 {
    context(ctx, false, |state| {
        output(out)?;
        unsafe { out.write(0) };
        if state.layouts.values().filter(|l| l.owner == ctx).count() >= 4096
            || state
                .layouts
                .values()
                .filter(|l| l.owner == ctx)
                .map(|l| l.value.text.len())
                .sum::<usize>()
                + length
                > 8 * 1024 * 1024
        {
            return Err(arg("Layout capacity exceeded"));
        }
        let text = unsafe { string(text, length, 262144)? };
        let family = unsafe { string(family, family_length, 256)? };
        let style = if style.is_null() {
            TextStyle::default()
        } else {
            (unsafe { input(style, 1)? })[0]
        };
        let options=unsafe{string(options,options_length,262144)}?;
        let options:TextLayoutOptions=serde_json::from_str(options).map_err(|error|arg(error.to_string()))?;
        let layout = state
            .contexts
            .get_mut(&ctx)
            .unwrap()
            .engine
            .layout_with_options(text, family, style, &options)
            .map_err(arg)?;
        let id = state.id()?;
        state.layouts.insert(
            id,
            Layout {
                owner: ctx,
                value: layout,
            },
        );
        unsafe { out.write(id) };
        Ok(())
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_text_attachments(ctx:u64,layout:u64,out:*mut TextPlacedAttachment,capacity:usize,written:*mut usize)->i32{
    context(ctx,false,|state|{let layout=state.layout(ctx,layout)?;unsafe{copy(&layout.value.attachments,out,capacity,written)}})
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_text_layout_destroy(ctx: u64, layout: u64) -> i32 {
    context(ctx, true, |state| {
        state.layout(ctx, layout)?;
        state.layouts.remove(&layout);
        let cache = &mut state.contexts.get_mut(&ctx).unwrap().raster;
        if cache.as_ref().is_some_and(|(key, _)| key.0 == layout) {
            *cache = None;
        }
        Ok(())
    })
}
/// # Safety
/// The output points to one writable TextMetrics record.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_text_metrics(ctx: u64, layout: u64, out: *mut TextMetrics) -> i32 {
    context(ctx, false, |state| {
        output(out)?;
        let value = state.layout(ctx, layout)?.metrics;
        unsafe { out.write(value) };
        Ok(())
    })
}
/// # Safety
/// Output capacity counts TextGlyph records; written points to one writable size_t.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_text_glyphs(
    ctx: u64,
    layout: u64,
    out: *mut TextGlyph,
    capacity: usize,
    written: *mut usize,
) -> i32 {
    context(ctx, false, |state| unsafe {
        copy(&state.layout(ctx, layout)?.glyphs, out, capacity, written)
    })
}
/// # Safety
/// Output capacity counts u32 records; written points to one writable size_t.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_text_boundaries(
    ctx: u64,
    layout: u64,
    out: *mut u32,
    capacity: usize,
    written: *mut usize,
) -> i32 {
    context(ctx, false, |state| unsafe {
        copy(
            &state.layout(ctx, layout)?.boundaries,
            out,
            capacity,
            written,
        )
    })
}
/// # Safety
/// The output points to one writable TextCaret record. Offsets are UTF-16 code units.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_text_caret(
    ctx: u64,
    layout: u64,
    offset: u32,
    affinity: u32,
    out: *mut TextCaret,
) -> i32 {
    context(ctx, false, |state| {
        output(out)?;
        if affinity > 1 {
            return Err(arg("Unknown caret affinity"));
        }
        let value = state.layout(ctx, layout)?.caret(offset, affinity);
        unsafe { out.write(value) };
        Ok(())
    })
}
/// # Safety
/// The output points to one writable TextCaret record; coordinates are logical pixels.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_text_hit(
    ctx: u64,
    layout: u64,
    x: f32,
    y: f32,
    out: *mut TextCaret,
) -> i32 {
    context(ctx, false, |state| {
        output(out)?;
        if !x.is_finite() || !y.is_finite() {
            return Err(arg("Non-finite hit coordinate"));
        }
        let value = state.layout(ctx, layout)?.hit(x, y);
        unsafe { out.write(value) };
        Ok(())
    })
}
/// # Safety
/// Output capacity counts TextRect records; written points to one writable size_t.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_text_selection(
    ctx: u64,
    layout: u64,
    start: u32,
    end: u32,
    out: *mut TextRect,
    capacity: usize,
    written: *mut usize,
) -> i32 {
    context(ctx, false, |state| {
        let value = state.layout(ctx, layout)?.selection(start, end);
        unsafe { copy(&value, out, capacity, written) }
    })
}
/// # Safety
/// Info points to one writable GlyphInfo. Pixels is null/zero for a query, or a writable byte buffer.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_text_glyph(
    ctx: u64,
    glyph: u64,
    info: *mut GlyphInfo,
    pixels: *mut u8,
    capacity: usize,
) -> i32 {
    context(ctx, false, |state| {
        output(info)?;
        let value = state
            .contexts
            .get_mut(&ctx)
            .unwrap()
            .engine
            .glyph(glyph)
            .map_err(error)?;
        unsafe { info.write(value.info) };
        if pixels.is_null() && capacity == 0 {
            return Ok(());
        }
        output(pixels)?;
        if capacity < value.pixels.len() {
            return Err(Failure(
                TEXT_BUFFER_SMALL,
                "Glyph byte buffer is too small".into(),
            ));
        }
        unsafe { ptr::copy_nonoverlapping(value.pixels.as_ptr(), pixels, value.pixels.len()) };
        Ok(())
    })
}
/// # Safety
/// Info points to one writable BitmapInfo. Pixels is null/zero for a query, or writable for capacity bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_text_raster(
    ctx: u64,
    layout: u64,
    color: u32,
    padding: u32,
    info: *mut BitmapInfo,
    pixels: *mut u8,
    capacity: usize,
) -> i32 {
    context(ctx, false, |state| {
        output(info)?;
        state.layout(ctx, layout)?;
        let State {
            contexts, layouts, ..
        } = state;
        let owner = contexts.get_mut(&ctx).unwrap();
        let key = (layout, color, padding);
        if owner.raster.as_ref().is_none_or(|(old, _)| *old != key) {
            owner.raster = Some((
                key,
                owner
                    .engine
                    .raster(&layouts[&layout].value, color, padding)
                    .map_err(arg)?,
            ));
        }
        let value = &owner.raster.as_ref().unwrap().1;
        unsafe { info.write(value.info) };
        if pixels.is_null() && capacity == 0 {
            return Ok(());
        }
        output(pixels)?;
        if capacity < value.pixels.len() {
            return Err(Failure(
                TEXT_BUFFER_SMALL,
                "Raster byte buffer is too small".into(),
            ));
        }
        unsafe { ptr::copy_nonoverlapping(value.pixels.as_ptr(), pixels, value.pixels.len()) };
        owner.raster = None;
        Ok(())
    })
}
