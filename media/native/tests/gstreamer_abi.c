/* Verify the public layouts used by the optional dynamic Linux adapter. */
#include <stddef.h>
#include <gst/gst.h>
#include <gst/video/video-color.h>
_Static_assert(sizeof(void *) == 8, "64-bit Linux targets");
_Static_assert(sizeof(GstMiniObject) == 64, "GstMiniObject layout");
_Static_assert(sizeof(GstBuffer) == 112, "GstBuffer layout");
_Static_assert(offsetof(GstBuffer, pts) == 72, "GstBuffer pts");
_Static_assert(sizeof(GstMapInfo) == 104, "GstMapInfo layout");
_Static_assert(offsetof(GstMapInfo, data) == 16, "GstMapInfo data");
_Static_assert(GST_BUFFER_FLAG_DELTA_UNIT == (1 << 13), "Delta-unit flag");
_Static_assert(sizeof(GstVideoColorimetry) == 16, "Colorimetry layout");
_Static_assert(sizeof(GValueArray) == 24, "GValueArray layout");
_Static_assert(offsetof(GValueArray, values) == 8, "GValueArray values");
_Static_assert(offsetof(GValueArray, n_prealloced) == 16, "GValueArray allocation count");
int main(void) { return 0; }
