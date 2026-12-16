# A03/A04 decision: Kotlin K2 FIR over immutable text snapshots

**Use the Kotlin 2.3.21 JVM compiler's PSI → FIR frontend as the correctness baseline.** The engine does not compile classes or invoke Gradle while analyzing. The embeddable artifact works headlessly and provides the exact resolved references, types, receiver scopes, JVM classpath handling and checkers needed by the sample. It is not the public/standalone Kotlin Analysis API; the JVM project host is marked as a legacy API by Kotlin, but resolution and checkers are K2, not K1. Pin the version and rerun the acceptance replay on compiler upgrades.

## Contract and reuse

- `KotlinEngine.analyze(Snapshot)` takes one compilation's complete `.kt` text view from `Snapshot.files` and ordered binaries from `Snapshot.model.classpath`. It never reads source roots for extra text and never writes source buffers. The caller owns disk/overlay merging, variant selection, R projection, version checks and serialization. XML and `.kts` are ignored. The host JDK supplies Java platform classes; the engine's stdlib is appended after model classpath roots for minimal JVM snapshots.
- `KotlinAnalysis.query(Path, offset)` takes absolute paths and original UTF-16 offsets. Diagnostics, completion replacements and source definitions are model values with half-open ranges, including inputs containing CRLF. An older handle loses its semantic query state on the next changed snapshot or engine close; its plain diagnostics remain readable. Out-of-range or unknown paths return an empty answer.
- One compiler project host is retained while variant and the ordered classpath match (regular-file size, mtime and file key). Identical Kotlin content can reuse the latest result even if only XML changes. Directories and missing entries disable host reuse; the engine does not recursively fingerprint directories. A changed Kotlin text map **always** constructs fresh PSI and a fresh FIR session and runs whole-compilation checkers, even on the reused host. Dependency producers that can replace a JAR while preserving all observed attributes should reopen the engine; this is not a content-addressed JAR cache.

## Scope and limits

- Completion is prefix-filtered FIR member lookup on an explicit receiver, including a bare dot, safe calls, source/binary instance members and binary static callables. It checks compiler visibility. No unqualified scope enumeration, extension/auto-import completion, Java synthetic property enumeration, expected-type ranking or complete malformed-code recovery. A callable's label is its identifier, not an insertable call snippet.
- FIR references provide hover signatures and source definitions when there is a declaration PSI anchor in the snapshot. Binary members have types and completions, but return no fake definition; there is no attached-source lookup, decompiler or Java source analysis. Some type-reference forms (e.g. qualifiers inside generic type syntax) are not individually indexed. FIR factory codes/ranges and PSI syntax errors are mapped onto `Issue`; the model does not carry severity.
- Only one JVM compilation is represented. Android platform resolution beyond the supplied classpath, compiler plugins, generated sources not included in the snapshot, scripts, multiplatform/friend modules, async cancellation, stdio and production-scale latency/heap behavior were not validated here. Missing dependencies can produce downstream unresolved-reference diagnostics; the engine does not infer a complete project model.
- A04's reused host is an experiment, **not a production per-keystroke incremental backend**. Both measured modes rebuild FIR after unsaved edits. Keep this implementation for explicit refresh/correctness comparison until a change-aware frontend can be validated on real projects.

## Dependencies and build evidence

| Runtime dependency | Version / provenance | License |
|---|---|---|
| `org.jetbrains.kotlin:kotlin-compiler-embeddable`, stdlib, script runtime, embeddable daemon | 2.3.21, [Maven Central compiler POM and artifacts](https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-compiler-embeddable/2.3.21/), [JetBrains/kotlin v2.3.21](https://github.com/JetBrains/kotlin/tree/v2.3.21); includes relocated IntelliJ platform classes for PSI | Apache-2.0 (compiler POM; upstream bundled notices apply) |
| `org.jetbrains.kotlin:kotlin-reflect` | 1.6.10, compiler POM transitive, [JetBrains/kotlin v1.6.10](https://github.com/JetBrains/kotlin/tree/v1.6.10) | Apache-2.0 |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.8.0, compiler POM transitive, [Kotlin/kotlinx.coroutines 1.8.0](https://github.com/Kotlin/kotlinx.coroutines/tree/1.8.0) | Apache-2.0 |
| `org.jetbrains:annotations` | 13.0, stdlib transitive, [JetBrains/java-annotations](https://github.com/JetBrains/java-annotations) | Apache-2.0 |

`gradle.lockfile` records the resolved versions. No Android SDK, IDE, Google Maven compiler fork, LLM or Kotlin compiler daemon process is needed by the runtime; the existing `:model` project supplies the data classes. The Gradle build itself can use its normal Kotlin compilation daemon. `:kotlin-engine:clean :kotlin-engine:check` ran on the Gradle 9.1.0 wrapper and OpenJDK 21; `check` runs the standalone validation JVM. See [sample instructions and raw evidence](../samples/kotlin/README.md).

Initial integration failures were at the compiler API boundary (explicit legacy host opt-in and FIR nullability API) and the validation fixture (`Path` is also iterable, so `Map.minus(path)` did not remove the source). Both were corrected before the clean check and recorded runs. No classic-frontend fallback was used.
