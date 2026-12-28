# AGENTS.md

本项目为统一 JVM 语言智能与构建支持平台（`kb-java` / `kb-gradle` / `kb-maven` + `kb-jvm-server`）。在排查问题、编写代码与提交改动时，所有协作 Agent 必须严格遵守以下工程规范：

## 1. 禁止随意添加兜底方法与硬编码兜底表（Fail Loud, No Ad-Hoc Fallbacks）

- **非架构或逻辑设计明确要求，严禁随意补充兜底方法、硬编码兜底表或静默降级逻辑。**
- 缺失依赖、未安装 JDK `src.zip`、脚本模板未解析、符号解析失败或模型字段缺失等情况，属于**应该暴露并定位根因的真实问题**，不得通过写死静态映射表、猜测默认结果或吞掉异常来“假装正常”，以免把本应发现的 Bug 静默掩盖。
- 只有在协议/产品规格明确定义的合法语义降级（例如先查字节码 `LocalVariableTable`、缺失时按需查真实 `-sources.jar` / `src.zip`）时，才允许存在显式、可验证的多级解析链路，且不得伪造不存在的元数据。

## 2. 多语言同步审计（Java + Kotlin / `.kts` + Groovy 薄支持）

排查或修复任意语言智能、LSP 能力、配置项或编辑器体验问题时，必须同步审计以下三条链路，确保策略、配置开关与行为边界一致：

1. **Java**：`server/kb-semantic-core`
2. **Kotlin & `.kts`（含 `.gradle.kts`）**：`server/kb-kotlin-core` + `server/kb-kotlin-k2`
3. **Groovy 薄支持（`build.gradle` / `settings.gradle` / `init.gradle`）**：`extensions/kb-gradle` + `server/kb-plugin-gradle`

涉及共享策略或配置（如 `didChangeConfiguration`、Inlay Hints、诊断、导航、格式化）时，应优先抽离至 `server/kb-workspace-api` 或在各语言侧同步落地，严禁只修单一语言导致体验割裂。

## 3. 构建系统双向联动审计（Gradle ↔ Maven）

- 处理 **Gradle** 的构建通用问题（工作区导入与缓存、多模块依赖图、类路径/源码包解析、配置热同步、增量编译、Run/Debug、文件监听与错误恢复等）时，必须同步排查 **Maven**（`server/kb-plugin-maven`、`server/kb-maven-worker`、`extensions/kb-maven`）是否存在同类问题或需要保持契约一致。
- 反之，处理 **Maven** 的构建通用问题时，也必须同步排查 **Gradle**（`server/kb-plugin-gradle`、`extensions/kb-gradle`）。
- 只有确认属于特定构建工具独有机制（如 Gradle Groovy/Kotlin DSL 脚本模板、Maven POM 父子继承）时，才可仅修改单侧，并在说明中明确指出已审计另一侧。
