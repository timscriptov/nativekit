package com.mcal.navigation

/** Small strict URI reader shared by Native and Wasm; never relies on java.net. */
internal data class DeepLinkUri(val scheme: String?, val authority: String?, val path: List<String>, val query: Map<String, List<String>>)

internal fun readDeepLinkUri(value: String): DeepLinkUri? {
    if (value.any { it.isWhitespace() || it.code < 32 }) return null
    if ('#' in value && decodeUriPart(value.substringAfter('#'), false) == null) return null
    val withoutFragment = value.substringBefore('#')
    val queryIndex = withoutFragment.indexOf('?')
    val location = if (queryIndex < 0) withoutFragment else withoutFragment.substring(0, queryIndex)
    val schemeEnd = location.indexOf("://")
    val scheme: String?
    val authority: String?
    val rawPath: String
    if (schemeEnd >= 0) {
        scheme = location.substring(0, schemeEnd).lowercase()
        if (scheme.isEmpty() || !scheme.first().let { it in 'a'..'z' } || scheme.any { it !in 'a'..'z' && it !in '0'..'9' && it !in "+-." }) return null
        val rest = location.substring(schemeEnd + 3)
        authority = rest.substringBefore('/').lowercase()
        if (authority.isEmpty() || '@' in authority || '%' in authority) return null
        rawPath = rest.substringAfter('/', "")
    } else {
        if (!location.startsWith('/') || location.startsWith("//")) return null
        scheme = null
        authority = null
        rawPath = location.removePrefix("/")
    }
    val path = rawPath.split('/').map { decodeUriPart(it, false) ?: return null }
    val query = linkedMapOf<String, MutableList<String>>()
    if (queryIndex >= 0) {
        val rawQuery = withoutFragment.substring(queryIndex + 1)
        if (rawQuery.isNotEmpty()) for (pair in rawQuery.split('&')) {
            val key = decodeUriPart(pair.substringBefore('='), true) ?: return null
            val item = decodeUriPart(pair.substringAfter('=', ""), true) ?: return null
            query.getOrPut(key) { mutableListOf() } += item
        }
    }
    return DeepLinkUri(scheme, authority, path, query.mapValues { it.value.toList() })
}

private fun decodeUriPart(raw: String, plusAsSpace: Boolean): String? {
    val bytes = mutableListOf<Byte>()
    var index = 0
    while (index < raw.length) {
        if (raw[index] == '%') {
            if (index + 2 >= raw.length) return null
            val high = raw[index + 1].digitToIntOrNull(16) ?: return null
            val low = raw[index + 2].digitToIntOrNull(16) ?: return null
            bytes += ((high shl 4) or low).toByte()
            index += 3
        } else {
            val end = raw.indexOf('%', index).let { if (it < 0) raw.length else it }
            val plain = raw.substring(index, end).let { if (plusAsSpace) it.replace('+', ' ') else it }
            val encoded = try { plain.encodeToByteArray(throwOnInvalidSequence = true) } catch (_: CharacterCodingException) { return null }
            bytes += encoded.toList()
            index = end
        }
    }
    return try { bytes.toByteArray().decodeToString(throwOnInvalidSequence = true) } catch (_: CharacterCodingException) { null }
}
