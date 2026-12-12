#![cfg(all(
    feature = "system-tests",
    any(target_os = "android", target_vendor = "apple", target_os = "windows")
))]
//! Run on the target OS with the independent fixture corpus, never an emulator stub.
use nativekit_media::{
    Cancellation, ErrorKind, HardwarePreference, ReadAt, VideoFrameDecoder, VideoFrameOptions,
};
use std::{
    fs::File,
    io::{self, Read, Seek, SeekFrom},
    path::PathBuf,
    thread::ThreadId,
};
struct Input {
    file: File,
    size: u64,
    caller: ThreadId,
}
impl ReadAt for Input {
    fn size(&self) -> u64 {
        self.size
    }
    fn read_at(&mut self, position: u64, out: &mut [u8]) -> io::Result<usize> {
        assert_eq!(self.caller, std::thread::current().id());
        self.file.seek(SeekFrom::Start(position))?;
        let n = out.len().min(97);
        self.file.read(&mut out[..n])
    }
}
fn root() -> PathBuf {
    std::env::var_os("NATIVEKIT_VIDEO_FIXTURES")
        .expect("NATIVEKIT_VIDEO_FIXTURES is required")
        .into()
}
fn input(name: &str) -> Box<dyn ReadAt> {
    let file = File::open(root().join(name)).unwrap();
    let size = file.metadata().unwrap().len();
    Box::new(Input {
        file,
        size,
        caller: std::thread::current().id(),
    })
}
fn timestamp(value: i64) -> i64 {
    #[cfg(target_os = "android")]
    {
        return value.div_euclid(1000) * 1000;
    }
    #[cfg(target_os = "windows")]
    {
        return value / 100 * 100;
    }
    #[cfg(target_vendor = "apple")]
    {
        value
    }
}
#[test]
fn actual_native_decoder_preserves_frames_timestamps_seek_and_cancel() {
    for preference in [
        HardwarePreference::Automatic,
        HardwarePreference::PreferSoftware,
    ] {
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
            "bframes.mkv",
            "vp8.webm",
            "vp9.webm",
        ] {
            let mut options = VideoFrameOptions::default();
            options.demux.maximum_width = 160;
            options.demux.maximum_height = 96;
            options.demux.maximum_packet_bytes = 65536;
            options.hardware_preference = preference;
            let cancel = Cancellation::default();
            let opened = VideoFrameDecoder::open(input(name), options, cancel.clone());
            let mut decoder = match opened {
                Ok(d) => d,
                Err(e) if name.starts_with("vp") && e.kind == ErrorKind::Unsupported => {
                    println!(
                        "MEDIA_NATIVE_CODEC_UNAVAILABLE file={name} preference={preference:?}"
                    );
                    continue;
                }
                Err(e) => panic!("{name} {preference:?}: {e}"),
            };
            assert!(matches!(
                decoder.info().backend,
                "MediaCodec" | "VideoToolbox" | "MediaFoundation"
            ));
            let oracle: serde_json::Value = serde_json::from_slice(
                &std::fs::read(root().join(format!("{name}.json"))).unwrap(),
            )
            .unwrap();
            let ratio: Vec<i64> = oracle["streams"][0]["time_base"]
                .as_str()
                .unwrap()
                .split('/')
                .map(|s| s.parse().unwrap())
                .collect();
            let mut times: Vec<i64> = oracle["packets"]
                .as_array()
                .unwrap()
                .iter()
                .map(|p| {
                    timestamp(p["pts"].as_i64().unwrap() * ratio[0] * 1_000_000_000 / ratio[1])
                })
                .collect();
            times.sort();
            let mut frames = Vec::new();
            while let Some(frame) = decoder.read().unwrap() {
                assert_eq!(
                    frame.timestamp_nanos,
                    times[frames.len()],
                    "{name} timeline"
                );
                assert_eq!(frame.rgba.len(), 160 * 96 * 4);
                assert!(frame.rgba.chunks_exact(4).all(|p| p[3] == 255));
                frames.push(frame.rgba);
            }
            assert_eq!(frames.len(), 30);
            for index in [0, 5, 12, 25] {
                let target = times[index].max(0);
                let expected = times.iter().position(|v| *v >= target).unwrap();
                assert_eq!(decoder.seek(target).unwrap(), times[expected]);
                let frame = decoder.read().unwrap().unwrap();
                assert_eq!(frame.timestamp_nanos, times[expected]);
                assert_eq!(frame.rgba, frames[expected], "{name} seek pixels");
            }
            cancel.cancel();
            assert_eq!(decoder.read().unwrap_err().kind, ErrorKind::Cancelled);
            println!(
                "MEDIA_NATIVE_PLATFORM_DONE file={name} preference={preference:?} frames=30 seeks=4"
            );
        }
    }
}
#[test]
fn native_default_portrait_and_srgb_gray() {
    for (name, width, height) in [("portrait.mp4", 1080, 1920), ("gray.mp4", 32, 32)] {
        let mut decoder = VideoFrameDecoder::open(
            input(name),
            VideoFrameOptions::default(),
            Cancellation::default(),
        )
        .unwrap();
        assert_eq!(
            (decoder.info().video.width, decoder.info().video.height),
            (width, height)
        );
        let mut count = 0;
        while let Some(frame) = decoder.read().unwrap() {
            for p in frame.rgba.chunks_exact(4) {
                if name == "gray.mp4" {
                    assert!(
                        p[..3].iter().all(|v| (138..=142).contains(v)),
                        "BT.709 gray must use the sRGB transfer curve"
                    );
                } else {
                    assert!(
                        p[0] >= 250 && p[1] <= 4 && p[2] <= 4,
                        "Expected opaque red RGBA"
                    );
                }
                assert_eq!(p[3], 255);
            }
            count += 1;
        }
        assert_eq!(count, 5);
    }
}

#[cfg(target_vendor = "apple")]
#[test]
#[ignore = "requires a physical Apple host with an H.264 hardware decoder"]
fn videotoolbox_reports_actual_h264_hardware_decode() {
    let mut options = VideoFrameOptions::default();
    options.hardware_preference = HardwarePreference::PreferHardware;
    let mut decoder =
        VideoFrameDecoder::open(input("bframes.mp4"), options, Cancellation::default()).unwrap();
    let frame = decoder.read().unwrap().expect("H.264 fixture must decode");
    let info = decoder.info();
    assert_eq!(info.backend, "VideoToolbox");
    assert_eq!(info.video.codec, "h264");
    assert_eq!(frame.rgba.len(), 160 * 96 * 4);
    assert_eq!(
        info.hardware_accelerated,
        Some(true),
        "VideoToolbox must confirm hardware acceleration; a hardware preference alone is not proof"
    );
    println!(
        "MEDIA_HARDWARE_VERIFIED backend={} codec={} size={}x{}",
        info.backend, info.video.codec, info.video.width, info.video.height
    );
}
