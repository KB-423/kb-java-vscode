package dev.kblang.gradle;

import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.ImportProjectParams;
import org.gradle.tooling.GradleConnector;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class GradleProjectImporterTest {

    @Test
    void supportsDetectsGradleFiles(@TempDir Path tempDir) throws Exception {
        GradleProjectImporter importer = new GradleProjectImporter();
        assertFalse(importer.supports(tempDir));

        Files.writeString(tempDir.resolve("build.gradle.kts"), "plugins { java }");
        assertTrue(importer.supports(tempDir));
    }

    @Test
    void importsGradleProjectAndExtractsSources(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("settings.gradle.kts"), "rootProject.name = \"sample-gradle\"");
        Files.writeString(tempDir.resolve("build.gradle.kts"), """
                plugins {
                    java
                }
                repositories {
                    mavenCentral()
                }
                dependencies {
                    implementation("org.slf4j:slf4j-api:2.0.16")
                    runtimeOnly("org.slf4j:slf4j-simple:2.0.16")
                }
                """);
        Path srcDir = tempDir.resolve("src/main/java/demo");
        Files.createDirectories(srcDir);
        Files.writeString(srcDir.resolve("App.java"), "package demo; public class App {}");

        GradleProjectImporter importer = new GradleProjectImporter();
        WorkspaceContext ctx = importer.importProject(tempDir, testParams(tempDir));

        assertEquals("gradle", ctx.getBuildTool());
        assertFalse(ctx.getModules().isEmpty());
        assertTrue(ctx.getModules().stream()
                .flatMap(m -> m.getSourceRoots().stream())
                .anyMatch(s -> s.replace('\\', '/').endsWith("src/main/java")));
        assertTrue(ctx.getModules().stream()
                .flatMap(m -> m.getClasspath().stream())
                .anyMatch(cp -> cp.contains("slf4j-api")));
        assertTrue(ctx.getModules().stream()
                .noneMatch(m -> m.getClasspath().stream().anyMatch(cp -> cp.contains("slf4j-simple"))),
                () -> ctx.getModules().stream()
                        .flatMap(m -> m.getDependencies().stream())
                        .map(d -> d.getArtifactId() + "[" + d.getScope() + "]")
                        .toList()
                        .toString());
        assertTrue(ctx.getModules().stream()
                .flatMap(m -> m.getRuntimeClasspath().stream())
                .anyMatch(cp -> cp.contains("slf4j-simple")));
        assertTrue(ctx.getModules().stream()
                .filter(m -> !m.getSourceRoots().isEmpty())
                .flatMap(module -> module.getClassesDirs().stream())
                .map(output -> Path.of(output).normalize().toString())
                .anyMatch(output -> output.endsWith(Path.of("build/classes/java/main").toString())));
        assertTrue(ctx.getModules().stream()
                .filter(m -> !m.getSourceRoots().isEmpty())
                .map(module -> module.getResourcesDir())
                .anyMatch(output -> output != null
                        && Path.of(output).normalize().toString()
                        .endsWith(Path.of("build/resources/main").toString())));
        assertTrue(ctx.getModules().stream()
                .flatMap(m -> m.getDependencies().stream())
                .filter(dep -> "slf4j-simple".equals(dep.getArtifactId()))
                .anyMatch(dep -> "RUNTIME".equals(dep.getScope())));
        assertFalse(ctx.getKotlinDslScripts().isEmpty(), "Expected KotlinDslScriptsModel entries");
        String buildKtsKey = tempDir.resolve("build.gradle.kts").toAbsolutePath().normalize().toString();
        assertTrue(ctx.getKotlinDslScripts().containsKey(buildKtsKey),
                "Expected build.gradle.kts in kotlinDslScripts: " + ctx.getKotlinDslScripts().keySet());
        assertFalse(ctx.getKotlinDslScripts().get(buildKtsKey).getClassPath().isEmpty(),
                "Expected non-empty per-script classPath");
        assertFalse(ctx.getKotlinDslScripts().get(buildKtsKey).getImplicitImports().isEmpty(),
                "Expected non-empty per-script implicitImports");
    }

    @Test
    void usesAuthoritativeCustomBuildDirectoryAndConfigurations(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("settings.gradle.kts"),
                "rootProject.name = \"custom-output\"");
        Files.writeString(tempDir.resolve("build.gradle.kts"), """
                plugins {
                    java
                }
                repositories {
                    mavenCentral()
                }
                layout.buildDirectory.set(layout.projectDirectory.dir("out/custom-build"))
                val customRuntime by configurations.creating {
                    isCanBeResolved = true
                    isCanBeConsumed = false
                }
                sourceSets {
                    main {
                        java.setSrcDirs(listOf("src/main/custom/java"))
                        output.setResourcesDir(file("out/custom-resources"))
                    }
                }
                dependencies {
                    customRuntime("org.slf4j:slf4j-api:2.0.16")
                }
                """);
        Path source = tempDir.resolve("src/main/custom/java/demo/Custom.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package demo; public class Custom {}");

        WorkspaceContext context = new GradleProjectImporter()
                .importProject(tempDir, testParams(tempDir));
        var module = context.getModules().stream()
                .filter(candidate -> !candidate.getSourceRoots().isEmpty())
                .findFirst()
                .orElseThrow();
        assertTrue(module.getLanguages().contains("java"));

        assertTrue(module.getClassesDirs().stream()
                .map(Path::of)
                .anyMatch(path -> path.normalize().endsWith(
                        Path.of("out/custom-build/classes/java/main")
                )));
        assertNotNull(module.getResourcesDir());
        assertTrue(Path.of(module.getResourcesDir()).normalize().endsWith(
                Path.of("out/custom-resources")
        ));
        assertFalse(module.getClasspath().stream()
                .anyMatch(entry -> entry.contains("slf4j-api")));
        assertTrue(module.getDependencies().stream()
                .anyMatch(dependency -> "slf4j-api".equals(dependency.getArtifactId())
                        && "customRuntime".equals(dependency.getConfigurationName())));
    }

    @Test
    void importsNamedProjectDependenciesInsteadOfBlankEntries(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("settings.gradle.kts"), """
                rootProject.name = "multi-module"
                include(":app", ":lib")
                """);
        Files.writeString(tempDir.resolve("build.gradle.kts"), "");
        Files.createDirectories(tempDir.resolve("lib"));
        Files.createDirectories(tempDir.resolve("app"));
        Files.writeString(tempDir.resolve("lib/build.gradle.kts"), """
                plugins {
                    java
                }
                """);
        Files.writeString(tempDir.resolve("app/build.gradle.kts"), """
                plugins {
                    java
                }
                dependencies {
                    implementation(project(":lib"))
                }
                """);

        Path libSource = tempDir.resolve("lib/src/main/java/demo/Lib.java");
        Path appSource = tempDir.resolve("app/src/main/java/demo/App.java");
        Files.createDirectories(libSource.getParent());
        Files.createDirectories(appSource.getParent());
        Files.writeString(libSource, "package demo; public class Lib {}");
        Files.writeString(appSource, "package demo; public class App { Lib lib; }");

        WorkspaceContext context = new GradleProjectImporter()
                .importProject(tempDir, testParams(tempDir));
        var app = context.getModules().stream()
                .filter(module -> "app".equals(module.getName()))
                .findFirst()
                .orElseThrow();
        var projectDependency = app.getDependencies().stream()
                .filter(dependency -> "project".equals(dependency.getGroupId()))
                .filter(dependency -> "lib".equals(dependency.getArtifactId()))
                .findFirst()
                .orElseThrow();

        assertEquals("project", projectDependency.getType());
        assertFalse(app.getDependencies().stream().anyMatch(
                dependency -> (dependency.getGroupId() == null || dependency.getGroupId().isBlank())
                        && (dependency.getArtifactId() == null || dependency.getArtifactId().isBlank())
        ));
        assertTrue(app.getClasspath().stream().anyMatch(path ->
                path.replace('\\', '/').contains("/lib/build/classes/java/main")));
    }

    @Test
    void fallsBackToLastKnownGoodSnapshotWhenGradleSyncFails(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("settings.gradle"), "rootProject.name = 'resilient-demo'\n");
        Files.writeString(tempDir.resolve("build.gradle"), """
                plugins {
                    id 'java'
                }
                """);
        Path mainJava = tempDir.resolve("src/main/java/demo/App.java");
        Files.createDirectories(mainJava.getParent());
        Files.writeString(mainJava, "package demo; public class App {}");

        GradleProjectImporter importer = new GradleProjectImporter();
        WorkspaceContext good = importer.importProject(tempDir, testParams(tempDir));
        assertFalse(good.isStale());
        assertNull(good.getSyncError());
        assertFalse(good.getModules().isEmpty());
        assertTrue(good.getLastSyncedAtEpochMs() > 0);
        assertNotNull(good.getModules().get(0).getGroovyDsl(), "Expected runtime GroovyDslMetadata on synced module");
        assertTrue(good.getModules().get(0).getGroovyDsl().getConfigurations().contains("implementation"),
                "Expected 'implementation' in module GroovyDslMetadata configurations");
        assertTrue(good.getModules().get(0).getGroovyDsl().getExtensions().stream()
                        .anyMatch(ext -> "java".equals(ext.getName())),
                "Expected 'java' extension in module GroovyDslMetadata");

        // Break build.gradle with invalid Groovy syntax and force re-import
        Thread.sleep(20);
        Files.writeString(tempDir.resolve("build.gradle"), """
                plugins {
                    id 'java'
                dependencies { invalid syntax (((
                """);
        ImportProjectParams retryParams = testParams(tempDir);
        retryParams.setForceRefresh(true);

        WorkspaceContext fallback = importer.importProject(tempDir, retryParams);
        assertTrue(fallback.isStale(), "Failed sync must return stale=true last-known-good fallback");
        assertTrue(fallback.isFromCache());
        assertNotNull(fallback.getSyncError());
        assertFalse(fallback.getSyncError().isBlank());
        assertTrue(fallback.getSyncError().contains("build.gradle")
                        && fallback.getSyncError().contains("\n"),
                "syncError must preserve full multi-line compiler diagnostic instead of 2-line truncation: "
                        + fallback.getSyncError());
        assertEquals(good.getModules().size(), fallback.getModules().size(),
                "Last-known-good fallback must preserve previously synced modules");
    }

    @Test
    @EnabledIfSystemProperty(named = "kb.gradle.integration.project", matches = ".+")
    void importsFlutterAndroidProjectWithNamedPluginDependencies() throws Exception {
        Path project = Path.of(System.getProperty("kb.gradle.integration.project"))
                .toAbsolutePath()
                .normalize();
        ImportProjectParams params = testParams(project);
        params.setForceRefresh(true);
        params.setOffline(false);

        WorkspaceContext context = new GradleProjectImporter().importProject(project, params);
        var app = context.getModules().stream()
                .filter(module -> "app".equals(module.getName()))
                .findFirst()
                .orElseThrow();

        assertEquals("17", context.getTargetJavaVersion());
        assertTrue(app.getLanguages().contains("kotlin"));
        assertTrue(app.getLanguages().contains("java"));
        assertTrue(context.getModules().stream()
                .anyMatch(module -> "device_info_plus".equals(module.getName())));
        assertTrue(app.getDependencies().stream().anyMatch(dependency ->
                "project".equals(dependency.getGroupId())
                        && "device_info_plus".equals(dependency.getArtifactId())
                        && "project".equals(dependency.getType())));
        assertFalse(app.getDependencies().stream().anyMatch(dependency ->
                "project".equals(dependency.getGroupId())
                        && "app".equals(dependency.getArtifactId())));
        assertFalse(app.getDependencies().stream().anyMatch(dependency ->
                (dependency.getGroupId() == null || dependency.getGroupId().isBlank())
                        && (dependency.getArtifactId() == null || dependency.getArtifactId().isBlank())
        ));
        assertFalse(app.getClassesDirs().stream().anyMatch(path ->
                path.replace('\\', '/').contains("/debugUnitTest/")
                        || path.replace('\\', '/').contains("/debugAndroidTest/")));
        assertTrue(app.getClasspath().stream().anyMatch(path ->
                path.replace('\\', '/').contains(
                        "/build/device_info_plus/tmp/kotlin-classes/debug"
                )));
    }

    @Test
    void collectsPerSubprojectTasksInsteadOfDuplicatingRootTasks(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("settings.gradle.kts"), """
                rootProject.name = "multi-tasks-demo"
                include("sub-lib", "sub-app")
                """);
        Files.writeString(root.resolve("build.gradle.kts"), """
                subprojects {
                    apply(plugin = "java-library")
                }
                """);
        Path subLib = root.resolve("sub-lib");
        Path subApp = root.resolve("sub-app");
        Files.createDirectories(subLib.resolve("src/main/java"));
        Files.createDirectories(subApp.resolve("src/main/java"));
        Files.writeString(subLib.resolve("build.gradle.kts"), """
                tasks.register("libCustomTask") {
                    group = "custom"
                }
                """);
        Files.writeString(subApp.resolve("build.gradle.kts"), """
                tasks.register("appCustomTask") {
                    group = "application"
                }
                """);

        ImportProjectParams params = testParams(root);
        params.setForceRefresh(true);
        WorkspaceContext context = new GradleProjectImporter().importProject(root, params);

        var libMod = context.getModules().stream()
                .filter(m -> "sub-lib".equals(m.getName())).findFirst().orElseThrow();
        var appMod = context.getModules().stream()
                .filter(m -> "sub-app".equals(m.getName())).findFirst().orElseThrow();

        // Each subproject must have its OWN Java + custom tasks, not root's :init/:wrapper tasks
        assertTrue(libMod.getTasks().stream().anyMatch(t -> ":sub-lib:compileJava".equals(t.getPath())),
                "Expected :sub-lib:compileJava in sub-lib tasks, got: " + libMod.getTasks().stream().map(t -> t.getPath()).toList());
        assertTrue(libMod.getTasks().stream().anyMatch(t -> ":sub-lib:libCustomTask".equals(t.getPath())),
                "Expected :sub-lib:libCustomTask in sub-lib tasks");
        assertFalse(libMod.getTasks().stream().anyMatch(t -> ":wrapper".equals(t.getPath())),
                "sub-lib must not duplicate root :wrapper task");

        assertTrue(appMod.getTasks().stream().anyMatch(t -> ":sub-app:build".equals(t.getPath())),
                "Expected :sub-app:build in sub-app tasks, got: " + appMod.getTasks().stream().map(t -> t.getPath()).toList());
        assertTrue(appMod.getTasks().stream().anyMatch(t -> ":sub-app:appCustomTask".equals(t.getPath())),
                "Expected :sub-app:appCustomTask in sub-app tasks");
        assertFalse(appMod.getTasks().stream().anyMatch(t -> ":sub-lib:libCustomTask".equals(t.getPath())),
                "sub-app must not contain sub-lib tasks");
    }

    @Test
    void detectAndroidSdkHomeSkipsWhenLocalPropertiesPresent(@TempDir Path tempDir) throws Exception {
        Path fakeSdk = tempDir.resolve("fake-sdk");
        Files.createDirectories(fakeSdk.resolve("platforms"));
        String escaped = fakeSdk.toAbsolutePath().normalize().toString().replace("\\", "\\\\").replace(":", "\\:");
        Files.writeString(tempDir.resolve("local.properties"), "sdk.dir=" + escaped + "\n");

        assertTrue(GradleProjectImporter.hasConfiguredAndroidSdk(tempDir));
        assertNull(GradleProjectImporter.detectAndroidSdkHome(tempDir));
    }

    @Test
    void isLikelyAndroidProjectDistinguishesJvmAndAndroidProjects(@TempDir Path tempDir) throws Exception {
        Path jvmProject = Files.createDirectories(tempDir.resolve("pure-jvm"));
        Files.writeString(jvmProject.resolve("settings.gradle.kts"), "rootProject.name = \"jvm\"");
        Files.writeString(jvmProject.resolve("build.gradle.kts"), "plugins { java }");
        assertFalse(GradleProjectImporter.isLikelyAndroidProject(jvmProject));

        Path androidProject = Files.createDirectories(tempDir.resolve("android-sample"));
        Files.writeString(androidProject.resolve("settings.gradle.kts"), "rootProject.name = \"app\"");
        Files.writeString(androidProject.resolve("build.gradle.kts"),
                "plugins { id(\"com.android.application\") version \"9.5.3\" }");
        assertTrue(GradleProjectImporter.isLikelyAndroidProject(androidProject));

        Path agpFixture = locateAgpFixture();
        if (agpFixture != null) {
            assertTrue(GradleProjectImporter.isLikelyAndroidProject(agpFixture));
        }
    }

    @Test
    void importsAgpMultiModuleFixtureWhenAndroidSdkAvailable() throws Exception {
        Path androidRoot = locateAgpFixture();
        Assumptions.assumeTrue(androidRoot != null && Files.isDirectory(androidRoot),
                "test-fixtures/gradle-agp-multi/android not present");
        boolean sdkAvailable = GradleProjectImporter.hasConfiguredAndroidSdk(androidRoot)
                || GradleProjectImporter.detectAndroidSdkHome(androidRoot) != null;
        Assumptions.assumeTrue(sdkAvailable, "Android SDK not available in environment");

        ImportProjectParams params = testParams(androidRoot);
        params.setForceRefresh(true);
        params.setOffline(false);

        WorkspaceContext context = new GradleProjectImporter().importProject(androidRoot, params);
        assertFalse(context.isStale(), "AGP fixture import must not be stale: " + context.getSyncError());
        assertNull(context.getSyncError());

        var app = context.getModules().stream()
                .filter(module -> "android-app".equals(module.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing android-app module: "
                        + context.getModules().stream().map(m -> m.getName()).toList()));
        var lib = context.getModules().stream()
                .filter(module -> "android-lib".equals(module.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing android-lib module"));

        assertEquals("android", app.getPackaging());
        assertEquals("android", lib.getPackaging());
        assertEquals("debug", app.getActiveVariant());
        assertEquals("debug", lib.getActiveVariant());
        assertFalse(app.getSourceRoots().isEmpty(), "android-app must expose sourceRoots");
        assertFalse(lib.getSourceRoots().isEmpty(), "android-lib must expose sourceRoots");
        assertTrue(app.getClasspath().stream().anyMatch(entry -> entry.endsWith("android.jar")),
                "android-app classpath must include android.jar");
        assertTrue(app.getDependencies().stream().anyMatch(dep ->
                        "project".equals(dep.getGroupId()) && "android-lib".equals(dep.getArtifactId())),
                "android-app must declare project dependency on android-lib");
    }

    private static Path locateAgpFixture() {
        String fixturesProp = System.getProperty("kb.fixtures.root", "").trim();
        if (!fixturesProp.isBlank()) {
            Path candidate = Path.of(fixturesProp).resolve("gradle-agp-multi/android").toAbsolutePath().normalize();
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        Path cur = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 4 && cur != null; i++, cur = cur.getParent()) {
            Path candidate = cur.resolve("test-fixtures/gradle-agp-multi/android");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static ImportProjectParams testParams(Path root) throws Exception {
        ImportProjectParams params = new ImportProjectParams(root.toString());
        String configuredHome = System.getProperty("kb.gradle.test.home", "").trim();
        if (!configuredHome.isBlank()) {
            params.setGradleHome(configuredHome);
            return params;
        }
        Path location = Path.of(
                GradleConnector.class.getProtectionDomain().getCodeSource().getLocation().toURI()
        ).toAbsolutePath();
        Path directory = Files.isDirectory(location) ? location : location.getParent();
        for (Path current = directory; current != null; current = current.getParent()) {
            if (Files.isRegularFile(current.resolve("bin/gradle"))
                    || Files.isRegularFile(current.resolve("bin/gradle.bat"))) {
                params.setGradleHome(current.toString());
                break;
            }
        }
        return params;
    }
}
