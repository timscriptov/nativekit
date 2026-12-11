/* Compile/run against the exact packaged GStreamer development headers on each desktop target. */
#include <gst/gst.h>
#include <stddef.h>
#include <stdint.h>
#include <assert.h>
typedef struct { uintptr_t type; int refs,lock; uint32_t flags; void *copy,*dispose,*free; uint32_t private_uint; void *private_ptr; } NkMini;
typedef struct { NkMini mini; void *pool; uint64_t pts,dts,duration,offset,offset_end; } NkBuffer;
typedef struct { void *memory; uint32_t flags; uint8_t *data; size_t size,maximum; void *user[4],*reserved[4]; } NkMap;
typedef struct { uint32_t type; unsigned long id; void *data; } NkProbePrefix;
int main(void){
    _Static_assert(sizeof(NkMini)==sizeof(GstMiniObject),"GstMiniObject ABI");
    _Static_assert(sizeof(NkMap)==sizeof(GstMapInfo),"GstMapInfo ABI");
    _Static_assert(offsetof(NkMap,data)==offsetof(GstMapInfo,data),"map data ABI");
    _Static_assert(offsetof(NkBuffer,pts)==offsetof(GstBuffer,pts),"buffer PTS ABI");
    _Static_assert(offsetof(NkBuffer,duration)==offsetof(GstBuffer,duration),"buffer duration ABI");
    _Static_assert(sizeof(NkMini)==offsetof(GstMessage,type),"message type ABI");
    _Static_assert(sizeof(GstPadProbeType)==sizeof(uint32_t),"probe enum ABI");
    _Static_assert(sizeof(GstEventType)==sizeof(uint32_t),"event enum ABI");
    _Static_assert(offsetof(NkProbePrefix,id)==offsetof(GstPadProbeInfo,id),"probe id ABI");
    _Static_assert(offsetof(NkProbePrefix,data)==offsetof(GstPadProbeInfo,data),"probe data ABI");
    _Static_assert(sizeof(NkMini)==offsetof(GstEvent,type),"event type ABI");
    assert(GST_PAD_PROBE_TYPE_BUFFER==16&&GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM==64&&GST_PAD_PROBE_OK==1);
    assert(GST_EVENT_SEGMENT==0x460e);
    assert(GST_STATE_NULL==1&&GST_STATE_PLAYING==4&&GST_FORMAT_TIME==3);
    assert(GST_MESSAGE_EOS==1&&GST_MESSAGE_ERROR==2&&GST_MAP_READ==1);
    return 0;
}
