#ifndef NATIVEKIT_RUNTIME_H
#define NATIVEKIT_RUNTIME_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
uint32_t nk_runtime_abi_version(void);
/* Resolve exact ABI names from the renderer, text, QR, ZIP, network or audio C headers.
 * Names need not be NUL terminated. Null means the symbol is unavailable.
 * Keep the shared library open while calling the returned function pointer.
 * Apple static hosts retain/export nk_runtime_lookup when linking the archive.
 */
const void *nk_runtime_lookup(const uint8_t *name, size_t length);
#ifdef __cplusplus
}
#endif
#endif
