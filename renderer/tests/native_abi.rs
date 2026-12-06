#![cfg(all(feature = "gpu-tests", not(target_arch = "wasm32")))]

use nativekit_renderer::{Quad, SurfaceDescriptor, native::*};
use std::{ffi::CStr, ptr};

fn detail() -> String {
    unsafe { CStr::from_ptr(nk_renderer_last_error()) }
        .to_string_lossy()
        .into_owned()
}
fn ok(status: i32) {
    assert_eq!(status, OK, "{}", detail());
}
struct Context(u64);
impl Drop for Context {
    fn drop(&mut self) {
        ok(nk_renderer_destroy(self.0));
    }
}
unsafe fn create(surface: *const SurfaceDescriptor) -> Context {
    unsafe { create_backend(surface, 1, 1) }
}
unsafe fn create_backend(surface: *const SurfaceDescriptor, backend: u32, flags: u32) -> Context {
    let mut handle = 0;
    ok(unsafe { nk_renderer_create(surface, 37, 19, 1., backend, flags, &mut handle) });
    assert_ne!(handle, 0);
    Context(handle)
}
fn command(rect: [f32; 4], argb: u32) -> Command {
    Command {
        quad: Quad::from_argb(rect, argb, 0.),
        image: 0,
        clip: [0.; 4],
        has_clip: 0,
        reserved: 0,
    }
}
unsafe fn pixels(context: u64) -> Vec<u8> {
    let mut size = 0;
    ok(unsafe { nk_renderer_read_pixels(context, ptr::null_mut(), 0, &mut size) });
    let mut bytes = vec![0; size];
    ok(unsafe { nk_renderer_read_pixels(context, bytes.as_mut_ptr(), bytes.len(), &mut size) });
    bytes
}

#[test]
fn abi_rejects_bad_inputs_and_stale_or_cross_thread_contexts() {
    assert_eq!(nk_renderer_abi_version(), 1);
    assert_eq!(size_of::<Quad>(), 64);
    assert_eq!(size_of::<Command>(), 96);
    assert_eq!(std::mem::offset_of!(Command, image), 64);
    assert_eq!(std::mem::offset_of!(Command, clip), 72);
    assert_eq!(nk_renderer_destroy(0), INVALID_HANDLE);
    assert!(!detail().is_empty());
    unsafe {
        assert_eq!(
            nk_renderer_create(ptr::null(), 37, 19, 1., 1, 1, ptr::null_mut()),
            INVALID_ARGUMENT
        );
        let mut handle = 999;
        assert_eq!(
            nk_renderer_create(ptr::null(), 0, 19, 1., 1, 1, &mut handle),
            INVALID_ARGUMENT
        );
        assert_eq!(handle, 0);
        let descriptor = SurfaceDescriptor {
            kind: 1,
            ..Default::default()
        };
        assert_eq!(
            nk_renderer_create(&descriptor, 37, 19, 1., 1, 1, &mut handle),
            INVALID_ARGUMENT
        );
        let context = create(ptr::null());
        let handle = context.0;
        std::thread::spawn(move || {
            assert_eq!(nk_renderer_resize(handle, 37, 19, 1.), WRONG_THREAD);
            assert_eq!(nk_renderer_destroy(handle), WRONG_THREAD);
            assert!(detail().contains("thread"));
        })
        .join()
        .unwrap();
        assert_eq!(
            nk_renderer_render(handle, 0, ptr::null(), 1),
            INVALID_ARGUMENT
        );
        assert_eq!(
            nk_renderer_render(handle, 0, ptr::null(), 100_001),
            INVALID_ARGUMENT
        );
        assert_eq!(nk_renderer_attach(handle, ptr::null()), INVALID_ARGUMENT);
        assert_eq!(
            nk_renderer_resize(handle, 37, 19, f32::NAN),
            INVALID_ARGUMENT
        );
        drop(context);
        assert_eq!(
            nk_renderer_render(handle, 0, ptr::null(), 0),
            INVALID_HANDLE
        );
        assert_eq!(nk_renderer_destroy(handle), INVALID_HANDLE);
    }
}

#[test]
fn abi_copies_uploads_preserves_pixels_and_suspends_without_reviving_a_detached_window() {
    unsafe {
        let context = create(ptr::null());
        let h = context.0;
        let mut info = Capabilities::default();
        ok(nk_renderer_info(h, &mut info, ptr::null_mut(), 0));
        assert_eq!(info.backend, 1);
        assert_eq!(info.hardware, 0);
        assert!(info.max_texture_size >= 37);
        assert!(info.name_bytes > 1);
        let mut name = vec![0; info.name_bytes as usize];
        assert_eq!(
            nk_renderer_info(h, &mut info, name.as_mut_ptr(), 1),
            BUFFER_SMALL
        );
        ok(nk_renderer_info(
            h,
            &mut info,
            name.as_mut_ptr(),
            name.len(),
        ));
        assert!(CStr::from_bytes_with_nul(&name).is_ok());
        eprintln!(
            "NativeKit C ABI adapter: {}",
            CStr::from_bytes_with_nul(&name).unwrap().to_string_lossy()
        );

        let mut upload = [0, 255, 0, 255];
        ok(nk_renderer_upload(
            h,
            7,
            1,
            1,
            0,
            upload.as_ptr(),
            upload.len(),
        ));
        upload.fill(0);
        let mut image = command([18., 0., 19., 19.], 0xffffffff);
        image.image = 7;
        image.quad.shape[2] = Quad::IMAGE;
        let mut red = command([0., 0., 37., 19.], 0xffff0000);
        red.has_clip = 1;
        red.clip = [0., 0., 18., 19.];
        ok(nk_renderer_render(h, 0xff0000ff, [red, image].as_ptr(), 2));
        let before = pixels(h);
        assert_eq!(before.len(), 37 * 19 * 4);
        assert_eq!(&before[0..4], &[255, 0, 0, 255]);
        let interior = (37 * 10 + 30) * 4;
        assert_eq!(&before[interior..interior + 4], &[0, 255, 0, 255]);
        let mut size = 0;
        let mut too_small = [123; 1];
        assert_eq!(
            nk_renderer_read_pixels(h, too_small.as_mut_ptr(), 1, &mut size),
            BUFFER_SMALL
        );
        assert_eq!(too_small, [123]);
        assert_eq!(size, before.len());
        ok(nk_renderer_remove_image(h, 7));
        assert_eq!(nk_renderer_render(h, 0xffffffff, &image, 1), ERROR);
        assert_eq!(
            pixels(h),
            before,
            "Rejected frame must preserve the previous image"
        );
        ok(nk_renderer_resize(h, 0, 0, 1.));
        assert_eq!(nk_renderer_render(h, 0xffffffff, ptr::null(), 0), SUSPENDED);
        ok(nk_renderer_resize(h, 37, 19, 1.));
        ok(nk_renderer_render(h, 0xff123456, ptr::null(), 0));
        assert_eq!(&pixels(h)[0..4], &[0x12, 0x34, 0x56, 255]);
        ok(nk_renderer_detach(h));
        ok(nk_renderer_resize(h, 37, 19, 1.));
        assert_eq!(nk_renderer_render(h, 0, ptr::null(), 0), SUSPENDED);
    }
}

#[cfg(target_os = "linux")]
mod x11 {
    use super::*;
    use std::ffi::{c_int, c_uint, c_ulong, c_void};
    #[link(name = "X11")]
    unsafe extern "C" {
        fn XOpenDisplay(name: *const std::ffi::c_char) -> *mut c_void;
        fn XDefaultScreen(display: *mut c_void) -> c_int;
        fn XRootWindow(display: *mut c_void, screen: c_int) -> c_ulong;
        fn XCreateSimpleWindow(
            display: *mut c_void,
            parent: c_ulong,
            x: c_int,
            y: c_int,
            width: c_uint,
            height: c_uint,
            border: c_uint,
            border_color: c_ulong,
            background: c_ulong,
        ) -> c_ulong;
        fn XMapWindow(display: *mut c_void, window: c_ulong) -> c_int;
        fn XResizeWindow(
            display: *mut c_void,
            window: c_ulong,
            width: c_uint,
            height: c_uint,
        ) -> c_int;
        fn XDestroyWindow(display: *mut c_void, window: c_ulong) -> c_int;
        fn XSync(display: *mut c_void, discard: c_int) -> c_int;
        fn XCloseDisplay(display: *mut c_void) -> c_int;
    }
    struct Display(*mut c_void);
    impl Drop for Display {
        fn drop(&mut self) {
            unsafe {
                XCloseDisplay(self.0);
            }
        }
    }
    struct Window<'a>(&'a Display, c_ulong);
    impl Drop for Window<'_> {
        fn drop(&mut self) {
            unsafe {
                XDestroyWindow(self.0.0, self.1);
                XSync(self.0.0, 0);
            }
        }
    }
    unsafe fn window(display: &Display, screen: c_int) -> Window<'_> {
        let id = unsafe {
            XCreateSimpleWindow(
                display.0,
                XRootWindow(display.0, screen),
                0,
                0,
                37,
                19,
                0,
                0,
                0,
            )
        };
        assert_ne!(id, 0);
        unsafe {
            XMapWindow(display.0, id);
            XSync(display.0, 0);
        }
        Window(display, id)
    }
    #[test]
    fn vulkan_auto_and_gl_present_resize_and_replace_the_destroyed_x11_window() {
        for (backend, flags) in [(1, 1), (0, 1), (4, 0)] {
            unsafe { replace_window(backend, flags) };
        }
    }
    unsafe fn replace_window(backend: u32, flags: u32) {
        unsafe {
            let display = Display(XOpenDisplay(ptr::null()));
            assert!(!display.0.is_null(), "GPU surface test requires DISPLAY");
            let screen = XDefaultScreen(display.0);
            let first = window(&display, screen);
            let descriptor = SurfaceDescriptor {
                kind: 1,
                display: display.0 as usize,
                window: first.1 as usize,
                screen,
                ..Default::default()
            };
            let context = create_backend(&descriptor, backend, flags);
            let h = context.0;
            let mut info = Capabilities::default();
            ok(nk_renderer_info(h, &mut info, ptr::null_mut(), 0));
            assert_eq!(info.backend, if backend == 0 { 1 } else { backend });
            eprintln!("NativeKit native surface backend: {}", info.backend);
            for _ in 0..3 {
                ok(nk_renderer_render(h, 0xff123456, ptr::null(), 0));
            }
            let background = command([0., 0., 37., 19.], 0xffff0000);
            let mut glass = command([8., 4., 20., 11.], 0x800000ff);
            glass.quad.shape[2] = Quad::GLASS;
            ok(nk_renderer_render(
                h,
                0xff000000,
                [background, glass].as_ptr(),
                2,
            ));
            let output = pixels(h);
            let center = &output[(8 * 37 + 15) * 4..(8 * 37 + 15) * 4 + 4];
            assert!(
                center[0] > 20 && center[2] > 80 && center[3] == 255,
                "Backend {backend} glass: {center:?}"
            );
            XResizeWindow(display.0, first.1, 57, 31);
            XSync(display.0, 0);
            ok(nk_renderer_resize(h, 57, 31, 1.5));
            ok(nk_renderer_render(h, 0xff654321, ptr::null(), 0));
            assert_eq!(pixels(h).len(), 57 * 31 * 4);
            ok(nk_renderer_detach(h));
            drop(first);
            ok(nk_renderer_resize(h, 37, 19, 1.));
            assert_eq!(nk_renderer_render(h, 0, ptr::null(), 0), SUSPENDED);
            let second = window(&display, screen);
            let descriptor = SurfaceDescriptor {
                window: second.1 as usize,
                ..descriptor
            };
            ok(nk_renderer_attach(h, &descriptor));
            ok(nk_renderer_render(h, 0xff102030, ptr::null(), 0));
            drop(context);
            drop(second);
        }
    }
}

#[test]
fn automatic_backend_selection_keeps_a_software_fallback_renderable() {
    unsafe {
        let context = create_backend(ptr::null(), 0, 0);
        let mut info = Capabilities::default();
        ok(nk_renderer_info(context.0, &mut info, ptr::null_mut(), 0));
        assert!((1..=4).contains(&info.backend));
        ok(nk_renderer_render(context.0, 0xff123456, ptr::null(), 0));
        let actual = pixels(context.0);
        assert_eq!(actual.len(), 37 * 19 * 4);
        assert!(
            actual
                .chunks_exact(4)
                .all(|pixel| pixel == [0x12, 0x34, 0x56, 255])
        );
    }
}
