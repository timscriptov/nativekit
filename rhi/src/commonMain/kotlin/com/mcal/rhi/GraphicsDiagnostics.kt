package com.mcal.rhi

/** SDK cache accounting only; these values are not physical VRAM or total process memory. */
public data class GraphicsCacheDiagnostics(
    public val cachedImages: Int,
    public val imageRgbaLogicalBytes: Long,
    public val glyphAtlasPages: Int,
    public val glyphAtlasCpuBytes: Long,
    public val cachedGlyphs: Int,
    public val cachedTextLayouts: Int,
)
/** Optional capability. Snapshot on the device's owning thread. */
public interface GraphicsDiagnostics {
    public fun cacheDiagnostics(): GraphicsCacheDiagnostics
}
