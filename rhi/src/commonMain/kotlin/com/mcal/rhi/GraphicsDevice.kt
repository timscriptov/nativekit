package com.mcal.rhi

enum class Backend { VULKAN, OPENGL, METAL, DIRECTX12, WEBGL2, WEBGPU, CANVAS2D }
data class Rect(val x: Float,val y: Float,val width: Float,val height: Float) {
    fun intersect(other: Rect): Rect {val left=maxOf(x,other.x);val top=maxOf(y,other.y);return Rect(left,top,(minOf(x+width,other.x+other.width)-left).coerceAtLeast(0f),(minOf(y+height,other.y+other.height)-top).coerceAtLeast(0f))}
}
data class Capabilities(val backend: Backend,val renderer: String,val hardwareAccelerated: Boolean?,val maxTextureSize: Int)
interface Texture : AutoCloseable {val width: Int;val height: Int}
interface Shader : AutoCloseable
interface Pipeline : AutoCloseable
interface RenderPass {val bounds: Rect}
interface CommandBuffer {
    fun beginPass(pass: RenderPass)
    fun endPass()
    fun submit(command: DrawCommand)
}
sealed interface DrawCommand {
    data class RoundedRect(val bounds: Rect,val radius: Float,val color: Int,val stroke: Float=0f) : DrawCommand
    data class Glass(val bounds: Rect,val radius: Float,val tint: Int) : DrawCommand
    data class Pixels(val source:String,val serial:Long,val width:Int,val height:Int,val rgba:ByteArray,val bounds:Rect,val radius:Float=0f,val sourceRect:Rect?=null,val resource:String?=null,val tint:Int=-1):DrawCommand
    data class Text(val text: String,val x: Float,val y: Float,val size: Float,val color: Int,val emphasized: Boolean=false,val italic:Boolean=false,val monospace:Boolean=false) : DrawCommand
    data class Line(val x1: Float,val y1: Float,val x2: Float,val y2: Float,val width: Float,val color: Int) : DrawCommand
    data class PushClip(val rect: Rect) : DrawCommand
    data object PopClip : DrawCommand
}
interface GraphicsDevice : AutoCloseable {
    val capabilities: Capabilities
    fun resize(width: Int,height: Int,scale: Float=1f)
    fun beginFrame(clearColor: Int): CommandBuffer
    fun present()
    fun measureText(text: String,size: Float,emphasized: Boolean=false,italic:Boolean=false,monospace:Boolean=false): Float
}
data class LiquidGlassStyle(val radius: Float=24f,val tintOpacity: Float=.72f,val refraction: Float=.003f,val highlightPixels: Float=1f)
