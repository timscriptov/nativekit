package com.mcal.di

import kotlin.reflect.KClass

/** Native dependency graph. Configure/resolve on its owner dispatcher; services may be concurrent.
 * This is our implementation, not the org.koin library. No reflection, JVM or code generation. */
enum class Lifetime { SINGLE, FACTORY, SCOPED }
class Definition<T : Any>(val type: KClass<T>, val lifetime: Lifetime, val create: Scope.() -> T)
class Module {
    @PublishedApi internal val definitions = mutableListOf<Definition<*>>()
    inline fun <reified T : Any> single(noinline create: Scope.() -> T) { definitions += Definition(T::class, Lifetime.SINGLE, create) }
    inline fun <reified T : Any> factory(noinline create: Scope.() -> T) { definitions += Definition(T::class, Lifetime.FACTORY, create) }
    inline fun <reified T : Any> scoped(noinline create: Scope.() -> T) { definitions += Definition(T::class, Lifetime.SCOPED, create) }
}
fun module(block: Module.() -> Unit): Module = Module().apply(block)
class NativeContainer(modules: List<Module>) : AutoCloseable {
    private val definitions = modules.flatMap { it.definitions }.also { all ->
        require(all.map { it.type }.distinct().size == all.size) { "Duplicate dependency definition" }
    }.associateBy { it.type }
    val root = Scope("root", this)
    private val scopes = linkedMapOf<String, Scope>()
    internal fun definition(type: KClass<*>): Definition<*> = definitions[type] ?: error("Missing dependency: ${type.simpleName}")
    inline fun <reified T : Any> get(): T = root.get()
    fun createScope(id: String): Scope {
        require(id.isNotBlank() && id != "root")
        return scopes.getOrPut(id) { Scope(id, this) }
    }
    fun closeScope(id: String) { scopes.remove(id)?.close() }
    override fun close() { scopes.values.toList().forEach { it.close() }; scopes.clear(); root.close() }
}
class Scope internal constructor(val id: String, private val container: NativeContainer) : AutoCloseable {
    private val instances = linkedMapOf<KClass<*>, Any>()
    private val resolving = mutableSetOf<KClass<*>>()
    private var closed = false
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> resolve(type: KClass<T>): T {
        check(!closed) { "Scope $id is closed" }
        instances[type]?.let { return it as T }
        val d = container.definition(type)
        if (d.lifetime == Lifetime.SINGLE && this !== container.root) return container.root.resolve(type)
        if (d.lifetime != Lifetime.FACTORY) instances[type]?.let { return it as T }
        check(resolving.add(type)) { "Dependency cycle at ${type.simpleName}" }
        try {
            return (d.create(this) as T).also { if (d.lifetime != Lifetime.FACTORY) instances[type] = it }
        } finally { resolving.remove(type) }
    }
    fun <T : Any> declare(type: KClass<T>, instance: T) { check(!closed && type !in instances); instances[type] = instance }
    inline fun <reified T : Any> declare(instance: T) = declare(T::class, instance)
    inline fun <reified T : Any> get(): T = resolve(T::class)
    override fun close() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        instances.values.toList().asReversed().distinct().forEach {
            try { (it as? AutoCloseable)?.close() } catch (e: Throwable) { if (failure == null) failure = e }
        }
        instances.clear()
        failure?.let { throw it }
    }
}
fun startNativeContainer(vararg modules: Module): NativeContainer = NativeContainer(modules.toList())
