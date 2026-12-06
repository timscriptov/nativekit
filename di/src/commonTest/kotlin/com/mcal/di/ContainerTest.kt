package com.mcal.di

import kotlin.test.*

class ContainerTest {
    private interface Service
    private class Resource(val name: String, val events: MutableList<String>, val fail: Boolean = false) : Service, AutoCloseable {
        override fun close() { events += name; if (fail) error(name) }
    }
    private class Screen(val service: Service, val route: String)
    private class First(val second: Second)
    private class Second(val first: First)

    @Test fun qualifiersParametersAndAccountOwnershipStaySeparateAcrossScreens() {
        val events = mutableListOf<String>()
        val container = startNativeContainer(module {
            scoped<Resource>(kind = "account") { Resource(id, events) }
            bind<Service, Resource>()
            single(named("server")) { "https://example.test" }
            factory { parameters -> Screen(get(), parameters.get()) }
        })
        val firstAccount = container.createScope("one", "account")
        val secondAccount = container.createScope("two", "account")
        val chat = container.createScope("chat", "screen", firstAccount)
        val profile = container.createScope("profile", "screen", firstAccount)
        val screen = chat.get<Screen>(parameters = parametersOf("chat-42"))
        assertEquals("chat-42", screen.route)
        assertSame(firstAccount.get<Resource>(), screen.service)
        assertSame(profile.get<Service>(), screen.service)
        assertNotSame(secondAccount.get<Service>(), screen.service)
        assertEquals("https://example.test", profile.get<String>(named("server")))
        chat.close(); assertTrue(events.isEmpty())
        container.close(); assertEquals(listOf("two", "one"), events)
        assertFailsWith<IllegalStateException> { container.createScope("late") }
    }

    @Test fun oneFailedDestructorDoesNotLeakSiblingOrParentResources() {
        val events = mutableListOf<String>(); val container = startNativeContainer()
        container.root.declare(Resource("root", events))
        val parent = container.createScope("account")
        parent.declare(Resource("account", events, true))
        container.createScope("chat", parent = parent).declare(Resource("chat", events, true))
        container.createScope("other").declare(Resource("other", events))
        val error = assertFailsWith<IllegalStateException> { container.close() }
        assertEquals(listOf("other", "chat", "account", "root"), events)
        assertEquals("chat", error.message); assertEquals("account", error.suppressedExceptions.single().message)
        container.close(); assertEquals(4, events.size)
    }

    @Test fun resolutionFailuresIncludeTheFullDependencyPath() {
        val container = startNativeContainer(module { factory { First(get()) }; factory { Second(get()) } })
        val error = assertFailsWith<IllegalStateException> { container.get<First>() }
        assertContains(error.message.orEmpty(), "First@root -> Second@root -> First")
        container.close()
        assertFailsWith<IllegalArgumentException> { startNativeContainer(module { single { "a" }; single { "b" } }) }
        assertFailsWith<IllegalArgumentException> { parametersOf(1).get<String>() }
    }
}
