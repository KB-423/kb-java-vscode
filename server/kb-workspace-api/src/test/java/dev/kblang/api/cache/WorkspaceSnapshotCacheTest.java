package dev.kblang.api.cache;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.ImportProjectParams;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceSnapshotCacheTest {

    @Test
    void invalidatesWhenBuildFileOrConfigChanges(@TempDir Path tempDir) throws Exception {
        Path cacheDir = tempDir.resolve("isolated-cache");
        String prevCacheDir = System.getProperty("kb.snapshot.cache.dir");
        System.setProperty("kb.snapshot.cache.dir", cacheDir.toString());
        try {
            Path projectDir = Files.createDirectories(tempDir.resolve("project"));
            Path pom = projectDir.resolve("pom.xml");
            Files.writeString(pom, "<project><modelVersion>4.0.0</modelVersion></project>");

            ImportProjectParams params = new ImportProjectParams(projectDir.toString());
            params.setJavaHome("/opt/jdk-17");
            params.setProfiles(List.of("dev"));

            WorkspaceContext ctx = new WorkspaceContext(projectDir.toString(), projectDir.toString(), "maven");
            ctx.getModules().add(new ModuleInfo("demo", projectDir.toString()));

            WorkspaceSnapshotCache.save("maven", projectDir, params, ctx);

            // 1. Exact same files and config -> cache hit
            Optional<WorkspaceContext> hit = WorkspaceSnapshotCache.tryLoad("maven", projectDir, params);
            assertTrue(hit.isPresent());
            assertTrue(hit.get().isFromCache());
            assertEquals("demo", hit.get().getModules().get(0).getName());

            // 2. Config change (javaHome) -> cache miss
            ImportProjectParams changedJava = new ImportProjectParams(projectDir.toString());
            changedJava.setJavaHome("/opt/jdk-21");
            changedJava.setProfiles(List.of("dev"));
            assertTrue(WorkspaceSnapshotCache.tryLoad("maven", projectDir, changedJava).isEmpty());

            // 3. Profile change -> cache miss
            ImportProjectParams changedProfile = new ImportProjectParams(projectDir.toString());
            changedProfile.setJavaHome("/opt/jdk-17");
            changedProfile.setProfiles(List.of("prod"));
            assertTrue(WorkspaceSnapshotCache.tryLoad("maven", projectDir, changedProfile).isEmpty());

            // 4. Properties change -> cache miss
            ImportProjectParams changedProps = new ImportProjectParams(projectDir.toString());
            changedProps.setJavaHome("/opt/jdk-17");
            changedProps.setProfiles(List.of("dev"));
            changedProps.setProperties(java.util.Map.of("foo", "bar"));
            assertTrue(WorkspaceSnapshotCache.tryLoad("maven", projectDir, changedProps).isEmpty());

            // 5. forceRefresh -> cache miss
            ImportProjectParams forced = new ImportProjectParams(projectDir.toString());
            forced.setJavaHome("/opt/jdk-17");
            forced.setProfiles(List.of("dev"));
            forced.setForceRefresh(true);
            assertTrue(WorkspaceSnapshotCache.tryLoad("maven", projectDir, forced).isEmpty());

            // 6. pom.xml modification -> cache miss
            Thread.sleep(20);
            Files.writeString(pom, "<project><modelVersion>4.0.0</modelVersion><name>updated</name></project>");
            assertTrue(WorkspaceSnapshotCache.tryLoad("maven", projectDir, params).isEmpty());

            // 7. Last-known-good fallback ignores fingerprint mismatch and stale saves never overwrite disk cache
            Optional<WorkspaceContext> lkg = WorkspaceSnapshotCache.tryLoadLastKnownGood("maven", projectDir);
            assertTrue(lkg.isPresent(), "Expected last-known-good snapshot to survive build file modification");
            assertTrue(lkg.get().isFromCache());
            assertTrue(lkg.get().getLastSyncedAtEpochMs() > 0);
            assertEquals("demo", lkg.get().getModules().get(0).getName());

            WorkspaceContext staleCtx = new WorkspaceContext(projectDir.toString(), projectDir.toString(), "maven");
            staleCtx.setStale(true);
            staleCtx.setSyncError("broken");
            staleCtx.getModules().add(new ModuleInfo("should-not-overwrite", projectDir.toString()));
            WorkspaceSnapshotCache.save("maven", projectDir, params, staleCtx);

            Optional<WorkspaceContext> lkgAfterStaleSave = WorkspaceSnapshotCache.tryLoadLastKnownGood("maven", projectDir);
            assertTrue(lkgAfterStaleSave.isPresent());
            assertEquals("demo", lkgAfterStaleSave.get().getModules().get(0).getName(),
                    "Stale context must never overwrite the persisted last-known-good snapshot");
        } finally {
            if (prevCacheDir == null) System.clearProperty("kb.snapshot.cache.dir");
            else System.setProperty("kb.snapshot.cache.dir", prevCacheDir);
        }
    }

    @Test
    void concurrentSavesAndCorruptCacheRecoverGracefully(@TempDir Path tempDir) throws Exception {
        Path cacheDir = tempDir.resolve("isolated-cache");
        String prevCacheDir = System.getProperty("kb.snapshot.cache.dir");
        System.setProperty("kb.snapshot.cache.dir", cacheDir.toString());
        try {
            Path projectDir = Files.createDirectories(tempDir.resolve("project"));
            Files.writeString(projectDir.resolve("pom.xml"), "<project/>");
            try {
                Files.createSymbolicLink(projectDir.resolve("broken-link"), tempDir.resolve("does-not-exist"));
            } catch (Exception ignored) {
            }
            ImportProjectParams params = new ImportProjectParams(projectDir.toString());
            WorkspaceContext ctx = new WorkspaceContext(projectDir.toString(), projectDir.toString(), "maven");
            ctx.getModules().add(new ModuleInfo("concurrent", projectDir.toString()));

            var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
            try {
                List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
                for (int i = 0; i < 12; i++) {
                    futures.add(pool.submit(() -> WorkspaceSnapshotCache.save("maven", projectDir, params, ctx)));
                }
                for (var f : futures) {
                    f.get();
                }
            } finally {
                pool.shutdownNow();
            }
            assertTrue(WorkspaceSnapshotCache.tryLoad("maven", projectDir, params).isPresent());

            // Corrupt the cache file -> tryLoad returns empty without throwing
            try (var stream = Files.list(cacheDir)) {
                Path cacheFile = stream.findFirst().orElseThrow();
                Files.writeString(cacheFile, "{not valid json");
            }
            assertTrue(WorkspaceSnapshotCache.tryLoad("maven", projectDir, params).isEmpty());
        } finally {
            if (prevCacheDir == null) System.clearProperty("kb.snapshot.cache.dir");
            else System.setProperty("kb.snapshot.cache.dir", prevCacheDir);
        }
    }

    @Test
    void computeFingerprintHandlesNullProfilesGracefully(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), "<project/>");
        ImportProjectParams params = new ImportProjectParams(tempDir.toString());
        params.setProfiles(null);
        String fp = WorkspaceSnapshotCache.computeFingerprint("maven", tempDir, params);
        assertNotNull(fp);
        assertFalse(fp.isBlank());
    }
}
