package com.mcal.localization

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** UTF-8 key=value catalogs. No reflection, generated source or platform resource compiler. */
object StringResources {
    private val lock = SynchronizedObject()
    private var directory: String? = null
    private val catalogs = mutableMapOf<String, Map<String, String>>()
    private val parameters = Regex("\\{([A-Za-z0-9_]+)}")
    fun configureDirectory(path: String) = synchronized(lock) { directory = path; catalogs.clear() }
    fun install(language: String, source: String) = synchronized(lock) { catalogs[language] = parse(source) }
    fun parse(source: String): Map<String, String> = buildMap {
        for ((index, raw) in source.removePrefix("\uFEFF").lineSequence().withIndex()) {
            val line = raw.removeSuffix("\r")
            if (line.isBlank() || line.trimStart().startsWith('#')) continue
            val split = line.indexOf('=')
            require(split > 0) { "Invalid string resource at line ${index + 1}" }
            val key = line.substring(0, split).trim()
            require(key.matches(Regex("[a-zA-Z0-9_.-]+")) && key !in this) { "Duplicate/invalid resource key: $key" }
            val value = line.substring(split + 1)
            put(key, buildString {
                var i = 0
                while (i < value.length) {
                    val c = value[i++]
                    if (c != '\\' || i == value.length) append(c)
                    else append(when (val next = value[i++]) { 'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'; 's' -> ' '; else -> next })
                }
            })
        }
    }
    private fun catalog(language: String): Map<String, String> = catalogs.getOrPut(language) {
        val source = readStringResource(directory, "$language.txt") ?: error("Missing $language.txt string resource")
        parse(source)
    }
    fun text(key: String, language: String, arguments: Map<String, Any?> = emptyMap(), fallbackKey: String? = null): String = synchronized(lock) {
        val locale = if (language == "ru") "ru" else "en"
        val values = catalog(locale)
        val template = values[key] ?: catalog("en")[key] ?: fallbackKey?.let { values[it] ?: catalog("en")[it] } ?: key
        if (arguments.isEmpty()) template else parameters.replace(template) { match ->
            if (match.groupValues[1] in arguments) arguments[match.groupValues[1]].toString() else match.value
        }
    }
}

/** Each account owns its locale; UI observes language and recomposes without restarting. */
class StringProvider(initialLanguage: String = "ru") {
    private val mutableLanguage = MutableStateFlow(initialLanguage)
    val language = mutableLanguage.asStateFlow()
    fun setLanguage(value: String) { require(value in setOf("ru", "en")); mutableLanguage.value = value }
    fun text(key: String, vararg arguments: Pair<String, Any?>) = StringResources.text(key, language.value, arguments.toMap())
}
internal expect fun readStringResource(directory: String?, name: String): String?
