package dev.androidlsp

import java.nio.file.Path

internal val resourceTypes = setOf("string", "drawable", "layout", "id")

internal data class ResourceDeclaration(
    val type: String,
    val name: String,
    val target: Target,
    val qualifiers: String,
    val layer: Int,
    val value: String? = null,
) {
    val configuration get() = qualifiers.ifEmpty { "default" }
}

internal class ResourceTable(roots: List<Path>, files: Map<Path, String>) {
    val documents = linkedMapOf<Path, ResourceXml>()
    val names: Map<String, Map<String, List<ResourceDeclaration>>>
    val issues: Map<Path, List<Issue>>
    val complete: Boolean

    init {
        val layers = roots.map(Path::normalize)
        val declarations = mutableListOf<ResourceDeclaration>()
        var valuesComplete = layers.isNotEmpty()
        for ((path, text) in files) {
            val file = path.normalize()
            val dir = file.parent ?: continue
            val layer = layers.lastIndexOf(dir.parent ?: continue)
            if (layer < 0) continue
            val folder = dir.fileName.toString()
            val type = folder.substringBefore('-')
            val qualifiers = folder.substringAfter('-', "")
            val filename = file.fileName.toString()
            val isXml = filename.endsWith(".xml")
            if (type == "drawable" || (type == "layout" && isXml)) {
                val name = filename.substringBeforeLast('.').removeSuffix(".9")
                if (fileResourceName.matches(name)) {
                    declarations += ResourceDeclaration(type, name, Target(path, Span(0, 0)), qualifiers, layer)
                }
            }
            if (!isXml) continue
            val xml = ResourceXml(text, type == "values")
            documents[path] = xml
            for ((name, span) in xml.ids) {
                declarations += ResourceDeclaration("id", name, Target(path, span), qualifiers, layer)
            }
            if (type != "values") continue
            valuesComplete = valuesComplete && xml.complete
            for (string in xml.strings) {
                val value = string.valueSpan?.let { text.substring(it.start, it.end).trim() }
                declarations += ResourceDeclaration("string", string.name, Target(path, string.nameSpan), qualifiers, layer, value)
            }
        }
        complete = valuesComplete
        val duplicates = mutableMapOf<Path, MutableList<Issue>>()
        names = declarations.groupBy { it.type }.mapValues { (type, entries) ->
            entries.groupBy { it.name }.toSortedMap().mapValues { (name, variants) ->
                variants.groupBy { it.qualifiers }.toSortedMap().values.flatMap { configurations ->
                    val byLayer = configurations.groupBy { it.layer }
                    if (type == "string") {
                        for (sameLayer in byLayer.values.filter { it.size > 1 }) {
                            for (declaration in sameLayer) {
                                duplicates.getOrPut(declaration.target.path, ::mutableListOf) += Issue(
                                    declaration.target.span, "resource.duplicate-string",
                                    "Duplicate string '$name' in the same resource layer (${declaration.configuration})",
                                )
                            }
                        }
                    }
                    byLayer.getValue(byLayer.keys.max()).sortedWith(compareBy({ it.target.path.toString() }, { it.target.span.start }))
                }
            }
        }
        issues = duplicates.mapValues { (_, list) -> list.sortedBy { it.span.start } }
    }

    private companion object {
        val fileResourceName = Regex("[a-z_][a-z0-9_]*")
    }
}
