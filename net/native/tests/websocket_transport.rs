use nativekit_net::*;
use std::{
    io::{Read as _, Write},
    net::{TcpListener, TcpStream},
    sync::Arc,
    thread,
    time::{Duration, Instant},
};
use tokio_tungstenite::tungstenite::{
    self, Message,
    handshake::server::{Request as HandshakeRequest, Response},
};

struct Server {
    url: String,
    worker: thread::JoinHandle<()>,
}
impl Server {
    fn new(handle: impl FnOnce(TcpStream) + Send + 'static) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let worker = thread::spawn(move || {
            let (stream, _) = listener.accept().unwrap();
            stream
                .set_read_timeout(Some(Duration::from_secs(3)))
                .unwrap();
            stream
                .set_write_timeout(Some(Duration::from_secs(3)))
                .unwrap();
            handle(stream);
        });
        Self {
            url: format!("ws://127.0.0.1:{port}/socket"),
            worker,
        }
    }
    fn finish(self) {
        self.worker.join().unwrap();
    }
}
fn wait(mut ready: impl FnMut() -> bool) {
    let end = Instant::now() + Duration::from_secs(5);
    while !ready() {
        assert!(Instant::now() < end, "WebSocket operation stalled");
        thread::sleep(Duration::from_millis(1));
    }
}
fn open_client(change: impl FnOnce(&mut ClientConfig)) -> Client {
    let mut config = ClientConfig {
        system_proxy: false,
        ..Default::default()
    };
    change(&mut config);
    let client = Client::open(config).unwrap();
    wait(|| client.state() != 0);
    assert_eq!(client.state(), 1);
    client
}
fn request(url: &str) -> WebSocketRequest {
    WebSocketRequest {
        url: url.into(),
        ..Default::default()
    }
}
fn connected(call: &WebSocketCall) {
    wait(|| call.head().is_some() || call.is_finished());
    assert!(call.head().is_some(), "{:?}", call.error());
}
fn receive(call: &WebSocketCall) -> WebSocketMessage {
    let mut received = None;
    wait(|| match call.try_receive().unwrap() {
        WebSocketRead::Message(message) => {
            received = Some(message);
            true
        }
        WebSocketRead::Pending => false,
        WebSocketRead::End => panic!("Unexpected WebSocket end"),
    });
    received.unwrap()
}
fn send(call: &WebSocketCall, message: &WebSocketMessage) {
    wait(|| call.try_send(message).unwrap());
    wait(|| call.send_finished().unwrap());
}
fn close(call: &WebSocketCall) {
    call.request_close(1000, "done").unwrap();
    wait(|| call.is_finished());
    assert!(call.error().is_none(), "{:?}", call.error());
}
fn handshake_bytes(stream: &mut TcpStream) -> String {
    let mut bytes = vec![];
    while !bytes.ends_with(b"\r\n\r\n") {
        let mut byte = [0];
        stream.read_exact(&mut byte).unwrap();
        bytes.push(byte[0]);
        assert!(bytes.len() < 65536);
    }
    String::from_utf8(bytes).unwrap()
}
fn accept_close<S: std::io::Read + Write>(socket: &mut tungstenite::WebSocket<S>) {
    assert!(matches!(socket.read().unwrap(), Message::Close(_)));
    match socket.flush() {
        Ok(()) | Err(tungstenite::Error::ConnectionClosed) => {}
        result => panic!("{result:?}"),
    }
}

#[test]
fn text_binary_empty_messages_and_subprotocol_round_trip() {
    let server = Server::new(|stream| {
        let mut socket =
            tungstenite::accept_hdr(stream, |req: &HandshakeRequest, mut response: Response| {
                assert_eq!(req.headers().get("sec-websocket-protocol").unwrap(), "chat");
                assert_eq!(req.headers().get("x-sdk-test").unwrap(), "present");
                response
                    .headers_mut()
                    .insert("sec-websocket-protocol", "chat".parse().unwrap());
                Ok(response)
            })
            .unwrap();
        for _ in 0..4 {
            let message = socket.read().unwrap();
            socket.send(message).unwrap();
        }
        accept_close(&mut socket);
    });
    let client = open_client(|_| {});
    let mut request = request(&server.url);
    request.protocols = vec!["chat".into()];
    request.headers = vec![("X-SDK-Test".into(), "present".into())];
    let call = client.start_websocket(request).unwrap();
    connected(&call);
    assert_eq!(call.head().unwrap().protocol.as_deref(), Some("chat"));
    for message in [
        WebSocketMessage::Text("Привет 🌸".into()),
        WebSocketMessage::Binary(vec![0, 1, 255]),
        WebSocketMessage::Text(String::new()),
        WebSocketMessage::Binary(vec![]),
    ] {
        send(&call, &message);
        assert_eq!(receive(&call), message);
    }
    close(&call);
    assert!(call.close_info().unwrap().was_clean);
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn invalid_upgrades_and_redirects_are_not_accepted() {
    for mode in ["status", "accept", "protocol", "redirect"] {
        let server = Server::new(move |mut stream| {
            let request = handshake_bytes(&mut stream);
            let key = request
                .lines()
                .find_map(|line| {
                    line.split_once(':')
                        .filter(|(k, _)| k.eq_ignore_ascii_case("sec-websocket-key"))
                        .map(|(_, v)| v.trim())
                })
                .unwrap();
            let accept = tungstenite::handshake::derive_accept_key(key.as_bytes());
            let response = match mode {
                "status" => "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".to_string(),
                "redirect" => "HTTP/1.1 302 Found\r\nLocation: http://does-not-resolve.invalid/\r\nContent-Length: 0\r\n\r\n".to_string(),
                "accept" => "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: wrong\r\n\r\n".to_string(),
                _ => format!("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: {accept}\r\nSec-WebSocket-Protocol: unrequested\r\n\r\n"),
            };
            stream.write_all(response.as_bytes()).unwrap();
        });
        let client = open_client(|_| {});
        let call = client.start_websocket(request(&server.url)).unwrap();
        wait(|| call.is_finished());
        assert!(call.head().is_none());
        assert_eq!(call.error().unwrap().kind, ErrorKind::Transport);
        if mode == "redirect" {
            assert!(call.error().unwrap().message.contains("302"));
        }
        wait(|| client.finish_close());
        server.finish();
    }
}

#[test]
fn peek_and_short_copy_preserve_messages_and_sends_work_with_a_full_incoming_queue() {
    let server = Server::new(|stream| {
        let mut socket = tungstenite::accept(stream).unwrap();
        socket.send(Message::Text("first".into())).unwrap();
        socket.send(Message::Text("second".into())).unwrap();
        assert_eq!(socket.read().unwrap(), Message::Text("outgoing".into()));
        accept_close(&mut socket);
    });
    let client = open_client(|_| {});
    let mut options = request(&server.url);
    options.maximum_queued_messages = 1;
    let call = client.start_websocket(options).unwrap();
    connected(&call);
    wait(|| call.message_info().unwrap().is_some());
    assert_eq!(call.message_info().unwrap(), Some((1, 5)));
    assert_eq!(
        call.copy_message(&mut [0; 1]).unwrap_err().kind,
        ErrorKind::Limit
    );
    assert_eq!(call.message_info().unwrap(), Some((1, 5)));
    send(&call, &WebSocketMessage::Text("outgoing".into()));
    let mut bytes = [0; 5];
    assert_eq!(call.copy_message(&mut bytes).unwrap(), Some(5));
    assert_eq!(&bytes, b"first");
    assert_eq!(receive(&call), WebSocketMessage::Text("second".into()));
    close(&call);
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn inbound_and_outbound_message_sizes_are_bounded() {
    let server = Server::new(|stream| {
        let mut socket = tungstenite::accept(stream).unwrap();
        socket.send(Message::Binary(vec![7; 128].into())).unwrap();
    });
    let client = open_client(|_| {});
    let mut options = request(&server.url);
    options.maximum_message_bytes = 32;
    let call = client.start_websocket(options).unwrap();
    wait(|| call.is_finished());
    assert_eq!(call.error().unwrap().kind, ErrorKind::Limit);
    wait(|| client.finish_close());
    server.finish();
    let server = Server::new(|stream| {
        let mut socket = tungstenite::accept(stream).unwrap();
        accept_close(&mut socket);
    });
    let client = open_client(|_| {});
    let mut options = request(&server.url);
    options.maximum_message_bytes = 32;
    let call = client.start_websocket(options).unwrap();
    connected(&call);
    assert_eq!(
        call.try_send(&WebSocketMessage::Binary(vec![1; 33]))
            .unwrap_err()
            .kind,
        ErrorKind::Limit
    );
    close(&call);
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn parent_close_cancels_both_established_and_connecting_sockets() {
    let first = Server::new(|stream| {
        let mut socket = tungstenite::accept(stream).unwrap();
        assert!(socket.read().is_err());
    });
    let second = Server::new(|mut stream| {
        handshake_bytes(&mut stream);
        let mut byte = [0];
        let result = stream.read(&mut byte);
        assert!(
            matches!(result, Ok(0))
                || matches!(result, Err(ref e) if e.kind()==std::io::ErrorKind::ConnectionReset)
        );
    });
    let client = open_client(|_| {});
    let a = client.start_websocket(request(&first.url)).unwrap();
    connected(&a);
    let b = client.start_websocket(request(&second.url)).unwrap();
    thread::sleep(Duration::from_millis(30));
    wait(|| client.finish_close());
    assert!(a.is_finished() && b.is_finished());
    first.finish();
    second.finish();
}

#[test]
fn handshake_and_close_have_separate_deadlines() {
    let server = Server::new(|mut stream| {
        handshake_bytes(&mut stream);
        let mut byte = [0];
        let _ = stream.read(&mut byte);
    });
    let client = open_client(|_| {});
    let mut options = request(&server.url);
    options.open_timeout_ms = 40;
    let call = client.start_websocket(options).unwrap();
    wait(|| call.is_finished());
    assert_eq!(call.error().unwrap().kind, ErrorKind::Timeout);
    wait(|| client.finish_close());
    server.finish();
    let server = Server::new(|stream| {
        let mut socket = tungstenite::accept(stream).unwrap();
        let mut bytes = [0; 256];
        assert!(socket.get_mut().read(&mut bytes).unwrap() > 0);
        thread::sleep(Duration::from_millis(150));
    });
    let client = open_client(|_| {});
    let mut options = request(&server.url);
    options.close_timeout_ms = 40;
    let call = client.start_websocket(options).unwrap();
    connected(&call);
    call.request_close(1000, "bye").unwrap();
    wait(|| call.is_finished());
    assert_eq!(call.error().unwrap().kind, ErrorKind::Timeout);
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn pings_are_answered_without_an_application_receive_and_peer_close_is_reported() {
    let server = Server::new(|stream| {
        let mut socket = tungstenite::accept(stream).unwrap();
        socket.send(Message::Ping(vec![1, 2].into())).unwrap();
        assert_eq!(socket.read().unwrap(), Message::Pong(vec![1, 2].into()));
        socket
            .close(Some(tungstenite::protocol::CloseFrame {
                code: 1000.into(),
                reason: "peer done".into(),
            }))
            .unwrap();
        let _ = socket.read();
    });
    let client = open_client(|_| {});
    let call = client.start_websocket(request(&server.url)).unwrap();
    wait(|| call.is_finished());
    assert!(call.error().is_none(), "{:?}", call.error());
    let info = call.close_info().unwrap();
    assert_eq!(info.code, 1000);
    assert_eq!(info.reason, "peer done");
    assert!(info.was_clean);
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn queued_messages_survive_an_abrupt_transport_failure() {
    let server = Server::new(|stream| {
        let mut socket = tungstenite::accept(stream).unwrap();
        socket.send(Message::Text("prefix".into())).unwrap();
    });
    let client = open_client(|_| {});
    let call = client.start_websocket(request(&server.url)).unwrap();
    wait(|| call.is_finished());
    assert_eq!(receive(&call), WebSocketMessage::Text("prefix".into()));
    assert_eq!(call.try_receive().err().unwrap().kind, ErrorKind::Transport);
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn invalid_utf8_frames_are_rejected() {
    let server = Server::new(|stream| {
        let mut socket = tungstenite::accept(stream).unwrap();
        socket.get_mut().write_all(&[0x81, 1, 0xff]).unwrap();
    });
    let client = open_client(|_| {});
    let call = client.start_websocket(request(&server.url)).unwrap();
    wait(|| call.is_finished());
    assert_eq!(call.error().unwrap().kind, ErrorKind::Transport);
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn websocket_handshake_uses_the_configured_http_proxy() {
    let proxy = Server::new(|stream| {
        let mut socket =
            tungstenite::accept_hdr(stream, |request: &HandshakeRequest, response: Response| {
                assert_eq!(
                    request.uri().to_string(),
                    "http://does-not-resolve.invalid/socket"
                );
                Ok(response)
            })
            .unwrap();
        accept_close(&mut socket);
    });
    let proxy_url = proxy.url.replace("ws://", "http://");
    let client = open_client(|c| c.proxy = Some(proxy_url));
    let call = client
        .start_websocket(request("ws://does-not-resolve.invalid/socket"))
        .unwrap();
    connected(&call);
    close(&call);
    wait(|| client.finish_close());
    proxy.finish();
}

#[test]
fn wss_verifies_certificates_and_accepts_explicit_roots() {
    for mode in ["trusted", "untrusted", "hostname"] {
        let certified = rcgen::generate_simple_self_signed(vec!["localhost".into()]).unwrap();
        let pem = certified.cert.pem();
        let config = rustls::ServerConfig::builder_with_provider(Arc::new(
            rustls::crypto::aws_lc_rs::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(
            vec![certified.cert.der().clone()],
            rustls::pki_types::PrivatePkcs8KeyDer::from(certified.signing_key.serialize_der())
                .into(),
        )
        .unwrap();
        let server = Server::new(move |stream| {
            let tls = rustls::StreamOwned::new(
                rustls::ServerConnection::new(Arc::new(config)).unwrap(),
                stream,
            );
            let result = tungstenite::accept(tls);
            if mode == "trusted" {
                accept_close(&mut result.unwrap());
            } else {
                assert!(result.is_err());
            }
        });
        let client = open_client(|c| {
            if mode != "untrusted" {
                c.additional_root_pem = vec![pem];
            }
        });
        let url = if mode == "hostname" {
            server.url.replace("ws://", "wss://")
        } else {
            server.url.replace("ws://127.0.0.1", "wss://localhost")
        };
        let call = client.start_websocket(request(&url)).unwrap();
        if mode == "trusted" {
            connected(&call);
            close(&call);
        } else {
            wait(|| call.is_finished());
            assert_eq!(call.error().unwrap().kind, ErrorKind::Tls);
        }
        wait(|| client.finish_close());
        server.finish();
    }
}

#[test]
fn invalid_urls_headers_and_subprotocols_are_rejected_before_io() {
    let client = open_client(|_| {});
    for url in [
        "https://example.com",
        "ws://a:b@example.com",
        "ws://example.com/#fragment",
        "ws://example.com/\n",
    ] {
        assert!(
            matches!(client.start_websocket(request(url)), Err(ref e) if e.kind==ErrorKind::InvalidRequest)
        );
    }
    let mut options = request("ws://example.com");
    options.protocols = vec!["chat".into(), "chat".into()];
    assert!(client.start_websocket(options).is_err());
    let mut options = request("ws://example.com");
    options.headers = vec![("Sec-WebSocket-Key".into(), "injected".into())];
    assert!(client.start_websocket(options).is_err());
    wait(|| client.finish_close());
}
