# Android LSP 技术架构与开发路线

设计草案 v0.1 · 2026-12-16 · 面向实现者与编程 Agent

## 1. 产品目标与第一条演示路径

目标是在开发者选择的编辑器里手写 Kotlin、Android XML 和 Java。代码理解在本地完成，不启动 Android Studio，也不调用 AI 服务。第一版主攻 Kotlin 和 XML，Java 源文件先支持被 Kotlin 引用，之后补齐 Java 编辑能力。构建、设备管理、调试和图形预览留给独立工具。

第一条可演示路径使用真实的 Android 工程，按下面的顺序操作。

1. 在没有 Android Studio 的环境中打开已信任的示例项目。Gradle 导入选中的 debug 变体，报告工程模型是否完整。
2. 在 Kotlin 中输入 `getString(R.string.wel▏)`，补全 `welcome`，转到正确的 XML 声明。普通成员如 `context.getStr▏` 也有来自实际 SDK 类型的候选。
3. 在打开的 XML 中把 `welcome` 改为 `greeting`，先不保存。Kotlin 和布局 XML 同步更新候选，旧引用产生准确诊断。撤销后诊断消失。
4. 在另一个 Kotlin 文件修改公开函数返回类型，不保存。调用点重新计算可用成员，不再显示旧类型的成员。
5. 切换到 release。仅 debug 存在的资源退出候选。关闭编辑器并重新打开，磁盘上未保存的修改不能复活。

前两步验证基本能力，后三步验证编辑器是否值得长期使用。首个版本只承诺在固定的单模块测试工程中完成以上操作。

## 2. 开源边界与依赖政策

| 层次 | 交付要求 | 验证方式 |
|---|---|---|
| 自研代码 | 建议 Apache-2.0。包括服务端、Gradle 导入器、客户端、测试与构建脚本 | 源码、构建说明、许可证和发布标签可追溯 |
| 构建与运行依赖 | 选用有明确开源许可且能追溯到源码的组件。单独记录打包方式与传递依赖 | 干净环境构建，锁文件、哈希校验、SBOM、NOTICE 和依赖来源清单 |
| 用户工程输入 | 用户本地的 Android SDK、项目依赖、私有库和生成物不打进发行包 | 无 SDK 时服务仍能启动，基础 XML 与纯 Kotlin 样例可测试 |
| 可选集成 | 基础功能不依赖闭源插件、官方 Kotlin LSP 二进制、云服务或专有 IDE | 仅用开源编辑器和命令行完成端到端验收 |

需要区分两个发布声明。第一项是语言服务本身以及随附组件完全开源。第二项是连 Android 平台输入也可由公开源码重建。如果要同时承诺第二项，单列严格构建任务，从固定的 AOSP 公开源码生成平台 API 桩和资源数据，核对 API 级别、签名及资源差异。在该任务通过前，完整 Android 语义依赖用户提供的平台文件，不能宣称全套 Android 工具链已经完成自由软件审计。

官方 Kotlin LSP 自述包含专有实现 [1]。即使仓库列有开源许可证，也需要检查实际发布物。Kotlin Analysis API 是候选基础库，先验证具体版本、来源、依赖闭包与可独立构建性 [2–5]。每个依赖记录版本、源码地址、许可证、用途、是否嵌入、再分发要求和替换方案。未核实的组件不得进正式发布包。Android SDK 组件按各自条款处理 [6]。

## 3. 系统边界

~~~text
Neovim / VSCodium / Zed
             │  LSP 3.17 over stdio
             ▼
  LSP 接入层 ── 文档同步、能力协商、取消、进度
             │
             ▼
  工作区协调器 ────── 构建导入器 ─── Gradle Tooling API / AGP
             │              │
             │        不可变工程模型
             ▼              ▼
  读取同一版本的源码、资源、依赖、变体
      │               │                │
      ▼               ▼                ▼
  Kotlin 后端    XML / 资源索引     Java 后端（后续）
      └───────────────┼────────────────┘
                      ▼
      统一符号查询、诊断归并、可验证的编辑计划
~~~

建议先建一个 Kotlin/JVM 多模块仓库，只有一个对编辑器可见的 LSP 进程。Gradle 构建逻辑在 Gradle 进程中运行。Kotlin 后端先通过接口隔离，若出现类加载冲突、内存回收困难或独立崩溃，再迁移为单工作区共享的子进程。首版避免每模块启动一个 JVM。

| 逻辑模块 | 负责 | 约束 |
|---|---|---|
| server | LSP4J、stdio、生命周期、客户端能力、结果转换 | stdout 只写协议消息，日志写 stderr |
| workspace | 文档覆盖层、位置换算、版本、调度、缓存失效 | 所有写操作串行提交，慢查询不阻塞输入 |
| model | 项目、模块、变体、编译单元、依赖边等只读数据 | 无 LSP4J、PSI、Gradle 类型 |
| gradle-import | 在受信任工程中读取工程模型，区分 AGP 适配器 | 支持取消、超时、错误分类与上次成功模型 |
| resources | XML 容错解析、资源声明和使用、覆盖合并、R 映射 | 保留原始位置，区分确定结果与未知结果 |
| kotlin-engine | 语法、符号解析、作用域、类型检查及候选生成 | 封装 Kotlin 版本相关代码，分析对象不跨会话 |
| features | 补全排序、跳转、引用、快速修复和重命名 | 同一查询使用同一份快照，提交编辑前验证版本 |
| integration-tests | 真实 Gradle 工程、stdio 测试客户端和基准回放 | 从进程边界验证用户可见行为 |

以上是职责边界。最初可以只拆成 model、server、gradle-import、kotlin-engine 和 integration-tests，其余先做包。仅在依赖隔离或复用确有必要时增加构建模块。

## 4. 构建导入与工程模型

### 4.1 按编译单元建模

一个模块可以同时有 main、单元测试、设备测试等不同编译上下文。避免将全仓库源文件和 JAR 放入同一个 classpath。下列为建议的数据契约，用于讨论字段与边界。

~~~text
BuildId       = canonicalRoot + includedBuildIdentity
ProjectId     = BuildId + gradleProjectPath
CompilationId = ProjectId + variant + componentKind
Compilation   = {
  id, namespace, applicationId?, compileSdk, minSdk, targetSdk?,
  sourceRoots, orderedResourceLayers, manifests, generatedRoots,
  bootClasspath, compileClasspath, projectEdges, sourceArtifacts,
  kotlinLanguageVersion, kotlinApiVersion, compilerFlags, jvmTarget,
  resourceFlags, completeness, issues
}
Snapshot      = {
  projectEpoch, selectedCompilations, documentRevisions,
  resourceEpoch, semanticEpoch, dependencyFingerprints
}
~~~

`applicationId` 可以因 flavor 或后缀改变。生成 R 类的包根据 `namespace` 确定 [7]。应用选中 debug 时，依赖库有可能选择其他匹配变体。每条依赖边必须记录 Gradle 实际解析到的目标，禁止按同名字符串推断。

### 4.2 两种导入路径

- **静态模式**用于未信任工程、缺少 SDK 或同步失败的场景。只读取文本与已有的本地元数据，识别可见目录，限制到语法、局部跳转和确定的资源引用。不得自行执行 wrapper、Gradle、注解处理器或项目插件。
- **完整模式**在显式信任后使用 Gradle Tooling API。第一轮获取项目和变体目录，第二轮按选中编译单元解析依赖和源集。优先试验 AGP 提供的 tooling model，例如 v2 的 AndroidProject、VariantDependencies。将其作为版本相关接口，用真实工程验证可得字段 [8–10]。
- 如果缺字段，试验通过受控的临时 init script 注册自有 ToolingModelBuilder，利用 AGP 公共 Variant API 采集所需信息。禁止修改用户工程，不直接依赖 AGP internal 类。若发现脚本注入与某一版本、隔离配置或配置缓存冲突，记录受影响组合并显式降级。
- 在 Gradle 侧把模型转为简单、可序列化的数据，不向服务端传 Project、Provider 或任意插件对象。未完成解析的字段使用 unknown 并附原因。禁止靠正则解析脚本产生“完整”模型。

初始候选测试矩阵按官方兼容文档选取 [11–13]，尚未实际构建验证。构建用户工程所需的 JDK 与运行 LSP 所需的 JDK 允许不同。

| 用途 | AGP | Gradle | 构建 JDK | compileSdk | Kotlin 接入 |
|---|---|---|---|---|---|
| 首个固定样例 | 9.0.1 | 9.1.0 | 17 | 36 | AGP 内置 Kotlin |
| 兼容回归 | 8.13.2 | 8.13 | 17 | 36 | 独立 Kotlin Android 插件，版本随样例锁定 |

先编译样例建立基准，再验证导入结果。不能通过是否声明 `org.jetbrains.kotlin.android` 来判断所有项目是否使用 Kotlin。首次同步、手动刷新、变体切换和构建输入变化才触发必要的模型更新。监视 settings、构建脚本、版本目录、gradle.properties、wrapper 配置及约定插件。若依赖了外部环境且变化无法检测，提供强制刷新。

### 4.3 生成代码与依赖

把 Android 平台 API、项目源码、JAR/AAR 的编译类、源码附件、生成目录分开。优先使用 Gradle 解析后的编译类路径。资源分析另取 AAR 的符号与资源，不能把 AAR 文件直接当普通 JAR。没有相应依据时，不声称能得到完整的库资源可见性。

R 由资源索引建立分析投影。BuildConfig、ViewBinding、Room、Hilt、KSP、KAPT 从真实存在且属于当前变体的输出接入。缺少输出时提示需要生成，提供按需运行的受信任操作。不要在每次编辑时编译，不要无依据生成用户业务类。校验切换变体后旧生成目录是否被移除。

## 5. 从键盘输入到正确结果

### 5.1 文档和一致性

服务端以打开的缓冲区为准，磁盘监视器不得覆盖未保存内容。收到 didClose 时撤销覆盖层，重新读取磁盘或移除已删除文件。重新打开同一 URI 时开启新的文档代次，不能只比较可能重用的版本号。

1. 收到 didChange 后按顺序应用全部增量。维护行起始偏移表，按协商的位置编码处理行列，首版支持 UTF-16。验证中文、emoji、CRLF、多次替换和 Windows URI。
2. 工作区提交新版本并取消过时的分析。每个请求捕获工程、变体、相关文件、资源和分析版本。A 文件不变但引用的 B 已改变时，同样要使依赖 B 的结果失效。
3. 补全和跳转优先。后台索引及诊断可以合并更新。返回前验证相关版本，过期请求按协议取消或重新计算，过期通知直接丢弃。不得让旧诊断覆盖新诊断。
4. 文件监听、版本切换、外部改动与重连都走相同的更新入口。全量重建是可验证的回退。磁盘只存可丢弃索引，缓存键包含模型版本、工具链、变体与输入指纹。未保存源码不能写入持久索引。
5. 同步失败时保留上次成功模型并标记 stale。跨变体复用不可靠，切换失败要维持原选中状态或进入受限模式。状态不完整时停用高风险重构。

### 5.2 Kotlin 语义后端是首要技术验证

Kotlin 的 PSI 提供语法树，Analysis API 提供符号、类型与作用域等语义。补全排序、自动导入、引用索引和重构仍需自己实现。Standalone 面向静态分析，可修改工程还需处理变更通知、缓存、读写约束和生命周期。官方平台接口仍有实验性 [2–5]。

| 验证 | 方法 | 失败时的处理 |
|---|---|---|
| 可构建 | 固定源码提交和依赖，在无 IDE 的干净环境分析两个文件与一个外部 JAR | 排查缺失制品及许可，评估从公开源码构建。放弃无法审计的依赖 |
| 静态正确性 | 用不可变源码快照新建分析上下文，验证跨文件定义和 Android API 类型 | 检查项目结构、JDK / SDK 和依赖输入 |
| 持续编辑 | 在内存修改公开签名、删除文件、添加同名符号，比较增量结果和全新快照结果 | 将静态实现保留为正确性基准。评估可修改的 Analysis API 平台适配层或经审计的开源 IntelliJ 平台组件 |
| 交互性能 | 在未完成表达式上连续请求补全，记录 P50、P95、峰值 RSS 和取消延迟 | 暂时提供快速语法候选或仅保存后完整分析，明确标记能力不足，不能宣称实时语义已完成 |

分析后端对外只返回普通类型，如符号标识、文本范围、类型摘要和诊断。禁止缓存活的 KaSession、KaSymbol、KaType 或把 PSI 当永久 ID。仅在允许的生命周期内用指针重新解析，恢复失败就重新查询 [4]。不得把每键全量建会话作为生产方案。

补全先确定语法位置，再收集局部作用域、接收者成员、扩展函数、可导入符号与 Android 资源。过滤可见性和类型不适用的候选，按前缀、上下文、是否需要导入排序。候选返回精确的替换范围，文档和昂贵信息延迟到 completionItem/resolve。导入冲突需保留限定名或给出可选别名。

### 5.3 资源索引与 R 类桥接

维护三类信息，资源声明、引用及代码可见的 R 字段。分别保存，避免把库资源合并的结果错误地当成某个模块自己的 R 类。

~~~text
ResourceId   = (ownerProject, namespace, type, originalName)
Declaration  = (id, qualifiers, sourceLayer, uri, nameRange, valueRange)
Usage        = (originCompilation, uri, range, referenceForm, resolvedId?)
RField       = (compilation, rClassFqn, nestedType, fieldName) -> ResourceId
~~~

- 从 values 中提取命名资源，从文件型目录读取文件资源，从布局中区分声明 `@+id/x` 和引用 `@id/x`。保留 XML 原名到生成字段名的映射，样式、点号和特殊资源按实际工具链输出验证。
- 先按选中变体筛选源集，再按相同配置合并覆盖，处理同优先级冲突。另保留各语言、夜间模式等配置。设备配置未知时，跳转可返回多个有效声明，悬浮信息应标明限定符。不要把翻译当重复声明 [14–15]。
- XML 的合并资源查找、Kotlin 的 R 类归属和 Android 框架资源分别解析。AGP 8.0 起非传递 R 默认开启，读取工程实际设置 [16]。判断 `android.R`、导入别名、同名局部对象和其他包的 R，不能只搜索字符串。
- 在没有新构建产物时，试验为当前分析会话生成最小的 Java R 桩，或通过符号提供器注入等价声明。首版原型先验证 `string`。按全限定名保证真实 R 和虚拟 R 只有一个生效，避免为屏蔽旧 R 丢弃同一个 JAR 中的其他类。源位置必须映射回 XML。只在分析环境中注入，不写入项目。
- 使用真实资源构建结果校验字段名称、所属包和可见性。已有产物早于未保存资源时，内存投影优先。构建不完整时仅对已证实的缺失资源报错。动态的 `getIdentifier` 不自动参与重命名。

**具体例子**。若 main 声明 `welcome`，debug 提供同名默认资源，main 的 values-zh 另有翻译，则 debug 下跳转应返回 debug 默认值与中文候选。release 下返回 main 默认值与中文候选。把 app 的 applicationId 添加 `.debug` 后，R 的归属仍由 namespace 决定。

### 5.4 XML、Manifest 和 Compose

XML 解析必须在属性值未闭合和标签残缺时继续提供候选，保留可映射回缓冲区的偏移。禁用外部实体与外部网络解析。先实现资源引用型属性、Manifest 的类名和常用系统属性，再扩展主题属性、依赖库自定义属性、样式和 Navigation。可评估 LemMinX 的解析与扩展能力 [17]。同一文档同类诊断只由一个后端负责。

Manifest 中需解析组件全名、相对类名与可解析的占位符。无法确定合并结果时保留源文件关系，不虚报类缺失。Compose 先处理普通 Kotlin 调用、具名参数、自动导入和 `stringResource(R.string.x)`。对编译器插件相关规则以实际编译结果测试，不能仅靠函数名检查。图形预览不属于编辑功能首版。

### 5.5 查找引用与重构

1. 用倒排索引获取候选文件，在同一快照下做符号解析，排除重载、遮蔽、不同命名空间和同名字符串。
2. 用 prepareRename 检查符号归属、模块可写性、图完整性、配置与名称冲突。第一版只支持已覆盖所有相关变体的本地字符串资源。不能证明完整性时返回原因。
3. 构造虚拟修改，在内存验证目标引用仍指向期望声明。遇到同名冲突、未解析别名、生成文件或未覆盖的引用形式则拒绝危险操作，保留只读查找。
4. 发送带文档版本的 WorkspaceEdit。关闭的文件核对磁盘指纹。客户端缺少必要的编辑能力时限制操作。编辑应用后等待文档或文件事件再更新索引。测试中将编辑应用到隔离副本并编译受影响变体。

### 5.6 诊断来源

实时诊断来自 XML、资源索引和已验证的 Kotlin 语义后端。完整 Lint 和编译器检查仅在可信工程按需执行，使用实际变体任务，单独标明来自最近一次磁盘构建的结果 [18]。保存前的内容与构建输入不同就隐藏陈旧错误。所有诊断带来源、稳定编码和精确范围，修复后显式清空。缺少 SDK、索引未完成、生成物未就绪优先显示一条可操作的工程状态，避免成百条衍生误报。

## 6. 协议与编辑器接入

以 LSP 3.17 的通用能力为基线，逐项协商。使用 LSP4J 前先验证锁定版本所支持的方法 [19–20]。首版用 stdio 测试进程和 Neovim 配置验证，再加 VSCodium 薄客户端。Zed 接入需单独验证文件选择器、多服务共存和自定义命令。

| 阶段 | 接口与行为 |
|---|---|
| 启动与同步 | initialize、initialized、shutdown、exit、didOpen、didChange、didSave、didClose、请求取消、配置和文件变更 |
| 首版交互 | completion、completionItem/resolve、definition、hover、publishDiagnostics。支持 capability 时发送工作进度和诊断版本 |
| 日常导航 | signatureHelp、references、documentSymbol、workspace/symbol、documentHighlight、semanticTokens、inlayHint |
| 编辑 | codeAction、prepareRename、rename、formatting。逐项测试再声明，不支持时不发布能力 |
| Android 特有能力 | workspace/executeCommand 暴露 android.sync、android.selectVariant、android.status、android.runLint。命令名为本项目约定，普通客户端也可通过配置选择变体 |

客户端仅负责启动服务、传递信任和配置、选择变体及展示进度。不要再让第二个语言服务为同一文件发布同类补全或诊断。资源索引和 K2 的结果应按同一符号身份去重，包括虚拟 R 的定义位置。JDT Core 是后续 Java 后端候选 [21]。如果采用独立 JDT LS，只让它拥有 Java 文件，并验证工程模型映射和跨语言引用能力后再开放混合重构。

## 7. 可独立交付的里程碑

阶段按可演示能力划分。以下顺序不代表固定工期。先用 M0 的数据决定 Kotlin 后端的工程量。

| 阶段 | 交付 | 允许进入下一阶段的证据 |
|---|---|---|
| M0 可行性 | 公开依赖清单、两文件 K2 样例、真实 Gradle 导入、一个 R.string 投影 | 干净环境能运行。证明跨文件改动被正确看见，比较全量与增量结果。若实时路径不通，先做可修改平台原型或明确发布范围 |
| M1 单模块编辑 | 单模块 debug/release、资源和普通成员补全、Kotlin 与布局跳到资源定义、基础诊断 | 通过第 1 节演示，协议全程可回放，编辑时 Gradle 调用次数为零 |
| M2 多模块 | app + library、flavor、独立 namespace、AAR、平台资源、test 和 androidTest | 变体、同名资源、依赖可见性与真实构建一致。缺依赖不产生大面积误报 |
| M3 日常编码 | 成员和扩展补全、导入、签名、引用查找、Manifest、常见 Compose 写法、生成物 | 选定样例的目标候选进入前五，定义与引用范围准确。不存在因缺少生成物引发的伪造候选 |
| M4 可靠编辑 | 创建缺失字符串、资源安全重命名、Kotlin 局部重命名、格式化与按需 Lint | 所有成功重构的样例修改后可编译。冲突、版本过期和不可写样例必须拒绝 |
| M5 混合工程 | Java 编辑、Kotlin 与 Java 双向导航、跨语言重构、Compose 专项检查、Gradle Kotlin DSL 独立上下文 | Kotlin ↔ Java 引用和生成代码通过完整对照。编译器插件未覆盖规则逐条披露 |
| M6 发布 | 多平台、冷热启动、崩溃恢复、离线模式、升级与兼容矩阵、开源审计 | 在承诺支持的组合上从源码构建、测试通过，发布物与 SBOM 对齐，附已知限制 |

**M0 失败时仍能交付什么**。如果静态语义正确但无法可靠增量更新，可单独交付资源和 XML 版本，在保存或显式刷新后更新 Kotlin 语义。将实时 Kotlin 功能保留为实验项，后续优先解决未保存变更。不能把陈旧结果包装成实时结果。

## 8. 可直接建立的首批任务

| 编号 | 依赖 | 任务与完成定义 |
|---|---|---|
| A01 | 无 | 建立仓库、工具链锁定、依赖来源与许可清单。纯 JVM 子项目在无 SDK 环境可构建 |
| A02 | A01 | 建立 app 样例、主资源、debug 覆盖和中文翻译。真实编译两种变体，记录版本及命令 |
| A03 | A01 | 写 Kotlin 两文件静态分析原型，用另一文件的符号和外部 JAR 验证类型与位置 |
| A04 | A03 | 不保存地改变返回类型，比较两种实现的输出、延迟和峰值内存，记录是否重建会话 |
| A05 | A02 | 导出 Gradle 模型，验证 namespace、SDK、源码与资源优先级。输出去除机器路径的样例 JSON |
| A06 | A03、A05 | 试验 R.string 投影，验证无构建产物和已有旧产物两种情况，返回 XML 原始位置 |
| A07 | A01 | 最小 stdio 服务和独立测试客户端，覆盖生命周期、取消、文档同步、UTF-16 与关闭回滚 |
| A08 | A05、A07 | 实现 XML 索引、未保存更新和引用补全。资源删除与撤销不需要重启 |
| A09 | A04、A06、A08 | 接入 Kotlin 语义和跨文件资源解析，验证 Kotlin ↔ XML 修改传播与诊断清除 |
| A10 | A09 | 在 Neovim 回放演示并录制协议测试。加入 release 切换、断网、同步失败及性能数据 |

依赖顺序允许 A02、A03、A07 分别推进。合并前至少提交复现命令、已验证行为、失败样例和限制。A04 的实时方案未通过时，A09 仅能发布明确标注的受限能力。完整的资源反向引用查询放在 M3。

## 9. 验收样例和性能预算

建议把期望结果独立保存在测试数据中，避免服务端与测试端共用同一套解析代码。静态编译器只能验证代码合法性。补全排序、跳转范围和未保存快照由手工标注与独立协议客户端验证。

| 测试 | 操作 | 期望 |
|---|---|---|
| T01 | 未信任工程包含写标记文件的配置逻辑，打开并查询 XML | 未写标记、未启动 Gradle，局部编辑可用 |
| T02 | A.kt 中 `fun value() = "ok"` 改为 `fun value() = 42`，B.kt 使用 `value().length` | 未保存时出现类型相关诊断，补全不再有 String.length。撤销后恢复 |
| T03 | XML 中新增、删除、撤销 `string/welcome` | Kotlin 与布局的补全、定义、诊断同步变化，关闭未保存 XML 后还原 |
| T04 | main、debug、values-zh 同名资源，快速切换 debug → release → debug | 默认值与翻译分别解析，最终结果只属于最后一次选择 |
| T05 | app 与 lib 各有 title，同时引入 `import sample.lib.R as LibR`、`android.R` 和局部 R | 各自跳到正确来源。普通同名对象不触发 Android 资源处理 |
| T06 | 人为延迟旧诊断，快速修改两次，关闭重开同一文件 | 旧结果不会覆盖最新结果，关闭后无残留诊断 |
| T07 | 文件含 emoji、中文、CRLF 和空格路径，完成一次带替换的补全 | 范围精确，未截断字符，工作区没有多余改动 |
| T08 | 删掉依赖或生成目录，模拟 Gradle 导入失败再恢复 | 明确显示受限状态。恢复后移除误报，旧变体结果不会泄漏 |
| T09 | 资源重命名覆盖翻译、变体、XML 与 Kotlin，再引入冲突 | 成功用例编译通过，冲突用例不产生半套编辑 |
| T10 | 只改 Kotlin 函数体、资源值或公共签名 | 记录失效范围。单次编辑不触发 Gradle，不无条件扫描全仓库 |

**性能目标只用于首轮测量**。固定测试机、项目提交、JDK、CPU、内存和缓存状态。单模块热态先以资源补全 P95 ≤ 50 ms、Kotlin 补全 P95 ≤ 150 ms、定义跳转 P95 ≤ 150 ms、停输到诊断 P95 ≤ 800 ms 为讨论起点。每组先预热，再回放至少 200 次操作，同时公布错误率、取消率、超时数和命中率。只返回空列表不算成功。

冷启动分开记录协议就绪、工程导入完成、首个正确补全的时间。报告服务端、可选分析进程、Gradle daemon 的 RSS 和峰值，不能只报 JVM 堆上限。用连续编辑及重复切换变体检查内存是否持续增长。多模块工程独立测量，禁止把小样例数据作为大型工程承诺。

## 10. 第一轮交给编程 Agent 的指令

> 请按本文执行 M0 与最小协议验证，优先完成 A01 至 A07。先检查现有仓库和构建工具，在能运行的环境中直接实现并测试。最终产品不依赖任何模型、Android Studio、闭源 Kotlin LSP 或专有 IDE 插件。对新增依赖给出版本、源码位置、许可证和可构建证据。
>
> 交付一个真实的单模块 Android 工程及一个不需要 SDK 的 Kotlin 两文件样例。用 Gradle 导出 debug/release 模型。让测试客户端保持两个 Kotlin 文档打开，在未保存状态将 A.kt 的返回类型由 String 改为 Int，验证 B.kt 的旧候选和旧诊断不会残留。另做 R.string 到 XML 的定位原型，包含旧构建产物场景。先用全新快照获得正确性基准，再评估持续更新方案，记录是否重建了会话。
>
> 提交源码、自动测试、运行命令、失败日志摘要、性能原始数据与一份架构决策记录。注明哪些行为只在静态快照上验证、哪些已通过真实 stdio、哪些仍未验证。若 SDK、制品或网络不可用，继续完成独立测试并给出可复现的阻塞条件。禁止使用固定候选、伪造工程模型或仅凭正则匹配来冒充语义分析。不要在这个阶段开发设备管理、界面预览或通用 IDE。

## 11. 核对资料

以下链接用于追溯技术判断。里程碑、模块名、性能目标和版本样例均为本方案建议。

1. [JetBrains Kotlin LSP 项目状态与开源范围](https://github.com/Kotlin/kotlin-lsp#project-status)
2. [Kotlin Analysis API 总览](https://analysis-api.kotlinlang.org/)
3. [Kotlin Analysis API 平台接口、变更事件与生命周期](https://github.com/JetBrains/kotlin/blob/master/analysis/analysis-api-platform-interface/README.md)
4. [KaSymbolPointer 及会话边界](https://kotlin.github.io/analysis-api/api/analysis-api/org.jetbrains.kotlin.analysis.api.symbols.pointers/-ka-symbol-pointer/)
5. [KT-74247 关于 Standalone 文件修改的讨论](https://youtrack.jetbrains.com/issue/KT-74247/Analysis-API-add-a-way-to-perform-modifications-to-a-KtFile)
6. [Android SDK 条款及开源组件说明](https://developer.android.com/studio/terms)
7. [Android namespace 与应用标识](https://developer.android.com/build/configure-app-module)
8. [Gradle Tooling API 和 BuildAction](https://docs.gradle.org/current/userguide/tooling_api.html)
9. [AGP 插件开发与公共 API](https://developer.android.com/build/extend-agp)
10. [AOSP 中一份 Android Studio Gradle 同步实现](https://android.googlesource.com/platform/tools/adt/idea/+/95c0ae1fa6b35e2d202ed2c56e83d3e38d05a3f8/project-system-gradle-sync/src/com/android/tools/idea/gradle/project/sync/PhasedSyncProjectModelProvider.kt)
11. [AGP 9.0 兼容矩阵](https://developer.android.com/build/releases/agp-9-0-0-release-notes)
12. [AGP 8.13 兼容矩阵](https://developer.android.com/build/releases/agp-8-13-0-release-notes)
13. [AGP 内置 Kotlin](https://developer.android.com/build/migrate-to-built-in-kotlin)
14. [构建变体、源集和合并优先级](https://developer.android.com/build/build-variants)
15. [资源限定符与配置选择](https://developer.android.com/guide/topics/resources/providing-resources)
16. [AGP 8.0 非传递 R 的默认值](https://developer.android.com/build/releases/agp-8-0-0-release-notes)
17. [Eclipse LemMinX](https://github.com/eclipse-lemminx/lemminx)
18. [Android Lint](https://developer.android.com/studio/write/lint)
19. [LSP 3.17 规范](https://microsoft.github.io/language-server-protocol/specifications/lsp/3.17/specification/)
20. [Eclipse LSP4J](https://github.com/eclipse-lsp4j/lsp4j)
21. [Eclipse JDT Core](https://github.com/eclipse-jdt/eclipse.jdt.core)
