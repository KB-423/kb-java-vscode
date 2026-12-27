package dev.kblang.maven.worker;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class MavenHomeResolver {
    record MavenDistribution(Path home, String executable, String source) {
    }

    private static final Pattern MAVEN_HOME_PATTERN =
            Pattern.compile("(?m)^\\s*Maven home:\\s*(.+?)\\s*$");

    private MavenHomeResolver() {
    }

    static MavenDistribution resolve(Path projectRoot, String configuredMavenHome) throws Exception {
        if (configuredMavenHome != null && !configuredMavenHome.isBlank()) {
            MavenDistribution configured = fromPath(Path.of(configuredMavenHome.trim()), "configured");
            if (configured != null) {
                return configured;
            }
            throw new IOException("Configured Maven home is invalid: " + configuredMavenHome);
        }

        Path wrapper = wrapperExecutable(projectRoot);
        if (wrapper != null) {
            MavenDistribution detected = detectFromExecutable(wrapper, "project-wrapper");
            if (detected != null) {
                return detected;
            }
        }

        for (String key : List.of("MAVEN_HOME", "M2_HOME")) {
            String value = System.getenv(key);
            if (value != null && !value.isBlank()) {
                MavenDistribution detected = fromPath(Path.of(value.trim()), key);
                if (detected != null) {
                    return detected;
                }
            }
        }

        for (String executable : executableCandidates()) {
            MavenDistribution detected = detectFromExecutable(Path.of(executable), "PATH");
            if (detected != null) {
                return detected;
            }
        }
        throw new IOException(
                "No project Maven distribution found. Configure kb.maven.mavenHome, "
                        + "add a Maven wrapper, or put mvn on PATH."
        );
    }

    static MavenDistribution fromPath(Path candidate, String source) {
        Path normalized = candidate.toAbsolutePath().normalize();
        if (Files.isRegularFile(normalized)) {
            String name = normalized.getFileName().toString().toLowerCase(Locale.ROOT);
            if ("mvn".equals(name) || "mvn.cmd".equals(name) || "mvnw".equals(name) || "mvnw.cmd".equals(name)) {
                Path home = normalized.getParent() != null ? normalized.getParent().getParent() : null;
                if (isMavenHome(home)) {
                    return new MavenDistribution(home, normalized.toString(), source);
                }
            }
        }
        if (isMavenHome(normalized)) {
            Path executable = normalized.resolve("bin")
                    .resolve(isWindows() ? "mvn.cmd" : "mvn");
            return new MavenDistribution(normalized, executable.toString(), source);
        }
        return null;
    }

    private static MavenDistribution detectFromExecutable(Path executable, String source) {
        Path normalized = executable.toAbsolutePath().normalize();
        boolean explicitPath = executable.isAbsolute()
                || executable.toString().contains("/")
                || executable.toString().contains("\\");
        if (explicitPath && !Files.isRegularFile(normalized)) {
            return null;
        }
        if (Files.isRegularFile(normalized)) {
            MavenDistribution direct = fromPath(normalized, source);
            if (direct != null) {
                return direct;
            }
        }
        try {
            ProcessBuilder builder = new ProcessBuilder(executable.toString(), "-v");
            if (Files.isRegularFile(normalized) && normalized.getParent() != null) {
                builder.directory(normalized.getParent().toFile());
            }
            builder.redirectErrorStream(true);
            Process process = builder.start();
            // Drain stdout/stderr concurrently BEFORE waitFor to prevent OS pipe buffer deadlocks
            // (e.g. when mvnw downloads a Maven distribution on first run).
            java.util.concurrent.CompletableFuture<String> outputFuture = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try (InputStream input = process.getInputStream()) {
                    return new String(input.readAllBytes(), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    return "";
                }
            });
            boolean exited = process.waitFor(30, TimeUnit.SECONDS);
            if (!exited) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                outputFuture.cancel(true);
                return null;
            }
            if (process.exitValue() != 0) {
                outputFuture.cancel(true);
                return null;
            }
            String output = outputFuture.get(5, TimeUnit.SECONDS);
            Matcher matcher = MAVEN_HOME_PATTERN.matcher(output);
            if (matcher.find()) {
                return fromPath(Path.of(matcher.group(1).trim()), source);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static Path wrapperExecutable(Path projectRoot) {
        Path root = projectRoot.toAbsolutePath().normalize();
        String name = isWindows() ? "mvnw.cmd" : "mvnw";
        Path candidate = root.resolve(name);
        return Files.isRegularFile(candidate) ? candidate : null;
    }

    private static List<String> executableCandidates() {
        List<String> result = new ArrayList<>();
        result.add(isWindows() ? "mvn.cmd" : "mvn");
        result.add(isWindows() ? "mvn" : "mvn.cmd");
        return result;
    }

    private static boolean isMavenHome(Path candidate) {
        if (candidate == null || !Files.isDirectory(candidate.resolve("lib"))) {
            return false;
        }
        try (var files = Files.list(candidate.resolve("lib"))) {
            return files.anyMatch(path -> {
                String name = path.getFileName().toString();
                return Files.isRegularFile(path)
                        && name.startsWith("maven-core-")
                        && name.endsWith(".jar");
            });
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows");
    }
}
