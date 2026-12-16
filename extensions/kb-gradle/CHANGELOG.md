# Changelog

## 0.2.0

- Added Gradle Groovy 4 AST DSL IntelliSense and `libs.versions.toml` completion support.
- Added last-known-good sync fallback and configurable save-trigger/debounce sync (`kb.gradle.syncOnBuildFileChange`, `kb.gradle.syncDebounceMs`).
- Added resilient 4-state Gradle sidebar (empty, loading, error with retry, and populated project tree).
- Added strict SHA-256 fingerprint snapshot caching and `ide` / `gradle` Run/Debug delegation modes.
