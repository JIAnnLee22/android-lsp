package dev.androidlsp

import java.nio.file.Path

/** Resource queries and analysis-only R for one selected compilation and immutable text snapshot. */
class ResourceIndex(snapshot: Snapshot) {
    private val files = snapshot.files.toMap()
    private val paths = files.keys.associateBy(Path::normalize)
    private val model = snapshot.model
    private val namespace = model.namespace?.takeIf { it != "android" && packageNamePattern.matches(it) }
    private val table = ResourceTable(model.resources, files)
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
    private val r = ResourceProjection(owner, table, paths.keys)
    private val xmlUses = table.documents.mapValues { (_, document) ->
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
    private val canReportMissing = namespace != null && model.issues.isEmpty() && model.classpath.isEmpty() && table.complete

    val diagnostics: Map<Path, List<Issue>> = buildMap {
        putAll(table.issues)
        if (canReportMissing) {
            for ((path, uses) in xmlUses) {
                if (table.documents[path]?.complete != true) continue
                val missing = uses.filter {
                    it.type == "string" && it.closed && resourceName.matches(it.name) && it.name !in table.names["string"].orEmpty()
                }
                    .map { missing(it.span, it.name) }
                if (missing.isNotEmpty()) put(path, (get(path).orEmpty() + missing).sortedBy { it.span.start })
            }
            for ((path, uses) in kotlinUses) {
                val missing = uses.filter {
                    it.type == "string" && it.closed && fieldNamePattern.matches(it.name) && !r.knownField(it.type, it.name)
                }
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
            val names = table.names[xml.type].orEmpty()
            val candidates = names.asSequence().filter { it.key.startsWith(prefix) }.map { (name, variants) ->
                Candidate(name, detail(variants), xml.span)
            }.toList()
            return answer(names[xml.name].orEmpty(), candidates)
        }
        for (kotlin in kotlinUses[key].orEmpty()) {
            val edit = kotlin.editAt(text, offset) ?: continue
            val prefix = text.substring(edit.start, minOf(edit.end, offset).coerceAtLeast(edit.start))
                .removePrefix("`").removeSuffix("`")
            val fields = r.fields[kotlin.type].orEmpty()
            val candidates = fields.asSequence().filter { it.key.startsWith(prefix) }.map { (name, variants) ->
                Candidate(kotlinSpelling(name), detail(variants), edit)
            }.toList()
            val definitions = if (kotlin.closed) fields[kotlin.name].orEmpty() else emptyList()
            return answer(definitions, candidates)
        }
        return null
    }

    private fun answer(declarations: List<ResourceDeclaration>, candidates: List<Candidate> = emptyList()) = Answer(
        candidates = candidates,
        definitions = declarations.map { it.target },
        hover = declarations.takeIf { it.isNotEmpty() }?.joinToString("\n") {
            "${it.type}/${it.name} [${it.configuration}]" + if (it.value.isNullOrEmpty()) "" else ": ${it.value}"
        },
    )

    private fun detail(variants: List<ResourceDeclaration>) =
        "${variants.first().type}/${variants.first().name} (${variants.map { it.configuration }.distinct().joinToString()})"

    private fun missing(span: Span, name: String) = Issue(span, "resource.missing-string", "Unknown string resource '$name'")

    private companion object {
        val packageNamePattern = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*")
        val fieldNamePattern = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}
