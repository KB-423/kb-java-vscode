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
| **C** | 代码补全（`textDocument/completion`） | 10 | 10 / 10 | 10 / 10 | **100%** |
| **D** | 诊断（`publishDiagnostics`） | 3 | 3 / 3 | 3 / 3 | **100%** |
| **E** | 导航、引用与层级 | 7 | 7 / 7 | 7 / 7 | **100%** |
| **F** | 阅读辅助与视觉语义 | 5 | 5 / 5 | 5 / 5 | **100%** |
| **G** | 重构、快速修复与格式化 | 4 | 4 / 4 | 4 / 4 | **100%** |
| **H** | 运行、调试与 VS Code 扩展侧体验 | 3 | 3 / 3 | 3 / 3 | **100%** |
| **合计** | **全量能力规格** | **43** | **43 / 43** | **43 / 43** | **100%** |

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

## C. 代码补全（`textDocument/completion`） — 100% (10/10)

| 编号 | 优先级 | 功能项 | 预期行为与验收标准 | 状态 | 关联实现与测试 |
| :--- | :---: | :--- | :--- | :---: | :--- |
| **C1** | P0 | 全源类补全不互斥 | 同时返回本模块 + 兄弟模块 + 生成源码 + 依赖 JAR + JDK 类，工作区命中绝不屏蔽 JAR/JDK。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GlobalClassIndex.java`, `GroupCCompletionSpecTest#c1_c2_*` |
| **C2** | P0 | 排序与模块隔离 | 按同包 > 本模块 > 依赖模块 > `java.lang/util` > JAR > JDK 排序；严格隔离无关模块与越界 Scope。 | ✅ 已完成 | `GlobalClassIndex.java`, `GroupCCompletionSpecTest#c1_c2_*` |
| **C3** | P0 | 自动导入与冲突处理 | 选中非同包类自动生成 `import`；同名导入冲突时插入 FQN 且不破坏已有导入。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GroupCCompletionSpecTest#c3_*` |
| **C4** | P0 | 空前缀 `Ctrl+Space` | 光标前无输入直接按 `Ctrl+Space`，返回作用域变量/字段/方法/类型/关键字及可见项目/JDK 候选，不返回空列表。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GroupCCompletionSpecTest#c4_*` |
| **C5** | P0 | 成员补全（`.` 触发） | 支持实例/静态/继承/泛型成员与精确 `textEdit` 替换范围。 | ✅ 已完成 | `JavaCompilerEngine.java`, `KotlinCompilerEngine.java`, `GroupCCompletionSpecTest#c5_c6_*`, `GroupCKotlinCompletionSpecTest#c5_c6_c9_*` |
| **C6** | P0 | 未保存兄弟文件实时可见 | 跨模块修改某类方法（未保存磁盘），另一模块敲 `.` 立即补全出新方法。 | ✅ 已完成 | `JavaCompilerEngine.java`, `KotlinCompilerEngine.java`, `GroupCCompletionSpecTest#c5_c6_*`, `GroupCKotlinCompletionSpecTest#c5_c6_c9_*` |
| **C7** | P0 | 残缺语法容错 | 缺分号、括号未闭合、链式调用（`list.stream().map(u -> u.`）等半成品代码自动补齐闭合括号并稳定推导接收者。 | ✅ 已完成 | `JavaCompilerEngine.java` (`countUnclosedParens`), `GroupCCompletionSpecTest#c7_c8_*` |
| **C8** | P1 | 模糊容错与增量刷新 | 成员补全支持单字拼写容错（如 `pringln` -> `println`）；正确返回 `isIncomplete` 与 `filterText`。 | ✅ 已完成 | `JavaCompilerEngine.java`, `KbJavaTextDocumentService.java`, `GroupCCompletionSpecTest#c7_c8_*` |
| **C9** | P1 | 场景化补全 | `@` 注解、`new ` 构造器、变量名推荐、Postfix、Kotlin `:` 类型位与 `.gradle.kts` 隐式接收者。 | ✅ 已完成 | `JavaCompilerEngine.java`, `VariableNameSuggester.java`, `PostfixCompletionProvider.java`, `GroupCCompletionSpecTest#c9_*`, `GroupCKotlinCompletionSpecTest#c5_c6_c9_*` |
| **C10** | P2 | 静态导入与重写方法 | 显式与通配符 `import static` 成员补全；类体中输入父类方法名自动生成 `@Override` 方法骨架 snippet。 | ✅ 已完成 | `JavaCompilerEngine.java` (`addStaticImportCompletions`, `addOverrideMethodCompletions`), `GroupCCompletionSpecTest#c10_*` |

---

## D. 诊断（`publishDiagnostics`） — 100% (3/3)

| 编号 | 优先级 | 功能项 | 预期行为与验收标准 | 状态 | 关联实现与测试 |
| :--- | :---: | :--- | :--- | :---: | :--- |
| **D1** | P0 | 跨模块零假报错 | 引用直接/传递兄弟模块、生成源码、Lombok、第三方 JAR、JDK 的合法文件 Error 数为 0。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GroupDDiagnosticsSpecTest#d1_*` |
| **D2** | P0 | 真实错误精准定位 | 语法错、未解析符号、类型不匹配、无关模块与越界 Scope 均报 Error，Range 覆盖完整标识符。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GroupDDiagnosticsSpecTest#d2_*` |
| **D3** | P0 | Kotlin 语义诊断对齐 | Kotlin 跨模块类型检查、未解析引用、参数不匹配与 Java 同等级别准确，同步期不误报。 | ✅ 已完成 | `KotlinCompilerEngine.java`, `GroupDKotlinDiagnosticsSpecTest#d3_*` |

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
| **F4** | P2 | `inlayHint` | 仅在真实字面量参数处显示，不在注解属性等冗余处显示。 | ✅ 已完成 | `InlayHintProvider.java`, `GroupFReadingAidsSpecTest#f3_f4_*` |
| **F5** | P2 | `documentHighlight` / `selectionRange` / `foldingRange` | 区分 `Read`/`Write` 高亮；逐层扩选；导入/注释/类/方法可折叠。 | ✅ 已完成 | `JavaIdeaFeatures.java`, `GroupFReadingAidsSpecTest#f5_*` |

---

## G. 重构、快速修复与格式化 — 100% (4/4)

| 编号 | 优先级 | 功能项 | 预期行为与验收标准 | 状态 | 关联实现与测试 |
| :--- | :---: | :--- | :--- | :---: | :--- |
| **G1** | P0 | `codeAction` QuickFix | 缺失符号自动导入（遵守模块/Scope 隔离）、实现未实现方法、创建局部变量。 | ✅ 已完成 | `CodeActionProvider.java`, `GroupGRefactorSpecTest#g1_g2_*` |
| **G2** | P1 | `source.organizeImports` | 移除未使用导入、排序规范、不误删静态导入与注解引用。 | ✅ 已完成 | `CodeActionProvider.java`, `GroupGRefactorSpecTest#g1_g2_*` |
| **G3** | P1 | `prepareRename` & `rename` | 拒绝关键字/只读 JAR；支持单文件、跨文件、跨依赖模块同步重命名。 | ✅ 已完成 | `JavaCompilerEngine.java`, `GroupGRefactorSpecTest#g3_*` |
| **G4** | P2 | `formatting` & `rangeFormatting` | 整文件与选区格式化；响应 `didChangeConfiguration` 切换风格配置。 | ✅ 已完成 | `JavaCodeFormatter.java`, `KbJavaWorkspaceService.java`, `GroupGRefactorSpecTest#g4_*` |

---

## H. 运行、调试与 VS Code 扩展侧体验 — 100% (3/3)

| 编号 | 优先级 | 功能项 | 预期行为与验收标准 | 状态 | 关联实现与测试 |
| :--- | :---: | :--- | :--- | :---: | :--- |
| **H1** | P1 | `codeLens` + 增量编译 | `main` 与测试方法展示 Run/Debug CodeLens；`kb/compileWorkspace` 仅重编脏文件。 | ✅ 已完成 | `JavaIdeaFeatures.java`, `JavaCompilerEngine.java`, `GroupHRuntimeAndDebugSpecTest#h1_*` |
| **H2** | P1 | DAP 调试 | 源码与反编译 `.class` 断点命中、单步/变量查看；兼容 JDK 8 / 17 / 21。 | ✅ 已完成 | `KbJavaDebugServer.java`, `KbJavaDebugServerTest.java`, `GroupHRuntimeAndDebugSpecTest#h2_*` |
| **H3** | P1 | 扩展侧项目检测与边窗显隐 | `kb-maven` / `kb-gradle` 视图通过 `kb.maven.hasProjects` / `kb.gradle.hasProjects` 上下文门控，无项目时自动隐藏边窗并监听构建文件增删。 | ✅ 已完成 | `extensions/kb-maven/package.json`, `extensions/kb-maven/src/extension.ts`, `extensions/kb-gradle/package.json`, `extensions/kb-gradle/src/extension.ts`, `GroupHRuntimeAndDebugSpecTest#h3_*` |

