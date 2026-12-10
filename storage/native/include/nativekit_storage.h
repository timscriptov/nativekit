#ifndef NATIVEKIT_STORAGE_H
#define NATIVEKIT_STORAGE_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
/* ABI 1. UTF-8 service<=128/key<=256 bytes, secret<=2048. Buffers must not alias.
 * 0 success, 1 missing, 2 unsupported, 3 unavailable, 4 locked/access denied,
 * 5 permission denied, 6 corrupt/ambiguous, 7 invalid/limit, 8 platform/panic.
 * Diagnostic is thread-local, bounded, and never contains caller secret bytes.
 */
uint32_t nk_storage_secret_abi_version(void);
uint32_t nk_storage_secret_backend(void);
int32_t nk_storage_secret_get(const uint8_t*,size_t,const uint8_t*,size_t,uint8_t*,size_t,size_t*);
int32_t nk_storage_secret_set(const uint8_t*,size_t,const uint8_t*,size_t,const uint8_t*,size_t);
int32_t nk_storage_secret_delete(const uint8_t*,size_t,const uint8_t*,size_t);
size_t nk_storage_secret_copy_error(uint8_t*,size_t);
#ifdef __cplusplus
}
#endif
#endif
