# KB JVM Platform — 全场景端到端测试目标树与覆盖矩阵

> 目标：通过 **7 套标准化目标被测项目（`test-fixtures/`）** + **5 项横向边界维度** + **后端单 JVM 插件化集成测试（`FullEcosystemE2ETest`）** + **VS Code 扩展与真实 `--stdio` JSON-RPC 接入测试（`test-vscode-e2e.mjs`）**，从大功能拆解到叶子节点实现全链路自动化回归，杜绝“测试全绿但编辑器内漏测（如 `import kotlin.math.min/max` 无反应、同名 `String` 悬浮黏滞）”的盲区。
>
> **平台支持边界约定**：
> * **前端 3 插件形态**：取消 Java/Kotlin 分开下载与动态 JAR 加载模式；前端统一为 **3 个 VS Code 扩展**：**Java/Kotlin 统一 LSP 插件（`kb-java`）** + **Maven 插件（`kb-maven`）** + **Gradle 插件（`kb-gradle`）**。后端仍保持 Gradle 多模块拆分（`kb-jvm-server` 聚合 `kb-semantic-core` 与 `kb-kotlin-core`）。
> * **Maven 生态**：专注 **Java 多模块 / 单模块**（含 Lombok / APT / 多 Scope / Reactor 传递依赖）。
> * **Gradle 生态**：覆盖 **Java 多模块、纯 Kotlin 多模块、Java/Kotlin 混合多模块、AGP（Android）多模块、KTS & Groovy DSL、Composite Build / `buildSrc`**。
> * **明确不做**：**Kotlin + Maven**（`kotlin-maven-plugin`）组合不纳入支持与测试范围；若在 Maven 目录中意外打开 `.kt` 文件，按裸单文件降级处理，保证不崩溃。

---

> * 除上述 7 套核心跨生态夹具（`F1`–`F7`）外，`test-fixtures/` 还包含 `java8-maven/`、`java11-maven/`、`java21-gradle/`、`java25-standalone/`、`version-sync-matrix/` 等 Java LTS / 版本同步靶及声明式 `specs/`，详情见 [quality-target-matrix.md](quality-target-matrix.md)。

## 一、7 套标准化目标被测项目矩阵（`test-fixtures/`）

| 编号 | 夹具目录 | 项目形态 | 核心覆盖点 | 当前状态 |
| :--- | :--- | :--- | :--- | :---: |
| **F1** | `test-fixtures/maven-java-multi/` | Java Maven 多模块 | 真实 `MavenProjectImporter` reactor 坐标识别、compile/runtime/testCompile/testRuntime 严格隔离、无关模块隔离、Lombok（`@Data`/`@Builder`）+ APT `generatedSourceRoots`、JDK 8 / 17 / 21 语法与 CRLF/UTF-16 边界 | ✅ 已建 |
| **F2** | `test-fixtures/gradle-java-multi/` | Gradle Java 多模块 | 真实 `GradleProjectImporter` `project` 依赖导入、`build.gradle.kts` 脚本跳转；**纯 Java Gradle 项目下验证 Kotlin 引擎保持未初始化（零开销）** | ✅ 已建 |
| **F3** | `test-fixtures/gradle-kotlin-multi/` | Gradle Kotlin 多模块 | 纯 Kotlin 多模块导入、跨模块接口/实现/重载顶层函数/扩展函数、`import kotlin.math.min/max`、KSP 生成源码根、`kb-kt-jar://` 虚拟文档与重载跳转 | ✅ 已建 |
| **F4** | `test-fixtures/kb-ecosystem-fixture/` | Gradle Java/Kotlin 混合多模块 | 双向未编译实时互通（Kotlin 调未编译 Java 静态重载 + Java 调未编译 Kotlin `*Kt` Stub 并跳回 `.kt`）、多处 `String` 独立 `Hover.range` / `originSelectionRange`、虚拟文档二次导航 | ✅ 已建 |
| **F5** | `test-fixtures/gradle-agp-multi/` | Gradle AGP（Android）多模块 | `:android-lib` + `:android-app`、`android/` 子目录嵌套形态（`projectPaths`）、多 variant `classesDirs`（过滤 `debugUnitTest`/`debugAndroidTest`）、`R`/`BuildConfig` 生成源码根、`android { compileSdk ... }` DSL 跳转（无 Android SDK 时走契约回归，有 `ANDROID_HOME` 时自动加跑真实导入） | ✅ 已建 |
| **F6** | `test-fixtures/gradle-groovy-composite/` | Gradle Groovy DSL + Composite / `buildSrc` | `build.gradle` / `settings.gradle` Groovy DSL 高亮与补全、`includeBuild(...)`、`buildSrc` 自定义插件与 `gradle/libs.versions.toml`（Version Catalog）依赖图导入 | ✅ 已建 |
| **F7** | `test-fixtures/standalone-and-empty/` | 裸单文件 & 空工作区 | 无 `pom.xml`/`build.gradle` 时的单 `.java`/`.kt` 语法诊断、基础补全与直接运行；纯空目录验证 `kb.maven.hasProjects=false` / `kb.gradle.hasProjects=false` 侧边栏隐藏且不误拉起 `kb-jvm-server` | ✅ 已建 |

### 当前已落地夹具结构（F4：`test-fixtures/kb-ecosystem-fixture`）

```text
test-fixtures/kb-ecosystem-fixture/
├── settings.gradle.kts                      # 多模块 Gradle KTS
├── build.gradle.kts                         # 根脚本（含 kotlin.math.max 等脚本语义）
├── mod-core/                                # 底层共享模块（被 mod-mixed 依赖）
│   └── src/main/
│       ├── java/demo/core/CoreUtil.java     # Java 工具类、Javadoc、静态方法
│       └── kotlin/demo/core/CoreModels.kt   # Kotlin 接口/实现（Greeter/DefaultGreeter）与自定义重载顶层函数
├── mod-mixed/                               # 混合 Java + Kotlin 业务模块（依赖 mod-core）
│   └── src/
│       ├── main/java/demo/mixed/
│       │   ├── JavaMathHelper.java          # 未编译 Java 静态重载方法 clamp(int/double)
│       │   ├── MultiStringJava.java         # 多处 String 出现、跨模块调用、调用未编译 Kotlin *Kt Stub
│       │   └── BrokenJava.java              # 故意制造未解析符号与类型不匹配
│       ├── main/kotlin/demo/mixed/
│       │   ├── KotlinMathExt.kt             # import kotlin.math.min/max、java.lang.Math.abs、demo.mixed.JavaMathHelper.clamp、多处 String、顶层函数 clampScore
│       │   └── BrokenKotlin.kt              # 故意制造未解析符号与返回类型不匹配
│       └── test/
│           ├── java/demo/mixed/MixedJavaTest.java
│           └── kotlin/demo/mixed/MixedKotlinTest.kt
└── mod-isolated/                            # 无关兄弟模块（严禁被 mod-mixed 可见）
    └── src/main/
        ├── java/demo/isolated/SecretJava.java
        └── kotlin/demo/isolated/SecretKotlin.kt
```

---

## 二、5 项横向边界维度（内嵌于 F1～F7）

不额外增加零散工程，而是将 5 类高频边界直接内嵌到上述 7 套夹具的指定文件中，确保每次 E2E 必测：

| 边界维度 | 覆盖内容 | 承载夹具 | 针对的高频回归 |
| :--- | :--- | :--- | :--- |
| **B1. 第三方 JAR 三态** | ① 带 `-sources.jar` 的库；② 无源码仅 `.class`（含内部类 `$1`/`Companion`）的 JAR；③ JDK `jrt:/` 与 `kotlin-stdlib` 多文件 Facade（`kotlin.math.min`/`max`） | F1、F3、F4 | Vineflower 反编译缺内部类、多平台 `-sources.jar` 路径找不到、虚拟文档 `kb-jar://` / `kb-kt-jar://` 二次跳转失效 |
| **B2. 多 JDK 与新语法 / JPMS** | JDK 8 / 11 / 17 / 21 / 25 兼容目标模块（`record`、`sealed`、模式匹配、`module-info.java`、紧凑源文件、`import module`） | F1、F2 及版本靶工程 | `--release` 参数错误、JDK 8 `rt.jar`/`javax.*` 缺失、JPMS 导出检查误报 |
| **B3. 编码与路径边界** | 中文注释与标识符、Emoji（UTF-16 代理对）、Windows `\r\n`（CRLF）换行、含空格/中文的子目录路径 | F1、F4 | `Position`/`Range` 偏移错位导致 Hover/跳转/重命名错行或截断 |
| **B4. 子目录嵌套项目（`projectPaths`）** | 根目录不是构建根，真实构建项目位于子目录（如 `android/`、`backend/`） | F5 | 类似 Flutter/Monorepo 工程结构，验证子目录自动发现、Link Project 与相对路径映射 |
| **B5. 运行与断点调试入口** | 标准 `main` 方法、JUnit 测试方法、以及可在反编译 `.class` 上设断点的目标类 | F1、F2、F4 | CodeLens 丢失、Run/Debug 拼接 `runtimeClasspath` 漏传递依赖或错用 `compileClasspath`、反编译行号断点偏移 |

---

## 三、测试目标功能树（Domain -> Capability -> Leaf ID）

### Domain 1：工作区模型、模块隔离与混合互操作（`T1.*`）
| 叶子 ID | 测试目标 | 验证点 | 夹具 | 执行器 |
| :--- | :--- | :--- | :---: | :--- |
| `T1.1` | 跨模块依赖可见性 | `mod-mixed` 中的 Java/Kotlin 均可解析 `mod-core` 中的类与接口（0 Error） | F1–F5 | `FullEcosystemE2ETest` |
| `T1.2` | 无关兄弟模块隔离 | `mod-mixed` 无法解析 `mod-isolated` 的 `SecretJava` / `SecretKotlin` | F1–F4 | `FullEcosystemE2ETest` |
| `T1.3` | Main / Test Scope 隔离 | `main` 不可见 `test` 源码与 `testCompile` 依赖；`test` 可见 `main`+`test` | F1–F4 | `FullEcosystemE2ETest` |
| `T1.4a` | Kotlin 调未编译 Java | `KotlinMathExt.kt` 导入并调用未编译 `JavaMathHelper.clamp`（0 Error） | F4 | `FullEcosystemE2ETest` + `test-vscode-e2e.mjs` |
| `T1.4b` | Java 调未编译 Kotlin Stub | `MultiStringJava.java` 调用未编译 `KotlinMathExtKt.clampScore`（0 Error + 跳回 `.kt`） | F4 | `FullEcosystemE2ETest` + `test-vscode-e2e.mjs` |
| `T1.5` | Gradle KTS & Groovy DSL 脚本解析 | `build.gradle.kts` 的 `import kotlin.math.max` 与 `build.gradle` Groovy DSL 均正常解析 | F2–F6 | `FullEcosystemE2ETest` |

### Domain 2：单 JVM 统一运行时与内部模块编排（`T2.*`）
| 叶子 ID | 测试目标 | 验证点 | 夹具 | 执行器 |
| :--- | :--- | :--- | :---: | :--- |
| `T2.1` | 单 JVM 统一后端内置双语言引擎启动 | `kb-jvm-server` 静态集成 `kb-semantic-core` 与 `kb-kotlin-core` 无依赖冲突，Java/Kotlin 请求按语言与 Scheme 精确路由 | F4 | `FullEcosystemE2ETest` + `test-vscode-e2e.mjs` |
| `T2.2` | 纯 Java 场景 Kotlin 引擎零初始化 | 在 F1（Maven Java）与 F2（Gradle Java）下，仅打开 `.java` 时 Kotlin 引擎保持未初始化（零额外开销） | F1、F2 | `KbJvmLanguageServerTest` + `FullEcosystemE2ETest` |
| `T2.3` | 共享未保存文档缓冲 | `didChange` 增量编辑后，宿主 `SharedDocumentStore` 立即持有最新文本 | F4 | `FullEcosystemE2ETest` |
| `T2.4` | 真实 `--stdio` JSON-RPC 传输纯净 | `stdout` 仅含合法 LSP 帧，所有日志仅走 `stderr`，支持完整 `initialize`/`shutdown` | F4 | `test-vscode-e2e.mjs` |

### Domain 3：诊断（`T3.*`）
| 叶子 ID | 测试目标 | 验证点 | 夹具 | 执行器 |
| :--- | :--- | :--- | :---: | :--- |
| `T3.1` | 合法 Java + 混合 Stub / Lombok 零假报错 | `MultiStringJava.java` 及 Lombok/APT 生成源码调用 Error 数为 0 | F1、F4 | `FullEcosystemE2ETest` |
| `T3.2` | 真实 Java 错误精准上报 | `BrokenJava.java` 报出 Error 诊断且 Range 覆盖完整标识符 | F4 | `FullEcosystemE2ETest` |
| `T3.3` | 合法 Kotlin（含 `import kotlin.math.min/max`）零假报错 | `KotlinMathExt.kt` 诊断 Error 数为 0 | F3、F4 | `FullEcosystemE2ETest` |
| `T3.4` | 真实 Kotlin 错误可读消息 | `BrokenKotlin.kt` 报出 Error，且消息为人类可读文案（非裸 `UNRESOLVED_REFERENCE` 枚举名） | F3、F4 | `FullEcosystemE2ETest` |
| `T3.5` | `kb/syncStatus` 同步期抑制 | `syncing=true` 时不发布假错误，`syncing=false` 后恢复诊断 | F4 | `FullEcosystemE2ETest` |

### Domain 4：导航、Hover 与多同名符号精确锚点（`T4.*`）
| 叶子 ID | 测试目标 | 验证点 | 夹具 | 执行器 |
| :--- | :--- | :--- | :---: | :--- |
| `T4.1` | Java 多处 `String` 独立 `originSelectionRange` | `MultiStringJava.java` 中第 1 个与第 2 个 `String` 返回不同行的 `LocationLink.originSelectionRange` | F4 | `FullEcosystemE2ETest` + `test-vscode-e2e.mjs` |
| `T4.2` | Java 多处 `String` 独立 `Hover.range` | 同文件不同行的 `String` 返回各自的 `Hover.range`，杜绝悬浮框黏滞 | F4 | `FullEcosystemE2ETest` + `test-vscode-e2e.mjs` |
| `T4.3` | Kotlin `import kotlin.math.min` / `max` 重载识别 | Hover 展示重载签名且 `Hover.range` 精准指向 `min`/`max`；Definition 返回 `LocationLink` 含精确 `originSelectionRange` 与 `kb-kt-jar://` 目标 | F3、F4 | `FullEcosystemE2ETest` + `test-vscode-e2e.mjs` |
| `T4.4` | Kotlin 多处 `String` 独立 `originSelectionRange` 与 `Hover.range` | `KotlinMathExt.kt` 中不同行的 `String` 返回各自独立范围 | F3、F4 | `FullEcosystemE2ETest` + `test-vscode-e2e.mjs` |
| `T4.5` | Java 跨模块 Definition / References / Implementation | `CoreUtil` 跨模块跳转、查找引用、接口实现定位、Lombok getter 跳字段 | F1、F4 | `FullEcosystemE2ETest` |
| `T4.6` | Kotlin 跨模块 Definition / Implementation / References | `Greeter` / `DefaultGreeter` 跨模块跳转、类与方法实现、引用查找 | F3、F4 | `FullEcosystemE2ETest` |
| `T4.7` | 跨语言跳转（Java → `.kt` & Kotlin → `.java`） | `MultiStringJava.java` 跳 `KotlinMathExt.kt`；`KotlinMathExt.kt` 跳 `JavaMathHelper.java` | F4 | `FullEcosystemE2ETest` + `test-vscode-e2e.mjs` |
| `T4.8` | JAR 三态解析与虚拟文档二次导航 | `kb/resolveJarEntry` 解析 `-sources.jar`、无源码含内部类 JAR、JDK `jrt:/` 与 `kb-kt-jar://`，且虚拟文档内可二次 Hover/跳转 | F1、F3、F4 | `FullEcosystemE2ETest` + `test-vscode-e2e.mjs` |

### Domain 5：代码补全（`T5.*`）
| 叶子 ID | 测试目标 | 验证点 | 夹具 | 执行器 |
| :--- | :--- | :--- | :---: | :--- |
| `T5.1` | Kotlin 限定 `import` 补全（标准库重载） | `import kotlin.math.mi` 补全出 `min`；`import java.lang.Math.ma` 补全出 `max` | F3、F4 | `FullEcosystemE2ETest` + `test-vscode-e2e.mjs` |
| `T5.2` | Kotlin 限定 `import` 补全（项目自定义顶层函数/类） | `import demo.core.` 补全出 `Greeter` 与顶层函数 `clampRange` | F3、F4 | `FullEcosystemE2ETest` |
| `T5.3` | Kotlin 成员补全、类型位 `:`、Postfix `.sout` 与顶层函数自动导入 | 覆盖 `.` 成员、`:` 类型、`.sou` Postfix 及裸敲 `min` 自动导入 | F3、F4 | `FullEcosystemE2ETest` |
| `T5.4` | Java 成员补全、全局类自动导入、`@` 注解与 Postfix | `CoreUtil.` 成员补全、跨模块类补全、无关模块不出现 | F1、F2、F4 | `FullEcosystemE2ETest` |

### Domain 6：语义高亮、阅读辅助与重构（`T6.*`）
| 叶子 ID | 测试目标 | 验证点 | 夹具 | 执行器 |
| :--- | :--- | :--- | :---: | :--- |
| `T6.1` | Java & Kotlin `semanticTokens/full` | 返回合法 5 元组编码，且覆盖 `import kotlin.math.min/max` 所在行的包名与函数 Token | F3、F4 | `FullEcosystemE2ETest` + `test-vscode-e2e.mjs` |
| `T6.2` | 大纲、全局符号聚合与文档高亮 | `documentSymbol`、`workspace/symbol`（同时聚合 Java + Kotlin 符号）、`documentHighlight`、`foldingRange`、`selectionRange` | F4 | `FullEcosystemE2ETest` + `test-vscode-e2e.mjs` |
| `T6.3` | QuickFix 自动导入与格式化 | Kotlin 未导入 `min` 报 `UNRESOLVED_REFERENCE` 时提供 `Import 'min' (kotlin.math.min)` QuickFix；Java/Kotlin `formatting` 与 `prepareRename` 正常 | F4 | `FullEcosystemE2ETest` |

### Domain 7：VS Code 三扩展接入验证（`T7.*`）
| 叶子 ID | 测试目标 | 验证点 | 夹具 | 执行器 |
| :--- | :--- | :--- | :---: | :--- |
| `T7.1` | 3 扩展清单、版本与契约检查 | `kb-java`（Java/Kotlin 统一 LSP）、`kb-gradle`、`kb-maven` 版本一致、视图门控（`kb.gradle.hasProjects` / `kb.maven.hasProjects`）与语言声明（`java`/`kotlin`/`gradle-groovy`）正确 | — | `test-vscode-e2e.mjs` |
| `T7.2` | 扩展接线、虚拟文档提供器与 Groovy DSL | 激活 `kb-java`（含内置工作区总线、`kb-jar://`/`kb-kt-jar://` 虚拟文档与 `.kt`→`kotlin`/`.java`→`java` 语言模式判定）及 `kb-gradle` Groovy DSL 补全/悬浮 | — | `test-vscode-e2e.mjs` |
| `T7.3` | 真实 `kb-jvm-server --stdio` 协议全链路 | Node 客户端真实拉起 `kb-jvm-server`，通过 JSON-RPC 完成导入、打开、诊断、Hover、Definition、Completion、SignatureHelp、InlayHint、SemanticTokens、References、Implementation、ResolveJarEntry、WorkspaceSymbol、Rename、Formatting、CodeLens 与优雅关闭 | F4 | `test-vscode-e2e.mjs` |
| `T7.4` | 空工作区与裸单文件行为 | 打开 F7 空目录时侧边栏上下文为 `false`、不误启动后端；打开裸 `.java`/`.kt` 时基础能力可用不崩溃 | F7 | `test-vscode-e2e.mjs` |

### Domain 8：构建导入器、AGP/Composite、边界编码与运行调试（`T8.*`）
| 叶子 ID | 测试目标 | 验证点 | 夹具 | 执行器 |
| :--- | :--- | :--- | :---: | :--- |
| `T8.1` | Maven 多模块真实导入闭环 | `MavenProjectImporter` 导入 F1 → 推送至 `kb-jvm-server`，验证 reactor 兄弟模块、Scope 隔离与 Lombok/APT 生成源码 | F1 | `MultiFixtureImporterE2ETest` |
| `T8.2` | Gradle Java / Kotlin / 混合真实导入闭环 | `GradleProjectImporter` 导入 F2/F3/F4 → 推送至 `kb-jvm-server`，验证 `project` 依赖图与 `kotlinDslScripts` | F2–F4 | `MultiFixtureImporterE2ETest` |
| `T8.3` | AGP 多模块与子目录嵌套（`projectPaths`） | F5 多 variant `classesDirs`（过滤 unitTest/androidTest）、`R`/`BuildConfig` 生成源码、子目录 `android/` 发现与 `android {}` DSL 跳转 | F5 | `MultiFixtureImporterE2ETest` |
| `T8.4` | Groovy DSL + Composite Build / `buildSrc` | F6 `includeBuild`、`buildSrc`、`libs.versions.toml` 导入与 `build.gradle` 语法/补全 | F6 | `MultiFixtureImporterE2ETest` |
| `T8.5` | 多 JDK、CRLF 与 UTF-16 代理对偏移 | JDK 8/11/17/21/25 语法与含中文/Emoji/CRLF 文件的诊断、Hover、Definition 行列精确无偏移 | F1、F4 及版本靶 | `FullEcosystemE2ETest` + `test-matrix-lsp.mjs` |
| `T8.6` | 运行与调试闭环（CodeLens + 增量编译 + DAP） | `main`/JUnit CodeLens、`kb/compileWorkspace` 增量编译、`runtimeClasspath` 装配、源码与反编译 `.class` 断点命中 | F1、F2、F4 | `FullEcosystemE2ETest` + `test-launch-plan.mjs` |
