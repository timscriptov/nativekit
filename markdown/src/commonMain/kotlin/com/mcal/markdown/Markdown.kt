package com.mcal.markdown

/** Display-only Markdown. The original source remains the signed/encrypted message. Offsets are UTF-16. */
public object Markdown {
    public const val MAX_SOURCE: Int = 16_384
    private const val MAX_ENTITIES = 512
    private const val MAX_DEPTH = 8
    public enum class Kind { BOLD, ITALIC, UNDERLINE, STRIKE, SPOILER, CODE, LINK }
    public data class Entity(val kind: Kind, val start: Int, val end: Int, val target: String? = null)
    public data class Inline(val text: String, val entities: List<Entity> = emptyList())
    public sealed interface Block {
        public data class Paragraph(val content: Inline) : Block
        public data class Quote(val content: Inline) : Block
        public data class Code(val text: String, val language: String = "") : Block
    }
    public data class Document(val blocks: List<Block>) {
        public val plainText: String get() = blocks.joinToString("\n") { when(it) {
            is Block.Paragraph -> it.content.text; is Block.Quote -> it.content.text; is Block.Code -> it.text
        } }
        public val previewText:String get()=blocks.joinToString("\n") {block->when(block){
            is Block.Code->block.text
            else->{val value=if(block is Block.Paragraph)block.content else (block as Block.Quote).content
                val result=StringBuilder(value.text);value.entities.filter{it.kind==Kind.SPOILER}.forEach{e->for(i in e.start until e.end)result[i]='•'};result.toString()}
        }}
    }

    public fun parse(source: String): Document {
        if (source.length > MAX_SOURCE) return Document(listOf(Block.Paragraph(Inline(source))))
        val blocks = ArrayList<Block>()
        val pending = StringBuilder()
        var quote = false
        fun flush() {
            if (pending.isNotEmpty()) {
                val value = inline(pending.toString().removeSuffix("\n"))
                blocks += if (quote) Block.Quote(value) else Block.Paragraph(value)
                pending.clear()
            }
        }
        var i = 0
        while (i < source.length) {
            // Fences may also appear inline: ```kt val answer = 42```.
            if (source.startsWith("```", i) && (i == 0 || source[i - 1] != '\\')) {
                val end = source.indexOf("```", i + 3)
                if (end >= 0) {
                    flush()
                    var raw = source.substring(i + 3, end)
                    val head = raw.takeWhile { !it.isWhitespace() }
                    val known=setOf("kt","kotlin","java","js","javascript","ts","typescript","py","python","json","xml","html","css","sh","bash","sql","c","cpp","c++","cs","c#","swift","rust","go","yaml","yml","text")
                    val language = head.takeIf { it.length in 1..24 && it.length<raw.length && raw[it.length].isWhitespace() && (raw[it.length]=='\n' || raw[it.length]=='\r' || it.lowercase() in known) && it.all { c -> c.isLetterOrDigit() || c in "+#_-" } }.orEmpty()
                    if (language.isNotEmpty()) raw = raw.drop(language.length).removePrefix("\r").removePrefix("\n").removePrefix(" ")
                    else raw = raw.removePrefix("\r\n").removePrefix("\n")
                    blocks += Block.Code(raw.removeSuffix("\n").removeSuffix("\r"), language.lowercase())
                    i = end + 3
                    if (i < source.length && source[i] == '\r') i++
                    if (i < source.length && source[i] == '\n') i++
                    continue
                }
            }
            val lineStart = i == 0 || source[i - 1] == '\n'
            if (lineStart) {
                val isQuote = source[i] == '>'
                if (isQuote != quote) { flush(); quote = isQuote }
                if (isQuote) { i++; if (i < source.length && source[i] == ' ') i++; if (i == source.length) break }
            }
            pending.append(source[i++])
        }
        flush()
        return Document(blocks.ifEmpty { listOf(Block.Paragraph(Inline(""))) })
    }

    public fun inline(source: String): Inline {
        if (source.length > MAX_SOURCE) return Inline(source)
        val output = StringBuilder()
        val entities = ArrayList<Entity>()
        fun emit(start: Int, end: Int, depth: Int) {
            var i = start
            val absent = HashSet<String>()
            while (i < end) {
                val c = source[i]
                if (c == '\\' && i + 1 < end && source[i + 1] in "\\`*_~|[]()>") { output.append(source[i + 1]); i += 2; continue }
                if (depth >= MAX_DEPTH || entities.size >= MAX_ENTITIES) { output.append(source, i, end); break }
                if (c == '[') {
                    val labelEnd = source.indexOf("](", i + 1).takeIf { it in (i + 1) until minOf(end, i + 1024) }
                    val urlEnd = labelEnd?.let { source.indexOf(')', it + 2).takeIf { pos -> pos in (it + 3) until minOf(end, it + 2051) } }
                    val target = if (urlEnd != null) safeUrl(source.substring(labelEnd!! + 2, urlEnd)) else null
                    if (target != null) {
                        val begin = output.length; emit(i + 1, labelEnd!!, depth + 1)
                        if (output.length > begin) entities += Entity(Kind.LINK, begin, output.length, target)
                        i = urlEnd!! + 1; continue
                    }
                }
                val marker = when {
                    source.startsWith("***", i) -> "***"
                    source.startsWith("**", i) -> "**"; source.startsWith("__", i) -> "__"
                    source.startsWith("~~", i) -> "~~"; source.startsWith("||", i) -> "||"
                    c == '`' -> "`"; c == '*' -> "*"
                    c == '_' && (i == start || !source[i - 1].isLetterOrDigit()) -> "_"
                    else -> null
                }
                if (marker != null && marker !in absent) {
                    var closing = source.indexOf(marker, i + marker.length)
                    while (closing >= 0 && closing < end && closing > 0 && source[closing - 1] == '\\') closing = source.indexOf(marker, closing + marker.length)
                    if (closing in (i + marker.length + 1) until end && (marker != "_" || closing + 1 == end || !source[closing + 1].isLetterOrDigit())) {
                        val begin = output.length
                        if (marker == "`") output.append(source, i + 1, closing) else emit(i + marker.length, closing, depth + 1)
                        if(marker=="***")entities+=Entity(Kind.ITALIC,begin,output.length)
                        val kind = when (marker) { "***", "**" -> Kind.BOLD; "__" -> Kind.UNDERLINE; "~~" -> Kind.STRIKE; "||" -> Kind.SPOILER; "`" -> Kind.CODE; else -> Kind.ITALIC }
                        entities += Entity(kind, begin, output.length)
                        i = closing + marker.length; continue
                    }
                    if (closing < 0 || closing >= end) absent += marker
                }
                if ((source.startsWith("https://", i) || source.startsWith("http://", i)) && (i == start || source[i - 1].isWhitespace())) {
                    var stop = i
                    while (stop < end && !source[stop].isWhitespace() && source[stop] !in "<>\"") stop++
                    while (stop > i && source[stop - 1] in ".,;:!?)") stop--
                    val url = safeUrl(source.substring(i, stop))
                    if (url != null) { val begin=output.length;output.append(url);entities += Entity(Kind.LINK,begin,output.length,url);i=stop;continue }
                }
                output.append(c); i++
            }
        }
        emit(0, source.length, 0)
        return Inline(output.toString(), entities.sortedWith(compareBy<Entity> { it.start }.thenByDescending { it.end }).take(MAX_ENTITIES))
    }

    /** A Markdown link can never execute script, access local files, or invoke an app-specific URI. */
    public fun safeUrl(value: String): String? {
        if (value.length !in 1..2048 || value.any { it <= ' ' || it == '\u007f' || it == '\\' }) return null
        val scheme = value.substringBefore(':').lowercase()
        if (scheme == "mailto") return value.takeIf { value.substringAfter(':').let { '@' in it && '?' !in it && '#' !in it } }
        if (scheme !in setOf("https", "http") || !value.substringAfter(':', "").startsWith("//")) return null
        val host = value.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#')
        return value.takeIf { host.isNotBlank() && '@' !in host }
    }
}
