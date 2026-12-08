#include "nativekit_media.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
_Static_assert(sizeof(NkMediaRead) == 32, "media read layout");
static unsigned calls;
static int64_t read_source(uintptr_t context, uint64_t position, uint8_t *output, uint64_t count) {
    FILE *file = (FILE *)context;
    if (count > 65536 || fseeko(file, (off_t)position, SEEK_SET)) return -1;
    calls++;
    size_t read = fread(output, 1, (size_t)count, file);
    return ferror(file) ? -1 : (int64_t)read;
}
int main(int argc, char **argv) {
    assert(argc == 2 && nk_media_abi_version() == 1);
    FILE *file = fopen(argv[1], "rb"); assert(file);
    assert(!fseeko(file, 0, SEEK_END)); off_t size = ftello(file); assert(size > 0);
    NkMediaSource source = {(uint64_t)size, (uintptr_t)file, read_source};
    uint64_t handle = 0; assert(!nk_media_decoder_open(&source, NULL, 0, &handle) && handle);
    int64_t length = nk_media_decoder_info_json(handle, NULL, 0); assert(length > 0 && length < 4096);
    char info[4096] = {0}; assert(nk_media_decoder_info_json(handle, (uint8_t *)info, sizeof(info)-1) == length);
    assert(strstr(info, "\"sample_rate\":48000") && strstr(info, "\"channels\":1"));
    float samples[257]; NkMediaRead read; uint64_t total = 0;
    do { assert(!nk_media_decoder_read(handle, samples, 257, &read)); assert(read.frames <= 257 && read.end <= 1);
        assert(read.position_frames == total); total += read.frames;
    } while (!read.end);
    assert(total == 19200);
    uint64_t actual = 0; assert(!nk_media_decoder_seek(handle, 7001, &actual) && actual == 7001);
    assert(!nk_media_decoder_read(handle, samples, 257, &read) && read.position_frames == 7001 && read.frames);
    assert(!nk_media_decoder_stop(handle)); assert(nk_media_decoder_read(handle, samples, 257, &read) == -1);
    char error[4096] = {0}; assert(nk_media_error_copy_json((uint8_t *)error, sizeof(error)-1) > 0); assert(strstr(error, "Cancelled"));
    assert(!nk_media_decoder_destroy(handle)); unsigned closed_calls = calls;
    assert(nk_media_decoder_read(handle, samples, 257, &read) == -1 && calls == closed_calls);
    assert(!fclose(file)); puts("NATIVEKIT_MEDIA_C_ABI_DONE frames=19200 seek=7001 cancelled=true closed=true");
    return 0;
}
