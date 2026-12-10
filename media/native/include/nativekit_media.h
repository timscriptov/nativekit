#ifndef NATIVEKIT_MEDIA_H
#define NATIVEKIT_MEDIA_H
#include <stdint.h>
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif
/* Internal worker ABI. All successful operations return 0 except JSON copy/size queries.
 * Errors return -1; copy thread-local JSON immediately. No Rust allocation crosses this ABI.
 * Host callbacks never throw/unwind. No call belongs on a hardware audio callback.
 * Different decoders may run concurrently. One decoder rejects concurrent read/seek with Busy.
 * Stop is cooperative; await an active call before destroy/releasing callback userdata.
 */
typedef struct {
    uint64_t size;
    uintptr_t context;
    int64_t (*read_at)(uintptr_t context, uint64_t position, uint8_t *destination, uint64_t length);
} NkMediaSource;
typedef struct { uint64_t frames, position_frames, position_nanos, end; } NkMediaRead;
uint32_t nk_media_abi_version(void);
int64_t nk_media_error_copy_json(uint8_t *output, uint64_t capacity);
int64_t nk_media_decoder_open(const NkMediaSource *, const uint8_t *options_json, uint64_t length, uint64_t *handle);
int64_t nk_media_decoder_info_json(uint64_t handle, uint8_t *output, uint64_t capacity);
int64_t nk_media_decoder_read(uint64_t handle, float *output, uint64_t sample_capacity, NkMediaRead *read);
int64_t nk_media_decoder_seek(uint64_t handle, uint64_t source_frame, uint64_t *actual_frame);
int64_t nk_media_decoder_stop(uint64_t handle);
int64_t nk_media_decoder_destroy(uint64_t handle);
/* Internal encoded-video transport for supplied platform decoders. */
typedef struct {
    uint64_t bytes;
    int64_t pts_nanos, dts_nanos;
    uint64_t duration_nanos, key, end;
} NkMediaVideoPacket;
int64_t nk_media_video_open(const NkMediaSource *, const uint8_t *options_json, uint64_t length, uint64_t *handle);
int64_t nk_media_video_info_json(uint64_t handle, uint8_t *output, uint64_t capacity);
/* Begin one frame read or seek operation budget before pulling its packets. */
int64_t nk_media_video_begin(uint64_t handle);
int64_t nk_media_video_read(uint64_t handle, uint8_t *output, uint64_t capacity, NkMediaVideoPacket *read);
int64_t nk_media_video_seek(uint64_t handle, int64_t nanos, int64_t *actual_nanos);
int64_t nk_media_video_stop(uint64_t handle);
int64_t nk_media_video_destroy(uint64_t handle);
/* Native complete-frame decoder; optional OS codec backend, never encoded packets. */
typedef struct {
    uint64_t bytes;
    int64_t timestamp_nanos;
    uint64_t duration_nanos;
    uint64_t end;
} NkMediaVideoFrameRead;
int64_t nk_media_frame_decoder_open(const NkMediaSource *, const uint8_t *options_json, uint64_t length, uint64_t *handle);
int64_t nk_media_frame_decoder_info_json(uint64_t handle, uint8_t *output, uint64_t capacity);
int64_t nk_media_frame_decoder_read(uint64_t handle, uint8_t *output, uint64_t capacity, NkMediaVideoFrameRead *read);
int64_t nk_media_frame_decoder_seek(uint64_t handle, int64_t nanos, int64_t *actual_nanos);
int64_t nk_media_frame_decoder_stop(uint64_t handle);
int64_t nk_media_frame_decoder_destroy(uint64_t handle);
#ifdef __cplusplus
}
#endif
#endif
