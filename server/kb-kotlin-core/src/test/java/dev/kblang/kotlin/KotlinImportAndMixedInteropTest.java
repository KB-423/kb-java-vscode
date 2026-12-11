package dev.kblang.kotlin;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.VirtualJavaStub;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.SemanticTokens;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies overloaded top-level/static imports (e.g. {@code import kotlin.math.min}/{@code max}),
 * qualified import completion, mixed uncompiled Java source roots, and in-memory Java stub synthesis.
 */
class KotlinImportAndMixedInteropTest {

    @Test
    @DisplayName("import kotlin.math.min/max resolves cleanly for diagnostics, hover, definition, semanticTokens, and import completion")
    void resolvesOverloadedKotlinMathMinMaxImports(@TempDir Path tempDir) throws Exception {
        Path modRoot = tempDir.resolve("app");
        Path ktDir = Files.createDirectories(modRoot.resolve("src/main/kotlin/demo"));
        Path ktFile = ktDir.resolve("MathDemo.kt");
        String src = """
                package demo

                import kotlin.math.min
                import kotlin.math.max

                fun calc(a: Int, b: Int): Int {
                    return min(a, b) + max(a, b)
                }
                """;
        Files.writeString(ktFile, src);

        ModuleInfo mod = new ModuleInfo("app", modRoot.toString());
        mod.setSourceRoots(List.of(modRoot.resolve("src/main/kotlin").toString()));
        mod.setLanguages(List.of("kotlin"));

        WorkspaceContext ws = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "gradle");
        ws.setTargetJavaVersion("17");
        ws.setModules(List.of(mod));

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.updateWorkspace(ws);
        engine.openDocument(ktFile.toUri(), src);

        // 1. Diagnostics: 0 errors
        List<Diagnostic> errors = engine.diagnose(ktFile.toUri()).stream()
                .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                .toList();
        assertTrue(errors.isEmpty(), "Expected 0 errors for kotlin.math.min/max, got: " + errors);

        // 2. Hover on `min` in `import kotlin.math.min` (line 2, col 20)
        Hover hover = engine.hover(ktFile.toUri(), new Position(2, 20));
        assertNotNull(hover, "Expected hover on overloaded import kotlin.math.min");
        assertTrue(hover.getContents().getRight().getValue().contains("min("),
                "Expected overloaded min signatures in hover, got: " + hover.getContents().getRight().getValue());

        // 3. Go to definition on `max` in `import kotlin.math.max` (line 3, col 20)
        List<LocationLink> defs = engine.goToDefinitionLinks(ktFile.toUri(), new Position(3, 20));
        assertFalse(defs.isEmpty(), "Expected definition link for import kotlin.math.max");

        // 4. Semantic tokens include import line tokens
        SemanticTokens tokens = engine.semanticTokensFull(ktFile.toUri());
        assertNotNull(tokens);
        assertFalse(tokens.getData().isEmpty(), "Expected semantic tokens for file with overloaded imports");

        // 5. Qualified import completion: `import kotlin.math.mi` -> `min`
        String importCompSrc = """
                package demo

                import kotlin.math.mi
                """;
        engine.openDocument(ktFile.toUri(), importCompSrc);
        List<String> labels = engine.complete(ktFile.toUri(), new Position(2, 21)).stream()
                .map(CompletionItem::getLabel)
                .toList();
        assertTrue(labels.contains("min"), "Expected 'min' in `import kotlin.math.mi` completion, got: " + labels);
    }

    @Test
    @DisplayName("Mixed Java + Kotlin module resolves uncompiled Java static imports and generates Kotlin Java stubs")
    void resolvesUncompiledJavaSourceAndGeneratesStubs(@TempDir Path tempDir) throws Exception {
        Path modRoot = tempDir.resolve("mixed");
        Path javaDir = Files.createDirectories(modRoot.resolve("src/main/java/demo"));
        Path ktDir = Files.createDirectories(modRoot.resolve("src/main/kotlin/demo"));

        Path javaFile = javaDir.resolve("JavaMath.java");
        Files.writeString(javaFile, """
                package demo;
                public class JavaMath {
                    public static int clamp(int v, int lo, int hi) {
                        return Math.max(lo, Math.min(hi, v));
                    }
                }
                """);

        Path ktFile = ktDir.resolve("MixedCaller.kt");
        String ktSrc = """
                package demo

                import demo.JavaMath.clamp

                fun bounded(x: Int): Int = clamp(x, 0, 100)
                """;
        Files.writeString(ktFile, ktSrc);

        ModuleInfo mod = new ModuleInfo("mixed", modRoot.toString());
        mod.setSourceRoots(List.of(
                modRoot.resolve("src/main/java").toString(),
                modRoot.resolve("src/main/kotlin").toString()
        ));
        mod.setLanguages(List.of("java", "kotlin"));

        WorkspaceContext ws = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "gradle");
        ws.setTargetJavaVersion("17");
        ws.setModules(List.of(mod));

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.updateWorkspace(ws);
        engine.openDocument(ktFile.toUri(), ktSrc);

        List<Diagnostic> errors = engine.diagnose(ktFile.toUri()).stream()
                .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                .toList();
        assertTrue(errors.isEmpty(), "Expected 0 errors when importing uncompiled Java static method, got: " + errors);

        List<VirtualJavaStub> stubs = KotlinJavaStubGenerator.generateForFile(ktFile, ktSrc);
        assertEquals(1, stubs.size());
        assertEquals("demo.MixedCallerKt", stubs.get(0).fqn());
        assertTrue(stubs.get(0).javaSource().contains("public static int bounded(int x)"));
    }
}
