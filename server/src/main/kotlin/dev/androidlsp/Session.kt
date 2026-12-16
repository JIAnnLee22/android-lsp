package dev.androidlsp

import com.google.gson.JsonObject
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.services.LanguageClient
import java.nio.file.Path
import java.util.concurrent.*

/** Mutations and result publication share one lock. Compiler objects stay on the analysis thread. */
internal class Session(
    private val root: Path,
    private val client: LanguageClient,
    private val versioned: Boolean,
    config: JsonObject,
) {
    private val workspace = Workspace(root)
    private val uris = ConcurrentHashMap<Path, String>()
    private val analysis = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val imports = Executors.newSingleThreadExecutor()
    private val engine = KotlinEngine()
    private val projection = Projection()
    private val trusted = config.get("trusted")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } == true
    private val offline = config.get("offline")?.asBoolean ?: false
    private val namespace = config.get("namespace")?.asString
    private var model = staticCompilation(root, config.get("variant")?.asString?.validVariant() ?: "debug", namespace)
    private var mode = "static"
    private var failure: String? = null
    private var pending: GradleImporter? = null
    private var generation = 0L
    private var diagnostics: ScheduledFuture<*>? = null
    private var stopped = false

    init { workspace.load(model) }

    fun start() { if (trusted) sync() }
    fun uri(file: Path): String = uris[file] ?: file.toUri().toString()

    @Synchronized fun open(uri: String, text: String, version: Int) {
        val file = path(uri)
        uris[file] = uri
        workspace.open(file, text, version)
        invalidate()
    }

    @Synchronized fun change(uri: String, version: Int, edits: List<Change>) {
        if (workspace.change(path(uri), version, edits)) invalidate()
    }

    @Synchronized fun closed(uri: String) {
        val file = path(uri)
        workspace.close(file)
        uris.remove(file)
        invalidate()
        client.publishDiagnostics(PublishDiagnosticsParams(uri, emptyList()))
    }

    @Synchronized fun disk(changes: List<String>) {
        val paths = changes.map(::path).filter { it.startsWith(root) }
        if (paths.any { it.fileName.toString() in buildInputs }) {
            sync()
        } else {
            paths.forEach(workspace::diskChanged)
            invalidate()
        }
    }

    fun configure(options: JsonObject) {
        // Trust is never elevated by project configuration or a workspace command.
        (options.getAsJsonObject("android") ?: options).get("variant")?.let { sync(it.asString) }
    }

    private fun statusData(): Map<String, Any> = mapOf(
        "trusted" to trusted, "mode" to mode, "syncing" to (pending != null), "variant" to model.variant,
        "namespace" to model.namespace.orEmpty(), "compileSdk" to model.compileSdk.orEmpty(),
        "issues" to (model.issues + listOfNotNull(failure)),
    )
    @Synchronized fun status(): CompletableFuture<Any> = CompletableFuture.completedFuture(statusData())

    @Synchronized fun sync(request: String? = null): CompletableFuture<Any> {
        val variant = request?.validVariant() ?: model.variant
        if (!trusted) {
            install(staticCompilation(root, variant, namespace), "static")
            return status()
        }
        pending?.cancel()
        val importer = GradleImporter()
        pending = importer
        val result = CompletableFuture<Any>()
        result.whenComplete { _, _ -> if (result.isCancelled) importer.cancel() }
        imports.execute {
            if (synchronized(this) { pending !== importer || result.isCancelled }) {
                synchronized(this) { if (pending === importer) pending = null }
                result.cancel(false)
                return@execute
            }
            val loaded = runCatching { importer.load(root, variant, offline) }
            synchronized(this) {
                if (pending !== importer) {
                    result.cancel(false)
                    return@synchronized
                }
                pending = null
                if (result.isCancelled) return@synchronized
                loaded.onSuccess { install(it, "gradle") }.onFailure {
                    failure = it.message ?: it.javaClass.simpleName
                    if (mode != "static") mode = "stale"
                    client.logMessage(MessageParams(MessageType.Warning, "Android import failed: $failure"))
                }
                result.complete(statusData())
            }
        }
        return result
    }

    private fun install(next: Compilation, nextMode: String) {
        workspace.load(next)
        model = next
        mode = nextMode
        failure = null
        invalidate()
    }

    private fun invalidate() {
        val revision = ++generation
        diagnostics?.cancel(false)
        if (uris.isEmpty() || stopped) return
        diagnostics = analysis.schedule({
            val snapshot = synchronized(this) {
                if (revision != generation) return@schedule
                workspace.snapshot()
            }
            try {
                val current = state(revision, snapshot)
                val xml = current.resources.diagnostics
                val kotlin = if (snapshot.files.keys.any { it.toString().endsWith(".kt") }) {
                    current.kotlin.diagnostics
                } else emptyMap()
                synchronized(this) {
                    if (revision != generation || stopped) return@schedule
                    for ((file, version) in workspace.versions()) {
                        val text = snapshot.files[file].orEmpty()
                        val issues = (xml[file].orEmpty() + kotlin[file].orEmpty()).distinctBy { it.span }
                        val items = issues.map {
                            Diagnostic(text.range(it.span), it.message, DiagnosticSeverity.Error, "android-lsp", it.code)
                        }
                        client.publishDiagnostics(PublishDiagnosticsParams(uri(file), items, if (versioned) version else null))
                    }
                }
            } catch (e: Exception) { e.printStackTrace(System.err) }
        }, 100, TimeUnit.MILLISECONDS)
    }

    @Synchronized fun <T> query(uri: String, position: Point, convert: (Answer, Snapshot, Path) -> T): CompletableFuture<T> {
        val rev = generation
        val snapshot = workspace.snapshot()
        val file = path(uri)
        val source = snapshot.files[file] ?: return CompletableFuture.failedFuture(
            rpcError(ResponseErrorCode.InvalidParams, "Document is not in the active snapshot"))
        val result = CompletableFuture<T>()
        analysis.execute {
            if (result.isCancelled) return@execute
            try {
                synchronized(this) { checkRevision(rev) }
                val state = state(rev, snapshot)
                val offset = source.offset(position)
                val answer = state.resources.query(file, offset) ?: if (file.toString().endsWith(".kt")) {
                    state.semanticQuery(file, offset)
                } else Answer()
                val value = convert(answer, snapshot, file)
                synchronized(this) {
                    checkRevision(rev)
                    result.complete(value)
                }
            } catch (e: Throwable) { result.completeExceptionally(e) }
        }
        return result
    }

    private fun checkRevision(rev: Long) {
        if (generation != rev || stopped) throw rpcError(ResponseErrorCode.ContentModified, "Snapshot superseded")
    }

    private inner class State(val revision: Long, snapshot: Snapshot) {
        val resources = ResourceIndex(snapshot)
        val kotlin by lazy { engine.analyze(projection.mount(snapshot, resources)) }

        fun semanticQuery(file: Path, offset: Int): Answer {
            val answer = kotlin.query(file, offset)
            if (answer.definitions.none { it.path in resources.projection }) return answer
            return answer.copy(definitions = answer.definitions.flatMap { target ->
                if (target.path in resources.projection) {
                    resources.query(target.path, target.span.start)?.definitions.orEmpty()
                } else listOf(target)
            }.distinct())
        }
    }
    private var cached: State? = null
    private fun state(rev: Long, snapshot: Snapshot): State = cached?.takeIf { it.revision == rev }
        ?: State(rev, snapshot).also { cached = it }

    private val closed = CompletableFuture<Any>()

    @Synchronized fun shutdown(): CompletableFuture<Any> {
        if (stopped) return closed
        stopped = true
        generation++
        pending?.cancel()
        pending = null
        imports.shutdownNow()
        diagnostics?.cancel(false)
        // A client can exit immediately after the shutdown response. Release mounted JARs first.
        analysis.execute {
            try {
                projection.use { engine.close() }
                closed.complete(null)
            } catch (error: Throwable) {
                closed.completeExceptionally(error)
            }
        }
        analysis.shutdown()
        return closed
    }

    companion object {
        private val buildInputs = setOf("build.gradle", "settings.gradle", "build.gradle.kts", "settings.gradle.kts",
            "gradle.properties", "gradle-wrapper.properties", "libs.versions.toml")
        private fun String.validVariant() = takeIf { it == "debug" || it == "release" }
            ?: throw rpcError(ResponseErrorCode.InvalidParams, "Expected debug or release")
    }
}
