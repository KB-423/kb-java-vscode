package dev.kblang.kotlin;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Group A specification tests for {@code kb-kotlin-server}:
 * transitive Maven reactor discovery via {@code DependencyInfo.children} (A1)
 * and Gradle KTS non-public/top-level symbol resolution (A5).
 */
class GroupAKotlinBuildModelSpecTest {

    @Test
    @DisplayName("A1 (Kotlin): Resolves transitive Maven reactor sibling nested under DependencyInfo.children")
    void a1_resolvesTransitiveChildrenReactorSiblingInKotlin(@TempDir Path tempDir) throws Exception {
        Path baseRoot = tempDir.resolve("mod-base");
        Path appRoot = tempDir.resolve("mod-app");
        Path basePkg = Files.createDirectories(baseRoot.resolve("src/main/kotlin/demo"));
        Path appPkg = Files.createDirectories(appRoot.resolve("src/main/kotlin/demo"));

        Path baseModel = basePkg.resolve("BaseToken.kt");
        String baseSrc = """
                package demo
                class BaseToken {
                    fun code(): String = "ok"
                }
                """;
        Files.writeString(baseModel, baseSrc);

        Path caller = appPkg.resolve("AppUse.kt");
        String callerSrc = """
                package demo
                fun read(t: BaseToken): String {
                    return t.code()
                }
                """;
        Files.writeString(caller, callerSrc);

        ModuleInfo base = new ModuleInfo("mod-base", baseRoot.toString());
        base.setGroupId("dev.kblang.kotlin.spec");
        base.setSourceRoots(List.of(baseRoot.resolve("src/main/kotlin").toString()));
        base.setLanguages(List.of("kotlin"));

        ModuleInfo app = new ModuleInfo("mod-app", appRoot.toString());
        app.setGroupId("dev.kblang.kotlin.spec");
        app.setSourceRoots(List.of(appRoot.resolve("src/main/kotlin").toString()));
        app.setLanguages(List.of("kotlin"));

        DependencyInfo starter = new DependencyInfo("com.ext", "kotlin-starter", "1.0.0", "compile", null, null);
        starter.getChildren().add(new DependencyInfo(
                base.getGroupId(), base.getName(), "1.0.0-SNAPSHOT", "compile", null, null
        ));
        app.getDependencies().add(starter);

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("17");
        ctx.setModules(List.of(base, app));

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.updateWorkspace(ctx);
        engine.openDocument(baseModel.toUri(), baseSrc);
        engine.openDocument(caller.toUri(), callerSrc);

        int line = 2;
        int col = callerSrc.lines().skip(line).findFirst().orElseThrow().indexOf("code") + 1;
        List<LocationLink> defs = engine.goToDefinitionLinks(caller.toUri(), new Position(line, col));
        assertEquals(1, defs.size(), "Expected Kotlin definition into transitive children reactor module");
        assertTrue(defs.get(0).getTargetUri().endsWith("/mod-base/src/main/kotlin/demo/BaseToken.kt"),
                "Got unexpected URI: " + defs.get(0).getTargetUri());

        List<Diagnostic> errors = engine.diagnose(caller.toUri()).stream()
                .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                .toList();
        assertTrue(errors.isEmpty(), "Expected 0 Kotlin errors for transitive children sibling, got: " + errors);
    }
}
