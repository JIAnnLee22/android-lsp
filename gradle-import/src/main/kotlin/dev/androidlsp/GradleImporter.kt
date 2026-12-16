package dev.androidlsp

import org.gradle.tooling.GradleConnector
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Properties
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Executes Gradle build logic. Call only after the user has explicitly trusted the project. */
class GradleImporter(private val timeout: Duration = Duration.ofMinutes(3)) {
    private val current = AtomicReference<Import?>()

    init {
        require(timeout.toMillis() > 0) { "Import timeout must be at least one millisecond" }
    }

    /** A single import may be in flight per instance, including while cancellation unwinds. */
    fun load(root: Path, variant: String, offline: Boolean): Compilation {
        require(variant.isNotBlank()) { "An Android variant is required" }
        val request = Import()
        check(current.compareAndSet(null, request)) { "A Gradle import is already in progress" }
        try {
            thread(name = "android-lsp-gradle-import", isDaemon = true) {
                val result = runCatching {
                    val projectDir = root.toRealPath()
                    require(Files.isDirectory(projectDir)) { "Not a Gradle project directory: $projectDir" }
                    val connector = connectorFor(projectDir)
                    connector.connect().use { connection ->
                        val arguments = listOf("--no-configuration-cache") + if (offline) listOf("--offline") else emptyList()
                        connection.action(ReadAndroidModel(variant))
                            .withArguments(arguments)
                            .withCancellationToken(request.token.token())
                            .run()
                            .toCompilation()
                    }
                }
                current.compareAndSet(request, null)
                result.fold(request.result::complete, request.result::completeExceptionally)
            }
        } catch (e: Throwable) {
            current.compareAndSet(request, null)
            throw e
        }
        try {
            return request.result.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            request.cancel()
            throw TimeoutException("Gradle import of '$variant' timed out after $timeout")
        } catch (e: InterruptedException) {
            request.cancel()
            Thread.currentThread().interrupt()
            throw e
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    fun cancel() {
        current.get()?.cancel()
    }

    private class Import {
        val token = GradleConnector.newCancellationTokenSource()
        val result = CompletableFuture<Compilation>()

        fun cancel() {
            if (result.cancel(false)) token.cancel()
        }
    }

    private fun connectorFor(root: Path): GradleConnector {
        val wrapper = generateSequence(root) { it.parent }
            .map { it.resolve("gradle/wrapper/gradle-wrapper.properties") }
            .firstOrNull(Files::isRegularFile)
            ?: error("No Gradle wrapper found for $root")
        val connector = GradleConnector.newConnector().forProjectDirectory(root.toFile())
        if (wrapper.startsWith(root)) return connector.useBuildDistribution()

        // A nested standalone build can use the repo wrapper via `../../gradlew -p .`.
        // Keep the nested project as the import root, but use the ancestor's distribution URL.
        val properties = Properties().apply { Files.newInputStream(wrapper).use { load(it) } }
        val url = properties.getProperty("distributionUrl") ?: error("Missing distributionUrl in $wrapper")
        return connector.useDistribution(wrapper.parent.toUri().resolve(URI(url)))
    }
}
