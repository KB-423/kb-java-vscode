package dev.kblang.api.cache;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.ImportProjectParams;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Disk snapshot cache for {@link WorkspaceContext} with strict build-file and
 * configuration fingerprinting so stale caches are never served after config or build edits.
 */
public final class WorkspaceSnapshotCache {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final int CACHE_SCHEMA_VERSION = 15;
    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", ".gradle", ".idea", ".vscode", "target", "build", "out", "node_modules"
    );
    private static final Set<String> MAVEN_BUILD_FILES = Set.of(
            "pom.xml", "maven.config", "jvm.config", "extensions.xml",
            "maven-wrapper.properties"
    );
    private static final Set<String> GRADLE_BUILD_FILES = Set.of(
            "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts",
            "gradle.properties", "gradle-wrapper.properties", "libs.versions.toml"
    );

    private static final class CacheEntry {
        int schemaVersion;
        String fingerprint;
        long createdAtEpochMs;
        WorkspaceContext context;
    }

    private WorkspaceSnapshotCache() {
    }

    public static Optional<WorkspaceContext> tryLoad(
            String buildTool,
            Path projectRoot,
            ImportProjectParams params
    ) {
        if (params != null && (params.isForceRefresh() || params.isDownloadSources())) {
            return Optional.empty();
        }
        try {
            Path cacheFile = cacheFilePath(buildTool, projectRoot);
            if (!Files.isRegularFile(cacheFile)) {
                return Optional.empty();
            }
            String json = Files.readString(cacheFile, StandardCharsets.UTF_8);
            CacheEntry entry = GSON.fromJson(json, CacheEntry.class);
            if (entry == null || entry.schemaVersion != CACHE_SCHEMA_VERSION || entry.context == null) {
                return Optional.empty();
            }
            String currentFingerprint = computeFingerprint(buildTool, projectRoot, params);
            if (!currentFingerprint.equals(entry.fingerprint)) {
                return Optional.empty();
            }
            entry.context.setFromCache(true);
            entry.context.setStale(false);
            entry.context.setSyncError(null);
            entry.context.setLastSyncedAtEpochMs(entry.createdAtEpochMs);
            return Optional.of(entry.context);
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    /**
     * Loads the last successfully persisted snapshot for {@code projectRoot} without checking
     * build-file fingerprints. Used as a last-known-good fallback when a Gradle/Maven sync fails
     * so the IDE retains full code intelligence instead of wiping out project configuration.
     */
    public static Optional<WorkspaceContext> tryLoadLastKnownGood(
            String buildTool,
            Path projectRoot
    ) {
        try {
            Path cacheFile = cacheFilePath(buildTool, projectRoot);
            if (!Files.isRegularFile(cacheFile)) {
                return Optional.empty();
            }
            String json = Files.readString(cacheFile, StandardCharsets.UTF_8);
            CacheEntry entry = GSON.fromJson(json, CacheEntry.class);
            if (entry == null || entry.schemaVersion != CACHE_SCHEMA_VERSION || entry.context == null) {
                return Optional.empty();
            }
            if (entry.context.getModules().isEmpty() && entry.context.getScriptClasspath().isEmpty()) {
                return Optional.empty();
            }
            entry.context.setFromCache(true);
            entry.context.setLastSyncedAtEpochMs(entry.createdAtEpochMs);
            return Optional.of(entry.context);
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    public static void save(
            String buildTool,
            Path projectRoot,
            ImportProjectParams params,
            WorkspaceContext context
    ) {
        if (context == null || context.isStale()) {
            return;
        }
        try {
            Path cacheFile = cacheFilePath(buildTool, projectRoot);
            Files.createDirectories(cacheFile.getParent());

            long now = System.currentTimeMillis();
            CacheEntry entry = new CacheEntry();
            entry.schemaVersion = CACHE_SCHEMA_VERSION;
            entry.fingerprint = computeFingerprint(buildTool, projectRoot, params);
            entry.createdAtEpochMs = now;
            context.setFromCache(false);
            context.setStale(false);
            context.setSyncError(null);
            context.setLastSyncedAtEpochMs(now);
            entry.context = context;

            Path tmpFile = Files.createTempFile(cacheFile.getParent(), cacheFile.getFileName().toString() + ".", ".tmp");
            try {
                Files.writeString(tmpFile, GSON.toJson(entry), StandardCharsets.UTF_8);
                try {
                    Files.move(tmpFile, cacheFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmpFile, cacheFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                try {
                    Files.deleteIfExists(tmpFile);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
            // Cache write failure should never fail project import.
        }
    }

    public static String computeFingerprint(
            String buildTool,
            Path projectRoot,
            ImportProjectParams params
    ) throws Exception {
        Path normalizedRoot = projectRoot.toAbsolutePath().normalize();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");

        updateDigest(digest, "schema=" + CACHE_SCHEMA_VERSION);
        updateDigest(digest, "tool=" + safe(buildTool));
        updateDigest(digest, "root=" + normalizedRoot);

        if (params != null) {
            updateDigest(digest, "javaHome=" + safe(params.getJavaHome()));
            updateDigest(digest, "mavenHome=" + safe(params.getMavenHome()));
            updateDigest(digest, "userSettingsFile=" + safe(params.getUserSettingsFile()));
            updateDigest(digest, "localRepository=" + safe(params.getLocalRepository()));
            updateDigest(digest, "gradleHome=" + safe(params.getGradleHome()));
            updateDigest(digest, "gradleUserHome=" + safe(params.getGradleUserHome()));
            updateDigest(digest, "mavenWorkerClasspath=" + safe(params.getMavenWorkerClasspath()));
            updateDigest(digest, "vmOptions=" + safe(params.getVmOptions()));
            updateDigest(digest, "offline=" + params.isOffline());

            List<String> rawProfiles = params.getProfiles();
            List<String> profiles = rawProfiles != null ? new ArrayList<>(rawProfiles) : new ArrayList<>();
            Collections.sort(profiles);
            updateDigest(digest, "profiles=" + String.join(",", profiles));

            if (params.getProperties() != null && !params.getProperties().isEmpty()) {
                List<String> propEntries = new ArrayList<>();
                for (Map.Entry<String, String> entry : params.getProperties().entrySet()) {
                    if (entry.getKey() != null && !entry.getKey().isBlank()) {
                        propEntries.add(entry.getKey().trim() + "=" + safe(entry.getValue()));
                    }
                }
                Collections.sort(propEntries);
                updateDigest(digest, "properties=" + String.join(";", propEntries));
            }
        }

        // Include external settings / properties file metadata so editing settings.xml invalidates cache
        if ("maven".equalsIgnoreCase(buildTool)) {
            Path settingsPath = resolveMavenSettingsPath(params);
            if (settingsPath != null && Files.isRegularFile(settingsPath)) {
                updateFileMeta(digest, "settings:" + settingsPath, settingsPath);
            }
        } else if ("gradle".equalsIgnoreCase(buildTool)) {
            Path gradleUserHome = resolveGradleUserHomePath(params);
            Path userProps = gradleUserHome.resolve("gradle.properties");
            if (Files.isRegularFile(userProps)) {
                updateFileMeta(digest, "userProps:" + userProps, userProps);
            }
        }

        Set<String> trackedNames = "maven".equalsIgnoreCase(buildTool) ? MAVEN_BUILD_FILES : GRADLE_BUILD_FILES;
        TreeMap<String, Path> discovered = new TreeMap<>();
        if (Files.isDirectory(normalizedRoot)) {
            Files.walkFileTree(normalizedRoot, Collections.emptySet(), 8, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(normalizedRoot)) {
                        Path name = dir.getFileName();
                        if (name != null && IGNORED_DIRS.contains(name.toString())) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    Path name = file.getFileName();
                    if (name != null && trackedNames.contains(name.toString())) {
                        String rel = normalizedRoot.relativize(file).toString().replace('\\', '/');
                        discovered.put(rel, file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, java.io.IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        }

        for (var entry : discovered.entrySet()) {
            updateFileMeta(digest, entry.getKey(), entry.getValue());
        }

        return bytesToHex(digest.digest());
    }

    private static Path resolveMavenSettingsPath(ImportProjectParams params) {
        if (params != null && params.getUserSettingsFile() != null && !params.getUserSettingsFile().isBlank()) {
            return Path.of(params.getUserSettingsFile().trim()).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("user.home"), ".m2", "settings.xml");
    }

    private static Path resolveGradleUserHomePath(ImportProjectParams params) {
        if (params != null && params.getGradleUserHome() != null && !params.getGradleUserHome().isBlank()) {
            return Path.of(params.getGradleUserHome().trim()).toAbsolutePath().normalize();
        }
        String env = System.getenv("GRADLE_USER_HOME");
        if (env != null && !env.isBlank()) {
            return Path.of(env.trim()).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("user.home"), ".gradle");
    }

    private static void updateFileMeta(MessageDigest digest, String label, Path file) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
        updateDigest(digest, label + "|" + attrs.lastModifiedTime().toMillis() + "|" + attrs.size());
    }

    private static void updateDigest(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) '\n');
    }

    private static Path cacheFilePath(String buildTool, Path projectRoot) throws Exception {
        String overrideDir = System.getProperty("kb.snapshot.cache.dir");
        Path dir;
        if (overrideDir != null && !overrideDir.isBlank()) {
            dir = Path.of(overrideDir.trim());
        } else {
            String xdg = System.getenv("XDG_CACHE_HOME");
            Path cacheBase = (xdg != null && !xdg.isBlank())
                    ? Path.of(xdg)
                    : Path.of(System.getProperty("user.home"), ".cache");
            dir = cacheBase.resolve("kb-lang").resolve("snapshots");
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(projectRoot.toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8));
        String hash = bytesToHex(digest.digest()).substring(0, 24);
        return dir.resolve(buildTool.toLowerCase() + "-" + hash + ".json");
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
