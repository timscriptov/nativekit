use nativekit_net::{CHUNK_BYTES, Client, ClientConfig, ErrorKind, HttpCall, Read, Request};
use std::{
    io::{BufRead, BufReader, Read as IoRead, Write},
    net::{TcpListener, TcpStream},
    sync::Arc,
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

fn wait(mut predicate: impl FnMut() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(8);
    while !predicate() {
        assert!(
            Instant::now() < deadline,
            "network operation did not finish"
        );
        thread::sleep(Duration::from_millis(2));
    }
}
fn client(configure: impl FnOnce(&mut ClientConfig)) -> Client {
    let mut config = ClientConfig {
        system_proxy: false,
        ..Default::default()
    };
    configure(&mut config);
    let client = Client::open(config).unwrap();
    wait(|| client.state() != 0);
    assert_eq!(client.state(), 1, "{:?}", client.error());
    client
}
fn request(url: String) -> Request {
    Request {
        method: "GET".into(),
        url,
        headers: vec![],
        has_body: false,
        content_length: None,
        raw_response: false,
        reject_redirects: false,
    }
}
fn read_head<S: IoRead>(stream: S) -> (String, Vec<(String, String)>, BufReader<S>) {
    let mut reader = BufReader::new(stream);
    let mut first = String::new();
    reader.read_line(&mut first).unwrap();
    let mut headers = vec![];
    loop {
        let mut line = String::new();
        assert!(reader.read_line(&mut line).unwrap() > 0);
        if line == "\r\n" {
            break;
        }
        let (name, value) = line.split_once(':').unwrap();
        headers.push((name.to_ascii_lowercase(), value.trim().to_string()));
    }
    (first, headers, reader)
}
struct Server {
    url: String,
    worker: JoinHandle<()>,
}
impl Server {
    fn new(handler: impl FnOnce(TcpStream) + Send + 'static) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/", listener.local_addr().unwrap());
        let worker = thread::spawn(move || {
            let (stream, _) = listener.accept().unwrap();
            stream
                .set_read_timeout(Some(Duration::from_secs(4)))
                .unwrap();
            stream
                .set_write_timeout(Some(Duration::from_secs(4)))
                .unwrap();
            handler(stream);
        });
        Self { url, worker }
    }
    fn finish(self) {
        self.worker.join().unwrap();
    }
}
fn body(call: &Arc<HttpCall>) -> (Vec<u8>, Option<ErrorKind>) {
    let mut bytes = vec![];
    let deadline = Instant::now() + Duration::from_secs(8);
    let mut buffer = vec![0; 8191];
    loop {
        assert!(Instant::now() < deadline, "body did not finish");
        match call.try_read(&mut buffer) {
            Ok(Read::Bytes(count)) => {
                assert!(count > 0);
                bytes.extend_from_slice(&buffer[..count]);
                assert!(bytes.len() <= 16 * 1024 * 1024);
            }
            Ok(Read::Pending) => thread::sleep(Duration::from_millis(2)),
            Ok(Read::End) => return (bytes, None),
            Err(error) => return (bytes, Some(error.kind)),
        }
    }
}

#[test]
fn streamed_body_and_duplicate_headers_are_preserved() {
    let expected: Vec<_> = (0..CHUNK_BYTES * 9 + 17).map(|n| (n % 251) as u8).collect();
    let sent = expected.clone();
    let server = Server::new(move |stream| {
        let (first, _, mut stream) = read_head(stream);
        assert!(first.starts_with("GET / HTTP/1.1"));
        write!(stream.get_mut(), "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nX-Repeat: one\r\nX-Repeat: two\r\nConnection: close\r\n\r\n", sent.len()).unwrap();
        for chunk in sent.chunks(7001) {
            stream.get_mut().write_all(chunk).unwrap();
        }
    });
    let client = client(|_| {});
    let call = client.start(request(server.url.clone())).unwrap();
    wait(|| call.head().is_some() || call.is_finished());
    let head = call.head().expect("response headers");
    assert_eq!(head.status, 200);
    assert_eq!(
        head.headers
            .iter()
            .filter(|(k, _)| k == "x-repeat")
            .map(|(_, v)| v.as_str())
            .collect::<Vec<_>>(),
        vec!["one", "two"]
    );
    let (received, error) = body(&call);
    assert_eq!(error, None);
    assert_eq!(received, expected);
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn upload_uses_bounded_chunks_and_sends_the_complete_body() {
    let expected: Vec<_> = (0..CHUNK_BYTES * 12 + 153)
        .map(|n| (n % 239) as u8)
        .collect();
    let received = expected.clone();
    let server = Server::new(move |stream| {
        let (first, headers, mut stream) = read_head(stream);
        assert!(first.starts_with("POST / HTTP/1.1"));
        let length: usize = headers
            .iter()
            .find(|(k, _)| k == "content-length")
            .unwrap()
            .1
            .parse()
            .unwrap();
        let mut data = vec![0; length];
        stream.read_exact(&mut data).unwrap();
        assert_eq!(data, received);
        stream
            .get_mut()
            .write_all(b"HTTP/1.1 201 Created\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
            .unwrap();
    });
    let client = client(|_| {});
    let mut req = request(server.url.clone());
    req.method = "POST".into();
    req.has_body = true;
    req.content_length = Some(expected.len() as u64);
    let call = client.start(req).unwrap();
    for chunk in expected.chunks(CHUNK_BYTES) {
        wait(|| call.try_write(chunk).unwrap());
    }
    call.finish_upload();
    let (received, error) = body(&call);
    assert_eq!(error, None);
    assert_eq!(received, b"ok");
    assert_eq!(call.head().unwrap().status, 201);
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn http_error_status_keeps_its_response_body() {
    let server = Server::new(|stream| {
        let (_, _, mut stream) = read_head(stream);
        stream
            .get_mut()
            .write_all(
                b"HTTP/1.1 404 Not Found\r\nContent-Length: 7\r\nConnection: close\r\n\r\nmissing",
            )
            .unwrap();
    });
    let client = client(|_| {});
    let call = client.start(request(server.url.clone())).unwrap();
    let (received, error) = body(&call);
    assert_eq!(error, None);
    assert_eq!(received, b"missing");
    assert_eq!(call.head().unwrap().status, 404);
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn truncated_response_reports_an_error_after_the_received_prefix() {
    let server = Server::new(|stream| {
        let (_, _, mut stream) = read_head(stream);
        stream
            .get_mut()
            .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\nabc")
            .unwrap();
    });
    let client = client(|_| {});
    let call = client.start(request(server.url.clone())).unwrap();
    let (received, error) = body(&call);
    assert_eq!(received, b"abc");
    assert_eq!(error, Some(ErrorKind::Transport));
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn stalled_body_obeys_read_timeout() {
    let server = Server::new(|stream| {
        let (_, _, mut stream) = read_head(stream);
        stream
            .get_mut()
            .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nxy")
            .unwrap();
        thread::sleep(Duration::from_millis(300));
    });
    let client = client(|c| c.read_timeout_ms = 50);
    let call = client.start(request(server.url.clone())).unwrap();
    let (received, error) = body(&call);
    assert_eq!(received, b"xy");
    assert_eq!(error, Some(ErrorKind::Timeout));
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn cancellation_stops_a_backpressured_response_and_joins_the_worker() {
    let server = Server::new(|stream| {
        let (_, _, mut stream) = read_head(stream);
        stream
            .get_mut()
            .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 134217728\r\nConnection: close\r\n\r\n")
            .unwrap();
        let chunk = [7; CHUNK_BYTES];
        let error = loop {
            if let Err(error) = stream.get_mut().write_all(&chunk) {
                break error;
            }
        };
        assert_ne!(
            error.kind(),
            std::io::ErrorKind::TimedOut,
            "client did not close the socket"
        );
        assert_ne!(
            error.kind(),
            std::io::ErrorKind::WouldBlock,
            "client did not close the socket"
        );
    });
    let client = client(|_| {});
    let call = client.start(request(server.url.clone())).unwrap();
    wait(|| call.head().is_some());
    thread::sleep(Duration::from_millis(40));
    call.cancel();
    wait(|| call.is_finished());
    assert!(matches!(call.try_read(&mut [0; 1]), Err(error) if error.kind == ErrorKind::Cancelled));
    wait(|| client.finish_close());
    assert_eq!(client.state(), 3);
    server.finish();
}

#[test]
fn client_close_cancels_outstanding_calls() {
    let server = Server::new(|stream| {
        let (_, _, mut stream) = read_head(stream);
        stream
            .get_mut()
            .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 10\r\nConnection: close\r\n\r\n")
            .unwrap();
        let result = stream.get_mut().read(&mut [0; 1]);
        assert!(
            matches!(result, Ok(0))
                || matches!(result, Err(ref e) if e.kind() == std::io::ErrorKind::ConnectionReset)
        );
    });
    let client = client(|_| {});
    let call = client.start(request(server.url.clone())).unwrap();
    wait(|| call.head().is_some());
    wait(|| client.finish_close());
    assert!(call.is_finished());
    assert!(matches!(call.try_read(&mut [0; 1]), Err(error) if error.kind == ErrorKind::Cancelled));
    server.finish();
}

#[test]
fn explicit_zero_redirect_limit_preserves_the_redirect_response() {
    let server = Server::new(|stream| {
        let (_, _, mut stream) = read_head(stream);
        stream.get_mut().write_all(b"HTTP/1.1 302 Found\r\nLocation: /later\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").unwrap();
    });
    let client = client(|c| c.maximum_redirects = 0);
    let call = client.start(request(server.url.clone())).unwrap();
    assert_eq!(body(&call), (vec![], None));
    assert_eq!(call.head().unwrap().status, 302);
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn invalid_headers_and_foreign_schemes_are_rejected_before_io() {
    let client = client(|_| {});
    for (name, value) in [
        ("x-test", "ok\r\ninjected: true"),
        ("bad name", "x"),
        ("content-length", "4"),
        ("transfer-encoding", "chunked"),
    ] {
        let mut req = request("http://127.0.0.1:9/".into());
        req.headers.push((name.into(), value.into()));
        assert!(matches!(client.start(req), Err(error) if error.kind == ErrorKind::InvalidRequest));
    }
    assert!(
        matches!(client.start(request("file:///private.txt".into())), Err(error) if error.kind == ErrorKind::InvalidRequest)
    );
    wait(|| client.finish_close());
}

#[test]
fn open_calls_have_a_limit_and_boot_can_be_cancelled() {
    let client = client(|c| c.maximum_calls = 2);
    let first = client.start(request("http://127.0.0.1:9/".into())).unwrap();
    let second = client.start(request("http://127.0.0.1:9/".into())).unwrap();
    assert!(
        matches!(client.start(request("http://127.0.0.1:9/".into())), Err(error) if error.kind == ErrorKind::Limit)
    );
    first.cancel();
    second.cancel();
    wait(|| client.finish_close());
    let booting = Client::open(ClientConfig::default()).unwrap();
    wait(|| booting.finish_close());
    assert_eq!(booting.state(), 3);
}

struct TlsServer {
    url: String,
    pem: String,
    worker: JoinHandle<()>,
}
impl TlsServer {
    fn new(name: &str, reject: bool, response: &'static [u8]) -> Self {
        let rcgen::CertifiedKey { cert, signing_key } =
            rcgen::generate_simple_self_signed(vec![name.into()]).unwrap();
        let pem = cert.pem();
        let key = rustls::pki_types::PrivatePkcs8KeyDer::from(signing_key.serialize_der());
        let config = rustls::ServerConfig::builder_with_provider(Arc::new(
            rustls::crypto::aws_lc_rs::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(vec![cert.der().clone()], key.into())
        .unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!(
            "https://localhost:{}/",
            listener.local_addr().unwrap().port()
        );
        let worker = thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            socket
                .set_read_timeout(Some(Duration::from_secs(4)))
                .unwrap();
            socket
                .set_write_timeout(Some(Duration::from_secs(4)))
                .unwrap();
            let mut connection = rustls::ServerConnection::new(Arc::new(config)).unwrap();
            let result = connection.complete_io(&mut socket);
            if reject {
                assert!(
                    result.is_err(),
                    "client accepted a certificate it should reject"
                );
                return;
            }
            result.unwrap();
            assert_eq!(connection.server_name(), Some("localhost"));
            let stream = rustls::StreamOwned::new(connection, socket);
            let (_, _, mut stream) = read_head(stream);
            stream.get_mut().write_all(response).unwrap();
            stream.get_mut().flush().unwrap();
            stream.get_mut().conn.send_close_notify();
            stream.get_mut().flush().unwrap();
        });
        Self { url, pem, worker }
    }
    fn finish(self) {
        self.worker.join().unwrap();
    }
}

#[test]
fn tls_verifies_the_host_and_accepts_an_explicit_trusted_root() {
    let server = TlsServer::new(
        "localhost",
        false,
        b"HTTP/1.1 200 OK\r\nContent-Length: 3\r\nConnection: close\r\n\r\ntls",
    );
    let client = client(|c| c.additional_root_pem.push(server.pem.clone()));
    let call = client.start(request(server.url.clone())).unwrap();
    assert_eq!(body(&call), (b"tls".to_vec(), None));
    assert_eq!(call.head().unwrap().status, 200);
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn tls_rejects_an_untrusted_root() {
    let server = TlsServer::new("localhost", true, b"");
    let client = client(|_| {});
    let call = client.start(request(server.url.clone())).unwrap();
    let (received, error) = body(&call);
    assert!(received.is_empty());
    assert_eq!(error, Some(ErrorKind::Tls));
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn tls_rejects_a_wrong_host_even_with_a_trusted_root() {
    let server = TlsServer::new("other.invalid", true, b"");
    let client = client(|c| c.additional_root_pem.push(server.pem.clone()));
    let call = client.start(request(server.url.clone())).unwrap();
    let (received, error) = body(&call);
    assert!(received.is_empty());
    assert_eq!(error, Some(ErrorKind::Tls));
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn https_cannot_redirect_a_request_to_plain_http() {
    let server = TlsServer::new("localhost", false, b"HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:9/leak\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
    let client = client(|c| c.additional_root_pem.push(server.pem.clone()));
    let call = client.start(request(server.url.clone())).unwrap();
    let (received, error) = body(&call);
    assert!(received.is_empty());
    assert_eq!(error, Some(ErrorKind::Redirect));
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn one_redirect_is_followed_when_the_limit_is_one() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}/", listener.local_addr().unwrap());
    let server = thread::spawn(move || {
        for n in 0..2 {
            let (stream, _) = listener.accept().unwrap();
            stream
                .set_read_timeout(Some(Duration::from_secs(4)))
                .unwrap();
            let (line, _, mut stream) = read_head(stream);
            if n == 0 {
                assert!(line.starts_with("GET / HTTP/1.1"));
                stream.get_mut().write_all(b"HTTP/1.1 302 Found\r\nLocation: /final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").unwrap();
            } else {
                assert!(line.starts_with("GET /final HTTP/1.1"));
                stream
                    .get_mut()
                    .write_all(
                        b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok",
                    )
                    .unwrap();
            }
        }
    });
    let client = client(|c| c.maximum_redirects = 1);
    let call = client.start(request(url)).unwrap();
    assert_eq!(body(&call), (b"ok".to_vec(), None));
    assert!(call.head().unwrap().url.ends_with("/final"));
    wait(|| client.finish_close());
    server.join().unwrap();
}

#[test]
fn gzip_is_decoded_by_default_and_raw_mode_preserves_bytes() {
    let payload = b"A compressed NativeKit response";
    let mut encoder = flate2::write::GzEncoder::new(vec![], flate2::Compression::default());
    encoder.write_all(payload).unwrap();
    let encoded = encoder.finish().unwrap();
    let client = client(|_| {});
    for raw in [false, true] {
        let sent = encoded.clone();
        let server = Server::new(move |stream| {
            let (_, _, mut stream) = read_head(stream);
            write!(stream.get_mut(), "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", sent.len()).unwrap();
            stream.get_mut().write_all(&sent).unwrap();
        });
        let mut req = request(server.url.clone());
        req.raw_response = raw;
        let call = client.start(req).unwrap();
        let (received, error) = body(&call);
        assert_eq!(error, None);
        assert_eq!(
            received,
            if raw {
                encoded.clone()
            } else {
                payload.to_vec()
            }
        );
        server.finish();
    }
    wait(|| client.finish_close());
}

#[test]
fn unknown_upload_length_uses_chunked_transfer_and_finishes() {
    let expected = vec![19; CHUNK_BYTES * 3 + 3];
    let wanted = expected.clone();
    let server = Server::new(move |stream| {
        let (_, headers, mut stream) = read_head(stream);
        assert_eq!(
            headers
                .iter()
                .find(|(k, _)| k == "transfer-encoding")
                .unwrap()
                .1,
            "chunked"
        );
        let mut received = vec![];
        loop {
            let mut line = String::new();
            stream.read_line(&mut line).unwrap();
            let length = usize::from_str_radix(line.trim().split(';').next().unwrap(), 16).unwrap();
            if length == 0 {
                break;
            }
            assert!(length <= 1024 * 1024);
            let mut chunk = vec![0; length];
            stream.read_exact(&mut chunk).unwrap();
            received.extend(chunk);
            let mut end = [0; 2];
            stream.read_exact(&mut end).unwrap();
            assert_eq!(&end, b"\r\n");
        }
        assert_eq!(received, wanted);
        stream
            .get_mut()
            .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            .unwrap();
    });
    let client = client(|_| {});
    let mut req = request(server.url.clone());
    req.has_body = true;
    req.method = "POST".into();
    let call = client.start(req).unwrap();
    for chunk in expected.chunks(CHUNK_BYTES) {
        wait(|| call.try_write(chunk).unwrap());
    }
    call.finish_upload();
    assert_eq!(body(&call), (vec![], None));
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn waiting_for_headers_obeys_its_own_deadline() {
    let server = Server::new(|stream| {
        let (_, _, mut stream) = read_head(stream);
        let result = stream.get_mut().read(&mut [0; 1]);
        assert!(
            matches!(result, Ok(0))
                || matches!(result, Err(ref e) if e.kind() == std::io::ErrorKind::ConnectionReset)
        );
    });
    let client = client(|c| c.header_timeout_ms = Some(40));
    let call = client.start(request(server.url.clone())).unwrap();
    let (received, error) = body(&call);
    assert!(received.is_empty());
    assert_eq!(error, Some(ErrorKind::Timeout));
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn total_deadline_stops_a_response_even_while_the_reader_is_idle() {
    let server = Server::new(|stream| {
        let (_, _, mut stream) = read_head(stream);
        stream
            .get_mut()
            .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 134217728\r\nConnection: close\r\n\r\n")
            .unwrap();
        let error = loop {
            if let Err(error) = stream.get_mut().write_all(&[5; CHUNK_BYTES]) {
                break error;
            }
        };
        assert_ne!(error.kind(), std::io::ErrorKind::TimedOut);
        assert_ne!(error.kind(), std::io::ErrorKind::WouldBlock);
    });
    let client = client(|c| c.call_timeout_ms = Some(120));
    let call = client.start(request(server.url.clone())).unwrap();
    wait(|| call.head().is_some());
    wait(|| call.is_finished());
    let (received, error) = body(&call);
    assert!(received.len() <= CHUNK_BYTES * 4);
    assert_eq!(error, Some(ErrorKind::Timeout));
    wait(|| client.finish_close());
    server.finish();
}

#[test]
fn slow_upload_is_not_mistaken_for_a_stalled_response_body() {
    let server = Server::new(|stream| {
        let (_, headers, mut stream) = read_head(stream);
        let length: usize = headers
            .iter()
            .find(|(k, _)| k == "content-length")
            .unwrap()
            .1
            .parse()
            .unwrap();
        let mut bytes = vec![0; length];
        stream.read_exact(&mut bytes).unwrap();
        assert_eq!(bytes, vec![31; 12]);
        stream
            .get_mut()
            .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
            .unwrap();
    });
    let client = client(|c| c.read_timeout_ms = 25);
    let mut req = request(server.url.clone());
    req.method = "POST".into();
    req.has_body = true;
    req.content_length = Some(12);
    let call = client.start(req).unwrap();
    for _ in 0..12 {
        wait(|| call.try_write(&[31]).unwrap());
        thread::sleep(Duration::from_millis(12));
    }
    call.finish_upload();
    assert_eq!(body(&call), (b"ok".to_vec(), None));
    wait(|| client.finish_close());
    server.finish();
}
