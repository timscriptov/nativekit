use nativekit_net::ffi::*;
use std::{
    io::{Read, Write},
    net::{Shutdown, TcpStream, UdpSocket},
    ptr, thread,
    time::{Duration, Instant},
};

fn wait(mut predicate: impl FnMut() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(8);
    while !predicate() {
        assert!(Instant::now() < deadline);
        thread::sleep(Duration::from_millis(1));
    }
}
fn json(mut copy: impl FnMut(*mut u8, u64) -> i64) -> serde_json::Value {
    let n = copy(ptr::null_mut(), 0);
    assert!((1..=65536).contains(&n));
    let mut bytes = vec![0; n as usize];
    assert_eq!(copy(bytes.as_mut_ptr(), n as u64), n);
    serde_json::from_slice(&bytes).unwrap()
}
fn error() -> serde_json::Value {
    json(|p, n| unsafe { nk_net_error_copy_json(p, n) })
}
fn client(maximum: usize) -> u64 {
    let bytes =
        serde_json::to_vec(&serde_json::json!({"systemProxy":false,"maximumCalls":maximum}))
            .unwrap();
    let client = unsafe { nk_net_client_create(bytes.as_ptr(), bytes.len() as u64) };
    assert!(client > 0);
    wait(|| nk_net_client_state(client as u64) != 0);
    assert_eq!(nk_net_client_state(client as u64), 1);
    client as u64
}
fn open(client: u64, kind: &str, limit: usize) -> u64 {
    let bytes = serde_json::to_vec(&serde_json::json!({"kind":kind,"address":{"host":"127.0.0.1","port":0},"maximumDatagramBytes":limit})).unwrap();
    let id = unsafe { nk_net_socket_open(client, bytes.as_ptr(), bytes.len() as u64) };
    assert!(id > 0, "{:?}", error());
    wait(|| unsafe { nk_net_socket_head_copy_json(id as u64, ptr::null_mut(), 0) } != 0);
    id as u64
}
fn head(id: u64) -> serde_json::Value {
    json(|p, n| unsafe { nk_net_socket_head_copy_json(id, p, n) })
}
fn release(id: u64) {
    assert_eq!(nk_net_socket_cancel(id), 0);
    wait(|| nk_net_socket_finished(id) == 1);
    assert_eq!(nk_net_socket_release(id), 0);
    assert_eq!(nk_net_socket_release(id), 0);
}
fn close(client: u64) {
    wait(|| nk_net_client_close(client) == 0);
    assert_eq!(nk_net_client_release(client), 0);
}

#[test]
fn tcp_accept_byte_stream_and_half_close_use_owned_handles() {
    let client = client(3);
    let listener = open(client, "listener", 65507);
    let address = head(listener);
    let port = address["local"]["port"].as_u64().unwrap() as u16;
    let mut peer = TcpStream::connect(("127.0.0.1", port)).unwrap();
    peer.set_read_timeout(Some(Duration::from_secs(4))).unwrap();
    peer.write_all(b"hello").unwrap();
    peer.shutdown(Shutdown::Write).unwrap();
    let mut socket = 0;
    wait(|| {
        let n = nk_net_tcp_accept(listener);
        assert!(n > 0 || n == -1, "{:?}", error());
        if n > 0 {
            socket = n as u64;
            true
        } else {
            false
        }
    });
    wait(|| unsafe { nk_net_socket_head_copy_json(socket, ptr::null_mut(), 0) } > 0);
    assert_eq!(head(socket)["local"]["port"], port);
    assert_eq!(head(socket)["kind"], "tcp");
    let mut received = vec![];
    let mut buffer = [0; 2];
    wait(
        || match unsafe { nk_net_tcp_read(socket, buffer.as_mut_ptr(), 2) } {
            -1 => false,
            0 => true,
            n if n > 0 => {
                received.extend_from_slice(&buffer[..n as usize]);
                false
            }
            _ => panic!("{:?}", error()),
        },
    );
    assert_eq!(received, b"hello");
    assert_eq!(unsafe { nk_net_tcp_write(socket, b"reply".as_ptr(), 5) }, 5);
    wait(|| nk_net_socket_write_finished(socket) == 1);
    wait(|| nk_net_tcp_shutdown_output(socket) == 0);
    wait(|| nk_net_socket_write_finished(socket) == 1);
    let mut reply = vec![];
    peer.read_to_end(&mut reply).unwrap();
    assert_eq!(reply, b"reply");
    wait(|| nk_net_socket_finished(socket) == 1);
    release(socket);
    release(listener);
    close(client);
}

#[test]
fn udp_metadata_and_short_buffers_preserve_empty_and_truncated_packets() {
    let client = client(1);
    let socket = open(client, "udp", 3);
    let address = head(socket);
    let peer = UdpSocket::bind("127.0.0.1:0").unwrap();
    peer.set_read_timeout(Some(Duration::from_secs(4))).unwrap();
    let local = (
        "127.0.0.1",
        address["local"]["port"].as_u64().unwrap() as u16,
    );
    for data in [&[][..], &[0, 255, 1, 7, 8][..]] {
        peer.send_to(data, local).unwrap();
        wait(|| unsafe { nk_net_udp_message_info_copy_json(socket, ptr::null_mut(), 0) } > 0);
        let info = json(|p, n| unsafe { nk_net_udp_message_info_copy_json(socket, p, n) });
        assert_eq!(info["length"], data.len().min(3));
        assert_eq!(info["originalLength"], data.len());
        assert_eq!(info["truncated"], data.len() > 3);
        if !data.is_empty() {
            assert_eq!(
                unsafe { nk_net_udp_message_read(socket, [0].as_mut_ptr(), 1) },
                -2
            );
            assert_eq!(error()["kind"], "limit");
            assert_eq!(
                json(|p, n| unsafe { nk_net_udp_message_info_copy_json(socket, p, n) }),
                info
            );
        }
        let mut bytes = vec![0; data.len().min(3)];
        assert_eq!(
            unsafe { nk_net_udp_message_read(socket, bytes.as_mut_ptr(), bytes.len() as u64) },
            bytes.len() as i64
        );
        assert_eq!(bytes, &data[..bytes.len()]);
    }
    let destination = serde_json::to_vec(
        &serde_json::json!({"host":"127.0.0.1","port":peer.local_addr().unwrap().port()}),
    )
    .unwrap();
    assert_eq!(
        unsafe {
            nk_net_udp_send(
                socket,
                destination.as_ptr(),
                destination.len() as u64,
                ptr::null(),
                0,
            )
        },
        0
    );
    wait(|| nk_net_socket_write_finished(socket) == 1);
    assert_eq!(peer.recv_from(&mut [0; 1]).unwrap().0, 0);
    release(socket);
    close(client);
}

#[test]
fn raw_abi_rejects_bad_buffers_wrong_kinds_and_preserves_parent_ownership() {
    let client = client(2);
    let udp = open(client, "udp", 65507);
    let listener = open(client, "listener", 65507);
    assert_eq!(unsafe { nk_net_tcp_read(udp, [0].as_mut_ptr(), 1) }, -2);
    assert_eq!(error()["kind"], "invalidRequest");
    assert_eq!(nk_net_socket_write_finished(listener), -2);
    assert_eq!(error()["kind"], "invalidRequest");
    assert_eq!(unsafe { nk_net_socket_open(client, ptr::null(), 1) }, -2);
    assert_eq!(unsafe { nk_net_tcp_read(udp, ptr::null_mut(), 1) }, -2);
    assert_eq!(
        unsafe { nk_net_udp_message_read(udp, ptr::null_mut(), 1) },
        -2
    );
    assert_eq!(
        unsafe { nk_net_udp_message_read(udp, ptr::null_mut(), u64::MAX) },
        -2
    );
    assert_eq!(nk_net_client_release(client), -1);
    wait(|| nk_net_client_close(client) == 0);
    assert_eq!(nk_net_client_release(client), -1);
    assert_eq!(nk_net_socket_finished(udp), 1);
    assert_eq!(nk_net_socket_finished(listener), 1);
    release(udp);
    release(listener);
    assert_eq!(nk_net_client_release(client), 0);
    assert_eq!(nk_net_socket_finished(udp), -2);
    assert_eq!(error()["kind"], "closed");
}

#[test]
fn accept_capacity_failure_leaves_the_peer_queued_and_reuses_released_slots() {
    let client = client(2);
    let listener = open(client, "listener", 65507);
    let udp = open(client, "udp", 65507);
    let port = head(listener)["local"]["port"].as_u64().unwrap() as u16;
    let mut peer = TcpStream::connect(("127.0.0.1", port)).unwrap();
    peer.write_all(b"saved").unwrap();
    assert_eq!(nk_net_tcp_accept(listener), -2);
    assert_eq!(error()["kind"], "limit");
    release(udp);
    let mut accepted = 0;
    wait(|| {
        let n = nk_net_tcp_accept(listener);
        assert!(n > 0 || n == -1, "{:?}", error());
        if n > 0 {
            accepted = n as u64;
            true
        } else {
            false
        }
    });
    wait(|| unsafe { nk_net_socket_head_copy_json(accepted, ptr::null_mut(), 0) } > 0);
    let mut bytes = [0; 5];
    wait(|| unsafe { nk_net_tcp_read(accepted, bytes.as_mut_ptr(), 5) } == 5);
    assert_eq!(&bytes, b"saved");
    release(listener);
    release(accepted);
    close(client);
}
