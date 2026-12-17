package dev.androidlsp

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Include contents in the compiler host key so regeneration invalidates cached symbols. */
internal data class GeneratedBuildConfig(val path: Path, val source: String)

private val packageName = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*")
private val packageDeclaration = Regex("(?m)^\\s*package\\s+([A-Za-z_][A-Za-z0-9_.]*)\\s*;")

internal fun findGeneratedBuildConfig(model: Compilation): GeneratedBuildConfig? {
    val namespace = model.namespace?.takeIf(packageName::matches) ?: return null
    val relative = namespace.replace('.', '/') + "/BuildConfig.java"
    // Never search other variants or guess a build directory in an untrusted workspace.
    val file = model.generatedSources.asSequence()
        .map { it.toAbsolutePath().normalize().resolve(relative) }
        .distinct()
        .filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
        .singleOrNull() ?: return null
    val source = try {
        Files.readString(file)
    } catch (_: IOException) {
        return null
    }
    if (packageDeclaration.find(source)?.groupValues?.get(1) != namespace) return null
    return GeneratedBuildConfig(file, source)
}
