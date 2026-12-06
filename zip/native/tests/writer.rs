use nativekit_zip::{Compression, Limits, Writer};
use std::{
    io::{self, Cursor, Read, Write},
    sync::{Arc, Mutex},
};
use zip::ZipArchive;

#[derive(Clone, Default)]
struct Output(Arc<Mutex<Vec<u8>>>);
impl Write for Output {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        let count = data.len().min(71);
        self.0.lock().unwrap().extend_from_slice(&data[..count]);
        Ok(count)
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}
#[test]
fn forward_only_zip64_output_round_trips_with_an_independent_reader() {
    let payload: Vec<u8> = (0..190_000).map(|i| (i * 13 + i / 113) as u8).collect();
    let mut writer = Writer::new(Vec::new(), Limits::default());
    writer.add_directory("данные").unwrap();
    writer
        .start_file("данные/file.bin", Compression::Deflated)
        .unwrap();
    writer.write_all(&payload).unwrap();
    writer.start_file("empty.txt", Compression::Stored).unwrap();
    assert_eq!(writer.bytes_written(), payload.len() as u64);
    let data = writer.finish().unwrap();
    let mut reader = ZipArchive::new(Cursor::new(data)).unwrap();
    assert_eq!(reader.len(), 3);
    assert!(reader.by_index(0).unwrap().is_dir());
    let mut output = Vec::new();
    reader
        .by_index(1)
        .unwrap()
        .read_to_end(&mut output)
        .unwrap();
    assert_eq!(output, payload);
    assert_eq!(reader.by_index(2).unwrap().size(), 0);
}
#[test]
fn partial_destination_writes_and_stored_data_are_supported() {
    let output = Output::default();
    let mut writer = Writer::new(output.clone(), Limits::default());
    writer.start_file("a.bin", Compression::Stored).unwrap();
    writer.write_all(&[17; 5000]).unwrap();
    writer.finish().unwrap();
    let mut reader = ZipArchive::new(Cursor::new(output.0.lock().unwrap().clone())).unwrap();
    let mut body = Vec::new();
    reader.by_index(0).unwrap().read_to_end(&mut body).unwrap();
    assert_eq!(body, vec![17; 5000]);
}
#[test]
fn dropping_or_aborting_never_finalizes_output() {
    for abort in [false, true] {
        let output = Output::default();
        let mut writer = Writer::new(output.clone(), Limits::default());
        writer.start_file("a.txt", Compression::Stored).unwrap();
        writer.write_all(b"partial").unwrap();
        let before = output.0.lock().unwrap().clone();
        if abort {
            writer.abort();
            writer.abort();
        }
        drop(writer);
        assert_eq!(*output.0.lock().unwrap(), before);
        assert!(ZipArchive::new(Cursor::new(before)).is_err());
    }
}
#[test]
fn output_and_content_limits_are_terminal_but_invalid_names_are_retryable() {
    let mut writer = Writer::new(
        Vec::new(),
        Limits {
            entry_bytes: 2,
            ..Limits::default()
        },
    );
    assert!(writer.start_file("../a", Compression::Stored).is_err());
    writer.start_file("a", Compression::Stored).unwrap();
    assert!(writer.start_file("./a", Compression::Stored).is_err());
    writer.write_all(b"ok").unwrap();
    assert!(writer.write_all(b"!").is_err());
    assert!(writer.finish().is_err());
    let output = Output::default();
    let mut writer = Writer::new(
        output.clone(),
        Limits {
            archive_bytes: 32,
            ..Limits::default()
        },
    );
    assert!(writer.start_file("file.txt", Compression::Stored).is_err());
    let written = output.0.lock().unwrap().len();
    assert!(writer.start_file("b", Compression::Stored).is_err());
    drop(writer);
    assert_eq!(output.0.lock().unwrap().len(), written);
}
