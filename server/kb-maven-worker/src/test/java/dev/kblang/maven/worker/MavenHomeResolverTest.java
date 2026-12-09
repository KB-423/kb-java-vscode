package dev.kblang.maven.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class MavenHomeResolverTest {
    @Test
    void configuredMavenHomeTakesPriorityOverProjectWrapper(@TempDir Path tempDir) throws Exception {
        Path configured = Files.createDirectories(tempDir.resolve("configured-maven"));
        Files.createDirectories(configured.resolve("lib"));
        Files.writeString(configured.resolve("lib/maven-core-3.9.9.jar"), "");
        Files.createDirectories(configured.resolve("bin"));

        Path project = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(project.resolve("mvnw"), "#!/bin/sh\n");

        var resolved = MavenHomeResolver.resolve(project, configured.toString());

        assertEquals(configured.toAbsolutePath().normalize(), resolved.home());
        assertEquals("configured", resolved.source());
    }

    @Test
    void projectWrapperIsDetectedWhenMavenHomeIsNotConfigured(@TempDir Path tempDir) throws Exception {
        assumeFalse(System.getProperty("os.name", "").toLowerCase().contains("windows"));
        Path maven = Files.createDirectories(tempDir.resolve("wrapper-maven"));
        Files.createDirectories(maven.resolve("lib"));
        Files.writeString(maven.resolve("lib/maven-core-3.9.0.jar"), "");
        Files.createDirectories(maven.resolve("bin"));

        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path wrapper = project.resolve("mvnw");
        Files.writeString(wrapper, "#!/bin/sh\necho \"Maven home: " + maven + "\"\n");
        wrapper.toFile().setExecutable(true);

        var resolved = MavenHomeResolver.resolve(project, null);

        assertEquals(maven.toAbsolutePath().normalize(), resolved.home());
        assertEquals("project-wrapper", resolved.source());
    }
}
