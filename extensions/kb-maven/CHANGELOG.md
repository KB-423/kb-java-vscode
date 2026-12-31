# Changelog

## 0.3.0

- Fixed Maven JUnit test debug Restart (`__mavenTestRequest`) via unified `GradleLaunchSessionAdapter` child teardown and generation isolation.
- Updated product icon.

## 0.2.0

- Added `pom.xml` IntelliSense with recursive `${property}` inheritance, built-in properties, and completions.
- Added resilient 4-state Maven sidebar with lifecycle phases, profiles, plugin executions, dependency scopes, and repository actions.
- Added `dependency:analyze`, SVG dependency graph, Effective POM viewer, Ignore/Unignore project, module grouping, and before/after build hooks.
- Added strict SHA-256 fingerprint snapshot caching and full `settings.xml` mirror/profile/repository support.
