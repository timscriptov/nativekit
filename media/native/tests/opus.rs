#![cfg(feature = "system-tests")]
use nativekit_media::{AudioDecoder, Cancellation, DecodeOptions, ReadAt};
use std::{
    fs,
    io::{self, Read, Seek, SeekFrom},
    path::Path,
};

struct FileSource(fs::File, u64);
impl ReadAt for FileSource {
    fn size(&self) -> u64 {
        self.1
    }
    fn read_at(&mut self, position: u64, output: &mut [u8]) -> io::Result<usize> {
        self.0.seek(SeekFrom::Start(position))?;
        // Exercise container/header boundaries rather than one large in-memory copy.
        let length = output.len().min(97);
        self.0.read(&mut output[..length])
    }
}
fn open(path: &Path) -> nativekit_media::Result<AudioDecoder> {
    let file = fs::File::open(path).unwrap();
    let size = file.metadata().unwrap().len();
    AudioDecoder::open(
        Box::new(FileSource(file, size)),
        DecodeOptions::default(),
        Cancellation::default(),
    )
}
#[test]
fn opus_containers_match_reference_pcm_and_seek() {
    let root = std::env::var_os("NATIVEKIT_OPUS_FIXTURES")
        .expect("Set NATIVEKIT_OPUS_FIXTURES to the generated reference corpus");
    let root = Path::new(&root);
    let mut failures = Vec::new();
    for (name, channels) in [
        ("chrome-opus-transient.webm", 1),
        ("celt.opus", 2),
        ("celt.webm", 2),
        ("live.webm", 2),
        ("laced-xiph.webm", 2),
        ("laced-fixed.webm", 2),
        ("laced-ebml.webm", 2),
        ("celt.mp4", 2),
        ("silk.opus", 1),
        ("hybrid.opus", 1),
        ("surround.opus", 6),
        ("gain.opus", 2),
        ("gain.mp4", 2),
        ("channels-3.opus", 3),
        ("channels-4.opus", 4),
        ("channels-5.opus", 5),
        ("channels-7.opus", 7),
        ("channels-8.opus", 8),
    ] {
        let run = || -> Result<(), String> {
            let mut decoder = open(&root.join(name)).map_err(|e| format!("open: {e:?}"))?;
            let info = decoder.info().clone();
            if info.codec != "opus" || info.sample_rate != 48000 || info.channels != channels {
                return Err(format!("metadata {info:?}"));
            }
            let reference = fs::read(root.join(format!("{name}.f32"))).unwrap();
            let reference: Vec<f32> = reference
                .chunks_exact(4)
                .map(|p| f32::from_le_bytes(p.try_into().unwrap()))
                .collect();
            let mut pcm = Vec::new();
            let mut buffer = vec![0.0; channels * 257];
            let mut position = info.first_frame;
            loop {
                let read = decoder
                    .read(&mut buffer)
                    .map_err(|e| format!("read: {e:?}, metadata={info:?}"))?;
                if read.position_frames != position {
                    return Err(format!(
                        "timeline {} != {position} {info:?}",
                        read.position_frames
                    ));
                }
                position += read.frames as u64;
                pcm.extend_from_slice(&buffer[..read.frames * channels]);
                if read.end {
                    break;
                }
            }
            if pcm.len() != reference.len() {
                return Err(format!(
                    "length {} != {} {info:?}",
                    pcm.len(),
                    reference.len()
                ));
            }
            let error = pcm
                .iter()
                .zip(&reference)
                .map(|(a, b)| (a - b).abs())
                .fold(0.0f32, f32::max);
            if !error.is_finite() || error > 0.0001 {
                return Err(format!("reference maxdiff {error} {info:?}"));
            }
            let frames = pcm.len() / channels;
            for frame in [0, 17, 10001, frames - 1] {
                let target = info.first_frame + frame as u64;
                let actual = decoder
                    .seek(target)
                    .map_err(|e| format!("seek {target}: {e:?}"))?;
                if actual != target {
                    return Err(format!("seek {target} -> {actual}"));
                }
                let read = decoder
                    .read(&mut buffer)
                    .map_err(|e| format!("read afterseek {target}: {e:?}"))?;
                let count = read.frames * channels;
                let difference = buffer[..count]
                    .iter()
                    .zip(&pcm[frame * channels..])
                    .map(|(a, b)| (a - b).abs())
                    .fold(0.0f32, f32::max);
                if read.position_frames != target || difference > 0.0001 {
                    return Err(format!("seek {target} PCM diff {difference}"));
                }
            }
            println!(
                "MEDIA_OPUS_REFERENCE_DONE file={name} frames={frames} channels={channels} maxdiff={error}"
            );
            Ok(())
        };
        if let Err(error) = run() {
            println!("MEDIA_OPUS_FAILURE {name}: {error}");
            failures.push(format!("{name}: {error}"));
        }
    }
    assert!(failures.is_empty(), "{}", failures.join("\n"));
}

#[test]
fn webm_opus_gap_preserves_timestamps_without_inserting_decoded_pcm() {
    let root = std::env::var_os("NATIVEKIT_OPUS_FIXTURES").unwrap();
    let root = Path::new(&root);
    let mut baseline = open(&root.join("chrome-opus-transient.webm")).unwrap();
    let mut gapped = open(&root.join("chrome-opus-gap.webm")).unwrap();
    let mut dry = [0.0; 257];
    let mut wet = [0.0; 257];
    let mut position = 0;
    loop {
        let a = baseline.read(&mut dry).unwrap();
        let b = gapped.read(&mut wet).unwrap();
        assert_eq!(a.frames, b.frames);
        assert_eq!(a.end, b.end);
        assert_eq!(a.position_frames, position);
        assert_eq!(
            b.position_frames,
            position + if position >= 2880 { 480 } else { 0 }
        );
        assert_eq!(dry[..a.frames], wet[..b.frames]);
        position += a.frames as u64;
        if a.end {
            break;
        }
    }
    assert_eq!(position, 43_200);
    for (target, actual, payload) in [
        (2879, 2879, 2879),
        (2880, 3360, 2880),
        (3359, 3360, 2880),
        (3360, 3360, 2880),
        (3377, 3377, 2897),
    ] {
        assert_eq!(baseline.seek(payload).unwrap(), payload);
        assert_eq!(gapped.seek(target).unwrap(), actual);
        let a = baseline.read(&mut dry).unwrap();
        let b = gapped.read(&mut wet).unwrap();
        assert_eq!((b.position_frames, b.frames), (actual, a.frames));
        assert_eq!(dry[..a.frames], wet[..b.frames]);
    }
}
