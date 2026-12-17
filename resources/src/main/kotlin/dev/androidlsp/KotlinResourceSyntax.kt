package dev.androidlsp

internal data class KotlinUse(val type: String, val name: String, val span: Span, private val dotEnd: Int, val closed: Boolean) {
    fun editAt(text: String, offset: Int): Span? = when {
        offset >= span.start && offset <= span.end -> span
        offset in dotEnd until span.start && (dotEnd until offset).all { text[it] == ' ' || text[it] == '\t' } ->
            if (name.isEmpty()) Span(offset, offset) else span
        else -> null
    }
}

/** Recognizes a limited set of R receivers. It does not perform Kotlin name or type resolution. */
internal class KotlinResourceSyntax(private val text: String, java: Boolean = false) {
    private val tokens = Lexer(text).tokens()
    private val header = BooleanArray(tokens.size)
    private val imports = mutableMapOf<String, MutableList<String>>()
    private var starImport = false
    private var understoodHeader = true
    var packageName = ""
        private set
    val topLevelNames: Set<String>
    private val possibleShadows: Set<String>

    init {
        var i = 0
        var sawPackage = false
        while (i < tokens.size) {
            val keyword = tokens[i].symbol
            if (keyword != "package" && keyword != "import") {
                i++
                continue
            }
            val start = i++
            while (i < tokens.size && !tokens[i].newLine && tokens[i].symbol != ";") i++
            if (tokens.getOrNull(i)?.symbol in directiveContinuations) understoodHeader = false
            for (j in start until i) header[j] = true
            val directive = tokens.subList(start + 1, i)
            if (keyword == "package") {
                val name = dotted(directive)
                if (name == null || sawPackage) understoodHeader = false else packageName = name
                sawPackage = true
            } else if (!java) {
                val aliasAt = directive.indexOfFirst { it.symbol == "as" }
                val path = if (aliasAt < 0) directive else directive.take(aliasAt)
                val star = path.lastOrNull()?.symbol == "*"
                val name = dotted(if (star && path.getOrNull(path.size - 2)?.symbol == ".") path.dropLast(2) else path)
                val alias = if (aliasAt < 0) name?.substringAfterLast('.') else directive.getOrNull(aliasAt + 1)?.name
                when {
                    alias == null || name == null || (aliasAt >= 0 && (aliasAt != directive.size - 2 || star)) ->
                        understoodHeader = false
                    star -> starImport = true
                    else -> imports.getOrPut(alias, ::mutableListOf) += name
                }
            }
        }
        val topLevel = mutableSetOf<String>()
        val shadows = mutableSetOf<String>()
        var braces = 0
        var parentheses = 0
        for ((index, token) in tokens.withIndex()) {
            if (header[index]) continue
            val previous = tokens.getOrNull(index - 1)?.symbol
            val next = tokens.getOrNull(index + 1)?.symbol
            val name = token.name
            if (name != null && previous !in selectors && next !in selectors) shadows += name
            if (name != null && braces == 0 && parentheses == 0 &&
                (previous in declarations || previous == ">" && next == "(") && next !in selectors
            ) topLevel += name
            when (token.symbol) {
                "{" -> braces++
                "}" -> if (braces > 0) braces--
                "(" -> parentheses++
                ")" -> if (parentheses > 0) parentheses--
            }
        }
        topLevelNames = topLevel
        possibleShadows = shadows
    }

    fun uses(namespace: String, packageShadows: Set<String>): List<KotlinUse> {
        if (!understoodHeader) return emptyList()
        val owner = "$namespace.R"
        return buildList {
            for (i in 2 until tokens.lastIndex) {
                val type = tokens[i].name ?: continue
                if (type !in resourceTypes || header[i] || tokens[i + 1].symbol != "." || tokens[i - 1].symbol != ".") continue
                var head = i - 2
                if (tokens[head].name == null) continue
                while (head >= 2 && tokens[head - 1].symbol == "." && tokens[head - 2].name != null && !header[head - 2]) {
                    head -= 2
                }
                if (header[head] || tokens.getOrNull(head - 1)?.symbol in selectors) continue
                val first = tokens[head].name ?: continue
                if (first in possibleShadows || first in packageShadows) continue
                val binding = imports[first]
                val owned = if (head == i - 2) {
                    if (binding != null) binding.singleOrNull() == owner else first == "R" && packageName == namespace && !starImport
                } else {
                    binding == null && !starImport && (head until i - 1 step 2).joinToString(".") { tokens[it].name.orEmpty() } == owner
                }
                if (!owned) continue

                val dotEnd = tokens[i + 1].span.end
                val member = tokens.getOrNull(i + 2)?.takeIf { it.name != null || it.symbol.startsWith('`') }
                if (member != null) {
                    val name = member.name ?: member.symbol.removePrefix("`")
                    add(KotlinUse(type, name, member.span, dotEnd, member.name != null))
                } else {
                    var end = dotEnd
                    while (text.getOrNull(end) == ' ' || text.getOrNull(end) == '\t') end++
                    add(KotlinUse(type, "", Span(end, end), dotEnd, false))
                }
            }
        }
    }

    private fun dotted(sequence: List<Token>): String? {
        if (sequence.isEmpty() || sequence.size % 2 == 0) return null
        for ((i, token) in sequence.withIndex()) {
            if (if (i % 2 == 0) token.name == null else token.symbol != ".") return null
        }
        return sequence.filterIndexed { i, _ -> i % 2 == 0 }.joinToString(".") { it.name!! }
    }

    private data class Token(val symbol: String, val name: String?, val span: Span, val newLine: Boolean)

    private class Lexer(private val text: String) {
        private var pos = 0

        fun tokens() = buildList {
            var newLine = true
            while (pos < text.length) {
                val start = pos
                val c = text[pos]
                var name: String? = null
                val symbol = when {
                    c.isWhitespace() || c == '\uFEFF' -> {
                        if (c == '\n' || c == '\r') newLine = true
                        pos++
                        continue
                    }
                    starts("//") || (pos == 0 && starts("#!")) -> {
                        lineComment()
                        continue
                    }
                    starts("/*") -> {
                        blockComment()
                        if (!newLine) newLine = (start until pos).any { text[it] == '\n' || text[it] == '\r' }
                        continue
                    }
                    c == '"' || c == '\'' -> {
                        literal(0)
                        ""
                    }
                    c == '`' -> {
                        pos++
                        while (pos < text.length && text[pos] !in "`\n\r") pos++
                        if (text.getOrNull(pos) == '`') {
                            name = text.substring(start + 1, pos)
                            pos++
                        }
                        text.substring(start, pos)
                    }
                    c == '_' || Character.isLetter(text.codePointAt(pos)) -> {
                        pos += Character.charCount(text.codePointAt(pos))
                        while (pos < text.length && (text[pos] == '_' || Character.isLetterOrDigit(text.codePointAt(pos)))) {
                            pos += Character.charCount(text.codePointAt(pos))
                        }
                        text.substring(start, pos).also { if (!isKotlinKeyword(it)) name = it }
                    }
                    starts("?.") || starts("::") -> text.substring(start, (pos + 2).also { pos = it })
                    else -> c.toString().also { pos++ }
                }
                add(Token(symbol, name, Span(start, pos), newLine))
                newLine = false
            }
        }

        private fun literal(depth: Int) {
            if (depth >= 64) {
                pos = text.length
                return
            }
            val quote = text[pos]
            val triple = starts("\"\"\"")
            pos += if (triple) 3 else 1
            while (pos < text.length) {
                when {
                    triple && starts("\"\"\"") -> {
                        // The final three quotes close a raw string; extra preceding quotes are content.
                        pos += 3
                        while (text.getOrNull(pos) == '"') pos++
                        return
                    }
                    !triple && text[pos] == quote -> { pos++; return }
                    !triple && text[pos] in "\r\n" -> return
                    !triple && text[pos] == '\\' -> pos = minOf(text.length, pos + 2)
                    quote == '"' && starts("\${") -> template(depth)
                    else -> pos++
                }
            }
        }

        private fun template(depth: Int) {
            pos += 2
            var braces = 1
            while (pos < text.length && braces > 0) {
                when {
                    starts("/*") -> blockComment()
                    starts("//") -> lineComment()
                    text[pos] in "\"'" -> literal(depth + 1)
                    text[pos] == '`' -> {
                        pos++
                        while (pos < text.length && text[pos] !in "`\n\r") pos++
                        if (text.getOrNull(pos) == '`') pos++
                    }
                    else -> when (text[pos++]) {
                        '{' -> braces++
                        '}' -> braces--
                    }
                }
            }
        }

        private fun blockComment() {
            pos += 2
            var depth = 1
            while (pos < text.length && depth > 0) {
                when {
                    starts("/*") -> { depth++; pos += 2 }
                    starts("*/") -> { depth--; pos += 2 }
                    else -> pos++
                }
            }
        }

        private fun lineComment() {
            while (pos < text.length && text[pos] !in "\r\n") pos++
        }

        private fun starts(prefix: String) = text.startsWith(prefix, pos)
    }

    private companion object {
        val selectors = setOf(".", "?.", "::")
        val directiveContinuations = setOf(".", "*", "as")
        val declarations = setOf("class", "interface", "object", "typealias", "val", "var", "fun", "enum", "record")
    }
}
