package com.mcal.navigation

public data class NavDeepLinkMatch(
    public val uri: String,
    public val arguments: Map<String, String>,
    public val query: Map<String, List<String>>,
)

/** Full URI or absolute-path pattern with whole-segment {argument} placeholders.
 * Query constraints and fragments in patterns are rejected. Query values in a match retain duplicates.
 */
public class NavDeepLink(public val pattern: String, private val create: (NavDeepLinkMatch) -> List<NavKey>) {
    private val parsed = requireNotNull(readDeepLinkUri(pattern)) { "Invalid deep link pattern" }
    init {
        require('?' !in pattern && '#' !in pattern)
        val names = parsed.path.filter { it.startsWith('{') && it.endsWith('}') }.map { it.drop(1).dropLast(1) }
        require(names.all { it.isNotBlank() && it.none { char -> char in "{}" } } && names.distinct().size == names.size)
        require(parsed.path.all { ('{' !in it && '}' !in it) || (it.startsWith('{') && it.endsWith('}')) })
    }

    public fun match(uri: String): NavDeepLinkMatch? {
        val incoming = readDeepLinkUri(uri) ?: return null
        if (parsed.scheme != incoming.scheme || parsed.authority != incoming.authority || parsed.path.size != incoming.path.size) return null
        val arguments = linkedMapOf<String, String>()
        for (index in parsed.path.indices) {
            val expected = parsed.path[index]
            val actual = incoming.path[index]
            if (expected.startsWith('{') && expected.endsWith('}')) {
                if (actual.isEmpty()) return null
                arguments[expected.drop(1).dropLast(1)] = actual
            } else if (expected != actual) return null
        }
        return NavDeepLinkMatch(uri, arguments, incoming.query)
    }

    internal fun routes(match: NavDeepLinkMatch): List<NavKey> = create(match).toList().also {
        require(it.isNotEmpty()) { "A deep link must produce a root entry" }
    }
}

/** First full match wins. Matching and route creation finish before any stack mutation. */
public fun Navigator.openDeepLink(uri: String, links: List<NavDeepLink>): Boolean {
    for (link in links) {
        val match = link.match(uri) ?: continue
        resetStack(link.routes(match))
        return true
    }
    return false
}
