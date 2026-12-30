# KB Java & Kotlin VS Code 全栈质量标靶与验收规范

本文档定义 `kb-java-vscode`（`kb-jvm-server` + `kb-java` / `kb-gradle` / `kb-maven`）的**工程封板标准、全栈测试标靶体系（Java / Kotlin / KTS / BSP）**以及**双层自动化验证门禁**，用于替代零散的静态抽查，明确“做到哪里、做成什么样子算做好”。

---

## 1. 封板标准：3 条可量化验收线

### 1.1 范围线（Scope Line）

| 优先级 | 覆盖范围 | 验收要求 |
| :--- | :--- | :--- |
| **P0（一等公民，发版门禁）** | Java 8 / 11 / 17 / 21 / 25 语法与标准库；Maven 单/多模块；Gradle KTS / Groovy 多模块；Java/Kotlin 混编；Lombok / APT；`main()` 与 JUnit Run / Debug / Restart / HCR；核心 LSP（诊断、补全、跳转、Hover、SignatureHelp、InlayHint、Rename、Format、CodeAction） | 100% 标靶通过，零已知回归 |
| **P1（可用保障）** | 单文件 `.java` / `.kt`（含 `kb.java.referencedLibraries`）；普通 `.kts` 脚本；VS Code 原生 `TaskProvider`、`TestExplorer`、状态栏快捷菜单、`toggleInlayHintsMode` | 核心流程跑通，失败有明确提示 |
| **Out of Scope（明确降级）** | 未导入完成或缺少模板 JAR 的 `.gradle.kts`；无法精确匹配签名的重载参数名；非标准魔改插件生成的隐式字节码 | **宁可静默返回空，绝不发假报错、绝不贴假提示** |

### 1.2 质量线：4 条系统不变量（Invariants）

1. **重启不变量**：任何 Run / Debug 会话触发 `Ctrl+Shift+F5`（Restart）或 HCR 失败自动重启，都必须执行最新编译（无时间盲窗）、分配新 JDWP 端口与临时脚本、并且完整保留 `noDebug` 模式。
2. **隔离不变量**：多模块项目中，模块 A 的 LSP 分析、增量编译、启动 `classPaths` 只能包含自身及传递依赖模块，**绝不**泄漏无关兄弟模块的类/资源或 `test` scope 依赖（除非运行测试源）。
3. **诚实门控不变量**：工作区未导入前（`isAwaitingWorkspaceImport`）、同步进行中（`syncInProgress`）、`.gradle.kts` 缺少真实模板（`!gradleTemplateBacked`）、或方法重载签名未精确匹配时，**禁止缓存残缺会话、禁止回退猜测、禁止输出误导性诊断或 Inlay Hint**。
4. **单一数据源不变量**：`kb.java.javaHome`、`kb.java.referencedLibraries`、`kb.java.inlayHints.parameterNames`、Maven `settings.xml` / `activeProfiles` / `offline`、Gradle `javaHome` / `offline` 任一配置修改后，LSP、增量编译、冷构建、Run/Debug 必须同步生效。

### 1.3 交付线：真实项目 15 步冒烟清单

每个发布候选版本必须在至少 3 个真实项目（多模块 Maven + JDK 8/Lombok 项目 + Gradle KTS 混编项目）上通过以下冒烟：
1. 冷打开项目无假红、无残缺会话缓存；
2. 首次 Sync 完成后状态栏、Java Projects、External Libraries、Gradle/Maven 侧边栏同步就绪；
3. 合法源码 0 误报，故意写错 1 秒内出精准诊断；
4. 跨模块 `.` 补全与未导入类自动 import 正常；
5. `F12` 跳转源码、JDK `src.zip`、第三方 JAR 反编译视图及 `Locate in External Libraries` 正常；
6. Hover、SignatureHelp、InlayHint（`literals` / `all` / `none` 切换）与 `Ctrl+Alt` 配合正常；
7. Rename 跨文件生效、Organize Imports 不误删、IDEA 风格格式化二次幂等；
8. CodeLens `Run` 启动程序并正常输出，工具栏 `Restart` 保持 `noDebug: true` 且加载最新改动；
9. CodeLens `Debug` 命中断点、查看变量、方法体修改触发 HCR 热替换生效；
10. HCR 遇到结构变更（加字段/改签名）明确弹窗提示，点击重启后恢复调试；
11. JUnit `@Test` 类/方法通过 CodeLens 与左侧 Test Explorer 均可运行和调试；
12. `test` 目录下 `main()` 能编译并优先加载 `target/test-classes`；
13. 修改 `pom.xml` / `build.gradle.kts`（含升级 Java 版本）后 Sync，LSP 语法版本与依赖实时更新；
14. `Ctrl+Shift+B` 触发 `kb-gradle` / `kb-maven` 原生构建任务，编译错误进入 Problems 面板；
15. 脱离项目的单文件 `.java`（配 `kb.java.referencedLibraries`）可零报红编辑、Run、Debug、断点和 Restart。

---

## 2. 双层测试金字塔与统一目录结构

采用**单一数据源（Single Source of Truth）**：所有标靶工程与声明式断言存放在 `fixtures/quality-matrix/`，同时驱动两层自动化测试。

| 测试层 | 运行方式 | 验证重点 | 耗时目标 |
| :--- | :--- | :--- | :--- |
| **Layer 1：协议层全量靶场** | 直连真实 `kb-jvm-server --stdio` + 真实 `GradleProjectImporter` / `MavenProjectImporter` | 全版本 Java / Kotlin / KTS 语法语义、参数名恢复、BSP 模型与多模块隔离、增量编译与 HCR | 小于 60 秒 |
| **Layer 2：VS Code Extension Host** | `@vscode/test-electron` 启动无头真实 VS Code，加载打包后的 `kb-java` + `kb-gradle` + `kb-maven` | 配置同步、命令与状态栏、`TaskProvider`、`TestExplorer`、跨扩展 API、真实 `startDebugging` 与 Restart | 1–2 分钟 |

```text
kb-java-vscode/
├── docs/
│   └── quality-target-matrix.md                # 本文档
├── fixtures/
│   └── quality-matrix/
│       ├── java/                               # [Phase 1] Java 8/11/17/21/25 全版本标靶
│       │   ├── java8-maven/                    # 多模块 Maven + JDK 8 + Lombok + JUnit 5
│       │   ├── java11-maven/                   # 单模块 Maven + JDK 11
│       │   ├── java17-gradle/                  # Gradle KTS + Version Catalog + JDK 17
│       │   ├── java21-gradle/                  # Gradle KTS + JDK 21
│       │   ├── java25-standalone/              # 单文件 + referencedLibraries + JDK 25
│       │   └── specs/                          # java8..25.spec.json
│       ├── kotlin/                             # [Phase 2] Kotlin & KTS 标靶
│       │   ├── kt-mixed-gradle/                # Java/Kotlin 双向互调 + 协程 + 扩展函数 + JUnit
│       │   ├── kts-gradle-dsl/                 # 多模块 build.gradle.kts + settings.gradle.kts + libs.versions.toml
│       │   ├── kts-plain-scripts/              # 普通 .kts（隔离 Gradle scriptClasspath 验证）
│       │   └── specs/                          # kt-mixed.spec.json, kts-dsl.spec.json, kts-plain.spec.json
│       └── bsp/                                # [Phase 3] Maven & Gradle 构建/同步/状态迁移标靶
│           ├── maven-multi-module-reactor/     # 传递依赖隔离、BOM/属性继承、Profile、自定义 settings.xml
│           ├── gradle-composite-and-groovy/    # 多模块 + Groovy DSL + 自定义 buildDir + 故障回退 LKG
│           ├── version-sync-matrix/            # 同一仓库不同模块混用 Java 8 / 17 / 21 版本同步靶
│           └── specs/                          # bsp-maven.spec.json, bsp-gradle.spec.json, bsp-version.spec.json
└── extensions/
    └── scripts/
        ├── test-matrix-lsp.mjs                 # Layer 1 协议层驱动
        └── test-vscode-host/                   # Layer 2 @vscode/test-electron 驱动
```

---

## 3. Java 全版本测试标靶（详细规范）

### 3.1 各版本靶工程与必测语法/标准库清单

#### Java 8（`fixtures/quality-matrix/java/java8-maven/`，`--release 8`）
* **结构**：多模块 `core` + `app` + 无关兄弟模块 `sibling-isolated`（用于隔离断言）。
* **必测语法**：Lambda、静态/实例/构造器方法引用 `::`、接口 `default` / `static` 方法、重复注解 `@Repeatable`、类型注解。
* **必测标准库与生态**：`java.util.stream`、`Optional`、`java.time`、Lombok（`@Data`/`@Builder`/`@Slf4j`）、JUnit 5 `@Test`。
* **专项断言**：
  * 编译产物 classfile 主版本严格保持 52（Java 8），增量编译与 HCR 不出现 `changes to class attribute`；
  * 接口抽象方法调用（无 `LocalVariableTable`）可从 JDK `src.zip` / `-sources.jar` 精确恢复参数名，同名同参重载不串名；
  * `app` 不可见 `sibling-isolated` 的类与资源；`app/src/test/java` 中的 `main()` 优先加载 `target/test-classes`。

#### Java 11（`fixtures/quality-matrix/java/java11-maven/`，`--release 11`）
* **必测语法**：局部变量 `var`（泛型集合、匿名类、try-with-resources）、Lambda 参数 `var` 加注解（`(@Deprecated var a, var b) -> ...`）。
* **必测标准库**：`java.net.http.HttpClient`、`String.isBlank()` / `lines()` / `strip()`、`Files.readString()`、`List.of()` / `Map.of()`。
* **专项断言**：
  * `var` 变量 Hover 显示真实推断类型，`typeDefinition` 跳到推断类，`.` 补全列出推断类型成员；
  * 负向靶 `BrokenJava11.java` 验证 `var x = null;` 与字段使用 `var` 精准报编译错；
  * 写 Java 17 语法（如 `record`）在 `--release 11` 下必须报错（验证语法版本同步生效）。

#### Java 17（`fixtures/quality-matrix/java/java17-gradle/`，Gradle KTS + `toolchain = 17`）
* **必测语法**：`record`（规范/紧凑构造器、访问器、嵌套 `record`）、`sealed` / `permits` / `final` / `non-sealed`、文本块 `"""..."""`、`switch` 表达式（`->`、`yield`）、`instanceof` 模式匹配。
* **必测标准库**：`Stream.toList()`、`HexFormat`、`RandomGenerator`。
* **专项断言**：
  * `new UserRecord("alice", 18)` 在 `literals` 模式正确显示组件参数名 Inlay Hint；
  * `sealed interface` 的 `implementation` 与 `typeHierarchy` 列出全部 `permits` 子类；
  * IDEA 风格 Formatting 格式化文本块和 `switch` 表达式后二次运行 diff 为空。

#### Java 21（`fixtures/quality-matrix/java/java21-gradle/`，Gradle KTS + `toolchain = 21`）
* **必测语法**：`switch` 类型模式匹配（`case String s ->`、`case null, default ->`）、`when` 守卫子句、`record` 嵌套解构模式（`Box(Pair(var a, var b))`）、未命名变量 `_`。
* **必测标准库**：虚拟线程 `Thread.ofVirtual()` / `Executors.newVirtualThreadPerTaskExecutor()`、`SequencedCollection`（`getFirst()` / `reversed()`）。
* **专项断言**：
  * 模式变量与解构变量执行 `rename` / `documentHighlight` / `references` 严格限定在所属分支作用域内；
  * 新 AST 节点在 `InlayHintProvider`、`SemanticTokens`、`SelectionRange` 中无 NPE、无漏高亮。

#### Java 25（`fixtures/quality-matrix/java/java25-standalone/`，单文件 + `referencedLibraries`）
* **必测语法**：JEP 512 紧凑源文件与实例 `void main()`、JEP 513 灵活构造器体（`super(...)` 前前置校验）、JEP 511 `import module java.base;`。
* **外部依赖**：`lib/helper-lib.jar`（通过 `kb.java.referencedLibraries` 注入）。
* **专项断言**：
  * 紧凑源文件 / 实例 `void main()` 准确生成 Run/Debug CodeLens，支持临时 `javac` 编译、断点命中源码映射、Stop 与 Restart；
  * `import module java.base;` 零误报，且 `source.organizeImports` 不误删该语句；
  * `launch.json` 中 `classPaths` 验证默认、含 `"$Auto"` 合并、无 `"$Auto"` 覆盖三种策略。

### 3.2 Java 通用 20 项标准断言清单

| 类别 | 编号 | 检查项 | 通过标准 |
| :--- | :--- | :--- | :--- |
| **诊断** | `D1` | 合法靶文件零误报 | `Error` 级诊断数为 `0` |
| | `D2` | 负向靶精准报错 | `BrokenJava*.java` 在目标符号处报 `Error` 且消息匹配关键字 |
| | `D3` | 未就绪静默门控 | 收到 `kb/updateWorkspace` 前不闪红、不缓存残缺会话 |
| **导航** | `N1` | 源码定义跳转 | `definition` 精确命中声明位置（含跨模块、Lombok 字段回跳） |
| | `N2` | 外部类/JDK 跳转 | 返回有效 `kb-jar://` URI 并可读真实源码或反编译文本 |
| | `N3` | 类型定义与实现 | `typeDefinition`（`var`）与 `implementation`（`sealed`）完整命中 |
| | `N4` | 引用与层级 | `references`、`callHierarchy`、`typeHierarchy` 无跨兄弟模块泄漏 |
| **阅读辅助** | `R1` | Hover | 返回准确签名与推断类型（`var`、泛型、`record`、模式变量） |
| | `R2` | SignatureHelp | 括号内返回正确重载集合与 `activeParameter` |
| | `R3` | Inlay Hints（`literals`） | 仅字面量/类字面量显示真实参数名；跳过 `println`/单参 setter/注解/合成名 |
| | `R4` | Inlay Hints（`all` / `none`） | `all` 显示非常量实参（跳过同名实参）；`none` 无参数提示但保留 Cron |
| | `R5` | SemanticTokens / 结构 | Token 长度为 5 的倍数；`documentSymbol`/`foldingRange`/`selectionRange` 完整 |
| **编辑重构** | `E1` | 补全与自动 import | `.` 与作用域补全准确，未导入类型附带正确 `additionalTextEdits` |
| | `E2` | Rename | `prepareRename` 校验通过，执行后跨引用更新且 0 新报错 |
| | `E3` | CodeAction | QuickFix 与 `source.organizeImports` 行为正确 |
| | `E4` | Formatting 幂等 | IDEA 风格二次格式化 diff 为空且语法完整 |
| **运行调试** | `X1` | CodeLens | `main`（含实例 `main`）、JUnit `@Test` 准确出镜头，非入口不误出 |
| | `X2` | Run / Restart | `noDebug: true` 连续 Restart 保持 `noDebug` 且重编最新代码 |
| | `X3` | Debug 断点与求值 | 命中断点并准确映射源文件（含单文件），可读局部变量 |
| | `X4` | Hot Code Replace | 方法体热替换成功；结构变更明确报错且不推进基线 |

### 3.3 声明式 Spec 格式（代码锚点定位，禁止硬编码行号）

```json
{
  "target": "java17-gradle",
  "javaRelease": "17",
  "files": {
    "valid": "src/main/java/demo/v17/RecordsAndSealed.java",
    "broken": "src/main/java/demo/v17/BrokenJava17.java"
  },
  "assertions": {
    "diagnostics": { "validErrors": 0, "brokenMustContain": ["sealed", "permits"] },
    "inlayHints": {
      "literals": [
        { "anchor": "new UserRecord(\"alice\", 18)", "expected": ["name:", "age:"] }
      ],
      "all": [
        { "anchor": "new UserRecord(userName, userAge)", "expected": ["name:", "age:"] }
      ]
    },
    "definition": [
      { "anchor": "record.name()", "token": "name", "targetFileContains": "RecordsAndSealed.java" }
    ],
    "implementation": [
      { "anchor": "sealed interface Shape", "token": "Shape", "minTargets": 2 }
    ]
  }
}
```

---

## 4. Kotlin 与 Gradle KTS 测试标靶（同框架）

遵循与 Java 相同的「标靶工程 + 声明式 `spec.json` + 协议层/插件层双验证」模式，按 **Kotlin 源码**、**Gradle KTS**、**普通 `.kts`** 三类建靶。

### 4.1 标靶工程规划

| 标靶工程 | 覆盖重点 | 专项断言 |
| :--- | :--- | :--- |
| **`kt-mixed-gradle/`**（Kotlin + Java 混编） | `data class`、`sealed class/interface`、扩展函数/属性、具名参数与默认参数、`vararg`、`object`/伴生对象、高阶函数/lambda、Java ↔ Kotlin 双向互调（含未保存 Java 内存注入与 FIR Java Stub）、JUnit `@Test`（含反引号方法名） | 1. K2 补全/跳转/Hover/Rename/Organize Imports 全通；<br>2. Java 接口抽象方法调用从 `-sources.jar` 精确恢复参数名（不走 `name#arity` 模糊回退）；<br>3. `literals` 下具名参数不重复提示、`vararg` 仅首参提示 `...name =`、`all` 下同名实参抑制；<br>4. 顶层 `fun main()` 出 Run/Debug CodeLens，成员 `fun main(x: Int)` 不误出 |
| **`kts-gradle-dsl/`**（Gradle Kotlin DSL） | `settings.gradle.kts`、`build.gradle.kts`（根 + 子模块）、`gradle/libs.versions.toml`、`plugins {}`、`dependencies {}`、`subprojects {}`、`tasks.register {}`、Kotlin Assignment 插件（`targetProp = "..."`） | 1. 未导入前与无有效 Gradle 模板 JAR 时**绝不**缓存降级 K2 会话（`hasCachedAnalysis == false`），诊断/InlayHint/补全诚实门控；<br>2. 导入后零误报，`libs.xxx` 跳转直达 `libs.versions.toml`（不弹 2-target picker）；<br>3. `apply(plugin = "java-library")` 具名不提示，`api("...")` 与 `api(libs.xxx)` 行为符合当前 `ParameterHintPolicy` 约定；<br>4. 补全不生成多余的 `org.gradle.kotlin.dsl.*` 自动 import |
| **`kts-plain-scripts/`**（普通 `.kts`） | 置于 Gradle 工作区内部与外部的普通 `.kts` 脚本（局部 `val`/函数调用/标准库） | 1. 置于 Gradle 工作区内的普通 `.kts` **绝不**借用 `ws.getScriptClasspath()`；<br>2. 仅加载内置 `kotlin-stdlib`，局部定义跳转与偏移映射准确 |

---

## 5. BSP（Maven & Gradle 构建集成与生命周期）测试标靶（同框架）

BSP 标靶验证的是**构建模型解析、多模块依赖图、缓存/降级、构建任务与调试委托**，覆盖 `kb-plugin-maven`、`kb-plugin-gradle` 及其对应 VS Code 扩展。

### 5.1 标靶工程规划

| 标靶工程 | 覆盖重点 | 核心断言 |
| :--- | :--- | :--- |
| **`maven-multi-module-reactor/`** | 父 POM 属性递归继承 `${xx.version}`、BOM、`module-core` → `module-app` 传递依赖、无关兄弟模块 `module-isolated`、自定义 `settings.xml` / `localRepository` / `activeProfiles` / `offline`、自定义 `target/test-classes` | 1. `collectVisibleLaunchModules` 与服务端 `WorkspaceIndex.collectVisibleModules` 隔离结果完全一致；<br>2. 冷启动编译优先复用 `kb-maven` API（遵守 `settings.xml` / `activeProfiles` / `offline` / `kb.maven.javaHome`）；<br>3. `pom.xml` 子模块导航、补全、Effective POM、TaskProvider（`compile`/`package`/`test`/`clean` + `$kb-maven` problemMatcher）正常 |
| **`gradle-composite-and-groovy/`** | 多模块 `settings.gradle(.kts)`、`build.gradle`（Groovy DSL）、自定义 `buildDir`、`libs.versions.toml`、同步失败回退 Last-Known-Good（LKG）快照、Gradle 委托 Run/Debug/Test | 1. 导入失败时保留 LKG 快照（`stale: true`）且侧边栏 4 状态正常展示，不清空可用工作区；<br>2. 委托启动/测试与 `Ctrl+Shift+F5` 连续 Restart 遵循单次 `terminated` 握手，无进程泄漏、无 Debug Console 卡死；<br>3. TaskProvider（`build`/`assemble`/`test`/`clean` + `$kb-gradle` problemMatcher）与 Groovy DSL 补全/子模块导航正常 |
| **`version-sync-matrix/`** | 同一多模块仓库内 `mod-java8`（release 8）与 `mod-java21`（release 21）共存，及动态修改 `pom.xml` / `build.gradle.kts` 切换版本 | 1. 两个模块在同一工作区下分别按 Java 8 与 Java 21 语法检查（`mod-java8` 写 `var`/`record` 报红，`mod-java21` 通过）；<br>2. 修改构建文件 Java 版本并 Sync 后，LSP 诊断与增量编译目标版本自动同步更新 |

---

## 6. LSP 与构建工具语法版本同步规范

为保证 `pom.xml` / `build.gradle(.kts)` 是**唯一语法版本数据源**，后续按以下设计补齐模块级版本同步：

### 6.1 协议模型扩展（`kb-workspace-api` + `@kb-lang/workspace-protocol`）
在 `ModuleInfo` 中新增模块级语言版本字段（缺失时回退到 `WorkspaceContext.targetJavaVersion`）：
* `targetJavaVersion?: string`（模块有效编译目标版本，如 `"8"` / `"11"` / `"17"` / `"21"` / `"25"`）
* `sourceJavaVersion?: string`（源码兼容版本，用于区分 `-source` / `-target` 与 `--release`）
* `enablePreview?: boolean`（是否开启 `--enable-preview`）
* `kotlinLanguageVersion?: string` / `kotlinJvmTarget?: string`（供 K2 同步 Kotlin 语言版本与 JVM 目标）

### 6.2 构建工具提取优先级
* **Maven（`kb-plugin-maven`）**：`maven-compiler-plugin` 的 `release` → `source`/`target` → 属性 `maven.compiler.release` → `maven.compiler.source` → `java.version`；扫描 `compilerArgs` 检测 `--enable-preview`；若配置 `kotlin-maven-plugin`，提取 `languageVersion` / `jvmTarget`。
* **Gradle（`kb-plugin-gradle`）**：`JavaCompile.options.release` → `java.toolchain.languageVersion` → `sourceCompatibility`；扫描 `options.compilerArgs` 检测 `--enable-preview`；Kotlin 插件提取 `compilerOptions.languageVersion` / `jvmTarget`。

### 6.3 后端 `javac` 边界约束处理
1. **后端 JDK 版本低于模块目标版本**：例如后端运行在 JDK 17、项目声明 Java 21 时，明确输出诊断/提示建议调高 `kb.backend.javaHome`，不静默忽略。
2. **`--enable-preview` 约束**：仅当模块目标版本等于当前后端 JVM 主版本时才向 `javac` 传 `--enable-preview`，避免 `javac` 启动报错。
3. **JDK 8 私有 API 兼容**：若项目声明 Java 8 且用户配置了真实 JDK 8 `kb.java.javaHome`（需要访问 `sun.misc.*` / `javax.xml.bind` 等），按策略切换为 `-source 8 -target 8` + JDK 8 `rt.jar` 而非受限的 `--release 8`。

---

## 7. VS Code 插件原生交互层（Layer 2）验收清单

Layer 2（`@vscode/test-electron`）重点覆盖纯后端单测测不到的胶水层与真实 VS Code 宿主行为：
* **配置下发闭环**：修改 `kb.java.javaHome`、`kb.java.referencedLibraries`、`kb.java.inlayHints.parameterNames` 后，真实触发 `workspace/didChangeConfiguration` 并刷新诊断/Inlay Hints；
* **原生命令与状态栏**：`kb.java.toggleInlayHintsMode`（`literals` ↔ `all`）、`kb.java.showStatusMenu`、`kb.java.recheckWorkspace`、`kb.java.hotCodeReplace`；
* **原生 TaskProvider & ProblemMatcher**：`vscode.tasks.fetchTasks()` 能发现 `kb-gradle` 与 `kb-maven` 任务，故意引入编译错误后 Problems 面板出现对应文件与行列诊断；
* **原生 Test Explorer**：`kb-java-tests` 控制器发现 Java / Kotlin `@Test` 类与方法，支持 Run / Debug 调度与工作区同步后刷新；
* **真实 Debug / Restart 生命周期**：验证 `launch.json`（含 `classPaths` 的 `$Auto` 合并与覆盖）、CodeLens Run（`noDebug: true` 重启保留）、单文件 `.java` 断点与 Restart。

---

## 8. 分阶段落地路线图

| 阶段 | 交付物 | 验收标志 |
| :--- | :--- | :--- |
| **Phase 1：Java 标靶先行** | `fixtures/quality-matrix/java/`（8/11/17/21/25 五套工程 + `specs/*.spec.json`）+ `test-matrix-lsp.mjs` | 5 个 Java 版本 20 项断言 100% 绿灯 |
| **Phase 2：Kotlin & KTS 标靶** | `fixtures/quality-matrix/kotlin/`（混编 / Gradle KTS / 普通 `.kts`）+ 声明式 spec | K2 语义、参数名恢复、降级门控、普通 `.kts` 隔离全绿 |
| **Phase 3：BSP & 版本同步** | `ModuleInfo` 模块级版本下沉 + Maven/Gradle 提取补全 + `fixtures/quality-matrix/bsp/` | 多模块混编不同 Java 版本自动同步，隔离与 LKG 降级全绿 |
| **Phase 4：VS Code Extension Host** | `extensions/scripts/test-vscode-host/`（`@vscode/test-electron` 加载真实三扩展） | 配置同步、Task、TestExplorer、真实 Debug/Restart 全绿并接入 CI 门禁 |
