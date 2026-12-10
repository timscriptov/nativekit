package com.mcal.di

import kotlin.reflect.KClass
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

public enum class Lifetime { SINGLE, FACTORY, SCOPED }

public data class Qualifier(public val value: String) {
    init { require(value.isNotBlank()) }
}
public fun named(value: String): Qualifier = Qualifier(value)

public data class DependencyKey(public val type: KClass<*>, public val qualifier: Qualifier? = null) {
    override fun toString(): String = type.simpleName.orEmpty() + (qualifier?.let { "[${it.value}]" } ?: "")
}

public class Parameters @PublishedApi internal constructor(@PublishedApi internal val values: List<Any?>) {
    public inline fun <reified T> get(index: Int = 0): T {
        require(index in values.indices) { "Missing creation parameter $index" }
        val value = values[index]
        require(value is T) { "Creation parameter $index must be ${T::class.simpleName}" }
        return value
    }
    public companion object { public val Empty: Parameters = Parameters(emptyList()) }
}
public fun parametersOf(vararg values: Any?): Parameters = Parameters(values.toList())

public class Definition @PublishedApi internal constructor(
    public val key: DependencyKey,
    public val lifetime: Lifetime,
    public val scopeKind: String?,
    public val alias: DependencyKey?,
    public val dependencies: List<DependencyKey>? = null,
    internal val create: Scope.(Parameters) -> Any,
)

public class Module {
    @PublishedApi internal val definitions = mutableListOf<Definition>()
    public inline fun <reified T : Any> single(qualifier: Qualifier? = null, noinline create: Scope.() -> T): Unit =
        single(qualifier, null, create)
    public inline fun <reified T : Any> single(qualifier: Qualifier? = null, dependencies: List<DependencyKey>?, noinline create: Scope.() -> T) {
        definitions += Definition(DependencyKey(T::class, qualifier), Lifetime.SINGLE, null, null, dependencies?.toList()) { create() }
    }
    public inline fun <reified T : Any> factory(qualifier: Qualifier? = null, noinline create: Scope.(Parameters) -> T): Unit =
        factory(qualifier, null, create)
    public inline fun <reified T : Any> factory(qualifier: Qualifier? = null, dependencies: List<DependencyKey>?, noinline create: Scope.(Parameters) -> T) {
        definitions += Definition(DependencyKey(T::class, qualifier), Lifetime.FACTORY, null, null, dependencies?.toList(), create)
    }
    public inline fun <reified T : Any> scoped(qualifier: Qualifier? = null, kind: String? = null, noinline create: Scope.() -> T): Unit =
        scoped(qualifier, kind, null, create)
    public inline fun <reified T : Any> scoped(qualifier: Qualifier? = null, kind: String? = null, dependencies: List<DependencyKey>?, noinline create: Scope.() -> T) {
        require(kind == null || kind.isNotBlank())
        definitions += Definition(DependencyKey(T::class, qualifier), Lifetime.SCOPED, kind, null, dependencies?.toList()) { create() }
    }
    public inline fun <reified T : Any, reified Implementation : T> bind(qualifier: Qualifier? = null, target: Qualifier? = null) {
        definitions += Definition(DependencyKey(T::class, qualifier), Lifetime.FACTORY, null, DependencyKey(Implementation::class, target)) { error("Alias provider cannot be invoked") }
    }
}
public fun module(block: Module.() -> Unit): Module = Module().apply(block)

/** Configure and resolve on the owner's dispatcher. Factory results belong to the caller. */
public class NativeContainer(modules: List<Module>) : SuspendCloseable {
    private val definitions = modules.flatMap { it.definitions }.also { all ->
        require(all.map { it.key }.distinct().size == all.size) { "Duplicate dependency definition" }
    }.associateBy { it.key }
    private val scopes = linkedMapOf<String, Scope>()
    private val resolving = mutableListOf<Pair<String, DependencyKey>>()
    private var closed = false
    public val root: Scope = Scope("root", "root", null, this)

    /** Validates declared metadata only; factories are never invoked. Null metadata is reported as unchecked. */
    public fun validateGraph(externals: Set<DependencyKey> = emptySet()): List<GraphIssue> = validateDefinitions(definitions, externals)

    internal fun definition(key: DependencyKey): Definition = definitions[key] ?: error("Missing dependency: ${chain(key)}")
    private fun chain(key: DependencyKey): String = (resolving.map { "${it.second}@${it.first}" } + key.toString()).joinToString(" -> ")
    internal fun <T> constructing(scope: Scope, key: DependencyKey, create: () -> T): T {
        val item = scope.id to key
        check(item !in resolving) { "Dependency cycle: ${chain(key)}@${scope.id}" }
        resolving += item
        try { return create() } finally { resolving.removeAt(resolving.lastIndex) }
    }
    public inline fun <reified T : Any> get(qualifier: Qualifier? = null, parameters: Parameters = Parameters.Empty): T = root.get(qualifier, parameters)
    public fun createScope(id: String, kind: String = id, parent: Scope = root): Scope {
        check(!closed); require(id.isNotBlank() && id != "root" && kind.isNotBlank())
        check(parent.container === this && !parent.isClosed) { "Parent scope is unavailable" }
        return scopes[id]?.also { check(it.parent === parent && it.kind == kind) { "Scope $id already has another owner" } }
            ?: Scope(id, kind, parent, this).also { scopes[id] = it; parent.children += it }
    }
    public fun closeScope(id: String) { scopes[id]?.close() }
    public suspend fun closeScopeAndJoin(id: String) { scopes[id]?.closeAndJoin() }
    internal fun removed(scope: Scope) { scopes.remove(scope.id); scope.parent?.children?.remove(scope) }
    override fun close() {
        if (closed) return
        root.requireSynchronousClose()
        closed = true
        try { root.close() } finally { scopes.clear() }
    }
    override suspend fun closeAndJoin() {
        closed = true
        try { root.closeAndJoin() } finally { scopes.clear() }
    }
}

public class Scope internal constructor(
    public val id: String,
    public val kind: String,
    public val parent: Scope?,
    internal val container: NativeContainer,
) : SuspendCloseable {
    private val instances = linkedMapOf<DependencyKey, Any>()
    private val declarations = linkedMapOf<DependencyKey, Any>()
    internal val children = mutableListOf<Scope>()
    public var isClosed: Boolean = false
        private set
    private var completion: CompletableDeferred<Unit>? = null

    @Suppress("UNCHECKED_CAST")
    public fun <T : Any> resolve(type: KClass<T>, qualifier: Qualifier? = null, parameters: Parameters = Parameters.Empty): T = resolve(DependencyKey(type, qualifier), parameters) as T

    private fun resolve(key: DependencyKey, parameters: Parameters): Any {
        check(!isClosed) { "Scope $id is closed" }
        var declared: Scope? = this
        while (declared != null) {
            declared.declarations[key]?.let { return it }
            declared = declared.parent
        }
        val definition = container.definition(key)
        definition.alias?.let { target -> return container.constructing(this, key) { resolve(target, parameters) } }
        val owner = when (definition.lifetime) {
            Lifetime.SINGLE -> container.root
            Lifetime.FACTORY -> this
            Lifetime.SCOPED -> if (definition.scopeKind == null) this else generateSequence(this) { it.parent }
                .firstOrNull { it.kind == definition.scopeKind } ?: error("Dependency $key requires ${definition.scopeKind} scope")
        }
        check(!owner.isClosed) { "Dependency owner ${owner.id} is closed" }
        if (definition.lifetime != Lifetime.FACTORY) owner.instances[key]?.let { return it }
        return container.constructing(owner, key) {
            definition.create(owner, parameters).also {
                check(key.type.isInstance(it)) { "Provider for $key returned an incompatible type" }
                if (definition.lifetime != Lifetime.FACTORY) owner.instances[key] = it
            }
        }
    }
    public fun <T : Any> declare(type: KClass<T>, instance: T, qualifier: Qualifier? = null) {
        val key = DependencyKey(type, qualifier)
        check(!isClosed && key !in instances && key !in declarations) { "Duplicate or closed scope declaration: $key" }
        declarations[key] = instance; instances[key] = instance
    }
    public inline fun <reified T : Any> declare(instance: T, qualifier: Qualifier? = null): Unit = declare(T::class, instance, qualifier)
    public inline fun <reified T : Any> get(qualifier: Qualifier? = null, parameters: Parameters = Parameters.Empty): T = resolve(T::class, qualifier, parameters)
    public fun containerScope(id: String, kind: String = id): Scope = container.createScope(id, kind, this)

    /** Descendant owners stop first. A failed destructor cannot prevent the remaining releases. */
    override fun close() {
        if (isClosed) return
        requireSynchronousClose()
        isClosed = true
        var failure: Throwable? = null
        fun release(resource: AutoCloseable) {
            try { resource.close() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
            }
        }
        children.toList().asReversed().forEach(::release)
        val released = mutableListOf<Any>()
        instances.values.toList().asReversed().forEach { value ->
            if (released.none { it === value }) {
                released += value
                (value as? AutoCloseable)?.let(::release)
            }
        }
        instances.clear(); declarations.clear(); children.clear(); container.removed(this)
        failure?.let { throw it }
    }

    internal fun requireSynchronousClose() {
        check(completion == null) { "Scope $id is closing asynchronously; use closeAndJoin" }
        check(instances.values.none { it is com.mcal.runtime.AsyncCloseable }) { "Scope $id owns asynchronous resources; use closeAndJoin" }
        children.forEach { it.requireSynchronousClose() }
    }

    /** Waits for every descendant and resource, even when the caller is cancelled or cleanup fails. */
    override suspend fun closeAndJoin() {
        completion?.let { it.await(); return }
        if (isClosed) return
        val done = CompletableDeferred<Unit>()
        completion = done
        isClosed = true
        withContext(NonCancellable) {
            var failure: Throwable? = null
            fun failed(error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
            }
            for (child in children.toList().asReversed()) {
                try { child.closeAndJoin() } catch (error: Throwable) { failed(error) }
            }
            val released = mutableListOf<Any>()
            for (value in instances.values.toList().asReversed()) {
                if (released.any { it === value }) continue
                released += value
                try {
                    when (value) {
                        is com.mcal.runtime.AsyncCloseable -> value.closeAndJoin()
                        is AutoCloseable -> value.close()
                    }
                } catch (error: Throwable) { failed(error) }
            }
            instances.clear(); declarations.clear(); children.clear(); container.removed(this@Scope)
            if (failure == null) done.complete(Unit) else done.completeExceptionally(failure!!)
        }
        done.await()
    }
}
public fun startNativeContainer(vararg modules: Module): NativeContainer = NativeContainer(modules.toList())
