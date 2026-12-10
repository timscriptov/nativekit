#ifndef NATIVEKIT_WEBRTC_H
#define NATIVEKIT_WEBRTC_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
/* ABI 1. UTF-8 inputs and PCM/RGBA inputs are borrowed only during the call.
 * Handles are process-local. Zero cannot reserve a handle/job.
 * Job polling: -1 pending, -2 closed/missing, positive required/copy length.
 * Copies never consume job replies. Cancel then wait for job_release == 1.
 * job_release returns 0 until task destruction is complete; it is idempotent.
 * Event/RTP/PCM/RGBA reads consume only when out != NULL and capacity suffices.
 * Reads return 0 when empty, -2 closed, otherwise required/copied byte length.
 * close/peer_close return jobs which abort+JOIN owned work before success.
 * The executor is process-shared (two parked threads), never per runtime.
 */
uint32_t nk_webrtc_abi_version(void);
uint64_t nk_webrtc_open(const uint8_t *options_json, size_t length);
uint64_t nk_webrtc_request(uint64_t runtime, const uint8_t *json, size_t length);
int64_t nk_webrtc_job_poll(uint64_t job, uint8_t *out, size_t capacity);
void nk_webrtc_job_cancel(uint64_t job);
int32_t nk_webrtc_job_release(uint64_t job);
int64_t nk_webrtc_event(uint64_t runtime, uint64_t peer, uint8_t *out, size_t capacity);
uint64_t nk_webrtc_peer_close(uint64_t runtime, uint64_t peer);
uint64_t nk_webrtc_close(uint64_t runtime);
uint64_t nk_webrtc_write_encoded(uint64_t runtime, uint64_t peer, const uint8_t *track, size_t track_length, const uint8_t *bytes, size_t length, uint64_t duration_nanos);
/* RTP read layout: cumulative dropped packet count u64 LE, then complete RTP packet. */
int64_t nk_webrtc_read_rtp(uint64_t runtime, uint64_t peer, const uint8_t *track, size_t track_length, uint8_t *out, size_t capacity);
uint64_t nk_webrtc_write_audio(uint64_t runtime, uint64_t peer, const uint8_t *track, size_t track_length, const float *pcm, size_t samples, size_t channels);
uint64_t nk_webrtc_write_video(uint64_t runtime, uint64_t peer, const uint8_t *track, size_t track_length, const uint8_t *rgba, size_t length, size_t width, size_t height);
/* PCM read: channels u32, rate u32, monotonic media nanos u64, dropped frames u64,
 * sample count u32, reserved u32, then interleaved Float32 LE samples (all fields LE).
 * Maximum 5760 frames, two channels, 48kHz; no borrowed native memory escapes.
 */
int64_t nk_webrtc_read_audio(uint64_t runtime, uint64_t peer, const uint8_t *track, size_t track_length, uint8_t *out, size_t capacity);
/* RGBA read: width u32, height u32, media nanos u64, then tightly packed RGBA8 (all LE).
 * Latest complete frame only, dimensions at most 1920 each. */
int64_t nk_webrtc_read_video(uint64_t runtime, uint64_t peer, const uint8_t *track, size_t track_length, uint8_t *out, size_t capacity);
#ifdef __cplusplus
}
#endif
#endif
