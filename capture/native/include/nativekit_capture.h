#ifndef NATIVEKIT_CAPTURE_H
#define NATIVEKIT_CAPTURE_H
#include <stdint.h>
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif
uint32_t nk_capture_abi_version(void);
/* Additive probe. Worker-thread calls: version, flags, cameras, microphones, reserved[4].
 * flags photo1, AAC/M4A2, H264/AAC MP4=4, audio pause8, video pause16, flip32.
 * Device enumeration is current; encoder combinations are proven by a cached real packet/mux probe.
 */
int32_t nk_capture_capabilities(uint64_t out[8]);
/* Exact UTF-8 device/caps/encoder manifest. NULL/0 queries byte count, no terminator. */
int32_t nk_capture_probe_json(uint8_t *out,size_t capacity);
/* kind=0 camera preview, kind=1 microphone/AAC, kind=2 H.264/AAC video. Output paths must not exist. */
uint64_t nk_capture_open(uint32_t kind,const uint8_t *path,size_t length,uint32_t rear,uint32_t rotation);
/* out: duration_ms, peak 0..255, phase (0 opening,1 active,2 paused,3 finished,4 failed,5 cancelled). */
int32_t nk_capture_poll(uint64_t handle,int64_t out[3]);
/* out: width,height,byte_count,serial. 0 means no frame yet, 1 means available. */
int32_t nk_capture_frame_info(uint64_t handle,uint64_t out[4]);
int32_t nk_capture_frame_copy(uint64_t handle,uint64_t serial,uint8_t *out,size_t capacity);
int32_t nk_capture_pause(uint64_t handle,uint32_t paused);
int32_t nk_capture_rotation(uint64_t handle,uint32_t rotation);
void nk_capture_cancel(uint64_t handle);
/* Finish/close wait for worker/device/encoder teardown. Call them on a worker dispatcher. */
typedef int32_t (*nk_capture_clip_result)(void *context,uint64_t duration_ms,const int32_t *waveform,size_t count);
int32_t nk_capture_finish(uint64_t handle,nk_capture_clip_result callback,void *context);
void nk_capture_close(uint64_t handle);
/* handle=0 reads the calling thread's last ABI error. Results are UTF-8 bytes without a terminator. */
int32_t nk_capture_error(uint64_t handle,uint8_t *out,size_t capacity);
/* Callbacks copy their borrowed buffers synchronously; do not unwind or retain pointers. */
typedef int32_t (*nk_capture_image_result)(void *context,const uint8_t *bytes,size_t count);
int32_t nk_capture_jpeg(uint32_t width,uint32_t height,const uint8_t *rgba,size_t length,nk_capture_image_result callback,void *context);
#ifdef __cplusplus
}
#endif
#endif
