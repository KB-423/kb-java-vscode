# kb-lang-platform

分布式 Java 语言平台与 VS Code 扩展套件（`1 个 Java 核心 + Gradle / Maven 独立插件`），遵循 `clangd` 独立后端分发风格。

详细架构与通信契约见 [docs/architecture.md](docs/architecture.md)。

## 目录结构

- `server/`：Gradle 多模块后端（Java 21 LTS 字节码）
  - `kb-workspace-api`：共享契约（`WorkspaceContext`、`ProjectImporter`、`BuildAnalyzerRpc`、`RpcServerRunner`）
  - `kb-semantic-core`：`kb-java-server`（LSP4J + `javac` Compiler Tree API + Vineflower 反编译）
  - `kb-plugin-gradle`：`kb-gradle-server`（Gradle Tooling API + JSON-RPC）
  - `kb-plugin-maven`：`kb-maven-server`（Maven Resolver + `maven-model-builder` + JSON-RPC）
- `extensions/`：三个独立 VS Code TypeScript 扩展
  - `kb-java`：Java LSP 客户端、Extension Bus API、`kb-jar://` 虚拟文档提供器
  - `kb-gradle`：Gradle 项目分析客户端
  - `kb-maven`：Maven 项目分析客户端

## 构建与测试

### 后端
```bash
cd server
./gradlew test installDist
```
构建产物位于：
- `server/kb-semantic-core/build/install/kb-java-server/bin/kb-java-server`
- `server/kb-plugin-gradle/build/install/kb-gradle-server/bin/kb-gradle-server`
- `server/kb-plugin-maven/build/install/kb-maven-server/bin/kb-maven-server`

所有后端均支持 `--stdio`（默认）和 `--socket <port>`（调试/跨编辑器复用）。

### 前端扩展
```bash
cd extensions
npm install
npm run build
```
