#ifndef NATIVEKIT_ZIP_H
#define NATIVEKIT_ZIP_H
#include <stdint.h>
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif
/* CPU ABI, callable on worker threads. Callbacks must not re-enter this archive.
 * Source context/storage must stay alive until reader_destroy returns; that
 * closes every child stream and waits for active callbacks. Sink context must
 * live until writer_finish/destroy returns. Neither context is freed by Rust.
 * Callbacks return bytes processed (partial is allowed), negative on failure;
 * flush returns zero on success. Never unwind a foreign exception through Rust.
 * One callback block is at most 65536 bytes. No whole-file buffer is required.
 * Concurrent operations serialize per archive. Destroy/finish is terminal.
 */
typedef struct { uint64_t size; uintptr_t context; int64_t (*read_at)(uintptr_t, uint64_t, uint8_t *, uint64_t); } nk_zip_source;
typedef struct { uintptr_t context; int64_t (*write)(uintptr_t, const uint8_t *, uint64_t); int32_t (*flush)(uintptr_t); } nk_zip_sink;
typedef struct {
    uint64_t entries, name_bytes, retained_names_bytes, metadata_read_bytes;
    uint64_t archive_bytes, entry_bytes, total_bytes;
} nk_zip_limits;
typedef struct {
    uint64_t size, compressed_size;
    uint32_t crc32, compression, flags, name_bytes, safe_name_bytes, reserved;
} nk_zip_entry_info;
enum { NK_ZIP_OK = 0, NK_ZIP_INVALID_ARGUMENT = -1, NK_ZIP_CLOSED = -2,
       NK_ZIP_IO = -3, NK_ZIP_FORMAT = -4, NK_ZIP_LIMIT = -5,
       NK_ZIP_UNSUPPORTED = -6, NK_ZIP_PANIC = -127 };
uint32_t nk_zip_abi_version(void);
/* Thread-local, valid until the next operation on the calling thread. */
const char *nk_zip_last_error(void);
/* Null limits select defaults. Descriptors are copied during open. */
int32_t nk_zip_reader_open(const nk_zip_source *, const nk_zip_limits *, uint64_t *);
int32_t nk_zip_reader_destroy(uint64_t);
int32_t nk_zip_entry_count(uint64_t, uint64_t *);
int32_t nk_zip_entry_info_get(uint64_t, uint64_t, nk_zip_entry_info *);
int32_t nk_zip_entry_name(uint64_t, uint64_t, uint32_t safe, uint8_t *, uint64_t capacity);
int32_t nk_zip_entry_open(uint64_t, uint64_t, uint64_t *);
/* Read 1..65536 bytes. Zero returned bytes means verified EOF; partial reads
 * are never verified. A failed read is terminal. Empty buffers are rejected. */
int32_t nk_zip_stream_read(uint64_t, uint8_t *, uint64_t, uint32_t *read, uint32_t *verified);
int32_t nk_zip_stream_destroy(uint64_t);
int32_t nk_zip_writer_open(const nk_zip_sink *, const nk_zip_limits *, uint64_t *);
/* kind: 0 = stored file, 1 = deflated file, 2 = directory. */
int32_t nk_zip_writer_start(uint64_t, const uint8_t *name, uint64_t length, uint32_t kind);
int32_t nk_zip_writer_write(uint64_t, const uint8_t *, uint64_t length);
/* Finish writes the central directory and flushes; success is required before
 * treating output as an archive. Destroy drops the prefix without finalizing;
 * the host deletes or rolls back that prefix according to its IO policy. */
int32_t nk_zip_writer_finish(uint64_t);
int32_t nk_zip_writer_destroy(uint64_t);
#ifdef __cplusplus
}
#endif
#endif
