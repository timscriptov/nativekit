/* Compile/run against the exact packaged GStreamer development headers on each desktop target. */
#include <gst/gst.h>
#include <stddef.h>
#include <stdint.h>
#include <assert.h>
typedef struct { uintptr_t type; int refs,lock; uint32_t flags; void *copy,*dispose,*free; uint32_t private_uint; void *private_ptr; } NkMini;
typedef struct { NkMini mini; void *pool; uint64_t pts,dts,duration,offset,offset_end; } NkBuffer;
typedef struct { void *memory; uint32_t flags; uint8_t *data; size_t size,maximum; void *user[4],*reserved[4]; } NkMap;
int main(void){
    _Static_assert(sizeof(NkMini)==sizeof(GstMiniObject),"GstMiniObject ABI");
    _Static_assert(sizeof(NkMap)==sizeof(GstMapInfo),"GstMapInfo ABI");
    _Static_assert(offsetof(NkMap,data)==offsetof(GstMapInfo,data),"map data ABI");
    _Static_assert(offsetof(NkBuffer,pts)==offsetof(GstBuffer,pts),"buffer PTS ABI");
    _Static_assert(offsetof(NkBuffer,duration)==offsetof(GstBuffer,duration),"buffer duration ABI");
    _Static_assert(sizeof(NkMini)==offsetof(GstMessage,type),"message type ABI");
    assert(GST_STATE_NULL==1&&GST_STATE_PLAYING==4&&GST_FORMAT_TIME==3);
    assert(GST_MESSAGE_EOS==1&&GST_MESSAGE_ERROR==2&&GST_MAP_READ==1);
    return 0;
}
