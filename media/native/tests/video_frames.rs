#![cfg(all(feature = "system-tests", target_os = "linux"))]
use nativekit_media::{
    Cancellation, ErrorKind, HardwarePreference, ReadAt, VideoFrameDecoder, VideoFrameOptions,
};
use std::{
    collections::BTreeMap,
    io,
    path::PathBuf,
    sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    },
    thread::ThreadId,
};
struct Input {
    bytes: Vec<u8>,
    thread: ThreadId,
    reads: Arc<AtomicUsize>,
}
impl ReadAt for Input {
    fn size(&self) -> u64 {
        self.bytes.len() as u64
    }
    fn read_at(&mut self, position: u64, out: &mut [u8]) -> io::Result<usize> {
        assert_eq!(
            self.thread,
            std::thread::current().id(),
            "codec must not read application sources on a GStreamer thread"
        );
        assert!(out.len() <= 65536);
        self.reads.fetch_add(1, Ordering::Relaxed);
        let at = (position as usize).min(self.bytes.len());
        let n = out.len().min(97).min(self.bytes.len() - at);
        out[..n].copy_from_slice(&self.bytes[at..at + n]);
        Ok(n)
    }
}
fn root() -> PathBuf {
    std::env::var_os("NATIVEKIT_VIDEO_FIXTURES")
        .expect("NATIVEKIT_VIDEO_FIXTURES is required")
        .into()
}
fn input(name: &str) -> Box<dyn ReadAt> {
    Box::new(Input {
        bytes: std::fs::read(root().join(name)).unwrap(),
        thread: std::thread::current().id(),
        reads: Arc::default(),
    })
}
fn options() -> VideoFrameOptions {
    let mut o = VideoFrameOptions::default();
    o.demux.maximum_width = 160;
    o.demux.maximum_height = 96;
    o.demux.maximum_packet_bytes = 65536;
    o.hardware_preference = HardwarePreference::PreferSoftware;
    o
}
#[test]
fn native_frames_timestamps_and_seeks_match_the_container_oracle() {
    verify_frames(HardwarePreference::PreferSoftware);
    verify_frames(HardwarePreference::Automatic);
    verify_frames(HardwarePreference::PreferHardware);
}
fn verify_frames(preference: HardwarePreference) {
    for name in [
        "bframes.mp4",
        "fractional.mp4",
        "signed-offsets.mp4",
        "fragments.mp4",
        "signed-fragments.mp4",
        "delayed-fragments.mp4",
        "av.mp4",
        "av-fragments.mp4",
        "av-reordered-defaults.mp4",
        "vp8.webm",
        "vp9.webm",
        "bframes.mkv",
    ] {
        let reference: serde_json::Value =
            serde_json::from_slice(&std::fs::read(root().join(format!("{name}.json"))).unwrap())
                .unwrap();
        let base = reference["streams"][0]["time_base"]
            .as_str()
            .unwrap()
            .split('/')
            .map(|s| s.parse::<i128>().unwrap())
            .collect::<Vec<_>>();
        let mut timestamps = reference["packets"]
            .as_array()
            .unwrap()
            .iter()
            .map(|p| p["pts"].as_i64().unwrap() as i128 * base[0] * 1_000_000_000 / base[1])
            .map(|n| n as i64)
            .collect::<Vec<_>>();
        timestamps.sort();
        let mut configuration = options();
        configuration.hardware_preference = preference;
        let mut d =
            VideoFrameDecoder::open(input(name), configuration, Cancellation::default()).unwrap();
        assert_eq!(d.info().backend, "GStreamer");
        let mut frames = BTreeMap::new();
        let mut count = 0;
        while let Some(frame) = d.read().unwrap() {
            assert_eq!(
                frame.timestamp_nanos, timestamps[count],
                "{name} frame {count}"
            );
            assert_eq!(frame.rgba.len(), 160 * 96 * 4);
            assert!(frame.rgba.iter().step_by(4).any(|&v| v > 100));
            assert!(frame.rgba.chunks_exact(4).all(|p| p[3] == 255));
            frames.insert(frame.timestamp_nanos, frame.rgba);
            count += 1;
        }
        assert_eq!(count, 30, "{name}");
        for offset in [
            0,
            400_000_000,
            160_000_000,
            980_000_000.min(timestamps[29] - timestamps[0] - 20_000_000),
        ] {
            let target = timestamps[0] + offset;
            let wanted = *timestamps.iter().find(|&&n| n >= target).unwrap();
            assert_eq!(d.seek(target).unwrap(), wanted, "{name} seek");
            let frame = d.read().unwrap().unwrap();
            assert_eq!(frame.timestamp_nanos, wanted);
            assert_eq!(frame.rgba, frames[&wanted], "{name} seek pixels");
        }
        let end = timestamps[29] + 1_000_000_000;
        assert_eq!(d.seek(end).unwrap(), end);
        assert!(d.read().unwrap().is_none());
        println!(
            "MEDIA_VIDEO_NATIVE_DONE file={name} frames={count} seeks=4 preference={preference:?}"
        );
    }
}
#[test]
fn cancellation_limits_and_invalid_seek_do_not_consume_frames() {
    let cancel = Cancellation::default();
    let mut d = VideoFrameDecoder::open(input("bframes.mp4"), options(), cancel.clone()).unwrap();
    assert_eq!(d.seek(-1).unwrap_err().kind, ErrorKind::InvalidInput);
    assert!(d.read().unwrap().is_some());
    cancel.cancel();
    assert_eq!(d.read().unwrap_err().kind, ErrorKind::Cancelled);
    let mut limited = options();
    limited.demux.maximum_width = 159;
    assert_eq!(
        VideoFrameDecoder::open(input("bframes.mp4"), limited, Cancellation::default())
            .err()
            .unwrap()
            .kind,
        ErrorKind::Limit
    );
}
#[test]
fn color_metadata_matches_tagged_bitstream_without_system_parsers() {
    use nativekit_media::{VideoColorInfo, VideoDemuxer, VideoOptions};
    for name in ["gray.mp4", "portrait.mp4"] {
        let decoder = VideoDemuxer::open(
            input(name),
            VideoOptions::default(),
            Cancellation::default(),
        )
        .unwrap();
        assert_eq!(
            decoder.info().color,
            Some(VideoColorInfo {
                full_range: false,
                primaries: Some(1),
                transfer: Some(1),
                matrix: Some(1)
            })
        );
    }
}

#[test]
fn frame_abi_rejects_short_output_without_consuming_and_quiesces_on_destroy() {
    use nativekit_media::ffi::*;
    use std::ptr;
    struct Context {
        bytes: Vec<u8>,
        reads: usize,
    }
    unsafe extern "C" fn read_at(
        context: usize,
        position: u64,
        output: *mut u8,
        length: u64,
    ) -> i64 {
        let context = unsafe { &mut *(context as *mut Context) };
        if length > 65536 {
            return -1;
        }
        let at = (position as usize).min(context.bytes.len());
        let n = (length as usize).min(97).min(context.bytes.len() - at);
        context.reads += 1;
        unsafe {
            ptr::copy_nonoverlapping(context.bytes.as_ptr().add(at), output, n);
        }
        n as i64
    }
    let mut context = Context {
        bytes: std::fs::read(root().join("bframes.mp4")).unwrap(),
        reads: 0,
    };
    let source = NkMediaSource {
        size: context.bytes.len() as u64,
        context: &mut context as *mut Context as usize,
        read_at: Some(read_at),
    };
    let config=serde_json::to_vec(&serde_json::json!({"demux":{"maximum_width":160,"maximum_height":96,"maximum_packet_bytes":65536},"maximum_buffered_frames":2})).unwrap();
    let mut id = 0;
    assert_eq!(
        unsafe {
            nk_media_frame_decoder_open(&source, config.as_ptr(), config.len() as u64, &mut id)
        },
        0
    );
    let mut rgba = vec![42u8; 160 * 96 * 4 + 16];
    let mut frame = NkMediaVideoFrameRead::default();
    let n = unsafe { nk_media_frame_decoder_info_json(id, ptr::null_mut(), 0) };
    assert!(n > 0);
    let mut info = vec![0u8; n as usize];
    assert_eq!(
        unsafe { nk_media_frame_decoder_info_json(id, info.as_mut_ptr(), n as u64) },
        n
    );
    assert_eq!(
        serde_json::from_slice::<serde_json::Value>(&info).unwrap()["backend"],
        "GStreamer"
    );
    assert_eq!(size_of::<NkMediaVideoFrameRead>(), 32);
    assert_eq!(
        unsafe { nk_media_frame_decoder_read(id, rgba.as_mut_ptr().add(8), 1, &mut frame) },
        -1
    );
    assert_eq!(
        unsafe {
            nk_media_frame_decoder_read(
                id,
                rgba.as_mut_ptr().add(8),
                (rgba.len() - 16) as u64,
                &mut frame,
            )
        },
        0
    );
    assert_eq!(frame.bytes, 160 * 96 * 4);
    assert_eq!(frame.timestamp_nanos, 80_000_000);
    assert!(
        rgba[..8]
            .iter()
            .chain(&rgba[rgba.len() - 8..])
            .all(|&b| b == 42)
    );
    let mut actual = 0;
    assert_eq!(
        unsafe { nk_media_frame_decoder_seek(id, 400_000_000, &mut actual) },
        0
    );
    assert_eq!(actual, 400_000_000);
    assert_eq!(nk_media_frame_decoder_stop(id), 0);
    assert_eq!(
        unsafe {
            nk_media_frame_decoder_read(id, rgba.as_mut_ptr(), (rgba.len() - 16) as u64, &mut frame)
        },
        -1
    );
    assert_eq!(nk_media_frame_decoder_destroy(id), 0);
    let calls = context.reads;
    assert_eq!(
        unsafe {
            nk_media_frame_decoder_read(id, rgba.as_mut_ptr(), (rgba.len() - 16) as u64, &mut frame)
        },
        -1
    );
    assert_eq!(context.reads, calls);
}
