package com.tmplayer.online

/**
 * One element of an NFO file: its [name], its own [text] and its [children]. Attributes are not
 * kept, since nothing read from an NFO is in one.
 */
class NfoElement internal constructor(val name: String) {
    internal val words = StringBuilder()
    internal val inside = ArrayList<NfoElement>()

    val children: List<NfoElement> get() = inside

    /** The element's text, trimmed; null when there is none. */
    val text: String? get() = words.toString().trim().ifEmpty { null }

    fun all(name: String): List<NfoElement> = inside.filter { it.name == name }

    fun textOf(name: String): String? = inside.firstOrNull { it.name == name }?.text
}

/**
 * The little of XML an NFO uses, read the same on every platform (iOS has no DOM parser here):
 * elements, text, CDATA, comments and the character entities. A file from outside, so nothing in
 * it is resolved or expanded: one with a DOCTYPE or an ENTITY is refused, and depth and count are bounded.
 *
 * Kodi writes a file of two episodes as two elements in a row and lets a provider's address follow
 * the last one, so what is read is a list of elements and text outside them is passed over.
 */
object NfoXml {
    private const val MAX_DEPTH = 32
    private const val MAX_ELEMENTS = 20_000

    /** The top elements of [text], or none when it is not well formed. */
    fun read(text: String): List<NfoElement> {
        if (text.contains("<!DOCTYPE", ignoreCase = true) || text.contains("<!ENTITY", ignoreCase = true)) return emptyList()
        val top = NfoElement("")
        val open = arrayListOf(top)
        var count = 0
        var at = 0
        while (at < text.length) {
            val tag = text.indexOf('<', at)
            if (tag != at) open.last().addText(text.substring(at, if (tag < 0) text.length else tag), open.size)
            if (tag < 0) break
            at = when {
                text.startsWith("<!--", tag) -> after(text, "-->", tag + 4)
                text.startsWith("<?", tag) -> after(text, "?>", tag + 2)
                text.startsWith("<![CDATA[", tag) -> {
                    val end = text.indexOf("]]>", tag + 9)
                    if (end < 0) return emptyList()
                    if (open.size > 1) open.last().words.append(text, tag + 9, end)
                    end + 3
                }
                text.startsWith("</", tag) -> {
                    val end = text.indexOf('>', tag)
                    if (end < 0 || open.size == 1 || open.last().name != text.substring(tag + 2, end).trim()) return emptyList()
                    open.removeAt(open.lastIndex)
                    end + 1
                }
                else -> {
                    val end = tagEnd(text, tag + 1)
                    if (end < 0) return emptyList()
                    val closed = text[end - 1] == '/'
                    val name = text.substring(tag + 1, if (closed) end - 1 else end).takeWhile { !it.isWhitespace() }
                    if (name.isEmpty() || ++count > MAX_ELEMENTS || open.size > MAX_DEPTH) return emptyList()
                    val element = NfoElement(name)
                    open.last().inside += element
                    if (!closed) open += element
                    end + 1
                }
            }
            if (at < 0) return emptyList()
        }
        return if (open.size == 1) top.inside else emptyList()
    }

    private fun after(text: String, mark: String, from: Int): Int = text.indexOf(mark, from).let { if (it < 0) -1 else it + mark.length }

    /** Where the tag starting before [from] ends: a `>` inside a quoted attribute is not it. */
    private fun tagEnd(text: String, from: Int): Int {
        var quote: Char? = null
        for (i in from until text.length) {
            val c = text[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '>' -> return i
            }
        }
        return -1
    }

    private fun NfoElement.addText(raw: String, depth: Int) {
        if (depth > 1) words.append(if ('&' in raw) ENTITY.replace(raw) { character(it.groupValues[1]) ?: it.value } else raw)
    }

    private val ENTITY = Regex("""&(#\d{1,7}|#[xX][0-9a-fA-F]{1,6}|[a-z]{2,4});""")

    private fun character(name: String): String? = when (name) {
        "amp" -> "&"
        "lt" -> "<"
        "gt" -> ">"
        "quot" -> "\""
        "apos" -> "'"
        else -> {
            val code = if (name.startsWith("#x", ignoreCase = true)) name.drop(2).toIntOrNull(16) else name.drop(1).toIntOrNull()
            when {
                code == null || code < 0x20 && code != 9 && code != 10 && code != 13 || code in 0xD800..0xDFFF || code > 0x10FFFF -> null
                code < 0x10000 -> code.toChar().toString()
                else -> charArrayOf((0xD7C0 + (code shr 10)).toChar(), (0xDC00 + (code and 0x3FF)).toChar()).concatToString()
            }
        }
    }
}
