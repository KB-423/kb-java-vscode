# KB JVM Platform — 全模块树形功能清单（Feature Tree）

本文档以**模块 → 子系统 → 功能项 → 最细粒度能力**的树形结构，完整记录 `kb-java-vscode` 的能力全景：第一至七章为**当前已落地能力（`✅ 已落地`）**，第八章为**对标 IntelliJ IDEA Community 的演进规划（`📋 规划中`）与明确不做边界（`🚫 明确不做`）**。配合 [docs/architecture.md](architecture.md)（架构与通信契约）及 [docs/module-capabilities.md](module-capabilities.md)（规格基线）使用。

---

## 一、后端平台底座（`server/kb-workspace-api` + `server/kb-jvm-server`）

* **`kb-workspace-api`（跨模块契约、SPI 与共享内核）**
  * **统一工作区数据模型**
    * `WorkspaceContext`：项目根路径、构建工具类型、模块列表、可用/激活 Profile、脚本类路径、`kotlinDslScripts`、`groovyDslMetadata`、构建诊断与错误状态
    * `ModuleInfo`：模块名、根目录、坐标（`groupId`/`artifactId`/`version`）、4 类源码根（`sourceRoots`/`testSourceRoots`/`generatedSourceRoots`/`testGeneratedSourceRoots`）、资源根、4 态 Classpath（`compile`/`runtime`/`testCompile`/`testRuntime`）、`annotationProcessorPath`、编译输出目录与测试输出目录、模块级 Java/Kotlin 语言版本（`sourceJavaVersion`/`targetJavaVersion`/`enablePreview`/`kotlinLanguageVersion`）
    * `DependencyInfo`：坐标、Scope/Configuration、`jarPath`、`sourceJarPath`、项目内模块标识、递归传递依赖树（`children`）
    * 构建元数据：`BuildTaskInfo`、`BuildDiagnosticInfo`、`PluginInfo` / `PluginGoalInfo` / `PluginExecutionInfo`、`RepositoryInfo`、`KotlinDslScriptInfo`、`GroovyDslMetadata`
  * **语言插件 SPI 与共享服务**
    * `LanguagePlugin`：语言 ID / 扩展名 / 虚拟文档 Scheme 声明、工作区更新/移除/同步状态/重检钩子、`compileWorkspace`、`startDebugSession`、`resolveJarEntry`、`resolveTypeLocation(fqn, fileName, jarFileName)`、`provideJavaStubs`、跨语言符号与引用/实现查询、`trimMemory`
    * `HostServices` / `CrossLanguageBridge` / `CrossLanguageSymbol` / `VirtualJavaStub`：跨语言实时 Stub 注入与双向符号桥接
    * `SharedDocumentStore`：全进程统一托管未保存编辑器文本，供 Java/Kotlin 引擎实时互读
    * `SharedJarIndex` / `DiskBackedSharedJarIndex`：JAR 与 JDK 字节码符号共享索引（带磁盘缓存）
    * `SharedDecompiler` / `VineflowerSharedDecompiler`：统一 Vineflower 内存反编译与条目缓存
  * **RPC 与传输基础设施**
    * `BuildAnalyzerRpc` / `RpcServerRunner` / `TransportConfig` / `RemoteClient`：`--stdio` 与 `--socket` 传输、`stdout` 纯净 JSON-RPC 隔离
    * RPC 参数与结果契约：`ImportProjectParams`、`RemoveWorkspaceParams`、`ResolveJarEntryParams`/`Result`、`AnalyzeGroovyScriptParams`/`Result`、`ResolveGradleApiClassParams`、`HealthResponse`
  * **通用策略与分析工具**
    * `WorkspaceSnapshotCache`：Last-Known-Good（LKG）工作区快照持久化与损坏回退
    * `ParameterHintPolicy` / `BytecodeParameterNameParser` / `SourceParameterNameParser`：Inlay Hints 统一策略与字节码/源码参数名解析
    * `CronExpressionAnalyzer`：Spring/Quartz Cron 表达式语法校验、字段拆解与可读说明

* **`kb-jvm-server`（单 JVM 统一语言宿主）**
  * **宿主启动与插件调度**
    * `Main`：`--stdio` / `--socket` 启动入口与日志重定向至 `stderr`
    * `PluginRegistry`：静态聚合 `kb-semantic-core`（Java）与 `kb-kotlin-core`（Kotlin），Kotlin 引擎固定按需惰性初始化（纯 Java 工程零开销）
    * `InMemoryDocumentStore`：实现 `SharedDocumentStore`，维护打开文档的实时版本
  * **请求路由与全局聚合**
    * `UnifiedTextDocumentService`：按语言 ID 与虚拟 Scheme（`kb-jar` / `kb-class` / `kb-kt-jar`）路由全部单文件 LSP 请求
    * `UnifiedWorkspaceService`：工作区通知扇出与 `workspace/symbol` 多语言聚合
  * **自定义 RPC 端点（`KbJvmLanguageServer`）**
    * 工作区生命周期：`kb/updateWorkspace`、`kb/removeWorkspace`、`kb/recheckWorkspace`、`kb/syncStatus`
    * 编译与调试：`kb/compileWorkspace`、`kb/startDebugSession`
    * 虚拟文档与符号定位：`kb/resolveJarEntry`、`kb/resolveTypeLocation`（含运行时 JAR 文件名提示）、`kb/listJdkEntries`（读取 JDK `jrt:/` 模块与类列表）

---

## 二、Java 语言智能与调试（`server/kb-semantic-core`）

* **插件入口与生命周期（`JavaLanguagePlugin`）**
  * 实现 `LanguagePlugin` SPI，接入 `kb-jvm-server` 静态聚合宿主，统一分发诊断、补全、导航、重构、增量编译与调试能力
* **工作区索引与编译引擎（`WorkspaceIndex` / `JavaCompilerEngine` / `GlobalClassIndex`）**
  * 多模块依赖图识别：同时支持 Gradle（`project`）与 Maven（真实 `groupId:artifactId`），递归遍历 `DependencyInfo.children` 识别传递 Reactor 兄弟模块
  * 严格隔离：`main`/`test` 四态 Scope 隔离、未声明依赖的兄弟模块完全不可见
  * 多版本 JDK 支持：兼容 Java 8 / 11 / 17 / 21 / 25（按模块传递 `--release` 与 `--enable-preview`、Java 25 紧凑源文件实例 `main()`、灵活构造器体、`import module` 声明）、JPMS `module-info.java`、主机 JDK 低于模块目标版本告警
  * Lombok / APT 支持：自动合并 `generatedSourceRoots` 与 `annotationProcessorPath`（含普通 classpath 内 Lombok JAR 识别）
  * 缓存与降级：多级会话缓存失效重建、同步期诊断抑制（`kb/syncStatus`）、裸单文件 `.java` 降级分析、增量编译（`compileWorkspaceIncremental`）
* **代码补全（`KbJavaTextDocumentService` + 专项 Provider）**
  * 全源聚合与排序：`同包 > 本模块 > 依赖兄弟模块 > java.lang/util > 第三方 JAR > 其他 JDK`；常驻展示包路径（`labelDetails.description` + 完整 FQN `detail`）
  * 自动导入与冲突降级：按包顺序插入 `import`，同名冲突自动退化为 FQN；类声明名位置防自导入与未知类型零变量补全；`new Clazz()` / `new ArrayList<>()` 防重复追加括号
  * 上下文补全：空前缀 `Ctrl+Space`、`.` 成员/静态/继承/泛型推导、未保存兄弟文件实时可见、残缺语法与 Lambda/Stream 链式补全容错、模糊拼写容错（`CamelCaseMatcher`）
  * 专项补全：`@` 注解过滤与括号内属性补全（按属性类型生成 Snippet）、`new` 目标类型实现类推荐、变量名推荐（`VariableNameSuggester`）、Postfix 展开（`PostfixCompletionProvider`：`.sout`/`.var`/`.null`/`.notnull`/`.for`/`.fori`/`.return`）、静态导入成员、类体 `@Override` 方法骨架
* **实时诊断**
  * 精确标识符 `Range` 诊断：语法错、未解析符号、类型不匹配、权限违规、越界 `test` 依赖与无关模块引用报错
  * 导入与包路径诊断：无用/重复/同包冗余/`java.lang` 冗余导入（`Warning` + `DiagnosticTag.Unnecessary`，保护 Javadoc 引用）、`package_mismatch`（缺失或路径不匹配）及一键修复
  * 零误报保障：兼容 Lombok 生成成员、生成源码、未编译 Kotlin `*Kt` Stub、Java 25 `import module`
* **导航、虚拟文档与层级（`JarSourceResolver` / `JavaCrossLanguageResolver`）**
  * `definition`（带精确 `originSelectionRange` 的 `LocationLink`）：同文件、跨模块、重载消歧、构造函数精准重载跳转（含 `this`/`super`/匿名类/外部 JAR）、Lombok getter/setter 回跳字段、Java → 未编译 Kotlin `*Kt` 跳 `.kt`
  * 三态库源码解析：优先 `-sources.jar` → 按需 Vineflower 反编译 `.class`（含 `$1`/`Companion` 等内部类）→ JDK `jrt:/`；支持只读虚拟文档内二次跳转/Hover/大纲
  * `typeDefinition`、`implementation`（跨模块 + 跨语言）、`references`（含多态与跨语言）、`documentSymbol`、`workspace/symbol`、`callHierarchy`（`incoming`/`outgoing`）、`typeHierarchy`（`super`/`sub`）
* **阅读辅助（`JavaIdeaFeatures` / `InlayHintProvider` / `SemanticTokensCollector` / `ClassParameterNameReader`）**
  * `hover`：完整签名、泛型边界、格式化 Javadoc、独立 `Hover.range`（防同名符号黏滞）、`@Scheduled`/`@Cron` Cron 表达式可读解析
  * `signatureHelp`：重载匹配与 `activeParameter` 高亮，缺失 `-parameters` 时从字节码 `LocalVariableTable` 还原参数名
  * `semanticTokens/full`：区分包/类/接口/枚举/注解/静态成员/构造器/参数/局部变量
  * `inlayHint`：支持 `literals` / `all` / `none` 模式的参数名提示
  * `documentHighlight`（Read/Write）、`selectionRange`、`foldingRange`
  * `codeLens`：`main` 方法签名校验与 Run/Debug 入口、JUnit `@Test` 类与方法 Run/Debug 入口
* **重构、快速修复与格式化**
  * `CodeActionProvider`：缺失类自动导入（遵守 Scope 隔离）、实现未实现方法骨架、提取局部变量
  * `JavaImportManager`：`source.organizeImports`（去未使用导入、分组排序、保留静态导入/注解与 Java 25 `import module`）
  * `prepareRename` / `rename`：跨文件与跨模块重命名，拒绝关键字/字面量/只读 JAR
  * `JavaMoveRefactor`：文件移动后的包声明与跨文件导入同步（保留 `import module`）
  * `JavaCodeFormatter` / `IdeaJavaFormatter`：基于 `palantir-java-format`，支持 `palantir` / `idea` / `aosp` / `google` 预设与缩进/Tab/Javadoc/整理导入配置热更新
* **DAP 调试与热重载（`KbJavaDebugServer` / `KbJdiEvaluationProvider` / `KbDebugCompletionsProvider` / `KbHotCodeReplaceProvider`）**
  * 会话与兼容性：回环 TCP DAP 服务、`launch` 与 `attach`、兼容 JDK 8（不传 `includevirtualthreads`）至 JDK 25、源码与反编译 `.class` 行号映射断点
  * 表达式与补全：`KbJdiEvaluationProvider`（in-process `javac` AST 解析 + JDI 求值，支持 Debug Console/Watch/Hover/条件断点/Logpoint/`toString()`）、`KbDebugCompletionsProvider`（调试控制台补全）
  * 热重载：`KbHotCodeReplaceProvider`（JDWP `redefineClasses`，区分成功/结构不兼容失败）
  * 控制台堆栈增强：`StackTraceEnrichingOutputStream` 拦截 DAP `output` 事件，解析 Java/Kotlin 堆栈帧（含模块前缀与 Logback `~[xxx.jar:ver]` 提示）并注入 `source` + `line`；`resolveTypeSourceUri` 支持工作区源码、内部类 `$`、Kotlin `*Kt`、运行时 JAR 精确查找、Logback 缩写包名匹配

---

## 三、Kotlin & KTS 语言智能（`server/kb-kotlin-core` + `server/kb-kotlin-k2`）

* **K2 Analysis API 独立封装层（`kb-kotlin-k2`）**
  * `K2AnalysisFacade.kt`：基于 Kotlin 2.5 K2 Analysis API Standalone 的会话构建、增量缓存与内存未保存 Java/Kotlin 同步
  * 工作区模型：`K2WorkspaceSpecBuilder`、`K2WorkspaceSpec`、`K2ModuleSpec`、`K2ScriptSpec`（按模块传递 Kotlin 语言版本、KSP 生成源码根、脚本模板）
  * 语义结果载体：`K2Diagnostic`、`K2ScopeCandidate`、`K2HoverInfo`、`K2DefinitionResult`、`K2SignatureHelp`、`K2InlayHint`、`K2SemanticToken`、`K2CallHierarchyEdge`、`K2TypeHierarchyNode`、`K2OrganizeImportsResult`、`K2AbstractMembersResult`、`K2JavaStub`、`K2ResolvedSymbol`
* **Kotlin LSP 核心（`kb-kotlin-core`）**
  * 插件与生命周期：`KotlinLanguagePlugin`（进程内惰性激活、响应 `onRecheckWorkspace` 与 `trimMemory`）、`KbKotlinLanguageServer`、`KbKotlinTextDocumentService`、`KbKotlinWorkspaceService`、`KotlinCompilerEngine`
  * 跨语言双向互操作：`KotlinJavaStubGenerator`（将未编译 `.kt` 实时合成 Java Stub 供 Java 侧零报错调用与跳转）、`KotlinCrossLanguageResolver`（Kotlin ↔ Java 双向定义、引用、实现查找）
  * 索引与双态反编译：`KotlinGlobalIndex`、`KotlinJarSourceResolver`（`kb-kt-jar://` 虚拟文档、多文件 Facade `@file:JvmMultifileClass` 定位）、`KotlinMetadataStubRenderer`（解析 `@kotlin.Metadata` 渲染 Kotlin Stub 视图）
  * 代码补全：限定 `import` 补全（含 `kotlin.math.min/max` 多文件 Facade 与项目包）、成员/伴生/扩展函数补全、`:` 类型位补全、裸顶层函数自动导入、`KotlinPostfixProvider`（`.sout`/`.val`/`.var`/`.if`/`.null`/`.notnull`/`.for`/`.return`）
  * 诊断、阅读辅助与重构：人类可读诊断文案、同步期抑制、重载列表 Hover、带 `originSelectionRange` 的 `LocationLink`、语义高亮、`KotlinInlayHintProvider`（参数名 + 隐式类型）、`KotlinCodeActionProvider`（自动导入/实现抽象成员/整理导入）、`KotlinIdeaFeatures`（`main()` 与 JUnit `@Test` CodeLens）、`prepareRename`/`rename`、`KotlinMoveRefactor`、代码格式化
  * Gradle KTS 专项（`GradleKtsScriptManager`）：消费 `kotlinDslScripts` 类路径与模板解析 `settings.gradle.kts`/`build.gradle.kts`；未就绪脚本诚实门控不乱报假错

---

## 四、Gradle BSP 与脚本支持（`server/kb-plugin-gradle` + `extensions/kb-gradle`）

* **后端模型采集与 Groovy 分析（`kb-plugin-gradle`）**
  * `GradleProjectImporter` + `KbImportBuildAction` + `kb-init.gradle`：
    * `KbProjectJsonModel`：单次抓取多模块源码集（Java/Kotlin/资源/生成源码）、输出目录、依赖树、四态 Classpath、模块级 Java/Kotlin 语言版本、任务分组列表
    * `KbScriptClasspathModel`：采集 `buildscript` 与已应用插件 JAR 供 `.gradle.kts` 与 Groovy 分析使用
    * 噪声 Configuration 过滤（`jacoco`/`checkstyle`/`spotbugs`/`pmd`/`detekt`/`ktlint` 等）
    * 高级形态：Composite Build（`includeBuild`）、`buildSrc`、Version Catalog（`gradle/libs.versions.toml`）、AGP Android 模块（`application`/`library`、主 Variant 过滤、`BuildConfig`/`R`/ViewBinding/KSP/KAPT 生成目录）
    * `LocalSourcesLocator`：扫描本地 Gradle 缓存挂载 `-sources.jar`
  * `GroovyScriptAnalyzer`：基于 Apache Groovy AST 静态分析 `build.gradle`/`settings.gradle`/`init.gradle`，产出语法诊断、块上下文、依赖坐标与 `include(...)` 子模块位置
  * `GradleServerImpl` / `Main`：BSP RPC 服务与 `kb/health`（`0.3.0`）
* **前端 Gradle 扩展（`extensions/kb-gradle`）**
  * `extension.ts`：项目发现（含 `kb.gradle.projectPaths` 嵌套子目录）、Link/Ignore/Unignore、Download Sources、Toggle Skip Tests（`-x test`）、Gradle 项目属性（`kb.gradle.properties` → `-P`）、单项目作用域保存自动同步、与 `kb-java` WorkspaceBus 推送、原生 `TaskProvider`（`type: "kb-gradle"`，`build`/`assemble`/`test`/`clean`）
  * `gradleTreeProvider.ts`：4 态侧边栏容错（正常/同步中/LKG 降级/解析失败）、IDEA 风格根项目树（主标题为 `rootProject.name`，副标题为项目目录名且不含冗余 `Gradle` 字样，下挂 `Tasks` / `Dependencies` / `Source Roots` 与子模块）、全部折叠与打开构建脚本
  * `gradleRunner.ts`：
    * 任务运行与调试（`Run/Debug Gradle Task`、`Execute Gradle Task...`、`Stop Running Gradle Build`、离线切换 `--offline`）
    * 暴露扩展 API（`prepareMainLaunch` / `prepareTestLaunch` / `compileForHotReload`），通过动态 init-script 注入 `JavaExec` / `test --tests` 委托执行与 JDWP 端口注入
  * `gradleScriptIntellisense.ts` + `gradle-groovy.tmLanguage.json`：`gradle-groovy` 语法高亮、块上下文补全（`plugins`/`dependencies`/`repositories`/`android` 等）、Hover 文档、大纲、Gradle Groovy/KTS 子模块 `include(":sub")` 跳转

---

## 五、Maven BSP 与 POM 支持（`server/kb-plugin-maven` + `server/kb-maven-worker` + `extensions/kb-maven`）

* **独立隔离 Worker（`kb-maven-worker`）**
  * `MavenCliRunner` / `MavenHomeResolver`：独立进程运行真实 Maven，自动发现 `mvnw` 或自定义 `mavenHome`/`javaHome`
  * `EffectivePomParser`：解析 Effective POM（属性替换、父 POM 合并、Profile 激活、模块级 `maven.compiler.release`/`source`/`target` 与 `--enable-preview` 提取）
  * `LifecycleDescriptorReader`：提取模块内置 Phase 与插件 Goal 元数据
* **后端导入与服务（`kb-plugin-maven`）**
  * `MavenProjectImporter`：多模块 Reactor 依赖图、四态 Scope 严格拆分、传递 `system` JAR 保留、生成源码与 APT 路径采集、已删除的 `activeProfiles` 自动过滤、本地 `-sources.jar` 关联
  * `MavenSettingsParser`：解析 `settings.xml`、自定义本地仓库、镜像与仓库列表
  * `MavenWorkerClient` / `MavenServerImpl` / `Main`：Worker 进程管理、BSP RPC 与 `kb/health`（`0.3.0`）
* **前端 Maven 扩展（`extensions/kb-maven`）**
  * `extension.ts`：自动发现与 `kb.maven.projectPaths` / `kb.maven.ignoredProjects`、Link/Ignore/Unignore、单项目作用域保存同步、Profile 切换、离线 `-o` / 跳过测试 `-DskipTests`、前后置构建钩子（`beforeBuildGoals`/`afterBuildGoals`）、Download Sources、Generate Sources、Show Effective POM、Analyze Dependencies、Dependency Graph、Create Maven Goal Task、原生 `TaskProvider`（`type: "kb-maven"`，`compile`/`package`/`test`/`clean`）、`prepareTestLaunch` / `compileForHotReload` 扩展 API
  * `mavenTreeProvider.ts`：4 态侧边栏容错、IDEA 风格根项目树（主标题为根模块名，副标题为项目目录名且不含冗余 `Maven` 字样，下挂 `Lifecycle` / `Plugins` / `Dependencies` / `Profiles` / `Repositories` 与子模块）、按目录分组、基础/全量 Phase 切换
  * `pomIntellisense.ts`：`pom.xml` 中 `${xx.version}` 递归父 POM 属性继承解析、内置属性与补全、Hover 展开值、`<module>` 子模块跳转

---

## 六、前端统一语言与调试扩展（`extensions/kb-java` + `extensions/packages/workspace-protocol`）

* **共享协议包（`extensions/packages/workspace-protocol`）**
  * `index.ts`：前后端 TypeScript 类型定义与 WorkspaceBus 契约
  * `backendRuntime.ts`：Java/Gradle/Maven 后端发行包定位与 JDK 运行时解析
  * `processUtil.ts`：跨平台安全子进程启动（`spawnOwnedProcess` / `killProcessTreeAndWait`）、Windows `.cmd`/`.bat` 参数安全转义与控制字符拒绝
* **核心扩展（`extensions/kb-java`）**
  * **LSP 客户端与总线（`extension.ts` / `workspaceBus.ts` / `api.ts`）**
    * 启动与管理 `kb-jvm-server`，按需激活（空工作区不提前拉起）
    * 暴露 API v2 `WorkspaceBus`（按 `buildTool::projectRoot` 粘性快照缓存、回放、过滤、清空）
    * 虚拟文档提供器（`kb-jar` / `kb-class` / `kb-kt-jar`）与自动语言模式判定、`.class` 右键 `Open Decompiled Java`
    * 公共类名变更自动重命名 `.java` 文件（`kb.java.autoRenameFileOnPublicClassChange`）、新建空 `.java` 自动插入 `package` + `public class` 骨架（`kb.java.autoScaffoldNewFile`）、状态栏菜单（`kb.java.showStatusMenu`）、Inlay Hints 模式切换（`kb.java.toggleInlayHintsMode`）
  * **视图与资源浏览**
    * `javaProjectsProvider.ts`：IDEA 风格 `Java Projects` 视图、文件增删实时刷新、编辑器回定位（`kb.java.revealInJavaProjects`）
    * `externalLibrariesProvider.ts` + `jarArchive.ts`：`External Libraries` 视图、原生 ZIP 目录读取与单子包路径压缩、class/interface/enum/record/annotation/Kotlin 图标分类、JDK 8 `rt.jar` 与 JDK 9+ `jrt:/` 模块浏览、多项目切换（`kb.java.switchDependencyProject`）、打开条目（`kb.java.openLibraryEntry`）、按虚拟 URI 或 JAR 文件名（`resolveRevealJarByFileName`）精确定位展开
    * `testExplorer.ts`：原生 VS Code `TestController`、工作区同步与保存测试文件自动刷新、支持单测与整类 Run/Debug
  * **运行、调试与热重载**
    * `launchClasspaths.ts`：Maven 多模块启动类路径隔离与 `test-classes` 优先排序；支持 `launch.json` 中 `classPaths` 的 `"$Auto"` 合并与显式覆盖策略
    * `standaloneLaunch.ts`：单文件 `.java`/`.kt` 源码根解析、`kb.java.referencedLibraries`（含 glob）解析、前置 `javac`/`kotlinc` 编译与运行调试
    * `gradleLaunch.ts`（`GradleLaunchSessionAdapter`）：
      * Gradle Main/Test 与 Maven Test 委托启动与 JDWP 自动 Attach
      * DAP 原生 `supportsRestartRequest` 两步式重启（先并行等待旧进程树与子会话彻底退出，再回调生成新端口/新 initScript 原地重启）
      * 子会话独立 `Separate` Debug Console + 父会话 `evaluate`/`completions` 转发
      * `integratedTerminal` 报错/崩溃保留终端不闪退、同目标空闲复用（`activeOwner` 动态路由 stdin/`Ctrl+C`）、多会话并发自动隔离
      * Debug Console 堆栈行缓冲与 `source`/`line` 注入
    * `hotCodeReplace.ts`：支持 `auto`（保存防抖）/ `manual`（`kb.java.hotCodeReplace`）/ `never` 三模式；空闲或 `noDebug` 静默；支持 Maven/Gradle/Kotlin 路由编译与 JDWP 重定义；失败按 `kb.java.debug.hotCodeReplace.onFailure`（`prompt`/`restart`）弹窗提供重启或查看输出
  * **终端与控制台链接跳转（`consoleLinks.ts`）**
    * 堆栈三段可点击：全路径类名方法（如 `io.netty...ThreadExecutorMap$2.run`）→ 源码/反编译指定行、`File.java:line`/`File.kt:line` → 指定行、尾部 `~[xxx.jar:ver]` 或独立 `.jar` → 定位展开 External Libraries
    * 日志类名跳转：全限定类名与 Logback/SLF4J 缩写包名（如 `c.e.s.OrderService`）跳转工作区源码或反编译 `kb-jar://`
    * 裸本地地址跳转：`localhost:8080/...`、`127.0.0.1:8080`、`0.0.0.0:8080` 自动补 `http://` 外部打开

---

## 七、质量验证与打包发布体系（`test-fixtures/` + `extensions/scripts/` + 根目录脚本）

* **Layer 1 服务端单测**（`server/` → `./gradlew test`）：8 模块共 241+ JUnit 用例（含 Group A–H LSP 规格、Java 25、Maven/Gradle 导入、DAP/HCR/堆栈增强）
* **Layer 1 扩展单测与契约**（`extensions/` → `npm test`）：`test:process-util`、`test:launch-plan`（含两步式重启与复用终端）、`test:workspace-bus`、`test:external-libraries`、`test:hcr`、`test:console-links`、`test:contracts`（9 项扩展契约）
* **Layer 1 全栈声明式质量矩阵**（`extensions/` → `npm run test:matrix`）：10 项规格覆盖 Java 8/11/17/21/25、Kotlin K1–K5、BSP 多模块混合 Java 8/21 版本同步
* **Layer 1 三扩展接线与 `--stdio` E2E**（`extensions/` → `npm run test:e2e`）：T7.1–T7.4 全链路验证
* **Layer 2 真实 VS Code Extension Host 集成测试**（`extensions/` → `npm run test:vscode-host`）：Maven 多模块（`F1`）与 Gradle Java/Kotlin 混编（`F4`）双真实宿主场景
* **打包与安装**：`extensions/scripts/package-vsix.mjs`（构建并打包 `kb-java`/`kb-gradle`/`kb-maven` 三个 VSIX）、`install.sh` / `install.ps1`、`.github/workflows/release.yml`（GitHub Release + Marketplace OIDC + Open VSX 自动发布）

---

## 八、对标 IntelliJ IDEA Community 演进规划与边界

本章记录尚未落地的 **IDEA Community** 对标规划项及明确排除边界，避免与第一至七章的已落地能力混淆。详细规格条款见 [docs/module-capabilities.md §5](module-capabilities.md#5-对标-idea-community-规划能力规格-规划中)。

### 8.1 规划中能力（`📋 规划中`）

* **Java 代码生成与重构**
  * Generate 代码生成：构造器、Getter/Setter、`equals`/`hashCode`、`toString`、Override Methods
  * 核心提取与内联重构：Extract Method / Constant / Field、Inline Variable / Method
  * 快捷变换：匿名类 ↔ Lambda 互转、Surround With（`try/catch`、`if`、`synchronized`）
  * 重型结构重构：Change Method Signature、Safe Delete、Extract Interface / Superclass、Pull Members Up / Push Members Down
* **Java 静态检查、DFA、进阶补全与视觉提示**
  * 轻量高价值静态检查 + QuickFix：未关闭资源（`try-with-resources`）、`==` 比较字符串/包装类、未使用私有成员/参数、简化 Lambda / Method Reference
  * 重型数据流分析（DFA）：空指针路径追踪、`@Nullable` / `@NotNull` 数据流分析
  * 进阶补全与编辑：Smart Type Completion（`Ctrl+Shift+Space`）、Javadoc `/**` 自动骨架生成、Live Templates
  * 更多视觉提示与装订线导航：链式调用类型提示、`var` / Lambda 参数与返回类型 Inlay Hints、装订线覆写/实现箭头（Gutter Icons）
  * 高级查询与语言注入：Find Usages 按 Read/Write/Import/Test 分组、Bytecode 查看器、字符串语言注入（SQL / Regex / JSON）
* **调试增强（DAP）**
  * 异常断点（Exception Breakpoints）与字段观察点（Field Watchpoints）
  * Drop Frame（回退栈帧）与多行代码块求值
  * 高级运行诊断：Thread Dump 视图、异步调用栈（Async Stack Traces）
* **BSP（Maven / Gradle）协议与工具链增强**
  * 标准 Build Server Protocol：从当前私有轻量 JSON-RPC 演进为标准 BSP（`build/initialize`、`workspace/buildTargets`、`buildTarget/compile`、`buildTarget/test` 等）
  * Gradle 高级模型：SourceSet 粒度隔离（`testFixtures` / 自定义 SourceSet）+ 排除工作区 `PROJECT` 依赖的 `build/libs/*.jar`（优先消费 `classesDirs` + `resourcesDir`）
  * Gradle 工具窗口对等补齐：依赖冲突分析 / 依赖图（对齐 Maven）+ Android Build Variant 切换 UI
  * Gradle Configuration Cache 兼容：移除导入期强制 `--no-configuration-cache`
  * Maven 进阶：`pom.xml` 本地/远程仓库坐标与版本补全 + 按 `<modules>` 严格父子层级嵌套展示

### 8.2 明确不做边界（`🚫 明确不做` / Out of Scope）

* **Kotlin + Maven（`kotlin-maven-plugin`）**：在 Maven 目录中意外打开 `.kt` 文件时按裸单文件降级，保证不崩溃。
* **代码覆盖率（JaCoCo Test Coverage）**：不纳入编辑器覆盖率高亮与报告视图范围。
* **框架专项智能（IDEA Ultimate 生态）**：Spring Boot Bean 图/配置联动、MyBatis Mapper ↔ XML / SQL 双向跳转与校验等不纳入本平台范围，留给独立生态扩展。
