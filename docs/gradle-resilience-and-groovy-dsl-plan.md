# Gradle 同步容错（Last-Known-Good）、触发策略与 Groovy DSL 增强方案

> 状态：方案已确认，待实施
> 适用范围：`kb-workspace-api`、`kb-plugin-gradle`（`kb-gradle-server`）、`extensions/packages/workspace-protocol`、`extensions/kb-gradle`
> 架构红线：Groovy 解析与 Gradle 容错严格收敛在 `kb-gradle-server` 与 `kb-gradle` 扩展侧，**绝不污染 `kb-jvm-server`（Java / Kotlin 统一语言后端）**
> 关联文档：[unified-lsp-host-plan.md](unified-lsp-host-plan.md) · [gradle-tooling-model-plan.md](gradle-tooling-model-plan.md) · [architecture.md](architecture.md)

---

## 1. 背景与目标

在真实 Gradle / Android / 混合项目开发中，存在三类影响日常体验的痛点：

1. **同步失败导致“越改错越没提示”**：当 `build.gradle(.kts)` 编辑出错或网络波动导致 Gradle 同步失败时，现有快照缓存因指纹不匹配直接失效，前端将失败项目从 `imported` 列表中剔除并覆盖侧边栏状态，冷启动或异常状态下甚至清空模块与依赖，导致 Java/Kotlin 与脚本同时失去代码提示。
2. **自动保存误触发同步**：开启 VS Code `afterDelay` 自动保存后，构建脚本写到一半尚未完成就被自动保存并触发 `FileSystemWatcher`，反复拉起失败的 Gradle 同步。
3. **Groovy DSL 支持过于单薄**：`extensions/kb-gradle/src/gradleScriptIntellisense.ts` 仅依赖静态硬编码词条与简单大括号扫描，无法感知项目真实 `configurations` / `extensions`，缺少基于官方语法树的语法诊断、嵌套上下文识别、大纲、折叠与跳转能力。

本方案围绕上述三点给出可分步落地的工程设计。

---

## 2. 方案一：Gradle 同步失败保留上一次成功配置（Last-Known-Good）

### 2.1 磁盘快照存储与保留机制

复用现有 `WorkspaceSnapshotCache`（`server/kb-workspace-api/.../WorkspaceSnapshotCache.java`）：

* **存储路径**：`$XDG_CACHE_HOME/kb-lang/snapshots/`（未设置时默认为 `~/.cache/kb-lang/snapshots/`）。
* **文件命名**：`gradle-<SHA256(projectRoot)前24位>.json`，每个项目根目录对应唯一快照文件。
* **原子写入与写保护**：
  * 仅在 **同步成功**（`!stale`）时先写入 `*.json.tmp`，再通过 `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` 原子替换。
  * **同步失败路径绝不覆盖磁盘上最后一次成功的快照**。
* **保留周期**：无时间过期策略，持久保留在磁盘上；仅在下一次同步成功覆盖、`CACHE_SCHEMA_VERSION` 升级或用户手动清理缓存目录时失效。
* **跨重启兜底**：即使项目同步失败后关闭或重启 VS Code，正常指纹匹配未命中且重新同步仍失败时，仍可从磁盘加载最后一次成功的快照恢复代码提示。

### 2.2 协议与快照层（`kb-workspace-api` + `@kb-lang/workspace-protocol`）

1. **`WorkspaceContext` 新增降级元信息**：
   * `boolean stale`：标记当前上下文来自“上一次成功快照”的降级回退。
   * `String syncError`：本次同步失败的精简错误摘要（优先提取 `build.gradle(.kts):line` 与根因消息）。
   * `long lastSyncedAtEpochMs`：上一次成功同步的时间戳（便于前端 tooltip 展示快照时效）。
2. **`WorkspaceSnapshotCache` 新增 `tryLoadLastKnownGood(String buildTool, Path projectRoot)`**：
   * 仅校验 `schemaVersion == CACHE_SCHEMA_VERSION`、`entry.context != null` 且包含有效模块或 `scriptClasspath`。
   * **跳过构建文件指纹校验**，读取后标记 `fromCache = true` 与 `lastSyncedAtEpochMs = entry.createdAtEpochMs`。

### 2.3 后端导入容错层（`server/kb-plugin-gradle`）

改造 `GradleProjectImporter#importProject`：

1. 将 `GradleConnector` 连接、`runBuildAction` 与 `importIdeaFallback` 整体纳入异常捕获。
2. **成功路径**：`stale = false`、`syncError = null`、`lastSyncedAtEpochMs = now` → 原子写入 `WorkspaceSnapshotCache.save(...)` 并返回。
3. **失败路径**：
   * 提取精简根因摘要 `errorSummary`；
   * 调用 `WorkspaceSnapshotCache.tryLoadLastKnownGood("gradle", normalizedRoot)`：
     * **命中历史成功快照**：设置 `stale = true`、`syncError = errorSummary`、`fromCache = true`，**正常返回该快照**（不抛出 RPC 异常）；
     * **无任何历史快照（首次导入即失败）**：保持抛出异常，由前端提示用户修复构建脚本后重试。

### 2.4 前端内存兜底与 UI 降级提示（`extensions/kb-gradle`）

1. **内存态兜底（`extension.ts`）**：
   * 维护 `lastGoodWorkspaces: Map<string, WorkspaceContext>`。
   * 同步返回 `stale === true` 或 RPC 异常（如进程超时/崩溃）时，保留 `lastGoodWorkspaces.get(dir)` 在 `imported` 列表中，**不再清空侧边栏或隐藏 `kb.gradle.hasProjects` 视图**。
   * **避免无意义清缓存**：当回退快照与 `workspaceBus` 当前已发布模型的有效内容一致（仅 `stale`/`syncError` 变化）时，**不重复调用 `workspaceBus.publishWorkspace(...)`**，防止 `kb-jvm-server` 无谓清空 K2/javac 缓存；若冷启动时 `workspaceBus` 尚未发布过，则发布一次以立即恢复代码提示。
   * `finally` 块始终发送 `kb/syncStatus { syncing: false }`，防止语言服务端停留在静默诊断态。
2. **侧边栏与通知可视化（`gradleTreeProvider.ts`）**：
   * 当 `context.stale === true` 时，项目根节点显示 `$(warning)` 图标，副标题显示 `sync failed (using last good)`，Tooltip 展示上次成功时间与错误摘要。
   * 在项目节点顶部挂载一条可点击的同步失败诊断节点（点击打开 `KB Gradle` 输出面板或触发重新同步），并弹出非阻塞提示（**Reload** / **Show Output**）。

---

## 3. 方案二：构建文件同步触发时机与防抖配置

针对开启 VS Code 自动保存（如 `afterDelay`）时的误触发问题，参考 Dart/Flutter 对 `pubspec.yaml` 的触发时机设计，结合 VS Code `TextDocumentSaveReason`（`Manual` / `AfterDelay` / `FocusOut`）提供细粒度配置。

### 3.1 新增配置项（`extensions/kb-gradle/package.json`）

| 配置键 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `kb.gradle.syncOnBuildFileChange` | `enum`: `"manual"` \| `"all"` \| `"prompt"` \| `"never"` | `"manual"` | 构建文件变更时的 Gradle 同步触发策略 |
| `kb.gradle.syncDebounceMs` | `number` | `1500` | 连续保存或外部批量文件变动（如 `git checkout`）的防抖合并时长（ms） |

各模式行为定义：

* **`"manual"`（默认，仅手动保存时同步）**：
  * 编辑器内主动按 `Ctrl+S`（`TextDocumentSaveReason.Manual`）保存构建文件后，经防抖自动触发同步；
  * VS Code `AfterDelay` / `FocusOut` 自动保存**不触发同步**，避免代码写到一半自动保存导致同步报错；
  * 检测到外部变更（如 `git pull` / 切分支 / 外部脚本修改）时，弹出单条去重提示让用户确认同步。
* **`"all"`（所有保存与变更时同步）**：
  * 手动保存、自动保存及外部文件变更经防抖后均自动同步。
* **`"prompt"`（变更时弹窗提示）**：
  * 任意保存或外部变更经防抖后弹出单条去重提示（按钮：**Reload Gradle** / **Always on Manual Save** / **Ignore**），由用户点击确认后再同步。
* **`"never"`（从不自动同步）**：
  * 仅在首次打开项目或用户手动点击侧边栏刷新按钮 / 执行 `kb.gradle.refreshWorkspace` 时同步，平时不自动同步也不弹窗。

### 3.2 监听范围与去重机制（`extensions/kb-gradle/src/extension.ts`）

* **监听文件集合**：补齐 `libs.versions.toml`，统一覆盖：
  * `build.gradle`、`build.gradle.kts`、`settings.gradle`、`settings.gradle.kts`、`gradle.properties`、`libs.versions.toml`。
* **保存原因追踪与双事件去重**：
  * 通过 `vscode.workspace.onWillSaveTextDocument` 记录每个文档最近一次保存的 `TextDocumentSaveReason` 与时间戳；
  * 在 `vscode.workspace.onDidSaveTextDocument` 中按 `kb.gradle.syncOnBuildFileChange` 判定是否调度防抖同步或弹窗；
  * `FileSystemWatcher` 对刚刚由编辑器保存产生的短窗口（例如 1000ms 内）同路径事件进行去重，仅将真正的外部变更（创建/删除/外部修改）路由至外部变更处理逻辑；
  * 采用单飞防抖定时器 + 弹窗去重标志，防止并发/重复弹窗与同步风暴。

---

## 4. 方案三：基于官方库的 Groovy DSL 支持（`*.gradle`）

### 4.1 架构原则与克制边界

* **使用官方编译器库，不手写正则/括号状态机**：在 `server/kb-plugin-gradle`（`kb-gradle-server` 独立进程）中引入 **`org.apache.groovy:groovy:4.0.29`**（与 Gradle 9 运行时同代），**严禁引入 `kb-jvm-server`**。
* **只跑到 `Phases.CONVERSION` 阶段**：仅做词法与语法 AST 解析（`SourceUnit` → `ModuleNode`），**绝不执行任何脚本代码**，不做重型静态类型推导。
* **通过轻量 RPC 通信**：在 `kb-gradle-server` 新增 JSON-RPC 方法 `kb/analyzeGroovyScript`，由 `extensions/kb-gradle` 按需调用，无需新增独立 LSP 进程。

### 4.2 后端 Groovy AST 分析器（`server/kb-plugin-gradle`）

1. **`GroovyScriptAnalyzer`**（基于 `org.codehaus.groovy.control.CompilationUnit` / `SourceUnit` + `Phases.CONVERSION`）：
   * **语法诊断（Diagnostics）**：捕获 `MultipleCompilationErrorsException` / `SyntaxException`，提取精确行、列与错误消息返回给前端。
   * **光标嵌套块路径（Block Path）**：遍历 `ModuleNode` 中的 `MethodCallExpression` 与 `ClosureExpression`，根据光标 `(line, column)` 返回准确的嵌套块路径（例如 `['android', 'defaultConfig']`、`['dependencies']`、`['tasks', 'register']`），天然不受字符串/注释内花括号干扰。
   * **文档大纲（DocumentSymbols）与折叠区间（FoldingRanges）**：直接从 `ModuleNode` 顶层调用块（`plugins`、`repositories`、`dependencies`、`android`、`java`、`tasks.register(...)`、方法/类/变量定义）提取精确起止行列。
   * **脚本引用提取**：提取 `project(':xxx')`、`include ':xxx'`、`apply from: '...'`、`libs.xxx` 等节点位置供跳转使用。

2. **运行时真实 DSL 元数据采集（`server/kb-plugin-gradle/src/main/resources/init/kb-init.gradle`）**：
   * 在 `KbJsonModelBuilder` 同步时顺手采集每个模块的轻量 `GroovyDslMetadata` 并随 `WorkspaceContext` 一并持久化（同步失败时随 Last-Known-Good 一起保留）：
     * `configurations`：项目全部真实配置名（如 `implementation`、`compileOnly`、`ksp`、`debugImplementation` 等）；
     * `extensions`：项目已注册的扩展名 → JVM 类型 FQN + 常见公开属性/方法摘要（支持常见一层嵌套块）；
     * `extraProperties`：`ext` 中定义的属性名列表；
     * `tasks`：复用已有 `BuildTaskInfo`。

### 4.3 前端集成与交互（`extensions/kb-gradle`）

升级 `extensions/kb-gradle/src/gradleScriptIntellisense.ts`，接入 `kb/analyzeGroovyScript` 与 `WorkspaceContext` 中的 `GroovyDslMetadata`：

* **Diagnostics**：编辑或打开 `.gradle` 文件时防抖调用 `kb/analyzeGroovyScript`，将 Groovy 语法错误发布到独立 `DiagnosticCollection`（`kb-gradle-groovy`）。
* **Completion & Hover**：
  * 使用 AST 返回的嵌套块路径，结合当前模块真实的 `extensions`、`configurations`、`extraProperties`、子项目列表、`gradle/libs.versions.toml`（`libs.<alias>` / `libs.bundles.<alias>` / `libs.plugins.<alias>`）与 `gradle.properties` 提供上下文补全与 Hover 文档；
  * 保留 Groovy 惯用语法片段（单引号、无括号调用、`def`、`ext { }`、`tasks.register('...') { }`、`tasks.named('...') { }`）。
* **Go to Definition**：
  * `project(':mod')` / `include ':mod'` → 跳转到对应子模块 `build.gradle(.kts)`；
  * `libs.<alias>` / `libs.versions.<key>` / `libs.plugins.<alias>` → 跳转到 `gradle/libs.versions.toml` 对应行；
  * `apply from: 'xxx.gradle'` → 跳转到目标脚本文件；
  * 已知扩展名或 Gradle API 类型（如 `android`、`JavaCompile`）→ 通过 `kb-jar://` 复用 `kb-java` 虚拟文档跳转至类声明/反编译源码。
* **DocumentSymbol & FoldingRange**：直接消费 AST 解析返回的符号与折叠区间，为 `.gradle` 提供右侧大纲与块折叠。

---

## 5. 分步实施路线与验收标准

| 阶段 | 核心交付 | 涉及模块 | 验收标准 |
| :--- | :--- | :--- | :--- |
| **Step 1：同步容错 + 触发策略与防抖** | 1. `WorkspaceContext` 新增 `stale`/`syncError`/`lastSyncedAtEpochMs`；<br>2. `WorkspaceSnapshotCache.tryLoadLastKnownGood`；<br>3. `GradleProjectImporter` 失败回退且不覆盖磁盘快照；<br>4. `kb-gradle` 新增 `syncOnBuildFileChange`（`manual`/`all`/`prompt`/`never`）与 `syncDebounceMs`、防抖去重、侧边栏 `$(warning)` 降级提示 | `kb-workspace-api`<br>`kb-plugin-gradle`<br>`extensions/packages/workspace-protocol`<br>`extensions/kb-gradle` | 1. 单测验证构建文件写错后同步失败仍返回上次成功快照且不覆盖磁盘缓存；<br>2. 侧边栏保留模块树并显示警告；回退同模型不触发 `kb-jvm-server` 清缓存；<br>3. 默认 `manual` 模式下 `afterDelay` 自动保存不触发同步，`Ctrl+S` 手动保存经防抖触发同步 |
| **Step 2：Groovy 官方 AST 解析 + 动态元数据** | 1. `kb-plugin-gradle` 引入 `org.apache.groovy:groovy:4.0.29` 实现 `GroovyScriptAnalyzer` 与 `kb/analyzeGroovyScript` RPC；<br>2. `kb-init.gradle` 采集模块真实 `configurations`/`extensions`/`extraProperties`；<br>3. `extensions/kb-gradle` 接入诊断、动态补全、Hover、Definition（子项目/TOML/`apply from:`/API 类）、DocumentSymbol、FoldingRange | `kb-workspace-api`<br>`kb-plugin-gradle`<br>`extensions/packages/workspace-protocol`<br>`extensions/kb-gradle` | 1. `kb-jvm-server` 零 Groovy 依赖；<br>2. `.gradle` 语法错误精确标红，字符串/注释内花括号无误报；<br>3. `dependencies`/`plugins`/扩展块动态补全真实配置与 `libs.*`；<br>4. `project(':')`、`libs.*`、`apply from:` 可精确跳转；大纲与折叠正常 |
| **Step 3：全量回归与测试补齐** | 补充前后端单元测试与 E2E 用例，全量跑通 8 个后端模块测试与 `extensions` E2E 套件 | `server/`<br>`extensions/` | `gradlew test` 与 `npm run test:e2e`、`test:launch-plan`、`test:workspace-bus` 全绿 |
