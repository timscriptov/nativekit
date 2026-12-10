package com.mcal.di

public inline fun <reified T : Any> dependency(qualifier: Qualifier? = null): DependencyKey = DependencyKey(T::class, qualifier)

public enum class GraphIssueKind { MISSING_DEPENDENCY, CYCLE, CAPTIVE_DEPENDENCY, UNCHECKED_DEPENDENCIES }

public data class GraphIssue(public val kind: GraphIssueKind, public val path: List<DependencyKey>, public val message: String)

/** Explicit metadata is an assertion by the author, not reflection over the provider's body.
 * Supply an empty list for a provider with no dependencies; omit metadata to report it as unchecked.
 * Named scope ancestry and runtime declarations remain runtime checks.
 */
internal fun validateDefinitions(definitions: Map<DependencyKey, Definition>, externals: Set<DependencyKey>): List<GraphIssue> {
    val issues = mutableListOf<GraphIssue>()
    fun edges(definition: Definition): List<DependencyKey> = definition.alias?.let { listOf(it) } ?: definition.dependencies.orEmpty()
    for (definition in definitions.values) {
        if (definition.alias == null && definition.dependencies == null) issues += GraphIssue(
            GraphIssueKind.UNCHECKED_DEPENDENCIES, listOf(definition.key), "Dependencies of ${definition.key} were not declared",
        )
        for (target in edges(definition)) if (target !in definitions && target !in externals) issues += GraphIssue(
            GraphIssueKind.MISSING_DEPENDENCY, listOf(definition.key, target), "Missing dependency: ${definition.key} -> $target",
        )
    }
    val visited = mutableSetOf<DependencyKey>()
    val path = mutableListOf<DependencyKey>()
    fun visit(key: DependencyKey) {
        val cycle = path.indexOf(key)
        if (cycle >= 0) {
            val chain = path.drop(cycle) + key
            issues += GraphIssue(GraphIssueKind.CYCLE, chain, "Dependency cycle: ${chain.joinToString(" -> ")}")
            return
        }
        if (!visited.add(key)) return
        val definition = definitions[key] ?: return
        path += key
        edges(definition).filter { it !in externals }.forEach(::visit)
        path.removeAt(path.lastIndex)
    }
    definitions.keys.forEach(::visit)
    for (owner in definitions.values.filter { it.lifetime == Lifetime.SINGLE && it.alias == null }) {
        val seen = mutableSetOf<DependencyKey>()
        fun captive(key: DependencyKey, chain: List<DependencyKey>) {
            if (key in externals || !seen.add(key)) return
            val definition = definitions[key] ?: return
            val next = chain + key
            if (definition.alias == null && definition.lifetime == Lifetime.SCOPED) {
                issues += GraphIssue(GraphIssueKind.CAPTIVE_DEPENDENCY, next, "Singleton captures a scoped dependency: ${next.joinToString(" -> ")}")
            } else edges(definition).forEach { captive(it, next) }
        }
        edges(owner).forEach { captive(it, listOf(owner.key)) }
    }
    return issues
}
