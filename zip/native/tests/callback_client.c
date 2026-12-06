#include "nativekit_zip.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

_Static_assert(sizeof(nk_zip_entry_info) == 40, "ZIP metadata ABI layout");
_Static_assert(sizeof(nk_zip_limits) == 56, "ZIP limits ABI layout");
typedef struct { uint8_t bytes[8192]; size_t size; } memory_file;
static int64_t write_bytes(uintptr_t ctx, const uint8_t *bytes, uint64_t count) {
    memory_file *file = (memory_file *)ctx;
    if (count > sizeof(file->bytes) - file->size) return -1;
    memcpy(file->bytes + file->size, bytes, (size_t)count);
    file->size += (size_t)count;
    return (int64_t)count;
}
static int32_t flush_bytes(uintptr_t ctx) { (void)ctx; return 0; }
static int64_t read_bytes(uintptr_t ctx, uint64_t offset, uint8_t *bytes, uint64_t count) {
    memory_file *file = (memory_file *)ctx;
    if (offset >= file->size) return 0;
    if (count > file->size - offset) count = file->size - offset;
    memcpy(bytes, file->bytes + offset, (size_t)count);
    return (int64_t)count;
}
static void check(int32_t status) {
    if (status) { fprintf(stderr, "ZIP error %d: %s\n", status, nk_zip_last_error()); exit(1); }
}
int main(void) {
    assert(nk_zip_abi_version() == 1);
    nk_zip_limits limits = {100, 4096, 1048576, 1048576, 8192, 4096, 4096};
    memory_file file = {{0}, 0};
    nk_zip_sink sink = {(uintptr_t)&file, write_bytes, flush_bytes};
    uint64_t writer = 0;
    check(nk_zip_writer_open(&sink, &limits, &writer));
    const char *name = "folder/file.txt";
    check(nk_zip_writer_start(writer, (const uint8_t *)name, strlen(name), 1));
    const uint8_t message[] = "NativeKit archive from C";
    check(nk_zip_writer_write(writer, message, sizeof(message) - 1));
    check(nk_zip_writer_finish(writer));
    nk_zip_source source = {file.size, (uintptr_t)&file, read_bytes};
    uint64_t reader = 0, count = 0, stream = 0;
    check(nk_zip_reader_open(&source, &limits, &reader));
    check(nk_zip_entry_count(reader, &count)); assert(count == 1);
    nk_zip_entry_info info = {0};
    check(nk_zip_entry_info_get(reader, 0, &info));
    assert(info.size == sizeof(message) - 1 && info.flags == 8 && info.compression == 8);
    uint8_t copied[128] = {0};
    check(nk_zip_entry_name(reader, 0, 0, copied, sizeof(copied)));
    assert(strcmp((const char *)copied, name) == 0);
    check(nk_zip_entry_open(reader, 0, &stream));
    uint8_t output[128]; uint32_t read = 0, verified = 0;
    check(nk_zip_stream_read(stream, output, sizeof(output), &read, &verified));
    assert(read == sizeof(message) - 1 && verified == 0 && memcmp(output, message, read) == 0);
    check(nk_zip_stream_read(stream, output, sizeof(output), &read, &verified));
    assert(read == 0 && verified == 1);
    check(nk_zip_reader_destroy(reader));
    assert(nk_zip_stream_read(stream, output, sizeof(output), &read, &verified) == NK_ZIP_CLOSED);
    check(nk_zip_stream_destroy(stream)); check(nk_zip_reader_destroy(reader));
    puts("PASS ZIP C callback ABI: forward-only Deflate, metadata, read, CRC EOF and owner close");
    return 0;
}
