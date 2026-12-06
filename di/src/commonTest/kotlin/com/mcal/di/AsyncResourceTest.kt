package com.mcal.di

import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.*

class AsyncResourceTest {
    @Test fun scopeAwaitsPlatformResourcesThatDoNotImplementSynchronousClose() = runTest {
        var closed = 0
        val resource = object : AsyncCloseable { override suspend fun closeAndJoin() { yield(); closed++ } }
        val container = startNativeContainer(module { scoped<AsyncCloseable> { resource } })
        val scope = container.createScope("files")
        assertSame(resource, scope.get<AsyncCloseable>())
        assertFailsWith<IllegalStateException> { scope.close() }
        scope.closeAndJoin(); assertEquals(1, closed)
        container.closeAndJoin(); assertEquals(1, closed)
    }
}
