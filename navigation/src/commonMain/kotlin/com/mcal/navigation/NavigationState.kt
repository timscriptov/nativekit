package com.mcal.navigation

public data class NavigationState(
    public val backStack: List<NavEntry>,
    public val nextId: Long,
) {
    init {
        require(backStack.isNotEmpty()) { "Navigation requires a root entry" }
        require(
            backStack.all { it.id > 0 } && backStack.map { it.id }.toSet().size == backStack.size,
        )
        require(nextId > backStack.maxOf { it.id }) { "Invalid navigation entry sequence" }
    }

    public val current: NavEntry
        get() = backStack.last()

    public val canGoBack: Boolean
        get() = backStack.size > 1
}
