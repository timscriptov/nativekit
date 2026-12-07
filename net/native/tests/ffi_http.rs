use nativekit_net::ffi::*;
use std::{
    io::{BufRead, BufReader, Write},
    net::TcpListener,
    ptr, thread,
    time::{Duration, Instant},
};

fn wait(mut predicate: impl FnMut() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(8);
    while !predicate() {
        assert!(Instant::now() < deadline);
        thread::sleep(Duration::from_millis(2));
    }
}
fn metadata(mut copy: impl FnMut(*mut u8, u64) -> i64) -> serde_json::Value {
    let length = copy(ptr::null_mut(), 0);
    assert!((1..=64 * 1024).contains(&length));
    let mut bytes = vec![0; length as usize];
    assert_eq!(copy(bytes.as_mut_ptr(), bytes.len() as u64), length);
    serde_json::from_slice(&bytes).unwrap()
}
fn error() -> serde_json::Value {
    metadata(|p, n| unsafe { nk_net_error_copy_json(p, n) })
}
fn client() -> u64 {
    let json = br#"{"systemProxy":false,"maximumCalls":1}"#;
    let handle = unsafe { nk_net_client_create(json.as_ptr(), json.len() as u64) };
    assert!(handle > 0);
    wait(|| nk_net_client_state(handle as u64) != 0);
    assert_eq!(nk_net_client_state(handle as u64), 1);
    handle as u64
}
fn start(client: u64, url: &str) -> u64 {
    let request = serde_json::to_vec(&serde_json::json!({"url":url,"method":"GET"})).unwrap();
    let call = unsafe { nk_net_http_start(client, request.as_ptr(), request.len() as u64) };
    assert!(call > 0, "{:?}", error());
    call as u64
}

#[test]
fn byte_abi_streams_http_and_releases_capacity_immediately() {
    assert_eq!(nk_net_abi_version(), 1);
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}/", listener.local_addr().unwrap());
    let server = thread::spawn(move || {
        for expected in ["first", "second"] {
            let (stream, _) = listener.accept().unwrap();
            stream
                .set_read_timeout(Some(Duration::from_secs(4)))
                .unwrap();
            let mut reader = BufReader::new(stream);
            loop {
                let mut row = String::new();
                assert!(reader.read_line(&mut row).unwrap() > 0);
                if row == "\r\n" {
                    break;
                }
            }
            write!(
                reader.get_mut(),
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                expected.len(),
                expected
            )
            .unwrap();
        }
    });
    let client = client();
    let mut previous = 0;
    for expected in [b"first".as_slice(), b"second".as_slice()] {
        let call = start(client, &url);
        assert!(call > previous);
        previous = call;
        wait(|| unsafe { nk_net_http_head_copy_json(call, ptr::null_mut(), 0) } != 0);
        let head = metadata(|p, n| unsafe { nk_net_http_head_copy_json(call, p, n) });
        assert_eq!(head["status"], 200);
        let mut bytes = vec![];
        let mut buffer = [0; 3];
        wait(|| {
            let count = unsafe { nk_net_http_read(call, buffer.as_mut_ptr(), buffer.len() as u64) };
            match count {
                0 => true,
                -1 => false,
                n if n > 0 => {
                    bytes.extend_from_slice(&buffer[..n as usize]);
                    false
                }
                _ => panic!("{:?}", error()),
            }
        });
        assert_eq!(bytes, expected);
        wait(|| nk_net_http_finished(call) == 1);
        assert_eq!(nk_net_http_release(call), 0);
        assert_eq!(nk_net_http_release(call), 0);
        assert_eq!(nk_net_http_finished(call), -2);
        assert_eq!(error()["kind"], "closed");
    }
    wait(|| nk_net_client_close(client) == 0);
    assert_eq!(nk_net_client_release(client), 0);
    assert_eq!(nk_net_client_release(client), 0);
    server.join().unwrap();
}

#[test]
fn native_errors_survive_size_query_and_short_output_buffers() {
    assert_eq!(unsafe { nk_net_client_create(ptr::null(), 1) }, -2);
    let length = unsafe { nk_net_error_copy_json(ptr::null_mut(), 0) };
    assert!(length > 1);
    let mut short = [0xAA];
    assert_eq!(
        unsafe { nk_net_error_copy_json(short.as_mut_ptr(), 1) },
        length
    );
    assert_eq!(short, [0xAA]);
    assert_eq!(error()["kind"], "invalidRequest");
    assert_eq!(unsafe { nk_net_client_create(b"x".as_ptr(), u64::MAX) }, -2);
    assert_eq!(error()["kind"], "limit");
    let client = client();
    assert_eq!(unsafe { nk_net_http_start(client, b"{".as_ptr(), 1) }, -2);
    assert_eq!(error()["kind"], "invalidRequest");
    wait(|| nk_net_client_close(client) == 0);
    assert_eq!(nk_net_client_release(client), 0);
}

#[test]
fn parent_release_waits_for_child_handles_and_cancellation_finishes() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}/", listener.local_addr().unwrap());
    let server = thread::spawn(move || {
        let (stream, _) = listener.accept().unwrap();
        stream
            .set_read_timeout(Some(Duration::from_secs(4)))
            .unwrap();
        let mut reader = BufReader::new(stream);
        loop {
            let mut row = String::new();
            assert!(reader.read_line(&mut row).unwrap() > 0);
            if row == "\r\n" {
                break;
            }
        }
        reader
            .get_mut()
            .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\n")
            .unwrap();
        use std::io::Read;
        let result = reader.get_mut().read(&mut [0; 1]);
        assert!(
            matches!(result, Ok(0))
                || matches!(result, Err(ref e) if e.kind() == std::io::ErrorKind::ConnectionReset)
        );
    });
    let client = client();
    let call = start(client, &url);
    wait(|| unsafe { nk_net_http_head_copy_json(call, ptr::null_mut(), 0) } > 0);
    assert_eq!(nk_net_client_release(client), -1);
    assert_eq!(nk_net_http_cancel(call), 0);
    wait(|| nk_net_http_finished(call) == 1);
    assert_eq!(unsafe { nk_net_http_read(call, [0].as_mut_ptr(), 1) }, -2);
    assert_eq!(error()["kind"], "cancelled");
    assert_eq!(nk_net_http_release(call), 0);
    wait(|| nk_net_client_release(client) == 0);
    assert_eq!(nk_net_client_state(client), -2);
    server.join().unwrap();
}

#[test]
fn wake_callback_reports_progress_and_stops_before_client_close_returns() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    unsafe extern "C" fn wake(data: *mut std::ffi::c_void) {
        unsafe { &*data.cast::<AtomicUsize>() }.fetch_add(1, Ordering::SeqCst);
    }
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}/", listener.local_addr().unwrap());
    let server = thread::spawn(move || {
        let (stream, _) = listener.accept().unwrap();
        stream
            .set_read_timeout(Some(Duration::from_secs(4)))
            .unwrap();
        let mut reader = BufReader::new(stream);
        loop {
            let mut row = String::new();
            assert!(reader.read_line(&mut row).unwrap() > 0);
            if row == "\r\n" {
                break;
            }
        }
        reader
            .get_mut()
            .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
            .unwrap();
    });
    let client = client();
    let wakes = Box::new(AtomicUsize::new(0));
    assert_eq!(
        unsafe {
            nk_net_client_set_waker(
                client,
                Some(wake),
                (&*wakes as *const AtomicUsize).cast_mut().cast(),
            )
        },
        0
    );
    let call = start(client, &url);
    wait(|| nk_net_http_finished(call) == 1);
    wait(|| wakes.load(Ordering::SeqCst) >= 3);
    assert_eq!(nk_net_http_release(call), 0);
    wait(|| nk_net_client_close(client) == 0);
    assert_eq!(nk_net_client_release(client), 0);
    let final_count = wakes.load(Ordering::SeqCst);
    thread::sleep(Duration::from_millis(5));
    assert_eq!(wakes.load(Ordering::SeqCst), final_count);
    server.join().unwrap();
}
