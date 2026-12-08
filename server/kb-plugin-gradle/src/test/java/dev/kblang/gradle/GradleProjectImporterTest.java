package dev.kblang.gradle;

import dev.kblang.api.WorkspaceContext;
import org.junit.jupiter.api.Test;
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
        WorkspaceContext ctx = importer.importProject(tempDir);

        assertEquals("gradle", ctx.getBuildTool());
        assertFalse(ctx.getModules().isEmpty());
        assertTrue(ctx.getModules().stream()
                .flatMap(m -> m.getSourceRoots().stream())
                .anyMatch(s -> s.endsWith("src/main/java")));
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
    }
}
