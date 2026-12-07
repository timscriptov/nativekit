use nativekit_net::*;
use std::{
    io::{Read as _, Write},
    net::{Shutdown, TcpListener, UdpSocket},
    sync::{Arc, mpsc},
    thread,
    time::{Duration, Instant},
};

fn wait(mut predicate: impl FnMut() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(8);
    while !predicate() {
        assert!(Instant::now() < deadline, "Socket operation stalled");
        thread::sleep(Duration::from_millis(1));
    }
}
fn client(maximum: usize) -> Client {
    let client = Client::open(ClientConfig {
        system_proxy: false,
        maximum_calls: maximum,
        ..Default::default()
    })
    .unwrap();
    wait(|| client.state() != 0);
    assert_eq!(client.state(), 1);
    client
}
fn address(host: &str, port: u16) -> SocketAddress {
    SocketAddress {
        host: host.into(),
        port,
        scope_id: 0,
    }
}
fn request(kind: SocketKind, host: &str, port: u16) -> SocketRequest {
    SocketRequest {
        kind,
        address: address(host, port),
        ..Default::default()
    }
}
fn ready(call: &SocketCall) -> SocketHead {
    wait(|| call.head().is_some() || call.is_finished());
    call.head().unwrap_or_else(|| panic!("{:?}", call.error()))
}
fn send(call: &SocketCall, bytes: &[u8]) {
    for chunk in bytes.chunks(64 * 1024) {
        wait(|| call.write_tcp(chunk).unwrap());
        wait(|| call.send_finished().unwrap());
    }
}
fn shutdown(call: &SocketCall) {
    wait(|| call.shutdown_output().unwrap());
    wait(|| call.send_finished().unwrap());
}
fn receive(call: &SocketCall, size: usize) -> Vec<u8> {
    let mut result = vec![];
    let mut buffer = vec![0; size];
    wait(|| match call.read_tcp(&mut buffer).unwrap() {
        Read::Bytes(n) => {
            result.extend_from_slice(&buffer[..n]);
            false
        }
        Read::Pending => false,
        Read::End => true,
    });
    result
}
fn close(client: &Client, calls: &[&SocketCall]) {
    for call in calls {
        call.cancel();
    }
    wait(|| client.finish_close());
    for call in calls {
        assert!(call.is_finished());
    }
}
fn receive_datagram(call: &SocketCall) -> (DatagramInfo, Vec<u8>) {
    let mut info = None;
    wait(|| {
        info = call.datagram_info().unwrap();
        info.is_some()
    });
    let info = info.unwrap();
    let mut bytes = vec![0; info.length];
    assert_eq!(call.read_datagram(&mut bytes).unwrap(), Some(bytes.len()));
    (info, bytes)
}
fn send_datagram(call: &SocketCall, peer: SocketAddress, bytes: &[u8]) {
    wait(|| call.send_datagram(peer.clone(), bytes).unwrap());
    wait(|| call.send_finished().unwrap());
}

#[test]
fn tcp_reads_and_writes_progress_independently_under_backpressure() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let payload: Arc<Vec<u8>> =
        Arc::new((0..4 * 1024 * 1024 + 17).map(|i| (i % 251) as u8).collect());
    let expected = payload.clone();
    let worker = thread::spawn(move || {
        let (mut peer, _) = listener.accept().unwrap();
        peer.set_write_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        peer.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        socket2::SockRef::from(&peer)
            .set_send_buffer_size(8192)
            .unwrap();

        peer.write_all(&expected).unwrap();
        let mut got = vec![];
        peer.read_to_end(&mut got).unwrap();
        assert_eq!(&got, &*expected);
        peer.shutdown(Shutdown::Write).unwrap();
    });
    let client = client(4);
    let call = client
        .start_socket(request(SocketKind::Tcp, "127.0.0.1", port))
        .unwrap();
    let head = ready(&call);
    assert_eq!(head.peer.unwrap().port, port);
    let writer = call.clone();
    let outbound = payload.clone();
    let sending = thread::spawn(move || {
        send(&writer, &outbound);
        shutdown(&writer);
    });
    assert_eq!(receive(&call, 13901), *payload);
    sending.join().unwrap();
    wait(|| call.is_finished());
    assert!(call.error().is_none());
    assert_eq!(call.write_tcp(b"late").unwrap_err().kind, ErrorKind::Closed);
    close(&client, &[&call]);
    worker.join().unwrap();
}

#[test]
fn output_half_close_preserves_the_peer_reply_and_eof() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let worker = thread::spawn(move || {
        let (mut peer, _) = listener.accept().unwrap();
        peer.set_read_timeout(Some(Duration::from_secs(4))).unwrap();
        let mut bytes = vec![];
        peer.read_to_end(&mut bytes).unwrap();
        assert_eq!(bytes, b"request");
        peer.write_all(b"reply after FIN").unwrap();
        peer.shutdown(Shutdown::Write).unwrap();
    });
    let client = client(1);
    let call = client
        .start_socket(request(SocketKind::Tcp, "localhost", port))
        .unwrap();
    ready(&call);
    send(&call, b"request");
    shutdown(&call);
    shutdown(&call);
    assert_eq!(receive(&call, 2), b"reply after FIN");
    wait(|| call.is_finished());
    assert!(call.error().is_none());
    close(&client, &[&call]);
    worker.join().unwrap();
}

#[test]
fn listeners_keep_accepted_connections_independent_and_preserve_capacity() {
    let client = client(2);
    let listener = client
        .start_socket(request(SocketKind::Listener, "127.0.0.1", 0))
        .unwrap();
    let head = ready(&listener);
    let occupied = client
        .start_socket(request(SocketKind::Udp, "127.0.0.1", 0))
        .unwrap();
    ready(&occupied);
    let mut peer = std::net::TcpStream::connect(("127.0.0.1", head.local.port)).unwrap();
    peer.set_read_timeout(Some(Duration::from_secs(4))).unwrap();
    peer.write_all(b"hello").unwrap();
    assert!(matches!(client.accept_socket(&listener), Err(ref e) if e.kind == ErrorKind::Limit));
    occupied.cancel();
    wait(|| occupied.is_finished());
    drop(occupied);
    let mut accepted = None;
    wait(|| match client.accept_socket(&listener) {
        Ok(Some(call)) => {
            accepted = Some(call);
            true
        }
        Ok(None) => false,
        Err(e) if e.kind == ErrorKind::Limit => false,
        Err(e) => panic!("{e:?}"),
    });
    let accepted = accepted.unwrap();
    let connected = ready(&accepted);
    assert_eq!(connected.local.port, head.local.port);
    listener.cancel();
    wait(|| listener.is_finished());
    let mut buffer = [0; 5];
    wait(|| matches!(accepted.read_tcp(&mut buffer).unwrap(), Read::Bytes(5)));
    assert_eq!(&buffer, b"hello");
    send(&accepted, b"reply");
    peer.read_exact(&mut buffer).unwrap();
    assert_eq!(&buffer, b"reply");
    assert!(!accepted.is_finished());
    close(&client, &[&listener, &accepted]);
}

#[test]
fn udp_empty_binary_and_truncated_datagrams_preserve_boundaries() {
    let peer = UdpSocket::bind("127.0.0.1:0").unwrap();
    peer.set_read_timeout(Some(Duration::from_secs(4))).unwrap();
    let client = client(1);
    let mut options = request(SocketKind::Udp, "127.0.0.1", 0);
    options.maximum_datagram_bytes = 16;
    let call = client.start_socket(options).unwrap();
    let head = ready(&call);
    for bytes in [&[][..], &[0, 255, 17][..], &[9; 1000][..]] {
        send_datagram(&call, peer.local_addr().unwrap().into(), bytes);
        let mut buffer = [0; 2048];
        let (n, source) = peer.recv_from(&mut buffer).unwrap();
        assert_eq!(&buffer[..n], bytes);
        peer.send_to(bytes, source).unwrap();
        let mut info = None;
        wait(|| {
            info = call.datagram_info().unwrap();
            info.is_some()
        });
        let info = info.unwrap();
        assert_eq!(info.original_length, bytes.len());
        assert_eq!(info.length, bytes.len().min(16));
        assert_eq!(info.truncated, bytes.len() > 16);
        if info.length > 1 {
            assert_eq!(
                call.read_datagram(&mut [0]).unwrap_err().kind,
                ErrorKind::Limit
            );
            assert_eq!(call.datagram_info().unwrap().unwrap().length, info.length);
        }
        let (again, received) = receive_datagram(&call);
        assert_eq!(again.peer.port, peer.local_addr().unwrap().port());
        assert_eq!(received, &bytes[..info.length]);
    }
    assert_eq!(head.local.host, "127.0.0.1");
    assert_eq!(
        call.send_datagram(peer.local_addr().unwrap().into(), &[0; 65_508])
            .unwrap_err()
            .kind,
        ErrorKind::Limit
    );
    close(&client, &[&call]);
}

#[test]
fn full_udp_input_does_not_block_output_and_send_errors_are_recoverable() {
    let peer = UdpSocket::bind("127.0.0.1:0").unwrap();
    peer.set_read_timeout(Some(Duration::from_secs(4))).unwrap();
    let client = client(1);
    let mut options = request(SocketKind::Udp, "127.0.0.1", 0);
    options.maximum_queued_chunks = 1;
    let call = client.start_socket(options).unwrap();
    let local = ready(&call).local;
    peer.send_to(b"one", (local.host.as_str(), local.port))
        .unwrap();
    peer.send_to(b"two", (local.host.as_str(), local.port))
        .unwrap();
    wait(|| call.datagram_info().unwrap().is_some());
    send_datagram(&call, peer.local_addr().unwrap().into(), b"outbound");
    let mut bytes = [0; 32];
    let (n, _) = peer.recv_from(&mut bytes).unwrap();
    assert_eq!(&bytes[..n], b"outbound");
    assert_eq!(receive_datagram(&call).1, b"one");
    assert_eq!(receive_datagram(&call).1, b"two");
    assert!(
        call.send_datagram(
            address("::1", peer.local_addr().unwrap().port()),
            b"wrong family"
        )
        .unwrap()
    );
    let mut error = None;
    wait(|| match call.send_finished() {
        Err(e) => {
            error = Some(e);
            true
        }
        Ok(_) => false,
    });
    assert_eq!(error.unwrap().kind, ErrorKind::InvalidRequest);
    assert!(!call.is_finished());
    send_datagram(&call, peer.local_addr().unwrap().into(), b"next");
    assert_eq!(peer.recv_from(&mut bytes).unwrap().0, 4);
    close(&client, &[&call]);
}

#[test]
fn parent_close_cancels_ready_and_pending_socket_operations() {
    let server = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = server.local_addr().unwrap().port();
    let client = client(3);
    let stream = client
        .start_socket(request(SocketKind::Tcp, "127.0.0.1", port))
        .unwrap();
    let (mut peer, _) = server.accept().unwrap();
    peer.set_read_timeout(Some(Duration::from_secs(4))).unwrap();
    ready(&stream);
    let listener = client
        .start_socket(request(SocketKind::Listener, "127.0.0.1", 0))
        .unwrap();
    ready(&listener);
    let udp = client
        .start_socket(request(SocketKind::Udp, "127.0.0.1", 0))
        .unwrap();
    ready(&udp);
    close(&client, &[&stream, &listener, &udp]);
    assert_eq!(peer.read(&mut [0]).unwrap(), 0);
    for call in [&stream, &listener, &udp] {
        assert_eq!(call.error().unwrap().kind, ErrorKind::Cancelled);
    }
    assert!(
        matches!(client.start_socket(request(SocketKind::Udp, "127.0.0.1", 0)), Err(ref e) if e.kind == ErrorKind::Closed)
    );
}

#[test]
fn tcp_write_deadlines_stop_a_peer_that_never_reads() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let (stop, done) = mpsc::channel();
    let worker = thread::spawn(move || {
        let (peer, _) = listener.accept().unwrap();
        socket2::SockRef::from(&peer)
            .set_recv_buffer_size(8192)
            .unwrap();
        done.recv_timeout(Duration::from_secs(6)).unwrap();
        drop(peer);
    });
    let client = client(1);
    let mut options = request(SocketKind::Tcp, "127.0.0.1", port);
    options.write_timeout_ms = 25;
    let call = client.start_socket(options).unwrap();
    ready(&call);
    let mut failure = None;
    for _ in 0..512 {
        if let Err(e) = call.write_tcp(&[0; 64 * 1024]) {
            failure = Some(e);
            break;
        }
        wait(|| match call.send_finished() {
            Ok(true) => true,
            Ok(false) => false,
            Err(e) => {
                failure = Some(e);
                true
            }
        });
        if failure.is_some() {
            break;
        }
    }
    assert_eq!(
        failure.expect("write must time out").kind,
        ErrorKind::Timeout
    );
    wait(|| call.is_finished());
    stop.send(()).unwrap();
    worker.join().unwrap();
    close(&client, &[&call]);
}

#[test]
fn ipv6_loopback_dual_stack_and_invalid_addresses_are_explicit() {
    let peer = UdpSocket::bind("[::1]:0").unwrap();
    peer.set_read_timeout(Some(Duration::from_secs(4))).unwrap();
    let client = client(1);
    let call = client
        .start_socket(request(SocketKind::Udp, "::1", 0))
        .unwrap();
    assert_eq!(ready(&call).local.host, "::1");
    send_datagram(&call, peer.local_addr().unwrap().into(), b"ipv6");
    let mut bytes = [0; 16];
    let (n, source) = peer.recv_from(&mut bytes).unwrap();
    assert_eq!(&bytes[..n], b"ipv6");
    peer.send_to(b"reply", source).unwrap();
    assert_eq!(receive_datagram(&call).1, b"reply");
    call.cancel();
    wait(|| call.is_finished());
    drop(call);
    wait(|| client.state() == 1);
    let v4 = UdpSocket::bind("127.0.0.1:0").unwrap();
    v4.set_read_timeout(Some(Duration::from_secs(4))).unwrap();
    let mut options = request(SocketKind::Udp, "::", 0);
    options.ipv6_only = false;
    let mut dual = None;
    wait(|| match client.start_socket(options.clone()) {
        Ok(call) => {
            dual = Some(call);
            true
        }
        Err(e) if e.kind == ErrorKind::Limit => false,
        Err(e) => panic!("{e:?}"),
    });
    let dual = dual.unwrap();
    ready(&dual);
    send_datagram(&dual, v4.local_addr().unwrap().into(), b"dual");
    assert_eq!(v4.recv_from(&mut bytes).unwrap().0, 4);
    close(&client, &[&dual]);
    let client = self::client(1);
    for invalid in [
        request(SocketKind::Tcp, "127.0.0.1", 0),
        request(SocketKind::Tcp, "[::1]", 80),
        request(SocketKind::Udp, "bad host", 0),
        SocketRequest {
            open_timeout_ms: 0,
            ..request(SocketKind::Udp, "127.0.0.1", 0)
        },
        SocketRequest {
            maximum_queued_chunks: 65,
            ..request(SocketKind::Udp, "127.0.0.1", 0)
        },
        SocketRequest {
            address: SocketAddress {
                scope_id: 2,
                ..address("127.0.0.1", 0)
            },
            ..request(SocketKind::Udp, "127.0.0.1", 0)
        },
    ] {
        assert!(
            matches!(client.start_socket(invalid), Err(ref e) if e.kind == ErrorKind::InvalidRequest)
        );
    }
    close(&client, &[]);
}

#[test]
fn final_tcp_bytes_are_drained_before_eof_when_peer_closes_during_polling() {
    let server = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = server.local_addr().unwrap().port();
    let (begin, signal) = mpsc::channel();
    let payload = b"last bytes before FIN";
    let worker = thread::spawn(move || {
        for _ in 0..64 {
            let (mut peer, _) = server.accept().unwrap();
            signal.recv_timeout(Duration::from_secs(5)).unwrap();
            peer.write_all(payload).unwrap();
            peer.shutdown(Shutdown::Write).unwrap();
        }
    });
    let client = client(32);
    for _ in 0..64 {
        let call = client
            .start_socket(request(SocketKind::Tcp, "127.0.0.1", port))
            .unwrap();
        ready(&call);
        begin.send(()).unwrap();
        let deadline = Instant::now() + Duration::from_secs(5);
        let mut received = vec![];
        loop {
            assert!(Instant::now() < deadline);
            let mut byte = [0];
            match call.read_tcp(&mut byte).unwrap() {
                Read::Bytes(n) => received.extend_from_slice(&byte[..n]),
                Read::Pending => thread::yield_now(),
                Read::End => break,
            }
        }
        assert_eq!(received, payload);
        call.cancel();
        wait(|| call.is_finished());
    }
    close(&client, &[]);
    worker.join().unwrap();
}
