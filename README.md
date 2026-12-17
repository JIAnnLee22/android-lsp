# Android LSP

[简体中文](#简体中文) · [English](#english) · [Neovim 快速体验 / Quick start](#neovim)

## 简体中文

### 项目背景

在 Neovim 里编辑 Android 项目时，`R.string.welcome` 指向哪个 XML 文件，取决于当前构建变体和资源限定符。只看 Kotlin 文件，还看不到另一个缓冲区里尚未保存的资源修改。

Android LSP 是一个本地语言服务器，优先支持 **Neovim 内置 LSP 客户端**。它把 Kotlin 类型分析、Android 资源和编辑器中未保存的文本放在同一个工作区里处理，不需要启动 Android Studio，也不调用 AI 服务或官方 Kotlin LSP。

**当前阶段：M0 可行性原型（A01–A07）。** 验证范围是一个固定的 Android 应用模块及其 `debug` / `release` 变体。[试用 Neovim 配置](#neovim)不需要编辑器插件，完整的 Neovim 工作流仍待验收。

### 功能与限制

| 功能 | 当前能做什么 | 验证范围 |
|---|---|---|
| Kotlin | 成员补全、悬浮和源码定义跳转。把函数返回类型从 `String` 改成 `Int`，无需保存，调用处的 `length` 候选就会消失，撤销后恢复。 | [K2 引擎与外部 JAR](samples/kotlin/README.md)、[跨文件 stdio 回放](integration-tests/README.md) |
| Android XML | 从 Kotlin 的 `R.string.welcome` 或布局的 `@string/welcome` 补全、跳转到 XML 声明。未保存的资源改名、撤销和关闭会更新结果。 | 静态工程的 stdio 回放；[旧 R 二进制过滤](server/src/validation/README.md)仅做了快照验证 |
| Android 工程 | 从已信任工程导入 SDK、类路径和源集，切换变体后区分默认值、debug 覆盖和中文翻译。 | [真实 Gradle 模型](gradle-import/README.md)和[顺序切换实测](docs/m0.md) |
| 编辑器同步 | 通过 stdio 接收 UTF-16 增量编辑，推送带版本的诊断，关闭未保存文档后恢复磁盘内容。 | 独立 LSP 客户端，不等同于完整的 Neovim 验收 |
| BuildConfig | 已信任的 Gradle 工程可在 Kotlin 中解析已生成的 `BuildConfig.java`，补全、悬浮查看字段类型。 | Neovim 0.12.5、AGP 8.10.1、debug 变体实测；仅搜索当前变体模型报告的生成目录，不会自动运行生成任务。 |
| 资源文件与 ID | 补全和跳转 `R.drawable`、`R.layout`、`R.id`；图片仅索引路径，不读取像素。 | Neovim 0.12.5 验证了 `drawable-nodpi` PNG 补全和定位，以及[样例](samples/android)的布局与 `@+id` 跳转。 |

**已知限制：** 仅投影当前模块的字符串、drawable 和 layout 文件、`@+id` 及 `item type="id"`；依赖库资源和其他资源类型仍可能误报。Kotlin 文本变化后会重建 FIR 分析会话；增量文档同步不代表增量语义分析。不要把原型诊断当作构建结果。

### 待办事项

- [ ] **A08 · XML**：在真实 Android 工程中删除字符串资源再撤销，全程不保存，确认补全和跳转无需重启即可更新。
- [ ] **A09 · Kotlin ↔ XML**：验证跨文件修改后的诊断出现与清除，减少未支持资源类型造成的误报。
- [ ] **A10 · Neovim 优先**：在内置 LSP 客户端回放并记录补全、跳转、诊断和变体切换，覆盖断网与同步失败，测量编辑延迟和内存。
- [ ] **NixOS**：用 `flake.nix` 和 `flake.lock` 固定开发环境，在 `nix develop` 中验证无 SDK 构建、stdio 验收和 Neovim 样例连接。
- [ ] **后续**：评估增量 Kotlin 分析，再扩展到多模块、Java 源码和其他编辑器。详见[开发路线](android-lsp-architecture.md)。

## English

### Background

When you edit an Android app in Neovim, the XML declaration behind `R.string.welcome` depends on the active build variant and resource qualifiers. Reading the Kotlin file alone also misses unsaved changes in an XML buffer.

Android LSP is a local language server built first for **Neovim’s built-in LSP client**. It combines Kotlin type analysis, Android resources and unsaved buffers in one workspace. It runs without Android Studio, AI services or the official Kotlin LSP.

**Status: M0 feasibility prototype (A01–A07).** Validation covers one sample Android app module with `debug` and `release` variants. The [Neovim quick start](#neovim) needs no editor plugins. Full Neovim workflow validation is still pending.

### Features and limitations

| Feature | What works today | Evidence |
|---|---|---|
| Kotlin | Member completion, hover and source definitions. Change a function’s return type from `String` to `Int` without saving: `length` disappears at the call site and returns on undo. | [K2 engine and external JAR](samples/kotlin/README.md), [cross-file stdio replay](integration-tests/README.md) |
| Android XML | Complete `R.string.welcome` in Kotlin or `@string/welcome` in a layout and jump to the XML declaration. Results update on unsaved renames, undo and close. | Static workspace over stdio; [stale R binary filtering](server/src/validation/README.md) verified only on snapshots |
| Android projects | Import the SDK, classpath and source sets from a trusted build. Distinguish default values, debug overrides and Chinese translations when switching variants. | [Real Gradle models](gradle-import/README.md) and [sequential variant switches](docs/m0.md) |
| Editor sync | Accept incremental UTF-16 edits over stdio, push versioned diagnostics and restore disk contents when an unsaved document closes. | Standalone LSP client, not full Neovim acceptance |
| BuildConfig | Kotlin in trusted Gradle projects resolves an existing `BuildConfig.java` for field completion and hover types. | Verified with Neovim 0.12.5, AGP 8.10.1 and debug. Only the selected variant’s generated roots are searched. No generation task is run. |
| Resource files and IDs | Complete and navigate `R.drawable`, `R.layout` and `R.id`. Image indexing uses paths, not pixels. | Neovim 0.12.5 verified PNG completion and location in `drawable-nodpi`, plus layout and `@+id` navigation in the [sample](samples/android). |

**Known limits:** Projection covers local strings, drawable and layout files, `@+id` and `item type="id"`. Library resources and other resource types can still produce false positives. Kotlin text changes rebuild the FIR analysis session; incremental document sync does not imply incremental semantic analysis. Use the build, not prototype diagnostics, as the source of truth.

### Roadmap

- [ ] **A08 · XML**: Delete and restore unsaved string resources in a real Android project. Verify that completion and navigation update without a restart.
- [ ] **A09 · Kotlin ↔ XML**: Check that diagnostics appear and clear after cross-file edits. Reduce false positives for unsupported resource types.
- [ ] **A10 · Neovim first**: Replay and record completion, navigation, diagnostics and variant switches in the built-in client. Cover offline use and sync failures, and measure edit latency and memory.
- [ ] **NixOS**: Pin the development environment with `flake.nix` and `flake.lock`. Verify the SDK-free build, stdio checks and Neovim sample connection in `nix develop`.
- [ ] **Later**: Evaluate incremental Kotlin analysis, then expand to multiple modules, Java sources and other editors. See the [development plan](android-lsp-architecture.md).

## Neovim

在 Neovim 0.12.5 无界面模式下，已验证以下配置能连接服务，并从布局 XML 跳转到两处字符串声明。其他版本尚未实测。

Verified with headless Neovim 0.12.5: the configuration below connects to the server and resolves both string declarations from the layout XML. Other versions have not been tested.

**1. 构建 / Build**

从仓库根目录执行。需要 JDK 17 或 21，首次下载依赖需要网络；静态试用不需要 Android SDK。

Run from the repository root with JDK 17 or 21. The first dependency download needs network access. The static demo needs no Android SDK.

```sh
./gradlew :server:installDist
```

**2. 加载样例配置 / Load the sample configuration**

将下面的 Lua 保存为 `~/android-lsp-demo.lua`，仅用于此样例。使用 Neovim 0.11+ 的内置客户端，直接启动服务，不用 `gradle run`。

Save this Lua as `~/android-lsp-demo.lua` for this sample only. Neovim 0.11+ starts the server directly through its built-in client, not through `gradle run`.

```lua
local repo = vim.fn.getcwd()
vim.lsp.config('android_lsp', {
  cmd = { repo .. '/server/build/install/android-lsp/bin/android-lsp' },
  filetypes = { 'kotlin', 'xml' },
  root_dir = repo .. '/samples/android',
  init_options = { trusted = false, namespace = 'sample.app', variant = 'debug' },
})
vim.lsp.enable('android_lsp')
```

**3. 试用跳转 / Try navigation**

仍在仓库根目录运行。连接后将光标放在 `@string/welcome` 的 `welcome` 上，执行 `:lua vim.lsp.buf.definition()`。快速修复列表（quickfix）应列出 debug 覆盖和中文翻译。用 `:checkhealth vim.lsp` 检查客户端连接。

Stay in the repository root. Once connected, place the cursor on `welcome` in `@string/welcome` and run `:lua vim.lsp.buf.definition()`. The quickfix list should show the debug override and Chinese translation. Check the connection with `:checkhealth vim.lsp`.

```sh
nvim -u ~/android-lsp-demo.lua samples/android/app/src/main/res/layout/activity_main.xml
```

### 工程信任与变体 / Trust and variants

默认静态模式不执行 Gradle，也不推断 SDK 或外部依赖。**仅对已审查的工程**设置 `trusted = true` 并重启客户端：Gradle 会以当前用户权限执行工程代码。`offline = true` 不是沙箱。

Static mode runs no Gradle and infers neither the SDK nor external dependencies. **Only for a reviewed project**, set `trusted = true` and restart the client. Gradle runs project code with your permissions. `offline = true` is not a sandbox.

通过 `workspace/executeCommand` 调用 `android.sync`、`android.selectVariant`（`arguments: ["release"]` 或 `["debug"]`）和 `android.status`。等待 `syncing: false`，检查 `mode`、`variant` 和 `issues`；`stale` 表示仍在使用上次成功导入的模型。

Use `workspace/executeCommand` for `android.sync`, `android.selectVariant` (`arguments: ["release"]` or `["debug"]`) and `android.status`. Wait for `syncing: false` and check `mode`, `variant` and `issues`. A `stale` model is the last successful import.

### 验证与文档 / Verification and documentation

独立协议验收需要 POSIX 和 Python 3.9+。

The standalone protocol checks require POSIX and Python 3.9+.

```sh
./gradlew check :server:installDist :gradle-import:installDist
python3 -B integration-tests/run.py --latency-json /tmp/android-lsp-stdio.json
```

以下命令执行[样例工程](samples/android/README.md)的 Gradle 配置。请使用 JDK 17，设置 `ANDROID_HOME`，安装 Platform 36 和 Build Tools 36.0.0。

These commands run Gradle configuration for the [sample app](samples/android/README.md). Use JDK 17, set `ANDROID_HOME` and install Platform 36 and Build Tools 36.0.0.

```sh
./gradlew -p samples/android :app:assembleDebug :app:assembleRelease
cli=gradle-import/build/install/gradle-import/bin/gradle-import
"$cli" --trusted samples/android debug --sanitize
"$cli" --trusted samples/android release --offline --sanitize
```

[协作规则 / Contributing](AGENTS.md) · [依赖清单 / Dependencies](docs/dependencies.md) · [Apache-2.0](LICENSE) · [NOTICE](NOTICE)
