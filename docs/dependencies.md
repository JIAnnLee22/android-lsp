# A01：依赖来源与许可

范围：根纯 JVM 构建和 `:server` 发行包。依据根及各模块 `build.gradle`、[服务端锁文件](../server/gradle.lockfile)的 `runtimeClasspath`、现有 `server/build/install/android-lsp/lib/`，并对照 [Kotlin 引擎](../kotlin-engine/README.md)和 [Gradle 导入器](../gradle-import/README.md)说明。

- 工具链：Gradle Wrapper **9.1.0**，发行 ZIP 的 SHA-256 固定在 [`gradle-wrapper.properties`](../gradle/wrapper/gradle-wrapper.properties)；Kotlin JVM 插件 **2.3.21**，Java/Kotlin 目标均为 JVM **17**。锁文件固定已解析的配置版本，不等同于 Maven 制品哈希校验。根 JVM 构建不需要 Android SDK。
- 打包：`:server:installDist` / `:server:distZip` 将项目与运行依赖作为独立 JAR 放入 `lib/`，不合成 fat JAR；构建插件、JDK、Gradle 发行 ZIP、Android SDK 和用户工程依赖不随服务端分发。仓库本身包含 Gradle Wrapper JAR。

| 组件与版本 | 用途 / 依赖关系 | 上游源码与许可 |
|---|---|---|
| `org.eclipse.lsp4j:org.eclipse.lsp4j`、`org.eclipse.lsp4j.jsonrpc` **0.24.0** | `server` 直接依赖 LSP4J；JSON-RPC 为传递依赖 | [源码](https://github.com/eclipse-lsp4j/lsp4j/tree/v0.24.0)；[上游许可](https://github.com/eclipse-lsp4j/lsp4j/blob/v0.24.0/LICENSE)：EPL-2.0 或 EDL-1.0（BSD-3-Clause） |
| `com.google.code.gson:gson` **2.13.2** | `server` 直接声明；也满足 LSP4J JSON-RPC 要求的 `[2.9.1,3.0)` | [源码/许可](https://github.com/google/gson/tree/gson-parent-2.13.2)，Apache-2.0 |
| `com.google.errorprone:error_prone_annotations` **2.41.0** | Gson 传递引入，仅注解库，不含 Error Prone 编译器插件 | [源码/许可](https://github.com/google/error-prone/tree/v2.41.0)，Apache-2.0 |
| `org.jetbrains.kotlin`：`kotlin-stdlib`、`kotlin-compiler-embeddable`、`kotlin-script-runtime`、`kotlin-daemon-embeddable` **2.3.21**；`kotlin-reflect` **1.6.10** | JVM 插件带入 stdlib；`kotlin-engine` 直接依赖编译器作无头 PSI/K2 FIR 分析，其余为编译器传递项；不是官方 Kotlin LSP 或独立 Analysis API | [2.3.21 源码与许可/告知](https://github.com/JetBrains/kotlin/tree/v2.3.21/license)、[1.6.10 源码](https://github.com/JetBrains/kotlin/tree/v1.6.10)，Apache-2.0；编译器嵌有重定位的 IntelliJ 平台类 |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` **1.8.0**、`org.jetbrains:annotations` **13.0** | 分别由 Kotlin 编译器、stdlib 传递引入 | [Coroutines](https://github.com/Kotlin/kotlinx.coroutines/tree/1.8.0)、[JetBrains Annotations](https://github.com/JetBrains/java-annotations)，Apache-2.0 |
| Gradle / Wrapper / `org.gradle:gradle-tooling-api` **9.1.0** | 前两者仅供构建；Tooling API 由 `gradle-import` 直接依赖，用于读取受信任工程的模型 | [Gradle 源码与许可](https://github.com/gradle/gradle/tree/v9.1.0)，Apache-2.0；[官方制品仓库](https://repo.gradle.org/gradle/libs-releases/org/gradle/gradle-tooling-api/9.1.0/)；Tooling API 内有重定位依赖 |
| `org.slf4j:slf4j-api` **2.0.17** | Tooling API 传递引入 | [源码/许可](https://github.com/qos-ch/slf4j/tree/v_2.0.17)，MIT |
| `com.android.tools.build:builder-model` **9.0.1**、`com.android.tools:annotations` **32.0.1** | `gradle-import` 直接依赖模型接口，传递引入 AOSP 注解与 stdlib（请求 **2.2.10**，实际选 **2.3.21**）；不随包附带 AGP 实现 | [AOSP tools/base](https://android.googlesource.com/platform/tools/base/)、[Google Maven 模型源码 JAR](https://dl.google.com/dl/android/maven2/com/android/tools/build/builder-model/9.0.1/builder-model-9.0.1-sources.jar)，Apache-2.0，保留原 JAR 的 `NOTICE` |

Android 样例单独在 Gradle 工程内使用 AGP **9.0.1**（内置 Kotlin **2.2.10**）；Platform 36 与 Build Tools 36.0.0 由用户按 [Android SDK 条款](https://developer.android.com/studio/terms)另行安装，不计入服务端发行闭包。

**再分发前**：对实际归档核对锁文件、哈希、SBOM 及 JAR 内嵌组件，随包附上适用的许可证全文、版权与原始告知；按选定的 LSP4J 许可履行对应义务（使用 EPL-2.0 时提供对应源码获取方式）。LSP4J 两个 JAR 的 `about.html` 仍写 EPL-1.0，与发布 POM（EPL-2.0）及版本标签的 `LICENSE` / `NOTICE` 不一致，发布前须核实。本文和根目录 `NOTICE` 不是完整的发行合规审计。
