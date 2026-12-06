package com.mcal.savedstate

import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.*
import kotlin.test.*

class SavedStateTest {
    @Test fun restorationDoesNotLoseStateForScreensNotYetVisited() {
        val registry = SavedStateRegistry(mapOf("chat" to JsonPrimitive("anchor-42"), "search" to JsonPrimitive("photo")))
        assertEquals(JsonPrimitive("anchor-42"), registry.consume("chat"))
        val provider = registry.register("chat") { JsonPrimitive("anchor-43") }
        val restored = SavedStateRegistry.decode(registry.encode())
        assertEquals(JsonPrimitive("anchor-43"), restored.consume("chat"))
        assertEquals(JsonPrimitive("photo"), restored.consume("search"))
        provider.close(); assertFalse("chat" in registry.save())
    }

    @Test fun handleFlowsRestoreAndCannotBeReusedWithAnotherType() {
        val handle = SavedStateHandle(); val flow = handle.stateFlow("selection", Int.serializer(), 0)
        handle.set("selection", Int.serializer(), 3); assertEquals(3, flow.value)
        assertEquals(3, SavedStateHandle(handle.snapshot()).get("selection", Int.serializer()))
        assertFailsWith<IllegalArgumentException> { handle.stateFlow("selection", String.serializer(), "") }
        assertFailsWith<IllegalArgumentException> { handle.set("selection", String.serializer(), "3") }
        assertEquals(3, flow.value)
    }
}
