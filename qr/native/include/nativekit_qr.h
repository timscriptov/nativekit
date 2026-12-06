#ifndef NATIVEKIT_QR_H
#define NATIVEKIT_QR_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
/* ABI 1. IDs are never reused. Each decoder serializes calls and can move between workers.
 * Synchronize a decode/info/copy sequence externally if several callers share one ID.
 * Encoding is stateless. All buffers belong to the caller,
 * remain valid for the duration of a call, and must not overlap. No Rust allocation
 * crosses the boundary. last_error is thread-local and valid until the next QR call.
 * mode: 0 UTF-8 text, 1 binary. correction: 0 Low, 1 Medium, 2 Quartile, 3 High.
 * Modules are row-major 0/1 bytes without a quiet zone. Maximum size is 177*177.
 * Passing null modules and zero capacity queries required cells without copying.
 * Image channels: 1 luma8, 4 straight RGBA8. Stride is measured in bytes.
 * Images are limited to 16384 per edge and 16777216 pixels. At most 64 results
 * are retained. Results last until the next decode, including a failed decode.
 * Result payloads are bytes; validate UTF-8 separately if text is required.
 * Corners contain four (x,y) pairs in source image pixels. Copy payloads before reuse.
 * Destroy waits for the current decoder operation. Stop all callers before unloading a library.
 */
enum NkQrStatus {
    NK_QR_OK=0, NK_QR_ERROR=-1, NK_QR_INVALID_HANDLE=-2,
    NK_QR_BUFFER_SMALL=-5, NK_QR_INVALID_ARGUMENT=-6
};
typedef struct NkQrCodeInfo { uint32_t size,cells; } NkQrCodeInfo;
typedef struct NkQrResultInfo { uint32_t bytes,reserved; int32_t corners[8]; } NkQrResultInfo;
uint32_t nk_qr_abi_version(void);
const char *nk_qr_last_error(void);
int32_t nk_qr_encode(const uint8_t *data,size_t length,uint32_t mode,uint32_t correction,NkQrCodeInfo *out,uint8_t *modules,size_t capacity);
int32_t nk_qr_decoder_create(uint64_t *out);
int32_t nk_qr_decoder_destroy(uint64_t decoder);
int32_t nk_qr_decode(uint64_t decoder,uint32_t width,uint32_t height,size_t stride,uint32_t channels,const uint8_t *pixels,size_t length,uint32_t *count);
int32_t nk_qr_result_info(uint64_t decoder,uint32_t index,NkQrResultInfo *out);
int32_t nk_qr_result_copy(uint64_t decoder,uint32_t index,uint8_t *out,size_t capacity);
#ifdef __cplusplus
}
#endif
#endif
