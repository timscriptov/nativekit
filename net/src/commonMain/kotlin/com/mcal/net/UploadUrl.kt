package com.mcal.net

/** Conservative HTTP URI resolution for capability-bearing upload URLs. Never forward credentials. */
internal class UploadUrl private constructor(
    val scheme: String, val authority: String, val origin: String, val path: String, val query: String?,
) {
    override fun toString(): String = "$scheme://$authority$path${query?.let { "?$it" } ?: ""}"

    fun resolve(location: String): UploadUrl {
        require(location.isNotEmpty()) { "Empty upload Location" }
        validate(location)
        val candidate = when {
            location.startsWith("//") -> parse("$scheme:$location")
            ':' in location.substringBefore('/').substringBefore('?') -> parse(location)
            else -> {
                val nextPath = location.substringBefore('?')
                val nextQuery = if ('?' in location) location.substringAfter('?') else if (nextPath.isEmpty()) query else null
                val merged = when {
                    nextPath.isEmpty() -> path
                    nextPath.startsWith('/') -> nextPath
                    else -> path.substringBeforeLast('/') + "/" + nextPath
                }
                UploadUrl(scheme, authority, origin, removeDots(merged), nextQuery)
            }
        }
        require(candidate.origin == origin) { "Upload Location must retain the creation endpoint's origin" }
        return candidate
    }

    companion object {
        fun parse(value: String): UploadUrl {
            validate(value)
            val scheme = value.substringBefore("://", "").lowercase()
            require(scheme == "http" || scheme == "https") { "Upload URL requires HTTP or HTTPS" }
            val rest = value.substringAfter("://")
            val authority = rest.substringBefore('/').substringBefore('?')
            require(authority.isNotEmpty() && '@' !in authority && '%' !in authority) { "Invalid upload authority" }
            val host: String
            val portText: String?
            if (authority.startsWith('[')) {
                val end = authority.indexOf(']')
                require(end > 1)
                host = authority.substring(0, end + 1).lowercase()
                require(':' in host && host.substring(1, host.lastIndex).all { it in "0123456789abcdef:." })
                val suffix = authority.substring(end + 1)
                require(suffix.isEmpty() || suffix.startsWith(':'))
                portText = if (suffix.isEmpty()) null else suffix.drop(1)
            } else {
                host = authority.substringBefore(':').lowercase()
                require(host.isNotEmpty() && host.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' }) {
                    "Upload host must be an ASCII DNS name or IP literal"
                }
                portText = if (':' in authority) authority.substringAfter(':') else null
            }
            val port = if (portText == null) if (scheme == "https") 443 else 80 else {
                require(portText.isNotEmpty() && portText.all { it in '0'..'9' })
                requireNotNull(portText.toIntOrNull()).also { require(it in 1..65535) }
            }
            val tail = rest.drop(authority.length)
            val path = tail.substringBefore('?').ifEmpty { "/" }
            require(path.startsWith('/'))
            return UploadUrl(scheme, authority, "$scheme://$host:$port", removeDots(path),
                if ('?' in tail) tail.substringAfter('?') else null)
        }

        private fun validate(value: String) {
            require(value.length <= 32 * 1024 && value.none { it.code <= 32 || it.code == 127 || it == '\\' || it == '#' }) {
                "Upload URL must not contain whitespace, backslashes or fragments"
            }
        }

        private fun removeDots(path: String): String {
            // Browsers also normalize percent-encoded dot segments. Resolve identically before
            // checkpointing so the native and Fetch drivers address the same resource.
            val segments = path.split('/').drop(1)
            val output = mutableListOf<String>()
            for ((index, segment) in segments.withIndex()) {
                when (segment.replace("%2e", ".", ignoreCase = true)) {
                    "." -> if (index == segments.lastIndex) output.add("")
                    ".." -> { if (output.isNotEmpty()) output.removeAt(output.lastIndex); if (index == segments.lastIndex) output.add("") }
                    else -> output.add(segment)
                }
            }
            return "/" + output.joinToString("/")
        }
    }
}
