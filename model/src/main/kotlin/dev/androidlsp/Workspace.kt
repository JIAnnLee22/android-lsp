package dev.androidlsp

import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileVisitResult
import java.nio.file.FileVisitResult.CONTINUE
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Collections

private val imageExtensions = setOf("png", "webp", "jpg", "jpeg", "gif")

/** Single-threaded workspace. Relative paths are resolved against [root]. */
class Workspace(val root: Path) {
    private data class Document(val text: String, val version: Int)

    private val base = root.toAbsolutePath().normalize()
    private var model = Compilation("", null, null, null, emptyList(), emptyList(), emptyList())
    private var sources = emptySet<Path>()
    private var resources = emptySet<Path>()
    private val documents = mutableMapOf<Path, Document>()
    private val disk = linkedMapOf<Path, String>()
    private var cached: Snapshot? = null

    fun load(model: Compilation): Snapshot {
        this.model = model.copy(
            sources = immutableList(model.sources),
            resources = immutableList(model.resources),
            classpath = immutableList(model.classpath),
            issues = immutableList(model.issues),
            generatedSources = immutableList(model.generatedSources),
        )
        sources = this.model.sources.mapTo(hashSetOf(), ::key)
        resources = this.model.resources.mapTo(hashSetOf(), ::key)
        disk.clear()
        // Walk overlapping roots together, but still filter each file by its own kind of root.
        val roots = sources + resources
        for (path in roots.filterNot { inside(it.parent, roots) }.sorted()) {
            if (!hasSymlink(path)) scan(path)
        }
        cached = null
        return snapshot()
    }

    fun open(path: Path, text: String, version: Int) {
        val pathKey = key(path)
        documents[pathKey] = Document(text, version)
        if (includes(pathKey)) cached = null
    }

    fun change(path: Path, version: Int, edits: List<Change>): Boolean {
        val pathKey = key(path)
        val document = documents[pathKey] ?: return false
        if (version <= document.version) return false
        var text = document.text
        for ((start, end, replacement) in edits) {
            if (start == null && end == null) {
                text = replacement
            } else {
                if (start == null || end == null) return false
                val lines = Lines(text)
                val (from, to) = try {
                    lines.offset(start) to lines.offset(end)
                } catch (_: IllegalArgumentException) {
                    return false
                }
                if (from > to) return false
                text = text.replaceRange(from, to, replacement)
            }
        }
        documents[pathKey] = Document(text, version)
        if (text != document.text && includes(pathKey)) cached = null
        return true
    }

    fun close(path: Path) {
        val pathKey = key(path)
        if (documents.remove(pathKey) != null) diskChanged(pathKey)
    }

    fun diskChanged(path: Path) {
        val pathKey = key(path)
        if (!includes(pathKey) || pathKey in documents) return
        val text = if (!hasSymlink(pathKey) && Files.isRegularFile(pathKey, NOFOLLOW_LINKS)) snapshotText(pathKey) else null
        if (text == null) disk.remove(pathKey) else disk[pathKey] = text
        cached = null
    }

    fun snapshot(): Snapshot = cached ?: run {
        val files = LinkedHashMap(disk)
        for ((path, document) in documents) {
            if (includes(path)) files[path] = document.text
        }
        Snapshot(model, Collections.unmodifiableMap(files)).also { cached = it }
    }

    fun versions(): Map<Path, Int> = Collections.unmodifiableMap(documents.mapValues { it.value.version })

    private fun key(path: Path): Path = base.resolve(path).normalize()

    private fun includes(path: Path): Boolean = when (path.fileName?.toString()?.substringAfterLast('.', "")) {
        "kt" -> inside(path, sources)
        "xml" -> inside(path, resources)
        in imageExtensions -> isDrawable(path) && inside(path, resources)
        else -> false
    }

    private fun isDrawable(path: Path) = path.parent?.fileName?.toString()?.substringBefore('-') == "drawable"

    // Image targets have a URI and a zero-width definition, never decode their binary payload.
    private fun snapshotText(path: Path) =
        if (path.fileName.toString().substringAfterLast('.') in imageExtensions) "" else readText(path)

    private fun scan(root: Path) {
        try {
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile && includes(file)) snapshotText(file)?.let { disk[file] = it }
                    return CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException) = CONTINUE

                override fun postVisitDirectory(dir: Path, exc: IOException?) = CONTINUE
            })
        } catch (_: IOException) {
            // Roots may disappear or be unreadable; keep any files we could read.
        }
    }
}

private fun inside(path: Path?, roots: Set<Path>): Boolean {
    var current = path
    while (current != null) {
        if (current in roots) return true
        current = current.parent
    }
    return false
}

private fun hasSymlink(path: Path): Boolean {
    // Check ancestors first: even a metadata check on a leaf follows a linked parent.
    var current = path.root
    for (component in path) {
        current = current.resolve(component)
        if (Files.isSymbolicLink(current)) return true
    }
    return false
}

private fun readText(path: Path): String? = try {
    Files.newInputStream(path, NOFOLLOW_LINKS).bufferedReader(Charsets.UTF_8).use { it.readText() }
} catch (_: IOException) {
    null
}

private fun <T> immutableList(values: List<T>): List<T> = Collections.unmodifiableList(ArrayList(values))

data class Change(val start: Point?, val end: Point?, val text: String)
data class Point(val line: Int, val character: Int)

fun String.offset(point: Point): Int = Lines(this).offset(point)

fun String.point(offset: Int): Point = Lines(this).point(offset)

private class Lines(private val text: String) {
    private val starts = buildList {
        add(0)
        var i = 0
        while (i < text.length) {
            when (text[i++]) {
                '\r' -> {
                    if (i < text.length && text[i] == '\n') i++
                    add(i)
                }
                '\n' -> add(i)
            }
        }
    }

    fun offset(point: Point): Int {
        val (line, character) = point
        require(line in starts.indices && character >= 0) { "Invalid position: $point" }
        val start = starts[line]
        return start + character.coerceAtMost(end(line) - start)
    }

    fun point(offset: Int): Point {
        require(offset in 0..text.length) { "Invalid offset: $offset" }
        val index = starts.binarySearch(offset)
        val line = if (index >= 0) index else -index - 2
        return Point(line, minOf(offset, end(line)) - starts[line])
    }

    private fun end(line: Int): Int {
        if (line == starts.lastIndex) return text.length
        val last = starts[line + 1] - 1
        return if (text[last] == '\n' && last > starts[line] && text[last - 1] == '\r') last - 1 else last
    }
}

/** Discovers conventional inputs without evaluating build scripts or inferring generated roots. */
fun staticCompilation(root: Path, variant: String, namespace: String?): Compilation {
    val base = root.toAbsolutePath().normalize()
    val src = listOf(base.resolve("src"), base.resolve("app/src")).firstOrNull(::isDirectory)
    val sources = mutableListOf<Path>()
    val resources = mutableListOf<Path>()
    if (src != null) {
        val sourceSets = linkedSetOf("main")
        if (variant.matches(Regex("[A-Za-z0-9_-]+"))) sourceSets.add(variant)
        for (sourceSet in sourceSets) {
            val dir = src.resolve(sourceSet)
            listOf(dir.resolve("kotlin"), dir.resolve("java")).filterTo(sources, ::isDirectory)
            val res = dir.resolve("res")
            if (isDirectory(res)) resources.add(res)
        }
    } else if (isDirectory(base)) {
        // Flat fixtures use explicit files so load never walks unrelated subdirectories.
        try {
            Files.newDirectoryStream(base, "*.kt").use { files ->
                sources.addAll(files.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.sorted())
            }
        } catch (_: IOException) {
            // No readable flat inputs.
        } catch (_: DirectoryIteratorException) {
            // The directory became unreadable during discovery.
        }
    }
    return Compilation(variant, namespace, null, null, immutableList(sources), immutableList(resources), emptyList())
}

private fun isDirectory(path: Path): Boolean = !hasSymlink(path) && Files.isDirectory(path, NOFOLLOW_LINKS)
