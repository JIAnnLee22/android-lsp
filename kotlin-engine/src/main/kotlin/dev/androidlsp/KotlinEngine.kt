@file:OptIn(org.jetbrains.kotlin.K1Deprecation::class) // Only the JVM project host; analysis below is FIR.

package dev.androidlsp

import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.cli.jvm.compiler.createLibraryListForJvm
import org.jetbrains.kotlin.cli.jvm.compiler.toVfsBasedProjectEnvironment
import org.jetbrains.kotlin.cli.jvm.config.addJavaSourceRoots
import org.jetbrains.kotlin.cli.jvm.config.addJvmClasspathRoots
import org.jetbrains.kotlin.cli.jvm.config.configureJdkClasspathRoots
import org.jetbrains.kotlin.cli.pipeline.jvm.JvmFrontendPipelinePhase
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.messageCollector
import org.jetbrains.kotlin.diagnostics.DiagnosticReporterFactory
import org.jetbrains.kotlin.fir.pipeline.buildResolveAndCheckFirFromKtFiles
import org.jetbrains.kotlin.fir.pipeline.runPlatformCheckers
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtPsiFactory
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/** Single-compilation, serial worker. Snapshot.files is the complete text view for this compilation. */
class KotlinEngine : AutoCloseable {
    private var host: CompilerHost? = null
    private var current: KotlinAnalysis? = null
    private var sources: Map<Path, String> = emptyMap()
    private var closed = false

    fun analyze(snapshot: Snapshot): KotlinAnalysis {
        check(!closed) { "KotlinEngine is closed" }
        val kotlin = snapshot.files.filterKeys { it.fileName?.toString()?.endsWith(".kt") == true }
        require(kotlin.keys.all { it.isAbsolute }) { "Kotlin source paths must be absolute" }
        val classpath = snapshot.model.classpath.toList()
        require(classpath.all { it.isAbsolute }) { "Classpath paths must be absolute" }
        val key = HostKey(snapshot.model.variant, classpath.map(::classpathEntry), findGeneratedBuildConfig(snapshot.model))
        val canReuse = key.entries.all { it.stamp != null }
        if (canReuse && host?.key == key && sources == kotlin) current?.let { return it }
        current?.retire()
        current = null
        sources = emptyMap()
        if (!canReuse || host?.key != key || kotlin.isEmpty()) {
            host?.close()
            host = null
        }
        if (kotlin.isEmpty()) return KotlinAnalysis(emptyMap()) { _, _ -> Answer() }

        val active = host ?: CompilerHost(key).also { host = it }
        return try {
            active.analyze(kotlin).also {
                sources = kotlin
                current = it
            }
        } catch (failure: Throwable) {
            host = null
            active.close()
            throw failure
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        current?.retire()
        current = null
        sources = emptyMap()
        host?.close()
        host = null
    }
}

/** Diagnostics stay readable; after the worker retires this analysis, queries return an empty answer. */
class KotlinAnalysis internal constructor(
    val diagnostics: Map<Path, List<Issue>>,
    private var lookup: ((Path, Int) -> Answer)?,
) {
    fun query(path: Path, offset: Int): Answer = lookup?.invoke(path, offset) ?: Answer()

    internal fun retire() {
        lookup = null
    }
}

private data class HostKey(
    val variant: String,
    val entries: List<ClasspathEntry>,
    val buildConfig: GeneratedBuildConfig?,
)
private data class ClasspathEntry(val path: Path, val stamp: ClasspathStamp?)
private data class ClasspathStamp(val size: Long, val modified: FileTime, val fileKey: Any?)

private fun classpathEntry(path: Path): ClasspathEntry {
    val stamp = try {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java)
        if (attributes.isRegularFile) ClasspathStamp(attributes.size(), attributes.lastModifiedTime(), attributes.fileKey()) else null
    } catch (_: IOException) {
        null // Missing entries may appear after the next build; never share their environment.
    }
    return ClasspathEntry(path, stamp)
}

private class CompilerHost(val key: HostKey) : AutoCloseable {
    private val moduleName = "android-lsp-snapshot"
    private val configuration = CompilerConfiguration().apply {
        put(CommonConfigurationKeys.MODULE_NAME, moduleName)
        messageCollector = MessageCollector.NONE
        put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        // Model roots take precedence. The engine's stdlib also supports a minimal JVM snapshot.
        val stdlib = File(Unit::class.java.protectionDomain.codeSource.location.toURI())
        addJvmClasspathRoots((key.entries.map { it.path.toFile() } + stdlib).distinct())
        configureJdkClasspathRoots()
        // K2 accepts an individual Java source file; do not expose sibling generated sources.
        key.buildConfig?.let { addJavaSourceRoots(listOf(it.path.toFile())) }
    }
    private val disposable = Disposer.newDisposable("android-lsp Kotlin project")
    private val environment = try {
        KotlinCoreEnvironment.createForProduction(disposable, configuration, EnvironmentConfigFiles.JVM_CONFIG_FILES)
            .toVfsBasedProjectEnvironment()
    } catch (failure: Throwable) {
        Disposer.dispose(disposable)
        throw failure
    }

    fun analyze(sources: Map<Path, String>): KotlinAnalysis {
        val factory = KtPsiFactory(environment.project, markGenerated = false)
        val inputs = sources.mapValues { (path, text) -> SourceText(path, text, factory) }
        val files = inputs.values.map { it.psi }
        val module = JvmFrontendPipelinePhase.prepareJvmSessions(
            files = files,
            rootModuleName = Name.special("<$moduleName>"),
            configuration = configuration,
            projectEnvironment = environment,
            librariesScope = environment.getSearchScopeForProjectLibraries(),
            libraryList = createLibraryListForJvm(moduleName, configuration, emptyList()),
            isCommonSource = { false },
            isScript = { false },
            fileBelongsToModule = { _, _ -> true },
            createProviderAndScopeForIncrementalCompilation = { null },
        ).single()
        val reporter = DiagnosticReporterFactory.createPendingReporter()
        val output = buildResolveAndCheckFirFromKtFiles(module.session, module.files, reporter)
        listOf(output).runPlatformCheckers(reporter)
        return FirSnapshot(inputs, output).analysis(reporter.diagnostics)
    }

    override fun close() = Disposer.dispose(disposable)
}

/** PSI uses LF; translate at the boundary so queries and ranges always use the original UTF-16 text. */
internal class SourceText(val path: Path, text: String, factory: KtPsiFactory) {
    private val length = text.length
    private val skippedCr = if ('\r' in text) text.indices.filter { text[it] == '\r' && text.getOrNull(it + 1) == '\n' }.toIntArray() else intArrayOf()
    private val normalizedLineEnds = IntArray(skippedCr.size) { skippedCr[it] - it }
    val psi = factory.createFile(path.fileName.toString(), text.replace("\r\n", "\n").replace('\r', '\n'))

    fun psiOffset(offset: Int): Int? = offset.takeIf { it in 0..length }?.let { it - skippedCr.countBefore(it) }

    fun span(start: Int, end: Int): Span = Span(originalOffset(start), originalOffset(end))

    private fun originalOffset(offset: Int): Int = offset + normalizedLineEnds.countBefore(offset)

    private fun IntArray.countBefore(offset: Int): Int {
        val index = binarySearch(offset)
        return if (index < 0) -index - 1 else index
    }
}
