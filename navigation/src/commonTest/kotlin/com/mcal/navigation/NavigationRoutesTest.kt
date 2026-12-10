package com.mcal.navigation

import com.mcal.di.startNativeContainer
import com.mcal.lifecycle.LifecycleState
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.encoding.*
import kotlin.test.*

class NavigationRoutesTest {
    private data class Route(val name: String) : NavKey
    private object Routes : KSerializer<NavKey> {
        override val descriptor = PrimitiveSerialDescriptor("NavigationRoutesTest.Route", PrimitiveKind.STRING)
        override fun serialize(encoder: Encoder, value: NavKey) = encoder.encodeString((value as Route).name)
        override fun deserialize(decoder: Decoder): NavKey = Route(decoder.decodeString())
    }

    @Test fun deepLinksRequireFullMatchAndDecodeUtf8AndRepeatedQueryValues() {
        val nav = Navigator(Route("old")); var calls = 0
        val link = NavDeepLink("https://example.test/chat/{id}") { match ->
            calls++
            assertEquals("café/🙂", match.arguments.getValue("id"))
            assertEquals(listOf("one two", "three+four"), match.query["tag"])
            listOf(Route("home"), Route(match.arguments.getValue("id")))
        }
        val original = nav.state.value
        for (invalid in listOf(
            "https://example.test/chat/caf%C3%A9%2F%F0%9F%99%82/extra",
            "https://wrong.test/chat/1", "https://example.test/chat/%", "https://example.test/chat/%C0%AF",
            "https://example.test/chat/%ED%A0%80", "https://example.test/chat/1?tag=%FF", "https://example.test/chat/1#%FF",
        )) assertFalse(nav.openDeepLink(invalid, listOf(link)))
        assertEquals(original, nav.state.value); assertEquals(0, calls)
        assertTrue(nav.openDeepLink("HTTPS://EXAMPLE.TEST/chat/caf%C3%A9%2F%F0%9F%99%82?tag=one+two&tag=three%2Bfour#message", listOf(link)))
        assertEquals(listOf(Route("home"), Route("café/🙂")), nav.state.value.backStack.map { it.route })
        assertEquals(1, calls)
    }

    @Test fun failedRouteCreationCannotPartiallyReplaceTheStack() {
        val nav = Navigator(Route("old")); val before = nav.state.value
        assertFailsWith<IllegalArgumentException> { nav.openDeepLink("/empty", listOf(NavDeepLink("/empty") { emptyList() })) }
        assertEquals(before, nav.state.value)
        assertFailsWith<IllegalStateException> { nav.openDeepLink("/throw", listOf(NavDeepLink("/throw") { error("route") })) }
        assertEquals(before, nav.state.value)
        assertFailsWith<IllegalArgumentException> { NavDeepLink("/chat/{id}/{id}") { listOf(Route("bad")) } }
    }

    @Test fun independentTabsRestoreSelectionEntryStateFocusAndScroll() = runTest {
        val container = startNativeContainer()
        val tabs = NavigationTabs(linkedMapOf("chat" to Route("chats"), "settings" to Route("settings")), "chat")
        tabs.current.push(Route("thread"))
        val chatHost = NavigationHost(tabs.current, container.root, "chat"); chatHost.synchronize()
        val thread = chatHost.entries.last()
        thread.uiState.focusKey = "message-input"
        thread.uiState.setScrollPosition("messages", NavScrollPosition(0.0, 435.5))
        tabs.select("settings")
        chatHost.visibility(LifecycleState.Created)
        tabs.current.push(Route("account"))
        val settingsHost = NavigationHost(tabs.current, container.root, "settings"); settingsHost.synchronize()
        settingsHost.entries.last().uiState.focusKey = "username"
        chatHost.save(Routes); settingsHost.save(Routes)
        val snapshot = tabs.saveState(Routes)
        chatHost.close(); settingsHost.close()
        val restored = NavigationTabs.restoreState(snapshot, Routes)
        assertEquals("settings", restored.selected.value)
        assertEquals(Route("account"), restored.current.state.value.current.route)
        restored.select("chat")
        val restoredHost = NavigationHost(restored.current, container.root, "restored"); restoredHost.synchronize()
        assertEquals(Route("thread"), restored.current.state.value.current.route)
        val ui = restoredHost.entries.last().uiState
        assertEquals("message-input", ui.focusKey)
        assertEquals(NavScrollPosition(0.0, 435.5), ui.scrollPosition("messages"))
        assertTrue(restored.current.pop())
        assertEquals(Route("chats"), restored.current.state.value.current.route)
        assertEquals(Route("account"), restored.navigators.getValue("settings").state.value.current.route)
        restoredHost.close(); container.close()
    }
}
