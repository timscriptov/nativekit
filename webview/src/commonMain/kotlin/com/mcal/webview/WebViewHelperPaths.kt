package com.mcal.webview

/** At most one explicit candidate and the OS basename. No recursive directory probing. */
internal fun webViewHelperCandidates(hint: String?, basename: String): List<String> {
    if (hint == null) return listOf(basename)
    if (hint.isBlank() || hint.length > 4096 || '\u0000' in hint)
        throw WebViewUnsupportedException("Invalid WebView helper library path")
    val path = hint.replace('\\','/').trimEnd('/')
    val leaf = path.substringAfterLast('/')
    val file = leaf.endsWith(".dll", true) || leaf.endsWith(".so") || ".so." in leaf
    val candidate = if (file) path else "$path/$basename"
    return listOf(candidate, basename).distinct()
}
