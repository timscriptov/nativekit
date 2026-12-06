package com.mcal.navigation

/** Entry-owned resources (DI scopes, subscriptions, models). Closed once in reverse order. */
public class ScreenStore : AutoCloseable {
    private val resources = LinkedHashMap<String, AutoCloseable>()
    private var closed = false

    public fun <T : AutoCloseable> own(key: String, resource: T): T {
        check(!closed)
        require(key !in resources) { "Duplicate screen resource: $key" }
        resources[key] = resource
        return resource
    }

    override fun close(): Unit {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        for (resource in resources.values.toList().asReversed()) try {
            resource.close()
        } catch (error: Throwable) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        resources.clear()
        failure?.let { throw it }
    }
}
