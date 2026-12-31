# Changelog

## 0.3.0

- Fixed Gradle Main/Test and Maven Test debug Restart (`Ctrl+Shift+F5`) self-termination caused by `lifecycleManagedByParent` child teardown delegation; added direct DAP `disconnect` handling, single-session socket shutdown in `KbJavaDebugServer`, and launch generation isolation.
- Updated product icon and synchronized architecture/roadmap documentation.

## 0.2.0

- Unified single-JVM `kb-jvm-server` hosting both Java (`javac` Compiler Tree API) and Kotlin K2 Analysis API 2.5.0.
- Added interactive Debug Console expression evaluation, completions, conditional breakpoints, and logpoints via JDI.
- Added IntelliJ IDEA default Java formatter preset (`kb.java.format.style = "idea"`) alongside `palantir`, `aosp`, and `google`.
- Improved Lombok completion/type resolution, untitled document LSP support, and Spring/Quartz Cron expression analysis.
- Added decompiled `.class` debugging (`kb-jar://` / `kb-class://`) and JDK 8–25+ debug compatibility.
