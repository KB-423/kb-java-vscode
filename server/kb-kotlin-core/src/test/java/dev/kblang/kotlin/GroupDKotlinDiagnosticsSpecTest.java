package dev.kblang.kotlin;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Group D specification tests for {@code kb-kotlin-server}:
 * D3 Kotlin semantic diagnostics parity (cross-module clean, unresolved ref, type mismatch, sync suppression).
 */
class GroupDKotlinDiagnosticsSpecTest {

    @Test
    @DisplayName("D3 (Kotlin): Cross-module valid code has 0 errors; unresolved symbol & type mismatch report errors; sync suppresses")
    void d3_kotlinSemanticDiagnosticsParityAndSyncSuppression(@TempDir Path tempDir) throws Exception {
        Path sysRoot = tempDir.resolve("mod-system");
        Path appRoot = tempDir.resolve("mod-app");
        Path sysPkg = Files.createDirectories(sysRoot.resolve("src/main/kotlin/demo"));
        Path appPkg = Files.createDirectories(appRoot.resolve("src/main/kotlin/demo"));

        Path sysUser = sysPkg.resolve("SysUser.kt");
        String sysSrc = """
                package demo
                class SysUser {
                    fun count(): Int = 10
                }
                """;
        Files.writeString(sysUser, sysSrc);

        Path okFile = appPkg.resolve("ValidCaller.kt");
        String okSrc = """
                package demo
                fun ok(u: SysUser): Int = u.count()
                """;
        Files.writeString(okFile, okSrc);

        Path unresolvedFile = appPkg.resolve("UnresolvedCaller.kt");
        String unresolvedSrc = """
                package demo
                fun bad(): MissingType = TODO()
                """;
        Files.writeString(unresolvedFile, unresolvedSrc);

        Path mismatchFile = appPkg.resolve("MismatchCaller.kt");
        String mismatchSrc = """
                package demo
                fun badType(u: SysUser): String {
                    return u.count()
                }
                """;
        Files.writeString(mismatchFile, mismatchSrc);

        ModuleInfo sys = new ModuleInfo("mod-system", sysRoot.toString());
        sys.setGroupId("dev.kblang.groupd");
        sys.setSourceRoots(List.of(sysRoot.resolve("src/main/kotlin").toString()));
        sys.setLanguages(List.of("kotlin"));

        ModuleInfo app = new ModuleInfo("mod-app", appRoot.toString());
        app.setGroupId("dev.kblang.groupd");
        app.setSourceRoots(List.of(appRoot.resolve("src/main/kotlin").toString()));
        app.setLanguages(List.of("kotlin"));
        app.getDependencies().add(new DependencyInfo(
                app.getGroupId(), sys.getName(), "1.0.0-SNAPSHOT", "compile",
                sysRoot.resolve("pom.xml").toString(), null
        ));

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("17");
        ctx.setModules(List.of(sys, app));

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.updateWorkspace(ctx);
        engine.openDocument(sysUser.toUri(), sysSrc);
        engine.openDocument(okFile.toUri(), okSrc);
        engine.openDocument(unresolvedFile.toUri(), unresolvedSrc);
        engine.openDocument(mismatchFile.toUri(), mismatchSrc);

        // 1. Valid cross-module Kotlin code -> 0 errors
        List<Diagnostic> okDiags = engine.diagnose(okFile.toUri());
        assertTrue(errors(okDiags).isEmpty(),
                "Expected 0 errors for valid cross-module Kotlin file, got: " + okDiags);

        // 2. Unresolved symbol -> Error diagnostic
        List<Diagnostic> unresolvedDiags = engine.diagnose(unresolvedFile.toUri());
        assertFalse(errors(unresolvedDiags).isEmpty(),
                "Expected Error diagnostic for MissingType, got: " + unresolvedDiags);

        // 3. Type mismatch (Int returned where String expected) -> Error diagnostic
        List<Diagnostic> mismatchDiags = engine.diagnose(mismatchFile.toUri());
        assertFalse(errors(mismatchDiags).isEmpty(),
                "Expected Error diagnostic for Int-to-String return mismatch, got: " + mismatchDiags);

        // 4. Sync in progress suppresses diagnostics cleanly
        engine.setSyncInProgress(true);
        assertTrue(engine.diagnose(mismatchFile.toUri()).isEmpty());
        engine.setSyncInProgress(false);
        assertFalse(errors(engine.diagnose(mismatchFile.toUri())).isEmpty());
    }

    private static List<Diagnostic> errors(List<Diagnostic> diags) {
        return diags.stream().filter(d -> d.getSeverity() == DiagnosticSeverity.Error).toList();
    }
}
