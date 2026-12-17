package dev.androidlsp

internal val resourceName = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)*")

internal data class XmlString(val name: String, val nameSpan: Span, val valueSpan: Span?)
internal data class XmlUse(val namespace: String?, val type: String, val name: String, val span: Span, val closed: Boolean)

/** A range scanner, not a validating XML parser. No entity resolution, I/O or DOM offsets. */
internal class ResourceXml(private val text: String, private val isValues: Boolean) {
    val strings: List<XmlString> get() = declarations
    val ids = mutableListOf<Pair<String, Span>>()
    val uses: List<XmlUse> get() = references
    var complete: Boolean = true
        private set

    private val declarations = mutableListOf<XmlString>()
    private val references = mutableListOf<XmlUse>()
    private val stack = mutableListOf<Element>()
    private var seenRoot = false
    private var pos = 0

    init {
        while (pos < text.length) {
            when {
                text[pos] != '<' -> content()
                text.startsWith("<!--", pos) -> skipThrough("-->", 4)
                text.startsWith("<![CDATA[", pos) -> skipThrough("]]>", 9)
                text.startsWith("<?", pos) -> skipThrough("?>", 2)
                text.startsWith("<!", pos) -> declaration()
                text.startsWith("</", pos) -> endTag()
                else -> startTag()
            }
        }
        if (!seenRoot || stack.isNotEmpty()) complete = false
        // Keep names already read even if their bodies or closing tags are unfinished.
        stack.forEach { it.save(null) }
    }

    private data class Element(val tag: String, val bodyStart: Int, val resource: Pair<String, Span>?)

    private fun Element.save(value: Span?) {
        resource?.let { (name, span) -> declarations += XmlString(name, span, value) }
    }

    private fun content() {
        val start = pos
        pos = text.indexOf('<', pos).let { if (it < 0) text.length else it }
        if (stack.isNotEmpty()) reference(start, pos, pos < text.length)
        else if ((start until pos).any { !text[it].isWhitespace() && !(it == 0 && text[it] == '\uFEFF') }) {
            complete = false
        }
    }

    private fun startTag() {
        pos++
        val tag = name()
        if (tag.isEmpty()) {
            complete = false
            return
        }
        val attributes = linkedMapOf<String, Span>()
        var selfClosing = false
        var closed = false
        while (pos < text.length) {
            whitespace()
            if (text.startsWith("/>", pos)) {
                pos += 2
                selfClosing = true
                closed = true
                break
            }
            if (at('>')) {
                pos++
                closed = true
                break
            }
            if (at('<') || pos == text.length) break
            val attr = name()
            if (attr.isEmpty()) {
                complete = false
                pos++
                continue
            }
            whitespace()
            if (!at('=')) {
                complete = false
                continue
            }
            pos++
            whitespace()
            val quote = text.getOrNull(pos)
            if (quote != '"' && quote != '\'') {
                complete = false
                continue
            }
            val start = ++pos
            while (pos < text.length && text[pos] != quote && text[pos] != '<') pos++
            val quoted = at(quote)
            if (!quoted) complete = false
            val span = Span(start, pos)
            if (attributes.putIfAbsent(attr, span) != null) complete = false
            if (attr != "xmlns" && !attr.startsWith("xmlns:")) {
                // In an unfinished quoted attribute, '>' may be the editor's existing tag end.
                val end = if (quoted) pos else (start until pos).firstOrNull { text[it] == '>' } ?: pos
                reference(start, end, quoted)
            }
            if (quoted) pos++
        }
        if (!closed) {
            complete = false
            return
        }
        if (stack.isEmpty()) {
            if (seenRoot || (isValues && tag != "resources")) complete = false
            seenRoot = true
        }
        val resource = if (isValues && stack.size == 1 && stack[0].tag == "resources" &&
            (tag == "string" || (tag == "item" && attributes["type"]?.let(::decode) == "string"))
        ) {
            val span = attributes["name"]
            val value = span?.let(::decode)
            if (value == null || !resourceName.matches(value)) {
                complete = false
                null
            } else value to span
        } else null
        if (isValues && tag == "item" && stack.size == 1 && attributes["type"]?.let(::decode) == "id") {
            attributes["name"]?.let { span ->
                decode(span)?.takeIf(resourceName::matches)?.let { ids += it to span }
            }
        }
        if (isValues && tag == "item" && attributes["type"]?.let(::decode) == null) complete = false
        val element = Element(tag, pos, resource)
        if (selfClosing) element.save(Span(pos - 2, pos - 2)) else stack += element
    }

    private fun endTag() {
        val bodyEnd = pos
        pos += 2
        val tag = name()
        whitespace()
        if (at('>')) pos++ else complete = false
        val match = stack.indexOfLast { it.tag == tag }
        if (match != stack.lastIndex || match < 0) complete = false
        if (match >= 0) {
            while (stack.lastIndex > match) stack.removeAt(stack.lastIndex).save(null)
            val element = stack.removeAt(match)
            element.save(Span(element.bodyStart, bodyEnd))
        }
    }

    private fun reference(start: Int, end: Int, closed: Boolean) {
        var first = start
        var last = end
        while (first < last && text[first].isWhitespace()) first++
        while (last > first && text[last - 1].isWhitespace()) last--
        if (last - first < 4 || text[first] != '@') return
        val match = resourceUse.matchEntire(text.subSequence(first, last)) ?: return
        val type = match.groupValues[2]
        val name = match.groupValues[3]
        val span = Span(last - name.length, last)
        if (type == "+id") {
            if (closed && match.groups[1] == null && resourceName.matches(name)) ids += name to span
        } else references += XmlUse(match.groups[1]?.value, type, name, span, closed)
    }

    /** Decode only XML's predefined and numeric entities; never expand a declared entity. */
    private fun decode(span: Span): String? {
        val raw = text.substring(span.start, span.end)
        if ('&' !in raw) return raw
        val result = StringBuilder()
        var i = 0
        while (i < raw.length) {
            if (raw[i] != '&') {
                result.append(raw[i++])
                continue
            }
            val end = raw.indexOf(';', i + 1)
            if (end < 0) return null
            val entity = raw.substring(i + 1, end)
            val code = when (entity) {
                "amp" -> '&'.code
                "lt" -> '<'.code
                "gt" -> '>'.code
                "apos" -> '\''.code
                "quot" -> '"'.code
                else -> when {
                    entity.startsWith("#x") -> entity.substring(2).toIntOrNull(16)
                    entity.startsWith('#') -> entity.substring(1).toIntOrNull()
                    else -> null
                }
            } ?: return null
            if (!Character.isValidCodePoint(code) || code in 0xD800..0xDFFF) return null
            result.appendCodePoint(code)
            i = end + 1
        }
        return result.toString()
    }

    private fun declaration() {
        // A DOCTYPE may contain quoted '>' and an internal subset. Skip it as one unit.
        pos += 2
        var depth = 0
        var quote: Char? = null
        while (pos < text.length) {
            if (quote == null && text.startsWith("<!--", pos)) {
                skipThrough("-->", 4)
                continue
            }
            val c = text[pos++]
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '[' -> depth++
                c == ']' && depth > 0 -> depth--
                c == '>' && depth == 0 -> return
            }
        }
        complete = false
    }

    private fun skipThrough(marker: String, prefixLength: Int) {
        val end = text.indexOf(marker, pos + prefixLength)
        if (end < 0) complete = false
        pos = if (end < 0) text.length else end + marker.length
    }

    private fun whitespace() {
        while (pos < text.length && text[pos].isWhitespace()) pos++
    }

    private fun name(): String {
        val start = pos
        while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] in "_:-.")) pos++
        return text.substring(start, pos)
    }

    private fun at(c: Char): Boolean = text.getOrNull(pos) == c

    private companion object {
        val resourceUse = Regex("@(?:([A-Za-z_][A-Za-z0-9_.]*):)?(string|drawable|layout|[+]?id)/([A-Za-z0-9_.]*)")
    }
}
