package dev.kblang.gradle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LocalSourcesLocatorTest {
    @Test
    void findsGradleAndMavenSourceJarsByCoordinates(@TempDir Path tempDir) throws Exception {
        Path gradleHome = Files.createDirectories(tempDir.resolve("gradle"));
        Path mavenRepo = Files.createDirectories(tempDir.resolve("m2"));
        Path gradleSource = gradleHome.resolve(
                "caches/modules-2/files-2.1/com.example/demo/1.0/hash/demo-1.0-sources.jar"
        );
        Files.createDirectories(gradleSource.getParent());
        Files.writeString(gradleSource, "");

        LocalSourcesLocator locator = new LocalSourcesLocator(gradleHome, mavenRepo);
        assertEquals(
                gradleSource.toAbsolutePath().normalize().toString(),
                locator.find("com.example", "demo", "1.0").orElseThrow()
        );

        Path mavenSource = mavenRepo.resolve(
                "org/example/other/2.0/other-2.0-sources.jar"
        );
        Files.createDirectories(mavenSource.getParent());
        Files.writeString(mavenSource, "");
        assertEquals(
                mavenSource.toAbsolutePath().normalize().toString(),
                locator.find("org.example", "other", "2.0").orElseThrow()
        );
    }
}
