package dev.androidlsp

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.launch.LSPLauncher
import org.eclipse.lsp4j.services.*
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import kotlin.system.exitProcess

fun main() {
    // Reserve the original stdout exclusively for JSON-RPC, including during compiler startup.
    val protocol = System.out
    System.setOut(System.err)
    val server = AndroidServer()
    val launcher = LSPLauncher.createServerLauncher(server, System.`in`, protocol)
    server.client = launcher.remoteProxy
    launcher.startListening().get()
    exitProcess(if (server.stopping) 0 else 1)
}

internal fun path(uri: String): Path = Path.of(URI(uri)).toAbsolutePath().normalize()
private fun Position.point() = Point(line, character)
private fun Point.position() = Position(line, character)
internal fun String.range(span: Span) = Range(point(span.start).position(), point(span.end).position())
internal fun rpcError(code: ResponseErrorCode, message: String) =
    ResponseErrorException(ResponseError(code, message, null))

private class AndroidServer : LanguageServer, TextDocumentService, WorkspaceService {
    lateinit var client: LanguageClient
    private lateinit var session: Session
    @Volatile var stopping = false
        private set
    private val gson = Gson()
    private val commands = listOf("android.status", "android.sync", "android.selectVariant")
    private fun options(raw: Any?): JsonObject = gson.toJsonTree(raw).takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()

    @Suppress("DEPRECATION")
    override fun initialize(params: InitializeParams): CompletableFuture<InitializeResult> {
        val uri = params.workspaceFolders?.firstOrNull()?.uri ?: params.rootUri
            ?: throw rpcError(ResponseErrorCode.InvalidParams, "Open a local workspace folder")
        val config = options(params.initializationOptions)
        val versioned = params.capabilities.textDocument?.publishDiagnostics?.versionSupport == true
        session = Session(path(uri), client, versioned, config)
        val capabilities = ServerCapabilities().apply {
            positionEncoding = "utf-16"
            setTextDocumentSync(TextDocumentSyncOptions().apply {
                openClose = true
                change = TextDocumentSyncKind.Incremental
                setSave(true)
            })
            completionProvider = CompletionOptions(false, listOf(".", "@", "/"))
            setDefinitionProvider(true)
            setHoverProvider(true)
            executeCommandProvider = ExecuteCommandOptions(commands)
        }
        return CompletableFuture.completedFuture(InitializeResult(capabilities, ServerInfo("android-lsp", "0.1.0")))
    }

    override fun initialized(params: InitializedParams) = session.start()
    override fun getTextDocumentService() = this
    override fun getWorkspaceService() = this
    override fun shutdown(): CompletableFuture<Any> {
        stopping = true
        return if (::session.isInitialized) session.shutdown() else CompletableFuture.completedFuture(null)
    }
    override fun exit(): Unit = exitProcess(if (stopping) 0 else 1)

    override fun didOpen(params: DidOpenTextDocumentParams) = with(params.textDocument) {
        session.open(uri, text, version)
    }
    override fun didChange(params: DidChangeTextDocumentParams) = with(params.textDocument) {
        session.change(uri, version, params.contentChanges.map {
            Change(it.range?.start?.point(), it.range?.end?.point(), it.text)
        })
    }
    override fun didClose(params: DidCloseTextDocumentParams) = session.closed(params.textDocument.uri)
    override fun didSave(params: DidSaveTextDocumentParams) = session.disk(listOf(params.textDocument.uri))
    override fun didChangeConfiguration(params: DidChangeConfigurationParams) = session.configure(options(params.settings))
    override fun didChangeWatchedFiles(params: DidChangeWatchedFilesParams) = session.disk(params.changes.map { it.uri })

    override fun executeCommand(params: ExecuteCommandParams): CompletableFuture<Any> = when (params.command) {
        "android.status" -> session.status()
        "android.sync" -> session.sync()
        "android.selectVariant" -> session.sync(gson.toJsonTree(params.arguments?.firstOrNull()).asString)
        else -> CompletableFuture.failedFuture(rpcError(ResponseErrorCode.MethodNotFound, params.command))
    }

    override fun completion(params: CompletionParams): CompletableFuture<Either<List<CompletionItem>, CompletionList>> =
        session.query(params.textDocument.uri, params.position.point()) { answer, snapshot, file ->
            val source = snapshot.files.getValue(file)
            Either.forLeft(answer.candidates.map { candidate ->
                CompletionItem(candidate.label).apply {
                    detail = candidate.detail
                    textEdit = Either.forLeft(TextEdit(source.range(candidate.replace), candidate.label))
                }
            })
        }

    override fun definition(params: DefinitionParams): CompletableFuture<Either<List<Location>, List<LocationLink>>> =
        session.query(params.textDocument.uri, params.position.point()) { answer, snapshot, _ ->
            Either.forLeft(answer.definitions.mapNotNull { target ->
                snapshot.files[target.path]?.let { Location(session.uri(target.path), it.range(target.span)) }
            })
        }

    override fun hover(params: HoverParams): CompletableFuture<Hover?> =
        session.query(params.textDocument.uri, params.position.point()) { answer, _, _ ->
            answer.hover?.let { Hover(MarkupContent("plaintext", it)) }
        }
}
