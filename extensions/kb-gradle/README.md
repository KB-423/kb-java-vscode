# KB Gradle Support

IntelliJ IDEA–style **Gradle** project analyzer, Groovy DSL IntelliSense, and task runner for **KB Java & Kotlin Language Support** (`kb423.kb-java`).

## Features

- **Automatic Gradle Workspace Import**
  - Powered by a dedicated `kb-gradle-server` using the official Gradle Tooling API
  - Syncs modules, source/test/generated roots, runtime/compile/test classpaths, and Kotlin DSL script classpaths directly to `kb-java`
  - Strict SHA-256 fingerprint snapshot caching (`~/.cache/kb-lang/snapshots/`) for instant restarts
  - Configurable auto-sync behavior (`kb.gradle.syncOnBuildFileChange`: `manual`, `all`, `prompt`, `never`) with debounce
- **IDEA-Style Gradle Tool Window**
  - Root and subproject Tasks grouped by category, Dependencies tree (`group:artifact:version [scope]`), and Source Roots
  - One-click **Run Task**, **Debug Task**, **Execute Gradle Task...**, **Stop Running Gradle Build**, **Toggle Offline (`--offline`)**, and **Link Gradle Project**
  - Managed execution streams live logs to the `KB Gradle` Output channel without cluttering your terminal
- **Gradle Groovy DSL & Version Catalog Support**
  - Syntax highlighting and completions for `build.gradle`, `settings.gradle`, `init.gradle`, and `libs.versions.toml`
- **Flexible Run/Debug Delegation**
  - Choose between fast direct IDE launch (`ide`) or Gradle `JavaExec` delegation (`gradle`) via `kb.gradle.runUsing`

## Requirements

- Requires **KB Java & Kotlin Language Support** (`kb423.kb-java`, installed automatically as a dependency).
- **Backend runtime**: JDK 21+ (configurable via `kb.backend.javaHome`).
- **Gradle JDK**: Configure `kb.gradle.javaHome` independently for your project's Gradle version.

## Key Settings

| Setting | Default | Description |
| --- | --- | --- |
| `kb.gradle.javaHome` | `""` | `JAVA_HOME` used for Gradle import and task execution |
| `kb.gradle.gradleHome` | `""` | Custom `GRADLE_HOME` installation directory |
| `kb.gradle.gradleUserHome` | `""` | Custom `GRADLE_USER_HOME` for caches and wrapper distributions |
| `kb.gradle.vmOptions` | `""` | JVM options for Gradle Daemon and task execution (e.g. `-Xmx2g`) |
| `kb.gradle.offline` | `false` | Run Gradle import and tasks in offline mode (`--offline`) |
| `kb.gradle.syncOnBuildFileChange` | `"manual"` | When to sync after build file edits (`manual`, `all`, `prompt`, `never`) |
| `kb.gradle.runUsing` | `"ide"` | Run/debug Java `main()` via direct IDE launch (`ide`) or Gradle (`gradle`) |

## License

[Apache-2.0](LICENSE)
