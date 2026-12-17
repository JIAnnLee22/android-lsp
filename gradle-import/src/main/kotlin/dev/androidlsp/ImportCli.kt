package dev.androidlsp

import java.nio.file.Path
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    if (args.size < 3 || args[0] != "--trusted" || args.drop(3).any { it !in setOf("--offline", "--sanitize") }) {
        System.err.println("Usage: --trusted ROOT VARIANT [--offline] [--sanitize]")
        exitProcess(2)
    }
    try {
        val root = Path.of(args[1]).toRealPath()
        val compilation = GradleImporter().load(root, args[2], "--offline" in args.drop(3))
        val sanitize = "--sanitize" in args.drop(3)
        check(!sanitize || compilation.issues.isEmpty()) { "Cannot sanitize free-form Gradle diagnostics; inspect a local export instead" }
        println(compilation.json { if (sanitize) portablePath(root, it) else it.toString() })
    } catch (e: Exception) {
        val messages = generateSequence(e as Throwable) { it.cause }.mapNotNull { it.message }.distinct()
        messages.forEach(System.err::println)
        exitProcess(1)
    }
}

private fun portablePath(root: Path, path: Path): String {
    val sdk = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    val gradleHome = System.getenv("GRADLE_USER_HOME") ?: "${System.getProperty("user.home")}/.gradle"
    val prefixes = listOfNotNull(
        "<PROJECT>" to root,
        sdk?.let { "<ANDROID_SDK>" to Path.of(it).toAbsolutePath().normalize() },
        "<GRADLE_USER_HOME>" to Path.of(gradleHome).toAbsolutePath().normalize(),
    )
    for ((label, base) in prefixes) {
        if (path.startsWith(base)) return "$label/${base.relativize(path).joinToString("/")}"
    }
    return "<EXTERNAL>/${path.fileName}"
}

private fun Compilation.json(path: (Path) -> String): String {
    fun array(values: List<String>) = if (values.isEmpty()) "[]" else
        values.joinToString(",\n    ", "[\n    ", "\n  ]", transform = ::quoted)
    val fields = listOf(
        "variant" to quoted(variant),
        "namespace" to quoted(namespace),
        "applicationId" to quoted(applicationId),
        "compileSdk" to quoted(compileSdk),
        "sources" to array(sources.map(path)),
        "resources" to array(resources.map(path)),
        "classpath" to array(classpath.map(path)),
        "generatedSources" to array(generatedSources.map(path)),
        "issues" to array(issues),
    )
    return fields.joinToString(",\n", "{\n", "\n}") { (key, value) -> "  \"$key\": $value" }
}

private fun quoted(value: String?): String = if (value == null) "null" else buildString {
    append('"')
    for (ch in value) when (ch) {
        '"' -> append("\\\"")
        '\\' -> append("\\\\")
        in '\u0000'..'\u001f' -> append("\\u").append(ch.code.toString(16).padStart(4, '0'))
        else -> append(ch)
    }
    append('"')
}
