#ifndef NATIVEKIT_AUDIO_H
#define NATIVEKIT_AUDIO_H
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
/* All metadata is bounded UTF-8 JSON. No Rust allocation crosses this ABI.
 * -2 is a structured error: query/copy error JSON immediately on the same thread.
 * Metadata copy returns required bytes; zero means pending/absent. Re-query if a
 * device refresh changed its size. Valid non-null destinations cover capacity.
 */
uint32_t nk_audio_abi_version(void);
int64_t nk_audio_error_copy_json(uint8_t *destination, uint64_t capacity);
int64_t nk_audio_runtime_create(const uint8_t *json, uint64_t length);
/* Wakeups come from the SDK control worker, NEVER the real-time audio callback.
 * Userdata stays live until runtime_close returns zero (worker joined).
 */
int64_t nk_audio_runtime_set_waker(uint64_t runtime, void (*callback)(void *), void *userdata);
/* 0 opening, 1 ready, 3 closed, 4 failed. */
int64_t nk_audio_runtime_state(uint64_t runtime);
int64_t nk_audio_runtime_now_ns(uint64_t runtime);
int64_t nk_audio_runtime_error_copy_json(uint64_t runtime, uint8_t *destination, uint64_t capacity);
int64_t nk_audio_devices_copy_json(uint64_t runtime, uint8_t *destination, uint64_t capacity);
int64_t nk_audio_devices_refresh(uint64_t runtime);
/* Close cancels streams and awaits OS/control-worker cleanup: -1 pending, 0 joined.
 * Release requires a joined worker and released child handles; absent is idempotent.
 */
int64_t nk_audio_runtime_close(uint64_t runtime);
int64_t nk_audio_runtime_release(uint64_t runtime);
int64_t nk_audio_stream_open(uint64_t runtime, const uint8_t *json, uint64_t length);
/* 0 opening, 1 running, 4 closed, 5 failed. Metadata stays queryable until release. */
int64_t nk_audio_stream_state(uint64_t stream);
int64_t nk_audio_stream_head_copy_json(uint64_t stream, uint8_t *destination, uint64_t capacity);
int64_t nk_audio_stream_stats_copy_json(uint64_t stream, uint8_t *destination, uint64_t capacity);
int64_t nk_audio_stream_close(uint64_t stream);
int64_t nk_audio_stream_finished(uint64_t stream);
int64_t nk_audio_stream_release(uint64_t stream);
/* Interleaved float32. At most 16384 frames/call, capacity in FRAMES, not samples.
 * Buffer contains frames * negotiated channels. Copies input; never borrows it.
 * Return accepted/read frames, zero pending/empty. Writes can accept a prefix.
 * Single logical reader/writer per stream; concurrent host calls are serialized.
 * Input returns contiguous captured frames and reports any preceding loss. Its
 * timestamp is relative to this runtime's monotonic clock, not a wall clock.
 */
int64_t nk_audio_output_write(uint64_t stream, const float *samples, uint64_t frames);
int64_t nk_audio_input_read(uint64_t stream, float *samples, uint64_t frames,
    uint64_t *first_frame, uint64_t *timestamp_ns, uint64_t *skipped_frames);
/* NativeKit's Android host owns these global references through runtime teardown. */
int64_t nk_audio_android_initialize(void *java_vm, void *global_context);
#ifdef __cplusplus
}
#endif
#endif
