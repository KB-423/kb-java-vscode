# KB Maven Support

IntelliJ IDEA–style **Maven** project analyzer, `pom.xml` IntelliSense, dependency analyzer, and managed goal runner for **KB Java & Kotlin Language Support** (`kb423.kb-java`).

## Features

- **Fast Local Maven Workspace Import**
  - Powered by a dedicated `kb-maven-server` + isolated `maven-worker` using Apache Maven Resolver (Aether)
  - Parses `settings.xml` (`<localRepository>`, `<mirrors>`, `<offline>`, `<activeProfiles>`) and applies them to both import and goal execution
  - Strict SHA-256 fingerprint snapshot caching (`~/.cache/kb-lang/snapshots/`) for instant restarts
  - On-demand **Download Sources** without blocking initial project import
- **IDEA-Style Maven Tool Window**
  - Clean / Default / Site lifecycle phases (with **Basic Phases** toggle), effective POM plugins and executions, Dependencies grouped by scope, Repositories, Profiles, and Source Roots
  - One-click **Run Goal**, **Execute Maven Goal...**, **Stop Running Maven Build**, **Toggle Offline (`-o`)**, **Toggle Skip Tests (`-DskipTests`)**, **Toggle Profile**, **Generate Sources**, **Show Effective POM**, and **Open Maven Settings**
  - Dependency analysis (`dependency:analyze`) and SVG dependency graph view
  - Ignore/Unignore projects, Group Modules by Directory, and Before/After Build Goal hooks
- **`pom.xml` IntelliSense**
  - Recursive `${property}` inheritance resolution, built-in Maven properties, and tag/coordinate completions

## Requirements

- Requires **KB Java & Kotlin Language Support** (`kb423.kb-java`, installed automatically as a dependency).
- **Backend runtime**: JDK 17+ (configurable via `kb.backend.javaHome`).
- **Maven JDK**: Configure `kb.maven.javaHome` independently for Maven import and goal execution.

## Key Settings

| Setting | Default | Description |
| --- | --- | --- |
| `kb.maven.javaHome` | `""` | `JAVA_HOME` used for Maven import and goal execution |
| `kb.maven.mavenHome` | `""` | Custom `MAVEN_HOME` installation directory |
| `kb.maven.userSettingsFile` | `""` | Custom `settings.xml` path applied to both import and goal execution |
| `kb.maven.localRepository` | `""` | Custom local Maven repository path |
| `kb.maven.offline` | `false` | Run Maven import and goals in offline mode (`-o`) |
| `kb.maven.syncOnBuildFileChange` | `"manual"` | When to sync after `pom.xml` edits (`manual`, `all`, `prompt`, `never`) |
| `kb.maven.syncDebounceMs` | `1500` | Debounce delay (ms) before syncing after `pom.xml` changes |
| `kb.maven.skipTests` | `false` | Pass `-DskipTests` when running Maven goals |
| `kb.maven.activeProfiles` | `[]` | Active Maven profile IDs applied to import and goal execution |

## License

[Apache-2.0](LICENSE)
