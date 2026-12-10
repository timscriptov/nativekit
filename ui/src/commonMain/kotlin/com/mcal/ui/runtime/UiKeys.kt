package com.mcal.ui.runtime

/** Primitive keys persist across reordered recreation; other objects retain in-memory identity. */
internal fun stableUiKeyToken(keys: List<Any?>): String? {
    val parts = keys.map { key ->
        when (key) {
            null -> "n"
            is String -> "s$key"
            is Char -> "c$key"
            is Boolean -> "b$key"
            is Byte -> "y$key"
            is Short -> "h$key"
            is Int -> "i$key"
            is Long -> "l$key"
            is Float -> "f$key"
            is Double -> "d$key"
            else -> return null
        }
    }
    return "p" + parts.joinToString("z") { value ->
        value.map { it.code.toString(16).padStart(4, '0') }.joinToString("")
    }
}

