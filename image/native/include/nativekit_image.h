#ifndef NATIVEKIT_IMAGE_H
#define NATIVEKIT_IMAGE_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
typedef struct nk_image nk_image;
typedef struct nk_image_limits {
    uint64_t max_encoded_bytes;
    uint64_t max_decode_bytes;
    uint32_t max_dimension;
    uint32_t max_frames;
    uint32_t max_frame_duration_ms;
} nk_image_limits;
typedef struct nk_image_info {
    uint32_t width, height;
    uint32_t animated;
    uint32_t format; /* 1 PNG, 2 JPEG, 3 GIF, 4 WebP */
} nk_image_info;
/* Calls on one handle must be serialized. Buffers are borrowed only during each call.
   A frame is complete straight-alpha RGBA8 in row-major order. frame returns 1 at EOF,
   0 on success and a negative status on error; errors do not advance a frame on short buffer.
   Error text is thread-local and copied including its terminating NUL when capacity permits. */
uint32_t nk_image_abi_version(void);
int32_t nk_image_open(const uint8_t *encoded, size_t length, const nk_image_limits *limits, nk_image **out);
int32_t nk_image_get_info(const nk_image *image, nk_image_info *out);
int32_t nk_image_frame(nk_image *image, uint8_t *rgba, size_t capacity, uint32_t *duration_ms);
/* Optional additive ABI1 capability. Old frames stay caller-owned. Calls serialize with frame/close.
   Drops old codec state before rebuilding; a failed reset leaves a terminal handle. */
int32_t nk_image_decoder_reset(nk_image *image);
size_t nk_image_copy_error(char *out, size_t capacity);
int32_t nk_image_close(nk_image *image);
#ifdef __wasm32__
/* Wasm-only scratch allocations: 1..268435456 bytes, 8-byte aligned, zero initialized.
   Returns null on invalid size or allocation failure. Free once with the exact original size. */
uint8_t *nk_image_alloc(size_t length);
int32_t nk_image_free(uint8_t *ptr, size_t length);
#endif
#ifdef __cplusplus
}
#endif
#endif
