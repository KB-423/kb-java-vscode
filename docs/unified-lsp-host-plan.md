# KB JVM Platform（`kb-jvm-server`）与 Kotlin K2 语义引擎升级方案

> 状态：架构方案已更新 — **已取消“Java/Kotlin LSP 分开下载 + 外部 JAR 动态加载”模式**，收敛为「后端多模块 + 单 JVM 统一发行 + 前端 3 个 VS Code 扩展」  
> 适用范围：`kb-workspace-api`、`kb-jvm-server`（统一 Java & Kotlin JVM 服务端）、`kb-semantic-core`、`kb-kotlin-core` 及 3 个 VS Code 扩展（`kb-java` [Java/Kotlin 统一 LSP] / `kb-gradle` / `kb-maven`）  
> 关联文档：[architecture.md](architecture.md) · [module-capabilities.md](module-capabilities.md) · [lsp-capability-spec.md](lsp-capability-spec.md) · [gradle-tooling-model-plan.md](gradle-tooling-model-plan.md) · [gradle-resilience-and-groovy-dsl-plan.md](gradle-resilience-and-groovy-dsl-plan.md)

---

## 1. 背景与现状根因

当前 `kb-lang-platform` 已形成“构建分析器（`kb-gradle-server` / `kb-maven-server`）与语言服务端分离”的基础架构，但随着 Kotlin 语义与混合 Java/Kotlin 项目的深入使用（例如 `import xxx.min` / `max` 无法识别、补全与高亮缺失），现有实现暴露出三类结构性瓶颈：

### 1.1 `kb-kotlin-core` 当前方案过于单薄
1. **底层分析前端受限**：`KotlinCompilerEngine.analyzeFresh` 使用 FE1.0（K1）的 `TopDownAnalyzerFacadeForJVM` + `NoScopeRecordCliBindingTrace`，每次编辑全量重建环境、丢失词法作用域（`LEXICAL_SCOPE`），且把所有依赖模块源码扁平塞入单一 `kb-kotlin-module`，没有模块边界、没有 Java 源码根、也没有增量失效。
2. **符号解析过于单一**：各功能各自直接读取 `BindingContext.REFERENCE_TARGET`，遗漏 `AMBIGUOUS_REFERENCE_TARGET`（`import` 重载函数如 `kotlin.math.min`/`max`、`java.lang.Math.min`/`max`）、`RESOLVED_CALL`、运算符/委托/解构、`typealias`、`import as` 与 `PackageViewDescriptor`。
3. **全局索引仍按 Java 假设设计**：`KotlinGlobalIndex` 仅按文件名扫 `.kt`、按类名扫 `.class`，无法识别一文件多类、顶层 `fun`/`val`/`typealias`、扩展函数、`*Kt` FileFacade 与 `@kotlin.Metadata`，且未按模块/Scope 分片隔离。
4. **补全与代码操作依赖字符串启发式**：`import ` 行补全直接丢弃限定前缀；无 Dummy Identifier 容错解析；不支持扩展函数自动导入补全；`Organize Imports` 仅靠 PSI 名字比对，容易误删操作符与扩展函数导入。
5. **诊断与 JAR 导航体验不足**：诊断直接输出 `diag.getFactory().getName()` 枚举名；`KotlinJarSourceResolver` 仅查找 `.java` 源码并以裸名字正则匹配，重载函数易跳错位置。

### 1.2 双独立语言进程在混合项目中的结构性矛盾
* **资源重复**：同时运行 `kb-java-server` 与 `kb-kotlin-server` 会产生双份 JVM 堆与 Metaspace、双份 `jrt:/` JDK 索引、双份第三方 JAR 索引与双份 Vineflower 反编译缓存。
* **Java 调未编译 Kotlin 难以实时互通**：`javac` 无法直接解析 `.kt` 源码；多进程模式下，改完 `.kt` 切回 `.java` 必须等待外部构建工具重新编译出 `.class` 才能消除红线与获得补全。
* **扩展分包不对称**：目前 Kotlin 客户端嵌套在 `kb-gradle` 中，导致 Maven Kotlin 项目无法获得完整支持，也不利于 `kb-java` 与 `kb-kotlin` 独立分发。

---

## 2. 核心架构决策

本方案确立四条核心架构原则：

1. **后端分模块开发、单 JVM 一体化发行（`kb-jvm-server`）**：
   * `kb-semantic-core`（Java）与 `kb-kotlin-core`（Kotlin）保持独立的 Gradle 模块边界与内部 SPI，但随 `kb-jvm-server` 静态集成打包为单一 JVM 语言服务端发行包。
   * **取消跨扩展独立下载与动态外挂 JAR 加载（不再需要 `kb/registerLanguagePlugin` 跨扩展注册）**，大幅降低分发与排查复杂度；进程内仍共享工作区上下文、未保存文档缓冲、JDK/JAR 符号索引与反编译缓存，并打通内存级混合语言互通。
2. **构建工具进程保持彻底独立**：
   * `kb-gradle-server` 与 `kb-maven-server` 继续作为独立外部进程运行，严禁将 Gradle Tooling API 或 Maven Resolver 引入 `kb-jvm-server`，守住无构建类加载污染的架构红线。
3. **前端收敛为 3 个 VS Code 扩展 + 内部惰性初始化**：
   * VS Code 侧最终只分发 **3 个扩展**：**`kb-java`（Java/Kotlin 统一 LSP 插件，内置工作区总线、Kotlin/KTS 语法与虚拟文档、Java DAP）**、**`kb-gradle`**、**`kb-maven`**；取消独立的 `kb-workspace` 与 `kb-kotlin` 分包。
   * **纯 Java 或“大 Java 混少量 Kotlin”的项目，在用户打开第一个 `.kt`/`.kts` 或触发混合模块 Stub 前，`kb-jvm-server` 内部不初始化 Kotlin 引擎**，保证纯 Java 场景零 Kotlin 内存与 CPU 开销。
4. **Kotlin 内核升级至 K2 Analysis API Standalone**：
   * 在 `kb-kotlin-core` 内部建立 `KotlinAnalysisFacade` 抽象，将底层分析引擎由 FE1.0 升级至 **Kotlin K2 Analysis API（FIR Standalone）**，彻底补齐模块图、混合 Java PSI、词法/扩展作用域与多目标解析能力。

---

## 3. 目标拓扑结构

### 3.1 总体运行拓扑

```text
VS Code Extension Host（共 3 个扩展）
┌───────────────────────────┐   publishWorkspace()   ┌──────────────────────────────────────────┐
│ kb-gradle / kb-maven      │ ─────────────────────► │ kb-java（Java / Kotlin 统一 LSP 插件）     │
│ (独立构建进程 + 侧边栏)    │                        │  ├─ 维护唯一 kb-jvm-server 与 LanguageClient│
└───────────────────────────┘                        │  ├─ 内置 WorkspaceContext 粘性缓存        │
                                                     │  ├─ 虚拟文档 kb-jar / kb-class / kb-kt-jar│
                                                     │  └─ Kotlin/KTS 语法 + Java DAP 调试      │
                                                     └────────────────────┬─────────────────────┘
                                                                          │ stdio / socket
                                                                          ▼
┌───────────────────────────────────────────────────────────────────────────────────────────────┐
│ kb-jvm-server（单 JVM 统一语言后端）                                                            │
│  ├─ UnifiedLspRouter（按文档语言/URI 路由 + 跨语言聚合）                                       │
│  ├─ HostServices（SharedDocumentStore / SharedWorkspaceRegistry /                             │
│  │                SharedJarIndex / SharedDecompiler / CrossLanguageBridge）                   │
│  └─ 模块化语言引擎编排（静态打包，内部按需惰性初始化）                                           │
│       ├─ kb-semantic-core (javac)                                                             │
│       └─ kb-kotlin-core   (K2 FIR, lazy init)                                                 │
└───────────────────────────────────────────────────────────────────────────────────────────────┘
```

### 3.2 后端 Monorepo 模块布局（`server/`）

| 模块 | 角色 | 职责边界 |
| :--- | :--- | :--- |
| `kb-workspace-api` | 共享契约与内部 SPI | `WorkspaceContext` 数据模型、JSON-RPC 基础协议、`LanguagePlugin` 内部 SPI、`HostServices` 与 `CrossLanguageBridge` 接口 |
| `kb-jvm-server` | 单 JVM 统一语言后端 | `--stdio`/`--socket` 启动入口、LSP4J 统一路由器、内置编排 Java/Kotlin 模块及 Kotlin 惰性初始化、共享基础设施实现 |
| `kb-semantic-core` | Java 语言模块 | 实现 Java `LanguagePlugin`（`javac` 语义引擎、Java 补全/重构/格式化与 DAP 调试服务） |
| `kb-kotlin-core` | Kotlin 语言模块 | 实现 Kotlin `LanguagePlugin` + `CrossLanguageStubProvider`（K2 Analysis API、Gradle KTS 模板支持、Kotlin 补全/高亮/重构） |
| `kb-plugin-gradle` | Gradle 构建进程 | 保持独立进程，向前端发布 `WorkspaceContext`（含 `kotlinDslScripts`） |
| `kb-plugin-maven` + `kb-maven-worker` | Maven 构建进程 | 保持独立进程与隔离工作进程，向前端发布 `WorkspaceContext`（含 reactor 模块与多 Scope Classpath） |

### 3.3 VS Code 三扩展打包布局（`extensions/`）

| 扩展 | 打包内容 | 激活时机 |
| :--- | :--- | :--- |
| `kb-java` | 统一 `kb-jvm-server` 发行包（内置 `kb-semantic-core` + `kb-kotlin-core`）+ 内置粘性工作区总线 + Java/Kotlin/KTS 语法 + `kb-jar://`/`kb-class://`/`kb-kt-jar://` 虚拟文档 + Java DAP | `onLanguage:java`、`onLanguage:kotlin`、调试或被 `kb-gradle`/`kb-maven` 推送工作区时按需激活 |
| `kb-gradle` | `kb-gradle-server` + Gradle 侧边栏 + Task 执行器 + Groovy DSL 支持（不再内置独立 Kotlin 客户端） | 含 `build.gradle(.kts)` / `settings.gradle(.kts)` |
| `kb-maven` | `kb-maven-server` + `kb-maven-worker` + Maven 侧边栏 + Maven 构建客户端 | 含 `pom.xml` |

---

## 4. 单 JVM 宿主与插件隔离机制

### 4.1 `kb-workspace-api` 核心 SPI 设计

所有跨插件协作严格通过 `kb-workspace-api` 暴露的纯 Java 接口进行，禁止插件之间直接引用内部类。

```java
// 1. 语言插件入口（由 ServiceLoader 或显式主类加载）
public interface LanguagePlugin extends AutoCloseable {
    String id();                          // "java" | "kotlin"
    Set<String> supportedLanguageIds();   // ["java"] | ["kotlin"]
    Set<String> supportedExtensions();    // [".java"] | [".kt", ".kts"]
    void initialize(HostServices host);
    void onWorkspaceUpdated(WorkspaceContext context);
    void onWorkspaceRemoved(String workspaceId);
    void onSyncStatusChanged(boolean syncing);
    void onDocumentChanged(URI uri, DocumentChangeEvent event);
    LanguageFeatureHandler features();    // definition / hover / completion / diagnostics / ...
    void trimMemory();                    // 空闲或内存压力时释放缓存
}

// 2. 宿主共享基础设施
public interface HostServices {
    SharedDocumentStore documents();       // 唯一内存文档真源（含未保存 .java / .kt）
    SharedWorkspaceRegistry workspaces();  // 统一模块图、正向/反向依赖、Scope 判定
    SharedJarIndex jarIndex();             // 按 Root/JAR 分片的统一符号索引（含 @Metadata）
    SharedDecompiler decompiler();         // sources.jar / src.zip / Vineflower 共享缓存
    CrossLanguageBridge bridge();          // 跨语言 Stub 与引用/实现聚合
    ExecutorService pluginExecutor(String pluginId); // 每插件独立线程池
}

// 3. 混合项目跨语言桥接
public interface CrossLanguageBridge {
    List<VirtualJavaStub> getKotlinJavaStubs(String workspaceId, String moduleName);
    List<Location> findCrossLanguageReferences(SymbolKey key, boolean includeDeclaration);
    List<Location> findCrossLanguageImplementations(SymbolKey key);
    void notifyStubsInvalidated(String workspaceId, String moduleName, Set<String> affectedFqns);
}
```

### 4.2 模块依赖治理与进程内惰性初始化（已取消跨扩展动态 JAR 加载）

> **架构变更记录**：早期设计的“独立下载 Java/Kotlin 扩展 + 通过 `kb/registerLanguagePlugin` 传递外部目录并用 `PluginClassLoader` 动态加载”方案已取消，改为 `kb-jvm-server` 静态聚合发行 + 内部惰性初始化。

1. **后端模块化与依赖隔离**：
   * 编译期通过 Gradle 子模块（`kb-semantic-core` / `kb-kotlin-core`）保持严格代码边界，跨模块协作仅通过 `kb-workspace-api` 接口进行。
   * 若后续引入 Kotlin K2 Analysis API 时出现传递依赖冲突，仅在 `kb-jvm-server` 内部做必要的打包隔离/Shadow，对外仍保持单一 `kb-jvm-server` 发行包，无需前端感知或动态注册目录。
2. **惰性初始化触发条件**：
   * `kb-jvm-server` 启动时仅初始化 Java 引擎；
   * 当收到首个 `.kt`/`.kts` 的 `didOpen` 请求，或 Java 模块在混合工程中首次向 `CrossLanguageBridge` 请求 Kotlin Java Stub 时，宿主同步初始化 `kb-kotlin-core` 并回放当前 `SharedWorkspaceRegistry` 中的全部 `WorkspaceContext`。
3. **故障与内存隔离**：
   * 每个语言模块独享固定大小 worker 线程池，支持 `$/cancelRequest` 取消；
   * 单个语言模块抛出未捕获异常时仅降级该次请求并记录 `System.err` 日志，不影响另一语言模块；
   * 当某语言所有打开文档关闭超过空闲阈值（例如 5 分钟）时，宿主调用 `plugin.trimMemory()` 收缩分析会话缓存。

---

## 5. Kotlin 语义引擎全面升级（K2 Analysis API Standalone）

在 `kb-kotlin-core` 中引入 `KotlinAnalysisFacade` 隔离层，将引擎从 FE1.0 升级为 **K2 Analysis API Standalone**，围绕六大子系统重构：

### 5.1 模块图与混合语言工作区模型（`KaModule` 映射）
* 将 `SharedWorkspaceRegistry` 中的每个 `ModuleInfo` 映射为精确的 K2 模块图：
  * `KaSourceModule`（main）：包含 `sourceRoots`（**同时纳入 Kotlin 与 Java 源码根**）+ `generatedSourceRoots`（KSP/KAPT/APT），依赖本模块 `classpath`（`KaLibraryModule`）及直接/传递依赖模块的 main `KaSourceModule`。
  * `KaSourceModule`（test）：包含 `testSourceRoots` + `testGeneratedSourceRoots`，依赖本模块 main `KaSourceModule` 与 `testClasspath`。
  * `KaScriptModule`（`.gradle.kts`）：绑定 Gradle `KotlinDslScriptsModel` 提供的真实 script classpath 与 `implicitImports`，逐步移除 `KotlinCompilerEngine` 中硬编码的 `GRADLE_DSL_FQNS` 兜底表。
* 严格保障 A2/A3 隔离：`main` 不可见 `test` 源码与依赖，无关兄弟模块完全不可见。

### 5.2 统一符号解析层（`KotlinSymbolResolver`）
禁止各 LSP 能力直接操作底层 AST/FIR，统一收口为四个原语：
* **`resolveReferencesAt(file, offset)` → `List<ResolvedSymbol>`**：基于 K2 `KtReference.resolveToSymbols()` 天然返回多目标集合，一次性覆盖：
  * 重载函数导入（`import kotlin.math.min`/`max`、`import java.lang.Math.min`）；
  * 精准调用重载（`resolveToCall()`）；
  * 运算符、中缀调用、属性委托（`by`）、解构声明（`componentN`）；
  * `typealias`、`import as` 别名与包路径片段（`KaPackageSymbol`）。
* **`resolveDeclarationAt(file, offset)`**：覆盖类/对象/伴生对象、主构造器属性、局部 `val`/`var`、解构变量与类型参数。
* **`collectScopeContext(file, offset)`**：基于 K2 `scopeContext(position)` 统一产出词法局部变量、隐式接收者（含 DSL Lambda Receiver）、已导入顶层/静态符号与默认导入包。
* **`matchSymbolEquivalence(a, b)`**：统一处理覆写/实现、多态查找、Java getter/setter 合成属性与主构造器属性。

### 5.3 理解 `@kotlin.Metadata` 的全符号全局索引（`SharedJarIndex`）
将 Java 的 `GlobalClassIndex` 与 Kotlin 的 `KotlinGlobalIndex` 合并升级为宿主级 `SharedJarIndex`，按 `Path`（每个 SourceRoot / JAR 文件）分片缓存并持久化到磁盘（`~/.cache/kb-lang/jar-index/`，以 `path + size + mtime + schemaVersion` 校验）：
* **符号种类**：
  * 类型：`CLASS` / `INTERFACE` / `ENUM` / `OBJECT` / `ANNOTATION` / `TYPEALIAS`
  * 顶层符号：`TOP_LEVEL_FUNCTION` / `TOP_LEVEL_PROPERTY`
  * 扩展符号：`EXTENSION_FUNCTION` / `EXTENSION_PROPERTY`（记录 `receiverTypeFqn`，支持按接收者类型反查未导入扩展函数）
  * 静态与伴生成员：`STATIC_MEMBER`（Java `public static` 方法/字段、Kotlin `object` / `companion object` 成员）
* **索引提取方式**：
  * **源码**：轻量语法解析（不触发类型检查）提取真实 `package` 与全量顶层/嵌套声明；对 `SharedDocumentStore` 中的未保存文件维护内存增量覆盖层。
  * **JAR**：读取 `.class` 常量池与 `@kotlin.Metadata`（`kotlin-metadata-jvm`），从 `FileFacade` / `MultiFileClassFacade` 还原真实包级顶层函数与扩展函数（如 `kotlin.math.min`/`max`、`kotlin.collections.map`，不再暴露内部 `MathKt` 伪类名）。
* **隔离查询**：查询时仅聚合当前文件所属模块的可见分片集合，确保无关模块与越界 Scope 零泄漏。

### 5.4 基于 Dummy Identifier 与作用域的补全引擎（`KotlinCompletionEngine`）
彻底替换当前基于字符串截取的补全逻辑：
* **Dummy Identifier 容错解析**：在光标位置注入占位标识符构造临时补全 PSI，使 `user.`、`import kotlin.math.`、`list.map { it.` 等残缺表达式稳定成树并推导接收者类型。
* **五类上下文精准补全**：
  1. **`IMPORT` 上下文**：按 `import ` 后已输入限定路径解析包/类作用域，补全子包、类、顶层函数（`min`/`max` 按名去重）、静态成员、枚举项与 `object` 成员。
  2. **限定成员上下文（`.` / `?.` / `::`）**：合并成员作用域 + 作用域内可见扩展 + `SharedJarIndex` 中按接收者类型（含父类型）匹配的未导入扩展函数（选中自动生成 `import`）+ Postfix 模板；`::` 补全函数/属性/构造器引用。
  3. **表达式/语句上下文**：词法变量 → 隐式接收者成员 → 同包与已导入顶层符号 → `SharedJarIndex` 全局类与顶层函数（自动导入 + 同名冲突降级 FQN）→ Kotlin 关键字。
  4. **类型位与注解位**：`:` / `< >` / `is` / `as` 类型位；`@` 注解位。
  5. **覆写位**：类体中输入父类可覆写方法名自动生成 `override fun ...` snippet（对齐 Java C10）。

### 5.5 诊断、语义高亮与代码操作
* **可读诊断**：使用 K2 诊断消息渲染器输出包含期望/实际类型与符号名的完整报错，并附带 `DiagnosticTag.Unnecessary`（未使用 import/变量）与 `DiagnosticTag.Deprecated`。
* **完整语义高亮（`KotlinSemanticTokensCollector`）**：独立成类，按统一符号解析层区分 `Namespace`、`Class`、`Interface`、`Enum`、`EnumMember`、`TypeParameter`、`Function`、`Method`、`Property`、`Variable`、`Parameter`、`Decorator` 及 `Declaration`/`Readonly`/`Static`/`Deprecated`/`DefaultLibrary` 修饰符，正确高亮 `import` 路径中的包段与重载函数。
* **语义级 CodeAction 与 Organize Imports**：
  * QuickFix 基于 `SharedJarIndex` 支持**类、顶层函数、扩展函数、静态成员**的自动导入（遵守模块/Scope 隔离）；
  * Organize Imports 基于真实解析引用（含操作符、中缀、委托、扩展、KDoc）判断导入是否被使用，杜绝误删 `import xxx.min` 与扩展导入。

### 5.6 共享 JAR 源码解析与双路反编译（`SharedDecompiler`）

按字节码是否携带 `@kotlin.Metadata` 自动分流：**Java 字节码走 Vineflower 完整反编译，Kotlin 字节码默认走 `@Metadata` 渲染 Kotlin 声明 Stub、按需提供 Vineflower Java/调试视图**，彻底替代当前双端重复调用 `ConsoleDecompiler` + 临时目录的实现。

1. **轻量字节码识别与 `-sources.jar` 多平台路径映射**：
   * 仅通过常量池与类属性读取（不触发反编译）提取 `@kotlin.Metadata`（含 `k`：`1=Class`、`2=FileFacade`、`4=MultiFileClassFacade`、`5=MultiFileClassPart`）与 `SourceFile` 属性。
   * **Java `.class`**：优先查 `pkg/<TopLevel>.java`，缺失时按 `SourceFile` 回退查 `pkg/<SourceFile>`（兼容同文件多个包级私有顶层类）。
   * **Kotlin `.class`**：按 `SourceFile` 查 `pkg/<SourceFile>`；对 `k=4` 的多文件 Facade（如 `kotlin.math.MathKt`），先读 `d1` 中的 Part 类列表（如 `MathKt__MathJVMKt`），再取对应 Part 的 `SourceFile`（如 `MathJVM.kt`）。
   * **多平台源码 JAR 目录索引**：针对 `kotlin-stdlib-sources.jar` 等带 `jvm/src/`、`common/src/` 前缀的源码包，为每个 `-sources.jar` 构建轻量相对路径映射缓存，避免只按 `pkg/File.kt` 拼接导致查找失败。

2. **无源码时的双路反编译策略与虚拟文档后缀**：

| 场景 | 引擎 | 输出形式 | 虚拟文档后缀与路由 |
| :--- | :--- | :--- | :--- |
| **Java `.class`** | Vineflower（内存 API） | 完整可读 `.java` 源码（含泛型、Lambda、控制流） | `.java` → VS Code 自动以 Java 模式打开，走 `kb-semantic-core` 二次导航 |
| **Kotlin `.class`（默认视图）** | `kotlin-metadata-jvm` / K2 Symbol 渲染器 | IDEA 风格 `.kt` 声明 Stub（`{ /* compiled code */ }`），完整保留可空性、扩展接收者、`suspend`/`inline`、默认参数、`data class`、`typealias`，耗时微秒级 | `.kt` → VS Code 自动以 Kotlin 模式打开，走 `kb-kotlin-core` 二次导航 |
| **Kotlin `.class`（Java/调试视图）** | Vineflower（内存 API，显式触发或 DAP 断点触发） | 完整 `.java` 反编译源码（带字节码行号映射），用于查看实现细节或在无源码 Kotlin JAR 上打断点 | `.decompiled.java`（如 `?view=java`），右键 **"Decompile to Java"** 切换 |

3. **Vineflower 内存化与工程化改造**：
   * **消除临时目录 I/O**：放弃 `ConsoleDecompiler`，改用 Vineflower 内存接口（`Fernflower` + `IBytecodeProvider` + `IResultSaver`）直接内存读写 `byte[]` 与 `String`。
   * **内部类打包输入**：反编译 `Outer.class` 时自动收集同 JAR 同目录下的 `Outer$*.class` 一并喂入，确保内部类、匿名类、Lambda 与 Kotlin 伴生对象反编译完整。
   * **字节码行号映射**：开启 `IFernflowerPreferences.BYTECODE_SOURCE_MAPPING = "1"`，产出“反编译行号 ↔ `LineNumberTable`”映射供 DAP 调试器直接复用，解决反编译文件断点偏移。

4. **语法级重载精准定位与二级共享缓存**：
   * **精准定位**：Java 视图沿用 `javac` `TreeScanner` 按类/方法名与参数类型定位；Kotlin 视图使用轻量 `KtPsiFactory` 解析 `.kt` 源码或 Stub，按声明种类 + 名字 + 参数类型签名匹配声明行（彻底解决 `min(Int, Int)` 与 `min(Double, Double)` 跳错重载的问题）。
   * **二级共享缓存**：内存 LRU + 磁盘缓存（`~/.cache/kb-lang/decompile/`），缓存键为 `(jarPath, size, mtime, entryPath, viewMode, decompilerVersion)`，`kb-jar://` 与 `kb-kt-jar://` 统一复用宿主缓存并支持二次 Hover/Definition。

---

## 6. 混合 Java + Kotlin 实时互通方案

依托单 JVM 宿主的 `HostServices`，混合模块中两个方向的实时互操作全部在进程内闭环，无需等待外部构建：

### 6.1 Kotlin 调用 Java（未保存实时可见）
* `SharedDocumentStore` 保存所有已打开的 `.java` 与 `.kt` 最新内存内容。
* `kb-kotlin-core` 的 K2 `KaSourceModule` 读取文件时优先走 `SharedDocumentStore` 内存视图。
* K2 对 Java 源码采用**按需惰性解析**：大 Java 项目中混入少量 Kotlin 时，只解析被 `.kt` 实际引用到的 Java 类，不触发全量 Java 扫描。

### 6.2 Java 调用 Kotlin（内存级轻量 Java Stub）
当 `kb-java` 分析一个包含 `languages: ["java", "kotlin"]` 的混合模块（或依赖了 Kotlin 模块的 Java 模块）时：

1. **按需触发**：`kb-java` 通过 `CrossLanguageBridge.getKotlinJavaStubs(workspaceId, moduleName)` 请求该模块的 Kotlin 对外 JVM 签名。
2. **轻量内存 Stub 生成（`KotlinJavaStubProvider`）**：
   * 由 `kb-kotlin-core` 基于 K2 FIR 声明直接生成纯内存 `VirtualJavaStub`（只包含包名、类/接口/枚举/`object`/`*Kt` FileFacade、公开/受保护字段、方法签名、泛型、空安全注解、`@JvmStatic`/`@JvmOverloads`/`@JvmName` 映射，方法体统一为 `throw new RuntimeException("Stub");`）。
   * 不走完整字节码编译后端（IR/JVM Codegen），单文件 Stub 生成控制在毫秒级。
3. **注入 `javac`**：`kb-semantic-core` 通过自定义 `ForwardingJavaFileManager` 将 `VirtualJavaStub` 作为内存 `JavaFileObject`（`Kind.SOURCE`）暴露给 `javac`（优先级高于磁盘旧 `.class`，确保未编译改动立即可见）。
4. **精准增量失效**：
   * `.kt` 文件发生 `didChange` 时，仅当其对外可见签名（API 哈希）变化时才重新生成对应文件的 Stub 并调用 `bridge.notifyStubsInvalidated(...)`；
   * 仅修改 Kotlin 方法体内部实现时，Stub 哈希不变，**完全不触发 `kb-java` 缓存失效**。
5. **跳转还原**：在 Java 文件中对 Kotlin Stub 符号执行 Go to Definition 时，`kb-java` 识别目标位于 `VirtualJavaStub` 后，通过 `VirtualJavaStub` 携带的源位置映射直接返回真实 `.kt` 文件的 `file://` URI 与精确 `Range`。

### 6.3 跨语言导航与重构协同
* **Go to Definition / TypeDefinition**：返回真实 `file://` URI，VS Code 自动路由至对应语言编辑器。
* **References / Implementation / Rename / WorkspaceSymbol**：宿主 `UnifiedLspRouter` 在混合工作区下通过 `CrossLanguageBridge` 合并 `kb-semantic-core` 与 `kb-kotlin-core` 两端结果（按 `SymbolKey` 映射 JVM 二进制名 + 方法描述符），实现跨 Java/Kotlin 一键查找引用与重命名。

---

## 7. 共享缓存与内存治理

| 缓存层 | 作用域 | 淘汰与失效策略 |
| :--- | :--- | :--- |
| `SharedDocumentStore` | 宿主内存 | `didOpen`/`didChange`/`didClose` 实时维护；关闭后回退磁盘内容 |
| `SharedWorkspaceRegistry` | 宿主内存 | `kb/updateWorkspace` / `kb/removeWorkspace` 原子替换并广播 |
| `SharedJarIndex` | 宿主内存 + 磁盘缓存 | 按 `Path` 分片；磁盘缓存按 `path + size + mtime + schemaVersion` 校验；单模块改动只刷新脏 SourceRoot 分片 |
| `SharedDecompiler` | 宿主内存 + 磁盘缓存 | LRU 内存缓存 + `~/.cache/kb-lang/decompile/` 磁盘持久化 |
| `VirtualJavaStub` 缓存 | 宿主内存 | 按 `.kt` 文件 API 签名哈希增量更新；无签名变更不失效 |
| 语言分析会话缓存 | 各插件私有内存 | 插件内 LRU 控制；文档全部关闭空闲超时后由宿主触发 `trimMemory()` |

---

## 8. 分阶段实施路线与验收标准

为控制迁移风险，按五个阶段渐进落地，每阶段均可独立编译与回归全量测试：

| 阶段 | 核心目标 | 关键交付物 | 验收标准 |
| :--- | :--- | :--- | :--- |
| **Phase 0：K2 依赖与兼容性 PoC** | 验证 K2 Analysis API Standalone 在 JDK 21 + Gradle 发行包下的可用性 | 1. 确认精确 Maven 坐标与传递依赖体积；<br>2. 验证混合 Java 源码、多目标 `import kotlin.math.min`/`max` 与 `.gradle.kts` 脚本解析最小用例 | PoC 单测跑通 `import kotlin.math.min/max`、混合 Java 源码与 KTS 解析；明确打包体积预算 |
| **Phase 1：统一单 JVM 宿主与 SPI 落地** | 建立 `kb-jvm-server` 与 `kb-workspace-api` 内部 SPI，实现统一路由与 Kotlin 惰性初始化 | 1. `kb-workspace-api` 新增 `LanguagePlugin`、`HostServices`、`CrossLanguageBridge`；<br>2. 新增 `server/kb-jvm-server` 模块与统一 LSP 路由器；<br>3. `kb-semantic-core` 与 `kb-kotlin-core` 作为模块接入宿主 | 单 JVM 宿主跑通既有全部 Java + Kotlin Spec 测试；纯 Java 场景下验证 Kotlin 引擎未初始化 |
| **Phase 2：共享索引与缓存统一** | 合并双端索引与反编译层，引入 `@kotlin.Metadata` 扫描与磁盘分片缓存 | 1. 宿主级 `SharedJarIndex`（含顶层函数、扩展函数、静态成员与模块/Scope 隔离）；<br>2. 宿主级 `SharedDecompiler`（支持 `.kt` 源码优先与重载定位） | `min`/`max`、扩展函数与静态成员全量可索引；双语言冷启动复用同一份索引，内存显著低于双进程基线 |
| **Phase 3：Kotlin 引擎全面切换 K2** | 在 `kb-kotlin-core` 内完成 K2 Analysis API 切换与全功能重写 | 1. `KaModule` 模块图与混合 Java 源码接入；<br>2. 统一符号解析层、Dummy Identifier 补全引擎、`KotlinSemanticTokensCollector`、语义级 `Organize Imports` 与可读诊断 | 补齐 [lsp-capability-spec.md](lsp-capability-spec.md) 中 Kotlin 侧全部对等能力；`import xxx.min/max`、扩展函数自动导入、重载跳转全通 |
| **Phase 4：混合互通与 3 扩展整合发布** | 落地内存 Java Stub 互通，收敛为 3 个 VS Code 扩展统一打包 | 1. `KotlinJavaStubProvider` + `ForwardingJavaFileManager` 内存注入与增量失效；<br>2. 跨语言 `references`/`rename`/`implementation` 聚合；<br>3. 将总线与 Kotlin 前端能力合入 `kb-java`，精简为 `kb-java` / `kb-gradle` / `kb-maven` 三个 VSIX | 大 Java 项目混入 `.kt` 时未打开 `.kt` 零 Kotlin 开销；改 `.kt` 未编译切回 `.java` 实时有补全/无红线/可跳回 `.kt`；3 扩展安装与联动全通 |
