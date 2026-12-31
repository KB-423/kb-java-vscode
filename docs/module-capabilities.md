# KB JVM Platform — 各模块详细功能规格说明书

本文档按模块拆解 **LSP（Java、Kotlin）** 与 **BSP（Maven、Gradle）** 以及共享平台底座应支持的完整能力清单，细化到协议行为、语言语义、边界容错、缓存失效与 VS Code 交互细节，作为研发实现、Code Review 与端到端验收的权威基线。按代码模块组织的最细粒度树形能力清单见 [docs/feature-tree.md](feature-tree.md)。

> **架构与平台支持边界**：
> * **对标定位**：聚焦通用 JVM 语言（Java + Kotlin/KTS）与构建工具（Maven + Gradle），**完整对标 IntelliJ IDEA Community**；已落地能力见第 0–4 章，规划中演进项见第 5 章。
> * **前端 3 插件架构**：取消“Java/Kotlin LSP 拆分下载 + 外部 JAR 动态加载”方案。后端继续保持清晰的 Gradle 多模块拆分，前端最终只分发 **3 个 VS Code 扩展**：
>   1. **Java / Kotlin 统一 LSP 插件（`kb-java`）**：内置单 JVM 统一服务端 `kb-jvm-server`（静态集成 `kb-semantic-core` 与 `kb-kotlin-core`），同时负责 Java & Kotlin/KTS 语言能力、虚拟文档、DAP 调试，并直接暴露工作区总线 API 供构建插件推送上下文。
>   2. **Maven BSP 插件（`kb-maven`）**：内置 `kb-maven-server` + `kb-maven-worker`，专注 **Java 单模块 / 多模块**（含 Lombok / APT / 多 Scope / Reactor 传递依赖）。
>   3. **Gradle BSP 插件（`kb-gradle`）**：内置 `kb-gradle-server`，覆盖 **Java 多模块、纯 Kotlin 多模块、Java/Kotlin 混合多模块、AGP（Android）多模块、KTS & Groovy DSL、Composite Build / `buildSrc` / Version Catalog**。
> * **构建服务协议说明**：当前 `kb-maven-server` / `kb-gradle-server` 采用私有轻量 JSON-RPC（`kb/importProject` / `kb/health` / `kb/analyzeGroovyScript`），规划演进至标准 Build Server Protocol（见 §5.4）。
> * **明确不做（Out of Scope）**：
>   1. **Kotlin + Maven（`kotlin-maven-plugin`）**：在 Maven 工作区中打开 `.kt` 文件时按裸单文件降级，保证不崩溃。
>   2. **代码覆盖率（JaCoCo Test Coverage）**：不纳入编辑器覆盖率高亮与覆盖率报告视图。
>   3. **框架专项能力（Spring Boot / MyBatis 等 IDEA Ultimate 生态）**：不纳入本平台核心范围，留给独立生态扩展。

---

## 0. 平台底座与单 JVM 统一宿主（`kb-workspace-api` / `kb-jvm-server` / `kb-java` 扩展入口）

虽然后端按语言与构建工具分模块开发，但所有模块共享同一套通信契约与单 JVM 语言宿主：

1. **统一工作区数据契约（`kb-workspace-api` / `@kb-lang/workspace-protocol`）**
   * `WorkspaceContext` / `ModuleInfo` / `DependencyInfo`：统一描述多模块根目录、源码根（`sourceRoots` / `testSourceRoots` / `generatedSourceRoots` / `testGeneratedSourceRoots`）、资源根、四态 Classpath（`compile` / `runtime` / `testCompile` / `testRuntime`）、`annotationProcessorPath`、`-sources.jar` 映射、目标 JDK 版本与递归依赖树（`children`）。
   * 扩展自定义 RPC：`kb/updateWorkspace`、`kb/removeWorkspace`、`kb/recheckWorkspace`、`kb/syncStatus`、`kb/resolveJarEntry`、`kb/resolveTypeLocation`、`kb/listJdkEntries`、`kb/compileWorkspace`、`kb/startDebugSession`。
2. **单 JVM 统一语言后端（`kb-jvm-server`）**
   * **后端分模块、发行一体化**：`kb-jvm-server` 直接聚合 `kb-semantic-core`（Java）与 `kb-kotlin-core`（Kotlin）模块随同一套发行包分发，取消跨扩展独立下载与动态外挂 JAR 注册（`kb/registerLanguagePlugin`）。
   * **传输纯净**：支持 `--stdio` 与 `--socket` 模式；`stdout` 仅允许合法 JSON-RPC 帧，所有内部日志与编译器输出强制重定向至 `stderr`。
   * **内部惰性初始化**：纯 Java 工程仅初始化 Java 语义引擎，Kotlin 引擎保持未初始化（零内存/启动开销）；当打开 `.kt`/`.kts` 或混合模块请求 Kotlin Stub 时再在进程内按需初始化。
   * **跨语言共享文档缓冲（`SharedDocumentStore`）**：统一托管所有已打开且未保存的编辑器文本，Java 与 Kotlin 编译器可实时读取彼此内存中的最新修改。
   * **请求路由与全局聚合**：按文件语言与虚拟文档 Scheme（`kb-jar` / `kb-class` / `kb-kt-jar`）精确分发单文件 LSP 请求；对 `workspace/symbol` 等全局请求做多语言结果合并。
3. **前端工作区总线（内置于 `kb-java` 统一 LSP 插件）**
   * 由 `kb-java` 直接对外暴露工作区接收 API（维护按 `buildTool::projectRoot` 索引的粘性快照缓存），`kb-maven` 与 `kb-gradle` 通过扩展 API 推送 `WorkspaceContext`，不再需要额外的独立 `kb-workspace` 扩展。
   * 空工作区且未打开 `.java`/`.kt`/`.kts` 文件时不提前拉起 `kb-jvm-server` 进程。

---

## 1. Java LSP（`kb-semantic-core` + `kb-java`）

### 1.1 工作区模型、类索引与编译环境
* **多模块依赖图识别**：
  * 同时识别 Gradle（`groupId="project"`）与 Maven（真实 `groupId:artifactId`）兄弟模块。
  * 递归遍历 `DependencyInfo.children`，自动识别经由外部 BOM/Starter 传递引入的 Reactor 兄弟模块。
* **Scope 严格隔离**：
  * `main` 源码仅可见 `compile` 依赖与本模块/依赖模块的 `main` 源码，严禁看到任何 `test` 源码或 `testCompile` 依赖。
  * `test` 源码可见本模块 `main` + `test` + 依赖模块 `main` + `testCompile` 依赖。
* **无关兄弟模块隔离**：未被当前模块声明依赖的同工作区兄弟模块，在诊断、类补全、注解补全、QuickFix 自动导入与跳转中完全不可见。
* **Lombok / APT 与生成源码**：
  * 自动纳入 `generatedSourceRoots`、`testGeneratedSourceRoots` 及标准 Maven/Gradle 生成目录回退（如 `target/generated-sources/annotations`、`build/generated/sources/annotationProcessor`）。
  * `annotationProcessorPath` 同步扫描显式处理器路径与普通 `classpath` 中的 Lombok/APT JAR，使 `@Data`、`@Builder`、`@Slf4j` 等生成的 getter/setter/builder 在诊断、补全与跳转中零假报错。
* **多 JDK 与语言特性**：
  * 按模块传递 `--release` / 目标字节码版本与 `--enable-preview`；支持 JDK 8（含 `rt.jar` / `javax.*` 兼容）与 JDK 11 / 17 / 21 / 25+ 语法（`record`、`sealed`、`switch` 模式匹配、`var`、文本块、Java 25 紧凑源文件、灵活构造器体、`import module`）。
  * 支持 JPMS（`module-info.java`）导出检查与模块路径解析。
* **热更新与缓存失效**：
  * 响应 `kb/updateWorkspace`、`kb/removeWorkspace`、`kb/recheckWorkspace` 与 `didChangeWatchedFiles`，彻底清理并重建 `sessionCache`、`completionSessionCache`、`virtualSessionCache`、`jarIsLombokProcessorCache` 与 `workspaceFileManagers`。
* **裸单文件降级**：无 `pom.xml`/`build.gradle` 时打开独立 `.java` 文件，基于 JDK 环境提供基础语法诊断、补全、大纲、格式化与 `main()` 运行能力。

### 1.2 协议层、文档同步与编码边界
* **增量与全量文档同步**：`didOpen` / `didChange`（支持局部 `Range` 增量替换与全量替换） / `didSave` / `didClose` 原子维护内存缓冲；关闭文档后自动回退读取磁盘内容。
* **编码与换行边界**：包含中文注释/标识符、Emoji（UTF-16 代理对）、Windows `\r\n`（CRLF）及含空格/中文路径的文件，所有 `Position`/`Range` 行列偏移计算精确无错位。
* **并发与取消**：高频连续敲字下线程安全；通过 `CompletableFutures.computeAsync` 响应 `$/cancelRequest` 及时中止过期请求，避免陈旧结果覆盖。
* **同步期诊断抑制**：收到 `kb/syncStatus(syncing=true)` 时暂停发布并清理过渡态假红线；收到 `syncing=false` 或新工作区快照后自动触发全量重检。

### 1.3 代码补全（`textDocument/completion`）
* **全源类补全不互斥**：同时聚合本模块、依赖兄弟模块、生成源码、依赖 JAR 与 JDK 类，工作区命中绝不屏蔽 JAR/JDK 候选。
* **多级相关性排序**：按 `同包 > 本模块 > 依赖兄弟模块 > java.lang / java.util > 第三方 JAR > 其他 JDK` 排序，并严格过滤无关模块与越界 Scope。
* **自动导入与冲突降级**：选中非同包类时通过 `additionalTextEdits` 自动插入 `import`（按包名分组与顺序插入）；若当前文件已导入同名类，自动改为插入全限定名（FQN）而不破坏已有导入。
* **空前缀 `Ctrl+Space`**：光标前无任何输入时返回当前作用域局部变量、字段、方法、可见类型与关键字，不返回空列表。
* **成员补全（`.` 触发）**：支持实例成员、静态成员、父类/接口继承成员、泛型类型实参替换后的返回类型推导，并输出精确 `textEdit` 替换范围。
* **未保存兄弟文件实时可见**：在模块 A 中新增或修改某类方法但尚未保存磁盘，在依赖它的模块 B 中输入 `.` 即可立即补全出新方法。
* **残缺语法与链式调用容错**：缺少分号、括号未闭合、Lambda/Stream 链式调用（如 `list.stream().map(u -> u.`）时自动补齐闭合括号构造可解析 AST，稳定推导接收者类型。
* **模糊拼写容错与增量刷新**：支持单字拼写容错（如 `pringln` → `println`），正确设置 `isIncomplete` 与 `filterText`。
* **场景化专项补全**：
  * `@` 注解上下文：仅推荐注解类型并自动导入。
  * `new ` 构造器上下文：结合目标赋值/返回类型优先推荐匹配实现类与构造器参数。
  * 变量名推荐（`VariableNameSuggester`）：根据类型名自动建议驼峰变量名。
  * Postfix 模板（`PostfixCompletionProvider`）：支持 `.sout`、`.var`、`.null`、`.notnull`、`.for`、`.fori`、`.return` 等表达式后缀展开。
  * 静态导入与重写方法：支持显式与通配符 `import static` 成员补全；在类体中输入父类/接口方法名自动生成 `@Override` 方法骨架 Snippet。

### 1.4 实时诊断（`textDocument/publishDiagnostics`）
* **合法代码零假报错**：引用直接/传递兄弟模块、生成源码、Lombok 生成成员、未编译 Kotlin `*Kt` Stub、第三方 JAR 与 JDK 类的文件 Error 数为 0。
* **真实错误精准定位**：语法错、未解析符号、类型不匹配、访问权限错误、引用无关兄弟模块或越界 `test` 依赖均准确报出 Error，且诊断 `Range` 精确覆盖完整标识符（而非单字符或整行）。

### 1.5 导航、引用与层级
* **定义跳转（`textDocument/definition`）**：
  * 返回 `LocationLink`，必须携带精确的 `originSelectionRange`（防止同文件多处同名符号如多个 `String` 出现跳转高亮黏滞）。
  * 覆盖同文件、同模块、兄弟/传递模块、生成源码、构造器、重载方法消歧、Lombok getter/setter 回跳字段声明。
  * **跨语言跳转**：调用未编译 Kotlin 顶层函数/类（`*Kt` Stub）时直接跳回对应 `.kt` 源码声明行。
  * **第三方 JAR 三态解析**：① 存在 `-sources.jar` 时直接打开真实源码（`kb-jar://`）；② 无源码仅 `.class`（含匿名/嵌套内部类 `$1`、`Companion` 等）时按需调用 Vineflower 反编译；③ JDK 标准库通过 `jrt:/` 解析。
* **虚拟文档二次导航**：在只读 `kb-jar://` / `kb-class://` 虚拟文档中继续点击符号，可正常进行二次 `definition`、`hover` 与 `documentSymbol`。
* **类型定义（`textDocument/typeDefinition`）**：从局部变量、参数、字段或表达式直接跳转至其声明类型（跨模块与 JAR 均有效）。
* **实现查找（`textDocument/implementation`）**：从接口、抽象类及其方法列出跨模块所有实现类与覆写方法。
* **引用查找（`textDocument/references`）**：跨文件、跨模块查找所有引用，支持 `includeDeclaration` 选项及接口-实现多态引用聚合。
* **符号大纲与全局搜索**：`documentSymbol` 返回完整嵌套层级（类/接口/枚举/字段/构造器/方法）；`workspace/symbol` 支持全工作区模糊与子串匹配。
* **调用层级与类型层级**：`callHierarchy`（`incomingCalls` / `outgoingCalls`）与 `typeHierarchy`（`supertypes` / `subtypes`）基于多文件会话跨模块精确追踪。

### 1.6 阅读辅助与视觉语义
* **悬浮提示（`textDocument/hover`）**：
  * 展示完整类型/方法签名、泛型边界与格式化 Javadoc；无源码 JAR 避免触发阻塞式全量反编译。
  * **独立 `Hover.range`**：同一文件多处出现同名符号（如多行 `String`）时，每处返回各自精准的 `Hover.range`，杜绝 VS Code 悬浮框错位或黏滞。
* **参数签名提示（`textDocument/signatureHelp`）**：实时匹配重载方法并高亮 `activeParameter`；对未带 `-parameters` 编译的第三方 JAR 通过 `ClassParameterNameReader` 从字节码 `LocalVariableTable` 恢复真实参数名。
* **语义高亮（`textDocument/semanticTokens/full`）**：输出合法 5 元组编码，区分包、类、接口、枚举、注解（映射 `storage.type.annotation.java`）、静态成员、构造器、参数、局部变量；未解析符号严禁误标为静态类。
* **内联提示（`textDocument/inlayHint`）**：按 `kb.java.inlayHints.parameterNames`（`literals` / `all` / `none`）控制，`literals` 仅在字面量与类字面量实参处显示参数名，`all` 显示全部实参（抑制同名噪声），`none` 关闭参数提示。
* **高亮、折叠与扩选**：`documentHighlight` 区分 `Read`/`Write` 访问；`selectionRange` 支持 AST 逐层扩选；`foldingRange` 支持导入块、Javadoc、注释块、类与方法折叠。

### 1.7 重构、快速修复与格式化
* **快速修复（`textDocument/codeAction`）**：
  * 缺失符号自动导入（严格遵守模块与 Scope 隔离）。
  * 实现接口/抽象类未实现方法骨架。
  * 根据表达式类型快速创建局部变量。
* **整理导入（`source.organizeImports`）**：自动移除未使用导入、按规范分组排序，不误删静态导入与注解引用。
* **重命名（`prepareRename` / `rename`）**：校验可重命名边界（拒绝关键字、字面量与只读 JAR 符号），支持单文件、跨文件与跨依赖模块同步重命名。
* **代码格式化（`formatting` / `rangeFormatting`）**：基于 `palantir-java-format`，支持 `palantir` / `idea` / `aosp` / `google` 四套预设及缩进宽度、Tab、Javadoc 格式化、顺带整理导入、行尾空格清理与末尾换行配置，并响应 `didChangeConfiguration` 实时切换。

### 1.8 运行、增量编译与 DAP 调试（含 `kb-java` 扩展能力）
* **CodeLens**：在 `public static void main` 与 JUnit 测试类/测试方法上方展示 Run / Debug 快捷入口。
* **增量编译（`kb/compileWorkspace`）**：仅重新编译脏文件及其受影响单元，大幅缩短 Run/Debug 前置构建耗时（受 `kb.java.run.buildBeforeLaunch` 控制）。
* **DAP 调试器（`KbJavaDebugServer`）**：
  * 支持 `launch`（自动装配目标模块 `runtimeClasspath` / `testRuntimeClasspath`，支持 `args`、`vmArgs`、`cwd`、`env`、`internalConsole`/`integratedTerminal`/`externalTerminal`）与 `attach`（远程 JDWP 挂载）。
  * 支持源码断点与反编译 `.class` 行号断点命中、条件断点、单步（Step Over/Into/Out）、调用栈与变量树查看；兼容 JDK 8 / 11 / 17 / 21 / 25+。
* **反编译浏览器**：资源管理器与编辑器标题栏右键 `.class` 文件提供 `Open Decompiled Java` 命令。

---

## 2. Kotlin LSP（后端 `kb-kotlin-core`，前端由统一 `kb-java` 插件承载）

### 2.1 运行时、惰性初始化与工作区模型
* **进程内惰性初始化**：由 `kb-jvm-server` 内置默认启用（Kotlin 模块注册时固定 `lazy = true`，无需额外用户配置）；纯 Java 工程下 Kotlin 分析引擎保持未初始化（零开销），打开 `.kt`/`.kts` 或混合模块请求 Kotlin Stub 时再在 `kb-jvm-server` 内部按需激活。
* **多模块与 Scope 隔离**：支持纯 Kotlin 多模块与 Java/Kotlin 混合多模块；严格隔离 `main`/`test` Scope 与无关兄弟模块。
* **KSP 生成源码根**：自动将 `build/generated/ksp/...` 等生成源码目录纳入分析会话与符号索引。
* **裸单文件降级**：无构建文件时打开独立 `.kt` 文件仍可提供基础语法诊断、大纲与标准库基础解析。

### 2.2 Java / Kotlin 双向未编译实时互操作
* **Kotlin → 未编译 Java**：Kotlin 编译分析直接读取内存与磁盘上的未编译 `.java` 源码（含未保存修改），支持调用 Java 类、静态方法及静态重载方法（如 `JavaMathHelper.clamp(int/double)`）零报错并可跳转回 `.java`。
* **Java → 未编译 Kotlin（`KotlinJavaStubGenerator`）**：实时将未编译 `.kt` 文件中的类、对象与顶层函数生成等价 Java Stub（含 `*Kt` Facade 类与静态方法签名），使 Java 侧无需先编译 Kotlin 即可零报错调用并直接跳回 `.kt` 声明处。

### 2.3 代码补全（`textDocument/completion`）
* **限定 `import` 补全**：
  * 支持标准库多文件 Facade 重载顶层函数补全（如 `import kotlin.math.mi` → `min`、`import java.lang.Math.ma` → `max`）。
  * 支持项目自定义包路径下的类、接口与顶层函数补全（如 `import demo.core.` → `Greeter`、`clampRange`）。
* **成员与扩展函数补全（`.` 触发）**：补全接收者的成员属性/方法、伴生对象成员及作用域内/可导入的扩展函数（如 `String.toBadge()`），未保存兄弟文件实时可见。
* **类型位补全（`:` 触发）**：在变量类型、参数类型、返回类型与继承列表位置优先推荐可见类/接口/类型别名并自动导入。
* **裸顶层函数自动导入**：在函数体中直接输入未导入的顶层函数名（如 `min`）时补全候选中携带自动导入 `additionalTextEdits`。
* **Postfix 模板（`KotlinPostfixProvider`）**：支持 `.sout`、`.val`、`.var`、`.if`、`.null`、`.notnull`、`.for`、`.return` 等常用后缀展开。
* **Gradle KTS 隐式接收者**：在 `.gradle.kts` 中识别 `Project` / `Settings` / `DependencyHandler` 等隐式接收者上下文。

### 2.4 实时诊断（`textDocument/publishDiagnostics`）
* **语义诊断对齐**：准确报出未解析引用、类型不匹配、参数个数/类型不匹配、空安全违规与非法越界引用。
* **人类可读错误文案**：将底层编译器诊断转换为清晰的自然语言提示，严禁直接向用户暴露裸 `UNRESOLVED_REFERENCE` 等内部枚举名。
* **同步期抑制**：响应 `kb/syncStatus(syncing=true/false)`，构建同步期间抑制假红线，同步完成后自动重检。

### 2.5 导航与 Hover
* **悬浮提示（`textDocument/hover`）**：
  * 展示完整函数/属性/类签名与 KDoc；对 `import kotlin.math.min/max` 等同名重载顶层函数展示完整重载签名列表。
  * 返回精确且独立的 `Hover.range`，避免同文件多处 `String` 或同名标识符悬浮黏滞。
* **定义跳转（`textDocument/definition`）**：
  * 返回带精确 `originSelectionRange` 的 `LocationLink`。
  * 支持跨模块跳转、跨语言跳未编译 `.java`、标准库与第三方依赖跳转至 `kb-kt-jar://` 虚拟文档。
  * 对多文件 Facade（`@file:JvmMultifileClass` 如 `kotlin.math`）能精确定位到对应 `-sources.jar` 或反编译后的声明位置。
* **虚拟文档提供与语言模式判定（统一 `kb-java` 扩展内置）**：
  * 注册 `kb-kt-jar` `TextDocumentContentProvider`，通过 `kb/resolveJarEntry` 获取源码或反编译内容。
  * 自动根据虚拟文档路径后缀分配编辑器语言模式（`.kt` → `kotlin`，`.java` → `java`），并支持虚拟文档内二次 Hover 与跳转。
* **类型定义、实现与引用**：支持 `typeDefinition`、跨模块 `implementation`（接口/抽象类及其覆写方法）与跨模块 `references`。

### 2.6 阅读辅助、重构与格式化
* **语义高亮（`textDocument/semanticTokens/full`）**：合法 5 元组编码，精准覆盖包名、类、接口、属性、扩展函数、顶层函数与 `import kotlin.math.min/max` 所在行的包/符号 Token。
* **大纲与全局搜索**：`documentSymbol` 返回文件内类/对象/函数/属性树；`workspace/symbol` 接入宿主与 Java 符号联合聚合。
* **内联提示（`KotlinInlayHintProvider`）**：支持参数名与隐式类型内联提示。
* **QuickFix（`KotlinCodeActionProvider`）**：对未导入符号报错提供 `Import 'min' (kotlin.math.min)` 等一键自动导入修复，且遵守模块隔离。
* **重命名与格式化**：支持 `prepareRename` 边界校验与 `formatting` 代码格式化。

### 2.7 Gradle KTS 脚本专项能力（`GradleKtsScriptManager`）
* 接入 Gradle BSP 提供的 `kotlinDslScripts` classpath 与脚本模板，解析 `settings.gradle.kts` 与 `build.gradle.kts`。
* 支持 `import kotlin.math.max` 等脚本导入、JAR 顶层/扩展函数（`JvmPackagePartSource`）跳转，以及插件继承链中非 `public` 属性访问器解析。

---

## 3. Maven BSP（`kb-plugin-maven` + `kb-maven-worker` + `kb-maven`）

### 3.1 项目发现、多工程与边栏治理
* **自动发现与嵌套支持**：扫描工作区根目录 `pom.xml`，支持通过 `kb.maven.projectPaths` 配置子目录嵌套或工作区外路径，并提供 `Link Maven Project` 手动关联命令。
* **忽略与恢复机制**：支持 `kb.maven.ignoredProjects`（`Ignore` / `Unignore Maven Project`），允许在 Monorepo 中排除无需导入的子工程。
* **边栏自动显隐门控**：通过 `setContext('kb.maven.hasProjects', ...)` 控制 `KB Maven` 侧边栏视图显隐；空工作区或非 Maven 工程自动隐藏，并监听 `pom.xml` 增删与保存事件自动刷新。

### 3.2 进程隔离与真实 Maven 模型解析
* **隔离工作进程（`kb-maven-worker`）**：独立进程执行真实 Maven 解析，避免污染主进程 ClassLoader 与内存；支持自动发现 `mvnw` 或自定义 `kb.maven.mavenHome`、`kb.maven.javaHome`。
* **配置与仓库解析（`MavenSettingsParser`）**：完整支持自定义 `kb.maven.userSettingsFile`（`settings.xml`）、`kb.maven.localRepository`（留空则读取 `settings.xml` 或回退 `~/.m2/repository`）、镜像与私有仓库配置。
* **Effective POM**：提供 `Show Effective POM` 命令，支持在编辑器中查看合并父 POM、属性替换与 Profile 激活后的最终 POM。

### 3.3 Reactor、依赖图与 Scope 拆分
* **多模块 Reactor 识别**：准确识别父子聚合工程，按真实 `groupId:artifactId` 关联兄弟模块，并支持传递依赖树（`DependencyInfo.children`）下钻解析。
* **四态 Scope 严格分离**：精确区分并分别产出 `compile`、`runtime`、`testCompile`、`testRuntime` 四套 Classpath，杜绝 `test` 依赖泄漏至 `main` 编译路径或 `runtime` 依赖在运行期缺失。
* **生成源码与 APT 识别**：自动采集 `target/generated-sources/*`（如 `annotations`、Protobuf、MyBatis Generator 等）与 `annotationProcessorPaths`。
* **源码包管理**：自动关联本地仓库已有 `-sources.jar`，并提供 `Download Sources`（触发源码下载）与 `Generate Sources and Update Folders` 命令。

### 3.4 生命周期、Goal 执行与构建钩子
* **生命周期与自定义 Goal**：
  * 内置常用基础 Phase（`clean` / `validate` / `compile` / `test` / `package` / `verify` / `install` / `deploy`），支持 `Toggle Basic Maven Phases` 展开全部中间 Phase。
  * 自动解析 `LifecycleDescriptorReader` 暴露模块已配置的插件与插件 Goal（`Run Maven Plugin Goal`）。
  * 支持自由输入命令（`Execute Maven Goal...`）与一键中断正在运行的构建（`Stop Running Maven Build`）。
* **常用开关与 Profile**：
  * 工具栏一键切换离线模式（`-o` / `kb.maven.offline`）与跳过测试（`-DskipTests` / `kb.maven.skipTests`）。
  * 支持多 Profile 勾选切换（`kb.maven.activeProfiles`），且同时生效于依赖导入与 Goal 执行。
* **构建钩子与任务集成**：支持配置 `beforeBuildGoals` / `afterBuildGoals` 前后置钩子、清空钩子，以及一键将任意 Goal 固化为 VS Code `tasks.json` 任务（`Create Maven Goal Task`）。

### 3.5 工具窗口与依赖可视化（`kb-maven` 扩展）
* IDEA 风格树视图：按模块展示 Lifecycle、Plugins、Dependencies、Profiles、Repositories 节点；支持按目录分组（`groupModulesByDirectory`）、显示 `artifactId`/`version`、全部折叠。
* 依赖分析与图表：提供 `Analyze Maven Dependencies` 与 `Show Maven Dependency Graph`（定位冲突与传递链路）。
* 快捷操作：一键打开 `pom.xml`、`settings.xml`，以及打开/复制仓库 URL。

---

## 4. Gradle BSP（`kb-plugin-gradle` + `kb-gradle`）

### 4.1 项目发现、子目录嵌套与边栏治理
* **自动发现与子目录嵌套**：识别 `settings.gradle` / `settings.gradle.kts` / `build.gradle` / `build.gradle.kts`；通过 `kb.gradle.projectPaths` 与 `Link Gradle Project` 支持根目录非构建根的场景（如 Flutter 工程下的 `android/`、Monorepo 下的 `backend/`）。
* **边栏自动显隐门控**：通过 `kb.gradle.hasProjects` 上下文控制 `KB Gradle` 视图显隐，空目录或纯 Maven 工程自动隐藏，并监听构建脚本变更自动提示/刷新。

### 4.2 Tooling API 与自定义 Init-Script 模型采集
* **低侵入高效采集（`kb-init.gradle` + `KbImportBuildAction`）**：
  * 通过 Gradle Tooling API 注入自定义 `ToolingModelBuilder`：`KbProjectJsonModel`（一次性抓取多模块源码集、依赖图、输出目录与任务列表）与 `KbScriptClasspathModel`（抓取 `buildscript` 与已应用插件 JAR 路径供 KTS LSP 使用）。
  * 自动过滤非编译期噪声 Configuration（如 `jacoco`、`checkstyle`、`spotbugs`、`pmd`、`detekt`、`ktlint`、`kotlinCompiler`、`zinc`、`archives`、`runtimeElements` 等），降低解析耗时与内存占用。
* **运行环境精细控制**：优先使用项目自带 `gradlew`，同时支持自定义 `kb.gradle.gradleHome`、`kb.gradle.gradleUserHome`、`kb.gradle.javaHome`、`kb.gradle.vmOptions`（如 `-Xmx2g`）与离线模式（`--offline` / `kb.gradle.offline`）。

### 4.3 多模块、Composite Build、`buildSrc` 与 Version Catalog
* **多模块与多语言 SourceSet**：完整提取 `project(":sub")` 依赖关系、`main`/`test` 及自定义 SourceSet 的 `java` 与 `kotlin` 源码目录、资源目录、编译输出目录与 `compile`/`runtime`/`testCompile`/`testRuntime` Classpath。
* **高级构建形态**：
  * **Composite Build**：识别 `includeBuild(...)` 引入的外部独立工程并将其源码模块纳入统一工作区。
  * **`buildSrc`**：识别自定义约定插件工程及其脚本依赖。
  * **Version Catalog**：正确解析 `gradle/libs.versions.toml` 声明的依赖别名与版本。
* **本地源码定位（`LocalSourcesLocator`）**：直接扫描 Gradle 缓存（`caches/modules-2/files-2.1`）自动匹配并挂载对应 `-sources.jar`，减少额外网络请求。

### 4.4 AGP（Android Gradle Plugin）专项支持
* **Android 模块识别**：兼容 `com.android.application` 与 `com.android.library` 模块（无标准 `SourceSetContainer` 时走 Android 扩展模型提取）。
* **多 Variant `classesDirs` 过滤**：正确提取当前主变体（如 `debug`）的编译类路径与输出目录，自动过滤 `debugUnitTest` / `debugAndroidTest` 等测试变体干扰。
* **生成源码根采集**：自动将 `BuildConfig.java`、`R.java`、ViewBinding/DataBinding、AIDL 及 KSP/KAPT 生成目录纳入 `generatedSourceRoots`。
* **DSL 语义支持**：支持 `android { namespace / compileSdk / defaultConfig { ... } }` 等脚本块高亮、补全与 KTS 跳转。

### 4.5 Gradle 脚本语言与 IntelliSense（`kb-gradle` 扩展）
* **Groovy DSL（`*.gradle` / `build.gradle` / `settings.gradle` / `init.gradle`）**：
  * 注册独立语言 ID `gradle-groovy` 与专属 TextMate 语法高亮（`gradle-groovy.tmLanguage.json`）。
  * `gradleScriptIntellisense.ts` 提供块上下文感知（如 `plugins {}`、`dependencies {}`、`repositories {}`、`android {}`）的代码补全、悬浮文档与文档大纲。
* **Kotlin DSL（`*.gradle.kts`）**：由 Gradle BSP 采集 `KbScriptClasspathModel` 并随 `WorkspaceContext` 推送至统一总线，交由 Kotlin LSP 提供完整类型检查、补全与源码跳转。

### 4.6 任务执行、调试与 Run/Debug 集成
* **任务树与执行控制**：IDEA 风格根项目树（主标题为 `rootProject.name`，副标题为项目目录名，下挂 `Tasks`、`Dependencies`、`Source Roots` 与子模块），支持 `Run Gradle Task`、`Debug Gradle Task`、`Execute Gradle Task...`、`Stop Running Gradle Build`、`Download Sources`、`Toggle Offline Mode (--offline)`、`Toggle Skip Tests (-x test)`、`Ignore/Unignore Gradle Project`、`kb.gradle.properties`（`-P` 项目属性）与 `Open Build Script`。
* **Run/Debug 委托 Gradle**：Gradle 项目的 Java/Kotlin `main()` 运行与调试统一通过动态生成的 init-script 注入 `JavaExec` 任务委托 Gradle 执行或挂载远程调试，完整复用 Gradle 运行时类路径、配置与环境变量。

---

## 5. 对标 IDEA Community 规划能力规格（`📋 规划中`）

本章记录经决策纳入路线图的 **IDEA Community** 对标增量能力，**当前均未实现**，与第 0–4 章已落地基线严格区分。

### 5.1 Java 代码生成与重构
* **Generate 代码生成**：构造器、Getter/Setter、`equals`/`hashCode`、`toString`、Override Methods。
* **核心提取与内联重构**：Extract Method / Constant / Field、Inline Variable / Method。
* **快捷变换**：匿名类 ↔ Lambda 互转、Surround With（`try/catch`、`if`、`synchronized`）。
* **重型结构重构**：Change Method Signature、Safe Delete、Extract Interface / Superclass、Pull Members Up / Push Members Down。

### 5.2 Java 静态检查、DFA、进阶补全与视觉提示
* **轻量高价值静态检查 + QuickFix**：未关闭资源（`try-with-resources`）、`==` 比较字符串/包装类、未使用私有成员/参数、简化 Lambda / Method Reference。
* **重型数据流分析（DFA）**：空指针路径追踪、`@Nullable` / `@NotNull` 数据流分析。
* **进阶补全与编辑**：Smart Type Completion（`Ctrl+Shift+Space`）、Javadoc `/**` 自动骨架生成、Live Templates。
* **视觉提示与装订线导航**：链式调用类型提示、`var` / Lambda 参数与返回类型 Inlay Hints、装订线覆写/实现箭头（Gutter Icons）。
* **高级查询与语言注入**：Find Usages 按 Read/Write/Import/Test 分组、Bytecode 查看器、字符串语言注入（SQL / Regex / JSON）。

### 5.3 调试增强（DAP）
* **断点扩展**：异常断点（Exception Breakpoints）与字段观察点（Field Watchpoints）。
* **交互式调试**：Drop Frame（回退栈帧）与多行代码块求值。
* **高级运行诊断**：Thread Dump 视图、异步调用栈（Async Stack Traces）。

### 5.4 标准 BSP 协议与 Gradle / Maven 工具链进阶
* **标准 Build Server Protocol**：在现有私有轻量 JSON-RPC 基础上演进实现标准 BSP 协议（`build/initialize`、`workspace/buildTargets`、`buildTarget/compile`、`buildTarget/test` 等）。
* **Gradle 高级模型**：SourceSet 粒度隔离（`testFixtures` 与自定义 SourceSet），以及在导入期排除工作区 `PROJECT` 依赖对应的 `build/libs/*.jar`（优先消费 `classesDirs` + `resourcesDir`）。
* **Gradle 工具窗口对等补齐**：依赖冲突分析与依赖图视图（对齐 Maven），以及 Android Build Variant 切换 UI 与重同步。
* **Gradle Configuration Cache 兼容**：移除导入期强制 `--no-configuration-cache`。
* **Maven 进阶**：`pom.xml` 本地/远程仓库坐标与版本补全，以及按 `<modules>` 严格父子层级嵌套展示。
