@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.rhi

import kotlinx.cinterop.*

private typealias Create = CFunction<(COpaquePointer?,UInt,UInt,Float,UInt,UInt,CPointer<ULongVar>)->Int>
private typealias Destroy = CFunction<(ULong)->Int>
private typealias Resize = CFunction<(ULong,UInt,UInt,Float)->Int>
private typealias Attach = CFunction<(ULong,COpaquePointer)->Int>
private typealias Upload = CFunction<(ULong,ULong,UInt,UInt,UInt,CPointer<ByteVar>,ULong)->Int>
private typealias Remove = CFunction<(ULong,ULong)->Int>
private typealias Render = CFunction<(ULong,UInt,COpaquePointer?,ULong)->Int>
private typealias Info = CFunction<(ULong,CPointer<UIntVar>,CPointer<ByteVar>?,ULong)->Int>
private typealias Read = CFunction<(ULong,CPointer<ByteVar>?,ULong,CPointer<ULongVar>)->Int>

private class Api(val library: WgpuLibrary) {
    val version = library.symbol("nk_renderer_abi_version").reinterpret<CFunction<()->UInt>>()
    val error = library.symbol("nk_renderer_last_error").reinterpret<CFunction<()->CPointer<ByteVar>?>>()
    val create = library.symbol("nk_renderer_create").reinterpret<Create>()
    val destroy = library.symbol("nk_renderer_destroy").reinterpret<Destroy>()
    val resize = library.symbol("nk_renderer_resize").reinterpret<Resize>()
    val attach = library.symbol("nk_renderer_attach").reinterpret<Attach>()
    val detach = library.symbol("nk_renderer_detach").reinterpret<Destroy>()
    val upload = library.symbol("nk_renderer_upload").reinterpret<Upload>()
    val remove = library.symbol("nk_renderer_remove_image").reinterpret<Remove>()
    val render = library.symbol("nk_renderer_render").reinterpret<Render>()
    val info = library.symbol("nk_renderer_info").reinterpret<Info>()
    val read = library.symbol("nk_renderer_read_pixels").reinterpret<Read>()
    fun failure(status: Int): WgpuException = WgpuException(status,error()?.toKString() ?: "wgpu operation failed ($status)")
    fun check(status: Int) { if (status != 0) throw failure(status) }
}

/** A direct Kotlin/Native boundary to the Rust renderer, with no JVM or C++ bridge.
 * All operations, including close, belong to the creating thread.
 * The host supplies the packaged native library, or links it into the Apple executable.
 */
public class NativeWgpuContext private constructor(private val api: Api, private val handle: ULong, override val capabilities: WgpuCapabilities) : WgpuKernel {
    private var closed = false
    private fun alive() { check(!closed) { "wgpu context is closed" } }

    override fun resize(width: Int,height: Int,scale: Float) {
        alive();require(width >= 0 && height >= 0 && scale.isFinite() && scale > 0f)
        api.check(api.resize(handle,width.toUInt(),height.toUInt(),scale))
    }
    public fun attach(surface: WgpuSurface): Unit = memScoped {
        alive();api.check(api.attach(handle,descriptor(surface)))
    }
    public fun detach() { alive();api.check(api.detach(handle)) }

    /** RGBA is straight alpha; mask=true supplies one coverage byte per pixel. */
    override fun upload(image: ULong,width: Int,height: Int,pixels: ByteArray,mask: Boolean) {
        alive();require(image != 0uL && width > 0 && height > 0)
        val channels = if(mask)1 else 4
        require(width.toLong()*height <= Int.MAX_VALUE/channels && pixels.size.toLong() == width.toLong()*height*channels)
        pixels.usePinned { api.check(api.upload(handle,image,width.toUInt(),height.toUInt(),if(mask)1u else 0u,it.addressOf(0),pixels.size.toULong())) }
    }
    override fun removeImage(image: ULong) { alive();api.check(api.remove(handle,image)) }

    override fun render(clearColor: Int,quads: List<WgpuQuad>): WgpuFrame = memScoped {
        alive();require(quads.size <= 100_000)
        val records = if(quads.isEmpty())null else allocArray<ULongVar>(quads.size*12)
        for((index,quad) in quads.withIndex()) {
            val record = (records!! + index*12)!!
            val floats = record.reinterpret<FloatVar>()
            fun rect(offset: Int,value: Rect) {
                floats[offset]=value.x;floats[offset+1]=value.y;floats[offset+2]=value.width;floats[offset+3]=value.height
            }
            rect(0,quad.bounds)
            floats[4]=(quad.color ushr 16 and 255)/255f
            floats[5]=(quad.color ushr 8 and 255)/255f
            floats[6]=(quad.color and 255)/255f
            floats[7]=(quad.color ushr 24)/255f
            rect(8,quad.uv)
            floats[12]=quad.radius;floats[13]=quad.stroke;floats[14]=quad.brush.ordinal.toFloat();floats[15]=quad.rotation
            record[8]=quad.image
            rect(18,quad.clip ?: Rect(0f,0f,0f,0f))
            val flags = record.reinterpret<UIntVar>()
            flags[22]=if(quad.clip==null)0u else 1u;flags[23]=0u
        }
        when(val status=api.render(handle,clearColor.toUInt(),records,quads.size.toULong())) {
            0 -> WgpuFrame.Presented
            1 -> WgpuFrame.Retry
            2 -> WgpuFrame.Suspended
            else -> throw api.failure(status)
        }
    }

    /** Tightly packed premultiplied RGBA pixels, intended for screenshots and diagnostics. */
    public fun readPixels(): ByteArray = memScoped {
        alive()
        val size=alloc<ULongVar>();size.value=0u
        api.check(api.read(handle,null,0u,size.ptr))
        require(size.value in 1uL..Int.MAX_VALUE.toULong()) { "Readback exceeds Kotlin array limits" }
        val pixels=ByteArray(size.value.toInt())
        pixels.usePinned { api.check(api.read(handle,it.addressOf(0),pixels.size.toULong(),size.ptr)) }
        check(size.value==pixels.size.toULong())
        pixels
    }
    override fun close() {
        if(closed)return
        val status=api.destroy(handle)
        val failure=if(status==0)null else api.failure(status)
        // A wrong-thread call leaves the Rust owner alive; keep its code loaded for the real owner.
        if(status != -3) {
            closed=true
            try { api.library.close() } catch(error: Throwable) {
                if(failure==null)throw error else failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }
    public companion object {
        public fun open(width: Int,height: Int,scale: Float = 1f,surface: WgpuSurface = WgpuSurface(WgpuSurface.Kind.Offscreen),backend: WgpuBackend = WgpuBackend.Auto,software: Boolean = false,libraryPath: String? = null): NativeWgpuContext {
            require(width > 0 && height > 0 && scale.isFinite() && scale > 0f)
            if (backend == WgpuBackend.WebGPU || backend == WgpuBackend.WebGL2 || backend == WgpuBackend.Canvas2D)
                throw WgpuException(-6, "Browser rendering backends are unavailable on native platforms")
            check(sizeOf<COpaquePointerVar>() == 8L) { "NativeKit currently targets 64-bit native platforms" }
            val library=openWgpuLibrary(libraryPath)
            var api:Api?=null;var handle=0uL
            try {
                val calls=Api(library);api=calls
                check(calls.version()==1u) { "Unsupported native renderer ABI" }
                handle=memScoped {
                    val out=alloc<ULongVar>();out.value=0u
                    calls.check(calls.create(descriptor(surface),width.toUInt(),height.toUInt(),scale,backend.id.toUInt(),if(software)1u else 0u,out.ptr))
                    out.value
                }
                val capabilities=memScoped {
                    val info=allocArray<UIntVar>(4)
                    calls.check(calls.info(handle,info,null,0u))
                    require(info[3] in 1u..1_048_576u)
                    val name=allocArray<ByteVar>(info[3].toInt())
                    calls.check(calls.info(handle,info,name,info[3].toULong()))
                    WgpuCapabilities(WgpuBackend.entries.first { it.id==info[0].toInt() },name.readBytes(info[3].toInt()-1).decodeToString(),if (info[1] == 1u) true else null,info[2].toInt())
                }
                return NativeWgpuContext(calls,handle,capabilities)
            } catch(error: Throwable) {
                if(handle != 0uL)try { api!!.check(api.destroy(handle)) } catch(cleanup: Throwable) { error.addSuppressed(cleanup) }
                try { library.close() } catch(cleanup: Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
        }
    }
}

private fun MemScope.descriptor(surface: WgpuSurface): COpaquePointer {
    val buffer=allocArray<ULongVar>(4)
    val fields=buffer.reinterpret<UIntVar>()
    fields[0]=surface.kind.ordinal.toUInt();fields[1]=0u
    buffer[1]=surface.display;buffer[2]=surface.window
    buffer.reinterpret<IntVar>()[6]=surface.screen;fields[7]=0u
    return buffer
}
