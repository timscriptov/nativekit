package com.mcal.navigation

import com.mcal.di.*
import com.mcal.lifecycle.*
import com.mcal.viewmodel.ViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.*
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.encoding.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class NavigationHostTest {
    private data class Route(val name: String) : NavKey
    private object Routes : KSerializer<NavKey> {
        override val descriptor = PrimitiveSerialDescriptor("Route", PrimitiveKind.STRING)
        override fun serialize(encoder: Encoder, value: NavKey) = encoder.encodeString((value as Route).name)
        override fun deserialize(decoder: Decoder): NavKey = Route(decoder.decodeString())
    }
    private class Resource(val events: MutableList<String>) : AutoCloseable {
        override fun close() { events += "dependency" }
    }
    private class Model(val events: MutableList<String>, dispatcher: CoroutineDispatcher) : ViewModel(dispatcher) {
        override suspend fun onCleared() { events += "model" }
    }

    @Test fun equalRoutesOwnDifferentModelsAndPopReleasesModelsBeforeDependencies() = runTest {
        val container = startNativeContainer(); val nav = Navigator(Route("chat"))
        val host = NavigationHost(nav, container.root, "one"); host.start(backgroundScope); runCurrent()
        val events = mutableListOf<String>(); val first = host.entries.single()
        first.scope.declare(Resource(events))
        val model = first.viewModel("page") { Model(events, StandardTestDispatcher(testScheduler)) }
        nav.push(Route("chat")); runCurrent()
        assertEquals(2, host.entries.size)
        assertEquals(LifecycleState.Created, first.lifecycle.state.value)
        assertNotSame(first, host.entries.last())
        nav.pop(); runCurrent()
        assertSame(first, host.entries.single()); assertFalse(model.isCleared)
        host.close()
        assertEquals(listOf("model", "dependency"), events)
        assertEquals(LifecycleState.Destroyed, first.lifecycle.state.value)
        nav.push(Route("unused")); runCurrent(); assertTrue(host.entries.isEmpty())
        container.close()
    }

    @Test fun independentWindowsDoNotShareEntryScopesOrSavedState() = runTest {
        val container = startNativeContainer(); val nav = Navigator(Route("home"))
        val first = NavigationHost(nav, container.root, "one")
        val second = NavigationHost(Navigator(Route("home")), container.root, "two")
        first.synchronize(); second.synchronize()
        assertNotSame(first.entries.single().scope, second.entries.single().scope)
        first.entries.single().state("screen").set("anchor", Int.serializer(), 42)
        val saved = first.save(Routes); first.close(); second.close()
        val restored = NavigationHost(Navigator.restoreState(saved, Routes), container.root, "restored")
        restored.synchronize()
        assertEquals(42, restored.entries.single().state("screen").get("anchor", Int.serializer()))
        restored.close(); container.close()
    }

    @Test fun adaptivePanesFollowWindowLifecycleWithoutRecreation() = runTest {
        val container = startNativeContainer(); val nav = Navigator(Route("list")); nav.push(Route("detail"))
        val host = NavigationHost(nav, container.root, "one"); host.synchronize()
        val entries = host.entries
        host.visibility(LifecycleState.Resumed, entries.map { it.entry.id }.toSet(), entries.last().entry.id)
        assertEquals(listOf(LifecycleState.Started, LifecycleState.Resumed), entries.map { it.lifecycle.state.value })
        host.visibility(LifecycleState.Created)
        assertEquals(listOf(LifecycleState.Created, LifecycleState.Created), entries.map { it.lifecycle.state.value })
        host.visibility(LifecycleState.Resumed)
        assertSame(entries.first(), host.entries.first()); host.close(); container.close()
    }
}
