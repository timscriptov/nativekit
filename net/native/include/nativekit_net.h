#ifndef NATIVEKIT_NET_H
#define NATIVEKIT_NET_H
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

/* No caller pointer is retained. Buffers must remain valid for the duration
 * of the call. Handles are process-local, never reused, and thread-safe.
 * -1: pending/backpressure; -2: failure (copy thread-local error immediately).
 * JSON copy: returns required byte length; zero means not available yet.
 * A null destination with zero capacity queries the byte length.
 */
uint32_t nk_net_abi_version(void);
int64_t nk_net_error_copy_json(uint8_t *destination, uint64_t capacity);
int64_t nk_net_client_create(const uint8_t *json, uint64_t length);
/* 0 booting, 1 ready, 2 closing, 3 closed, 4 failed; -2 invalid handle. */
int64_t nk_net_client_state(uint64_t client);
/* Wakeups arrive from the network worker, without SDK locks held. Callback
 * must be thread-safe/nonblocking; userdata remains live until close finishes.
 * Registration does not emit a wakeup. Recheck state after registration.
 */
typedef void (*NkNetWake)(void *userdata);
int64_t nk_net_client_set_waker(uint64_t client, NkNetWake callback, void *userdata);
int64_t nk_net_client_error_copy_json(uint64_t client, uint8_t *destination, uint64_t capacity);
/* Close cancels operations. Poll until zero; -1 means runtime still stopping.
 * Release requires a stopped worker and released child calls. */
int64_t nk_net_client_close(uint64_t client);
int64_t nk_net_client_release(uint64_t client);
/* Optional rejectRedirects=true rejects 301/302/303/307/308 without contacting
 * the target. Default false retains the client's configured redirect policy. */
int64_t nk_net_http_start(uint64_t client, const uint8_t *json, uint64_t length);
int64_t nk_net_http_head_copy_json(uint64_t call, uint8_t *destination, uint64_t capacity);
/* Read returns bytes, zero at EOF, -1 pending, -2 failure.
 * Write returns accepted bytes, -1 backpressure, -2 failure. Maximum 64 KiB.
 */
int64_t nk_net_http_read(uint64_t call, uint8_t *destination, uint64_t capacity);
int64_t nk_net_http_write(uint64_t call, const uint8_t *source, uint64_t length);
int64_t nk_net_http_finish_upload(uint64_t call);
int64_t nk_net_http_cancel(uint64_t call);
/* 1 finished, 0 running, -2 invalid handle. */
int64_t nk_net_http_finished(uint64_t call);
/* Release returns -1 until the task has finished. Releasing an absent handle
 * is idempotent. Cancel and await finished before releasing an active call. */
int64_t nk_net_http_release(uint64_t call);

/* WebSocket requests use ws/wss URLs and optional protocols/headers. Headers
 * controlling the upgrade are SDK-owned. TLS/proxy configuration comes from
 * the parent client. HTTP whole-call/read timeouts do not limit socket lifetime;
 * openTimeoutMs/writeTimeoutMs/closeTimeoutMs are per WebSocket request.
 */
int64_t nk_net_ws_start(uint64_t client, const uint8_t *json, uint64_t length);
/* 0 connecting, 1 open, 2 closing, 3 closed, 4 failed. */
int64_t nk_net_ws_state(uint64_t socket);
int64_t nk_net_ws_head_copy_json(uint64_t socket, uint8_t *destination, uint64_t capacity);
/* Peek: JSON {kind:1 text/2 binary,length:N}, or zero while no message exists.
 * A single logical consumer must pair peek/read. Empty messages have length 0.
 * Read consumes a whole message; undersized buffers fail without consuming it.
 * -1: no message. Check finished/close info to distinguish pending from EOS.
 */
int64_t nk_net_ws_message_info_copy_json(uint64_t socket, uint8_t *destination, uint64_t capacity);
int64_t nk_net_ws_message_read(uint64_t socket, uint8_t *destination, uint64_t capacity);
/* Start returns 0 accepted or -1 busy; accepted input is copied. Poll finished
 * until 1 (flushed) or -2 (failed). One send at a time; don't retry an accepted
 * message. Cancellation can occur after some/all frame bytes have been sent.
 */
int64_t nk_net_ws_send_start(uint64_t socket, uint32_t kind, const uint8_t *source, uint64_t length);
int64_t nk_net_ws_send_finished(uint64_t socket);
/* Portable application close codes: 1000 or 3000..4999. Reason <=123 UTF-8 bytes.
 * Close starts a bounded handshake. Abort drops transport without handshaking.
 */
int64_t nk_net_ws_close(uint64_t socket, uint32_t code, const uint8_t *reason, uint64_t length);
int64_t nk_net_ws_abort(uint64_t socket);
/* wasClean becomes final when finished=1. */
int64_t nk_net_ws_close_info_copy_json(uint64_t socket, uint8_t *destination, uint64_t capacity);
int64_t nk_net_ws_finished(uint64_t socket);
/* Release only after finished. Parent release waits for socket handles too. */
int64_t nk_net_ws_release(uint64_t socket);

/* Raw OS sockets share client ownership/capacity with HTTP/WS. kind is tcp/listener/udp.
 * SocketRequest JSON contains address={host,port,scopeId}, openTimeoutMs/writeTimeoutMs,
 * maximumQueuedChunks, maximumPendingAccepts, maximumDatagramBytes, backlog, noDelay,
 * reuseAddress, ipv6Only and broadcast. Timeouts: 1 ms..24 h; queue: 1..64.
 * Host is unbracketed; port=0 is allowed for binds. No implicit proxy/TLS/retry.
 * Head JSON contains kind/local/peer; query=0 pending, -2 error, positive required size.
 * Cancel then await finished before release. Accepted TCP children survive listener close.
 * Parent release waits for every raw handle. Waker userdata survives client join. */
int64_t nk_net_socket_open(uint64_t client, const uint8_t *json, uint64_t length);
int64_t nk_net_socket_head_copy_json(uint64_t socket, uint8_t *destination, uint64_t capacity);
int64_t nk_net_socket_cancel(uint64_t socket);
int64_t nk_net_socket_finished(uint64_t socket);
int64_t nk_net_socket_release(uint64_t socket);
/* Accept: new owned TCP handle, -1 pending, -2 error. Capacity failure preserves peer. */
int64_t nk_net_tcp_accept(uint64_t listener);
/* TCP read: bytes copied, 0 EOF (or empty buffer), -1 pending, -2 error.
 * Write: bytes accepted, -1 busy, -2 error; await write_finished before next write.
 * Shutdown sends FIN only; await write_finished. Peer reply remains readable. */
int64_t nk_net_tcp_read(uint64_t socket, uint8_t *destination, uint64_t capacity);
int64_t nk_net_tcp_write(uint64_t socket, const uint8_t *source, uint64_t length);
int64_t nk_net_socket_write_finished(uint64_t socket);
int64_t nk_net_tcp_shutdown_output(uint64_t socket);
/* UDP send: 0 accepted, -1 busy, -2 error. Maximum portable datagram is 65507 bytes.
 * Info query/copy: {peer,length,originalLength,truncated}; 0 no packet, -2 error.
 * Read consumes a whole packet, including length=0. -1 pending; short buffer -2
 * preserves packet. Single logical reader must pair metadata and read. */
int64_t nk_net_udp_send(uint64_t socket, const uint8_t *address_json, uint64_t address_length, const uint8_t *source, uint64_t length);
int64_t nk_net_udp_message_info_copy_json(uint64_t socket, uint8_t *destination, uint64_t capacity);
int64_t nk_net_udp_message_read(uint64_t socket, uint8_t *destination, uint64_t capacity);

#ifdef __cplusplus
}
#endif
#endif
