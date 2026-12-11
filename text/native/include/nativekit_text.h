#ifndef NATIVEKIT_TEXT_H
#define NATIVEKIT_TEXT_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
/* All calls belong to the creating thread. IDs are opaque and never reused.
 * Callers own all input/output buffers; no Rust allocation crosses this boundary.
 * Fonts are registered before layouts are created. Destroying an engine destroys its layouts.
 * Coordinates are logical pixels. Caret/cluster offsets are UTF-16 code units snapped to graphemes.
 * affinity: 0 before, 1 after. wrap: 0 none, 1 word-or-glyph, 2 glyph. width=0 is unbounded.
 * Glyph bitmap positions are physical pixels relative to the glyph baseline.
 * Bitmap bytes use straight alpha: coverage8 if color=0, RGBA8 if color=1.
 * For queries pass null pixels/records and zero capacity, allocate the reported size, then call again.
 */
enum NkTextStatus { NK_TEXT_OK=0, NK_TEXT_ERROR=-1, NK_TEXT_INVALID_HANDLE=-2, NK_TEXT_WRONG_THREAD=-3, NK_TEXT_BUFFER_SMALL=-5, NK_TEXT_INVALID_ARGUMENT=-6 };
typedef struct NkTextStyle { float size,line_height,scale,width; uint32_t weight,italic,wrap,reserved; } NkTextStyle;
typedef struct NkTextMetrics { float width,height; uint32_t lines,glyphs,utf16_len,boundaries; } NkTextMetrics;
typedef struct NkTextRect { float x,y,width,height; } NkTextRect;
typedef struct NkTextCaret { uint32_t offset,affinity; float x,y,height; } NkTextCaret;
typedef struct NkTextAttachment { uint32_t index,start,end,reserved; float x,y,width,height; } NkTextAttachment;
typedef struct NkTextGlyph { uint64_t id; float x,y; uint32_t start,end; } NkTextGlyph;
typedef struct NkGlyphInfo { uint32_t width,height; int32_t left,top; uint32_t color,bytes; } NkGlyphInfo;
typedef struct NkTextBitmapInfo { uint32_t width,height; int32_t left,top; uint32_t bytes; } NkTextBitmapInfo;
uint32_t nk_text_abi_version(void);
const char *nk_text_last_error(void);
int32_t nk_text_create(const uint8_t *locale,size_t length,uint64_t *engine);
int32_t nk_text_destroy(uint64_t engine);
int32_t nk_text_add_font(uint64_t engine,const uint8_t *data,size_t length,uint32_t *faces);
int32_t nk_text_layout(uint64_t engine,const uint8_t *text,size_t length,const uint8_t *family,size_t family_length,const NkTextStyle *style,uint64_t *layout);
/* Optional additive ABI1 capabilities. JSON options <=256KiB: fontRuns/attachments; offsets are
 * source UTF16 grapheme boundaries, ranges sorted/nonoverlapping; attachment covers one grapheme. */
int32_t nk_text_layout_options(uint64_t engine,const uint8_t *text,size_t length,const uint8_t *family,size_t family_length,const NkTextStyle *style,const uint8_t *options,size_t options_length,uint64_t *layout);
int32_t nk_text_attachments(uint64_t engine,uint64_t layout,NkTextAttachment *out,size_t capacity,size_t *written);
int32_t nk_text_layout_destroy(uint64_t engine,uint64_t layout);
int32_t nk_text_metrics(uint64_t engine,uint64_t layout,NkTextMetrics *out);
int32_t nk_text_glyphs(uint64_t engine,uint64_t layout,NkTextGlyph *out,size_t capacity,size_t *written);
int32_t nk_text_boundaries(uint64_t engine,uint64_t layout,uint32_t *out,size_t capacity,size_t *written);
int32_t nk_text_caret(uint64_t engine,uint64_t layout,uint32_t offset,uint32_t affinity,NkTextCaret *out);
int32_t nk_text_hit(uint64_t engine,uint64_t layout,float x,float y,NkTextCaret *out);
int32_t nk_text_selection(uint64_t engine,uint64_t layout,uint32_t start,uint32_t end,NkTextRect *out,size_t capacity,size_t *written);
int32_t nk_text_glyph(uint64_t engine,uint64_t glyph,NkGlyphInfo *out,uint8_t *pixels,size_t capacity);
int32_t nk_text_raster(uint64_t engine,uint64_t layout,uint32_t color,uint32_t padding,NkTextBitmapInfo *out,uint8_t *pixels,size_t capacity);
#ifdef __cplusplus
}
#endif
#endif
