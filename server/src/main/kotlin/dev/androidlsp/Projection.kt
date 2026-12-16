package dev.androidlsp

import java.io.IOException
import java.nio.file.FileVisitOption.FOLLOW_LINKS
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** Owned by the serial analysis worker. Mounted snapshots are valid until this projection closes. */
internal class Projection : AutoCloseable {
    private val cache = mutableMapOf<Path, Cached>()
    private var temp: Path? = null
    private var closed = false

    fun mount(snapshot: Snapshot, resources: ResourceIndex): Snapshot {
        check(!closed) { "Projection is closed" }
        val sources = resources.projection
        if (sources.isEmpty()) return snapshot
        // ResourceIndex projects only the selected compilation's namespace.
        val namespace = requireNotNull(snapshot.model.namespace).replace('.', '/')
        val roots = snapshot.model.classpath.map(Path::toAbsolutePath)
        val active = roots.toSet()
        cache.entries.removeIf { (root, entry) ->
            if (root in active) false else {
                entry.watch?.close()
                true
            }
        }
        val classpath = snapshot.model.classpath.zip(roots) { original, root ->
            filtered(root, namespace, resources) ?: original
        }
        return snapshot.copy(
            model = if (classpath == snapshot.model.classpath) snapshot.model else snapshot.model.copy(classpath = classpath),
            files = snapshot.files + sources,
        )
    }

    private fun filtered(root: Path, namespace: String, resources: ResourceIndex): Path? {
        val input = stamp(root)
        val dir = input?.directory == true
        val pkg = root.resolve(namespace)
        // The package stamp detects R filenames appearing in a directory that previously had none.
        val key = CacheKey(namespace, input, if (dir) stamp(pkg) else null)
        cache[root]?.let { entry ->
            if (entry.key == key && entry.watch?.poll() == null) return entry.replacement
            cache.remove(root)
            entry.watch?.close()
        }
        val result = when {
            input == null -> Cached(key)
            dir -> filterDirectory(root, pkg, key, resources)
            input.regular -> Cached(key, filterArchive(root, resources))
            else -> Cached(key)
        }
        cache[root] = result
        return result.replacement
    }

    private fun filterArchive(root: Path, resources: ResourceIndex): Path? {
        val zip = try {
            ZipFile(root.toFile())
        } catch (_: ZipException) {
            return null // Not an archive K2 can read; leave its path unchanged.
        }
        return zip.use {
            val entries = zip.entries().asSequence().toList()
            if (entries.none { !it.isDirectory && resources.shadows(it.name) }) return@use null
            writeJar { output ->
                for (entry in entries) {
                    if (!entry.isDirectory && resources.shadows(entry.name)) continue
                    output.putNextEntry(JarEntry(entry.name))
                    if (!entry.isDirectory) zip.getInputStream(entry).use { it.copyTo(output) }
                    output.closeEntry()
                }
            }
        }
    }

    private fun filterDirectory(root: Path, pkg: Path, key: CacheKey, resources: ResourceIndex): Cached {
        if (key.pkg?.directory != true) return Cached(key)
        val stale = Files.list(pkg).use { entries ->
            entries.anyMatch { Files.isRegularFile(it) && resources.shadows(root.relativize(it).entryName()) }
        }
        if (!stale) return Cached(key)
        // Once copied, any class/resource change (including in-place writes below the root) makes
        // the replacement stale. Watch the tree rather than walking it again on every text edit.
        val watch = root.fileSystem.newWatchService()
        try {
            val jar = writeJar { output ->
                Files.walk(root, FOLLOW_LINKS).use { paths ->
                    paths.forEach { path ->
                        if (Files.isDirectory(path)) {
                            path.register(watch, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY)
                        } else if (Files.isRegularFile(path)) {
                            val name = root.relativize(path).entryName()
                            if (!resources.shadows(name)) {
                                output.putNextEntry(JarEntry(name))
                                Files.copy(path, output)
                                output.closeEntry()
                            }
                        }
                    }
                }
            }
            return Cached(key, jar, watch)
        } catch (failure: Throwable) {
            try {
                watch.close()
            } catch (cleanup: IOException) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    private fun writeJar(write: (JarOutputStream) -> Unit): Path {
        val dir = temp ?: Files.createTempDirectory("android-lsp-r-").also { temp = it }
        val jar = Files.createTempFile(dir, "classpath-", ".jar")
        try {
            JarOutputStream(Files.newOutputStream(jar)).use(write)
            return jar
        } catch (failure: Throwable) {
            try {
                Files.deleteIfExists(jar)
            } catch (cleanup: IOException) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    override fun close() {
        closed = true
        var failure: IOException? = null
        fun cleanup(action: () -> Unit) {
            try {
                action()
            } catch (error: IOException) {
                failure?.addSuppressed(error) ?: run { failure = error }
            }
        }
        cache.values.forEach { cleanup { it.watch?.close() } }
        cache.clear()
        temp?.let { dir ->
            cleanup { Files.newDirectoryStream(dir).use { jars -> jars.forEach { cleanup { Files.deleteIfExists(it) } } } }
            cleanup { Files.deleteIfExists(dir) }
            if (failure == null) temp = null
        }
        failure?.let { throw it }
    }

    private data class Cached(val key: CacheKey, val replacement: Path? = null, val watch: WatchService? = null)
    private data class CacheKey(val namespace: String, val input: Stamp?, val pkg: Stamp?)
    private data class Stamp(val directory: Boolean, val regular: Boolean, val size: Long, val modified: FileTime, val fileKey: Any?)

    private fun stamp(path: Path): Stamp? = try {
        val info = Files.readAttributes(path, BasicFileAttributes::class.java)
        Stamp(info.isDirectory, info.isRegularFile, info.size(), info.lastModifiedTime(), info.fileKey())
    } catch (_: NoSuchFileException) {
        null
    }

    private fun ResourceIndex.shadows(entry: String): Boolean {
        if (!entry.endsWith(".class")) return false
        val internalName = entry.removeSuffix(".class")
        val versionPrefix = "META-INF/versions/"
        if (!internalName.startsWith(versionPrefix)) return shadowsBinaryClass(internalName)
        val versioned = internalName.removePrefix(versionPrefix)
        val version = versioned.substringBefore('/').toIntOrNull() ?: return false
        return version >= 9 && shadowsBinaryClass(versioned.substringAfter('/', ""))
    }

    private fun Path.entryName() = joinToString("/")
}
