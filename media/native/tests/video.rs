#![cfg(feature = "system-tests")]
use nativekit_media::{Cancellation, ErrorKind, ReadAt, VideoDemuxer, VideoOptions};
use serde_json::Value;
use std::{
    fs,
    io::{self, Read, Seek, SeekFrom},
    path::{Path, PathBuf},
};
struct Input(fs::File, u64);
impl ReadAt for Input {
    fn size(&self) -> u64 {
        self.1
    }
    fn read_at(&mut self, position: u64, output: &mut [u8]) -> io::Result<usize> {
        self.0.seek(SeekFrom::Start(position))?;
        let count = output.len().min(97);
        self.0.read(&mut output[..count])
    }
}
fn fixtures() -> PathBuf {
    std::env::var_os("NATIVEKIT_VIDEO_FIXTURES")
        .expect("Run fixtures-video.mjs first")
        .into()
}
fn open(
    path: &Path,
    options: VideoOptions,
    cancel: Cancellation,
) -> nativekit_media::Result<VideoDemuxer> {
    let file = fs::File::open(path).unwrap();
    let size = file.metadata().unwrap().len();
    VideoDemuxer::open(Box::new(Input(file, size)), options, cancel)
}
#[test]
fn supplied_video_source_preserves_configuration_packets_and_seek_points() {
    let root = fixtures();
    let mut total = 0;
    let mut seeks = 0;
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
        let reference: Value =
            serde_json::from_slice(&fs::read(root.join(format!("{name}.json"))).unwrap()).unwrap();
        let tb = reference["streams"][0]["time_base"]
            .as_str()
            .unwrap()
            .split('/')
            .map(|n| n.parse::<i128>().unwrap())
            .collect::<Vec<_>>();
        let nanos = |ticks: i64| (i128::from(ticks) * tb[0] * 1_000_000_000 / tb[1]) as i64;
        let mut decoder = open(
            &root.join(name),
            VideoOptions::default(),
            Cancellation::default(),
        )
        .unwrap();
        assert_eq!((decoder.info().width, decoder.info().height), (160, 96));
        let mut count = 0;
        decoder.begin_operation().unwrap();
        while let Some(packet) = decoder.next_packet().unwrap() {
            let expected = &reference["packets"][count];
            assert_eq!(
                packet.pts_nanos,
                nanos(expected["pts"].as_i64().unwrap()),
                "{name}"
            );
            assert_eq!(packet.key, expected["key"].as_bool().unwrap(), "{name}");
            assert_eq!(
                packet
                    .data
                    .iter()
                    .map(|b| format!("{b:02x}"))
                    .collect::<String>(),
                expected["hex"].as_str().unwrap(),
                "{name}"
            );
            count += 1;
        }
        assert_eq!(count, 30);
        total += count;
        let first = decoder.info().first_timestamp_nanos;
        for offset in [0, 400_000_000, 160_000_000, 980_000_000] {
            let at = decoder.seek(first + offset).unwrap();
            let packet = decoder.next_packet().unwrap().unwrap();
            assert!(packet.key);
            assert_eq!(packet.pts_nanos, at);
            assert!(at <= first + offset);
            seeks += 1;
        }
        let key = decoder.seek(first + 4_000_000_000).unwrap();
        let packet = decoder.next_packet().unwrap().unwrap();
        assert!(packet.key);
        assert_eq!(packet.pts_nanos, key);
    }
    println!("MEDIA_VIDEO_SOURCE_DONE files=12 packets={total} seeks={seeks}");
}
#[test]
fn video_limits_cancellation_and_failed_operations_are_explicit() {
    let file = fixtures().join("bframes.mp4");
    for options in [
        VideoOptions {
            maximum_width: 159,
            ..VideoOptions::default()
        },
        VideoOptions {
            maximum_packet_bytes: 1,
            ..VideoOptions::default()
        },
    ] {
        assert_eq!(
            open(&file, options, Cancellation::default())
                .err()
                .unwrap()
                .kind,
            ErrorKind::Limit
        );
    }
    let cancel = Cancellation::default();
    let mut decoder = open(&file, VideoOptions::default(), cancel.clone()).unwrap();
    cancel.cancel();
    assert_eq!(
        decoder.next_packet().unwrap_err().kind,
        ErrorKind::Cancelled
    );
    let mut decoder = open(
        &file,
        VideoOptions {
            maximum_packets: 1,
            ..VideoOptions::default()
        },
        Cancellation::default(),
    )
    .unwrap();
    decoder.begin_operation().unwrap();
    decoder.next_packet().unwrap();
    decoder.next_packet().unwrap();
    assert_eq!(decoder.next_packet().unwrap_err().kind, ErrorKind::Limit);
    assert_eq!(decoder.seek(0).unwrap_err().kind, ErrorKind::Limit);
    println!("MEDIA_VIDEO_SOURCE_LIMITS_DONE");
}

#[test]
fn video_abi_validates_ranges_without_consuming_and_releases_handles() {
    use nativekit_media::ffi::*;
    unsafe extern "C" fn read(context: usize, position: u64, output: *mut u8, length: u64) -> i64 {
        let bytes = unsafe { &*(context as *const Vec<u8>) };
        let start = position as usize;
        if start >= bytes.len() {
            return 0;
        }
        let count = (length as usize).min(bytes.len() - start).min(97);
        unsafe {
            std::ptr::copy_nonoverlapping(bytes.as_ptr().add(start), output, count);
        }
        count as i64
    }
    let bytes = fs::read(fixtures().join("bframes.mp4")).unwrap();
    let source = NkMediaSource {
        size: bytes.len() as u64,
        context: &bytes as *const Vec<u8> as usize,
        read_at: Some(read),
    };
    unsafe {
        let mut handle = 0;
        assert_eq!(
            nk_media_video_open(&source, std::ptr::null(), 0, &mut handle),
            0
        );
        assert!(handle > 0);
        let size = nk_media_video_info_json(handle, std::ptr::null_mut(), 0);
        assert!(size > 0 && size < 8192);
        let mut packet = NkMediaVideoPacket::default();
        let mut output = vec![0; 4 * 1024 * 1024];
        assert_eq!(
            nk_media_video_read(handle, output.as_mut_ptr(), 1, &mut packet),
            -1
        );
        assert_eq!(nk_media_video_begin(handle), 0);
        assert_eq!(
            nk_media_video_read(
                handle,
                output.as_mut_ptr(),
                output.len() as u64,
                &mut packet
            ),
            0
        );
        assert!(packet.bytes > 0);
        assert_eq!(packet.key, 1);
        assert_eq!(packet.pts_nanos, 80_000_000);
        assert_eq!(nk_media_video_stop(handle), 0);
        assert_eq!(
            nk_media_video_read(
                handle,
                output.as_mut_ptr(),
                output.len() as u64,
                &mut packet
            ),
            -1
        );
        assert_eq!(nk_media_video_destroy(handle), 0);
        assert_eq!(nk_media_video_destroy(handle), -1);
    }
}
