# KB Lang Platform — LSP 完整能力规格与验收清单

本清单用于按组推进 `kb-java-server`、`kb-kotlin-server`、Maven/Gradle 导入器及 VS Code 扩展的能力实现与自动化测试覆盖。

---

## A. 构建模型、依赖与工作区隔离（Maven / Gradle）

- [x] **A1 多模块依赖图识别**：同时识别 Gradle（`groupId="project"`）与 Maven（真实 `groupId:artifactId` reactor 兄弟模块），并递归遍历 `DependencyInfo.children` 识别经由外部 POM/starter 传递引入的 reactor 模块。
- [x] **A2 Scope 严格隔离**：Maven 与 Gradle 导入器均区分 `compile`、`runtime`、`testCompile`、`testRuntime`；`main` 源码仅可见 `compile` 依赖与本/依赖模块的 `main` 源码，严禁可见 `test` 源码或 `testCompile` 依赖；`test` 源码可见 `main` + `test` + `testCompile`；提供 `collectRuntimeClasspath` 供运行/调试组装 `runtime`/`testRuntime`。
- [x] **A3 无关模块隔离**：工作区内未被当前模块依赖的兄弟模块，在诊断、类补全、注解补全、QuickFix 自动导入与跳转中均不可见。
- [x] **A4 生成源码与 APT / Lombok**：`generatedSourceRoots`、`testGeneratedSourceRoots`（含标准 Maven/Gradle 目录回退）自动纳入源码路径与类索引；`collectAnnotationProcessorPath` 同时扫描 `annotationProcessorPath` 与 `classpath` 中的 Lombok/APT 处理器。
- [x] **A5 Gradle KTS & Groovy DSL**：KTS 跳转支持 JAR 中的顶层/扩展函数（`JvmPackagePartSource`）及非 `public` 属性访问器（遍历继承链 `getDeclaredMethods()`）；`extensions/kb-gradle` 新增 Groovy Gradle DSL（`*.gradle` / `build.gradle` / `settings.gradle` / `init.gradle`）TextMate 语法高亮与 Groovy 风格 DSL 补全/悬浮。
- [x] **A6 工作区热更新与缓存**：`kb/updateWorkspace`、`kb/removeWorkspace`、`kb/recheckWorkspace`、`didChangeWatchedFiles` 均清理 `sessionCache`、`completionSessionCache`、`virtualSessionCache`、`jarIsLombokProcessorCache` 与 `workspaceFileManagers`，无旧缓存残留。

---

## B. LSP 协议层、文档同步与编码边界

- [ ] **B1 `--stdio` 传输纯净**：所有日志严格输出至 `System.err`，`System.out` 仅含合法 JSON-RPC 帧；`initialize` / `shutdown` / `exit` 生命周期合规。
- [ ] **B2 增量与全量文档同步**：`didOpen` / `didChange` / `didSave` / `didClose` 正确维护内存缓冲，关闭后回退磁盘内容。
- [ ] **B3 UTF-16 与 CRLF 偏移**：中文、Emoji（UTF-16 代理对）与 Windows `\r\n` 换行下所有 `Position`/`Range` 精确定位。
- [ ] **B4 并发、防抖与取消**：高频 `didChange` 竞态安全，支持 `$/cancelRequest`。
- [ ] **B5 同步期诊断抑制**：导入同步期间抑制假红线，同步完成后自动重检。

---

## C. 代码补全（`textDocument/completion`）

- [ ] **C1 全源类补全不互斥**：本模块 + 兄弟模块 + 生成源码 + 依赖 JAR + JDK 共存，工作区命中绝不屏蔽 JAR/JDK。
- [ ] **C2 排序与模块隔离**：按同包 > 本模块 > 依赖模块 > `java.lang/util` > JAR > JDK 排序，严格隔离无关模块与越界 Scope。
- [ ] **C3 自动导入与冲突处理**：自动生成 `import`，同名冲突时插入 FQN。
- [ ] **C4 空前缀 `Ctrl+Space`**：空前缀触发返回当前作用域变量/字段/方法/类型/关键字及高频候选。
- [ ] **C5 成员补全（`.` 触发）**：实例/静态/继承/泛型成员与精确 `textEdit`。
- [ ] **C6 未保存兄弟文件实时可见**：跨模块未保存修改即时反映在成员补全中。
- [ ] **C7 残缺语法容错**：缺分号、括号未闭合、链式调用半成品状态下稳定推导接收者。
- [ ] **C8 模糊容错与增量刷新**：单字拼写容错、`isIncomplete` 与 `filterText` 与 VS Code 协同。
- [ ] **C9 场景化补全**：`@` 注解、`new ` 构造器、变量名推荐、Postfix、Kotlin `:` 类型位与 KTS 隐式接收者。
- [ ] **C10 静态导入与重写方法**：静态导入补全与 `@Override` 方法骨架补全。

---

## D. 诊断（`publishDiagnostics`）

- [ ] **D1 跨模块零假报错**
- [ ] **D2 真实错误精准定位**
- [ ] **D3 Kotlin 语义诊断对齐**

---

## E. 导航、引用与层级

- [ ] **E1 `definition` 全目标跳转**
- [ ] **E2 虚拟文档二次导航**
- [ ] **E3 `typeDefinition`**
- [ ] **E4 `implementation`**
- [ ] **E5 `references`**
- [ ] **E6 `documentSymbol` & `workspace/symbol`**
- [ ] **E7 `callHierarchy` & `typeHierarchy`**

---

## F. 阅读辅助与视觉语义

- [ ] **F1 `hover`**
- [ ] **F2 `signatureHelp`**
- [ ] **F3 `semanticTokens/full`**
- [ ] **F4 `inlayHint`**
- [ ] **F5 `documentHighlight` / `selectionRange` / `foldingRange`**

---

## G. 重构、快速修复与格式化

- [ ] **G1 `codeAction` QuickFix**
- [ ] **G2 `source.organizeImports`**
- [ ] **G3 `prepareRename` & `rename`**
- [ ] **G4 `formatting` & `rangeFormatting`**

---

## H. 运行、调试与 VS Code 扩展侧体验

- [ ] **H1 `codeLens` + 增量编译**
- [ ] **H2 DAP 调试**
- [ ] **H3 扩展侧项目检测与边窗显隐**
