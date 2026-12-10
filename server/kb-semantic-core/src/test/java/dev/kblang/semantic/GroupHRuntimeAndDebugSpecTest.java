package dev.kblang.semantic;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.CodeLensParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Group H specification tests:
 * CodeLens + incremental compileWorkspace (H1), DAP session startup + JDK 8/17/21 version parsing (H2),
 * and VS Code extension sidebar project-detection gating contract (H3).
 */
class GroupHRuntimeAndDebugSpecTest {

    private static final long TIMEOUT_SEC = 10;
    private KbJavaLanguageServer activeServer;

    @AfterEach
    void tearDown() throws Exception {
        if (activeServer != null) {
            activeServer.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
            activeServer = null;
        }
    }

    @Test
    @DisplayName("H1: CodeLens provides Run/Debug on main() and kb/compileWorkspace incrementally skips unchanged files")
    void h1_codeLensAndIncrementalCompileWorkspace(@TempDir Path tempDir) throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src/main/java/demo"));
        Path outDir = Files.createDirectories(tempDir.resolve("target/classes"));
        Path mainFile = srcDir.resolve("MainEntry.java");
        String mainSrc = """
                package demo;
                public class MainEntry {
                    public static void main(String[] args) {
                        System.out.println("hello");
                    }
                }
                """;
        Files.writeString(mainFile, mainSrc);

        ModuleInfo mod = new ModuleInfo("demo", tempDir.toString());
        mod.setGroupId("dev.kblang.grouph");
        mod.setSourceRoots(List.of(tempDir.resolve("src/main/java").toString()));
        mod.setOutputDir(outDir.toString());
        mod.setLanguages(List.of("java"));

        String wsId = tempDir.toAbsolutePath().normalize().toString();
        WorkspaceContext ctx = new WorkspaceContext(wsId, wsId, "maven");
        ctx.setTargetJavaVersion("21");
        ctx.setModules(List.of(mod));

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        server.updateWorkspace(ctx);
        this.activeServer = server;

        String uri = mainFile.toUri().toString();
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, "java", 1, mainSrc)
        ));

        // 1. CodeLens has both Run and Debug commands
        List<? extends CodeLens> lenses = server.getTextDocumentService().codeLens(
                new CodeLensParams(new TextDocumentIdentifier(uri))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(lenses.stream().anyMatch(l -> l.getCommand() != null
                        && "kb.java.runMain".equals(l.getCommand().getCommand())),
                "Expected kb.java.runMain CodeLens");
        assertTrue(lenses.stream().anyMatch(l -> l.getCommand() != null
                        && "kb.java.debugMain".equals(l.getCommand().getCommand())),
                "Expected kb.java.debugMain CodeLens");

        // 2a. Cold start (no prior .class files in outputDir) signals needsFullBuild=true
        JavaCompilerEngine.CompileWorkspaceResult cold = server.compileWorkspace(Map.of("workspaceId", wsId))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(cold.success());
        assertTrue(cold.needsFullBuild(), "Empty outputDir must signal needsFullBuild=true");

        // 2b. Seed initial build output, then touch source -> incremental compile compiles dirty file and skips unchanged
        javax.tools.JavaCompiler javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, "-d", outDir.toString(), mainFile.toString()));
        Path compiledClass = outDir.resolve("demo/MainEntry.class");
        assertTrue(Files.isRegularFile(compiledClass));

        // Unchanged file is skipped (0 compiled)
        JavaCompilerEngine.CompileWorkspaceResult skipped = server.compileWorkspace(Map.of("workspaceId", wsId))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(skipped.success(), "Incremental compile on clean workspace must succeed: " + skipped.errors());
        assertEquals(0, skipped.compiledFiles(), "Unchanged workspace should compile 0 files");

        // Make source newer than .class -> incremental compile recompiles dirty file
        Files.setLastModifiedTime(mainFile, java.nio.file.attribute.FileTime.fromMillis(
                Files.getLastModifiedTime(compiledClass).toMillis() + 5_000
        ));
        JavaCompilerEngine.CompileWorkspaceResult dirty = server.compileWorkspace(Map.of("workspaceId", wsId))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(dirty.success(), "Incremental compile on dirty file must succeed: " + dirty.errors());
        assertEquals(1, dirty.compiledFiles(), "Expected 1 dirty file compiled");
    }

    @Test
    @DisplayName("H2: DAP session binds a live TCP port and parses JDK 8/17/21 version strings")
    void h2_dapSessionAndJdkVersionCompatibility(@TempDir Path tempDir) throws Exception {
        KbJavaLanguageServer server = new KbJavaLanguageServer();
        this.activeServer = server;

        int port = server.startDebugSession().get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(port > 0 && port <= 65535, "Expected valid DAP TCP port, got: " + port);

        assertEquals(8, KbJavaDebugServer.parseMajorJavaVersion("1.8.0_44"));
        assertEquals(17, KbJavaDebugServer.parseMajorJavaVersion("17.0.12"));
        assertEquals(21, KbJavaDebugServer.parseMajorJavaVersion("21.0.5"));
    }

    @Test
    @DisplayName("H3: Maven and Gradle VS Code extension manifests gate sidebar views with hasProjects context")
    void h3_extensionSidebarViewsAreGatedByProjectDetectionContext() throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath().normalize();
        while (repoRoot != null && !Files.isDirectory(repoRoot.resolve("extensions"))) {
            repoRoot = repoRoot.getParent();
        }
        assertNotNull(repoRoot, "Expected repository root containing extensions/");

        String mavenPkg = Files.readString(repoRoot.resolve("extensions/kb-maven/package.json"));
        assertTrue(mavenPkg.contains("\"when\": \"kb.maven.hasProjects\""),
                "kb-maven view must be gated by kb.maven.hasProjects so sidebar hides when no Maven project exists");

        String gradlePkg = Files.readString(repoRoot.resolve("extensions/kb-gradle/package.json"));
        assertTrue(gradlePkg.contains("\"when\": \"kb.gradle.hasProjects\""),
                "kb-gradle view must be gated by kb.gradle.hasProjects so sidebar hides when no Gradle project exists");
    }
}
