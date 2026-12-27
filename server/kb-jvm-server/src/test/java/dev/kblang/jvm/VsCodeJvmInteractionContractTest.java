package dev.kblang.jvm;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Layer-1 VS Code Editor Interaction Contract Suite for the unified single-JVM host
 * ({@link KbJvmLanguageServer} with built-in Java + Kotlin engines).
 * <p>
 * Verifies Kotlin incremental typing & VS Code client-side filtering, qualified import & auto-import
 * completion application, bidirectional unsaved Java <-> Kotlin interop edits, and distinct
 * multi-occurrence hover/definition ranges.
 */
class VsCodeJvmInteractionContractTest {

    private static final long TIMEOUT_SEC = 20;
    private static final Pattern SNIPPET_PLACEHOLDER = Pattern.compile("\\$\\{\\d+:([^}]*)\\}|\\$\\d+");

    private record Env(
            KbJvmLanguageServer server,
            ClientHarness editor,
            Path javaRoot,
            Path kotlinRoot,
            Map<String, List<Diagnostic>> publishedDiagnostics
    ) implements AutoCloseable {
        List<Diagnostic> awaitErrors(Path file, boolean expectErrors) throws Exception {
            String uri = file.toUri().toString();
            publishedDiagnostics.remove(uri);
            server.getTextDocumentService().didSave(new DidSaveTextDocumentParams(new TextDocumentIdentifier(uri)));
            long deadline = System.currentTimeMillis() + 8_000;
            List<Diagnostic> latest = List.of();
            while (System.currentTimeMillis() < deadline) {
                List<Diagnostic> found = publishedDiagnostics.get(uri);
                if (found != null) {
                    latest = found.stream().filter(d -> d.getSeverity() == DiagnosticSeverity.Error).toList();
                    if (expectErrors ? !latest.isEmpty() : latest.isEmpty()) {
                        return latest;
                    }
                }
                Thread.sleep(60);
            }
            return latest;
        }

        @Override
        public void close() throws Exception {
            server.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
        }
    }

    private static Env createEnv(Path tempDir) throws Exception {
        Path javaRoot = tempDir.resolve("src/main/java");
        Path kotlinRoot = tempDir.resolve("src/main/kotlin");
        Files.createDirectories(javaRoot.resolve("demo/interop"));
        Files.createDirectories(kotlinRoot.resolve("demo/interop"));
        Files.createDirectories(kotlinRoot.resolve("demo/core"));

        Files.writeString(kotlinRoot.resolve("demo/core/CoreHelpers.kt"), """
                package demo.core

                fun clampRange(value: Int, minVal: Int, maxVal: Int): Int {
                    return if (value < minVal) minVal else if (value > maxVal) maxVal else value
                }

                class Greeter(private val prefix: String) {
                    fun greetUser(name: String): String = "$prefix $name"
                    fun greetAdmin(name: String): String = "$prefix [ADMIN] $name"
                }
                """);

        Map<String, List<Diagnostic>> diags = new ConcurrentHashMap<>();
        KbJvmLanguageServer server = new KbJvmLanguageServer();
        server.connect(new RecordingClient(diags));
        server.initialize(new InitializeParams()).get(TIMEOUT_SEC, TimeUnit.SECONDS);

        ModuleInfo mod = new ModuleInfo("mixed-contract", tempDir.toString());
        mod.setGroupId("demo.contract");
        mod.setSourceRoots(List.of(javaRoot.toString(), kotlinRoot.toString()));
        mod.setLanguages(List.of("java", "kotlin"));

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "gradle");
        ctx.setTargetJavaVersion("17");
        ctx.setModules(List.of(mod));
        server.updateWorkspace(ctx);

        return new Env(server, new ClientHarness(server.getTextDocumentService()), javaRoot, kotlinRoot, diags);
    }

    @Test
    @DisplayName("JVM Contract 1: Kotlin incremental member typing survives VS Code client filtering and applies cleanly")
    void jvmContract1_kotlinIncrementalMemberTypingAndApplication(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir)) {
            Path ktFile = env.kotlinRoot.resolve("demo/interop/KtTypingDemo.kt");
            URI uri = ktFile.toUri();
            MarkedDoc marked = MarkedDoc.parse("""
                    package demo.interop
                    import demo.core.Greeter

                    fun runDemo(greeter: Greeter): String {
                        return greeter.$0
                    }
                    """);
            Files.writeString(ktFile, marked.text());
            env.editor.open(uri, "kotlin", marked.text());

            Position cursor = marked.cursor();
            String toType = "greetU";
            List<List<CompletionItem>> rawLists = new ArrayList<>();
            List<String> typedSteps = new ArrayList<>();
            for (int i = 0; i < toType.length(); i++) {
                cursor = env.editor.insertAt(uri, cursor, String.valueOf(toType.charAt(i)));
                String prefix = toType.substring(0, i + 1);
                typedSteps.add(prefix);
                CompletionList list = env.editor.complete(uri, cursor);
                rawLists.add(list.getItems());
                List<CompletionItem> visible = ClientHarness.filterAndSortLikeVsCode(list.getItems(), prefix);
                assertTrue(visible.stream().anyMatch(item -> item.getLabel().startsWith("greetUser")),
                        "Step '" + prefix + "' must include greetUser after VS Code filtering, got: "
                                + visible.stream().map(CompletionItem::getLabel).toList());
            }

            // Stale-list survival: step k's list must still match step k+1 under VS Code client filter
            for (int k = 0; k < rawLists.size() - 1; k++) {
                String nextPrefix = typedSteps.get(k + 1);
                List<CompletionItem> survived = ClientHarness.filterAndSortLikeVsCode(rawLists.get(k), nextPrefix);
                assertTrue(survived.stream().anyMatch(item -> item.getLabel().startsWith("greetUser")),
                        "Kotlin step " + k + " list must survive VS Code local filter for '" + nextPrefix + "'");
            }

            // Apply completion item
            List<CompletionItem> lastVisible = ClientHarness.filterAndSortLikeVsCode(rawLists.get(rawLists.size() - 1), toType);
            CompletionItem chosen = lastVisible.stream()
                    .filter(item -> item.getLabel().startsWith("greetUser"))
                    .findFirst()
                    .orElseThrow();
            String applied = env.editor.applyCompletion(uri, cursor, chosen);
            assertTrue(applied.contains("greeter.greetUser("), "Expected greetUser( inserted, got:\n" + applied);
            assertFalse(applied.contains("greetUgreetUser"), "Must not duplicate typed prefix:\n" + applied);
            assertEquals(org.eclipse.lsp4j.InsertTextFormat.Snippet, chosen.getInsertTextFormat());
            assertEquals("greetUser($1)", chosen.getInsertText());

            // Must NOT duplicate '(' when '(' already follows cursor
            MarkedDoc existingParen = MarkedDoc.parse("""
                    package demo.interop
                    import demo.core.Greeter

                    fun runExisting(greeter: Greeter): String {
                        return greeter.greetU$0("world")
                    }
                    """);
            env.editor.replaceAll(uri, existingParen.text());
            CompletionItem noExtraParen = env.editor.complete(uri, existingParen.cursor()).getItems().stream()
                    .filter(item -> item.getLabel().equals("greetUser"))
                    .findFirst()
                    .orElseThrow();
            assertEquals("greetUser", noExtraParen.getInsertText(),
                    "Must not insert extra parens when '(' already follows cursor");

            // Must NOT insert '()' on callable references after '::'
            MarkedDoc callableRef = MarkedDoc.parse("""
                    package demo.interop

                    val ref = ::clampRan$0
                    """);
            env.editor.replaceAll(uri, callableRef.text());
            CompletionItem refItem = env.editor.complete(uri, callableRef.cursor()).getItems().stream()
                    .filter(item -> item.getLabel().equals("clampRange"))
                    .findFirst()
                    .orElseThrow();
            assertEquals("clampRange", refItem.getInsertText(),
                    "Must not insert parens after '::' callable reference");
        }
    }

    @Test
    @DisplayName("JVM Contract 1b: Gradle .gradle.kts completion adds parens, omits redundant auto-import, and emits no duplicate keyword")
    void jvmContract1b_gradleKtsCompletionParensAndNoRedundantImport(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir)) {
            Path scriptFile = tempDir.resolve("build.gradle.kts");
            String scriptText = """
                    plugins {
                        kotlin("jvm")
                    }

                    dependencies {
                        implem
                    }
                    """;
            Files.writeString(scriptFile, scriptText);

            dev.kblang.api.KotlinDslScriptInfo scriptInfo = new dev.kblang.api.KotlinDslScriptInfo(scriptFile.toString());
            scriptInfo.getImplicitImports().add("org.gradle.kotlin.dsl.*");

            WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "gradle");
            ctx.setTargetJavaVersion("17");
            ctx.getKotlinDslScripts().put(scriptFile.toString(), scriptInfo);
            env.server.updateWorkspace(ctx);

            // Place cursor right after `implem`
            URI uri = scriptFile.toUri();
            env.editor.open(uri, "kotlin", scriptText);
            Position cursor = new Position(5, "    implem".length());
            List<CompletionItem> items = env.editor.complete(uri, cursor).getItems();
            assertFalse(items.stream().anyMatch(i -> "implementation".equals(i.getLabel())
                            && i.getKind() == org.eclipse.lsp4j.CompletionItemKind.Keyword),
                    "Gradle DSL 'implementation' must not appear as a bare Keyword item");
            // When implicit imports include org.gradle.kotlin.dsl.*, no item for 'implementation' may add a redundant import
            for (CompletionItem item : items) {
                if ("implementation".equals(item.getLabel())) {
                    assertTrue(item.getAdditionalTextEdits() == null || item.getAdditionalTextEdits().isEmpty(),
                            "Must not add redundant import for org.gradle.kotlin.dsl.implementation: "
                                    + item.getAdditionalTextEdits());
                    assertTrue(item.getInsertText() != null && item.getInsertText().startsWith("implementation("),
                            "Expected call parentheses on implementation completion, got: " + item.getInsertText());
                }
            }
        }
    }

    @Test
    @DisplayName("JVM Contract 2: Kotlin qualified import completion & top-level function auto-import apply cleanly")
    void jvmContract2_kotlinQualifiedImportAndTopLevelAutoImport(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir)) {
            Path ktFile = env.kotlinRoot.resolve("demo/interop/KtImportDemo.kt");
            URI uri = ktFile.toUri();

            // 1. Qualified import `import kotlin.math.mi` -> `min`
            MarkedDoc importDoc = MarkedDoc.parse("""
                    package demo.interop
                    import kotlin.math.mi$0

                    fun f(a: Int, b: Int): Int = min(a, b)
                    """);
            Files.writeString(ktFile, importDoc.text());
            env.editor.open(uri, "kotlin", importDoc.text());
            List<CompletionItem> importVisible = ClientHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, importDoc.cursor()).getItems(), "mi"
            );
            CompletionItem minItem = importVisible.stream()
                    .filter(i -> "min".equals(i.getLabel()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected 'min' in qualified import completion, got: "
                            + importVisible.stream().map(CompletionItem::getLabel).toList()));
            String afterImport = env.editor.applyCompletion(uri, importDoc.cursor(), minItem);
            assertTrue(afterImport.contains("import kotlin.math.min"), "Expected clean import kotlin.math.min:\n" + afterImport);
            assertTrue(env.awaitErrors(ktFile, false).isEmpty(), "Expected 0 errors after kotlin.math.min import");

            // 2. Top-level function completion `clampRan` auto-imports `demo.core.clampRange`
            MarkedDoc autoImportDoc = MarkedDoc.parse("""
                    package demo.interop

                    fun g(x: Int): Int {
                        return clampRan$0
                    }
                    """);
            env.editor.replaceAll(uri, autoImportDoc.text());
            List<CompletionItem> autoVisible = ClientHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, autoImportDoc.cursor()).getItems(), "clampRan"
            );
            CompletionItem clampItem = autoVisible.stream()
                    .filter(i -> i.getLabel().startsWith("clampRange"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected clampRange auto-import completion, got: "
                            + autoVisible.stream().map(CompletionItem::getLabel).toList()));
            String afterAuto = env.editor.applyCompletion(uri, autoImportDoc.cursor(), clampItem);
            assertTrue(afterAuto.contains("import demo.core.clampRange"),
                    "Expected auto-import for demo.core.clampRange:\n" + afterAuto);
            assertTrue(afterAuto.contains("clampRange"), "Expected clampRange inserted:\n" + afterAuto);
        }
    }

    @Test
    @DisplayName("JVM Contract 3: Bidirectional unsaved Java <-> Kotlin interop edits reflect immediately in completion & navigation")
    void jvmContract3_bidirectionalUnsavedJavaKotlinInterop(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir)) {
            Path javaBridge = env.javaRoot.resolve("demo/interop/JavaBridge.java");
            Path ktBridge = env.kotlinRoot.resolve("demo/interop/KtBridge.kt");
            Path javaCaller = env.javaRoot.resolve("demo/interop/JavaCaller.java");
            Path ktCaller = env.kotlinRoot.resolve("demo/interop/KtCaller.kt");

            String initialJavaBridge = """
                    package demo.interop;
                    public class JavaBridge {
                        public static int base(int x) { return x; }
                    }
                    """;
            String initialKtBridge = """
                    package demo.interop

                    fun doubleScore(v: Int): Int = v * 2
                    """;
            Files.writeString(javaBridge, initialJavaBridge);
            Files.writeString(ktBridge, initialKtBridge);
            Files.writeString(javaCaller, "package demo.interop;\npublic class JavaCaller {}\n");
            Files.writeString(ktCaller, "package demo.interop\nfun call(): Int = 0\n");

            env.editor.open(javaBridge.toUri(), "java", initialJavaBridge);
            env.editor.open(ktBridge.toUri(), "kotlin", initialKtBridge);
            env.editor.open(javaCaller.toUri(), "java", Files.readString(javaCaller));
            env.editor.open(ktCaller.toUri(), "kotlin", Files.readString(ktCaller));

            // A. Unsaved edit in JavaBridge adds `bonusScore(int)` -> Kotlin immediately completes & compiles it
            String unsavedJavaBridge = """
                    package demo.interop;
                    public class JavaBridge {
                        public static int base(int x) { return x; }
                        public static int bonusScore(int x) { return x + 10; }
                    }
                    """;
            env.editor.replaceAll(javaBridge.toUri(), unsavedJavaBridge);

            MarkedDoc ktCallDoc = MarkedDoc.parse("""
                    package demo.interop

                    fun callBonus(): Int = JavaBridge.bonus$0
                    """);
            env.editor.replaceAll(ktCaller.toUri(), ktCallDoc.text());
            List<CompletionItem> ktItems = ClientHarness.filterAndSortLikeVsCode(
                    env.editor.complete(ktCaller.toUri(), ktCallDoc.cursor()).getItems(), "bonus"
            );
            assertTrue(ktItems.stream().anyMatch(i -> i.getLabel().startsWith("bonusScore")),
                    "Kotlin must see unsaved JavaBridge.bonusScore, got: "
                            + ktItems.stream().map(CompletionItem::getLabel).toList());

            // B. Unsaved edit in KtBridge adds `tripleScore(Int)` -> Java immediately completes & navigates to .kt
            String unsavedKtBridge = """
                    package demo.interop

                    fun doubleScore(v: Int): Int = v * 2
                    fun tripleScore(v: Int): Int = v * 3
                    """;
            env.editor.replaceAll(ktBridge.toUri(), unsavedKtBridge);

            MarkedDoc javaCallDoc = MarkedDoc.parse("""
                    package demo.interop;
                    public class JavaCaller {
                        int run() {
                            return KtBridgeKt.triple$0
                        }
                    }
                    """);
            env.editor.replaceAll(javaCaller.toUri(), javaCallDoc.text());
            List<CompletionItem> javaItems = ClientHarness.filterAndSortLikeVsCode(
                    env.editor.complete(javaCaller.toUri(), javaCallDoc.cursor()).getItems(), "triple"
            );
            assertTrue(javaItems.stream().anyMatch(i -> i.getLabel().startsWith("tripleScore(")),
                    "Java must see unsaved KtBridgeKt.tripleScore, got: "
                            + javaItems.stream().map(CompletionItem::getLabel).toList());

            // Replace with complete call and verify Go to Definition jumps back to KtBridge.kt
            String fullJavaCall = """
                    package demo.interop;
                    public class JavaCaller {
                        int run() {
                            return KtBridgeKt.tripleScore(7);
                        }
                    }
                    """;
            env.editor.replaceAll(javaCaller.toUri(), fullJavaCall);
            List<LocationLink> links = env.editor.definitionLinks(javaCaller.toUri(), new Position(3, 28));
            assertFalse(links.isEmpty(), "Expected definition link from Java to unsaved KtBridge.kt");
            assertTrue(links.get(0).getTargetUri().endsWith("KtBridge.kt"),
                    "Expected jump to KtBridge.kt, got: " + links.get(0).getTargetUri());
        }
    }

    @Test
    @DisplayName("JVM Contract 4: Kotlin multiple String occurrences return distinct Hover.range and originSelectionRange")
    void jvmContract4_kotlinMultipleStringDistinctRanges(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir)) {
            Path ktFile = env.kotlinRoot.resolve("demo/interop/MultiStringKt.kt");
            String src = """
                    package demo.interop

                    val firstLabel: String = "a"
                    val secondLabel: String = "b"
                    """;
            Files.writeString(ktFile, src);
            env.editor.open(ktFile.toUri(), "kotlin", src);

            Position pos1 = new Position(2, 18);
            Position pos2 = new Position(3, 19);
            Hover h1 = env.editor.hover(ktFile.toUri(), pos1);
            Hover h2 = env.editor.hover(ktFile.toUri(), pos2);
            assertNotNull(h1);
            assertNotNull(h2);
            assertNotNull(h1.getRange());
            assertNotNull(h2.getRange());
            assertEquals(2, h1.getRange().getStart().getLine());
            assertEquals(3, h2.getRange().getStart().getLine());

            List<LocationLink> def1 = env.editor.definitionLinks(ktFile.toUri(), pos1);
            List<LocationLink> def2 = env.editor.definitionLinks(ktFile.toUri(), pos2);
            assertFalse(def1.isEmpty());
            assertFalse(def2.isEmpty());
            assertNotNull(def1.get(0).getOriginSelectionRange());
            assertNotNull(def2.get(0).getOriginSelectionRange());
            assertEquals(2, def1.get(0).getOriginSelectionRange().getStart().getLine());
            assertEquals(3, def2.get(0).getOriginSelectionRange().getStart().getLine());
        }
    }

    @Test
    @DisplayName("JVM Contract 5: Kotlin standalone Cron string literals provide Hover next execution times and InlayHint")
    void jvmContract5_kotlinStandaloneCronHoverAndInlayHint(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir)) {
            Path ktFile = env.kotlinRoot.resolve("demo/interop/KtCronDemo.kt");
            String src = """
                    package demo.interop

                    const val SYNC_CRON = "0 0/10 * * * ?"
                    const val NOT_CRON = "prefix 0 0/10 * * * ?"
                    """;
            Files.writeString(ktFile, src);
            env.editor.open(ktFile.toUri(), "kotlin", src);

            int cronCol = src.split("\n", -1)[2].indexOf("0 0/10") + 2;
            Hover h = env.editor.hover(ktFile.toUri(), new Position(2, cronCol));
            assertNotNull(h, "Expected Cron hover on Kotlin standalone cron literal");
            String md = h.getContents().getRight().getValue();
            assertTrue(md.contains("每 10 分钟") || md.contains("Every 10 minutes"), md);
            assertTrue(md.contains("接下来 5 次执行时间") || md.contains("Next 5 executions:"), md);

            List<org.eclipse.lsp4j.InlayHint> hints = env.server.getTextDocumentService()
                    .inlayHint(new org.eclipse.lsp4j.InlayHintParams(
                            new TextDocumentIdentifier(ktFile.toUri().toString()),
                            new Range(new Position(0, 0), new Position(10, 0))
                    )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
            List<String> cronHints = hints.stream()
                    .filter(ih -> ih.getKind() == null)
                    .map(ih -> ih.getLabel().getLeft())
                    .filter(l -> l != null && !l.isBlank())
                    .toList();
            assertEquals(1, cronHints.size(), "Expected exactly 1 Kotlin cron inlay hint, got: " + cronHints);
            assertFalse(cronHints.get(0).startsWith("↳"), "Cron inlay hint must not have ↳ prefix");
            assertTrue(cronHints.get(0).contains("每 10 分钟") || cronHints.get(0).contains("Every 10 minutes"));
        }
    }

    // --- Lightweight VS Code Client Harness ---

    private record MarkedDoc(String text, Position cursor) {
        static MarkedDoc parse(String marked) {
            int idx = marked.indexOf("$0");
            assertTrue(idx >= 0, "Expected $0 cursor marker");
            String before = marked.substring(0, idx);
            String clean = before + marked.substring(idx + 2);
            return new MarkedDoc(clean, offsetToPosition(clean, idx));
        }
    }

    private static final class ClientHarness {
        private final TextDocumentService service;
        private final Map<URI, String> buffers = new HashMap<>();
        private final Map<URI, Integer> versions = new HashMap<>();

        ClientHarness(TextDocumentService service) {
            this.service = service;
        }

        void open(URI uri, String languageId, String text) {
            URI norm = uri.normalize();
            buffers.put(norm, text);
            versions.put(norm, 1);
            service.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(norm.toString(), languageId, 1, text)));
        }

        void replaceAll(URI uri, String text) {
            URI norm = uri.normalize();
            int ver = versions.getOrDefault(norm, 0) + 1;
            buffers.put(norm, text);
            versions.put(norm, ver);
            service.didChange(new DidChangeTextDocumentParams(
                    new VersionedTextDocumentIdentifier(norm.toString(), ver),
                    List.of(new TextDocumentContentChangeEvent(text))
            ));
        }

        Position insertAt(URI uri, Position pos, String text) {
            URI norm = uri.normalize();
            String current = buffers.getOrDefault(norm, "");
            int off = positionToOffset(current, pos);
            String updated = current.substring(0, off) + text + current.substring(off);
            int ver = versions.getOrDefault(norm, 0) + 1;
            buffers.put(norm, updated);
            versions.put(norm, ver);
            service.didChange(new DidChangeTextDocumentParams(
                    new VersionedTextDocumentIdentifier(norm.toString(), ver),
                    List.of(new TextDocumentContentChangeEvent(new Range(pos, pos), text))
            ));
            return offsetToPosition(updated, off + text.length());
        }

        CompletionList complete(URI uri, Position pos) throws Exception {
            Either<List<CompletionItem>, CompletionList> res = service.completion(
                    new CompletionParams(new TextDocumentIdentifier(uri.normalize().toString()), pos)
            ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
            return res.isRight() ? res.getRight() : new CompletionList(false, res.getLeft());
        }

        Hover hover(URI uri, Position pos) throws Exception {
            return service.hover(new HoverParams(new TextDocumentIdentifier(uri.normalize().toString()), pos))
                    .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        }

        List<LocationLink> definitionLinks(URI uri, Position pos) throws Exception {
            Either<List<? extends Location>, List<? extends LocationLink>> res = service.definition(
                    new DefinitionParams(new TextDocumentIdentifier(uri.normalize().toString()), pos)
            ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
            if (res == null) return List.of();
            if (res.isRight()) return new ArrayList<>(res.getRight());
            return res.getLeft().stream()
                    .map(l -> new LocationLink(l.getUri(), l.getRange(), l.getRange()))
                    .toList();
        }

        String applyCompletion(URI uri, Position cursorPos, CompletionItem item) {
            URI norm = uri.normalize();
            String current = buffers.getOrDefault(norm, "");
            List<TextEdit> edits = new ArrayList<>();
            if (item.getTextEdit() != null) {
                TextEdit primary = item.getTextEdit().isLeft()
                        ? item.getTextEdit().getLeft()
                        : new TextEdit(item.getTextEdit().getRight().getReplace(), item.getTextEdit().getRight().getNewText());
                edits.add(new TextEdit(primary.getRange(), expandSnippet(primary.getNewText(), item.getInsertTextFormat())));
            } else {
                int off = positionToOffset(current, cursorPos);
                int start = off;
                while (start > 0 && Character.isJavaIdentifierPart(current.charAt(start - 1))) {
                    start--;
                }
                String rawInsert = item.getInsertText() != null ? item.getInsertText() : item.getLabel();
                edits.add(new TextEdit(new Range(offsetToPosition(current, start), cursorPos),
                        expandSnippet(rawInsert, item.getInsertTextFormat())));
            }
            if (item.getAdditionalTextEdits() != null) {
                edits.addAll(item.getAdditionalTextEdits());
            }
            String updated = applyEditsDescending(current, edits);
            replaceAll(norm, updated);
            return updated;
        }

        static List<CompletionItem> filterAndSortLikeVsCode(List<CompletionItem> items, String typedPrefix) {
            if (items == null || items.isEmpty()) return List.of();
            String q = typedPrefix == null ? "" : typedPrefix.toLowerCase(Locale.ROOT);
            List<CompletionItem> out = new ArrayList<>();
            for (CompletionItem item : items) {
                String ft = item.getFilterText() != null ? item.getFilterText() : item.getLabel();
                if (ft == null) continue;
                if (q.isEmpty() || isSubsequence(ft.toLowerCase(Locale.ROOT), q)) {
                    out.add(item);
                }
            }
            out.sort(Comparator.comparing(i -> i.getSortText() != null ? i.getSortText() : (i.getLabel() != null ? i.getLabel() : "")));
            return out;
        }

        private static boolean isSubsequence(String cand, String query) {
            int qi = 0;
            for (int i = 0; i < cand.length() && qi < query.length(); i++) {
                if (cand.charAt(i) == query.charAt(qi)) qi++;
            }
            return qi == query.length();
        }
    }

    private static String expandSnippet(String text, InsertTextFormat format) {
        if (text == null) return "";
        if (format != InsertTextFormat.Snippet) return text;
        Matcher m = SNIPPET_PLACEHOLDER.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String def = m.group(1);
            m.appendReplacement(sb, Matcher.quoteReplacement(def != null ? def : ""));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String applyEditsDescending(String text, List<TextEdit> edits) {
        record IdxEdit(int s, int e, String r) {}
        List<IdxEdit> list = new ArrayList<>(edits.size());
        for (TextEdit edit : edits) {
            list.add(new IdxEdit(
                    positionToOffset(text, edit.getRange().getStart()),
                    positionToOffset(text, edit.getRange().getEnd()),
                    edit.getNewText() != null ? edit.getNewText() : ""
            ));
        }
        list.sort(Comparator.comparingInt(IdxEdit::s).reversed().thenComparing(Comparator.comparingInt(IdxEdit::e).reversed()));
        String cur = text;
        for (IdxEdit ie : list) {
            cur = cur.substring(0, ie.s()) + ie.r() + cur.substring(ie.e());
        }
        return cur;
    }

    private static int positionToOffset(String text, Position pos) {
        int line = 0, idx = 0, len = text.length();
        while (line < pos.getLine() && idx < len) {
            if (text.charAt(idx++) == '\n') line++;
        }
        int lineEnd = idx;
        while (lineEnd < len && text.charAt(lineEnd) != '\n' && text.charAt(lineEnd) != '\r') {
            lineEnd++;
        }
        return Math.min(lineEnd, idx + pos.getCharacter());
    }

    private static Position offsetToPosition(String text, int offset) {
        int clamped = Math.max(0, Math.min(offset, text.length()));
        int line = 0, lastNl = -1;
        for (int i = 0; i < clamped; i++) {
            if (text.charAt(i) == '\n') {
                line++;
                lastNl = i;
            }
        }
        return new Position(line, clamped - lastNl - 1);
    }

    private static final class RecordingClient implements LanguageClient {
        private final Map<String, List<Diagnostic>> diags;

        RecordingClient(Map<String, List<Diagnostic>> diags) {
            this.diags = diags;
        }

        @Override
        public void telemetryEvent(Object object) {}

        @Override
        public void publishDiagnostics(PublishDiagnosticsParams diagnostics) {
            if (diagnostics != null && diagnostics.getUri() != null) {
                diags.put(diagnostics.getUri(), List.copyOf(diagnostics.getDiagnostics()));
            }
        }

        @Override
        public void showMessage(MessageParams messageParams) {}

        @Override
        public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams requestParams) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void logMessage(MessageParams message) {}
    }
}
