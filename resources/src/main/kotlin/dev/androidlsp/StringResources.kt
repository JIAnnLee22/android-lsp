package dev.androidlsp

import java.nio.file.Path

internal data class StringDeclaration(
    val xml: XmlString,
    val qualifiers: String,
    val layer: Int,
    val path: Path,
    val text: String,
) {
    val target get() = Target(path, xml.nameSpan)
    val configuration get() = qualifiers.ifEmpty { "default" }
}

internal class StringResources(roots: List<Path>, files: Map<Path, String>) {
    val documents: Map<Path, ResourceXml>
    val names: Map<String, List<StringDeclaration>>
    val issues: Map<Path, List<Issue>>
    val complete: Boolean

    init {
        val layers = roots.map(Path::normalize)
        val declarations = mutableListOf<StringDeclaration>()
        val parsed = linkedMapOf<Path, ResourceXml>()
        var valuesComplete = layers.isNotEmpty()
        for ((path, text) in files) {
            val file = path.normalize()
            if (file.fileName?.toString()?.endsWith(".xml") != true) continue
            val layer = layers.indices.filter { file.startsWith(layers[it]) }
                .maxWithOrNull(compareBy({ layers[it].nameCount }, { it })) ?: continue
            val relative = layers[layer].relativize(file)
            if (relative.nameCount != 2) continue
            val folder = relative.getName(0).toString()
            val isValues = folder == "values" || folder.startsWith("values-")
            val xml = ResourceXml(text, isValues)
            parsed[path] = xml
            if (!isValues) continue
            valuesComplete = valuesComplete && xml.complete
            val qualifiers = folder.removePrefix("values").removePrefix("-")
            xml.strings.forEach { declarations += StringDeclaration(it, qualifiers, layer, path, text) }
        }
        documents = parsed
        complete = valuesComplete

        val duplicateIssues = mutableMapOf<Path, MutableList<Issue>>()
        names = declarations.groupBy { it.xml.name }.toSortedMap().mapValues { (name, variants) ->
            variants.groupBy { it.qualifiers }.toSortedMap().values.flatMap { configurations ->
                val byLayer = configurations.groupBy { it.layer }
                for (sameLayer in byLayer.values.filter { it.size > 1 }) {
                    for (declaration in sameLayer) {
                        duplicateIssues.getOrPut(declaration.path, ::mutableListOf) += Issue(
                            declaration.xml.nameSpan, "resource.duplicate-string",
                            "Duplicate string '$name' in the same resource layer (${declaration.configuration})",
                        )
                    }
                }
                byLayer.getValue(byLayer.keys.max()).sortedWith(compareBy({ it.path.toString() }, { it.xml.nameSpan.start }))
            }
        }
        issues = duplicateIssues.mapValues { (_, list) -> list.sortedBy { it.span.start } }
    }
}
