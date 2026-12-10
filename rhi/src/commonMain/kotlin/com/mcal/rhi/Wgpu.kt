package com.mcal.rhi

/** Stable backend identifiers; a platform rejects backends it cannot provide. */
public enum class WgpuBackend(public val id: Int) { Auto(0), Vulkan(1), Metal(2), DirectX12(3), OpenGL(4), WebGPU(5), WebGL2(6), Canvas2D(7) }
public enum class WgpuBrush { Solid, Stroke, Glyph, Glass, Image }
public enum class WgpuFrame { Presented, Retry, Suspended }

public data class WgpuQuad(
    public val bounds: Rect,
    public val color: Int,
    public val brush: WgpuBrush = WgpuBrush.Solid,
    public val radius: Float = 0f,
    public val stroke: Float = 0f,
    public val rotation: Float = 0f,
    public val uv: Rect = Rect(0f,0f,1f,1f),
    public val image: ULong = 0u,
    public val clip: Rect? = null,
)
/** Null acceleration means the driver cannot distinguish hardware from software. */
public data class WgpuCapabilities(public val backend: WgpuBackend, public val renderer: String, public val hardwareAccelerated: Boolean?, public val maxTextureSize: Int)
/** A frame could not fit its visible resources; the owner may reduce media quality and retry. */
public class WgpuResourceLimitException(message: String) : IllegalStateException(message)

public class WgpuException(public val status: Int, message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Window-independent command boundary, implemented by the native and browser hosts. */
public interface WgpuKernel : AutoCloseable {
    public val capabilities: WgpuCapabilities
    public fun resize(width: Int,height: Int,scale: Float=1f)
    public fun upload(image: ULong,width: Int,height: Int,pixels: ByteArray,mask: Boolean=false)
    public fun removeImage(image: ULong)
    public fun render(clearColor: Int,quads: List<WgpuQuad>): WgpuFrame
}

/** Addresses belong to the native host and must never be serialized into saved UI state. */
public data class WgpuSurface(public val kind: Kind, public val display: ULong = 0u, public val window: ULong = 0u, public val screen: Int = 0) {
    public enum class Kind { Offscreen, Xlib, Wayland, Win32, AppKit, UIKit, Android }
}
