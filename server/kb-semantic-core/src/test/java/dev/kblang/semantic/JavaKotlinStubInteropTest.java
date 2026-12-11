package dev.kblang.semantic;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.CrossLanguageBridge;
import dev.kblang.api.plugin.HostServices;
import dev.kblang.api.plugin.SharedDocumentStore;
import dev.kblang.api.plugin.VirtualJavaStub;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.services.LanguageClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that {@link JavaCompilerEngine} resolves uncompiled Kotlin declarations in mixed modules
 * via {@link CrossLanguageBridge} {@link VirtualJavaStub}s with 0 diagnostics and jumps directly to the {@code .kt} file.
 */
class JavaKotlinStubInteropTest {

    @Test
    @DisplayName("Java resolves uncompiled Kotlin top-level *Kt facade via VirtualJavaStub and navigates to .kt source")
    void javaResolvesKotlinStubAndNavigatesToKtFile(@TempDir Path tempDir) throws Exception {
        Path modRoot = tempDir.resolve("mixed-app");
        Path javaDir = Files.createDirectories(modRoot.resolve("src/main/java/demo"));
        Path ktDir = Files.createDirectories(modRoot.resolve("src/main/kotlin/demo"));

        Path ktFile = ktDir.resolve("MathExt.kt");
        Files.writeString(ktFile, """
                package demo

                fun clampValue(v: Int, lo: Int, hi: Int): Int = v
                """);

        Path javaFile = javaDir.resolve("Caller.java");
        String javaSrc = """
                package demo;

                public class Caller {
                    public int run(int x) {
                        return MathExtKt.clampValue(x, 0, 100);
                    }
                }
                """;
        Files.writeString(javaFile, javaSrc);

        ModuleInfo mod = new ModuleInfo("mixed-app", modRoot.toString());
        mod.setSourceRoots(List.of(
                modRoot.resolve("src/main/java").toString(),
                modRoot.resolve("src/main/kotlin").toString()
        ));
        mod.setLanguages(List.of("java", "kotlin"));

        WorkspaceContext ws = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "gradle");
        ws.setTargetJavaVersion("17");
        ws.setModules(List.of(mod));

        VirtualJavaStub stub = new VirtualJavaStub(
                "demo.MathExtKt",
                "demo",
                """
                package demo;
                public final class MathExtKt {
                    public static int clampValue(int v, int lo, int hi) { throw new RuntimeException("Stub"); }
                }
                """,
                ktFile.toUri(),
                Map.of("clampValue", 2),
                "stub-hash-1"
        );

        WorkspaceIndex workspaceIndex = new WorkspaceIndex();
        workspaceIndex.updateWorkspace(ws);
        JarSourceResolver jarResolver = new JarSourceResolver(workspaceIndex);
        GlobalClassIndex globalIndex = new GlobalClassIndex();
        JavaCompilerEngine engine = new JavaCompilerEngine(workspaceIndex, jarResolver, globalIndex);
        engine.setHostServices(new StubHostServices(ws, List.of(stub)));
        engine.openDocument(javaFile.toUri(), javaSrc);

        // 1. Diagnostics: 0 errors (MathExtKt.clampValue resolved purely from VirtualJavaStub)
        List<Diagnostic> errors = engine.diagnose(javaFile.toUri()).values().stream()
                .flatMap(List::stream)
                .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                .toList();
        assertTrue(errors.isEmpty(), "Expected 0 errors when calling Kotlin stub from Java, got: " + errors);

        // 2. Go to Definition on `clampValue` (line 4, col 27) -> redirects to MathExt.kt line 2
        List<Location> defs = engine.goToDefinition(javaFile.toUri(), new Position(4, 27));
        assertFalse(defs.isEmpty(), "Expected definition navigating to MathExt.kt");
        assertTrue(defs.get(0).getUri().endsWith("MathExt.kt"),
                "Expected target URI to be MathExt.kt, got: " + defs.get(0).getUri());
        assertEquals(2, defs.get(0).getRange().getStart().getLine());
    }

    @Test
    @DisplayName("Multiple String occurrences return distinct LocationLink originSelectionRange and Hover range")
    void multipleStringOccurrencesHaveDistinctOriginAndHoverRanges(@TempDir Path tempDir) throws Exception {
        Path modRoot = tempDir.resolve("multi-str");
        Path javaDir = Files.createDirectories(modRoot.resolve("src/main/java/demo"));
        Path javaFile = javaDir.resolve("MultiString.java");
        String src = """
                package demo;

                public class MultiString {
                    private String first;
                    private String second;
                }
                """;
        Files.writeString(javaFile, src);

        ModuleInfo mod = new ModuleInfo("multi-str", modRoot.toString());
        mod.setSourceRoots(List.of(modRoot.resolve("src/main/java").toString()));
        mod.setLanguages(List.of("java"));
        WorkspaceContext ws = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "gradle");
        ws.setTargetJavaVersion("17");
        ws.setModules(List.of(mod));

        WorkspaceIndex workspaceIndex = new WorkspaceIndex();
        workspaceIndex.updateWorkspace(ws);
        JavaCompilerEngine engine = new JavaCompilerEngine(
                workspaceIndex, new JarSourceResolver(workspaceIndex), new GlobalClassIndex()
        );
        engine.openDocument(javaFile.toUri(), src);

        // First `String` on line 3, col 14; second `String` on line 4, col 14
        List<LocationLink> link1 = engine.goToDefinitionLinks(javaFile.toUri(), new Position(3, 14));
        List<LocationLink> link2 = engine.goToDefinitionLinks(javaFile.toUri(), new Position(4, 14));
        assertEquals(1, link1.size());
        assertEquals(1, link2.size());
        assertEquals(3, link1.get(0).getOriginSelectionRange().getStart().getLine());
        assertEquals(4, link2.get(0).getOriginSelectionRange().getStart().getLine());
        assertNotEquals(link1.get(0).getOriginSelectionRange(), link2.get(0).getOriginSelectionRange());

        Hover hover1 = engine.hover(javaFile.toUri(), new Position(3, 14));
        Hover hover2 = engine.hover(javaFile.toUri(), new Position(4, 14));
        assertNotNull(hover1.getRange());
        assertNotNull(hover2.getRange());
        assertEquals(3, hover1.getRange().getStart().getLine());
        assertEquals(4, hover2.getRange().getStart().getLine());
    }

    private static final class StubHostServices implements HostServices, CrossLanguageBridge {
        private final WorkspaceContext ws;
        private final List<VirtualJavaStub> stubs;

        StubHostServices(WorkspaceContext ws, List<VirtualJavaStub> stubs) {
            this.ws = ws;
            this.stubs = stubs;
        }

        @Override
        public SharedDocumentStore documents() {
            return new SharedDocumentStore() {
                @Override
                public Optional<String> getOpenContent(URI uri) {
                    return Optional.empty();
                }

                @Override
                public String readCurrentContent(URI uri) {
                    return null;
                }

                @Override
                public Map<URI, String> snapshotOpenDocuments() {
                    return Map.of();
                }

                @Override
                public long revision() {
                    return 1;
                }
            };
        }

        @Override
        public Collection<WorkspaceContext> workspaces() {
            return List.of(ws);
        }

        @Override
        public CrossLanguageBridge bridge() {
            return this;
        }

        @Override
        public LanguageClient client() {
            return null;
        }

        @Override
        public ExecutorService pluginExecutor(String pluginId) {
            return Executors.newSingleThreadExecutor();
        }

        @Override
        public List<VirtualJavaStub> getKotlinJavaStubs(String workspaceId, String moduleName) {
            return stubs;
        }

        @Override
        public void notifyStubsInvalidated(String workspaceId, String moduleName, Set<String> affectedFqns) {
        }

        @Override
        public List<Location> findCrossLanguageReferences(String originPluginId, String symbolFqn, String memberName, boolean includeDeclaration) {
            return List.of();
        }

        @Override
        public List<Location> findCrossLanguageImplementations(String originPluginId, String symbolFqn, String memberName) {
            return List.of();
        }
    }
}
