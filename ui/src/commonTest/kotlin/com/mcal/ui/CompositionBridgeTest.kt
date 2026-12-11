@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.ui

import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.internal.CompositionBridge
import kotlin.test.*

/** Runtime ABI tests; separately compiled public composables must also exercise compiler lowering. */
class CompositionBridgeTest {
    private fun scene() = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })

    @Test fun callGroupsKeepRememberedValuesWhenAnotherCallSiteDisappears() {
        val scene = scene()
        var optional = true
        var remembered: Any? = null
        fun emit(id: Long): Any {
            val token = CompositionBridge.enterCall(id)
            try {
                return CompositionBridge.currentScope().compilerRemember(emptyList()) { Any() }
            } finally { CompositionBridge.leave(token, true) }
        }
        try {
            scene.setContent { if (optional) emit(10); remembered = emit(20) }
            scene.prepare(200f, 100f)
            val first = remembered
            optional = false; scene.invalidate(); scene.prepare(200f, 100f)
            assertSame(first, remembered)
            assertFailsWith<IllegalStateException> { CompositionBridge.currentScope() }
        } finally { scene.close() }
    }

    @Test fun movableGroupsRetainValuesAcrossReorderingAndDisposeOnlyRemovedKeys() {
        val scene = scene()
        var ids = listOf(1, 2, 3)
        val values = mutableMapOf<Int, Any>()
        val disposed = mutableListOf<Int>()
        try {
            scene.setContent {
                for (id in ids) {
                    val token = CompositionBridge.enterKey(77, arrayOf(id))
                    try {
                        val scope = CompositionBridge.currentScope()
                        values[id] = scope.compilerRemember(emptyList()) { Any() }
                        scope.compilerEffect(listOf(Unit)) { AutoCloseable { disposed.add(id) } }
                    } finally { CompositionBridge.leave(token, true) }
                }
            }
            scene.prepare(200f, 100f)
            val originals = values.toMap()
            ids = listOf(3, 1, 2); scene.invalidate(); scene.prepare(200f, 100f)
            originals.forEach { (id, value) -> assertSame(value, values[id]) }
            assertTrue(disposed.isEmpty())
            ids = listOf(3, 1); scene.invalidate(); scene.prepare(200f, 100f)
            assertEquals(listOf(2), disposed)
            assertSame(originals[3], values[3]); assertSame(originals[1], values[1])
        } finally { scene.close() }
        assertEquals(setOf(1, 2, 3), disposed.toSet())
        assertEquals(3, disposed.size)
    }

    @Test fun failedGroupsRestoreTheirCallerWithoutEmittingPartialChildren() {
        val scene = scene()
        try {
            scene.setContent {
                val parent = CompositionBridge.currentScope()
                val token = CompositionBridge.enterCall(1)
                CompositionBridge.currentScope().Text("discarded")
                CompositionBridge.leave(token, false)
                assertSame(parent, CompositionBridge.currentScope())
                assertFailsWith<IllegalStateException> { CompositionBridge.leave(token, true) }
                Text("kept")
            }
            scene.prepare(200f, 100f)
            assertEquals(1, scene.diagnosticTree().nodes.count { it.type == "Text" })
            assertFailsWith<IllegalStateException> { CompositionBridge.currentScope() }
        } finally { scene.close() }
    }
}
