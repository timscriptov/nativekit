package com.mcal.platform.desktop

/** Portal document URIs must identify a local file; decoding is byte-oriented UTF-8. */
internal fun portalFilePath(uri: String): String {
    require(uri.startsWith("file://")) { "Portal returned a non-file URI" }
    val remainder = uri.removePrefix("file://")
    val slash = remainder.indexOf('/')
    require(slash >= 0) { "Portal returned an invalid file URI" }
    val authority = remainder.substring(0, slash)
    require(authority.isEmpty() || authority.equals("localhost", ignoreCase = true)) { "Portal returned a remote file URI" }
    val path = remainder.substring(slash)
    require('?' !in path && '#' !in path) { "Portal returned a file URI with a query or fragment" }
    val bytes = ArrayList<Byte>(path.length)
    var index = 0
    while (index < path.length) {
        if (path[index] == '%') {
            require(index + 2 < path.length) { "Invalid file URI escape" }
            val high = path[index + 1].digitToIntOrNull(16)
            val low = path[index + 2].digitToIntOrNull(16)
            require(high != null && low != null) { "Invalid file URI escape" }
            bytes.add((high * 16 + low).toByte()); index += 3
        } else {
            // Unescaped non-ASCII text is encoded as UTF-8, including surrogate pairs.
            val start = index
            while (index < path.length && path[index] != '%') index++
            try { path.substring(start, index).encodeToByteArray(throwOnInvalidSequence = true).forEach(bytes::add) }
            catch (error: Exception) { throw IllegalArgumentException("Invalid file URI text", error) }
        }
    }
    val result = try { bytes.toByteArray().decodeToString(throwOnInvalidSequence = true) }
    catch (error: Exception) { throw IllegalArgumentException("Invalid file URI encoding", error) }
    require(result.startsWith('/') && '\u0000' !in result) { "Invalid portal file path" }
    return result
}
