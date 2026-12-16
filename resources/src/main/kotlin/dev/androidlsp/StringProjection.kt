package dev.androidlsp

import java.nio.file.Path

private val hardKeywords = setOf(
    "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in", "interface",
    "is", "null", "object", "package", "return", "super", "this", "throw", "true", "try", "typealias",
    "typeof", "val", "var", "when", "while",
)

internal fun isKotlinKeyword(name: String) = name in hardKeywords
internal fun kotlinSpelling(name: String) = if (isKotlinKeyword(name) || name.all { it == '_' }) "`$name`" else name

internal class StringProjection(
    namespace: String?,
    resources: StringResources,
    occupiedPaths: Set<Path>,
) {
    private val binaryRoot = namespace?.replace('.', '/')?.plus("/R")
    private val byField = resources.names.keys.groupBy { it.replace('.', '_') }
    val fields = if (namespace == null) emptyMap() else byField.mapNotNull { (field, originals) ->
        // Two different XML names cannot both claim the same Kotlin field.
        originals.singleOrNull()?.let { field to resources.names.getValue(it) }
    }.toMap().toSortedMap()

    private val definitions = mutableMapOf<Span, List<StringDeclaration>>()
    val path = namespace?.let {
        val dir = Path.of(".android-lsp", "virtual", namespace.replace('.', '/')).toAbsolutePath().normalize()
        generateSequence(0) { it + 1 }.map { suffix ->
            dir.resolve(if (suffix == 0) "R.kt" else "R.$suffix.kt")
        }.first { it !in occupiedPaths }
    }

    val files = if (path == null || namespace == null) emptyMap() else mapOf(path to buildString {
        append("package ").append(namespace.split('.').joinToString(".", transform = ::kotlinSpelling)).append("\n\n")
        append("// Analysis-only R.string. Values are not Android resource IDs.\nobject R {\n    object string {\n")
        fields.entries.forEachIndexed { ordinal, (name, declarations) ->
            append("        const val ")
            val start = length
            append(kotlinSpelling(name))
            definitions[Span(start, length)] = declarations
            append(": Int = ").append(ordinal + 1).append('\n')
        }
        append("    }\n}\n")
    })

    fun lookup(offset: Int): List<StringDeclaration>? = definitions.entries.firstOrNull { (span) ->
        offset >= span.start && offset < span.end
    }?.value

    fun knownField(name: String) = name in byField

    fun shadowsClass(internalName: String): Boolean = binaryRoot?.let { root ->
        internalName == root || internalName.startsWith("$root\$")
    } ?: false
}
