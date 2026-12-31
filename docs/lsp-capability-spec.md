# KB Lang Platform — LSP 功能规格与完成度追踪文档

本文档定义 `kb-lang-platform`（统一单 JVM 语言服务端 `kb-jvm-server` [内置 Java `kb-semantic-core` + Kotlin `kb-kotlin-core`]、Maven/Gradle 导入器，以及前端 3 个 VS Code 扩展：`kb-java` / `kb-maven` / `kb-gradle`）的完整预期能力、验收标准与自动化测试覆盖情况。

> **状态约定**：
> - `✅ 已完成`：生产代码与专项自动化测试均已落地
> - `🟡 部分完成`：已有基础能力或冒烟测试，待补全边界场景与专项测试
> - `⬜ 待开始`：尚未开始专项实现与测试

---

## 总进度看板

| 分组 | 主题 | 总项数 | 代码完成 | 专项测试完成 | 组完成度 |
| :--- | :--- | :---: | :---: | :---: | :---: |
| **A** | 构建模型、依赖与工作区隔离（Maven / Gradle） | 6 | 6 / 6 | 6 / 6 | **100%** |
| **B** | LSP 协议层、文档同步与编码边界 | 5 | 5 / 5 | 5 / 5 | **100%** |
| **C** | 代码补全（`textDocument/completion`） | 11 | 11 / 11 | 11 / 11 | **100%** |
| **D** | 诊断（`publishDiagnostics`） | 4 | 4 / 4 | 4 / 4 | **100%** |
| **E** | 导航、引用与层级 | 7 | 7 / 7 | 7 / 7 | **100%** |
| **F** | 阅读辅助与视觉语义 | 5 | 5 / 5 | 5 / 5 | **100%** |
| **G** | 重构、快速修复与格式化 | 4 | 4 / 4 | 4 / 4 | **100%** |
| **H** | 运行、调试与 VS Code 扩展侧体验 | 3 | 3 / 3 | 3 / 3 | **100%** |
| **合计** | **全量能力规格** | **45** | **45 / 45** | **45 / 45** | **100%** |

---

## A. 构建模型、依赖与工作区隔离（Maven / Gradle） — 100% (6/6)

| 编号 | 优先级 | 功能项 | 预期行为与验收标准 | 状态 | 关联实现与测试 |
| :--- | :---: | :--- | :--- | :---: | :--- |
| **A1** | P0 | 多模块依赖图识别 | 同时识别 Gradle（`groupId="project"`）与 Maven（真实 `groupId:artifactId` reactor 兄弟模块），并递归遍历 `DependencyInfo.children` 识别经由外部 POM/starter 传递引入的 reactor 模块。 | ✅ 已完成 | `WorkspaceIndex.java`, `KotlinCompilerEngine.java`, `GroupAWorkspaceAndScopeSpecTest#a1_*`, `GroupAKotlinBuildModelSpecTest#a1_*` |
| **A2** | P0 | Scope 严格隔离 | Maven/Gradle 区分 `compile`/`runtime`/`testCompile`/`testRuntime`；`main` 仅可见 `compile` 依赖与本/依赖模块 `main` 源码，严禁可见 `test` 源码或 `testCompile` 依赖；`test` 可见 `main`+`test`+`testCompile`；运行/调试组装 `runtime`/`testRuntime`。 | ✅ 已完成 | `MavenProjectImporter.java`, `WorkspaceIndex.java`, `MavenProjectImporterTest#separatesCompileRuntimeAndTestScopesIntoDistinctClasspaths`, `GroupAWorkspaceAndScopeSpecTest#a2_*` |
| **A3** | P0 | 无关模块隔离 | 工作区内未被当前模块依赖的兄弟模块，在诊断、类补全、注解补全、QuickFix 自动导入与跳转中均不可见。 | ✅ 已完成 | `GlobalClassIndex.java`, `JavaCompilerEngine.java`, `CodeActionProvider.java`, `GroupAWorkspaceAndScopeSpecTest#a3_*` |
| **A4** | P0 | 生成源码与 APT / Lombok | `generatedSourceRoots`/`testGeneratedSourceRoots`（含标准 Maven/Gradle 目录回退）自动纳入源码路径与类索引；`collectAnnotationProcessorPath` 同步扫描 `annotationProcessorPath` 与 `classpath` 中的 Lombok/APT JAR。 | ✅ 已完成 | `WorkspaceIndex.java`, `GlobalClassIndex.java`, `GroupAWorkspaceAndScopeSpecTest#a4_*` |
| **A5** | P1 | Gradle KTS & Groovy DSL | KTS 跳转支持 JAR 顶层/扩展函数（`JvmPackagePartSource`）及继承链非 `public` 属性访问器；`kb-gradle` 新增 Groovy DSL（`*.gradle` / `build.gradle` / `settings.gradle`）TextMate 语法高亮与 Groovy 风格 DSL 补全/悬浮。 | ✅ 已完成 | `KotlinCompilerEngine.java`, `extensions/kb-gradle/package.json`, `syntaxes/gradle-groovy.tmLanguage.json`, `gradleScriptIntellisense.ts` |
| **A6** | P1 | 工作区热更新与缓存 | `kb/updateWorkspace` / `removeWorkspace` / `recheckWorkspace` / `didChangeWatchedFiles` 触发后，`sessionCache`、`completionSessionCache`、`virtualSessionCache`、`jarIsLombokProcessorCache` 与 `workspaceFileManagers` 全部正确清理重建。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GroupAWorkspaceAndScopeSpecTest#a6_*` |

---

## B. LSP 协议层、文档同步与编码边界 — 100% (5/5)

| 编号 | 优先级 | 功能项 | 预期行为与验收标准 | 状态 | 关联实现与测试 |
| :--- | :---: | :--- | :--- | :---: | :--- |
| **B1** | P0 | `--stdio` 传输纯净 | 所有日志严格输出至 `System.err`，`System.out` 仅含合法 JSON-RPC 帧；`initialize`/`shutdown`/`exit` 合规。 | ✅ 已完成 | `RpcServerRunner.java`, `GroupBProtocolAndSyncSpecTest#b1_*`, `GroupBKotlinProtocolAndSyncSpecTest#b1_*` |
| **B2** | P0 | 增量与全量文档同步 | `didOpen`/`didChange`（增量 Range 与全量替换）/`didSave`/`didClose` 原子维护内存缓冲，关闭后回退磁盘内容。 | ✅ 已完成 | `JavaCompilerEngine.java`, `KotlinCompilerEngine.java`, `GroupBProtocolAndSyncSpecTest#b2_*`, `GroupBKotlinProtocolAndSyncSpecTest#b2_b3_*` |
| **B3** | P0 | UTF-16 与 CRLF 偏移 | 包含中文、Emoji（UTF-16 代理对）与 Windows `\r\n` 换行的文件，所有 `Position`/`Range` 精确无偏移。 | ✅ 已完成 | `JavaCompilerEngine.java`, `KotlinCompilerEngine.java`, `GroupBProtocolAndSyncSpecTest#b3_*`, `GroupBKotlinProtocolAndSyncSpecTest#b2_b3_*` |
| **B4** | P1 | 并发、防抖与取消 | 高频敲字连续 `didChange` 线程安全；Java/Kotlin 服务端均接入 `CompletableFutures.computeAsync` 支持 `$/cancelRequest`。 | ✅ 已完成 | `KbJavaTextDocumentService.java`, `KbKotlinTextDocumentService.java`, `GroupBProtocolAndSyncSpecTest#b4_*` |
| **B5** | P1 | 同步期诊断抑制 | Java/Kotlin 均支持 `kb/syncStatus`（`syncing=true` 清空并抑制假红线，`syncing=false` 或 `updateWorkspace` 自动重检）。 | ✅ 已完成 | `KbJavaLanguageServer.java`, `KbKotlinLanguageServer.java`, `JavaCompilerEngine.java`, `GroupBProtocolAndSyncSpecTest#b5_*` |

---

## C. 代码补全（`textDocument/completion`） — 100% (11/11)

| 编号 | 优先级 | 功能项 | 预期行为与验收标准 | 状态 | 关联实现与测试 |
| :--- | :---: | :--- | :--- | :---: | :--- |
| **C1** | P0 | 全源类补全不互斥 | 同时返回本模块 + 兄弟模块 + 生成源码 + 依赖 JAR + JDK 类，工作区命中绝不屏蔽 JAR/JDK。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GlobalClassIndex.java`, `GroupCCompletionSpecTest#c1_c2_*` |
| **C2** | P0 | 排序与模块隔离 | 按同包 > 本模块 > 依赖模块 > `java.lang/util` > JAR > JDK 排序；严格隔离无关模块与越界 Scope。 | ✅ 已完成 | `GlobalClassIndex.java`, `GroupCCompletionSpecTest#c1_c2_*` |
| **C3** | P0 | 自动导入（IDEA 排序）与冲突处理 | 选中非同包类按 IntelliJ IDEA 默认分组与字典序（其他非静态 → 空行 → `javax.*` 紧接 `java.*` → 空行 → `static`）生成 `import`；同名导入冲突时插入 FQN 且不破坏已有导入。 | ✅ 已完成 | `JavaImportManager.java`, `JavaCompilerEngine.java`, `GroupCCompletionSpecTest#c3_*`, `VsCodeInteractionContractTest#contract8_*` |
| **C4** | P0 | 空前缀 `Ctrl+Space` | 光标前无输入直接按 `Ctrl+Space`，返回作用域变量/字段/方法/类型/关键字及可见项目/JDK 候选，不返回空列表。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GroupCCompletionSpecTest#c4_*` |
| **C5** | P0 | 成员补全（`.` 触发） | 支持实例/静态/继承/泛型成员与精确 `textEdit` 替换范围。 | ✅ 已完成 | `JavaCompilerEngine.java`, `KotlinCompilerEngine.java`, `GroupCCompletionSpecTest#c5_c6_*`, `GroupCKotlinCompletionSpecTest#c5_c6_c9_*` |
| **C6** | P0 | 未保存兄弟文件实时可见 | 跨模块修改某类方法（未保存磁盘），另一模块敲 `.` 立即补全出新方法。 | ✅ 已完成 | `JavaCompilerEngine.java`, `KotlinCompilerEngine.java`, `GroupCCompletionSpecTest#c5_c6_*`, `GroupCKotlinCompletionSpecTest#c5_c6_c9_*` |
| **C7** | P0 | 残缺语法容错 | 缺分号、括号未闭合、链式调用（`list.stream().map(u -> u.`）等半成品代码自动补齐闭合括号并稳定推导接收者。 | ✅ 已完成 | `JavaCompilerEngine.java` (`countUnclosedParens`), `GroupCCompletionSpecTest#c7_c8_*` |
| **C8** | P1 | 模糊容错与增量刷新 | 成员补全支持单字拼写容错（如 `pringln` -> `println`）；正确返回 `isIncomplete` 与 `filterText`。 | ✅ 已完成 | `JavaCompilerEngine.java`, `KbJavaTextDocumentService.java`, `GroupCCompletionSpecTest#c7_c8_*` |
| **C9** | P1 | 场景化补全 | `@` 注解、`new ` 构造器、变量名推荐、Postfix、Kotlin `:` 类型位与 `.gradle.kts` 隐式接收者。 | ✅ 已完成 | `JavaCompilerEngine.java`, `VariableNameSuggester.java`, `PostfixCompletionProvider.java`, `GroupCCompletionSpecTest#c9_*`, `GroupCKotlinCompletionSpecTest#c5_c6_c9_*` |
| **C10** | P2 | 静态导入与重写方法 | 显式与通配符 `import static` 成员补全；类体中输入父类方法名自动生成 `@Override` 方法骨架 snippet。 | ✅ 已完成 | `JavaCompilerEngine.java` (`addStaticImportCompletions`, `addOverrideMethodCompletions`), `GroupCCompletionSpecTest#c10_*` |
| **C11** | P0 | 类声明防自导入与无效类型门控 | `class`/`interface`/`@interface`/`enum`/`record` 声明名位置绝不触发自导入或跨包同名导入；前置类型不存在时按补全返回空列表，禁止伪造小写驼峰变量名。 | ✅ 已完成 | `JavaCompilerEngine.java`, `VariableNameSuggester.java`, `VsCodeInteractionContractTest#contract9_*` |

---

## D. 诊断（`publishDiagnostics`） — 100% (4/4)

| 编号 | 优先级 | 功能项 | 预期行为与验收标准 | 状态 | 关联实现与测试 |
| :--- | :---: | :--- | :--- | :---: | :--- |
| **D1** | P0 | 跨模块零假报错 | 引用直接/传递兄弟模块、生成源码、Lombok、第三方 JAR、JDK 的合法文件 Error 数为 0。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GroupDDiagnosticsSpecTest#d1_*` |
| **D2** | P0 | 真实错误精准定位 | 语法错、未解析符号、类型不匹配、无关模块与越界 Scope 均报 Error，Range 覆盖完整标识符。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GroupDDiagnosticsSpecTest#d2_*` |
| **D3** | P0 | Kotlin 语义诊断对齐 | Kotlin 跨模块类型检查、未解析引用、参数不匹配与 Java 同等级别准确，同步期不误报。 | ✅ 已完成 | `KotlinCompilerEngine.java`, `GroupDKotlinDiagnosticsSpecTest#d3_*` |
| **D4** | P1 | 无用/重复/冗余导入检测 | 检测未使用的显式导入、重复导入、同包顶层类冗余导入及 `java.lang` 冗余导入，输出 `Warning` + `DiagnosticTag.Unnecessary`（置灰标黄），同时识别 Javadoc `{@link}`/`@see`/`@throws` 引用避免误报。 | ✅ 已完成 | `JavaImportManager.java`, `JavaCompilerEngine.java`, `VsCodeInteractionContractTest#contract8_*` |

---

## E. 导航、引用与层级 — 100% (7/7)

| 编号 | 优先级 | 功能项 | 预期行为与验收标准 | 状态 | 关联实现与测试 |
| :--- | :---: | :--- | :--- | :---: | :--- |
| **E1** | P0 | `definition` 全目标跳转 | 同文件、同模块、兄弟/传递模块、生成源码、`-sources.jar`、无源码 JAR 反编译、JDK、构造器、重载消歧。 | ✅ 已完成 | `JavaCompilerEngine.java`, `KotlinCompilerEngine.java`, `GroupENavigationSpecTest#e1_e2_*`, `GroupEKotlinNavigationSpecTest#e1_e3_e4_e5_*` |
| **E2** | P1 | 虚拟文档二次导航 | 在 `kb-jar://` 反编译或源码 JAR 虚拟文档中继续点击符号可正常跳转、Hover 与大纲。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GroupENavigationSpecTest#e1_e2_*` |
| **E3** | P1 | `typeDefinition` | 变量/参数/字段/表达式跳转到声明类型（跨模块/JAR 均有效）。 | ✅ 已完成 | `JavaIdeaFeatures.java`, `KotlinIdeaFeatures.java`, `GroupENavigationSpecTest#e3_e4_e5_*`, `GroupEKotlinNavigationSpecTest#e1_e3_e4_e5_*` |
| **E4** | P1 | `implementation` | 接口/抽象类及方法列出跨模块所有实现类与覆写方法（Java & Kotlin 均支持类与方法）。 | ✅ 已完成 | `JavaCompilerEngine.java`, `KotlinCompilerEngine.java`, `GroupENavigationSpecTest#e3_e4_e5_*`, `GroupEKotlinNavigationSpecTest#e1_e3_e4_e5_*` |
| **E5** | P1 | `references` | 跨文件/跨模块查找引用；支持 `includeDeclaration` 与接口-实现多态引用。 | ✅ 已完成 | `JavaCompilerEngine.java` (`matchesReferenceTarget`), `KotlinCompilerEngine.java`, `GroupENavigationSpecTest#e3_e4_e5_*`, `GroupEKotlinNavigationSpecTest#e1_e3_e4_e5_*` |
| **E6** | P1 | `documentSymbol` & `workspace/symbol` | 文件大纲嵌套结构完整；全局符号搜索支持模糊/子串匹配。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GlobalClassIndex.java`, `GroupENavigationSpecTest#e6_e7_*` |
| **E7** | P2 | `callHierarchy` & `typeHierarchy` | 基于多文件会话准确返回跨文件/跨模块 `incomingCalls`/`outgoingCalls` 与 `supertypes`/`subtypes`。 | ✅ 已完成 | `JavaIdeaFeatures.java`, `JavaCompilerEngine.java` (`openMultiFileSession`), `GroupENavigationSpecTest#e6_e7_*` |

---

## F. 阅读辅助与视觉语义 — 100% (5/5)

| 编号 | 优先级 | 功能项 | 预期行为与验收标准 | 状态 | 关联实现与测试 |
| :--- | :---: | :--- | :--- | :---: | :--- |
| **F1** | P0 | `hover` | 显示完整类型/方法签名与 Javadoc/KDoc；无源码 JAR 避免阻塞式全量反编译。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GroupFReadingAidsSpecTest#f1_f2_*` |
| **F2** | P1 | `signatureHelp` | 重载匹配与 `activeParameter` 切换；无 `-parameters` JAR 从 `LocalVariableTable` 恢复真实参数名。 | ✅ 已完成 | `JavaCompilerEngine.java`, `ClassParameterNameReader.java`, `GroupFReadingAidsSpecTest#f1_f2_*` |
| **F3** | P1 | `semanticTokens/full` | 合法 5 元组编码；区分包/类/接口/枚举/注解/静态成员/构造器；未解析符号不得误标静态类。 | ✅ 已完成 | `SemanticTokensCollector.java`, `GroupFReadingAidsSpecTest#f3_f4_*` |
| **F4** | P2 | `inlayHint` | 支持 `literals` / `all` / `none` 三态模式（`literals` 仅字面量与类字面量、`all` 全量并抑制同名噪声、`none` 关闭），不在注解属性等冗余处显示。 | ✅ 已完成 | `InlayHintProvider.java`, `GroupFReadingAidsSpecTest#f3_f4_*` |
| **F5** | P2 | `documentHighlight` / `selectionRange` / `foldingRange` | 区分 `Read`/`Write` 高亮；逐层扩选；导入/注释/类/方法可折叠。 | ✅ 已完成 | `JavaIdeaFeatures.java`, `GroupFReadingAidsSpecTest#f5_*` |

---

## G. 重构、快速修复与格式化 — 100% (4/4)

| 编号 | 优先级 | 功能项 | 预期行为与验收标准 | 状态 | 关联实现与测试 |
| :--- | :---: | :--- | :--- | :---: | :--- |
| **G1** | P0 | `codeAction` QuickFix | 缺失符号自动导入（遵守模块/Scope 隔离与 IDEA 导入排序）、无用导入一键移除（`Remove unused import`）、实现未实现方法、创建局部变量。 | ✅ 已完成 | `CodeActionProvider.java`, `JavaImportManager.java`, `GroupGRefactorSpecTest#g1_g2_*`, `VsCodeInteractionContractTest#contract8_*` |
| **G2** | P1 | `source.organizeImports` | 移除未使用/重复/冗余导入、按 IDEA 默认分组（其他非静态 → 空行 → `javax.*` 紧接 `java.*` → 空行 → `static`）排序、不误删静态导入、注解及 Javadoc 引用。 | ✅ 已完成 | `CodeActionProvider.java`, `JavaImportManager.java`, `GroupGRefactorSpecTest#g1_g2_*` |
| **G3** | P1 | `prepareRename` & `rename` | 拒绝关键字/只读 JAR；支持单文件、跨文件、跨依赖模块同步重命名。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GroupGRefactorSpecTest#g3_*` |
| **G4** | P2 | `formatting` & `rangeFormatting` | 整文件与选区格式化；响应 `didChangeConfiguration` 切换风格配置。 | ✅ 已完成 | `JavaCodeFormatter.java`, `KbJavaWorkspaceService.java`, `GroupGRefactorSpecTest#g4_*` |

---

## H. 运行、调试与 VS Code 扩展侧体验 — 100% (3/3)

| 编号 | 优先级 | 功能项 | 预期行为与验收标准 | 状态 | 关联实现与测试 |
| :--- | :---: | :--- | :--- | :---: | :--- |
| **H1** | P1 | `codeLens` + 增量编译 | `main` 与测试方法展示 Run/Debug CodeLens；`kb/compileWorkspace` 仅重编脏文件。 | ✅ 已完成 | `JavaIdeaFeatures.java`, `JavaCompilerEngine.java`, `GroupHRuntimeAndDebugSpecTest#h1_*` |
| **H2** | P1 | DAP 调试 | 源码与反编译 `.class` 断点命中、单步/变量查看；兼容 JDK 8 / 11 / 17 / 21 / 25+。 | ✅ 已完成 | `KbJavaDebugServer.java`, `KbJavaDebugServerTest.java`, `GroupHRuntimeAndDebugSpecTest#h2_*` |
| **H3** | P1 | 扩展侧项目检测与边窗显隐 | `kb-maven` / `kb-gradle` 视图通过 `kb.maven.hasProjects` / `kb.gradle.hasProjects` 上下文门控，无项目时自动隐藏边窗并监听构建文件增删。 | ✅ 已完成 | `extensions/kb-maven/package.json`, `extensions/kb-maven/src/extension.ts`, `extensions/kb-gradle/package.json`, `extensions/kb-gradle/src/extension.ts`, `GroupHRuntimeAndDebugSpecTest#h3_*` |

---

## 交互体验与导入行为功能契约（`VsCodeInteractionContractTest`）

本节记录从真实编辑器使用痛点沉淀下来的回归契约，每项均由 `server/kb-semantic-core/src/test/java/dev/kblang/semantic/VsCodeInteractionContractTest.java` 强约束：

| 契约编号 | 主题 | 核心契约条款 | 验收测试 |
| :--- | :--- | :--- | :--- |
| **Contract 1** | 增量成员敲字与客户端过滤 | 短前缀不污染无关方法；每一步补全列表在 VS Code 客户端本地过滤下存活；已有 `()` 时不生成 `()()`。 | `contract1_incrementalMemberTypingSurvivesVsCodeFilteringAndAppliesCleanly` |
| **Contract 2** | 并发高频敲字稳定性 | 并发 `didChange` + `completion` 不丢失按键、不泄露内部占位符、不导致服务端缓冲漂移。 | `contract2_concurrentTypingNeverCorruptsServerDocumentOrDropsCompletions` |
| **Contract 3–6** | 粘贴自动导入、Lombok 脏语法与未保存导航 | 粘贴未导入类型精准替换并自动导入；脏语法下 Lombok 不产生级联假报错；未保存修改实时反映在 Hover / SignatureHelp / Definition。 | `contract3_*` – `contract6_*` |
| **Contract 7** | QuickFix 与 Rename 编辑闭环 | 自动导入 QuickFix 与 Rename `WorkspaceEdit` 应用后直接归零 Error。 | `contract7_quickFixImportAndRenameApplyCleanlyToZeroErrors` |
| **Contract 8** | 无用导入识别 + IDEA 导入排序 | 1. 未使用/重复/同包冗余/`java.lang` 冗余导入报 `Warning` + `DiagnosticTag.Unnecessary`，提供 `Remove unused import` 一键修复，且保护 Javadoc 引用。<br>2. 新增导入与 `Organize Imports` 均遵循 IDEA 默认布局：`all other imports` → 空行 → `javax.*` 紧接 `java.*` → 空行 → `import static`（组内字典序）。 | `contract8_unusedImportDiagnosticsAndIdeaImportOrdering` |
| **Contract 9** | 类声明防自导入 + 无效类型零变量补全 | 1. `class`/`interface`/`enum`/`record`/`@interface` 声明名位置及类体内引用本类均绝不生成自导入或跨包同名导入。<br>2. 类型不存在（既非当前文件声明/泛型参数，也不在可见源码/JAR/JDK 索引中）时，按补全返回空列表，禁止伪造小写驼峰变量名。 | `contract9_noSelfImportOnClassDeclarationAndNoVarSuggestionForUnknownType` |
| **Contract 10** | 删除/重命名文件清诊断 + 类名不匹配屏蔽 Lombok 级联报错 | 1. 文件关闭、删除或重命名时立即清空旧 URI 诊断（`publishDiagnostics([])`），并防止后台线程将已关闭文件的过期诊断回推到 Problems 面板。<br>2. 文件重命名导致 `compiler.err.class.public.should.be.in.file` 时，仅报类名与文件名不匹配，屏蔽因 javac 跳过 Lombok APT 产生的级联属性/方法/日志报错。 | `contract10_deletedRenamedFileClearsDiagnosticsAndSuppressesCascadingLombokErrors` |
| **Contract 11** | `package`/类声明文件名补全 + 新建文件骨架 + 改类名同步文件名 | 1. `package ` / `package com.` / 文件顶部 `pac` 根据所属源根自动推导并补全包名。<br>2. 手写 `public class ` / `public c` 根据文件名补全类名与类体骨架且绝不自导入。<br>3. 新建空 `.java` 文件自动生成 `package` + `public class <FileName>` 骨架（`kb.java.autoScaffoldNewFile`）。<br>4. F2 重命名顶层类、QuickFix `Rename file to '<Name>.java'`、以及手动改 `public class` 名保存时（`kb.java.autoRenameFileOnPublicClassChange`）均自动同步修改文件名。 | `contract11_packageCompletionFileClassCompletionAndClassRenameFileSync` + `extensions/kb-java/src/extension.ts` |
| **Contract 12** | 新建空文件后续填充防 `JavacFileManager` 陈旧内容缓存 | 1. `InMemorySourceFileManager` 对磁盘 `.java` 源文件统一通过 `FreshDiskJavaFileObject` 直读磁盘并绕过 `StandardJavaFileManager` 内部永不失效的 `contentCache`，杜绝新建空文件后续写入类后仍持续报错“错误的源文件 / 文件不包含类”。<br>2. `didSave` 立即失效会话缓存并同步重检其他已打开文档。 | `contract12_newlyCreatedEmptyFilePopulatedLaterResolvesWithoutStaleContentCache` |
| **Contract 13** | 移动文件/包目录自动更新 `package` 与全工作区引用导入 | 实现 LSP `workspace/willRenameFiles`（同时覆盖单个 `.java` 文件与整个包目录移动/重命名）：<br>1. 自动更新被移动文件的 `package` 声明，自动移除移入目标包后的冗余导入，并为其补全对原同包未移动类的导入。<br>2. 自动更新工作区内所有引用文件的普通导入、静态导入、内部类导入与正文 FQN；对原本同包/通配符隐式引用自动补加新包导入；对移入引用者同包的导入自动去冗余；所有导入均维持 IDEA 默认分组排序。 | `contract13_moveFileAndDirectoryUpdatesPackageAndReferences` |
| **Contract 14** | `package` 路径不匹配/缺失诊断与一键修复 | 文件位于已知源根（或标准 `src/main/java` / `src/test/java`）下时，若声明的 `package` 与目录路径不一致或在非根包目录中缺失 `package` 声明，立即报 `Error`（`code = "package_mismatch"`），并提供首选 QuickFix 一键修改/补全/移除 `package` 声明。 | `contract14_packageMismatchAndMissingPackageDiagnosticWithQuickFix` |
| **Contract 15** | `new Clazz()` / `new ArrayList<>()` 补全导入不重复追加括号 | 在 `new Clazz()`、`new ArrayList<>()`、`new Clazz[N]` 等已存在 `(` / `<` / `[` 后缀处触发类补全并自动导入时，仅补全类名与 `import`，绝不重复追加 `()` 导致 `new Clazz()()` 或 `new ArrayList()<>()`；无后缀时正常补全 `($1)`。 | `contract15_newExpressionAutoImportNeverDuplicatesParens` |
| **Contract 16** | 构造函数精准跳转（含重载、`this`/`super`、匿名类与外部 JAR/JDK） | `new Clazz(args)`、`new Clazz(args) {}`、`this(...)`、`super(...)` 均按所属类与参数列表精准跳转到对应重载构造函数定义，而非落回类声明行；仅当目标类无显式构造函数（默认构造）时才回退到类声明。 | `contract16_constructorGoToDefinitionJumpsToExactConstructor` |
| **Contract 17** | `setXxx` 补全不被 `getXxx` 拼写容错劫持排序 | 1. 成员补全的 1 字符拼写容错（如 `pringln` → `println`）仅在无任何正常前缀/子串/子序列命中时作为兜底启用，且要求前缀长度至少 4 且首字母一致。<br>2. 输入 `set` / `setUser` 等时绝不混入 `get*`，防止 `filterText = prefix` 导致 VS Code 将 `get*` 排在 `set*` 前面。 | `contract17_setPrefixNeverRanksOrPollutesWithGetMethods` |
| **Contract 18** | 全入口驼峰缩写补全（含大写/混合/全小写词首） | 统一 `CamelCaseMatcher` 覆盖全局类（自动导入）、`@` 注解、`.` 成员、`::` 方法引用、作用域变量/方法、变量名推荐与 `workspace/symbol`：支持大写缩写（`NPE`、`IscSUB`、`@SW`）、混合驼峰（`gDUDS`）与全小写缩写（`npe`、`gduds`、`amb`），按「精确 > 前缀 > 区分大小写驼峰 > 全小写驼峰」分层排序，并保持 `filterText` 为真实符号名以兼容 VS Code 本地过滤与高亮。 | `contract18_camelCaseCompletionAcrossClassesAnnotationsMembersAndScope` + `CamelCaseMatcherTest` |
| **Contract 19** | 注解括号内属性补全 + 局部优先/`Object` 靠后排序 | 1. `@Scheduled(<cursor>)` 及逗号后续位支持 `(` 自动触发与驼峰过滤，按属性类型生成 `cron = "$1"`、`fixedRate = $1`、`tags = {$1}`、`targetType = $1.class` 片段，必填属性优先、排除已填属性，且普通方法调用 `(` 不受干扰。<br>2. 成员补全与方法引用严格按「本类声明 > 父类/接口继承 > `java.lang.Object`」排序；作用域补全严格将同文件类/变量/方法排在全局/JDK 类（尤其是 `java.lang.Object`）之前。 | `contract19_annotationAttributeCompletionAndLocalityOrdering` |
| **Contract 20** | 类与注解补全常驻展示包路径（`labelDetails.description` + `detail`） | 全局类、同文件类与 `@` 注解补全统一填充 LSP `labelDetails.description`（包名，使 VS Code 每一行常驻展示并在未选中超长时自动省略为 `...`），同时保留 `detail` 为完整 FQN（选中时在详情区完整展示）。 | `contract20_classAndAnnotationCompletionsAlwaysPopulatePackageLabelDetails` |

