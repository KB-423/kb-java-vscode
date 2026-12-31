# kb-lang-platform 架构与通信契约

> 版本：v2.0.0（前端 3 插件 + 单 JVM 统一语言后端基线）  
> 目标：打造一套「**1 个统一 Java/Kotlin LSP 插件（后端按模块拆分、单 JVM 一体化发行）+ 2 个独立构建工具插件（Gradle / Maven）**」的分布式语言平台。后端遵循 `clangd` 模式独立分发（默认 `--stdio`，调试/复用支持 `--socket <port>`），VS Code 扩展层最终只保留 **3 个扩展**：`kb-java`（Java/Kotlin 统一 LSP）、`kb-gradle`、`kb-maven`。

---

## 1. 总体架构与数据流

```text
VS Code Extension Host（共 3 个扩展）
┌───────────────────────────┐        publishWorkspace()        ┌──────────────────────────────┐
│ kb-gradle / kb-maven (TS) │ ───────────────────────────────► │ kb-java (TS)                 │
│ 构建面板 + ProjectImporter │                                  │ Java/Kotlin 统一 LSP 插件     │
└─────────────┬─────────────┘                                  │  ├─ 内置粘性 Workspace 总线   │
              │ stdio / socket                                 │  ├─ 虚拟文档 kb-jar / kb-kt-jar│
┌─────────────▼─────────────┐                                  │  └─ Java DAP 调试客户端     │
│ kb-gradle-server          │                                  └──────────────┬───────────────┘
│ kb-maven-server (+worker) │                                                 │ stdio / socket
└───────────────────────────┘                                  ┌──────────────▼───────────────┐
                                                               │ kb-jvm-server (单 JVM 统一后端)│
                                                               │  ├─ kb-semantic-core (Java)  │
                                                               │  └─ kb-kotlin-core (Kotlin,  │
                                                               │                      惰性初始化)│
                                                               └──────────────────────────────┘
```

### 核心设计原则
1. **语义与构建彻底解耦**：`kb-jvm-server` 不包含任何 Gradle/Maven 依赖与解析逻辑，彻底消除多构建工具之间的 ClassLoader 污染与版本冲突。
2. **后端分模块、前端 3 插件一体化**：后端继续按 `kb-workspace-api`、`kb-jvm-server`、`kb-semantic-core`、`kb-kotlin-core`、`kb-kotlin-k2`、`kb-plugin-gradle`、`kb-plugin-maven`、`kb-maven-worker` 模块化开发；前端取消独立 `kb-workspace`、`kb-kotlin` 分包与动态外挂 JAR 加载模式，收敛为 **`kb-java`（Java/Kotlin 统一 LSP）+ `kb-gradle` + `kb-maven`** 三个扩展。
3. **进程内惰性初始化**：`kb-jvm-server` 静态聚合 Java 与 Kotlin 模块随 `kb-java` 一体化打包，但在纯 Java 工程下保持 Kotlin 分析引擎未初始化，保证零额外内存与 CPU 开销。
4. **独立分发（clangd 模式）**：后端通过 Gradle `application` 插件打包为标准发行包（`bin/` 启动脚本 + `lib/*.jar`），避开 Fat JAR 的 `META-INF/services` 与 Multi-Release 冲突。

---

## 2. 技术栈选型基线

| 维度 | 选型 | 说明 |
| :--- | :--- | :--- |
| **后端语言与编译目标** | **Java（`--release 17` 字节码）+ Kotlin（`kb-kotlin-k2`）** | 可运行于 JDK 17+（编辑 Java 21+ 项目建议使用 JDK 21+），通过 `--release` / `classpath` 支持解析用户 Java 8 ~ 25 项目 |
| **Java 语义引擎** | **JDK Compiler Tree API / `nb-javac` 兼容接口** | 真实编译器级类型推导、注解与泛型解析；接口与 `nb-javac` 兼容 |
| **LSP / RPC 框架** | **`org.eclipse.lsp4j` + `org.eclipse.lsp4j.jsonrpc`** | 三端统一 JSON-RPC 2.0，共用 `--stdio` / `--socket` 传输层 |
| **反编译与源码解析** | **`sources.jar` / `src.zip` 优先 + `Vineflower`** | 第三方 JAR 缺失源码时由 Vineflower 实时反编译，通过 `kb-jar://` 展示 |
| **Gradle 分析器** | **Tooling API + BuildAction + AGP V2** | 提取真实 SourceSet、Configuration、classesDirs、Android Variant 与依赖图 |
| **Maven 分析器** | **`Maven Resolver (Aether)` + `maven-model-builder`** | 纯库级解析 `pom.xml`、父子模块、BOM 与 `~/.m2` 本地仓库 |
| **VS Code 前端** | **TypeScript + `vscode-languageclient`** | 极薄胶水层，通过配置路径查找本地独立分发的后端可执行程序 |
| **仓库组织** | **Monorepo（`server/` + `extensions/`）** | 后端 Gradle Wrapper (Kotlin DSL)；前端 npm/pnpm workspaces |

---

## 3. Monorepo 目录结构

```text
kb-java-vscode/
├── docs/
│   ├── architecture.md          # 本架构与契约文档
│   ├── feature-tree.md          # 全模块树形功能清单
│   ├── module-capabilities.md   # 各模块详细功能规格
│   ├── lsp-capability-spec.md   # LSP 45 项能力规格与 20 项交互契约
│   ├── e2e-test-matrix.md       # 全场景 E2E 测试目标树与夹具说明
│   └── quality-target-matrix.md # 全栈质量标靶与发版门禁总纲
├── server/                      # Gradle 多模块（Kotlin DSL + Gradle Wrapper，共 8 个模块）
│   ├── kb-workspace-api/        # 共享数据契约、JSON-RPC 传输基类、内部 SPI 接口
│   ├── kb-jvm-server/           # 单 JVM 统一语言后端（聚合 Java & Kotlin 模块）
│   ├── kb-semantic-core/        # Java 语义引擎（Javac/AST + Vineflower + DAP）
│   ├── kb-kotlin-core/          # Kotlin / KTS 语义引擎（惰性初始化 + Stub 互通）
│   ├── kb-kotlin-k2/            # Kotlin 2.5 K2 Analysis API Standalone 封装层
│   ├── kb-plugin-gradle/        # kb-gradle-server（Gradle Tooling API + JSON-RPC）
│   ├── kb-plugin-maven/         # kb-maven-server（Maven Resolver + JSON-RPC）
│   └── kb-maven-worker/         # Maven 隔离解析工作进程
└── extensions/                  # 前端 workspace（最终分发 3 个 VS Code 扩展）
    ├── packages/workspace-protocol/ # 共享 TS 协议，仅类型、无运行时代码
    ├── kb-java/                 # Java/Kotlin 统一 LSP 插件 + 内置工作区总线 + 虚拟文档 + DAP
    ├── kb-gradle/               # Gradle 面板、Task 执行器与 Groovy DSL 支持
    └── kb-maven/                # Maven 面板与构建客户端
```

---

## 4. 核心数据契约（`kb-workspace-api`）

### 4.1 `WorkspaceContext` 模型
构建分析器（`kb-gradle-server` / `kb-maven-server`）向前端及 `kb-jvm-server` 传递的唯一标准上下文结构：

```json
{
  "workspaceId": "string (通常为 projectRoot 的规范化绝对路径)",
  "projectRoot": "string (项目根目录绝对路径)",
  "buildTool": "gradle | maven",
  "revision": "number (由内置工作区总线发布时分配)",
  "targetJavaVersion": "string (例如 '17', '21', '25'，可空)",
  "fromCache": "boolean",
  "stale": "boolean (同步失败回退 LKG 快照时为 true)",
  "syncError": "string (可空)",
  "lastSyncedAtEpochMs": "number (可空)",
  "availableProfiles": ["string (Maven 可用 Profile)"],
  "activeProfiles": ["string (Maven 激活 Profile)"],
  "scriptClasspath": ["string (Gradle 脚本类路径 JAR)"],
  "kotlinDslScripts": { "<scriptAbsPath>": { "classPath": ["string"], "implicitImports": ["string"] } },
  "modules": [
    {
      "name": "string (模块名)",
      "rootDir": "string (模块根目录绝对路径)",
      "groupId": "string (可空)",
      "version": "string (可空)",
      "packaging": "string (可空)",
      "sourceRoots": ["string (main 源码目录绝对路径)"],
      "testSourceRoots": ["string (test 源码目录绝对路径)"],
      "generatedSourceRoots": ["string (APT/KSP 等生成源码目录绝对路径)"],
      "testGeneratedSourceRoots": ["string (test 生成源码目录绝对路径)"],
      "resourceRoots": ["string (资源目录绝对路径)"],
      "classpath": ["string (依赖 JAR 或 class 目录绝对路径)"],
      "runtimeClasspath": ["string"],
      "testClasspath": ["string"],
      "testRuntimeClasspath": ["string"],
      "annotationProcessorPath": ["string"],
      "sourceJars": ["string (对应的 -sources.jar 绝对路径)"],
      "classesDirs": ["string (多输出目录，例如 Java/Kotlin/AGP)"],
      "testClassesDirs": ["string (test 输出目录)"],
      "resourcesDir": "string (处理后的资源输出目录，可空)",
      "languages": ["java | kotlin"],
      "targetJavaVersion": "string (模块级目标 Java 版本，可空)",
      "sourceJavaVersion": "string (模块级源 Java 版本，可空)",
      "enablePreview": "boolean (是否启用预览特性)",
      "kotlinLanguageVersion": "string (模块级 Kotlin 语言版本，可空)",
      "kotlinJvmTarget": "string (模块级 Kotlin JVM 目标版本，可空)",
      "groovyDsl": "{ configurations, extensions, extraProperties } (Gradle Groovy 元数据，可空)",
      "diagnostics": [
        {
          "code": "UNRESOLVED_OUTPUT_DIR | UNRESOLVED_DEPENDENCY | ...",
          "severity": "warning",
          "message": "string"
        }
      ],
      "dependencies": [
        {
          "groupId": "string",
          "artifactId": "string",
          "version": "string",
          "scope": "string",
          "configurationName": "string (Gradle configuration，可空)",
          "type": "string",
          "classifier": "string (可空)",
          "optional": "boolean",
          "direct": "boolean",
          "depth": "number",
          "exclusions": ["groupId:artifactId"],
          "jarPath": "string (可空)",
          "sourceJarPath": "string (可空)"
        }
      ],
      "outputDir": "string (编译输出目录绝对路径，可空)",
      "plugins": [
        {
          "groupId": "string",
          "artifactId": "string",
          "version": "string (可空)",
          "lifecycleBinding": "boolean (是否来自 packaging 默认绑定)",
          "executions": [
            {
              "id": "string",
              "phase": "string (可空)",
              "goals": ["string"],
              "inherited": "boolean"
            }
          ]
        }
      ]
    }
  ],
  "repositories": [
    {
      "id": "string",
      "url": "string",
      "layout": "default",
      "type": "local | central | remote | plugin",
      "releasesEnabled": "boolean",
      "snapshotsEnabled": "boolean"
    }
  ]
}
```

**项目内（工作区）依赖的识别契约**：语言服务器据此把一个文件解析为「所属模块 + 其依赖模块的源码根」，
而不是把整个工作区的源码混在一起。

- Gradle 导入器：`groupId = "project"`，`artifactId = 模块名`，`type = "project"`。
- Maven 导入器：保留 reactor 模块的真实 `groupId:artifactId`（模块名即 `artifactId`）；reactor 兄弟模块不写入
  `classpath`，只能从其源码根解析。

消费方（如 `kb-jvm-server` 中 `kb-semantic-core` 的 `WorkspaceIndex`）必须同时识别这两种形式，否则 Maven 多模块项目的跨模块跳转与
诊断会失效。

### 4.2 后端命令行与传输契约
所有三个后端可执行文件（`kb-jvm-server`、`kb-gradle-server`、`kb-maven-server`）统一支持以下启动参数：
- `--stdio`（默认）：通过标准输入输出（`System.in` / `System.out`）进行 JSON-RPC 2.0 通信；**所有日志必须输出到 `System.err`**，严禁污染 `System.out`。
- `--socket <port>`：监听指定本地 TCP 端口（`127.0.0.1:<port>`）接受 JSON-RPC 2.0 连接，用于开发调试或外部编辑器接入。

---

## 5. 跨端通信协议契约

### 5.1 VS Code 工作区总线（内置于 `kb-java`）
共享协议由 `@kb-lang/workspace-protocol` 唯一声明。`kb-java` 在 Extension Host 内直接维护粘性状态缓存并导出总线 API，不再需要单独安装 `kb-workspace` 扩展：

```ts
export interface KbWorkspaceBusApi {
  readonly apiVersion: number;
  publishWorkspace(context: WorkspaceContext): void;
  clearWorkspace(rootPath: string, source: BuildSource): void;
  getWorkspace(rootPath: string, source?: BuildSource): WorkspaceContext | undefined;
  getAllWorkspaces(sources?: BuildSource[]): WorkspaceContext[];
  subscribeWorkspace(
    listener: (context: WorkspaceContext) => void,
    options?: { sources?: BuildSource[]; replay?: boolean }
  ): vscode.Disposable;
}
```

- `kb-gradle` 发布 `buildTool: 'gradle'` 至 `kb-java` 导出的总线 API。
- `kb-maven` 发布 `buildTool: 'maven'` 至 `kb-java` 导出的总线 API。
- `kb-java` 接收 `['gradle', 'maven']` 快照并转发给内置的 `kb-jvm-server`；仅当打开 `.kt`/`.kts` 或存在混合模块时在后端内部惰性初始化 Kotlin 引擎。
- `subscribeWorkspace(..., { replay: true })` 保证后激活模块立即收到最新快照。

### 5.2 构建分析器 RPC 协议（`kb-gradle-server` / `kb-maven-server`）
> **协议定位说明**：当前构建分析器使用以下轻量私有 JSON-RPC 契约（非标准 Build Server Protocol）；演进至标准 BSP（`build/initialize`、`workspace/buildTargets`、`buildTarget/compile`、`buildTarget/test` 等）已列入规划，见 [module-capabilities.md §5.4](module-capabilities.md#54-标准-bsp-协议与-gradle--maven-工具链进阶)。

基于 JSON-RPC 2.0：
- **Request `kb/importProject`**
  - 参数：`{ "rootDir": "/abs/path/to/project" }`
  - 返回：`WorkspaceContext`
- **Request `kb/health`**
  - 参数：`{}`
  - 返回：`{ "status": "ok", "server": "kb-gradle-server | kb-maven-server", "version": "0.3.0" }`

### 5.3 统一 Java/Kotlin 语言服务器协议（`kb-jvm-server`）
在标准 LSP 3.17（`initialize`、`textDocument/didOpen`、`didChange`、`didSave`、`didClose`、`textDocument/definition`、`textDocument/publishDiagnostics` 等）基础上，扩展以下自定义消息：

1. **Notification `kb/updateWorkspace`**
   - 方向：`kb-java` -> `kb-jvm-server`
   - 参数：`WorkspaceContext`
   - 语义：热更新指定 `workspaceId` 的源码根目录、Classpath 与 Sources JAR 索引，并触发已打开文档的重新诊断。
2. **Notification `kb/removeWorkspace`**
   - 方向：`kb-java` -> `kb-jvm-server`
   - 参数：`{ "workspaceId": "string" }`
3. **Request `kb/resolveJarEntry`**
   - 方向：`kb-java` -> `kb-jvm-server`（由 `kb-jar://` / `kb-class://` / `kb-kt-jar://` `TextDocumentContentProvider` 触发）
   - 参数：`{ "uri": "kb-jar://... | kb-kt-jar://..." }`
   - 返回：`{ "content": "string", "decompiled": boolean, "sourceOrigin": "sources-jar | src-zip | vineflower | kotlin-metadata" }`
4. **Request `kb/startDebugSession`**
   - 方向：`kb-java` -> `kb-jvm-server`
   - 返回：`number`（每次调试会话独占的 `127.0.0.1` 临时端口）
   - 后续：VS Code 通过 `DebugAdapterServer` 连接该端口，使用标准 DAP 完成 `launch`、`setBreakpoints`、`configurationDone` 与 `stopped` 事件；调试器类型同时支持 `java` 与 `kb-java`
5. **Notification `kb/recheckWorkspace`**
   - 语义：触发工作区已打开文档的全量重新诊断。
6. **Notification `kb/syncStatus`**
   - 参数：`{ "syncing": boolean }`
   - 语义：构建同步期间抑制过渡态假报错，结束后恢复诊断。
7. **Request `kb/compileWorkspace`**
   - 语义：执行进程内增量编译（主要用于 Maven / 热重载前置编译）。
8. **Request `kb/resolveTypeLocation`**
   - 参数：目标 FQN、源文件名及可选运行时 JAR 文件名提示。
   - 语义：解析控制台堆栈与日志类名的源码或反编译定位 URI。
9. **Request `kb/listJdkEntries`**
   - 语义：读取 JDK `jrt:/` 模块与类条目，供 `External Libraries` 视图浏览。

---

## 6. 虚拟文档 URI 契约（`kb-jar://`）

用于承载第三方 JAR 包源码、JDK 系统类源码及反编译结果的只读文档 URI：

1. **第三方 JAR 内类文件或源码**：
   - `kb-jar:///abs/path/to/example-1.0.0.jar!/com/example/Foo.java`（或其 `.class` 对应源码）
   - 若定位到具体类，Query 参数可携带行号提示或直接由 LSP `Location.range` 定位到精确的 `line` / `character`。
2. **JDK 系统类（Java 9+ 模块化 JRT）**：
   - `kb-jar://jrt/java.base/java/lang/String.class`
3. **解析优先级**：
   1. 检查关联的 `-sources.jar` 中是否存在对应 `.java` 文件；
   2. 检查当前 JDK 的 `lib/src.zip` 中是否存在对应 `.java` 文件；
   3. 若均不存在，使用 **Vineflower** 对 `.class` 字节码进行反编译，并定位目标类/方法/字段声明所在的精确行列号返回给 LSP `Location`。

---

## 7. MVP 验收标准
1. `server/` 全部 8 个模块均可通过 `./gradlew build test installDist` 构建并通过全部单元测试与集成测试。
2. `kb-gradle-server` 能解析真实 Gradle Java 项目（含第三方依赖），返回完整 `WorkspaceContext`。
3. `kb-maven-server` 能解析真实 Maven Java 项目（含第三方依赖），返回完整 `WorkspaceContext`。
4. `kb-jvm-server` 接收 `kb/updateWorkspace` 后，对工作区内的 Java 文件执行 `textDocument/definition`（F12）：
   - 支持项目内跨文件类/方法/字段跳转；
   - 支持跨第三方 JAR 类/方法跳转，并通过 `kb/resolveJarEntry` 返回源码或 Vineflower 反编译源码；
   - 支持 JDK 标准库类（如 `java.lang.String`）跳转。
5. `extensions/` 下三个 VS Code 扩展（`kb-java`、`kb-gradle`、`kb-maven`）均可无报错通过 TypeScript 编译与打包检查。
