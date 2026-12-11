//! One native binary for graphics, fonts, QR, ZIP, networking, audio and media.
//! Keeping their entry points reachable also permits one Apple static archive,
//! with one copy of the Rust runtime.

use std::ffi::c_void;

#[unsafe(no_mangle)]
pub extern "C" fn nk_runtime_abi_version() -> u32 {
    1
}

/// Resolve an exact UTF-8 ABI symbol. Unknown names return null.
///
/// # Safety
/// `name` must identify `length` readable bytes; it may be null only for length zero.
/// The result has the signature in the corresponding engine's C header.
#[cfg(not(target_arch = "wasm32"))]
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_runtime_lookup(name: *const u8, length: usize) -> *const c_void {
    use nativekit_audio::ffi::*;
    use nativekit_media::ffi::*;
    use nativekit_net::ffi::*;
    use nativekit_qr::*;
    use nativekit_renderer::native::*;
    use nativekit_text::*;
    use nativekit_zip::*;
    use nativekit_ui_accessibility::*;
    use nativekit_webrtc::*;
    use nativekit_capture::*;
    use nativekit_image::*;
    use nativekit_storage::*;
    if name.is_null() || length == 0 || length > 128 {
        return std::ptr::null();
    }
    let bytes = unsafe { std::slice::from_raw_parts(name, length) };
    macro_rules! symbols {
        ($($function:ident),* $(,)?) => {
            match bytes {
                $(value if value == stringify!($function).as_bytes() => $function as *const c_void,)*
                _ => std::ptr::null(),
            }
        };
    }
    symbols!(
        nk_renderer_abi_version,
        nk_renderer_last_error,
        nk_renderer_create,
        nk_renderer_destroy,
        nk_renderer_resize,
        nk_renderer_attach,
        nk_renderer_detach,
        nk_renderer_upload,
        nk_renderer_remove_image,
        nk_renderer_render,
        nk_renderer_info,
        nk_renderer_read_pixels,
        nk_text_abi_version,
        nk_text_last_error,
        nk_text_create,
        nk_text_destroy,
        nk_text_add_font,
        nk_text_layout,
        nk_text_layout_options,
        nk_text_layout_destroy,
        nk_text_metrics,
        nk_text_glyphs,
        nk_text_boundaries,
        nk_text_caret,
        nk_text_hit,
        nk_text_selection,
        nk_text_attachments,
        nk_text_glyph,
        nk_text_raster,
        nk_ui_a11y_abi_version,
        nk_ui_a11y_last_error,
        nk_ui_a11y_create,
        nk_ui_a11y_update,
        nk_ui_a11y_poll,
        nk_ui_a11y_dispose,
        nk_webrtc_abi_version,
        nk_webrtc_open,
        nk_webrtc_request,
        nk_webrtc_job_poll,
        nk_webrtc_job_cancel,
        nk_webrtc_job_release,
        nk_webrtc_event,
        nk_webrtc_peer_close,
        nk_webrtc_close,
        nk_webrtc_write_encoded,
        nk_webrtc_read_rtp,
        nk_webrtc_write_audio,
        nk_webrtc_write_video,
        nk_webrtc_read_audio,
        nk_webrtc_read_video,
        nk_capture_abi_version,
        nk_capture_capabilities,
        nk_capture_probe_json,
        nk_capture_open,
        nk_capture_poll,
        nk_capture_frame_info,
        nk_capture_frame_copy,
        nk_capture_pause,
        nk_capture_rotation,
        nk_capture_cancel,
        nk_capture_finish,
        nk_capture_close,
        nk_capture_error,
        nk_capture_jpeg,
        nk_image_abi_version,
        nk_image_open,
        nk_image_get_info,
        nk_image_frame,
        nk_image_copy_error,
        nk_image_close,
        nk_image_decoder_reset,
        nk_storage_secret_abi_version,
        nk_storage_secret_backend,
        nk_storage_secret_get,
        nk_storage_secret_set,
        nk_storage_secret_delete,
        nk_storage_secret_copy_error,
        nk_qr_abi_version,
        nk_qr_last_error,
        nk_qr_encode,
        nk_qr_decoder_create,
        nk_qr_decoder_destroy,
        nk_qr_decode,
        nk_qr_result_info,
        nk_qr_result_copy,
        nk_zip_abi_version,
        nk_zip_last_error,
        nk_zip_reader_open,
        nk_zip_reader_destroy,
        nk_zip_entry_count,
        nk_zip_entry_info_get,
        nk_zip_entry_name,
        nk_zip_entry_open,
        nk_zip_stream_read,
        nk_zip_stream_destroy,
        nk_zip_writer_open,
        nk_zip_writer_start,
        nk_zip_writer_write,
        nk_zip_writer_finish,
        nk_zip_writer_destroy,
        nk_net_abi_version,
        nk_net_error_copy_json,
        nk_net_client_create,
        nk_net_client_state,
        nk_net_client_set_waker,
        nk_net_client_error_copy_json,
        nk_net_client_close,
        nk_net_client_release,
        nk_net_http_start,
        nk_net_http_head_copy_json,
        nk_net_http_read,
        nk_net_http_write,
        nk_net_http_finish_upload,
        nk_net_http_cancel,
        nk_net_http_finished,
        nk_net_http_release,
        nk_net_ws_start,
        nk_net_ws_state,
        nk_net_ws_head_copy_json,
        nk_net_ws_message_info_copy_json,
        nk_net_ws_message_read,
        nk_net_ws_send_start,
        nk_net_ws_send_finished,
        nk_net_ws_close,
        nk_net_ws_abort,
        nk_net_ws_close_info_copy_json,
        nk_net_ws_finished,
        nk_net_ws_release,
        nk_net_socket_open,
        nk_net_socket_head_copy_json,
        nk_net_socket_cancel,
        nk_net_socket_finished,
        nk_net_socket_release,
        nk_net_tcp_accept,
        nk_net_tcp_read,
        nk_net_tcp_write,
        nk_net_socket_write_finished,
        nk_net_tcp_shutdown_output,
        nk_net_udp_send,
        nk_net_udp_message_info_copy_json,
        nk_net_udp_message_read,
        nk_audio_abi_version,
        nk_audio_error_copy_json,
        nk_audio_runtime_create,
        nk_audio_runtime_set_waker,
        nk_audio_runtime_state,
        nk_audio_runtime_now_ns,
        nk_audio_runtime_error_copy_json,
        nk_audio_devices_copy_json,
        nk_audio_devices_refresh,
        nk_audio_runtime_close,
        nk_audio_runtime_release,
        nk_audio_stream_open,
        nk_audio_stream_state,
        nk_audio_stream_head_copy_json,
        nk_audio_stream_stats_copy_json,
        nk_audio_stream_close,
        nk_audio_stream_finished,
        nk_audio_stream_release,
        nk_audio_output_write,
        nk_audio_input_read,
        nk_audio_android_initialize,
        nk_media_abi_version,
        nk_media_error_copy_json,
        nk_media_decoder_open,
        nk_media_decoder_info_json,
        nk_media_decoder_read,
        nk_media_decoder_seek,
        nk_media_decoder_stop,
        nk_media_decoder_destroy,
        nk_media_video_open,
        nk_media_video_info_json,
        nk_media_video_begin,
        nk_media_video_read,
        nk_media_video_seek,
        nk_media_video_stop,
        nk_media_video_destroy,
        nk_media_frame_decoder_open,
        nk_media_frame_decoder_info_json,
        nk_media_frame_decoder_read,
        nk_media_frame_decoder_seek,
        nk_media_frame_decoder_stop,
        nk_media_frame_decoder_destroy,
    )
}

#[cfg(all(test, not(target_arch = "wasm32")))]
mod tests {
    #[test]
    fn new_engines_are_reachable_through_the_combined_runtime() {
        for manifest in [
            include_str!("../../text/native/exports.txt"),
            include_str!("../../ui/native/exports.txt"),
            include_str!("../../webrtc/native/exports.txt"),
            include_str!("../../capture/native/exports.txt"),
            include_str!("../../image/native/exports.txt"),
            include_str!("../../storage/native/exports.txt"),
        ] {
            for name in manifest.lines().filter(|name| !name.is_empty()) {
                assert!(
                    !unsafe { super::nk_runtime_lookup(name.as_ptr(), name.len()) }.is_null(),
                    "Combined runtime omitted {name}",
                );
            }
        }
    }
    use super::*;
    #[test]
    fn engines_remain_reachable_through_the_shared_binary() {
        for name in [
            "nk_renderer_abi_version",
            "nk_text_abi_version",
            "nk_qr_abi_version",
            "nk_zip_abi_version",
            "nk_net_abi_version",
            "nk_audio_abi_version",
            "nk_media_abi_version",
            "nk_ui_a11y_abi_version",
            "nk_webrtc_abi_version",
            "nk_capture_abi_version",
            "nk_image_abi_version",
            "nk_storage_secret_abi_version",
        ] {
            let entry = unsafe { nk_runtime_lookup(name.as_ptr(), name.len()) };
            assert!(!entry.is_null());
            let version: extern "C" fn() -> u32 = unsafe { std::mem::transmute(entry) };
            assert_eq!(version(), 1);
        }
        for name in [
            "nk_renderer_create",
            "nk_renderer_render",
            "nk_text_layout",
            "nk_text_glyph",
            "nk_text_raster",
            "nk_qr_encode",
            "nk_qr_decode",
            "nk_zip_reader_open",
            "nk_zip_stream_read",
            "nk_zip_writer_write",
            "nk_zip_writer_finish",
            "nk_net_error_copy_json",
            "nk_net_client_create",
            "nk_net_client_state",
            "nk_net_client_set_waker",
            "nk_net_client_error_copy_json",
            "nk_net_client_close",
            "nk_net_client_release",
            "nk_net_http_start",
            "nk_net_http_head_copy_json",
            "nk_net_http_read",
            "nk_net_http_write",
            "nk_net_http_finish_upload",
            "nk_net_http_cancel",
            "nk_net_http_finished",
            "nk_net_http_release",
            "nk_net_ws_start",
            "nk_net_ws_state",
            "nk_net_ws_head_copy_json",
            "nk_net_ws_message_info_copy_json",
            "nk_net_ws_message_read",
            "nk_net_ws_send_start",
            "nk_net_ws_send_finished",
            "nk_net_ws_close",
            "nk_net_ws_abort",
            "nk_net_ws_close_info_copy_json",
            "nk_net_ws_finished",
            "nk_net_ws_release",
            "nk_net_socket_open",
            "nk_net_socket_head_copy_json",
            "nk_net_socket_cancel",
            "nk_net_socket_finished",
            "nk_net_socket_release",
            "nk_net_tcp_accept",
            "nk_net_tcp_read",
            "nk_net_tcp_write",
            "nk_net_socket_write_finished",
            "nk_net_tcp_shutdown_output",
            "nk_net_udp_send",
            "nk_net_udp_message_info_copy_json",
            "nk_net_udp_message_read",
        ] {
            assert!(!unsafe { nk_runtime_lookup(name.as_ptr(), name.len()) }.is_null());
        }
        assert!(unsafe { nk_runtime_lookup(b"unknown".as_ptr(), 7) }.is_null());
        assert!(unsafe { nk_runtime_lookup(std::ptr::null(), 3) }.is_null());
        assert!(unsafe { nk_runtime_lookup(b"x".as_ptr(), 129) }.is_null());
    }

    #[test]
    fn audio_entries_retain_the_native_driver_in_the_shared_binary() {
        // The installed C header is the driver boundary, including target-only
        // operations that report Unsupported when called on another host.
        let header = include_str!("../../audio/native/include/nativekit_audio.h");
        let mut count = 0;
        for line in header.lines().filter(|line| {
            line.starts_with("int64_t nk_audio_") || line.starts_with("uint32_t nk_audio_")
        }) {
            let name = line.split_once(' ').unwrap().1.split_once('(').unwrap().0;
            assert!(
                !unsafe { nk_runtime_lookup(name.as_ptr(), name.len()) }.is_null(),
                "Missing {name}"
            );
            count += 1;
        }
        assert_eq!(count, 21);
    }

    #[test]
    fn media_entries_retain_the_decoder_and_patched_source_in_the_shared_binary() {
        let header = include_str!("../../media/native/include/nativekit_media.h");
        let mut count = 0;
        for line in header.lines().filter(|line| {
            line.starts_with("int64_t nk_media_") || line.starts_with("uint32_t nk_media_")
        }) {
            let name = line.split_once(' ').unwrap().1.split_once('(').unwrap().0;
            assert!(
                !unsafe { nk_runtime_lookup(name.as_ptr(), name.len()) }.is_null(),
                "Missing {name}"
            );
            count += 1;
        }
        assert_eq!(count, 21);
        // These are the two large-stream fixes required by Media on 32-bit hosts.
        // The lockfile assertion prevents a registry core from silently replacing them.
        let lock = include_str!("../Cargo.lock");
        let core = lock
            .split("[[package]]")
            .find(|entry| entry.contains("name = \"symphonia-core\""))
            .unwrap();
        assert!(core.contains("version = \"0.6.1\""));
        assert!(!core.contains("source ="));
    }

    #[test]
    fn shared_media_lookup_decodes_seeks_and_quiesces_its_source() {
        use nativekit_media::ffi::{NkMediaRead, NkMediaSource};
        struct Source {
            wave: Vec<u8>,
            reads: usize,
        }
        unsafe extern "C" fn read(
            context: usize,
            position: u64,
            output: *mut u8,
            length: u64,
        ) -> i64 {
            let source = unsafe { &mut *(context as *mut Source) };
            if length > 65536 {
                return -1;
            }
            source.reads += 1;
            let start = (position as usize).min(source.wave.len());
            let count = (length as usize).min(17).min(source.wave.len() - start);
            unsafe {
                std::ptr::copy_nonoverlapping(source.wave.as_ptr().add(start), output, count)
            };
            count as i64
        }
        fn address(name: &str) -> *const c_void {
            let result = unsafe { nk_runtime_lookup(name.as_ptr(), name.len()) };
            assert!(!result.is_null(), "Missing {name}");
            result
        }
        let open: unsafe extern "C" fn(*const NkMediaSource, *const u8, u64, *mut u64) -> i64 =
            unsafe { std::mem::transmute(address("nk_media_decoder_open")) };
        let decode: unsafe extern "C" fn(u64, *mut f32, u64, *mut NkMediaRead) -> i64 =
            unsafe { std::mem::transmute(address("nk_media_decoder_read")) };
        let seek: unsafe extern "C" fn(u64, u64, *mut u64) -> i64 =
            unsafe { std::mem::transmute(address("nk_media_decoder_seek")) };
        let stop: extern "C" fn(u64) -> i64 =
            unsafe { std::mem::transmute(address("nk_media_decoder_stop")) };
        let destroy: extern "C" fn(u64) -> i64 =
            unsafe { std::mem::transmute(address("nk_media_decoder_destroy")) };
        let mut wave = Vec::new();
        wave.extend_from_slice(b"RIFF");
        wave.extend_from_slice(&((36 + 64 * 2) as u32).to_le_bytes());
        wave.extend_from_slice(b"WAVEfmt ");
        wave.extend_from_slice(&16u32.to_le_bytes());
        wave.extend_from_slice(&1u16.to_le_bytes());
        wave.extend_from_slice(&1u16.to_le_bytes());
        wave.extend_from_slice(&48000u32.to_le_bytes());
        wave.extend_from_slice(&96000u32.to_le_bytes());
        wave.extend_from_slice(&2u16.to_le_bytes());
        wave.extend_from_slice(&16u16.to_le_bytes());
        wave.extend_from_slice(b"data");
        wave.extend_from_slice(&128u32.to_le_bytes());
        for frame in 0i16..64 {
            wave.extend_from_slice(&(frame * 257 - 8192).to_le_bytes());
        }
        let mut input = Source { wave, reads: 0 };
        let descriptor = NkMediaSource {
            size: input.wave.len() as u64,
            context: &mut input as *mut Source as usize,
            read_at: Some(read),
        };
        let mut handle = 0;
        assert_eq!(
            unsafe { open(&descriptor, std::ptr::null(), 0, &mut handle) },
            0
        );
        assert_ne!(handle, 0);
        let mut pcm = [0f32; 64];
        let mut info = NkMediaRead::default();
        assert_eq!(
            unsafe { decode(handle, pcm.as_mut_ptr(), 64, &mut info) },
            0
        );
        assert_eq!(info.frames, 64);
        for (frame, sample) in pcm.iter().enumerate() {
            let expected = (frame as f32 * 257.0 - 8192.0) / 32768.0;
            assert!((sample - expected).abs() < 0.000001);
        }
        let mut actual = 0;
        assert_eq!(unsafe { seek(handle, 37, &mut actual) }, 0);
        assert_eq!(actual, 37);
        assert_eq!(
            unsafe { decode(handle, pcm.as_mut_ptr(), 16, &mut info) },
            0
        );
        assert_eq!(info.position_frames, 37);
        assert_eq!(info.frames, 16);
        assert_eq!(stop(handle), 0);
        assert_eq!(
            unsafe { decode(handle, pcm.as_mut_ptr(), 16, &mut info) },
            -1
        );
        assert_eq!(destroy(handle), 0);
        let closed_reads = input.reads;
        assert_eq!(
            unsafe { decode(handle, pcm.as_mut_ptr(), 16, &mut info) },
            -1
        );
        assert_eq!(input.reads, closed_reads);
    }

    #[test]
    fn shared_network_entries_own_and_join_their_worker() {
        use std::time::{Duration, Instant};
        fn address(name: &str) -> *const c_void {
            let result = unsafe { nk_runtime_lookup(name.as_ptr(), name.len()) };
            assert!(!result.is_null(), "Missing network entry: {name}");
            result
        }
        fn operation(name: &str) -> extern "C" fn(u64) -> i64 {
            unsafe { std::mem::transmute(address(name)) }
        }
        fn wait(mut complete: impl FnMut() -> bool) {
            let end = Instant::now() + Duration::from_secs(5);
            while !complete() {
                assert!(
                    Instant::now() < end,
                    "Network worker did not finish in time"
                );
                std::thread::sleep(Duration::from_millis(1));
            }
        }
        let create: unsafe extern "C" fn(*const u8, u64) -> i64 =
            unsafe { std::mem::transmute(address("nk_net_client_create")) };
        let options = br#"{"systemProxy":false}"#;
        let handle = unsafe { create(options.as_ptr(), options.len() as u64) };
        assert!(handle > 0);
        let handle = handle as u64;
        let state = operation("nk_net_client_state");
        wait(|| state(handle) != 0);
        assert_eq!(state(handle), 1);
        let close = operation("nk_net_client_close");
        wait(|| close(handle) == 0);
        assert_eq!(operation("nk_net_client_release")(handle), 0);
    }
}
