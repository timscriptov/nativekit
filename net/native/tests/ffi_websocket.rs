use nativekit_net::ffi::*;
use std::{
    io::{Read, Write},
    net::{TcpListener, TcpStream},
    ptr,
    sync::atomic::{AtomicUsize, Ordering},
    thread,
    time::{Duration, Instant},
};
use tokio_tungstenite::tungstenite::{self, Message};

fn wait(mut predicate: impl FnMut() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(8);
    while !predicate() {
        assert!(Instant::now() < deadline, "ABI operation stalled");
        thread::sleep(Duration::from_millis(1));
    }
}
fn json(mut copy: impl FnMut(*mut u8, u64) -> i64) -> serde_json::Value {
    let length = copy(ptr::null_mut(), 0);
    assert!((1..=64 * 1024).contains(&length));
    let mut bytes = vec![0; length as usize];
    assert_eq!(copy(bytes.as_mut_ptr(), bytes.len() as u64), length);
    serde_json::from_slice(&bytes).unwrap()
}
fn error() -> serde_json::Value {
    json(|p, n| unsafe { nk_net_error_copy_json(p, n) })
}
fn client() -> u64 {
    let config = br#"{"systemProxy":false,"maximumCalls":1}"#;
    let id = unsafe { nk_net_client_create(config.as_ptr(), config.len() as u64) };
    assert!(id > 0);
    wait(|| nk_net_client_state(id as u64) != 0);
    assert_eq!(nk_net_client_state(id as u64), 1);
    id as u64
}
fn server(handle: impl FnOnce(TcpStream) + Send + 'static) -> (String, thread::JoinHandle<()>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("ws://{}/", listener.local_addr().unwrap());
    let worker = thread::spawn(move || {
        let (stream, _) = listener.accept().unwrap();
        stream
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        stream
            .set_write_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        handle(stream);
    });
    (url, worker)
}
fn start(client: u64, url: &str) -> u64 {
    let request = serde_json::to_vec(&serde_json::json!({"url":url})).unwrap();
    let socket = unsafe { nk_net_ws_start(client, request.as_ptr(), request.len() as u64) };
    assert!(socket > 0, "{:?}", error());
    socket as u64
}
fn ready(socket: u64) {
    wait(|| unsafe { nk_net_ws_head_copy_json(socket, ptr::null_mut(), 0) } != 0);
    assert!(
        unsafe { nk_net_ws_head_copy_json(socket, ptr::null_mut(), 0) } > 0,
        "{:?}",
        error()
    );
}
fn finish(client: u64, socket: u64) {
    assert_eq!(nk_net_ws_abort(socket), 0);
    wait(|| nk_net_ws_finished(socket) == 1);
    assert_eq!(nk_net_ws_release(socket), 0);
    assert_eq!(nk_net_ws_release(socket), 0);
    wait(|| nk_net_client_close(client) == 0);
    assert_eq!(nk_net_client_release(client), 0);
}
fn peer_close(socket: &mut tungstenite::WebSocket<TcpStream>) {
    assert!(matches!(socket.read().unwrap(), Message::Close(_)));
    assert!(matches!(
        socket.flush(),
        Ok(()) | Err(tungstenite::Error::ConnectionClosed)
    ));
}

#[test]
fn atomic_messages_and_empty_frames_cross_the_byte_abi() {
    let (url, worker) = server(|stream| {
        let mut socket = tungstenite::accept(stream).unwrap();
        for _ in 0..4 {
            let frame = socket.read().unwrap();
            socket.send(frame).unwrap();
        }
        peer_close(&mut socket);
    });
    let client = client();
    let socket = start(client, &url);
    ready(socket);
    assert_eq!(nk_net_ws_state(socket), 1);
    for (kind, bytes) in [
        (1, "Привет 🌸".as_bytes()),
        (2, &[0, 255, 17][..]),
        (1, &[][..]),
        (2, &[][..]),
    ] {
        wait(|| unsafe { nk_net_ws_send_start(socket, kind, bytes.as_ptr(), bytes.len() as u64) } == 0);
        wait(|| nk_net_ws_send_finished(socket) == 1);
        wait(|| unsafe { nk_net_ws_message_info_copy_json(socket, ptr::null_mut(), 0) } != 0);
        let info = json(|p, n| unsafe { nk_net_ws_message_info_copy_json(socket, p, n) });
        assert_eq!(info["kind"], kind);
        assert_eq!(info["length"], bytes.len());
        if !bytes.is_empty() {
            let mut short = [0xAA];
            assert_eq!(
                unsafe { nk_net_ws_message_read(socket, short.as_mut_ptr(), 1) },
                -2
            );
            assert_eq!(error()["kind"], "limit");
            assert_eq!(short, [0xAA]);
            assert_eq!(
                json(|p, n| unsafe { nk_net_ws_message_info_copy_json(socket, p, n) }),
                info
            );
        }
        let mut copied = vec![0; bytes.len()];
        assert_eq!(
            unsafe { nk_net_ws_message_read(socket, copied.as_mut_ptr(), copied.len() as u64) },
            bytes.len() as i64
        );
        assert_eq!(copied, bytes);
        assert_eq!(
            unsafe { nk_net_ws_message_read(socket, ptr::null_mut(), 0) },
            -1
        );
    }
    let reason = "done";
    assert_eq!(
        unsafe { nk_net_ws_close(socket, 1000, reason.as_ptr(), reason.len() as u64) },
        0
    );
    wait(|| nk_net_ws_finished(socket) == 1);
    let close = json(|p, n| unsafe { nk_net_ws_close_info_copy_json(socket, p, n) });
    assert_eq!(close["code"], 1000);
    assert_eq!(close["reason"], "done");
    assert_eq!(close["wasClean"], true);
    finish(client, socket);
    worker.join().unwrap();
}

#[test]
fn invalid_buffers_utf8_and_close_codes_do_not_damage_the_socket() {
    let (url, worker) = server(|stream| {
        let mut socket = tungstenite::accept(stream).unwrap();
        peer_close(&mut socket);
    });
    let client = client();
    let socket = start(client, &url);
    ready(socket);
    assert_eq!(
        unsafe { nk_net_ws_send_start(socket, 1, ptr::null(), 1) },
        -2
    );
    assert_eq!(error()["kind"], "invalidRequest");
    assert_eq!(
        unsafe { nk_net_ws_send_start(socket, 9, ptr::null(), 0) },
        -2
    );
    assert_eq!(
        unsafe { nk_net_ws_send_start(socket, 1, [0xFF].as_ptr(), 1) },
        -2
    );
    assert_eq!(
        unsafe { nk_net_ws_send_start(socket, 2, ptr::null(), u64::MAX) },
        -2
    );
    assert_eq!(error()["kind"], "limit");
    assert_eq!(
        unsafe { nk_net_ws_message_read(socket, ptr::null_mut(), 1) },
        -2
    );
    for code in [999, 1005, 1006, 2000, 5000, u32::MAX] {
        assert_eq!(unsafe { nk_net_ws_close(socket, code, ptr::null(), 0) }, -2);
        assert_eq!(error()["kind"], "invalidRequest");
    }
    assert_eq!(
        unsafe { nk_net_ws_close(socket, 1000, [0xFF].as_ptr(), 1) },
        -2
    );
    assert_eq!(
        unsafe { nk_net_ws_close(socket, 1000, ptr::null(), 124) },
        -2
    );
    assert_eq!(nk_net_ws_state(socket), 1);
    assert_eq!(unsafe { nk_net_ws_close(socket, 1000, ptr::null(), 0) }, 0);
    wait(|| nk_net_ws_finished(socket) == 1);
    finish(client, socket);
    worker.join().unwrap();
}

#[test]
fn rejected_upgrade_exposes_http_status_without_url_or_credentials() {
    let (url, worker) = server(|mut stream| {
        let mut request = vec![];
        while !request.ends_with(b"\r\n\r\n") {
            let mut byte = [0];
            stream.read_exact(&mut byte).unwrap();
            request.push(byte[0]);
        }
        stream
            .write_all(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            .unwrap();
    });
    let client = client();
    let socket = start(client, &format!("{url}?token=private-value"));
    wait(|| nk_net_ws_finished(socket) == 1);
    assert_eq!(
        unsafe { nk_net_ws_head_copy_json(socket, ptr::null_mut(), 0) },
        -2
    );
    let failure = error();
    assert_eq!(failure["kind"], "transport");
    assert_eq!(failure["httpStatus"], 403);
    assert!(!failure.to_string().contains("private-value"));
    finish(client, socket);
    worker.join().unwrap();
}

#[test]
fn http_and_websocket_share_capacity_and_parent_waits_for_child_release() {
    let (url, worker) = server(|stream| {
        let mut socket = tungstenite::accept(stream).unwrap();
        let _ = socket.read();
    });
    let client = client();
    let socket = start(client, &url);
    ready(socket);
    let request = br#"{"url":"http://127.0.0.1:1/","method":"GET"}"#;
    assert_eq!(
        unsafe { nk_net_http_start(client, request.as_ptr(), request.len() as u64) },
        -2
    );
    assert_eq!(error()["kind"], "limit");
    assert_eq!(nk_net_ws_release(socket), -1);
    assert_eq!(nk_net_ws_abort(socket), 0);
    wait(|| nk_net_ws_finished(socket) == 1);
    assert_eq!(nk_net_ws_release(socket), 0);
    let call = unsafe { nk_net_http_start(client, request.as_ptr(), request.len() as u64) };
    assert!(call > 0, "{:?}", error());
    wait(|| nk_net_http_finished(call as u64) == 1);
    assert_eq!(nk_net_http_release(call as u64), 0);
    let socket2 = start(client, "ws://127.0.0.1:1/");
    wait(|| nk_net_client_close(client) == 0);
    assert_eq!(nk_net_client_release(client), -1);
    assert_eq!(nk_net_ws_finished(socket2), 1);
    assert_eq!(nk_net_ws_release(socket2), 0);
    assert_eq!(nk_net_client_release(client), 0);
    assert_eq!(nk_net_ws_state(socket2), -2);
    assert_eq!(error()["kind"], "closed");
    worker.join().unwrap();
}

#[test]
fn foreign_callback_is_quiet_after_parent_join_with_open_websocket() {
    unsafe extern "C" fn wake(data: *mut std::ffi::c_void) {
        unsafe { &*data.cast::<AtomicUsize>() }.fetch_add(1, Ordering::SeqCst);
    }
    let (url, worker) = server(|stream| {
        let mut socket = tungstenite::accept(stream).unwrap();
        socket.send(Message::Text("queued".into())).unwrap();
        let _ = socket.read();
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
    let socket = start(client, &url);
    ready(socket);
    wait(|| unsafe { nk_net_ws_message_info_copy_json(socket, ptr::null_mut(), 0) } > 0);
    wait(|| wakes.load(Ordering::SeqCst) >= 2);
    wait(|| nk_net_client_close(client) == 0);
    let joined = wakes.load(Ordering::SeqCst);
    assert_eq!(nk_net_client_release(client), -1);
    assert_eq!(nk_net_ws_finished(socket), 1);
    assert_eq!(nk_net_ws_release(socket), 0);
    assert_eq!(nk_net_client_release(client), 0);
    thread::sleep(Duration::from_millis(10));
    assert_eq!(wakes.load(Ordering::SeqCst), joined);
    worker.join().unwrap();
}
