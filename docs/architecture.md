# kb-lang-platform 架构与通信契约

> 版本：v1.0.0（MVP 契约基线）  
> 目标：打造一套「**1 个纯 Java 语义核心 + N 个独立构建工具插件（Gradle / Maven）**」的分布式语言平台。后端遵循 `clangd` 模式独立分发（默认 `--stdio`，调试/复用支持 `--socket <port>`），VS Code 扩展层保持极薄，仅负责进程桥接、虚拟文档视图与扩展间总线通信。

---

## 1. 总体架构与数据流

```text
VS Code 宿主进程（三个极薄 TypeScript 扩展，无额外内部端口）
┌───────────────────┐   Extension API (总线)   ┌───────────────────┐
│  kb-gradle (TS)   │ ───────────────────────► │                   │
└─────────┬─────────┘                          │   kb-java (TS)    │
          │ stdio (调试支持 --socket)           │  • LSP Client     │
┌─────────▼─────────┐                          │  • kb-jar:// 视图 │
│ kb-gradle-server  │                          └─────────┬─────────┘
└───────────────────┘                                    │ stdio (调试支持 --socket)
                                               ┌─────────▼─────────┐
┌───────────────────┐   Extension API (总线)   │  kb-java-server   │
│  kb-maven (TS)    │ ───────────────────────► │ (kb-semantic-core)│
└─────────┬─────────┘                          └───────────────────┘
          │ stdio (调试支持 --socket)
┌─────────▼─────────┐
│  kb-maven-server  │
└───────────────────┘
```

### 核心设计原则
1. **语义与构建彻底解耦**：`kb-java-server` 不包含任何 Gradle/Maven 依赖与解析逻辑，彻底消除多构建工具之间的 ClassLoader 污染与版本冲突。
2. **总线零端口协同**：`kb-gradle` 与 `kb-maven` 各自在本地拉起独立的构建分析进程，解析完成后通过 `kb-java` 暴露的 VS Code Extension API 将 `WorkspaceContext` 推送给 `kb-java`，再由 `kb-java` 通过自定义 LSP 通知同步给 `kb-java-server`。
3. **独立分发（clangd 模式）**：后端通过 Gradle `application` 插件打包为标准发行包（`bin/` 启动脚本 + `lib/*.jar`），避开 Fat JAR 的 `META-INF/services` 与 Multi-Release 冲突。

---

## 2. 技术栈选型基线

| 维度 | 选型 | 说明 |
| :--- | :--- | :--- |
| **后端语言与编译目标** | **纯 Java（Java 21 LTS 字节码）** | 可运行于 JDK 21+（含 JDK 25），通过 `--release` / `classpath` 支持解析用户 Java 8 ~ 25 项目 |
| **Java 语义引擎** | **JDK Compiler Tree API / `nb-javac` 兼容接口** | 真实编译器级类型推导、注解与泛型解析；接口与 `nb-javac` 兼容 |
| **LSP / RPC 框架** | **`org.eclipse.lsp4j` + `org.eclipse.lsp4j.jsonrpc`** | 三端统一 JSON-RPC 2.0，共用 `--stdio` / `--socket` 传输层 |
| **反编译与源码解析** | **`sources.jar` / `src.zip` 优先 + `Vineflower`** | 第三方 JAR 缺失源码时由 Vineflower 实时反编译，通过 `kb-jar://` 展示 |
| **Gradle 分析器** | **`org.gradle:gradle-tooling-api`** | 基于 `IdeaProject` 提取模块源码路径、编译依赖 JAR 与 Sources JAR |
| **Maven 分析器** | **`Maven Resolver (Aether)` + `maven-model-builder`** | 纯库级解析 `pom.xml`、父子模块、BOM 与 `~/.m2` 本地仓库 |
| **VS Code 前端** | **TypeScript + `vscode-languageclient`** | 极薄胶水层，通过配置路径查找本地独立分发的后端可执行程序 |
| **仓库组织** | **Monorepo（`server/` + `extensions/`）** | 后端 Gradle Wrapper (Kotlin DSL)；前端 npm/pnpm workspaces |

---

## 3. Monorepo 目录结构

```text
kb-java-vscode/
├── docs/
│   └── architecture.md          # 本架构与契约文档
├── server/                      # Gradle 多模块（Kotlin DSL + Gradle Wrapper）
│   ├── kb-workspace-api/        # 共享数据契约、JSON-RPC 传输基类、SPI 接口
│   ├── kb-semantic-core/        # kb-java-server（LSP4J + Javac/AST + Vineflower）
│   ├── kb-plugin-gradle/        # kb-gradle-server（Gradle Tooling API + JSON-RPC）
│   └── kb-plugin-maven/         # kb-maven-server（Maven Resolver + JSON-RPC）
└── extensions/                  # 前端工作区（三个独立 VS Code 扩展）
    ├── kb-java/                 # 核心 Java 扩展（LSP Client + Workspace Bus API + kb-jar://）
    ├── kb-gradle/               # Gradle 扩展（对接 kb-gradle-server 并推送上下文）
    └── kb-maven/                # Maven 扩展（对接 kb-maven-server 并推送上下文）
```

---

## 4. 核心数据契约（`kb-workspace-api`）

### 4.1 `WorkspaceContext` 模型
构建分析器（`kb-gradle-server` / `kb-maven-server`）向前端及 `kb-java-server` 传递的唯一标准上下文结构：

```json
{
  "workspaceId": "string (通常为 projectRoot 的规范化绝对路径)",
  "projectRoot": "string (项目根目录绝对路径)",
  "buildTool": "gradle | maven | unmanaged",
  "targetJavaVersion": "string (例如 '17', '21', '25'，可空)",
  "modules": [
    {
      "name": "string (模块名)",
      "rootDir": "string (模块根目录绝对路径)",
      "groupId": "string (可空)",
      "version": "string (可空)",
      "packaging": "string (可空)",
      "sourceRoots": ["string (main 源码目录绝对路径)"],
      "testSourceRoots": ["string (test 源码目录绝对路径)"],
      "resourceRoots": ["string (资源目录绝对路径)"],
      "classpath": ["string (依赖 JAR 或 class 目录绝对路径)"],
      "sourceJars": ["string (对应的 -sources.jar 绝对路径)"],
      "dependencies": [
        {
          "groupId": "string",
          "artifactId": "string",
          "version": "string",
          "scope": "string",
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

### 4.2 后端命令行与传输契约
所有三个后端可执行文件（`kb-java-server`、`kb-gradle-server`、`kb-maven-server`）统一支持以下启动参数：
- `--stdio`（默认）：通过标准输入输出（`System.in` / `System.out`）进行 JSON-RPC 2.0 通信；**所有日志必须输出到 `System.err`**，严禁污染 `System.out`。
- `--socket <port>`：监听指定本地 TCP 端口（`127.0.0.1:<port>`）接受 JSON-RPC 2.0 连接，用于开发调试或外部编辑器接入。

---

## 5. 跨端通信协议契约

### 5.1 VS Code 扩展总线 API（`kb-java` 暴露给 `kb-gradle` / `kb-maven`）
`kb-java` 在 `activate()` 返回以下公共 API 对象（TypeScript 接口）：

```ts
export interface KbJavaExtensionApi {
  readonly apiVersion: number; // 当前为 1
  updateWorkspace(context: WorkspaceContext): void;
  removeWorkspace(workspaceId: string): void;
  onDidChangeWorkspace?: (listener: (workspaceId: string) => void) => void;
}
```

`kb-gradle` 与 `kb-maven` 激活后，通过 `vscode.extensions.getExtension<KbJavaExtensionApi>('kb-lang.kb-java')?.activate()` 获取该总线，并在项目导入或配置文件变更时调用 `updateWorkspace(context)`。

### 5.2 构建分析器 RPC 协议（`kb-gradle-server` / `kb-maven-server`）
基于 JSON-RPC 2.0：
- **Request `kb/importProject`**
  - 参数：`{ "rootDir": "/abs/path/to/project" }`
  - 返回：`WorkspaceContext`
- **Request `kb/health`**
  - 参数：`{}`
  - 返回：`{ "status": "ok", "server": "kb-gradle-server | kb-maven-server", "version": "0.1.0" }`

### 5.3 Java 语言服务器协议（`kb-java-server`）
在标准 LSP 3.17（`initialize`、`textDocument/didOpen`、`didChange`、`didSave`、`didClose`、`textDocument/definition`、`textDocument/publishDiagnostics`）基础上，扩展以下自定义消息：

1. **Notification `kb/updateWorkspace`**
   - 方向：`kb-java` -> `kb-java-server`
   - 参数：`WorkspaceContext`
   - 语义：热更新指定 `workspaceId` 的源码根目录、Classpath 与 Sources JAR 索引，并触发已打开文档的重新诊断。
2. **Notification `kb/removeWorkspace`**
   - 方向：`kb-java` -> `kb-java-server`
   - 参数：`{ "workspaceId": "string" }`
3. **Request `kb/resolveJarEntry`**
   - 方向：`kb-java` -> `kb-java-server`（由 `kb-jar://` `TextDocumentContentProvider` 触发）
   - 参数：`{ "uri": "kb-jar://..." }`
   - 返回：`{ "content": "string", "decompiled": boolean, "sourceOrigin": "sources-jar | src-zip | vineflower" }`
4. **Request `kb/startDebugSession`**
   - 方向：`kb-java` -> `kb-java-server`
   - 返回：`number`（每次调试会话独占的 `127.0.0.1` 临时端口）
   - 后续：VS Code 通过 `DebugAdapterServer` 连接该端口，使用标准 DAP 完成 `launch`、`setBreakpoints`、`configurationDone` 与 `stopped` 事件；调试器类型同时支持 `java` 与 `kb-java`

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
1. `server/` 四个模块均可通过 `./gradlew build test installDist` 构建并通过全部单元测试与集成测试。
2. `kb-gradle-server` 能解析真实 Gradle Java 项目（含第三方依赖），返回完整 `WorkspaceContext`。
3. `kb-maven-server` 能解析真实 Maven Java 项目（含第三方依赖），返回完整 `WorkspaceContext`。
4. `kb-java-server` 接收 `kb/updateWorkspace` 后，对工作区内的 Java 文件执行 `textDocument/definition`（F12）：
   - 支持项目内跨文件类/方法/字段跳转；
   - 支持跨第三方 JAR 类/方法跳转，并通过 `kb/resolveJarEntry` 返回源码或 Vineflower 反编译源码；
   - 支持 JDK 标准库类（如 `java.lang.String`）跳转。
5. `extensions/` 下三个 VS Code 扩展（`kb-java`、`kb-gradle`、`kb-maven`）均可无报错通过 TypeScript 编译与打包检查。
