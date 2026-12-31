# kb-lang-platform

面向 VS Code 的分布式 Java / Kotlin / KTS 语言平台与构建工具套件（`Java/Kotlin 语义核心 + Gradle / Maven 独立插件`），采用类似 `clangd` 的独立后端进程架构，围绕**毫秒级 LSP 响应**与 **IntelliJ IDEA 级 Maven / Gradle 工具链体验**设计。

详细架构与通信契约见 [docs/architecture.md](docs/architecture.md)，全模块树形功能清单见 [docs/feature-tree.md](docs/feature-tree.md)。

---

## 目录结构

- `server/`：Gradle 多模块后端（支持 JDK 8+ 目标项目；后端以 `--release 17` 编译，可运行于 JDK 17+，编辑 Java 21+ 项目建议使用 JDK 21+ 运行时）
  - `kb-workspace-api`：共享契约（`WorkspaceContext`、`ModuleInfo`、`DependencyInfo`、`BuildAnalyzerRpc`、`WorkspaceSnapshotCache`）
  - `kb-jvm-server`：单 JVM 统一语言后端（静态集成 `kb-semantic-core` 与 `kb-kotlin-core`，Kotlin 引擎按需惰性初始化）
  - `kb-semantic-core`：Java 语义引擎（LSP4J + `javac` Compiler Tree API + Vineflower JAR 反编译 + DAP 调试）
  - `kb-kotlin-core`：Kotlin / `.gradle.kts` 语义引擎（语法高亮、补全、跳转与未编译 Java Stub 互通）
  - `kb-kotlin-k2`：Kotlin 2.5 K2 Analysis API Standalone 封装层
  - `kb-plugin-gradle`：`kb-gradle-server`（Gradle Tooling API + JSON-RPC + 严格指纹缓存）
  - `kb-plugin-maven` + `kb-maven-worker`：`kb-maven-server`（Maven Resolver / Aether + 隔离工作进程 + `settings.xml` 解析 + 严格指纹缓存）
- `extensions/`：三个独立 VS Code 扩展
  - `kb-java`：Java / Kotlin 统一 LSP 插件（内置 `kb-jvm-server`、粘性工作区总线、`kb-jar://`/`kb-kt-jar://` 虚拟文档与 Java DAP 调试）
  - `kb-gradle`：Gradle 工具窗口、Task 执行器与 Groovy DSL 支持
  - `kb-maven`：Maven 工具窗口与插件托管构建客户端

---

## 核心功能与能力

### 1. Java & Kotlin / `.gradle.kts` 语义能力
- **毫秒级响应**：通过热 `StandardJavaFileManager` 与内存级编译器快照缓存（`CachedSnapshot` / `CachedKotlinSnapshot`），二次 Hover/跳转响应控制在毫秒级。
- **全功能代码导航与补全**：
  - 实时诊断、类型/成员/局部变量与 Postfix 代码补全（`.var`、`.sout`、`.null`、`.notnull`、`.return` 等）
  - Hover 文档、参数提示（Inlay Hints）、签名帮助（Signature Help）
  - 跳转定义（Go to Definition，精准高亮标识符名称）、查找引用（Find References）、接口实现跳转（Go to Implementation）
  - 重命名重构（Rename）、文档大纲（Outline）、工作区符号搜索、语义高亮（Semantic Tokens）
  - CodeLens 运行入口（Java / Kotlin `main` 方法一键运行）
- **第三方 JAR 源码与反编译**：优先定位 `-sources.jar`，缺失时通过内置 Vineflower 自动反编译并以 `kb-jar://` 只读虚拟文档打开。

### 2. Maven 插件（`kb-maven` + `kb-maven-server`）
- **插件托管执行 & Output 面板流式日志**：所有 Goal 直接由插件拉起 `mvn`/`mvnw` 子进程执行，实时 stdout/stderr 输出到 VS Code **`KB Maven`** Output 面板，不占用底部 Terminal。
- **构建控制**：工具栏支持 **Execute Maven Goal...**（输入任意 Goal/参数）与 **Stop Running Maven Build**（构建运行中一键终止）。
- **IDEA 风格工具窗口操作**：生成 Sources 并刷新项目、查看 Effective POM、打开/创建 `settings.xml`、运行插件 Execution、打开或复制仓库地址、分析依赖冲突、切换 Basic Phases 以及显示 ArtifactId/Version。
- **Maven 依赖分析**：按 Compile / Runtime / Provided / Test 分组，标记直接/传递依赖、optional、classifier、type、exclusions 与 Sources 状态，并单独展示版本冲突、重复声明、optional 和缺失源码问题。
- **Maven 高级工作流**：通过 `dependency:analyze` 检查 Used undeclared / Unused declared 依赖，显示 SVG 依赖图，支持 Ignore/Unignore Project、按目录分组模块，以及 Before/After Build Goal hooks。
- **环境与配置文件挂载（导入 & 执行双生效）**：
  - 支持指定 `JAVA_HOME`、`MAVEN_HOME`、自定义 `settings.xml` 与本地仓库路径。
  - 自动解析 `settings.xml` 中的 `<localRepository>`、`<mirrors>`（如国内镜像）、`<offline>` 与 `<activeProfiles>`。
- **Profiles 管理**：自动读取 `pom.xml` 中的 `<profiles>`，支持在侧边栏一键勾选/取消激活状态，并同步作用于依赖解析与 Goal 执行。
- **极速本地导入与按需下载源码**：导入阶段仅做本地解析（不再被缺失 `-sources.jar` 的远程请求阻塞），需要时可通过侧边栏 **Download Sources** 按钮按需拉取源码包。
- **IDEA 风格侧边栏**：Clean / Default / Site 完整生命周期、effective POM 插件及其 execution/goal、依赖树（`groupId:artifactId:version [scope]`）、Local / Central / Remote / Plugin Repositories、Source Roots、一键切换 `-o` 离线模式与 `-DskipTests`。

### 3. Gradle 插件（`kb-gradle` + `kb-gradle-server`）
- **插件托管执行 & Output 面板流式日志**：由插件直接拉起 `gradle`/`gradlew` 执行 Task，纯文本实时输出到 **`KB Gradle`** Output 面板，支持 **Execute Gradle Task...**、**Stop Running Gradle Build**、**Download Sources**、**Toggle Skip Tests (`-x test`)** 与 **Ignore/Unignore Project**。
- **环境配置双生效**：支持指定 `JAVA_HOME`、`GRADLE_HOME`、`GRADLE_USER_HOME`、JVM 参数（`vmOptions`）、Gradle 项目属性（`kb.gradle.properties` → `-P<key>=<value>`）与 `--offline` 离线模式，同时作用于 Gradle Tooling API 导入与任务执行。
- **Groovy DSL 与 Kotlin DSL 协作**：内置 `gradle-groovy`（`*.gradle` / `libs.versions.toml`）高亮与 AST 级 IntelliSense；同步时采集 `kotlinDslScripts` 与脚本 classpath 推送至 `kb-java`（`kotlin` 语言关联与语法高亮由 `kb-java` 统一提供）。
- **IDEA 风格侧边栏与运行委托**：根项目节点以 `rootProject.name` 为主标题、项目目录名为副标题（不含冗余 `Gradle` 字样），下挂 `Tasks`、`Dependencies`、`Source Roots` 与子模块；Java/Kotlin `main()` 运行与调试统一委托 Gradle `JavaExec`。

### 4. 严格指纹磁盘快照缓存（对齐 IDEA）
- Maven 与 Gradle 导入后的 `WorkspaceContext`（模块、源码根目录、任务、完整传递依赖 classpath）自动缓存至 `~/.cache/kb-lang/snapshots/`（不污染项目 Git 仓库）。
- 缓存校验**所有构建文件**（`pom.xml`、`build.gradle*`、`settings.gradle*`、`gradle.properties`、`gradle-wrapper.properties`、`libs.versions.toml`）、外部配置文件（`settings.xml` / `~/.gradle/gradle.properties`）以及**所有插件环境配置与激活 Profiles** 的 SHA-256 指纹；任一变化立即失效并重新导入。

---

## 怎么使用

Windows 下可运行根目录的 `install.ps1`，它会依次完成后端打包、三个 VSIX 生成和覆盖安装。由于 Windows 会锁定已加载的扩展目录，覆盖安装前需要关闭所有 VS Code 窗口。

### 1. 构建自带后端的 VSIX
```bash
# 1. 安装扩展构建依赖
cd extensions
npm install

# 2. 在 server 目录使用 Gradle 一键完成后端构建、JAR 拷贝和 VSIX 打包
cd ../server
./gradlew packageVsix

# 3. 安装（共 3 个 VSIX 扩展）
cd ../extensions
code --install-extension "./kb-java/kb-java-0.2.0.vsix" --force
code --install-extension "./kb-gradle/kb-gradle-0.2.0.vsix" --force
code --install-extension "./kb-maven/kb-maven-0.2.0.vsix" --force
```

打包流程只复制 Gradle `application` 插件生成的运行时 `lib/*.jar`，不创建 Fat JAR。扩展默认使用 VSIX 内置后端；`kb.java.serverPath`、`kb.gradle.serverPath`、`kb.maven.serverPath` 等配置仍可覆盖为外部后端程序。

### 2. 日常使用
- **打开项目**：用 VS Code 打开包含 `pom.xml` 或 `build.gradle(.kts)` 的项目根目录，插件会自动导入并同步 classpath 给 Java / Kotlin LSP；若项目位于子目录，可在侧边栏点击 `+`（Link Project）或配置 `projectPaths`。
- **断点调试**：直接在 `.java` 编辑器左侧装订线点击设置断点，然后使用 `main` 方法上方的 **Debug** CodeLens、F5 或现有 `launch.json` 启动。调试配置支持标准 `"type": "java"`，也兼容 `"type": "kb-java"`；断点命中后会停在对应源码行。
- **热重载（Hot Code Replace）**：在活跃的 Debug 会话中修改并保存 `.java`（以及 Gradle 项目中的 `.kt`）方法体后，默认自动增量编译并通过 JDWP 热替换已加载类，每次执行结果（成功或失败）均会弹窗提示；也可点击调试工具栏的 **Reload Changed Classes** 手动触发，或将 `kb.java.debug.hotCodeReplace` 设为 `"never"` 关闭。
- **Class 文件断点**：对第三方或已编译代码使用 `kb-jar://`/`kb-class://` 反编译视图；在资源管理器中右键 `.class` 文件选择 **Open Decompiled Java**，随后可以像普通 Java 源码一样在反编译行上设置断点。
- **执行构建**：
  - 点击侧边栏任务节点直接运行，或点击顶部终端图标 **Execute Goal / Task...** 输入任意命令（如 `clean package -DskipTests`、`clean build`）。
  - 查看下方 **输出（Output）** 面板中的 `KB Maven` / `KB Gradle` 通道获取实时日志；构建期间可点击停止图标随时取消。
- **完整构建/导入日志**：`KB Maven` / `KB Gradle` Output 会保留导入配置快照、配置热更新来源、依赖解析与下载、JDK/Maven/Gradle 环境、完整 stdout/stderr 和最终退出状态。修改 `.vscode/settings.json` 中的 `kb.maven.javaHome` 或 `kb.gradle.javaHome` 时，会直接显示变更后的生效值和配置作用域。
- **切换环境 / 仓库 / Profiles**：在 VS Code 设置中修改对应配置后会自动触发重新导入并刷新缓存；Maven Profiles 可直接在侧边栏 `Profiles` 节点下点击切换。

---

## 配置变量参考

### KB Java（`kb.java.*`）

| 配置项 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `kb.backend.javaHome` | `string` | `""` | 仅用于启动 KB 后端的 JDK 17+ 目录（编辑 Java 21+ 项目建议使用 JDK 21+），不影响项目编译/运行 JDK |
| `kb.java.serverPath` | `string` | `"kb-jvm-server"` | 可选的外部 `kb-jvm-server` 覆盖路径；默认使用内置统一后端 |
| `kb.java.javaHome` | `string` | `""` | 项目 JDK 目录，用于增量编译、Run/Debug 和项目级兼容性；为空时使用 VS Code 进程的 JDK |
| `kb.java.referencedLibraries` | `string[]` | `[]` | 独立 Java 单文件模式的附加 JAR、类目录或 glob 路径（如 `"lib/**/*.jar"`），作用于 LSP 分析、编译与 Run/Debug |
| `kb.java.socketPort` | `number` | `0` | 可选 TCP 端口，连接已运行的 `kb-jvm-server --socket` 实例（`0` 表示使用 stdio） |
| `kb.java.inlayHints.parameterNames` | `"literals" \| "all" \| "none"` | `"literals"` | Java / Kotlin / Gradle KTS 方法与构造器调用的参数名 Inlay Hints 模式 |
| `kb.java.run.buildBeforeLaunch` | `boolean` | `true` | 启动或重启前增量编译目标模块，确保断点与最新源码一致 |
| `kb.java.run.console` | `"internalConsole" \| "integratedTerminal" \| "externalTerminal"` | `"internalConsole"` | Run/Debug 控制台位置 |
| `kb.java.debug.hotCodeReplace` | `"auto" \| "manual" \| "never"` | `"auto"` | 控制调试期间的 JDWP 热重载模式：`auto` 保存自动防抖触发，`manual` 仅手动触发，`never` 彻底关闭 |
| `kb.java.debug.hotCodeReplace.onFailure` | `"prompt" \| "restart"` | `"prompt"` | 热重载失败（如增删字段/修改方法签名）时的处理方式：`prompt` 弹错并提供 Restart/Show Output，`restart` 弹错后自动重启根调试会话 |
| `kb.java.clearOutputBeforeRun` | `boolean` | `true` | 执行构建或独立运行前清空 `KB Java & Kotlin` Output 通道 |
| `kb.java.autoScaffoldNewFile` | `boolean` | `true` | 新建空 `.java` 文件时自动插入推导的 `package` 声明与 `public class` 骨架 |
| `kb.java.autoRenameFileOnPublicClassChange` | `boolean` | `true` | 修改并保存顶层 `public` 类/接口/枚举/record 名时自动重命名 `.java` 文件 |
| `kb.java.format.style` | `"idea" \| "palantir" \| "aosp" \| "google"` | `"idea"` | Java 代码格式化预设风格 |
| `kb.java.format.formatJavadoc` | `boolean` | `true` | 格式化 Java 文件时同步格式化 Javadoc 注释 |
| `kb.java.format.fixImports` | `boolean` | `true` | 全文格式化时按 IDEA 布局自动整理、去重并移除未使用导入 |
| `kb.java.format.indentSize` | `number` | `0` | 自定义缩进空格数（`0` 使用当前预设默认值） |
| `kb.java.format.useTabs` | `boolean` | `false` | 缩进使用 Tab 而非空格 |
| `kb.java.format.insertFinalNewline` | `boolean` | `true` | 格式化后确保文件末尾包含换行符 |
| `kb.java.format.trimTrailingWhitespace` | `boolean` | `true` | 格式化时移除每行行尾空白 |

### KB Maven（`kb.maven.*`）

| 配置项 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `kb.maven.projectPaths` | `string[]` | `[]` | Maven 项目目录列表（支持相对工作区或绝对路径）；为空时自动检测工作区根目录 |
| `kb.maven.javaHome` | `string` | `""` | 指定 JDK 路径（`JAVA_HOME`），同时用于依赖导入与 Goal 执行 |
| `kb.maven.mavenHome` | `string` | `""` | 指定自定义 Maven 安装目录（`MAVEN_HOME`），执行时优先于 `mvnw` / 全局 `mvn` |
| `kb.maven.userSettingsFile` | `string` | `""` | 挂载自定义 `settings.xml` 路径（导入与执行均生效，对应 `-s` 参数与镜像/仓库解析） |
| `kb.maven.localRepository` | `string` | `""` | 指定本地仓库路径；为空时自动读取 `settings.xml` 中的 `<localRepository>`，再回退 `~/.m2/repository` |
| `kb.maven.offline` | `boolean` | `false` | 离线模式（`-o`），同时作用于导入与 Goal 执行 |
| `kb.maven.syncOnBuildFileChange` | `"manual" \| "all" \| "prompt" \| "never"` | `"manual"` | 编辑 `pom.xml` 后触发 Maven 同步的策略 |
| `kb.maven.syncDebounceMs` | `number` | `1500` | `pom.xml` 变更后的同步防抖延迟（ms） |
| `kb.maven.clearOutputBeforeRun` | `boolean` | `true` | 开始同步或执行 Goal 前清空 `KB Maven` Output 通道 |
| `kb.maven.showBasicPhases` | `boolean` | `true` | Lifecycle 仅显示常用阶段；关闭后显示 Clean、Default、Site 的完整阶段 |
| `kb.maven.showArtifactId` | `boolean` | `false` | 在模块描述中显示 `groupId:artifactId` |
| `kb.maven.showVersion` | `boolean` | `false` | 在模块描述中显示 Maven 项目版本 |
| `kb.maven.groupModulesByDirectory` | `boolean` | `false` | 按父目录分组显示 Maven 模块 |
| `kb.maven.ignoredProjects` | `string[]` | `[]` | 导入时忽略的 Maven 项目目录 |
| `kb.maven.beforeBuildGoals` | `string[]` | `[]` | 工具窗口运行 Lifecycle Goal 前执行的 Maven Goal |
| `kb.maven.afterBuildGoals` | `string[]` | `[]` | 工具窗口运行 Lifecycle Goal 后执行的 Maven Goal |
| `kb.maven.skipTests` | `boolean` | `false` | 执行 Goal 时自动附加 `-DskipTests` |
| `kb.maven.activeProfiles` | `string[]` | `[]` | 激活的 Maven Profile ID 列表（导入与执行均生效，可在侧边栏点击切换） |
| `kb.maven.serverPath` | `string` | `"kb-maven-server"` | 可选的外部 `kb-maven-server` 覆盖路径；默认使用内置后端 |
| `kb.maven.socketPort` | `number` | `0` | 可选 TCP 端口，连接已运行的 `kb-maven-server --socket` 实例（`0` 表示使用 stdio） |

### KB Gradle（`kb.gradle.*`）

| 配置项 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `kb.gradle.projectPaths` | `string[]` | `[]` | Gradle 项目目录列表（支持相对工作区或绝对路径）；为空时自动检测工作区根目录 |
| `kb.gradle.ignoredProjects` | `string[]` | `[]` | 导入时忽略的 Gradle 项目目录列表 |
| `kb.gradle.javaHome` | `string` | `""` | 指定 JDK 路径（`JAVA_HOME`），同时作用于 Gradle Tooling API 导入与 Task 执行 |
| `kb.gradle.gradleHome` | `string` | `""` | 指定自定义 Gradle 安装目录（`GRADLE_HOME`），同时用于导入与 Task 执行 |
| `kb.gradle.gradleUserHome` | `string` | `""` | 挂载自定义 `GRADLE_USER_HOME` 缓存与 Wrapper 分发目录 |
| `kb.gradle.vmOptions` | `string` | `""` | Gradle Daemon 与任务执行的 JVM 参数（例如 `"-Xmx2g -Dfile.encoding=UTF-8"`） |
| `kb.gradle.properties` | `object` | `{}` | 以 `-P<key>=<value>` 形式同时传递给 Gradle 同步与任务执行的项目属性 |
| `kb.gradle.offline` | `boolean` | `false` | 离线模式（`--offline`），同时作用于导入与 Task 执行 |
| `kb.gradle.skipTests` | `boolean` | `false` | 从工具窗口执行 Gradle Task 时自动附加 `-x test` |
| `kb.gradle.syncOnBuildFileChange` | `"manual" \| "all" \| "prompt" \| "never"` | `"manual"` | 编辑构建脚本或 `libs.versions.toml` 后触发 Gradle 同步的策略 |
| `kb.gradle.syncDebounceMs` | `number` | `1500` | 构建文件变更后的同步防抖延迟（ms） |
| `kb.gradle.clearOutputBeforeRun` | `boolean` | `true` | 开始同步或执行 Task 前清空 `KB Gradle` Output 通道 |
| `kb.gradle.serverPath` | `string` | `"kb-gradle-server"` | 可选的外部 `kb-gradle-server` 覆盖路径；默认使用内置后端 |
| `kb.gradle.socketPort` | `number` | `0` | 可选 TCP 端口，连接已运行的 `kb-gradle-server --socket` 实例（`0` 表示使用 stdio） |

### `.vscode/settings.json` 配置示例

```json
{
  "kb.maven.javaHome": "/usr/lib/jvm/java-17-openjdk",
  "kb.maven.mavenHome": "/opt/apache-maven-3.9.9",
  "kb.maven.userSettingsFile": "/home/user/.m2/settings-work.xml",
  "kb.maven.localRepository": "/data/maven-repo",
  "kb.maven.activeProfiles": ["dev"],
  "kb.maven.skipTests": true,

  "kb.gradle.javaHome": "/usr/lib/jvm/java-21-openjdk",
  "kb.gradle.gradleUserHome": "/data/gradle-cache",
  "kb.gradle.vmOptions": "-Xmx2g",
  "kb.gradle.projectPaths": ["server"]
}
```
