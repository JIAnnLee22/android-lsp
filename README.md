# Android LSP

按[架构路线](android-lsp-architecture.md)实现的本地 Kotlin / Android XML 语言服务。当前为 A01–A07 可行性原型，目标是一个固定的 Android app、debug/release 两个变体。运行时不调用 AI 服务、Android Studio 或官方 Kotlin LSP。

## 构建与运行

JDK 17 或 21，首次构建需联网下载 Gradle 和 Maven 依赖。根工程不要求 Android SDK。以下命令从仓库根目录执行：

```sh
./gradlew check :server:installDist :gradle-import:installDist
python3 -B integration-tests/run.py --latency-json /tmp/android-lsp-stdio.json
```

将编辑器 LSP 命令指向 `server/build/install/android-lsp/bin/android-lsp` 的绝对路径；不要用 Gradle 的 `run` 任务承载协议。使用 stdio、UTF-16 和首个本地工作区目录。支持打开/增量同步/关闭、补全、定义、悬浮及推送诊断。独立客户端要求 POSIX 和 Python 3.9+，见[协议验收](integration-tests/README.md)。

默认不执行 Gradle。可在 `initialize.initializationOptions` 中为静态模式指定命名空间：

```json
{"trusted": false, "namespace": "sample.app", "variant": "debug"}
```

静态模式按 `src` 或 `app/src` 下的惯用源集读取 Kotlin 与 XML，也能读取根目录现有的 `.kt` 文件；不推断 SDK 或外部依赖。**仅对已审查的工程**在初始化时传入 `"trusted": true`，这将允许 Gradle 以当前用户权限执行工程代码。`"offline": true` 仅传给 Gradle，不是安全沙箱。可通过 `workspace/executeCommand` 调用 `android.status`、`android.sync`、`android.selectVariant`（`arguments: ["release"]` 或 `["debug"]`）。等待 `syncing: false`，检查 `mode`、`variant` 和 `issues`；失败时可能仍在使用上次成功的模型（`stale`）。

## Android 样例

使用 JDK 17，设置 `ANDROID_HOME`，安装 Platform 36、Build Tools 36.0.0。以下命令会执行样例的 Gradle 配置：

```sh
./gradlew -p samples/android :app:assembleDebug :app:assembleRelease
cli=gradle-import/build/install/gradle-import/bin/gradle-import
"$cli" --trusted samples/android debug --sanitize
"$cli" --trusted samples/android release --offline --sanitize
```

用 `samples/android` 作为编辑器工作区，而非整个仓库。详见[工程样例](samples/android/README.md)、[导入及脱敏模型](gradle-import/README.md)、[决策与实测边界](docs/m0.md)。当前只投影 `R.string`，**样例中的合法 `R.layout`、`R.id` 仍会被 Kotlin 误报**，不宜作为构建门禁。

自研代码使用 [Apache-2.0](LICENSE)。[依赖清单](docs/dependencies.md)与 [NOTICE](NOTICE) 记录已核对范围和发布前待办。贡献及分阶段推送规则见 [AGENTS.md](AGENTS.md)。
