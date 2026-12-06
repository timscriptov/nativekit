use nativekit_zip::{Archive, Limits, ReadAt, portable_name};
use std::{
    io::{self, Cursor, Read, Write},
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
};
use zip::{CompressionMethod, ZipWriter, write::SimpleFileOptions};

struct BytesAt {
    bytes: Vec<u8>,
    prefix: u64,
    read: AtomicU64,
    fragment: usize,
}
impl BytesAt {
    fn new(bytes: Vec<u8>, prefix: u64, fragment: usize) -> Arc<Self> {
        Arc::new(Self {
            bytes,
            prefix,
            read: AtomicU64::new(0),
            fragment,
        })
    }
}
impl ReadAt for BytesAt {
    fn len(&self) -> io::Result<u64> {
        Ok(self.prefix + self.bytes.len() as u64)
    }
    fn read_at(&self, offset: u64, output: &mut [u8]) -> io::Result<usize> {
        let length = self.len()?;
        if offset >= length {
            return Ok(0);
        }
        let count = output
            .len()
            .min(self.fragment)
            .min((length - offset).min(usize::MAX as u64) as usize);
        output[..count].fill(0);
        let first = offset.max(self.prefix);
        let end = (offset + count as u64).min(length);
        if first < end {
            output[(first - offset) as usize..(end - offset) as usize].copy_from_slice(
                &self.bytes[(first - self.prefix) as usize..(end - self.prefix) as usize],
            );
        }
        self.read.fetch_add(count as u64, Ordering::Relaxed);
        Ok(count)
    }
}
fn fixture(method: CompressionMethod, data: &[u8]) -> Vec<u8> {
    let mut archive = ZipWriter::new(Cursor::new(Vec::new()));
    archive
        .start_file(
            "folder/данные.bin",
            SimpleFileOptions::default()
                .compression_method(method)
                .large_file(true),
        )
        .unwrap();
    archive.write_all(data).unwrap();
    archive.finish().unwrap().into_inner()
}

#[test]
fn stored_and_deflated_zip64_headers_stream_with_partial_reads_and_crc() {
    let input: Vec<u8> = (0..190_000).map(|i| (i * 17 + i / 31) as u8).collect();
    for method in [CompressionMethod::Stored, CompressionMethod::Deflated] {
        let archive = Archive::open(
            BytesAt::new(fixture(method, &input), 0, 113),
            Limits::default(),
        )
        .unwrap();
        let entry = &archive.entries().unwrap()[0];
        assert_eq!(entry.name, "folder/данные.bin");
        assert_eq!(entry.safe_name.as_deref(), Some("folder/данные.bin"));
        let mut reader = archive.open_entry(0).unwrap();
        let mut output = Vec::new();
        let mut chunk = [0; 257];
        assert!(!reader.verified());
        loop {
            let read = reader.read(&mut chunk).unwrap();
            if read == 0 {
                break;
            }
            output.extend_from_slice(&chunk[..read]);
        }
        assert_eq!(output, input);
        assert!(reader.verified());
        assert_eq!(reader.bytes_read(), input.len() as u64);
    }
}
#[test]
fn offsets_beyond_four_gib_do_not_require_reading_or_materializing_the_prefix() {
    let input = b"payload beyond a four GiB prefix";
    let source = BytesAt::new(
        fixture(CompressionMethod::Stored, input),
        4 * 1024 * 1024 * 1024 + 17,
        usize::MAX,
    );
    let archive = Archive::open(Arc::clone(&source), Limits::default()).unwrap();
    let mut reader = archive.open_entry(0).unwrap();
    let mut output = Vec::new();
    reader.read_to_end(&mut output).unwrap();
    assert_eq!(output, input);
    assert!(reader.verified());
    assert!(source.read.load(Ordering::Relaxed) < 256 * 1024);
}
#[test]
fn corrupt_payload_is_never_reported_as_verified_and_failure_is_terminal() {
    let input = b"a uniquely identifiable stored payload";
    let mut data = fixture(CompressionMethod::Stored, input);
    let offset = data.windows(input.len()).position(|v| v == input).unwrap();
    data[offset] ^= 0x80;
    let archive = Archive::open(BytesAt::new(data, 0, 31), Limits::default()).unwrap();
    let mut reader = archive.open_entry(0).unwrap();
    let mut output = Vec::new();
    assert!(reader.read_to_end(&mut output).is_err());
    assert!(!reader.verified());
    assert!(reader.read(&mut [0]).is_err());
}
#[test]
fn limits_apply_before_body_decoding_and_closing_invalidates_live_readers() {
    let data = fixture(CompressionMethod::Deflated, &[0; 4000]);
    for limits in [
        Limits {
            entries: 0,
            ..Limits::default()
        },
        Limits {
            entry_bytes: 3999,
            ..Limits::default()
        },
        Limits {
            total_bytes: 3999,
            ..Limits::default()
        },
        Limits {
            metadata_read_bytes: 1,
            ..Limits::default()
        },
        Limits {
            retained_names_bytes: 1,
            ..Limits::default()
        },
    ] {
        assert!(Archive::open(BytesAt::new(data.clone(), 0, usize::MAX), limits).is_err());
    }
    let archive = Archive::open(BytesAt::new(data, 0, usize::MAX), Limits::default()).unwrap();
    let mut reader = archive.open_entry(0).unwrap();
    archive.close();
    archive.close();
    assert!(archive.entries().is_err());
    assert!(reader.read(&mut [0]).is_err());
    assert!(!reader.verified());
}
#[test]
fn portable_paths_reject_traversal_absolute_paths_device_names_and_ads() {
    for path in [
        "../secret",
        "a/../secret",
        "/etc/passwd",
        "C:\\data",
        "\\\\server\\file",
        "data:secret",
        "NUL.txt",
        "com1",
        "COM¹.txt",
        "name. ",
        "a\0b",
    ] {
        assert!(portable_name(path).is_none(), "{path:?}");
    }
    assert_eq!(
        portable_name("./folder\\file.txt/").as_deref(),
        Some("folder/file.txt")
    );
}
