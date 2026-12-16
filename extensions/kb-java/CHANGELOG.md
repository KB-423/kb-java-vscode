# Changelog

## 0.2.0

- Unified single-JVM `kb-jvm-server` hosting both Java (`javac` Compiler Tree API) and Kotlin K2 Analysis API 2.5.0.
- Added interactive Debug Console expression evaluation, completions, conditional breakpoints, and logpoints via JDI.
- Added IntelliJ IDEA default Java formatter preset (`kb.java.format.style = "idea"`) alongside `palantir`, `aosp`, and `google`.
- Improved Lombok completion/type resolution, untitled document LSP support, and Spring/Quartz Cron expression analysis.
- Added decompiled `.class` debugging (`kb-jar://` / `kb-class://`) and JDK 8–25+ debug compatibility.
