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
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, "<project><modelVersion>4.0.0</modelVersion></project>");

        ImportProjectParams params = new ImportProjectParams(tempDir.toString());
        params.setJavaHome("/opt/jdk-17");
        params.setProfiles(List.of("dev"));

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.getModules().add(new ModuleInfo("demo", tempDir.toString()));

        WorkspaceSnapshotCache.save("maven", tempDir, params, ctx);

        // 1. Exact same files and config -> cache hit
        Optional<WorkspaceContext> hit = WorkspaceSnapshotCache.tryLoad("maven", tempDir, params);
        assertTrue(hit.isPresent());
        assertTrue(hit.get().isFromCache());
        assertEquals("demo", hit.get().getModules().get(0).getName());

        // 2. Config change (javaHome) -> cache miss
        ImportProjectParams changedJava = new ImportProjectParams(tempDir.toString());
        changedJava.setJavaHome("/opt/jdk-21");
        changedJava.setProfiles(List.of("dev"));
        assertTrue(WorkspaceSnapshotCache.tryLoad("maven", tempDir, changedJava).isEmpty());

        // 3. Profile change -> cache miss
        ImportProjectParams changedProfile = new ImportProjectParams(tempDir.toString());
        changedProfile.setJavaHome("/opt/jdk-17");
        changedProfile.setProfiles(List.of("prod"));
        assertTrue(WorkspaceSnapshotCache.tryLoad("maven", tempDir, changedProfile).isEmpty());

        // 4. forceRefresh -> cache miss
        ImportProjectParams forced = new ImportProjectParams(tempDir.toString());
        forced.setJavaHome("/opt/jdk-17");
        forced.setProfiles(List.of("dev"));
        forced.setForceRefresh(true);
        assertTrue(WorkspaceSnapshotCache.tryLoad("maven", tempDir, forced).isEmpty());

        // 5. pom.xml modification -> cache miss
        Thread.sleep(20);
        Files.writeString(pom, "<project><modelVersion>4.0.0</modelVersion><name>updated</name></project>");
        assertTrue(WorkspaceSnapshotCache.tryLoad("maven", tempDir, params).isEmpty());

        // 6. Last-known-good fallback ignores fingerprint mismatch and stale saves never overwrite disk cache
        Optional<WorkspaceContext> lkg = WorkspaceSnapshotCache.tryLoadLastKnownGood("maven", tempDir);
        assertTrue(lkg.isPresent(), "Expected last-known-good snapshot to survive build file modification");
        assertTrue(lkg.get().isFromCache());
        assertTrue(lkg.get().getLastSyncedAtEpochMs() > 0);
        assertEquals("demo", lkg.get().getModules().get(0).getName());

        WorkspaceContext staleCtx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        staleCtx.setStale(true);
        staleCtx.setSyncError("broken");
        staleCtx.getModules().add(new ModuleInfo("should-not-overwrite", tempDir.toString()));
        WorkspaceSnapshotCache.save("maven", tempDir, params, staleCtx);

        Optional<WorkspaceContext> lkgAfterStaleSave = WorkspaceSnapshotCache.tryLoadLastKnownGood("maven", tempDir);
        assertTrue(lkgAfterStaleSave.isPresent());
        assertEquals("demo", lkgAfterStaleSave.get().getModules().get(0).getName(),
                "Stale context must never overwrite the persisted last-known-good snapshot");
    }
}
