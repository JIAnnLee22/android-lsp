package dev.androidlsp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipFile

fun main(args: Array<String>) {
    val classes = Path.of(args.single())
    val root = Files.createTempDirectory("android-lsp-a06-validation-")
    try {
        validate(root, classes)
    } finally {
        Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
    println("A06 passed: in-memory R.string, XML definition, stale binary exclusion, retained classes, cache reuse and cleanup")
}

private fun validate(root: Path, classes: Path) {
    val kt = root.resolve("Use.kt")
    val res = root.resolve("res")
    val xml = res.resolve("values/strings.xml")
    val xmlText = """<resources><string name="fresh">✨</string></resources>"""
    val basic = Compilation("debug", "sample.app", "sample.app.debug", null, listOf(root), listOf(res), emptyList())
    val original = Snapshot(basic, mapOf(kt to "package sample.app\nfun current() = R.string.fresh\n", xml to xmlText))
    val stale = root.resolve("stale.jar").also { writeJar(it, classes, includeBinaries = true) }
    val clean = root.resolve("clean.jar").also { writeJar(it, classes, includeBinaries = false) }
    val originalStale = Files.readAllBytes(stale)
    val outputs = mutableSetOf<Path>()
    Projection().use { projection ->
        KotlinEngine().use { engine ->
            fun checkDefinition(snapshot: Snapshot, resources: ResourceIndex, analysis: KotlinAnalysis) {
                val text = snapshot.files.getValue(kt)
                val target = analysis.query(kt, text.indexOf("fresh") + 2).definitions.single()
                check(target.path in resources.projection)
                check(Files.notExists(target.path)) { "Virtual source was written to disk: ${target.path}" }
                val name = xmlText.indexOf("fresh")
                check(resources.query(target.path, target.span.start)?.definitions == listOf(Target(xml, Span(name, name + 5))))
            }
            val unbuiltResources = ResourceIndex(original)
            val unbuilt = projection.mount(original, unbuiltResources)
            val unbuiltResult = engine.analyze(unbuilt)
            check(unbuilt.model.classpath.isEmpty())
            check(unbuiltResult.diagnostics[kt].orEmpty().isEmpty()) { unbuiltResult.diagnostics.toString() }
            checkDefinition(unbuilt, unbuiltResources, unbuiltResult)

            val binaryOnly = Snapshot(basic.copy(classpath = listOf(stale)), mapOf(
                kt to "package sample.app\nfun old() = R.string.removed\n",
            ))
            val baseline = engine.analyze(binaryOnly)
            check(baseline.diagnostics[kt].orEmpty().isEmpty()) { baseline.diagnostics.toString() }
            val noNamespace = binaryOnly.copy(model = binaryOnly.model.copy(namespace = null))
            check(projection.mount(noNamespace, ResourceIndex(noNamespace)) === noNamespace)

            val text = """
                package sample.app
                import sample.app.R.id as Stale
                fun current() = R.string.fresh
                fun old() = R.string.removed
                fun oldViaImport() = Stale()
                fun oldViaJava() = Library.staleReturn().staleField
                fun keep(): String = Library.keep()
                fun other(): Int = other.R.string.retained
            """.trimIndent()
            val missing = root.resolve("absent.jar")
            val snapshot = Snapshot(basic.copy(classpath = listOf(clean, stale, missing)), original.files + (kt to text))
            val resources = ResourceIndex(snapshot)
            val mounted = projection.mount(snapshot, resources)
            val replacement = mounted.model.classpath[1]
            outputs.add(replacement)
            check(replacement != stale && mounted.model.classpath == listOf(clean, replacement, missing))
            check(snapshot.model.classpath == listOf(clean, stale, missing))
            check(Files.readAllBytes(stale).contentEquals(originalStale))
            checkFiltered(replacement)
            ZipFile(replacement.toFile()).use { zip ->
                check(zip.getInputStream(zip.getEntry("marker.txt")).use { it.readBytes().decodeToString() } == "retained archive resource")
                check(zip.getEntry("META-INF/MANIFEST.MF") != null)
            }

            val result = engine.analyze(mounted)
            val problems = result.diagnostics[kt].orEmpty().map { it.code to text.substring(it.span.start, it.span.end) }
            check("UNRESOLVED_REFERENCE" to "removed" in problems) { problems.toString() }
            check(problems.any { (code, token) -> code.startsWith("UNRESOLVED_") && token == "Stale" }) { problems.toString() }
            check(problems.any { (code, token) -> code.startsWith("UNRESOLVED_") && token == "staleField" }) { problems.toString() }
            check(problems.all { (_, token) -> token in setOf("id", "removed", "Stale", "staleReturn", "staleField") }) { problems.toString() }
            check(result.query(kt, text.indexOf("Library.keep") + "Library.k".length).hover?.contains("kotlin.String") == true)
            check(result.query(kt, text.lastIndexOf("retained") + 2).hover?.contains("kotlin.Int") == true)
            checkDefinition(mounted, resources, result)

            val edit = snapshot.copy(files = snapshot.files + (xml to "<resources/>"))
            val edited = projection.mount(edit, ResourceIndex(edit))
            check(edited.model.classpath == mounted.model.classpath)
            val editedResult = engine.analyze(edited)
            check(editedResult.diagnostics[kt].orEmpty().any {
                it.code == "UNRESOLVED_REFERENCE" && text.substring(it.span.start, it.span.end) == "fresh"
            }) { editedResult.diagnostics.toString() }
            check(Files.notExists(kt) && Files.notExists(xml))

            // Rebuilding at the same path must invalidate the cached archive decision.
            Files.copy(clean, stale, REPLACE_EXISTING)
            check(projection.mount(snapshot, resources).model.classpath == listOf(clean, stale, missing))

            val dirSnapshot = snapshot.copy(model = snapshot.model.copy(classpath = listOf(classes)))
            val directoryJar = projection.mount(dirSnapshot, ResourceIndex(dirSnapshot)).model.classpath.single()
            outputs.add(directoryJar)
            check(directoryJar != classes)
            checkFiltered(directoryJar)
            val dirEdit = dirSnapshot.copy(files = edit.files)
            check(projection.mount(dirEdit, ResourceIndex(dirEdit)).model.classpath.single() == directoryJar)
        }
    }
    check(outputs.all { Files.notExists(it) && Files.notExists(it.parent) }) { "Filtered JARs survived close: $outputs" }
}

private fun checkFiltered(jar: Path) = ZipFile(jar.toFile()).use { zip ->
    val entries = zip.entries().asSequence().map { it.name }.toSet()
    check(entries.none { it.contains("sample/app/R.class") || it.contains("sample/app/R\$") }) { entries.toString() }
    check("sample/app/Library.class" in entries && "other/R\$string.class" in entries) { entries.toString() }
}

private fun writeJar(jar: Path, classes: Path, includeBinaries: Boolean) {
    val manifest = Manifest().apply {
        mainAttributes.putValue("Manifest-Version", "1.0")
        if (includeBinaries) mainAttributes.putValue("Multi-Release", "true")
    }
    JarOutputStream(Files.newOutputStream(jar), manifest).use { output ->
        fun add(name: String, bytes: ByteArray) {
            output.putNextEntry(JarEntry(name))
            output.write(bytes)
            output.closeEntry()
        }
        add("marker.txt", "retained archive resource".toByteArray())
        if (includeBinaries) {
            Files.walk(classes).use { paths ->
                paths.filter(Files::isRegularFile).forEach { path ->
                    val name = classes.relativize(path).joinToString("/")
                    val bytes = Files.readAllBytes(path)
                    add(name, bytes)
                    if (name == "sample/app/R\$string.class") add("META-INF/versions/17/$name", bytes)
                }
            }
        }
    }
}
