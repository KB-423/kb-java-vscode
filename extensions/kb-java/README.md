# KB Java & Kotlin Language Support

Fast, lightweight, single-JVM **Java & Kotlin/KTS** language server and debugger for VS Code — powered by `javac` Compiler Tree API, Kotlin K2 Analysis API, Vineflower decompiler, and Microsoft `java-debug-core` DAP.

Designed for millisecond-level LSP responsiveness and IntelliJ IDEA–style ergonomics without Eclipse JDT.LS overhead.

## Features

- **Java & Kotlin / `.gradle.kts` Language Intelligence**
  - Real-time diagnostics, semantic tokens, inlay hints (parameter names), signature help, and hover documentation
  - Context-aware code completion with auto-imports, Lombok support, and IDEA-style postfix templates (`.var`, `.sout`, `.null`, `.notnull`, `.return`, etc.)
  - Go to Definition, Type Definition, Implementation, Find References, Call/Type navigation, Rename Refactoring, Document Symbols, and Workspace Symbols
  - Quick Fixes, Organize Imports, and Java code formatting (`idea` default style, plus `palantir`, `aosp`, and `google` presets)
  - Cron expression hover & diagnostics for Spring `@Scheduled` and Quartz expressions
  - Standalone `.java` / `.kt` and untitled buffer support
- **Built-in JAR & `.class` Decompilation**
  - Automatically opens `-sources.jar` when available, or decompiles `.class` files on the fly with **Vineflower** (`kb-jar://`, `kb-class://`, `kb-kt-jar://`)
  - Right-click any `.class` file → **Open Decompiled Java**
- **Full Java Debugging (DAP + Debug Console)**
  - Run & Debug CodeLens above `main` methods and JUnit tests
  - Source breakpoints, decompiled `.class` breakpoints, conditional breakpoints, and logpoints
  - **Hot Code Replace (JDWP)**: live class reloading on save (`auto`), via **Reload Changed Classes** (`manual`), or disabled (`never`), with explicit success/failure popups and optional root-session restart
  - Interactive **Debug Console** expression evaluation and code completion (powered by JDI)
  - Compatible with target JDK **8, 11, 17, 21, and 25+**
  - Supports both `"type": "java"` and `"type": "kb-java"` launch/attach configurations

## Companion Extensions

For automatic build-system import and IDEA-style tool windows, install the companion extensions:

- **KB Maven Support** (`kb423.kb-maven`) — Maven project import, dependency analysis, and lifecycle tool window
- **KB Gradle Support** (`kb423.kb-gradle`) — Gradle project import, Groovy DSL support, and task tool window

## Requirements

- **Backend runtime**: JDK **17+** is required to launch the bundled `kb-jvm-server` backend (use JDK 21+ for Java 21+ projects; configure `kb.backend.javaHome` if your default `JAVA_HOME` is older than 17).
- **Project JDK**: Projects targeting JDK 8, 11, 17, 21+ are supported independently via `kb.java.javaHome`.

> **Compatibility Note**: Because `kb-java` provides Java language support and registers the `"java"` debug type, disable `redhat.java` and `vscjava.vscode-java-debug` in the same workspace to avoid duplicate diagnostics, completions, or debug adapter conflicts.

## Key Settings

| Setting | Default | Description |
| --- | --- | --- |
| `kb.backend.javaHome` | `""` | JDK 17+ home used only to start the bundled KB backend process |
| `kb.java.javaHome` | `""` | Project JDK home for compilation and Run/Debug (supports JDK 8+) |
| `kb.java.referencedLibraries` | `[]` | Additional JARs, class directories, or globs for standalone Java LSP and Run/Debug |
| `kb.java.format.style` | `"idea"` | Java formatter preset: `idea`, `palantir`, `aosp`, or `google` |
| `kb.java.format.fixImports` | `true` | Organize and sort imports during full-document formatting |
| `kb.java.inlayHints.parameterNames` | `"literals"` | Parameter name inlay hints for Java, Kotlin & Gradle KTS (`literals`, `all`, or `none`) |
| `kb.java.run.buildBeforeLaunch` | `true` | Incrementally compile target module before launching/restarting |
| `kb.java.run.console` | `"internalConsole"` | Console for Run/Debug output (`internalConsole`, `integratedTerminal`, `externalTerminal`) |
| `kb.java.debug.hotCodeReplace` | `"auto"` | Control JDWP Hot Code Replace during debug sessions (`auto`, `manual`, or `never` to disable) |
| `kb.java.debug.hotCodeReplace.onFailure` | `"prompt"` | Action on Hot Code Replace failure (`prompt` with Restart/Show Output, or `restart` after error popup) |

## License

[Apache-2.0](LICENSE)
