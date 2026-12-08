use nativekit_media::{AudioDecoder, Cancellation, DecodeOptions, ErrorKind, ReadAt};
use std::{
    io,
    sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    },
};

fn wave(frames: usize, channels: u16) -> Vec<u8> {
    let bytes = frames * channels as usize * 2;
    let mut wav = Vec::new();
    wav.extend(b"RIFF");
    wav.extend(((bytes + 36) as u32).to_le_bytes());
    wav.extend(b"WAVEfmt ");
    wav.extend(16u32.to_le_bytes());
    wav.extend(1u16.to_le_bytes());
    wav.extend(channels.to_le_bytes());
    wav.extend(48000u32.to_le_bytes());
    wav.extend((48000 * channels as u32 * 2).to_le_bytes());
    wav.extend((channels * 2).to_le_bytes());
    wav.extend(16u16.to_le_bytes());
    wav.extend(b"data");
    wav.extend((bytes as u32).to_le_bytes());
    for frame in 0..frames {
        for channel in 0..channels {
            wav.extend(sample(frame, channel).to_le_bytes());
        }
    }
    wav
}
fn sample(frame: usize, channel: u16) -> i16 {
    ((frame as i32 * 71 + channel as i32 * 999) % 60001 - 30000) as i16
}
struct Bytes {
    bytes: Vec<u8>,
    chunk: usize,
    reads: Arc<AtomicUsize>,
    virtual_size: Option<u64>,
}
impl ReadAt for Bytes {
    fn size(&self) -> u64 {
        self.virtual_size.unwrap_or(self.bytes.len() as u64)
    }
    fn read_at(&mut self, position: u64, destination: &mut [u8]) -> io::Result<usize> {
        assert!(destination.len() <= 65536);
        self.reads.fetch_add(1, Ordering::Relaxed);
        let n = destination
            .len()
            .min(self.chunk)
            .min((self.size() - position) as usize);
        destination[..n].fill(0);
        if position < self.bytes.len() as u64 {
            let count = n.min(self.bytes.len() - position as usize);
            destination[..count]
                .copy_from_slice(&self.bytes[position as usize..position as usize + count]);
        }
        Ok(n)
    }
}
fn source(bytes: Vec<u8>, chunk: usize) -> Box<dyn ReadAt> {
    Box::new(Bytes {
        bytes,
        chunk,
        reads: Arc::default(),
        virtual_size: None,
    })
}
fn decoder(bytes: Vec<u8>, chunk: usize) -> AudioDecoder {
    AudioDecoder::open(
        source(bytes, chunk),
        DecodeOptions::default(),
        Cancellation::default(),
    )
    .unwrap()
}

#[test]
fn streaming_pcm_matches_all_channels_with_small_reads() {
    let mut decoder = decoder(wave(8193, 2), 7);
    assert_eq!(decoder.info().sample_rate, 48000);
    assert_eq!(decoder.info().channels, 2);
    assert_eq!(decoder.info().total_frames, Some(8193));
    let mut count = 0;
    loop {
        let mut buffer = vec![99.0; 202];
        let read = decoder.read(&mut buffer).unwrap();
        assert_eq!(read.position_frames, count as u64);
        assert_eq!(read.position_nanos, count as u64 * 1_000_000_000 / 48000);
        if read.end {
            assert_eq!(read.frames, 0);
            break;
        }
        for frame in 0..read.frames {
            for channel in 0..2 {
                assert_eq!(
                    buffer[frame * 2 + channel],
                    sample(count + frame, channel as u16) as f32 / 32768.0
                );
            }
        }
        assert!(buffer[read.frames * 2..].iter().all(|v| *v == 99.0));
        count += read.frames;
    }
    assert_eq!(count, 8193);
    assert!(decoder.read(&mut [0.0; 20]).unwrap().end);
}
#[test]
fn exact_seek_discards_packet_prefix_and_resets_eof() {
    let mut decoder = decoder(wave(8193, 2), 13);
    for frame in [4097, 17, 0, 8192, 8193, 9000, 1400] {
        let actual = decoder.seek(frame).unwrap();
        assert_eq!(actual, frame.min(8193));
        let mut samples = [11.0; 22];
        let read = decoder.read(&mut samples).unwrap();
        assert_eq!(read.position_frames, actual);
        if actual == 8193 {
            assert!(read.end);
        } else {
            assert!(!read.end);
            assert!(read.frames > 0);
            assert_eq!(samples[0], sample(actual as usize, 0) as f32 / 32768.0);
            assert_eq!(samples[1], sample(actual as usize, 1) as f32 / 32768.0);
        }
    }
}
#[test]
fn invalid_output_range_does_not_consume_or_poison_pcm() {
    let mut decoder = decoder(wave(500, 2), 500);
    assert_eq!(
        decoder.read(&mut [0.0; 3]).unwrap_err().kind,
        ErrorKind::InvalidInput
    );
    assert_eq!(decoder.read(&mut []).unwrap().frames, 0);
    let mut samples = [0.0; 2];
    assert_eq!(decoder.read(&mut samples).unwrap().position_frames, 0);
    assert_eq!(samples[0], sample(0, 0) as f32 / 32768.0);
}
#[test]
fn io_and_cancel_errors_are_explicit_and_sticky() {
    struct Fails;
    impl ReadAt for Fails {
        fn size(&self) -> u64 {
            100000
        }
        fn read_at(&mut self, _: u64, _: &mut [u8]) -> io::Result<usize> {
            Err(io::Error::other("broken media"))
        }
    }
    assert_eq!(
        AudioDecoder::open(
            Box::new(Fails),
            DecodeOptions::default(),
            Cancellation::default()
        )
        .err()
        .unwrap()
        .kind,
        ErrorKind::Io
    );
    let cancelled = Cancellation::default();
    cancelled.cancel();
    assert_eq!(
        AudioDecoder::open(
            source(wave(500, 1), 65536),
            DecodeOptions::default(),
            cancelled
        )
        .err()
        .unwrap()
        .kind,
        ErrorKind::Cancelled
    );
    let mut decoder = decoder(wave(40000, 1), 65536);
    decoder.cancellation().cancel();
    assert_eq!(
        decoder.read(&mut [0.0; 40]).unwrap_err().kind,
        ErrorKind::Cancelled
    );
    assert_eq!(decoder.seek(0).unwrap_err().kind, ErrorKind::Cancelled);
}
#[test]
fn limits_reject_before_large_sdk_allocations() {
    for options in [
        DecodeOptions {
            maximum_source_bytes: 10,
            ..Default::default()
        },
        DecodeOptions {
            maximum_io_bytes: 10,
            ..Default::default()
        },
        DecodeOptions {
            maximum_channels: 1,
            ..Default::default()
        },
    ] {
        assert_eq!(
            AudioDecoder::open(
                source(wave(500, 2), 65536),
                options,
                Cancellation::default()
            )
            .err()
            .unwrap()
            .kind,
            ErrorKind::Limit
        );
    }
    let options = DecodeOptions {
        maximum_channels: 9,
        ..Default::default()
    };
    assert_eq!(
        AudioDecoder::open(
            source(wave(500, 2), 65536),
            options,
            Cancellation::default()
        )
        .err()
        .unwrap()
        .kind,
        ErrorKind::InvalidInput
    );
    let options = DecodeOptions {
        track_id: Some(999),
        ..Default::default()
    };
    assert_eq!(
        AudioDecoder::open(
            source(wave(500, 2), 65536),
            options,
            Cancellation::default()
        )
        .err()
        .unwrap()
        .kind,
        ErrorKind::Unsupported
    );
}
#[test]
fn multi_gigabyte_source_is_not_materialized() {
    let reads = Arc::new(AtomicUsize::new(0));
    let source = Bytes {
        bytes: wave(2000, 1),
        chunk: 65536,
        reads: reads.clone(),
        virtual_size: Some(5 * 1024 * 1024 * 1024),
    };
    let mut decoder = AudioDecoder::open(
        Box::new(source),
        DecodeOptions::default(),
        Cancellation::default(),
    )
    .unwrap();
    decoder.seek(1999).unwrap();
    let mut samples = [0.0; 10];
    assert_eq!(decoder.read(&mut samples).unwrap().frames, 1);
    assert!(reads.load(Ordering::Relaxed) < 20);
}
#[test]
fn damaged_or_unrecognized_input_is_not_silently_skipped() {
    assert!(
        AudioDecoder::open(
            source(vec![0x54; 3000], 65536),
            DecodeOptions::default(),
            Cancellation::default()
        )
        .is_err()
    );
    let mut wav = wave(1000, 2);
    wav.truncate(50);
    let result = AudioDecoder::open(
        source(wav, 65536),
        DecodeOptions::default(),
        Cancellation::default(),
    );
    if let Ok(mut decoder) = result {
        let mut failed = false;
        for _ in 0..10 {
            match decoder.read(&mut [0.0; 400]) {
                Err(error) => {
                    assert_eq!(error.kind, ErrorKind::Decode);
                    failed = true;
                    break;
                }
                Ok(read) => assert!(!read.end, "Truncated audio must not report successful EOF"),
            }
        }
        assert!(failed);
    }
}
