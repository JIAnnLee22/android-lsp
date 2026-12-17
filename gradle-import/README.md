# Trusted Gradle model import (A05)

From the repository root, with JDK 17 and Android SDK Platform 36 installed (`JAVA_HOME` / `ANDROID_HOME`):

```sh
./gradlew :gradle-import:installDist
cli=gradle-import/build/install/gradle-import/bin/gradle-import
"$cli" --trusted samples/android debug
"$cli" --trusted samples/android release --offline
"$cli" --trusted samples/android debug --sanitize > gradle-import/debug.json
"$cli" --trusted samples/android release --offline --sanitize > gradle-import/release.json
```

`--sanitize` substitutes `<PROJECT>`, `<ANDROID_SDK>`, `<GRADLE_USER_HOME>` or `<EXTERNAL>` for machine-specific path prefixes. It refuses exports with free-form Gradle diagnostics, which could contain paths. Normal CLI output and the Kotlin API retain absolute paths. The `--offline` flag passes `--offline` to Gradle: hydrate dependencies and install the wrapper distribution first. It is not a network sandbox for project build logic. See [A02](../samples/android/README.md) for the build commands.

Captured on OpenJDK 17: [`debug.json`](debug.json) (online) and [`release.json`](release.json) (`--offline`) are from real AGP imports. Both report `sample.app`, `android-36`, the main Kotlin sources and `android.jar`; only debug reports the `.debug` application ID and debug resource layer. The unsanitized export returned absolute paths, an unknown variant exited 1 with the available variants, and direct API calls confirmed `TimeoutException` and `CancellationException`.

## Model and limits

- `dev.androidlsp.GradleImporter.load(root, variant, offline)` runs a Gradle Tooling API `BuildAction`: discover the Android application and its variants using AGP v2 `BasicAndroidProject`, then request `AndroidProject`, `AndroidDsl`, `VariantDependenciesFlatList` (compile classpath for the selected variant) and `ProjectSyncIssues`. No task execution is requested; there is no build-script parsing, init script injection, or AGP internal API dependency.
- `compileSdk` is AGP's compile target string (`android-36`). The model includes declared Java/Kotlin roots even when they do not yet exist, Android resource overlays from lowest to highest priority, and boot plus resolved external compile dependencies. `values-zh` is inside the main layer, not a separate layer. AGP warnings and unresolved dependencies are surfaced in `issues`; configuration failures and unknown variants fail the import.
- `generatedSources` lists the selected main artifact's generated folders. Kotlin analysis only consumes an existing `<namespace>/BuildConfig.java` from them; it never requests code generation. The original captured JSON examples predate this field.
- Only one application in the root build is supported. There is no included-build discovery, project dependency graph, test component import, general generated-source/resource import, or generated `R` classpath. The flat list cannot express equal priority among multiple directories in one source set. Dependencies outside the model (e.g. project edges) are not silently presented as resolved compile jars. Flavors and external AARs use AGP's model but are not covered by the fixture. Only AGP 9.0.1 and Gradle 9.1.0 were targeted.
- The project must be explicitly trusted before calling `load`: Gradle configures and executes project code with host permissions. One request per importer instance; `cancel()` and the default three-minute timeout release the caller and signal Gradle's cancellation token. Cancellation is cooperative, not a daemon kill; retry once the old request has unwound. Configuration-cache reuse is disabled for the model call. Wrapper lookup uses the build's own wrapper when present; for the standalone fixture it inherits the ancestor wrapper's distribution URL while keeping the fixture as the Gradle project root. Inherited URLs do not forward wrapper checksum/basing options through Tooling API; run the real wrapper first to populate and verify that distribution.

## Dependency provenance

| Component | Version | Source / terms |
|---|---|---|
| Gradle + `org.gradle:gradle-tooling-api` | 9.1.0 | [Gradle source](https://github.com/gradle/gradle/tree/v9.1.0), [official Maven repository](https://repo.gradle.org/gradle/libs-releases/org/gradle/gradle-tooling-api/9.1.0/), Apache-2.0 |
| `com.android.tools.build:gradle` (fixture) + `com.android.tools.build:builder-model` (importer) | 9.0.1 | [AOSP tools/base](https://android.googlesource.com/platform/tools/base/), [Google Maven model source JAR](https://dl.google.com/dl/android/maven2/com/android/tools/build/builder-model/9.0.1/builder-model-9.0.1-sources.jar), Apache-2.0 |
| Kotlin | 2.3.21 (root JVM build); 2.2.10 (AGP built-in integration) | [JetBrains Kotlin](https://github.com/JetBrains/kotlin), Apache-2.0 |
| Android SDK | Platform 36, Build Tools 36.0.0 | Installed separately, not redistributed; [Android SDK terms](https://developer.android.com/studio/terms) |

The CLI resolves `builder-model:9.0.1` with its transitive AOSP `com.android.tools:annotations:32.0.1` (Apache-2.0) and Kotlin stdlib (2.2.10 requested by the model, 2.3.21 selected by the JVM build). It does not load the AGP implementation on the CLI classpath; the fixture supplies that plugin inside Gradle.
