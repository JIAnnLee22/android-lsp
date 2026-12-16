# Android fixture (A02)

Standalone Gradle build, with one application module (`:app`). From this directory, use the repository wrapper, not a second wrapper:

```sh
# Set JAVA_HOME to a JDK 17 installation and ANDROID_HOME to the Android SDK.
../../gradlew -p . :app:assembleDebug :app:assembleRelease
```

The wrapper uses Gradle **9.1.0**; the app uses AGP **9.0.1** with its built-in Kotlin support (Kotlin Gradle Plugin **2.2.10**), compiles/targets SDK **36**, and supports API **23+**. Install Android SDK Platform 36 and Build Tools 36.0.0, and accept the applicable SDK licenses before building. Google Maven and Maven Central access are needed to populate the cache. The release APK is unsigned; no signing credentials or device are needed.

| Variant | Namespace | Application ID | Resource layers (low → high) |
|---|---|---|---|
| debug | `sample.app` | `sample.app.debug` | `src/main/res`, `src/debug/res` |
| release | `sample.app` | `sample.app` | `src/main/res`, then AGP's declared but absent `src/release/res` |

`activity_main.xml` and `MainActivity.kt` both reference `welcome`. Debug overrides its unqualified value and adds `debug_only`; `values-zh` is a locale alternative shared by both variants, not an overlay.

Verified on OpenJDK 17.0.20.1: both `assemble` tasks succeeded, including release lint. `aapt2 dump badging` and `aapt2 dump resources` on `app/build/outputs/apk/{debug/app-debug.apk,release/app-release-unsigned.apk}` confirmed the IDs above, `Welcome (debug)` vs `Welcome`, `欢迎` in both APKs, and `debug_only` only in debug. The app was not launched on a device. See [`gradle-import/README.md`](../../gradle-import/README.md) for model export and dependency licenses.
