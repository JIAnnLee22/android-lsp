package dev.androidlsp

import java.nio.file.Path

/** Resource queries and analysis-only R.string for one selected compilation and immutable text snapshot. */
class ResourceIndex(snapshot: Snapshot) {
    private val files = snapshot.files.toMap()
    private val paths = files.keys.associateBy(Path::normalize)
    private val model = snapshot.model
    private val namespace = model.namespace?.takeIf { it != "android" && packageNamePattern.matches(it) }
    private val strings = StringResources(model.resources, files)
    private val sourceRoots = model.sources.map(Path::normalize)
    private val sources = files.mapNotNull { (path, text) ->
        val extension = path.fileName?.toString()?.substringAfterLast('.')
        val absoluteOrRelative = path.normalize()
        if ((extension == "kt" || extension == "java") && sourceRoots.any { absoluteOrRelative.startsWith(it) }) {
            path to KotlinResourceSyntax(text, java = extension == "java")
        } else null
    }.toMap()
    private val packageSymbols = sources.values.groupBy { it.packageName }.mapValues { (_, sources) ->
        sources.flatMap { it.topLevelNames }.toSet()
    }
    private val owner = namespace?.takeUnless { "R" in packageSymbols[it].orEmpty() }
    private val r = StringProjection(owner, strings, paths.keys)
    private val xmlUses = strings.documents.mapValues { (_, document) ->
        document.uses.filter { it.namespace == null || it.namespace == namespace }
    }
    private val kotlinUses = if (owner == null) emptyMap() else sources.filterKeys { it.toString().endsWith(".kt") }
        .mapValues { (_, syntax) -> syntax.uses(owner, packageSymbols[syntax.packageName].orEmpty()) }

    /** Mount as sources in the analysis session, not as files in the user's project. */
    val projection: Map<Path, String> = r.files

    /**
     * Filter these JVM internal class names (e.g. `sample/app/R$string`) from binary lookup
     * when mounting [projection]. Filter per class, never discard the containing JAR or directory.
     */
    fun shadowsBinaryClass(internalName: String): Boolean = r.shadowsClass(internalName)

    // The model does not distinguish boot/project/AAR dependencies, or specify R transitivity.
    // Nonempty classpaths may contain invisible resource contributors. Never infer missing from them.
    private val canReportMissing = namespace != null && model.issues.isEmpty() && model.classpath.isEmpty() && strings.complete

    val diagnostics: Map<Path, List<Issue>> = buildMap {
        putAll(strings.issues)
        if (canReportMissing) {
            for ((path, uses) in xmlUses) {
                if (strings.documents[path]?.complete != true) continue
                val missing = uses.filter { it.closed && resourceName.matches(it.name) && it.name !in strings.names }
                    .map { missing(it.span, it.name) }
                if (missing.isNotEmpty()) put(path, (get(path).orEmpty() + missing).sortedBy { it.span.start })
            }
            for ((path, uses) in kotlinUses) {
                val missing = uses.filter { it.closed && fieldNamePattern.matches(it.name) && !r.knownField(it.name) }
                    .map { missing(it.span, it.name) }
                if (missing.isNotEmpty()) put(path, missing)
            }
        }
    }

    /** Offset and returned ranges are UTF-16. Null means that this index does not own the position. */
    fun query(path: Path, offset: Int): Answer? {
        val normalized = path.normalize()
        if (normalized == r.path) return r.lookup(offset)?.let { answer(it) }
        val key = paths[normalized] ?: return null
        val text = files.getValue(key)
        if (offset !in 0..text.length) return null
        val xml = xmlUses[key]?.firstOrNull { offset in it.span.start..it.span.end }
        if (xml != null) {
            val prefix = text.substring(xml.span.start, offset)
            val candidates = strings.names.asSequence().filter { it.key.startsWith(prefix) }.map { (name, variants) ->
                Candidate(name, detail(variants), xml.span)
            }.toList()
            return answer(strings.names[xml.name].orEmpty(), candidates)
        }
        for (kotlin in kotlinUses[key].orEmpty()) {
            val edit = kotlin.editAt(text, offset) ?: continue
            val prefix = text.substring(edit.start, minOf(edit.end, offset).coerceAtLeast(edit.start))
                .removePrefix("`").removeSuffix("`")
            val candidates = r.fields.asSequence().filter { it.key.startsWith(prefix) }.map { (name, variants) ->
                Candidate(kotlinSpelling(name), detail(variants), edit)
            }.toList()
            val definitions = if (kotlin.closed) r.fields[kotlin.name].orEmpty() else emptyList()
            return answer(definitions, candidates)
        }
        return null
    }

    private fun answer(declarations: List<StringDeclaration>, candidates: List<Candidate> = emptyList()) = Answer(
        candidates = candidates,
        definitions = declarations.map { it.target },
        hover = declarations.takeIf { it.isNotEmpty() }?.joinToString("\n") {
            val value = it.xml.valueSpan?.let { span -> it.text.substring(span.start, span.end).trim() }
            "string/${it.xml.name} [${it.configuration}]" + if (value.isNullOrEmpty()) "" else ": $value"
        },
    )

    private fun detail(variants: List<StringDeclaration>) =
        "string/${variants.first().xml.name} (${variants.map { it.configuration }.distinct().joinToString()})"

    private fun missing(span: Span, name: String) = Issue(span, "resource.missing-string", "Unknown string resource '$name'")

    private companion object {
        val packageNamePattern = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*")
        val fieldNamePattern = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}
