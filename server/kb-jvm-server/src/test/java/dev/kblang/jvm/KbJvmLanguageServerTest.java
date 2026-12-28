package dev.kblang.jvm;

import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.HostServices;
import dev.kblang.api.plugin.LanguagePlugin;
import dev.kblang.api.plugin.VirtualJavaStub;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.SemanticTokensLegend;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class KbJvmLanguageServerTest {

    @Test
    @DisplayName("kb-jvm-server: lazy Kotlin plugin stays unloaded on pure Java activity, shares open documents, and bridges stubs")
    void lazyRegistrationAndSharedDocumentStore(@TempDir Path tempDir) throws Exception {
        KbJvmLanguageServer server = new KbJvmLanguageServer(false);
        InitializeResult init = server.initialize(new InitializeParams()).get(5, TimeUnit.SECONDS);
        assertNotNull(init.getCapabilities());

        AtomicBoolean kotlinFactoryCalled = new AtomicBoolean(false);
        server.getRegistry().registerBuiltin(
                "kotlin-lazy",
                Set.of("kotlin"),
                Set.of(".kt", ".kts"),
                Set.of(),
                () -> {
                    kotlinFactoryCalled.set(true);
                    return new DummyPlugin("kotlin-lazy", Set.of("kotlin"), Set.of(".kt", ".kts"), new AtomicBoolean(), List.of());
                },
                true
        );
        assertFalse(server.getRegistry().isPluginLoaded("kotlin-lazy"));
        assertFalse(kotlinFactoryCalled.get());

        AtomicBoolean javaOpened = new AtomicBoolean(false);
        LanguagePlugin fakeJava = new DummyPlugin("java", Set.of("java"), Set.of(".java"), javaOpened, List.of());
        server.getRegistry().registerInProcess(fakeJava);

        URI javaUri = tempDir.resolve("Main.java").toUri();
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(javaUri.toString(), "java", 1, "class Main {}")
        ));
        assertTrue(javaOpened.get());
        assertFalse(server.getRegistry().isPluginLoaded("kotlin-lazy"));
        assertEquals("class Main {}", server.getDocumentStore().getOpenContent(javaUri).orElse(null));

        server.getTextDocumentService().didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(javaUri.toString(), 2),
                List.of(new TextDocumentContentChangeEvent("class Main { int x = 1; }"))
        ));
        assertEquals("class Main { int x = 1; }", server.getDocumentStore().getOpenContent(javaUri).orElse(null));

        VirtualJavaStub stub = new VirtualJavaStub(
                "demo.MathUtilsKt", "demo",
                "package demo;\npublic final class MathUtilsKt { public static int min(int a, int b) { throw new RuntimeException(); } }\n",
                tempDir.resolve("MathUtils.kt").toUri(),
                Map.of("min", 1),
                "hash1"
        );
        LanguagePlugin fakeKotlin = new DummyPlugin("kotlin", Set.of("kotlin"), Set.of(".kt"), new AtomicBoolean(), List.of(stub));
        server.getRegistry().registerInProcess(fakeKotlin);

        List<VirtualJavaStub> bridged = server.getRegistry().getKotlinJavaStubs("ws1", "app");
        assertEquals(1, bridged.size());
        assertEquals("demo.MathUtilsKt", bridged.get(0).fqn());

        server.shutdown().get(5, TimeUnit.SECONDS);
    }

    @Test
    @DisplayName("kb-jvm-server: kb/listJdkEntries lists JRT modules and java.base entries")
    @SuppressWarnings("unchecked")
    void listJdkEntriesReturnsModulesAndJavaBaseClasses() throws Exception {
        KbJvmLanguageServer server = new KbJvmLanguageServer(false);
        Map<String, Object> modulesRes = server.listJdkEntries(Map.of()).get(10, TimeUnit.SECONDS);
        assertNotNull(modulesRes.get("jdkVersion"));
        assertNotNull(modulesRes.get("javaHome"));
        List<String> modules = (List<String>) modulesRes.get("modules");
        assertNotNull(modules);
        assertTrue(modules.contains("java.base"), "Expected java.base in JDK modules, got: " + modules);

        Map<String, Object> baseRes = server.listJdkEntries(Map.of("module", "java.base")).get(15, TimeUnit.SECONDS);
        assertEquals("java.base", baseRes.get("module"));
        List<String> entries = (List<String>) baseRes.get("entries");
        assertNotNull(entries);
        assertTrue(entries.contains("java/lang/String.class"), "Expected java/lang/String.class in java.base entries");

        Map<String, Object> classifiedRes = server.listJdkEntries(Map.of(
                "module", "java.base",
                "classify", List.of(
                        "java/lang/String.class",
                        "java/lang/Runnable.class",
                        "java/lang/Override.class",
                        "java/time/Month.class",
                        "java/lang/Number.class",
                        "module-info.class"
                )
        )).get(15, TimeUnit.SECONDS);
        Map<String, String> kinds = (Map<String, String>) classifiedRes.get("classKinds");
        assertNotNull(kinds);
        assertEquals("class", kinds.get("java/lang/String.class"));
        assertEquals("interface", kinds.get("java/lang/Runnable.class"));
        assertEquals("annotation", kinds.get("java/lang/Override.class"));
        assertEquals("enum", kinds.get("java/time/Month.class"));
        assertEquals("abstractClass", kinds.get("java/lang/Number.class"));
        assertEquals("unknown", kinds.get("module-info.class"));

        // Propagating kb.java.javaHome via didChangeConfiguration updates listJdkEntries javaHome & jdkVersion
        Path fakeJdk = Files.createTempDirectory("kb-fake-jdk");
        try {
            Files.writeString(fakeJdk.resolve("release"), "JAVA_VERSION=\"17.0.12\"\n");
            server.getWorkspaceService().didChangeConfiguration(new org.eclipse.lsp4j.DidChangeConfigurationParams(
                    Map.of("kb", Map.of("java", Map.of("javaHome", fakeJdk.toString())))
            ));
            Map<String, Object> customRes = server.listJdkEntries(Map.of()).get(10, TimeUnit.SECONDS);
            assertEquals(fakeJdk.toAbsolutePath().normalize().toString(), customRes.get("javaHome"));
            assertEquals("17.0.12", customRes.get("jdkVersion"));
        } finally {
            Files.deleteIfExists(fakeJdk.resolve("release"));
            Files.deleteIfExists(fakeJdk);
        }
    }

    @Test
    @DisplayName("kb-jvm-server: KDocElementTypes and reflective ASTNode constructors survive R8 shrinking")
    void kdocElementTypesSurviveShrinking() throws Exception {
        Class<?> astNodeClass = Class.forName("com.intellij.lang.ASTNode");
        Class<?> kdocTypes = Class.forName("org.jetbrains.kotlin.kdoc.parser.KDocElementTypes");
        assertNotNull(kdocTypes.getField("KDOC_SECTION").get(null));
        assertNotNull(kdocTypes.getField("KDOC_TAG").get(null));
        assertNotNull(kdocTypes.getField("KDOC_NAME").get(null));
        for (String psiName : List.of(
                "org.jetbrains.kotlin.kdoc.psi.impl.KDocSection",
                "org.jetbrains.kotlin.kdoc.psi.impl.KDocTag",
                "org.jetbrains.kotlin.kdoc.psi.impl.KDocLink",
                "org.jetbrains.kotlin.kdoc.psi.impl.KDocName"
        )) {
            assertNotNull(Class.forName(psiName).getConstructor(astNodeClass), "Missing ASTNode ctor on " + psiName);
        }
    }

    private static final class DummyPlugin implements LanguagePlugin {
        private final String id;
        private final Set<String> langs;
        private final Set<String> exts;
        private final List<VirtualJavaStub> stubs;
        private final LanguageServer server;

        DummyPlugin(String id, Set<String> langs, Set<String> exts, AtomicBoolean opened, List<VirtualJavaStub> stubs) {
            this.id = id;
            this.langs = langs;
            this.exts = exts;
            this.stubs = stubs;
            TextDocumentService tds = new TextDocumentService() {
                @Override
                public void didOpen(DidOpenTextDocumentParams params) {
                    opened.set(true);
                }

                @Override
                public void didChange(DidChangeTextDocumentParams params) {
                }

                @Override
                public void didClose(org.eclipse.lsp4j.DidCloseTextDocumentParams params) {
                }

                @Override
                public void didSave(org.eclipse.lsp4j.DidSaveTextDocumentParams params) {
                }
            };
            WorkspaceService ws = new WorkspaceService() {
                @Override
                public void didChangeConfiguration(org.eclipse.lsp4j.DidChangeConfigurationParams params) {
                }

                @Override
                public void didChangeWatchedFiles(org.eclipse.lsp4j.DidChangeWatchedFilesParams params) {
                }
            };
            this.server = new LanguageServer() {
                @Override
                public CompletableFuture<InitializeResult> initialize(InitializeParams params) {
                    return CompletableFuture.completedFuture(new InitializeResult());
                }

                @Override
                public CompletableFuture<Object> shutdown() {
                    return CompletableFuture.completedFuture(null);
                }

                @Override
                public void exit() {
                }

                @Override
                public TextDocumentService getTextDocumentService() {
                    return tds;
                }

                @Override
                public WorkspaceService getWorkspaceService() {
                    return ws;
                }
            };
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public Set<String> supportedLanguageIds() {
            return langs;
        }

        @Override
        public Set<String> supportedExtensions() {
            return exts;
        }

        @Override
        public Set<String> supportedUriSchemes() {
            return Set.of();
        }

        @Override
        public void initialize(HostServices host) {
        }

        @Override
        public LanguageServer languageServer() {
            return server;
        }

        @Override
        public SemanticTokensLegend semanticTokensLegend() {
            return KbJvmLanguageServer.UNIFIED_LEGEND;
        }

        @Override
        public void onWorkspaceUpdated(WorkspaceContext context) {
        }

        @Override
        public void onWorkspaceRemoved(String workspaceId) {
        }

        @Override
        public void onSyncStatusChanged(boolean syncing) {
        }

        @Override
        public List<VirtualJavaStub> provideJavaStubs(String workspaceId, String moduleName) {
            return stubs;
        }
    }

    @Test
    void inMemoryDocumentStoreIgnoresOutOfBoundsIncrementalEditAndDoesNotResurrectClosedDoc() {
        InMemoryDocumentStore store = new InMemoryDocumentStore();
        java.net.URI uri = java.net.URI.create("file:///tmp/Demo.java");
        String original = "class Demo {\n    int x = 1;\n}\n";
        store.open(uri, "java", original);

        org.eclipse.lsp4j.TextDocumentContentChangeEvent outOfBounds = new org.eclipse.lsp4j.TextDocumentContentChangeEvent(
                new org.eclipse.lsp4j.Range(new org.eclipse.lsp4j.Position(99, 0), new org.eclipse.lsp4j.Position(99, 5)),
                "corrupt"
        );
        store.applyChanges(uri, List.of(outOfBounds));
        assertEquals(original, store.getOpenContent(uri).orElseThrow(),
                "Out-of-bounds incremental edit must not overwrite entire document");

        store.close(uri);
        store.applyChanges(uri, List.of(new org.eclipse.lsp4j.TextDocumentContentChangeEvent("resurrected")));
        assertTrue(store.getOpenContent(uri).isEmpty(),
                "didChange after didClose must not resurrect closed document");
    }

    @Test
    void listJdkEntriesRejectsPathTraversal() throws Exception {
        KbJvmLanguageServer server = new KbJvmLanguageServer(false);
        var traversalMod = server.listJdkEntries(java.util.Map.of("module", "../java.base")).get();
        assertEquals(List.of(), traversalMod.get("entries"));

        var traversalClassify = server.listJdkEntries(java.util.Map.of(
                "module", "java.base",
                "classify", List.of("../java.logging/java/util/logging/Logger.class")
        )).get();
        @SuppressWarnings("unchecked")
        var kinds = (java.util.Map<String, String>) traversalClassify.get("classKinds");
        assertEquals("unknown", kinds.get("../java.logging/java/util/logging/Logger.class"));
    }

    @Test
    void unifiedServicesHandleNullParamsAndDocumentChanges() throws Exception {
        KbJvmLanguageServer server = new KbJvmLanguageServer(false);
        var tds = server.getTextDocumentService();
        assertTrue(tds.completion(null).get().isLeft());
        assertTrue(tds.references(null).get().isEmpty());
        assertTrue(tds.implementation(null).get().isLeft());
        assertNotNull(tds.rename(null).get());
    }
}
