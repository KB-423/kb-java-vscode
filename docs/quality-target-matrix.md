# KB Java & Kotlin VS Code 全栈质量标靶与验收规范

本文档定义 `kb-java-vscode`（统一单 JVM 服务端 `kb-jvm-server` + 前端 3 扩展 `kb-java` / `kb-gradle` / `kb-maven`）的**工程封板标准、全栈测试标靶体系（Java / Kotlin / KTS / BSP）**以及**双层自动化验证门禁**，用于替代零散的静态抽查，明确“做到哪里、做成什么样子算做好”。

> **与仓库既有文档的分工（单一职责，避免分裂）**：
> * `docs/lsp-capability-spec.md`：记录 45 项 LSP 功能规格（Group A–H）与 20 项交互回归契约（Contract 1–20）的详细条款。
> * `docs/e2e-test-matrix.md`：定义 7 套标准化夹具（`test-fixtures/` F1–F7）、5 项横向边界（B1–B5）与叶子测试目标（`T1.*`–`T8.*`）。
> * **本文档（`docs/quality-target-matrix.md`）**：作为**发版质量门禁总纲**，在**直接复用并扩充现有 `test-fixtures/`（F1–F7）**的基础上，补齐 Java 8–25 纵向版本标靶、Kotlin/KTS 五大边界场景、BSP 全形态与模块级语法版本同步规范、以及 Layer 2 真实 VS Code 宿主（`@vscode/test-electron`）验收标准。

---

## 1. 封板标准：3 条可量化验收线

### 1.1 范围线（Scope Line）

| 优先级 | 覆盖范围 | 验收要求 |
| :--- | :--- | :--- |
| **P0（一等公民，发版门禁）** | Java 8 / 11 / 17 / 21 / 25 语法、标准库与 JPMS；Maven 单/多模块（Java）；Gradle Java / 纯 Kotlin / Java-Kotlin 混编 / AGP（Android）/ Groovy DSL / Composite Build（`includeBuild` & `buildSrc`）；Lombok / APT / KSP；`main()` 与 JUnit Run / Debug / Restart / HCR；核心 LSP（含 Contract 1–20、文件/包重构、反编译二次导航） | 100% 标靶与契约通过，零已知回归 |
| **P1（可用保障）** | 单文件 `.java` / `.kt`（含 `kb.java.referencedLibraries`）；普通 `.kts` 脚本；VS Code 原生 `TaskProvider`、`TestExplorer`、状态栏快捷菜单、`toggleInlayHintsMode`、`Java Projects` / `External Libraries` 视图联动 | 核心流程跑通，失败有明确提示 |
| **Roadmap（`📋 规划中`）** | 对标 **IntelliJ IDEA Community** 的增量规划项（Generate/重构全套、静态检查与 DFA、Smart Type/Live Templates、视觉提示/Gutter/Bytecode/语言注入、异常断点/观察点/Drop Frame/Thread Dump、标准 BSP 与 Gradle/Maven 工具链进阶），详见 [docs/module-capabilities.md §5](module-capabilities.md#5-对标-idea-community-规划能力规格-规划中) 与 [docs/feature-tree.md §八](feature-tree.md#八对标-intellij-idea-community-演进规划与边界) | 按规划阶段逐步落地并补齐专项验收 |
| **Out of Scope（明确不做 / 诚实降级）** | **Kotlin + Maven（`kotlin-maven-plugin`）**（Maven 目录意外打开 `.kt` 按裸单文件降级，不崩溃）；**代码覆盖率（JaCoCo Test Coverage）**；**框架专项智能（Spring Boot / MyBatis 等 IDEA Ultimate 能力，留给独立生态扩展）**；未导入完成或缺少模板 JAR 的 `.gradle.kts`；无法精确匹配签名的重载参数名；非标准魔改插件生成的隐式字节码 | **宁可静默返回空，绝不发假报错、绝不贴假提示** |

### 1.2 质量线：5 条系统不变量（Invariants）

1. **重启不变量**：任何 Run / Debug 会话触发 `Ctrl+Shift+F5`（Restart）或 HCR 失败自动重启，都必须执行最新编译（无时间盲窗）、分配新 JDWP 端口与临时脚本、并且完整保留 `noDebug` 模式；委托启动遵循单次 `terminated` 握手，无孤儿进程与 Debug Console 卡死。
2. **隔离不变量**：多模块项目中，模块 A 的 LSP 分析、增量编译、启动 `classPaths` 只能包含自身及传递依赖模块，**绝不**泄漏无关兄弟模块的类/资源或 `test` scope 依赖（除非运行测试源）；普通 `.kts` **绝不**借用 Gradle `ws.getScriptClasspath()`。
3. **诚实门控不变量**：工作区未导入前（`isAwaitingWorkspaceImport`）、同步进行中（`syncInProgress`）、`.gradle.kts` 缺少真实模板（`!gradleTemplateBacked`）、或方法重载签名未精确匹配时，**禁止缓存残缺会话、禁止回退猜测、禁止输出误导性诊断或 Inlay Hint**。
4. **单一数据源不变量**：`kb.java.javaHome`、`kb.java.referencedLibraries`、`kb.java.inlayHints.parameterNames`、Maven `settings.xml` / `activeProfiles` / `offline`、Gradle `javaHome` / `offline` 任一配置修改后，LSP、增量编译、冷构建、Run/Debug 必须同步生效。
5. **零开销与静默边界不变量**：纯 Java 工程（F1 / F2）仅打开 `.java` 时 Kotlin 引擎保持未初始化（`T2.2`）；空工作区（F7）无构建文件时 `kb.maven.hasProjects=false` / `kb.gradle.hasProjects=false` 且不误拉起 `kb-jvm-server`。

### 1.3 交付线：真实项目 15 步冒烟清单

每个发布候选版本必须在至少 3 个真实项目（多模块 Maven + JDK 8/Lombok 项目 + Gradle KTS 混编项目）上通过以下冒烟：
1. 冷打开项目无假红、无残缺会话缓存；空目录不误拉起 `kb-jvm-server`；
2. 首次 Sync 完成后状态栏、Java Projects、External Libraries、Gradle/Maven 侧边栏同步就绪；
3. 合法源码 0 误报，故意写错 1 秒内出精准诊断；
4. 跨模块 `.` 补全、驼峰缩写、注解属性补全与未导入类自动 import（IDEA 分组排序）正常；
5. `F12` 跳转源码、JDK `src.zip`、第三方 JAR 反编译视图（含二次导航）及 `Locate in External Libraries` 正常；
6. Hover、SignatureHelp、InlayHint（`literals` / `all` / `none` 切换）与 `Ctrl+Alt` 配合正常；
7. Rename 跨文件生效、移动文件/包目录自动更新 `package` 与全工作区导入、Organize Imports 不误删、IDEA 风格格式化二次幂等；
8. CodeLens `Run` 启动程序并正常输出，工具栏 `Restart` 保持 `noDebug: true` 且加载最新改动；
9. CodeLens `Debug` 命中断点（含反编译行号）、查看变量、方法体修改触发 HCR 热替换生效；
10. HCR 遇到结构变更（加字段/改签名）明确弹窗提示，点击重启后恢复调试；
11. JUnit `@Test` 类/方法通过 CodeLens 与左侧 Test Explorer 均可运行和调试；
12. `test` 目录下 `main()` 能编译并优先加载 `target/test-classes`；
13. 修改 `pom.xml` / `build.gradle.kts`（含升级 Java 版本）后 Sync，LSP 语法版本与依赖实时更新；
14. `Ctrl+Shift+B` 触发 `kb-gradle` / `kb-maven` 原生构建任务，编译错误进入 Problems 面板；
15. 脱离项目的单文件 `.java`（配 `kb.java.referencedLibraries`）可零报红编辑、Run、Debug、断点和 Restart。

---

## 2. 双层测试金字塔与统一夹具目录（对齐 `test-fixtures/`）

采用**单一数据源（Single Source of Truth）**：不另建平行目录，直接复用并扩充仓库现有的 **`test-fixtures/`**（F1–F7 + 版本专项靶 + 声明式 `specs/`），同时驱动两层自动化测试。

| 测试层 | 运行方式 | 验证重点 | 耗时目标 |
| :--- | :--- | :--- | :--- |
| **Layer 1：协议层全量靶场** | 直连真实 `kb-jvm-server --stdio` + 真实 `GradleProjectImporter` / `MavenProjectImporter`（`FullEcosystemE2ETest`、`MultiFixtureImporterE2ETest`、`test-vscode-e2e.mjs`、`test-matrix-lsp.mjs`） | 全版本 Java / Kotlin / KTS 语法语义、参数名恢复、BSP 模型与多模块隔离、文件重构、并发取消、增量编译与 HCR | 小于 60 秒 |
| **Layer 2：VS Code Extension Host** | `@vscode/test-electron` 启动无头真实 VS Code，加载打包后的 `kb-java` + `kb-gradle` + `kb-maven` | 配置同步、命令与状态栏、`TaskProvider`、`TestExplorer`、Explorer 视图联动、三扩展激活顺序与版本一致性、真实 `startDebugging` 与 Restart | 1–2 分钟 |

```text
kb-java-vscode/
├── docs/
│   ├── lsp-capability-spec.md                  # 45 项 LSP 规格 + Contract 1–20
│   ├── e2e-test-matrix.md                      # F1–F7 夹具 + B1–B5 边界 + T1.*–T8.*
│   └── quality-target-matrix.md                # 本文档（发版门禁总纲与全版本标靶）
├── test-fixtures/                              # 唯一夹具源头（F1–F7 + 版本靶 + specs）
│   ├── maven-java-multi/                       # [F1 / Java 8] Maven 多模块 + Lombok/APT + 隔离模块 + CRLF/UTF-16
│   ├── gradle-java-multi/                      # [F2 / Java 17] Gradle KTS Java 多模块 + JPMS + Kotlin 零初始化
│   ├── gradle-kotlin-multi/                    # [F3 / Kotlin 核心] 纯 Kotlin 多模块 + KSP + 协程/inline/重载
│   ├── kb-ecosystem-fixture/                   # [F4 / 双向互调] Java/Kotlin 混编 + K2JavaStub + 反编译二次导航
│   ├── gradle-agp-multi/                       # [F5 / AGP] Android 多模块 + 子目录 android/ 嵌套 (projectPaths)
│   ├── gradle-groovy-composite/                # [F6 / Groovy & Composite] Groovy DSL + includeBuild + buildSrc + TOML
│   ├── standalone-and-empty/                   # [F7 / 单文件 & 空目录] 空工作区门控 + 裸 .java/.kt + 普通 .kts
│   ├── java8-maven/                            # Java 8 专项语法与标准库靶 (--release 8)
│   ├── java11-maven/                           # Java 11 语法与标准库靶 (--release 11)
│   ├── java21-gradle/                          # Java 21 模式匹配/解构/虚拟线程靶 (toolchain=21)
│   ├── java25-standalone/                      # Java 25 紧凑源文件/灵活构造器/import module + referencedLibraries
│   ├── version-sync-matrix/                    # 同仓库多模块混用 Java 8 / 21 版本同步靶
│   └── specs/                                  # 声明式锚点断言（java8..25 / kotlin / kts / bsp）
└── extensions/
    └── scripts/
        ├── test-vscode-e2e.mjs                 # 真实 --stdio 协议链路
        ├── test-matrix-lsp.mjs                 # 读取 test-fixtures/specs/*.spec.json 的通用协议驱动
        └── test-vscode-host/                   # @vscode/test-electron 真实 VS Code 宿主测试
```

---

## 3. Java 全版本测试标靶（详细规范）

### 3.1 各版本靶工程与必测语法/标准库清单

#### Java 8（`java8-maven/` 专项靶 + `F1: test-fixtures/maven-java-multi/`，`--release 8`）
* **结构**：多模块 `mod-api` + `mod-service` + 无关兄弟模块 `mod-isolated`（验证隔离）。
* **必测语法**：Lambda、静态/实例/构造器方法引用 `::`、接口 `default` / `static` 方法、重复注解 `@Repeatable`、类型注解。
* **必测标准库与生态**：`java.util.stream`、`Optional`、`java.time`、Lombok（`@Data`/`@Builder`/`@Slf4j`）、APT `generatedSourceRoots`、JUnit 5 `@Test`。
* **专项断言**：
  * 编译产物 classfile 主版本严格保持 52（Java 8），增量编译与 HCR 不出现 `changes to class attribute`；
  * 接口抽象方法调用（无 `LocalVariableTable`）可从 JDK `src.zip` / `-sources.jar` 精确恢复参数名，同名同参重载不串名；
  * `mod-service` 不可见 `mod-isolated`；`test` 目录 `main()` 优先加载 `target/test-classes`；
  * 内嵌 **UTF-16 代理对（中文/Emoji）+ Windows `\r\n`（CRLF）+ 含空格/中文路径** 用例（对齐 B3），验证 `Position`/`Range` 零偏移。

#### Java 11（新增 `test-fixtures/java11-maven/`，`--release 11`）
* **必测语法**：局部变量 `var`（泛型集合、匿名类、try-with-resources）、Lambda 参数 `var` 加注解（`(@Deprecated var a, var b) -> ...`）。
* **必测标准库**：`java.net.http.HttpClient`、`String.isBlank()` / `lines()` / `strip()`、`Files.readString()`、`List.of()` / `Map.of()`。
* **专项断言**：
  * `var` 变量 Hover 显示真实推断类型，`typeDefinition` 跳到推断类，`.` 补全列出推断类型成员；
  * 负向靶 `BrokenJava11.java` 验证 `var x = null;` 与字段使用 `var` 精准报编译错；
  * 写 Java 17 语法（如 `record`）在 `--release 11` 下必须报错（验证语法版本同步生效）。

#### Java 17（复用并扩充 `F2: test-fixtures/gradle-java-multi/`，Gradle KTS + `toolchain = 17`）
* **必测语法**：`record`（规范/紧凑构造器、访问器、嵌套 `record`）、`sealed` / `permits` / `final` / `non-sealed`、文本块 `"""..."""`、`switch` 表达式（`->`、`yield`）、`instanceof` 模式匹配、**JPMS `module-info.java`**（`requires` / `exports`）。
* **必测标准库**：`Stream.toList()`、`HexFormat`、`RandomGenerator`。
* **专项断言**：
  * `new UserRecord("alice", 18)` 在 `literals` 模式正确显示组件参数名 Inlay Hint；
  * `sealed interface` 的 `implementation` 与 `typeHierarchy` 列出全部 `permits` 子类；
  * `module-info.java` 导出与跨模块可见性零误报；
  * 纯 Java Gradle 工程下验证 **Kotlin 引擎保持未初始化**（`T2.2`）；
  * IDEA 风格 Formatting 格式化文本块和 `switch` 表达式后二次运行 diff 为空。

#### Java 21（新增 `test-fixtures/java21-gradle/`，Gradle KTS + `toolchain = 21`）
* **必测语法**：`switch` 类型模式匹配（`case String s ->`、`case null, default ->`）、`when` 守卫子句、`record` 嵌套解构模式（`Box(Pair(var a, var b))`）、未命名变量 `_`。
* **必测标准库**：虚拟线程 `Thread.ofVirtual()` / `Executors.newVirtualThreadPerTaskExecutor()`、`SequencedCollection`（`getFirst()` / `reversed()`）。
* **专项断言**：
  * 模式变量与解构变量执行 `rename` / `documentHighlight` / `references` 严格限定在所属分支作用域内；
  * 新 AST 节点在 `InlayHintProvider`、`SemanticTokens`、`SelectionRange` 中无 NPE、无漏高亮。

#### Java 25（新增 `test-fixtures/java25-standalone/`，单文件 + `referencedLibraries`）
* **必测语法**：JEP 512 紧凑源文件与实例 `void main()`、JEP 513 灵活构造器体（`super(...)` 前前置校验）、JEP 511 `import module java.base;`。
* **外部依赖**：`lib/helper-lib.jar`（通过 `kb.java.referencedLibraries` 注入）。
* **专项断言**：
  * 紧凑源文件 / 实例 `void main()` 准确生成 Run/Debug CodeLens，支持临时 `javac` 编译、断点命中源码映射、Stop 与 Restart；
  * `import module java.base;` 零误报，且 `source.organizeImports` 不误删该语句；
  * `launch.json` 中 `classPaths` 验证默认、含 `"$Auto"` 合并、无 `"$Auto"` 覆盖三种策略。

### 3.2 Java 通用标准断言清单（26 项，覆盖核心 LSP + 边界 + 文件重构 + 并发）

| 类别 | 编号 | 检查项 | 通过标准 |
| :--- | :--- | :--- | :--- |
| **1. 诊断** | `D1` | 合法靶文件零误报 | `Error` 级诊断数为 `0`（含 Lombok、APT、JPMS） |
| | `D2` | 负向靶精准报错 | `BrokenJava*.java` 在目标符号处报 `Error` 且消息匹配关键字 |
| | `D3` | 未就绪与同步期静默 | 收到 `kb/updateWorkspace` 前及 `syncing=true` 时不闪红、不缓存残缺会话 |
| | `D4` | 无用导入与删除清诊断 | 未使用/重复/冗余导入标 `Unnecessary`（保护 Javadoc 引用）；关闭/删除/重命名文件立即清空旧 URI 诊断（Contract 8、10） |
| **2. 导航与反编译** | `N1` | 源码定义跳转 | `definition` 精确命中声明位置（含跨模块、重载构造函数、Lombok 字段回跳，Contract 16） |
| | `N2` | JAR 三态与反编译二次导航 | `-sources.jar`、无源码含 `$1`/`Companion` 内部类 JAR、JDK `jrt:/` 均返回有效 `kb-jar://` / `kb-class://` URI，且虚拟文档内二次 Hover/跳转/大纲有效（B1、E2、T4.8） |
| | `N3` | 类型定义与实现 | `typeDefinition`（`var`）与 `implementation`（`sealed`）完整命中 |
| | `N4` | 引用与层级 | `references`、`callHierarchy`、`typeHierarchy` 无跨兄弟模块泄漏 |
| **3. 阅读辅助** | `R1` | Hover 与独立锚点 | 返回准确签名与推断类型；同文件多处 `String` 返回各自独立 `Hover.range` 与 `originSelectionRange`（T4.1–T4.2） |
| | `R2` | SignatureHelp | 括号内返回正确重载集合与 `activeParameter` |
| | `R3` | Inlay Hints（`literals`） | 仅字面量/类字面量显示真实参数名；跳过 `println`/单参 setter/注解/合成名；禁止 `name#arity` 模糊回退 |
| | `R4` | Inlay Hints（`all` / `none`） | `all` 显示非常量实参（跳过同名实参）；`none` 无参数提示但保留 Cron |
| | `R5` | SemanticTokens / 结构 | Token 长度为 5 的倍数；`documentSymbol`/`foldingRange`/`selectionRange` 完整 |
| **4. 补全与重构** | `E1` | 补全、驼峰与排序契约 | `.`、作用域、驼峰缩写、`@` 注解括号属性、`labelDetails` 包路径展示、`set` 不被 `get` 污染、`new Clazz()` 不重复 `()`（Contract 15–20） |
| | `E2` | Rename 重构 | `prepareRename` 校验通过，执行后跨引用更新且 0 新报错 |
| | `E3` | CodeAction 与导入排序 | QuickFix 与 `source.organizeImports` 遵守 IDEA 分组排序（不误删 `import module`） |
| | `E4` | Formatting 幂等 | IDEA 风格二次格式化 diff 为空且语法完整 |
| | `E5` | 文件与包重构闭环 | 新建空文件骨架与无陈旧缓存、改 `public class` 同步文件名、`workspace/willRenameFiles` 移动文件/包目录更新 `package` 与全工作区导入、`package_mismatch` 修复（Contract 11–14） |
| **5. 编码与并发** | `C1` | UTF-16 / CRLF / 路径边界 | 含中文、Emoji（代理对）、`\r\n` 及含空格/中文路径的文件，诊断/Hover/跳转/重命名无偏移（B3） |
| | `C2` | 并发编辑与请求取消 | 高频并发 `didChange` + `completion` + `$/cancelRequest` 线程安全、无缓冲漂移、无 `AssertionError`（B4、Contract 2） |
| **6. 运行与调试** | `X1` | CodeLens 识别 | 标准 `main`、实例 `main`、JUnit `@Test` 准确出镜头，非入口不误出 |
| | `X2` | Run / Restart 稳定性 | `noDebug: true` 连续 Restart 保持 `noDebug` 且重编最新代码 |
| | `X3` | Debug 断点与反编译映射 | 源码（含单文件）与反编译 `.class` 断点均准确命中并映射行号，可读局部变量 |
| | `X4` | Hot Code Replace | 方法体热替换成功；结构变更明确报错且不推进基线 |
| | `X5` | 跨平台命令与进程安全 | Windows `.bat`/`.cmd` 引号与元字符转义、控制字符拒绝、停止构建/调试时进程树彻底清理（Linux/macOS/Windows） |
| | `X6` | 多模块 Launch 隔离 | 启动 `classPaths` 仅包含当前模块及传递依赖，测试 `main()` 优先加载 `test-classes` |

### 3.3 声明式 Spec 格式（代码锚点定位，禁止硬编码行号）

```json
{
  "target": "gradle-java-multi",
  "javaRelease": "17",
  "files": {
    "valid": "app-cli/src/main/java/demo/v17/RecordsAndSealed.java",
    "broken": "app-cli/src/main/java/demo/v17/BrokenJava17.java"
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

## 4. Kotlin 与 Gradle KTS 测试标靶（按 5 大边界场景横向拆分）

Kotlin 2.x 语法统一收敛在 K2 FIR + Analysis API，无需像 Java 那样按 5 个 LTS 版本纵向拆靶；Kotlin 的高风险区集中在 **K2 Standalone 之外的互调、插件、脚本宿主、反编译与会话生命周期**，因此按 **5 个正交边界场景** 建靶（复用 F3 / F4 / F7 并补齐缺口）：

| 编号 | 标靶场景（对应夹具） | 覆盖重点 | 专项断言 |
| :--- | :--- | :--- | :--- |
| **K1** | **Kotlin 核心语言与 KSP**<br>（复用并扩充 `F3: gradle-kotlin-multi/`） | `data class`、`sealed class/interface`、协程 `suspend`、`inline`/`reified`、扩展函数/属性与自动导入、具名/默认参数、`vararg`、`import kotlin.math.min/max` 多文件 Facade、KSP 生成源码根、JUnit `@Test`（含反引号方法名） | 1. K2 补全/跳转/Hover/Rename/Organize Imports 全通，同文件多处 `String` 独立 range；<br>2. `literals` 下具名参数不重复提示、`vararg` 仅首参提示 `...name =`、`all` 下同名实参抑制；<br>3. 未解析调用**禁止**按位置下标强行对齐参数名；<br>4. 顶层 `fun main()` 出 Run/Debug CodeLens，成员 `fun main(x: Int)` 不误出；<br>5. `@kotlin.Metadata` 路由反编译与 `kb-kt-jar://` 二次导航正常 |
| **K2** | **Java ↔ Kotlin 双向互调**<br>（复用并扩充 `F4: kb-ecosystem-fixture/`） | `K2JavaStub` 注解全集（`@JvmStatic`、`@JvmOverloads`、`@JvmField`、`@file:JvmName`、`companion object`、默认参数、泛型可空性）；未保存 Java 内存注入 `SharedDocumentStore`；Kotlin 调无 `-parameters` Java JAR/接口抽象方法；跨语言跳转/引用/Rename | 1. Java 调未编译 Kotlin Stub 0 误报并精准跳回 `.kt`；Kotlin 调未编译 Java 重载 0 误报；<br>2. 仅改 Kotlin 方法体不触发 Java 侧无谓重建，改签名立即失效 Java Stub；<br>3. 恢复 Java 参数名严格按精确字节码 descriptor 或无碰撞源码签名匹配（禁 `name#arity` / `uniqueMatch` / `vFile==null` 兜底）；<br>4. 跨语言 `references` 与 `definition` 双向完整 |
| **K3** | **编译器插件与版本同步**<br>（扩充至 `F3` 或独立子模块） | Gradle Kotlin `compilerOptions.languageVersion` / `jvmTarget` 同步；Spring `all-open` / `no-arg` 等常用编译器插件场景；协程/`inline` 函数断点与 HCR 行为 | 1. `ModuleInfo` 上报的 `kotlinLanguageVersion` / `kotlinJvmTarget` 同步到 K2 模块配置（已落地）；<br>2. 协程与 `inline` 断点行号映射准确；HCR 遇到合成 `$default` 方法变更给出明确失败提示而非静默失效 |
| **K4** | **Gradle Kotlin DSL（`.gradle.kts`）**<br>（复用 `F2` / `F3` / `F4` / `F6`） | `settings.gradle.kts`、`build.gradle.kts`（根 + 子模块）、`gradle/libs.versions.toml`、`plugins {}`、`dependencies {}`、`subprojects {}`、`tasks.register {}`、`HasImplicitReceiver`、Kotlin Assignment 插件（`targetProp = "..."`） | 1. 未导入前与无有效 Gradle 模板 JAR 时**绝不**缓存降级 K2 会话（`hasCachedAnalysis == false`），诊断/InlayHint/补全/Hover/Definition 统一门控；<br>2. 导入后零误报，`libs.xxx` 跳转直达 `libs.versions.toml`（不弹 2-target picker）；<br>3. 补全不生成多余的 `org.gradle.kotlin.dsl.*` 自动 import，不产出重复 Keyword 项；<br>4. `apply(plugin = "java-library")` 具名不提示 |
| **K5** | **普通 `.kts` 与零初始化红线**<br>（复用 `F7: standalone-and-empty/` + `F1`/`F2`） | 置于 Gradle 工作区内部与外部的普通 `.kts` 脚本；纯 Java 工程（F1 / F2）仅打开 `.java` | 1. 置于 Gradle 工作区内的普通 `.kts` **绝不**借用 `ws.getScriptClasspath()`，仅加载内置 `kotlin-stdlib`；<br>2. 局部定义跳转与偏移映射准确；<br>3. F1 / F2 纯 Java 工程打开 `.java` 时 Kotlin 引擎保持未初始化（`T2.2`） |

---

## 5. BSP（Maven & Gradle 构建集成与生命周期）测试标靶

BSP 标靶验证构建模型解析、多模块依赖图、缓存/降级、子目录发现、构建任务与调试委托，覆盖 `kb-plugin-maven`、`kb-plugin-gradle` 及对应 VS Code 扩展：

| 编号 | 标靶场景（对应夹具） | 覆盖重点 | 核心断言 |
| :--- | :--- | :--- | :--- |
| **B-MVN** | **Maven 多模块 Reactor**<br>（复用 `F1: maven-java-multi/`） | 父 POM 属性递归继承 `${xx.version}`、BOM、`mod-api` → `mod-service` 传递依赖、无关兄弟模块 `mod-isolated`、自定义 `settings.xml` / `localRepository` / `activeProfiles` / `offline`、`compile`/`runtime`/`testCompile`/`testRuntime` 四 Scope 隔离、自定义 `target/test-classes` | 1. 扩展侧 `collectVisibleLaunchModules` 与服务端 `WorkspaceIndex.collectVisibleModules` 隔离结果一致；<br>2. 冷启动编译优先复用 `kb-maven` API（遵守 `settings.xml` / `activeProfiles` / `offline` / `kb.maven.javaHome`）；<br>3. `pom.xml` 子模块导航、属性补全、Effective POM、原生 `TaskProvider`（`compile`/`package`/`test`/`clean` + `$kb-maven` problemMatcher）正常 |
| **B-GRD** | **Gradle Groovy DSL + Composite / `buildSrc`**<br>（复用 `F6: gradle-groovy-composite/`） | 多模块 `settings.gradle`、`build.gradle`（Groovy DSL）、`includeBuild(...)` Composite Build、`buildSrc` 自定义插件、自定义 `buildDir`、`libs.versions.toml`、同步失败回退 Last-Known-Good（LKG）快照、Gradle 委托 Run/Debug/Test | 1. `includeBuild` 与 `buildSrc` 依赖图、源码根导入完整；<br>2. 导入失败时保留 LKG 快照（`stale: true`）且侧边栏 4 状态（Loaded / Stale / Failed / Empty）正常展示，不清空可用工作区；<br>3. 委托启动/测试与 `Ctrl+Shift+F5` 连续 Restart 遵循单次 `terminated` 握手；<br>4. 原生 `TaskProvider`（`build`/`assemble`/`test`/`clean` + `$kb-gradle` problemMatcher）与 Groovy DSL 高亮/补全/子模块导航正常 |
| **B-AGP** | **AGP（Android）多模块与子目录嵌套**<br>（复用 `F5: gradle-agp-multi/`） | `:android-lib` + `:android-app`、`android/` 子目录嵌套（`projectPaths`）、多 variant `classesDirs`（过滤 `debugUnitTest`/`debugAndroidTest`）、`R`/`BuildConfig` 生成源码根、`android { compileSdk ... }` DSL 跳转 | 1. 子目录嵌套项目可自动发现、Link Project 与相对路径映射准确（对齐 B4）；<br>2. `classesDirs` 严格过滤测试 variant；<br>3. 无 Android SDK 时走契约回归，有 `ANDROID_HOME` 时自动加跑真实导入（`T8.3`） |
| **B-EMP** | **空工作区与独立文件门控**<br>（复用 `F7: standalone-and-empty/`） | 无 `pom.xml` / `build.gradle(.kts)` 的纯空目录与独立 `.java` / `.kt` 文件 | 1. 纯空目录验证 `kb.maven.hasProjects=false`、`kb.gradle.hasProjects=false`、侧边栏隐藏且不误拉起 `kb-jvm-server`（`T7.4`）；<br>2. 单文件编辑/运行/调试不崩溃 |
| **B-VER** | **多模块混合 Java 版本同步**<br>（新增 `test-fixtures/version-sync-matrix/`） | 同一多模块仓库内 `mod-java8`（release 8）与 `mod-java21`（release 21）共存，以及动态修改 `pom.xml` / `build.gradle.kts` 升级 Java 版本 | 1. 两个模块在同一工作区下分别按 Java 8 与 Java 21 语法检查（`mod-java8` 写 `var`/`record` 报红，`mod-java21` 通过）；<br>2. 修改构建文件 Java 版本并 Sync 后，LSP 诊断与增量编译目标版本自动同步更新 |

---

## 6. LSP 与构建工具语法版本同步规范（现状 vs 目标）

为保证 `pom.xml` / `build.gradle(.kts)` 是**唯一语法版本数据源**，明确列出当前实现状态与待补改造项：

### 6.1 实现状态对照

| 项目 | 现行实现状态 | 规范要求 |
| :--- | :--- | :--- |
| **版本字段粒度** | `ModuleInfo` 已包含 `targetJavaVersion`、`sourceJavaVersion`、`enablePreview`、`kotlinLanguageVersion`、`kotlinJvmTarget`（缺失时回退 `WorkspaceContext`） | 按模块下沉，缺失时回退工作区级 |
| **Maven 版本提取** | `MavenProjectImporter` + `EffectivePomParser` 已按模块提取 `maven.compiler.release` / `target` / `source` 及 `--enable-preview` | 不提取 `kotlin-maven-plugin`（遵守 Kotlin+Maven Out of Scope） |
| **Gradle 版本提取** | `kb-init.gradle` + `GradleProjectImporter` 已按模块提取 Java 编译版本、`--enable-preview` 以及 Kotlin `compilerOptions.languageVersion` / `jvmTarget` | 与 `build.gradle(.kts)` 为单一数据源 |
| **JDK 8 私有 API 兼容** | `JavaCompilerEngine` 已在 LSP 分析与增量编译两处检测 JDK 8 `jre/lib/rt.jar` 等库并兼容 `sun.misc.*` 等内部 API | 配置真实 JDK 8 `kb.java.javaHome` 时按策略兼容 |
| **`--enable-preview` 约束** | `JavaCompilerEngine` 仅在模块目标版本等于当前运行时主版本（`Runtime.version().feature()`）时传递 `--enable-preview` | 避免 `javac` 因版本不匹配启动报错 |
| **Kotlin K2 平台版本** | `K2WorkspaceSpecBuilder` 读取模块级 `kotlinJvmTarget` / `targetJavaVersion`，`K2AnalysisFacade` 据此构造对应 `JvmPlatform` | 独立模块不再硬编码 `defaultJvmPlatform` |

---

## 7. VS Code 插件原生交互层（Layer 2）验收清单

Layer 2（`@vscode/test-electron` 加载真实打包的 `kb-java` + `kb-gradle` + `kb-maven`）重点覆盖纯后端单测和轻量 mock 桩测不到的胶水层与真实 VS Code 宿主行为：

1. **三扩展清单与跨扩展激活闭环**：`kb-java` / `kb-gradle` / `kb-maven` 版本号一致，跨扩展激活顺序（`kb-gradle` / `kb-maven` → `kb-java` 工作区总线）稳定无竞态。
2. **配置下发闭环**：修改 `kb.java.javaHome`、`kb.java.referencedLibraries`、`kb.java.inlayHints.parameterNames` 后，真实触发 `workspace/didChangeConfiguration` 并刷新诊断与 Inlay Hints。
3. **原生命令与状态栏**：`kb.java.toggleInlayHintsMode`（`literals` ↔ `all`）、`kb.java.showStatusMenu`、`kb.java.recheckWorkspace`、`kb.java.hotCodeReplace`。
4. **Explorer 视图联动**：`Java Projects` 与 `External Libraries` 视图在多项目间切换、`Locate in Java Projects`、`Locate in External Libraries`（含 `kb-jar://` / `kb-kt-jar://` 反编译文件回定位）。
5. **原生 `TaskProvider` & `ProblemMatcher`**：`vscode.tasks.fetchTasks()` 发现 `kb-gradle` 与 `kb-maven` 任务，故意引入编译错误后 Problems 面板出现对应文件与行列诊断。
6. **原生 `TestExplorer`**：`kb-java-tests` 控制器发现 Java / Kotlin `@Test` 类与方法，支持工作区同步自动刷新、测试文件保存增量刷新、Run / Debug 调度与真实结果状态回填。
7. **真实 Debug / Restart 生命周期**：验证 `launch.json`（含 `classPaths` 的 `$Auto` 合并与覆盖）、CodeLens Run（`noDebug: true` 重启保留）、单文件 `.java` 断点与 Restart、HCR 失败弹窗重启。

---

## 8. 分阶段落地路线图

| 阶段 | 交付物 | 验收标志 | 状态 |
| :--- | :--- | :--- | :---: |
| **Phase 1：Java 标靶补齐** | 在 `test-fixtures/` 下补齐 `java8-maven/`、`java11-maven/`、`java21-gradle/`、`java25-standalone/`（复用 `F1`/`F2`）+ `test-fixtures/specs/java*.spec.json` + `extensions/scripts/test-matrix-lsp.mjs` | 5 个 Java 版本 26 项断言 100% 绿灯 | ✅ 已落地 |
| **Phase 2：Kotlin & KTS 标靶补齐** | 在 `F3`/`F4`/`F7` 基础上补齐 `K1–K5` 声明式 `specs/*.spec.json`（含 `K2JavaStub` 全注解、参数名精确恢复、降级门控、普通 `.kts` 隔离、纯 Java 零初始化） | `K1–K5` 全绿 | ✅ 已落地 |
| **Phase 3：BSP & 模块级版本同步** | `ModuleInfo` 模块级版本下沉 + Maven/Gradle 提取补全 + `JavaCompilerEngine` / `K2AnalysisFacade` 消费改造 + `test-fixtures/version-sync-matrix/` + `B-MVN`/`B-GRD`/`B-AGP`/`B-EMP`/`B-VER` spec | 多模块混编不同 Java 版本自动同步，后端 JDK 版本不足明确提示，隔离与 LKG 降级全绿 | ✅ 已落地 |
| **Phase 4：VS Code Extension Host** | `extensions/scripts/test-vscode-host/`（`@vscode/test-electron` 加载真实三扩展）+ Test Explorer 自动刷新与结果回填 | 第 7 节 7 大项全部绿灯并接入 CI 发版门禁 | ✅ 已落地 |
