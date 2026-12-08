# Gradle Tooling Model 重构计划

> 状态：计划已确认，待实施
> 目标版本：`kb-gradle-server` 下一版本
> 关联问题：Flutter Android / AGP 9 项目可读取模块和任务，但 classpath 与 dependencies 为空

---

## 1. 背景

当前 `GradleProjectImporter` 主要通过：

```java
connection.model(IdeaProject.class)
```

读取：

- 模块层级；
- source roots；
- test source roots；
- resource roots；
- compiler output；
- `IdeaDependency`；
- 每个模块的 Gradle tasks。

`IdeaProject` 是 Gradle Tooling API 提供的 **IntelliJ IDEA 兼容模型**，不是 Gradle 项目依赖的规范模型。普通 Java 项目通常可以正常映射为 `IdeaSingleEntryLibraryDependency`，但 AGP 9、Flutter Gradle Plugin 和各种 variant-aware 插件不一定提供该转换。

实际验证的 Flutter Android 项目包含：

```text
Root project :android
Subproject  :app
Subproject  :device_info_plus
Subproject  :jni
Subproject  :jni_flutter
Subproject  :shared_preferences_android
Included build :gradle
```

Gradle 自己能够解析：

```text
:app:releaseCompileClasspath
:app:releaseRuntimeClasspath
Flutter build variants
Flutter plugin project dependencies
```

但原始 `IdeaProject` 返回的所有模块依赖均为 0。因此问题不在 Gradle 或项目脚本，而在使用了不足以表达 Gradle configuration/variant 语义的导入模型。

## 2. 当前临时修复

当前已增加一个兼容 fallback：

1. `IdeaProject` 的 classpath 为空时；
2. 通过临时 init-script 注册 `kbDumpClasspathModel`；
3. 根据 `local.properties` 的 `flutter.buildMode` 优先读取 release/debug/profile configuration；
4. 使用 `resolutionResult.allComponents` 获取组件；
5. 使用 lenient artifact view 获取可解析 JAR；
6. 合并到 `WorkspaceContext`；
7. 提升 snapshot schema 使旧空依赖缓存失效。

该方案可以恢复 Flutter Android 的依赖，但存在明显限制：

- 配置名中仍包含 Android/Flutter 特化；
- 无法覆盖自定义 build type、flavor 和新的配置命名；
- lenient artifact view 可能隐藏真实的 variant 解析错误；
- 组件存在 `jarPath` 为空的可能；
- 只在原始 classpath 完全为空时触发；
- 不是 Gradle Tooling 的最终扩展方式。

因此当前修复应作为 **Legacy Fallback**，不能作为长期架构。

## 3. 需要解决的问题

### 3.1 模型问题

- `IdeaProject` 不是完整 Gradle configuration graph 的可靠表示；
- 任务、源码、输出和依赖目前来自不同层次的模型；
- Android/AGP、Kotlin 和自定义插件没有统一的分类适配器；
- included build 与 composite build 的依赖关系不完整。

### 3.2 Configuration 分类问题

Gradle 没有类似 Maven 的固定 `compile` / `runtime` 配置。项目可以定义任意 configuration，并通过 attributes 表达：

- `java-api` / `java-runtime`；
- `library` / `platform`；
- Android build type；
- product flavor；
- AGP version；
- Kotlin platform type。

不能依靠 `releaseCompileClasspath`、`debugRuntimeClasspath` 等名称判断生命周期。

### 3.3 Variant 问题

Android 项目按 variant 解析依赖。需要读取真实的配置属性与解析图，而不是先猜测一个 configuration 再尝试解析。

### 3.4 一致性及缓存问题

任务、源码、输出、依赖和 variant 必须来自同一项目模型快照，避免：

- 任务来自 `IdeaProject`；
- 依赖来自第二套临时解析；
- 输出目录来自第三次推断；
- 缓存保存的结构与实际版本不一致。

## 4. 目标

### 4.1 正式模型

新增可序列化的 Gradle Tooling 模型：

```text
KbBuildModel
├── projects
│   ├── KbProjectModel
│   ├── tasks
│   ├── sourceSets
│   ├── configurations
│   └── variants
└── includedBuilds
```

核心 DTO：

```java
interface KbProjectModel {
    String getProjectPath();
    String getProjectDir();
    String getBuildDir();
    List<KbTaskModel> getTasks();
    List<KbSourceSetModel> getSourceSets();
    List<KbConfigurationModel> getConfigurations();
    List<KbVariantModel> getVariants();
}

interface KbConfigurationModel {
    String getName();
    boolean isCanBeResolved();
    boolean isCanBeConsumed();
    Map<String, String> getAttributes();
    List<String> getExtendsFrom();
    List<KbArtifactModel> getArtifacts();
    List<KbDependencyComponentModel> getComponents();
}

interface KbArtifactModel {
    String getGroup();
    String getName();
    String getVersion();
    String getClassifier();
    String getExtension();
    String getFile();
}
```

### 4.2 Model Provider

新增一个 Gradle 插件模块，例如：

```text
server/kb-gradle-tooling-api
server/kb-gradle-tooling-plugin
```

职责：

- `kb-gradle-tooling-api` 保存 Tooling Model 接口和 DTO；
- `kb-gradle-tooling-plugin` 注册 `ToolingModelBuilder`；
- `kb-gradle-server` 将模型转换为现有 `WorkspaceContext`；
- init-script 只负责注入 model provider，不包含依赖解析策略。

### 4.3 读取方式

优先使用：

```java
connection.model(KbBuildModel.class)
```

需要同时遍历根工程、子工程和 included builds 时使用：

```java
class KbBuildModelAction implements BuildAction<KbBuildModel> {
    @Override
    public KbBuildModel execute(BuildController controller) {
        // 读取 build tree、projects、included builds
    }
}
```

### 4.4 分类适配器

通用模型只暴露 Gradle 原始事实，分类由适配器完成：

```text
KbBuildModel
├── JavaAdapter
│   └── SourceSetContainer + java-api/java-runtime
├── AndroidAdapter
│   └── AndroidComponentsExtension + variant attributes
└── KotlinJvmAdapter
    └── Kotlin source sets / platform attributes
```

禁止在核心导入器维护 Android configuration 名称清单。

### 4.5 兼容回退

保留现有方案但降低优先级：

```text
1. KbBuildModel
2. IdeaProject + GradleProject
3. Legacy init-script classpath fallback
```

当正式模型不可用时，明确记录降级原因。

## 5. 实施阶段

### Phase 1：Tooling Model 基础

- 新增 `kb-gradle-tooling-api`；
- 新增 `kb-gradle-tooling-plugin`；
- 注册 `ToolingModelBuilder`；
- 返回项目、任务和 source sets；
- 暂不替换前端行为；
- 添加模型注入集成测试。

验收：

- 普通 Java 单模块可读取；
- Java 多模块可读取；
- Gradle 8、Gradle 9 均可加载模型。

### Phase 2：Configuration 与 Java 适配

- 返回所有 configuration；
- 返回 attributes、extendsFrom、canBeResolved、canBeConsumed；
- 解析 `java-api` / `java-runtime`；
- 与现有 `WorkspaceContext` 对齐；
- `IdeaProject` 降为 source roots/output 补充。

验收：

- 普通 Java 项目依赖与现有实现一致；
- 多项目、composite build classpath 一致；
- snapshot 不依赖 `IdeaDependency`。

### Phase 3：Android / Flutter Adapter

- 读取 AGP variant 信息；
- 用 attributes 识别 build type、flavor、usage；
- 读取实际 Android variant classpath；
- 支持 Flutter included build 和插件模块；
- 删除 Flutter buildMode 配置名特化。

验收：

- `blbltv/android` 的 `app`、`device_info_plus`、`jni`、`jni_flutter`、`shared_preferences_android` 均有依赖；
- 自定义 build type / flavor 可读取；
- AGP 8、AGP 9 均通过；
- root project task 与子模块 task 正确分层。

### Phase 4：清理与兼容

- 默认使用 KbBuildModel；
- 保留 Legacy Fallback 仅用于兼容旧 Gradle/插件；
- 删除正式路径中的 configuration 名称白名单；
- 更新架构文档、缓存 schema 和诊断日志。

## 6. 测试矩阵

| 场景 | 目标 |
|---|---|
| 普通 Java 单模块 | 任务、源码、依赖不回归 |
| Java 多模块 | project dependency 与 classpath |
| Kotlin JVM | Kotlin source set 与依赖 |
| Flutter Android | 5+ 模块、AGP 9 |
| Android AGP 8 | 兼容旧 Android Gradle Plugin |
| 自定义 buildType | 不依赖固定名称 |
| product flavor | variant attributes |
| composite build | included build |
| Gradle 8 Wrapper | Tooling API 兼容 |
| Gradle 9 Wrapper | 新模型和隔离约束 |
| 离线模式 | 不触发额外下载 |
| 缓存 | schema 升级后不复用旧空模型 |

## 7. 风险

- Tooling Model 接口需要同时被客户端和 Gradle 构建进程识别；
- included build 的 model provider 注入方式需要验证；
- Gradle Isolated Projects / configuration cache 对模型构建时机有限制；
- AGP variant API 随版本变化，需要独立适配器；
- 模型一次性读取所有 configuration 可能增加同步耗时，应按 variant 或按需裁剪；
- 新模型上线前必须保留旧导入路径和清晰降级日志。

## 8. 完成标准

- 普通 Java、Maven 不受影响；
- Flutter Android 不再依赖 configuration 名称特化；
- `IdeaProject` 不再是 classpath 的唯一来源；
- 所有测试矩阵通过；
- Legacy fallback 只作为兼容路径；
- 文档、缓存版本、VSIX 与测试结果同步提交。
