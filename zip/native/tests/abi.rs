use nativekit_zip::*;
use std::{
    io::{Cursor, Read},
    slice,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::Duration,
};

#[derive(Default)]
struct Destination {
    bytes: Mutex<Vec<u8>>,
    fail: AtomicBool,
}
unsafe extern "C" fn write(context: usize, bytes: *const u8, size: u64) -> i64 {
    let output = unsafe { &*(context as *const Destination) };
    if output.fail.load(Ordering::Acquire) {
        return -1;
    }
    assert!(size <= 65536);
    let count = size.min(29) as usize;
    output
        .bytes
        .lock()
        .unwrap()
        .extend_from_slice(unsafe { slice::from_raw_parts(bytes, count) });
    count as i64
}
unsafe extern "C" fn flush(_: usize) -> i32 {
    0
}
fn sink(output: &Destination) -> NkZipSink {
    NkZipSink {
        context: output as *const _ as usize,
        write: Some(write),
        flush: Some(flush),
    }
}
struct Source {
    bytes: Vec<u8>,
    gate: AtomicBool,
    entered: AtomicBool,
    release: AtomicBool,
    closed: AtomicBool,
    touched_closed: AtomicBool,
}
impl Source {
    fn new(bytes: Vec<u8>) -> Arc<Self> {
        Arc::new(Self {
            bytes,
            gate: AtomicBool::new(false),
            entered: AtomicBool::new(false),
            release: AtomicBool::new(false),
            closed: AtomicBool::new(false),
            touched_closed: AtomicBool::new(false),
        })
    }
    fn descriptor(&self) -> NkZipSource {
        NkZipSource {
            size: self.bytes.len() as u64,
            context: self as *const _ as usize,
            read_at: Some(read_at),
        }
    }
}
unsafe extern "C" fn read_at(context: usize, offset: u64, out: *mut u8, length: u64) -> i64 {
    let source = unsafe { &*(context as *const Source) };
    if source.closed.load(Ordering::Acquire) {
        source.touched_closed.store(true, Ordering::Release);
        return -1;
    }
    if source.gate.load(Ordering::Acquire) {
        source.entered.store(true, Ordering::Release);
        while !source.release.load(Ordering::Acquire) {
            thread::sleep(Duration::from_millis(1));
        }
    }
    assert!(length <= 65536);
    let offset = offset.min(source.bytes.len() as u64) as usize;
    let count = (length as usize).min(source.bytes.len() - offset);
    unsafe {
        slice::from_raw_parts_mut(out, count)
            .copy_from_slice(&source.bytes[offset..offset + count]);
    }
    count as i64
}
fn fixture() -> Vec<u8> {
    let output = Destination::default();
    let mut writer = 0;
    unsafe {
        assert_eq!(
            nk_zip_writer_open(&sink(&output), &NkZipLimits::default(), &mut writer),
            ZIP_OK
        );
        let name = "folder/данные.txt";
        assert_eq!(
            nk_zip_writer_start(writer, name.as_ptr(), name.len() as u64, 0),
            ZIP_OK
        );
        assert_eq!(nk_zip_writer_write(writer, b"payload".as_ptr(), 7), ZIP_OK);
        assert_eq!(nk_zip_writer_finish(writer), ZIP_OK);
    }
    output.bytes.into_inner().unwrap()
}
#[test]
fn native_callback_abi_round_trips_names_metadata_chunks_and_verified_eof() {
    assert_eq!(std::mem::size_of::<NkZipEntryInfo>(), 40);
    assert_eq!(std::mem::size_of::<NkZipLimits>(), 56);
    let data = fixture();
    let mut independent = zip::ZipArchive::new(Cursor::new(data.clone())).unwrap();
    let mut expected = Vec::new();
    independent
        .by_index(0)
        .unwrap()
        .read_to_end(&mut expected)
        .unwrap();
    assert_eq!(expected, b"payload");
    let source = Source::new(data);
    let mut reader = 0;
    unsafe {
        assert_eq!(
            nk_zip_reader_open(&source.descriptor(), &NkZipLimits::default(), &mut reader),
            ZIP_OK
        );
        let mut count = 0;
        assert_eq!(nk_zip_entry_count(reader, &mut count), ZIP_OK);
        assert_eq!(count, 1);
        let mut info = NkZipEntryInfo::default();
        assert_eq!(nk_zip_entry_info_get(reader, 0, &mut info), ZIP_OK);
        assert_eq!(info.size, 7);
        assert_eq!(info.flags, 8);
        let mut name = vec![0; info.name_bytes as usize];
        assert_eq!(
            nk_zip_entry_name(reader, 0, 0, name.as_mut_ptr(), name.len() as u64),
            ZIP_OK
        );
        assert_eq!(String::from_utf8(name).unwrap(), "folder/данные.txt");
        let mut stream = 0;
        assert_eq!(nk_zip_entry_open(reader, 0, &mut stream), ZIP_OK);
        let (mut read, mut verified) = (0, 0);
        let mut block = [0; 31];
        assert_eq!(
            nk_zip_stream_read(
                stream,
                block.as_mut_ptr(),
                block.len() as u64,
                &mut read,
                &mut verified
            ),
            ZIP_OK
        );
        assert_eq!(&block[..read as usize], b"payload");
        assert_eq!(verified, 0);
        assert_eq!(
            nk_zip_stream_read(
                stream,
                block.as_mut_ptr(),
                block.len() as u64,
                &mut read,
                &mut verified
            ),
            ZIP_OK
        );
        assert_eq!(read, 0);
        assert_eq!(verified, 1);
        assert_eq!(nk_zip_reader_destroy(reader), ZIP_OK);
        assert_eq!(nk_zip_reader_destroy(reader), ZIP_OK);
        assert_eq!(nk_zip_stream_destroy(stream), ZIP_OK);
        assert_eq!(nk_zip_entry_count(reader, &mut count), ZIP_CLOSED);
    }
}
#[test]
fn reader_destroy_waits_for_an_active_callback_and_invalidates_every_child() {
    let source = Source::new(fixture());
    let mut reader = 0;
    let mut stream = 0;
    unsafe {
        assert_eq!(
            nk_zip_reader_open(&source.descriptor(), &NkZipLimits::default(), &mut reader),
            ZIP_OK
        );
        assert_eq!(nk_zip_entry_open(reader, 0, &mut stream), ZIP_OK);
    }
    source.gate.store(true, Ordering::Release);
    let reading = thread::spawn(move || unsafe {
        let mut bytes = [0; 32];
        let (mut count, mut verified) = (0, 0);
        nk_zip_stream_read(stream, bytes.as_mut_ptr(), 32, &mut count, &mut verified)
    });
    while !source.entered.load(Ordering::Acquire) {
        thread::sleep(Duration::from_millis(1));
    }
    let done = Arc::new(AtomicBool::new(false));
    let completed = Arc::clone(&done);
    let closing = thread::spawn(move || {
        let result = nk_zip_reader_destroy(reader);
        completed.store(true, Ordering::Release);
        result
    });
    thread::sleep(Duration::from_millis(20));
    assert!(!done.load(Ordering::Acquire));
    source.release.store(true, Ordering::Release);
    assert_eq!(reading.join().unwrap(), ZIP_OK);
    assert_eq!(closing.join().unwrap(), ZIP_OK);
    source.closed.store(true, Ordering::Release);
    let mut bytes = [0; 32];
    let (mut count, mut verified) = (0, 0);
    assert_eq!(
        unsafe { nk_zip_stream_read(stream, bytes.as_mut_ptr(), 32, &mut count, &mut verified) },
        ZIP_CLOSED
    );
    assert!(!source.touched_closed.load(Ordering::Acquire));
}
#[test]
fn invalid_buffers_and_handles_are_rejected_without_calling_foreign_code() {
    let mut value = 99;
    unsafe {
        assert_eq!(
            nk_zip_reader_open(
                &NkZipSource {
                    size: 0,
                    context: 0,
                    read_at: None
                },
                &NkZipLimits::default(),
                &mut value
            ),
            ZIP_INVALID_ARGUMENT
        );
        assert_eq!(value, 0);
        assert_eq!(
            nk_zip_reader_open(std::ptr::null(), std::ptr::null(), &mut value),
            ZIP_INVALID_ARGUMENT
        );
        assert_eq!(
            nk_zip_entry_count(0, std::ptr::null_mut()),
            ZIP_INVALID_ARGUMENT
        );
        assert_eq!(
            nk_zip_writer_open(
                &NkZipSink {
                    context: 0,
                    write: None,
                    flush: None
                },
                &NkZipLimits::default(),
                &mut value
            ),
            ZIP_INVALID_ARGUMENT
        );
        assert_eq!(
            nk_zip_writer_write(0, std::ptr::null(), 65537),
            ZIP_INVALID_ARGUMENT
        );
    }
}
#[test]
fn sink_failure_is_terminal_and_destroy_does_not_finalize_a_partial_archive() {
    let output = Destination::default();
    let mut writer = 0;
    unsafe {
        assert_eq!(
            nk_zip_writer_open(&sink(&output), &NkZipLimits::default(), &mut writer),
            ZIP_OK
        );
        assert_eq!(nk_zip_writer_start(writer, b"a".as_ptr(), 1, 0), ZIP_OK);
        output.fail.store(true, Ordering::Release);
        assert_eq!(nk_zip_writer_write(writer, b"test".as_ptr(), 4), ZIP_IO);
        let count = output.bytes.lock().unwrap().len();
        output.fail.store(false, Ordering::Release);
        assert_eq!(nk_zip_writer_write(writer, b"retry".as_ptr(), 5), ZIP_IO);
        assert_eq!(nk_zip_writer_destroy(writer), ZIP_OK);
        assert_eq!(output.bytes.lock().unwrap().len(), count);
        assert_eq!(nk_zip_writer_destroy(writer), ZIP_OK);
    }
}
