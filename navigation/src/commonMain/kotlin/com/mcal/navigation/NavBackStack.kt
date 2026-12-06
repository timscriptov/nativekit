package com.mcal.navigation

/** Nav3-shaped API over the existing Native Navigator; not AndroidX Navigation 3. */
class NavBackStack(root: NavKey) {
    val navigator = Navigator(root)
    val state get() = navigator.state
    fun add(key: NavKey) = navigator.push(key)
    fun removeLastOrNull(): Boolean = navigator.pop()
    fun reset(key: NavKey) = navigator.reset(key)
}
data class Scene(val primary: NavEntry, val supporting: NavEntry?, val details: Boolean)
fun interface SceneStrategy { fun calculate(entries: List<NavEntry>, width: Float): Scene }
class AdaptiveSceneStrategy : SceneStrategy {
    override fun calculate(entries: List<NavEntry>, width: Float): Scene = Scene(entries.last(), entries.firstOrNull().takeIf { width >= 720f && entries.size > 1 }, width >= 1080f)
}
class EntryProvider<T> internal constructor(private val entries: Map<kotlin.reflect.KClass<*>, (NavKey) -> T>) {
    fun create(key: NavKey): T = entries[key::class]?.invoke(key) ?: error("No entry for ${key::class.simpleName}")
    class Builder<T> {
        @PublishedApi internal val entries = mutableMapOf<kotlin.reflect.KClass<*>, (NavKey) -> T>()
        inline fun <reified K : NavKey> entry(noinline factory: (K) -> T) { check(entries.put(K::class) { factory(it as K) } == null) }
        fun build() = EntryProvider(entries.toMap())
    }
}
fun <T> entryProvider(block: EntryProvider.Builder<T>.() -> Unit): EntryProvider<T> = EntryProvider.Builder<T>().apply(block).build()
