@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.ui.semantics

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.text.TextRange
import kotlinx.cinterop.*
import kotlinx.serialization.json.*

private typealias Create = CFunction<(ULong,ULong,ULong,CPointer<ByteVar>?,ULong,CPointer<ULongVar>)->Int>
private typealias Update = CFunction<(ULong,CPointer<ByteVar>?,ULong,Float,Float,Float,Float,Float,UInt)->Int>
private typealias Poll = CFunction<(ULong,CPointer<ByteVar>?,ULong,CPointer<ULongVar>)->Int>

/**
 * Real UIA/AT-SPI/NSAccessibility/UIKit adapter. Construct, publish, poll and close on the host
 * UI dispatcher. Native callbacks enqueue requests and never call Kotlin from an OS thread.
 * Close before releasing the HWND/NSView/UIView; Windows attachment precedes first window show.
 */
public class NativeUiAccessibilityBridge private constructor(
    private val windowId: Long,
    private val generation: Long,
    private val handle: ULong,
    private val updateNative: CPointer<Update>,
    private val pollNative: CPointer<Poll>,
    private val dispose: CPointer<CFunction<(ULong)->Int>>,
    private val error: CPointer<CFunction<()->CPointer<ByteVar>?>>,
) : UiAccessibilityBridge {
    private var closed = false
    private var action: ((UiAccessibilityRequest) -> Boolean)? = null
    private var bounds = UiRect(0f,0f,0f,0f)
    private var scale = 1f
    private var focused = true
    private var screenOriginKnown = true
    private var lastSnapshot: String? = null
    private var metricsChanged = true
    private fun checkStatus(status: Int) { if(status!=0) throw IllegalStateException("Accessibility error $status: ${error()?.toKString() ?: "native failure"}") }

    /** Native screen client origin + logical client dimensions. Apple coordinate scale is 1. */
    public fun setWindowMetrics(bounds: UiRect, coordinateScale: Float = 1f, focused: Boolean = true, screenOriginKnown: Boolean = true) {
        check(!closed) { "Accessibility bridge is closed" }
        require(listOf(bounds.x,bounds.y,bounds.width,bounds.height,coordinateScale).all { it.isFinite() } && bounds.width>=0 && bounds.height>=0 && coordinateScale in .25f..8f)
        if(this.bounds!=bounds || scale!=coordinateScale || this.focused!=focused || this.screenOriginKnown!=screenOriginKnown) metricsChanged=true
        this.bounds=bounds;scale=coordinateScale;this.focused=focused;this.screenOriginKnown=screenOriginKnown
    }

    override fun update(nodes: List<UiSemantics>, onAction: (UiAccessibilityRequest) -> Boolean) {
        check(!closed) { "Accessibility bridge is closed" }
        val snapshot=nodes.encodeAccessibilitySnapshot()
        if(snapshot!=lastSnapshot || metricsChanged) {
            val bytes=snapshot.encodeToByteArray()
            bytes.usePinned { checkStatus(updateNative(handle,it.addressOf(0),bytes.size.toULong(),bounds.x,bounds.y,bounds.width,bounds.height,scale,(if(focused)1u else 0u) or (if(screenOriginKnown)0u else 2u))) }
            lastSnapshot=snapshot;metricsChanged=false
        }
        action=onAction
    }

    /** Poll once per UI event-loop turn, including idle turns while assistive technology is active. */
    public fun pollActions(): Int = memScoped {
        if(closed)return@memScoped 0
        val count=alloc<ULongVar>();count.value=0u
        checkStatus(pollNative(handle,null,0u,count.ptr))
        var payload:ByteArray?=null
        repeat(4) {
            if(payload==null) {
                check(count.value<=2_100_000uL) { "Accessibility action queue exceeds its limit" }
                val bytes=ByteArray(count.value.toInt())
                val status=bytes.usePinned { pollNative(handle,it.addressOf(0),bytes.size.toULong(),count.ptr) }
                if(status!=-5) {checkStatus(status);payload=bytes.copyOf(count.value.toInt())}
            }
        }
        val bytes=payload ?: return@memScoped 0
        var performed=0
        for(element in Json.parseToJsonElement(bytes.decodeToString()).jsonArray) {
            val request=element.jsonObject
            if(request.getValue("windowId").jsonPrimitive.long!=windowId || request.getValue("generation").jsonPrimitive.long!=generation)continue
            val kind=UiAccessibilityAction.entries.firstOrNull { it.name==request.getValue("action").jsonPrimitive.content } ?: continue
            val anchor=request["anchor"]?.jsonPrimitive?.intOrNull
            val caret=request["caret"]?.jsonPrimitive?.intOrNull
            val value=request["value"]?.jsonPrimitive?.floatOrNull
            if(action?.invoke(UiAccessibilityRequest(request.getValue("key").jsonPrimitive.content,kind,
                request["text"]?.jsonPrimitive?.content,if(anchor!=null&&caret!=null)TextRange(anchor,caret)else null,value,
                request["affinity"]?.jsonPrimitive?.content?.let { name -> com.mcal.text.CaretAffinity.entries.firstOrNull { it.name==name } }))==true)performed++
        }
        performed
    }

    override fun close() {
        if(closed)return
        checkStatus(dispose(handle))
        closed=true;action=null;lastSnapshot=null
    }

    public companion object {
        /** The code library is process-pinned for safe late OS COM/AX reference releases. */
        public fun open(nativeView: ULong, windowId: Long, generation: Long, title: String = "", libraryPath: String? = null): NativeUiAccessibilityBridge = memScoped {
            require(windowId>0&&generation>0)
            val version=a11ySymbol(libraryPath,"nk_ui_a11y_abi_version").reinterpret<CFunction<()->UInt>>()
            check(version()==1u) { "Unsupported accessibility ABI" }
            val create=a11ySymbol(libraryPath,"nk_ui_a11y_create").reinterpret<Create>()
            val error=a11ySymbol(libraryPath,"nk_ui_a11y_last_error").reinterpret<CFunction<()->CPointer<ByteVar>?>>()
            val update=a11ySymbol(libraryPath,"nk_ui_a11y_update").reinterpret<Update>()
            val poll=a11ySymbol(libraryPath,"nk_ui_a11y_poll").reinterpret<Poll>()
            val dispose=a11ySymbol(libraryPath,"nk_ui_a11y_dispose").reinterpret<CFunction<(ULong)->Int>>()
            val out=alloc<ULongVar>();out.value=0u
            val bytes=title.encodeToByteArray()
            val status=bytes.usePinned { create(windowId.toULong(),generation.toULong(),nativeView,if(bytes.isEmpty())null else it.addressOf(0),bytes.size.toULong(),out.ptr) }
            check(status==0) { "Accessibility creation failed ($status): ${error()?.toKString()}" }
            NativeUiAccessibilityBridge(windowId,generation,out.value,update,poll,dispose,error)
        }
    }
}
internal expect fun a11ySymbol(path: String?, name: String): COpaquePointer
