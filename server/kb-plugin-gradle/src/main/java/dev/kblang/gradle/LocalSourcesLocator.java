package dev.kblang.gradle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Finds source JARs in local Gradle and Maven caches by module coordinates.
 */
final class LocalSourcesLocator {
    private final Path gradleModules;
    private final Path mavenRepository;

    LocalSourcesLocator(Path gradleUserHome, Path mavenRepository) {
        this.gradleModules = gradleUserHome.resolve("caches/modules-2/files-2.1");
        this.mavenRepository = mavenRepository;
    }

    Optional<String> find(String groupId, String artifactId, String version) {
        if (isBlank(groupId) || isBlank(artifactId) || isBlank(version)) {
            return Optional.empty();
        }
        Path gradleVersionDir = gradleModules
                .resolve(groupId)
                .resolve(artifactId)
                .resolve(version);
        Optional<String> gradle = findInGradleHashes(gradleVersionDir, artifactId, version);
        if (gradle.isPresent()) {
            return gradle;
        }

        Path mavenDir = mavenRepository
                .resolve(groupId.replace('.', '/'))
                .resolve(artifactId)
                .resolve(version);
        Path mavenSources = mavenDir.resolve(artifactId + "-" + version + "-sources.jar");
        if (Files.isRegularFile(mavenSources)) {
            return Optional.of(mavenSources.toAbsolutePath().normalize().toString());
        }
        return Optional.empty();
    }

    private static Optional<String> findInGradleHashes(
            Path versionDir,
            String artifactId,
            String version
    ) {
        if (!Files.isDirectory(versionDir)) {
            return Optional.empty();
        }
        String fileName = artifactId + "-" + version + "-sources.jar";
        try (var directories = Files.list(versionDir)) {
            for (Path hashDir : directories.toList()) {
                if (!Files.isDirectory(hashDir)) {
                    continue;
                }
                Path candidate = hashDir.resolve(fileName);
                if (Files.isRegularFile(candidate)) {
                    return Optional.of(candidate.toAbsolutePath().normalize().toString());
                }
            }
        } catch (Exception ignored) {
        }
        return Optional.empty();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
