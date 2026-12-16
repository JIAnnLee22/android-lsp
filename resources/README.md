# `resources`：单编译单元的 `R.string` 原型

## 接入

```kotlin
val index = ResourceIndex(snapshot)
val answer = index.query(path, utf16Offset) // null：本索引不处理；空 Answer：已识别但暂无结果
val issuesForFile = index.diagnostics[path].orEmpty() // 新快照没有诊断时，调用方清空旧诊断
val virtualSources = index.projection                 // Path -> Kotlin 源文本，仅用于分析
```

- `Snapshot.files` 是该快照的全部文本输入，包含选定源集内的磁盘文件及未保存覆盖层；本模块不读写磁盘。`Compilation.resources` 是从低到高排列的 `res` 根目录，`Compilation.sources` 是 Kotlin/Java 源根目录（或文件路径）。路径使用相同的绝对/相对坐标。编辑、删除、关闭回滚或切换变体后由调用方用新快照重建；不要复用旧索引或分析会话。
- XML 支持 `<resources>` 的直接 `<string name="…">` 和 `<item type="string" name="…">`，以及资源目录内属性或纯文本中的 `@string/name`、`@当前.namespace:string/name`。别名本身可跳转；别名值中的引用可继续跳转到目标。支持未完成的引用补全。相同名称、相同限定符按层覆盖；不同限定符独立保留。例如 debug 默认值覆盖 main 默认值，但仍可跳到 main 的 `values-zh`。同层同配置重复项在各自名称处报告。所有位置是原文本 UTF-16 半开区间，补全替换完整名称，不只替换前缀。
- Kotlin 快速查询识别当前命名空间的 `R.string.name`、显式导入、`import …R as AppR` 及全限定引用。它不执行 Kotlin 名称/类型解析；发现同名绑定、冲突导入或其他歧义时主动跳过。遮蔽判断可能屏蔽同一文件内无关作用域的候选，无法解析继承、隐式接收者、第三方符号或字符串模板中的表达式；最终语义由 Kotlin 后端负责。`applicationId` 不参与 R 归属，`android.R` 和外部包的 R 不归本索引处理。

## 分析投影与旧 R

把 `projection` 挂载为同一快照的分析源码，并在解析 JAR 或 class 目录时过滤 `index.shadowsBinaryClass(internalName)` 返回 `true` 的条目。参数形如 `demo/app/R$string`（JVM 内部名，不含 `.class`；多版本 JAR 应先按其有效类名归一）。只隐藏匹配的 R 类族，保留同一容器中的其他类。不能逐类过滤的后端**不能仅添加投影并假定它优先**；本模块不修改调用方 classpath，由服务端的 `Projection` 在送入 Kotlin 引擎前执行过滤。后端若跳到虚拟 `R.kt` 的字段名，可再次调用 `query(virtualPath, fieldOffset)` 映射回有效的 XML 声明。

投影只包含 `string`，不是可供运行的 Android R；整数是占位值。XML 原名保留，生成字段将点号变为下划线；不同原名映射到同一字段时不投影该歧义字段。不能确认合法命名空间或发现同包的源码 `R` 时不投影。挂载投影时同名旧 R 的其他嵌套类型也不可用。

## 范围与验证

- 仅覆盖当前模块的字符串资源，不推断依赖、AAR、平台资源、R 传递性、设备配置、Manifest、其他资源类型或动态引用。XML 扫描不会解析外部实体；声明名称仅解码预定义/数字实体，引用仅支持原始文本拼写。不会解析 CDATA 中的引用、数据绑定或完整 XML 语义。
- 仅在命名空间已知、导入无问题、`values` 输入可读且 classpath 为空的单模块快照中发出 `resource.missing-string`。模型未区分类路径上的 SDK 与可能贡献资源的依赖，有 classpath 时宁可漏报；确定的本地补全和跳转仍可用。调用方须用 `Compilation.issues` 标记部分导入或不完整的文件清单，并避免转发由不完整投影引起的 Kotlin 缺失诊断。
- 模块构建：`./gradlew :resources:build --offline --console=plain`。固定检查见 `./gradlew :server:validateProjection` 和 `python3 -B integration-tests/run.py --suite resources`。临时 JShell 快照验查了覆盖/翻译、未保存替换、UTF-16、别名、遮蔽、残缺 XML 和不完整模型的诊断抑制。
- 旧类产物复现：SDK Build Tools 36.0.0 的 `aapt2 compile` / `aapt2 link --java` 生成包含 `obsolete` 的真实 R，并与 `Peer` 一同 `javac` 打包。用从快照移除 `obsolete` 后的投影进行 Kotlin 2.3.21 编译：无旧 JAR 可编译；使用逐类过滤后的 JAR 仍可引用 `Peer`，`R.string.obsolete` 则从旧 JAR 单独使用时的成功变成 `unresolved reference`。AAPT2 同时验证了 `label.alt → label_alt` 与 `when` 字段名。此验证是静态编译，不涵盖 AGP 变体导入、实时分析或端到端协议。
