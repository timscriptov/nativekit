#![cfg(feature = "system-tests")]
use nativekit_media::{AudioDecoder, Cancellation, DecodeOptions, ReadAt};
use std::{
    fs::File,
    io::{self, Read, Seek, SeekFrom},
    path::Path,
};

struct FileSource(File, u64);
impl ReadAt for FileSource {
    fn size(&self) -> u64 {
        self.1
    }
    fn read_at(&mut self, position: u64, destination: &mut [u8]) -> io::Result<usize> {
        self.0.seek(SeekFrom::Start(position))?;
        self.0.read(destination)
    }
}
fn open(path: &Path) -> AudioDecoder {
    let file = File::open(path).unwrap();
    let size = file.metadata().unwrap().len();
    AudioDecoder::open(
        Box::new(FileSource(file, size)),
        DecodeOptions::default(),
        Cancellation::default(),
    )
    .unwrap()
}
#[test]
fn formats_decode_and_seek_within_declared_timestamp_precision() {
    let root = std::env::var_os("NATIVEKIT_MEDIA_FIXTURES")
        .expect("Set NATIVEKIT_MEDIA_FIXTURES to the generated fixture directory");
    let root = Path::new(&root);
    for name in [
        "base.wav",
        "flac.flac",
        "mp3.mp3",
        "aac.m4a",
        "alac.m4a",
        "vorbis.ogg",
        "aiff.aiff",
        "caf.caf",
        "webm.webm",
        "mp2.mp2",
    ] {
        let mut decoder = open(&root.join(name));
        let info = decoder.info().clone();
        assert_eq!(info.sample_rate, 48000, "{name}");
        assert_eq!(info.channels, 1, "{name}");
        let mut pcm = Vec::new();
        let mut buffer = vec![0.0; 257];
        let mut previous_end = info.first_frame;
        loop {
            let read = decoder.read(&mut buffer).unwrap_or_else(|e| {
                panic!(
                    "{name} decode failed: {e:?}, info={info:?}, decoded={}",
                    pcm.len()
                )
            });
            if read.end {
                break;
            }
            assert_eq!(
                read.position_frames, previous_end,
                "{name} timestamp continuity"
            );
            previous_end += read.frames as u64;
            pcm.extend_from_slice(&buffer[..read.frames]);
        }
        assert!(
            (18000..22000).contains(&pcm.len()),
            "{name}: {} frames {info:?}",
            pcm.len()
        );
        assert!(
            pcm.iter().any(|x| x.abs() > 0.01),
            "{name} must not decode to silence"
        );
        for index in [0, 17, 5000, 15007, pcm.len() - 1] {
            let target = info.first_frame + index as u64;
            let actual = decoder
                .seek(target)
                .unwrap_or_else(|e| panic!("{name} seek {target}: {e:?}"));
            assert_eq!(actual, target, "{name}");
            let read = decoder.read(&mut buffer).unwrap();
            assert_eq!(read.position_frames, target, "{name}");
            assert!(read.frames > 0, "{name}");
            let radius = if info.position_accuracy_frames == 1 {
                0
            } else {
                info.position_accuracy_frames as usize
            };
            let difference = (index.saturating_sub(radius)..=(index + radius).min(pcm.len() - 1))
                .map(|start| {
                    buffer[..read.frames.min(pcm.len() - start)]
                        .iter()
                        .zip(&pcm[start..])
                        .map(|(a, b)| (a - b).abs())
                        .fold(0.0f32, f32::max)
                })
                .fold(f32::INFINITY, f32::min);
            // AAC perceptual-noise substitution is stochastic across a nonzero seek. Its
            // sample timeline must be exact; synthesized noise need not be bit-identical.
            let tolerance = if info.codec == "aac" { 0.002 } else { 0.00002 };
            assert!(
                difference < tolerance,
                "{name} seek {target}: max difference {difference}"
            );
        }
        println!(
            "NATIVEKIT_MEDIA_FORMAT_DONE file={name} frames={} rate={} channels={} seeks=5 accuracyFrames={}",
            pcm.len(),
            info.sample_rate,
            info.channels,
            info.position_accuracy_frames
        );
    }
}
