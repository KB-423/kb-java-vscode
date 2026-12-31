package dev.kblang.semantic;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DiagnosticTag;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Layer-1 VS Code Editor Interaction Contract Suite (Java).
 * <p>
 * Verifies real editor interaction flows (incremental typing, client-side filtering/sorting,
 * concurrent didChange + completion, paste + auto-import, dirty syntax Lombok stability,
 * unsaved navigation/signatureHelp, and Quick Fix / Rename edit application) via {@link VsCodeEditorHarness}.
 */
class VsCodeInteractionContractTest {

    private static Path resolveRuntimeLombokJar() throws Exception {
        Class<?> mainClass = Class.forName("lombok.launch.Main");
        Path jar = Path.of(mainClass.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toAbsolutePath().normalize();
        assertTrue(Files.isRegularFile(jar), "Expected runtime Lombok JAR: " + jar);
        return jar;
    }

    private record Env(
            KbJavaLanguageServer server,
            VsCodeEditorHarness editor,
            Path srcRoot
    ) implements AutoCloseable {
        List<Diagnostic> errors(URI uri) {
            return server.getCompilerEngine().diagnose(uri)
                    .getOrDefault(uri.normalize(), List.of()).stream()
                    .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                    .toList();
        }

        List<Diagnostic> allDiagnostics(URI uri) {
            return server.getCompilerEngine().diagnose(uri)
                    .getOrDefault(uri.normalize(), List.of());
        }

        @Override
        public void close() {
            server.shutdown();
        }
    }

    private static Env createEnv(Path tempDir, boolean withLombok) throws Exception {
        Path srcRoot = tempDir.resolve("src/main/java");
        Files.createDirectories(srcRoot.resolve("demo/model"));
        Files.createDirectories(srcRoot.resolve("demo/alt"));
        Files.createDirectories(srcRoot.resolve("demo/app"));

        Files.writeString(srcRoot.resolve("demo/model/IscSSOUserBean.java"), """
                package demo.model;
                public class IscSSOUserBean {
                    public String getUsername() { return "u"; }
                }
                """);
        Files.writeString(srcRoot.resolve("demo/model/ConflictItem.java"), """
                package demo.model;
                public class ConflictItem {}
                """);
        Files.writeString(srcRoot.resolve("demo/alt/ConflictItem.java"), """
                package demo.alt;
                public class ConflictItem {}
                """);
        Files.writeString(srcRoot.resolve("demo/model/AuthBuilder.java"), """
                package demo.model;
                public class AuthBuilder {
                    public String getConfigurer() { return ""; }
                    public String getDefaultUserDetailsService() { return ""; }
                    public void eraseCredentials() {}
                    public void apply(Object o) {}
                    public int calc(String label, int factor) { return factor; }
                }
                """);
        if (withLombok) {
            // Provide minimal org.slf4j stub so @Slf4j compiles cleanly without external JAR dependency
            Files.createDirectories(srcRoot.resolve("org/slf4j"));
            Files.writeString(srcRoot.resolve("org/slf4j/Logger.java"), """
                    package org.slf4j;
                    public interface Logger {
                        void info(String format, Object... args);
                    }
                    """);
            Files.writeString(srcRoot.resolve("org/slf4j/LoggerFactory.java"), """
                    package org.slf4j;
                    public final class LoggerFactory {
                        public static Logger getLogger(Class<?> clazz) { return null; }
                    }
                    """);
            Files.writeString(srcRoot.resolve("demo/model/LombokUser.java"), """
                    package demo.model;
                    import lombok.AllArgsConstructor;
                    import lombok.Builder;
                    import lombok.Data;
                    @Data
                    @Builder
                    @AllArgsConstructor
                    public class LombokUser {
                        private String name;
                        private boolean active;
                    }
                    """);
        }

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo mod = new ModuleInfo("contract-app", tempDir.toString());
        mod.setSourceRoots(List.of(srcRoot.toString()));
        if (withLombok) {
            mod.setClasspath(List.of(resolveRuntimeLombokJar().toString()));
        }
        ctx.setModules(List.of(mod));
        server.updateWorkspace(ctx);
        // Ensure workspace class index is ready synchronously before tests issue auto-import completions
        server.getGlobalClassIndex().reindexWorkspaceSync(server.getWorkspaceIndex());

        return new Env(server, new VsCodeEditorHarness(server.getTextDocumentService()), srcRoot);
    }

    @Test
    @DisplayName("Contract 1: Incremental member typing survives VS Code client filtering and applies cleanly")
    void contract1_incrementalMemberTypingSurvivesVsCodeFilteringAndAppliesCleanly(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Path appFile = env.srcRoot.resolve("demo/app/TypingDemo.java");
            URI uri = appFile.toUri();
            var marked = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.model.AuthBuilder;
                    public class TypingDemo {
                        void run(AuthBuilder authenticationManagerBuilder) {
                            authenticationManagerBuilder.$0
                        }
                    }
                    """);
            Files.writeString(appFile, marked.text());
            env.editor.open(uri, "java", marked.text());

            List<VsCodeEditorHarness.TypingStepResult> steps =
                    env.editor.typeAndComplete(uri, marked.cursor(), "getConfig", false);
            assertEquals("getConfig".length(), steps.size());

            // 1. Short prefixes `.g` and `.ge` must not pollute with unrelated Object/builder methods
            List<String> gLabels = steps.get(0).vscodeVisibleItems().stream().map(CompletionItem::getLabel).toList();
            assertTrue(gLabels.stream().anyMatch(l -> l.startsWith("getConfigurer(")),
                    "Expected getConfigurer for .g, got: " + gLabels);
            assertTrue(gLabels.stream().noneMatch(l -> l.startsWith("wait(") || l.startsWith("equals(") || l.startsWith("apply(")),
                    "Short prefix .g must not match unrelated methods, got: " + gLabels);

            // 2. Client-side filter continuity: step k's response MUST still survive VS Code local filtering
            //    when the user types step k+1's character before the next LSP response arrives.
            for (int k = 0; k < steps.size() - 1; k++) {
                String nextPrefix = steps.get(k + 1).typedSoFar();
                List<CompletionItem> survived = VsCodeEditorHarness.filterAndSortLikeVsCode(
                        steps.get(k).rawResponse().getItems(), nextPrefix
                );
                assertTrue(survived.stream().anyMatch(i -> i.getLabel().startsWith("getConfigurer(")),
                        "Step " + k + " (" + steps.get(k).typedSoFar() + ") list must survive VS Code local filter for '"
                                + nextPrefix + "', got: " + survived.stream().map(CompletionItem::getLabel).toList());
            }

            // 3. Apply chosen completion item and verify exact code edit + no duplicated prefix
            VsCodeEditorHarness.TypingStepResult last = steps.get(steps.size() - 1);
            CompletionItem chosen = last.vscodeVisibleItems().stream()
                    .filter(i -> i.getLabel().startsWith("getConfigurer("))
                    .findFirst()
                    .orElseThrow();
            String updated = env.editor.applyCompletion(uri, last.cursor(), chosen);
            assertTrue(updated.contains("authenticationManagerBuilder.getConfigurer()"),
                    "Expected clean replacement to getConfigurer(), got:\n" + updated);
            assertFalse(updated.contains("getConfiggetConfigurer"),
                    "Must not duplicate typed prefix:\n" + updated);

            // 4. Existing parens case: `authenticationManagerBuilder.get<cursor>()` must not create `()()`
            var withParens = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.model.AuthBuilder;
                    public class TypingDemo {
                        void run(AuthBuilder authenticationManagerBuilder) {
                            authenticationManagerBuilder.get$0();
                        }
                    }
                    """);
            env.editor.replaceAll(uri, withParens.text());
            CompletionList parenList = env.editor.complete(uri, withParens.cursor());
            CompletionItem parenItem = VsCodeEditorHarness.filterAndSortLikeVsCode(parenList.getItems(), "get").stream()
                    .filter(i -> i.getLabel().startsWith("getConfigurer("))
                    .findFirst()
                    .orElseThrow();
            String afterParens = env.editor.applyCompletion(uri, withParens.cursor(), parenItem);
            assertTrue(afterParens.contains("authenticationManagerBuilder.getConfigurer();"),
                    "Must preserve single parens, got:\n" + afterParens);
            assertFalse(afterParens.contains("getConfigurer()()"),
                    "Must not produce double parens:\n" + afterParens);
            assertTrue(env.errors(uri).isEmpty(), "Expected 0 errors after valid completion, got: " + env.errors(uri));
        }
    }

    @Test
    @DisplayName("Contract 2: Concurrent rapid typing never corrupts server document or drops completions")
    void contract2_concurrentTypingNeverCorruptsServerDocumentOrDropsCompletions(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Path appFile = env.srcRoot.resolve("demo/app/ConcurrentDemo.java");
            URI uri = appFile.toUri();
            var marked = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.model.AuthBuilder;
                    public class ConcurrentDemo {
                        void run(AuthBuilder authenticationManagerBuilder) {
                            authenticationManagerBuilder.$0
                        }
                    }
                    """);
            Files.writeString(appFile, marked.text());
            env.editor.open(uri, "java", marked.text());

            List<VsCodeEditorHarness.TypingStepResult> steps =
                    env.editor.typeAndComplete(uri, marked.cursor(), "getConfigurer", true);

            // Server document buffer must match client buffer verbatim (no dropped keystrokes, no leaked `.__kb()`)
            String clientText = env.editor.getText(uri);
            String serverText = env.server.getCompilerEngine().getDocumentContent(uri);
            assertEquals(clientText, serverText, "Server document diverged from client after concurrent typing");
            assertFalse(serverText.contains("__kb"), "Synthetic completion marker must never leak into openDocuments");

            // Final completion request at full prefix must still return getConfigurer
            VsCodeEditorHarness.TypingStepResult last = steps.get(steps.size() - 1);
            CompletionList finalList = env.editor.complete(uri, last.cursor());
            List<CompletionItem> visible = VsCodeEditorHarness.filterAndSortLikeVsCode(finalList.getItems(), "getConfigurer");
            assertTrue(visible.stream().anyMatch(i -> i.getLabel().startsWith("getConfigurer(")),
                    "Expected getConfigurer after rapid concurrent typing, got: " + visible.stream().map(CompletionItem::getLabel).toList());
        }
    }

    @Test
    @DisplayName("Contract 3: Fuzzy subsequence (getCfg) and 1-char typo (pringln) pass VS Code filter and replace cleanly")
    void contract3_fuzzySubsequenceAndTypoToleranceApplyCleanly(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Path appFile = env.srcRoot.resolve("demo/app/FuzzyDemo.java");
            URI uri = appFile.toUri();

            // 1. Subsequence: `getCfg` -> `getConfigurer()`
            var subseqDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.model.AuthBuilder;
                    public class FuzzyDemo {
                        void run(AuthBuilder b) {
                            b.getCfg$0;
                        }
                    }
                    """);
            Files.writeString(appFile, subseqDoc.text());
            env.editor.open(uri, "java", subseqDoc.text());
            List<CompletionItem> subseqVisible = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, subseqDoc.cursor()).getItems(), "getCfg"
            );
            CompletionItem cfg = subseqVisible.stream()
                    .filter(i -> i.getLabel().startsWith("getConfigurer("))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected getConfigurer for getCfg"));
            assertEquals("getConfigurer", cfg.getFilterText());
            String afterSubseq = env.editor.applyCompletion(uri, subseqDoc.cursor(), cfg);
            assertTrue(afterSubseq.contains("b.getConfigurer();"), "Unexpected result:\n" + afterSubseq);
            assertTrue(env.errors(uri).isEmpty(), "Expected 0 errors, got: " + env.errors(uri));

            // 2. 1-char typo: `System.out.pringln` -> `System.out.println(...)`
            var typoDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class FuzzyDemo {
                        void run() {
                            System.out.pringln$0
                        }
                    }
                    """);
            env.editor.replaceAll(uri, typoDoc.text());
            List<CompletionItem> typoVisible = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, typoDoc.cursor()).getItems(), "pringln"
            );
            CompletionItem println = typoVisible.stream()
                    .filter(i -> i.getLabel().startsWith("println("))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected println for pringln"));
            assertEquals("pringln", println.getFilterText());
            String afterTypo = env.editor.applyCompletion(uri, typoDoc.cursor(), println);
            assertTrue(afterTypo.contains("System.out.println("), "Unexpected typo replacement:\n" + afterTypo);
            assertFalse(afterTypo.contains("pringln"), "Old typo prefix must be fully replaced:\n" + afterTypo);
        }
    }

    @Test
    @DisplayName("Contract 4: Pasted declaration type completion auto-imports cleanly, avoids variable-name hijack, and handles conflicts")
    void contract4_pastedDeclarationAutoImportAndConflictHandling(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Path appFile = env.srcRoot.resolve("demo/app/PasteDemo.java");
            URI uri = appFile.toUri();

            // 1. Pasted line, cursor at end of unimported type `IscSSOUserBean| iscSSOUserBean = null;`
            var endDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class PasteDemo {
                        void run() {
                            IscSSOUserBean$0 iscSSOUserBean = null;
                        }
                    }
                    """);
            Files.writeString(appFile, endDoc.text());
            env.editor.open(uri, "java", endDoc.text());
            List<CompletionItem> endVisible = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, endDoc.cursor()).getItems(), "IscSSOUserBean"
            );
            assertFalse(endVisible.isEmpty(), "Expected IscSSOUserBean completion");
            assertEquals("IscSSOUserBean", endVisible.get(0).getLabel(), "Class auto-import must rank #1");
            assertEquals(CompletionItemKind.Class, endVisible.get(0).getKind());
            assertTrue(endVisible.stream().noneMatch(i -> "iscSSOUserBean".equals(i.getLabel())),
                    "Type slot must not suggest local variable name");
            String afterEndApply = env.editor.applyCompletion(uri, endDoc.cursor(), endVisible.get(0));
            assertTrue(afterEndApply.contains("import demo.model.IscSSOUserBean;"),
                    "Expected auto-import inserted:\n" + afterEndApply);
            assertTrue(afterEndApply.contains("IscSSOUserBean iscSSOUserBean = null;"),
                    "Declaration line must stay intact:\n" + afterEndApply);
            assertTrue(env.errors(uri).isEmpty(), "Expected 0 errors after auto-import, got: " + env.errors(uri));

            // 2. Cursor in the middle of type name: `IscSSO|UserBean iscSSOUserBean = null;`
            var midDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class PasteDemo {
                        void run() {
                            IscSSO$0UserBean iscSSOUserBean = null;
                        }
                    }
                    """);
            env.editor.replaceAll(uri, midDoc.text());
            List<CompletionItem> midVisible = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, midDoc.cursor()).getItems(), "IscSSO"
            );
            CompletionItem midClass = midVisible.stream()
                    .filter(i -> "IscSSOUserBean".equals(i.getLabel()) && i.getKind() == CompletionItemKind.Class)
                    .findFirst()
                    .orElseThrow();
            String afterMidApply = env.editor.applyCompletion(uri, midDoc.cursor(), midClass);
            assertTrue(afterMidApply.contains("IscSSOUserBean iscSSOUserBean = null;"),
                    "Mid-identifier completion must replace full word without suffix duplication:\n" + afterMidApply);
            assertFalse(afterMidApply.contains("IscSSOUserBeanUserBean"));
            assertTrue(env.errors(uri).isEmpty(), "Expected 0 errors after mid-word auto-import, got: " + env.errors(uri));

            // 3. Cursor after space with existing variable vs empty variable slot
            var existingVarDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.model.IscSSOUserBean;
                    public class PasteDemo {
                        void run() {
                            IscSSOUserBean $0iscSSOUserBean = null;
                        }
                    }
                    """);
            env.editor.replaceAll(uri, existingVarDoc.text());
            List<CompletionItem> existingVarItems = env.editor.complete(uri, existingVarDoc.cursor()).getItems();
            assertTrue(existingVarItems.stream().noneMatch(i -> "userBean".equals(i.getLabel())),
                    "Must not suggest variable names when identifier already follows cursor");

            var emptyVarSlotDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.model.IscSSOUserBean;
                    public class PasteDemo {
                        void run() {
                            IscSSOUserBean $0
                        }
                    }
                    """);
            env.editor.replaceAll(uri, emptyVarSlotDoc.text());
            List<CompletionItem> emptySlotItems = env.editor.complete(uri, emptyVarSlotDoc.cursor()).getItems();
            assertTrue(emptySlotItems.stream().anyMatch(i -> "iscSsoUserBean".equalsIgnoreCase(i.getLabel())),
                    "Empty variable slot after type must still suggest camelCase variable name, got: "
                            + emptySlotItems.stream().map(CompletionItem::getLabel).limit(10).toList());

            // 4. Simple-name import conflict: `demo.model.ConflictItem` already imported -> completing `demo.alt.ConflictItem` inserts FQN
            var conflictDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.model.ConflictItem;
                    public class PasteDemo {
                        void run() {
                            ConflictItem a = null;
                            ConflictIt$0 b = null;
                        }
                    }
                    """);
            env.editor.replaceAll(uri, conflictDoc.text());
            CompletionItem altConflict = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, conflictDoc.cursor()).getItems(), "ConflictIt"
            ).stream()
                    .filter(i -> "demo.alt.ConflictItem".equals(i.getDetail()))
                    .findFirst()
                    .orElseThrow();
            String afterConflict = env.editor.applyCompletion(uri, conflictDoc.cursor(), altConflict);
            assertTrue(afterConflict.contains("demo.alt.ConflictItem b = null;"),
                    "Conflicting class must insert FQN without colliding with existing import:\n" + afterConflict);
            assertTrue(env.errors(uri).isEmpty(), "Expected 0 errors after conflict FQN insertion, got: " + env.errors(uri));
        }
    }

    @Test
    @DisplayName("Contract 5: Dirty syntax states in Lombok classes suppress cascading ghost errors while keeping real errors")
    void contract5_lombokDirtySyntaxStatesSuppressCascadingGhostErrorsOnly(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, true)) {
            Path lombokFile = env.srcRoot.resolve("demo/app/LombokDirtyDemo.java");
            URI uri = lombokFile.toUri();

            String template = """
                    package demo.app;
                    import demo.model.LombokUser;
                    import lombok.Data;
                    import lombok.RequiredArgsConstructor;
                    import lombok.extern.slf4j.Slf4j;
                    @Slf4j
                    @Data
                    @RequiredArgsConstructor
                    public class LombokDirtyDemo {
                        private final String serviceId;
                        private String label;
                        public void run(LombokUser u) {
                            %s
                            String n = u.getName();
                            boolean a = u.isActive();
                            LombokUser built = LombokUser.builder().name("ok").active(true).build();
                            LombokUser ctor = new LombokUser("ok", true);
                            String l = this.getLabel();
                            log.info("{}:{}:{}:{}", n, a, built, l);
                        }
                    }
                    """;

            String[] dirtySnippets = {
                    "int x = ;",
                    "String missingSemicolon = \"abc\"",
                    "if (u != null",
                    "u."
            };

            String cleanSource = template.formatted("int x = 1;");
            Files.writeString(lombokFile, cleanSource);
            env.editor.open(uri, "java", cleanSource);
            assertTrue(env.errors(uri).isEmpty(), "Clean Lombok class must have 0 errors, got: " + env.errors(uri));

            for (String snippet : dirtySnippets) {
                env.editor.replaceAll(uri, template.formatted(snippet));
                List<Diagnostic> errors = env.errors(uri);
                assertFalse(errors.isEmpty(), "Dirty snippet [" + snippet + "] must still report syntax error");
                assertTrue(errors.stream().noneMatch(d -> {
                            String m = d.getMessage();
                            if (m == null) return false;
                            return m.contains("variable log") || m.contains("变量 log")
                                    || m.contains("getName") || m.contains("isActive")
                                    || m.contains("builder") || m.contains("getLabel")
                                    || m.contains("serviceId")
                                    || m.contains("LombokUser");
                        }),
                        "Dirty snippet [" + snippet + "] leaked cascading Lombok errors: " + errors);
            }

            // Recover to clean syntax -> errors immediately return to 0
            env.editor.replaceAll(uri, cleanSource);
            assertTrue(env.errors(uri).isEmpty(), "Recovered Lombok class must have 0 errors, got: " + env.errors(uri));
        }
    }

    @Test
    @DisplayName("Contract 6: Hover, Definition, and SignatureHelp stay accurate on unsaved edits with distinct ranges")
    void contract6_hoverDefinitionAndSignatureHelpStayAccurateDuringUnsavedEdits(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Path navFile = env.srcRoot.resolve("demo/app/NavDemo.java");
            URI uri = navFile.toUri();
            String initial = """
                    package demo.app;
                    import demo.model.AuthBuilder;
                    public class NavDemo {
                        String first = "a";
                        String second = "b";
                        void run(AuthBuilder b) {
                            b.calc("x", 1);
                        }
                    }
                    """;
            Files.writeString(navFile, initial);
            env.editor.open(uri, "java", initial);

            // 1. Two `String` tokens on different lines must return distinct Hover.range and originSelectionRange
            Hover h1 = env.editor.hover(uri, new Position(3, 6));
            Hover h2 = env.editor.hover(uri, new Position(4, 6));
            assertNotNull(h1);
            assertNotNull(h2);
            assertNotNull(h1.getRange());
            assertNotNull(h2.getRange());
            assertEquals(3, h1.getRange().getStart().getLine());
            assertEquals(4, h2.getRange().getStart().getLine());

            List<? extends LocationLink> def1 = env.editor.definitionLinks(uri, new Position(3, 6));
            List<? extends LocationLink> def2 = env.editor.definitionLinks(uri, new Position(4, 6));
            assertFalse(def1.isEmpty());
            assertFalse(def2.isEmpty());
            assertEquals(3, def1.get(0).getOriginSelectionRange().getStart().getLine());
            assertEquals(4, def2.get(0).getOriginSelectionRange().getStart().getLine());

            // 2. SignatureHelp on 2nd parameter inside `b.calc("x", |)`
            var sigDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.model.AuthBuilder;
                    public class NavDemo {
                        void run(AuthBuilder b) {
                            b.calc("x", $0)
                        }
                    }
                    """);
            env.editor.replaceAll(uri, sigDoc.text());
            SignatureHelp sig = env.editor.signatureHelp(uri, sigDoc.cursor());
            assertNotNull(sig);
            assertFalse(sig.getSignatures().isEmpty(), "Expected SignatureHelp for AuthBuilder.calc");
            assertEquals(1, sig.getActiveParameter(), "Cursor after comma must highlight 2nd parameter");

            // 3. Unsaved edit adds a new method -> Hover immediately reflects unsaved in-memory signature
            String unsaved = """
                    package demo.app;
                    public class NavDemo {
                        long newlyAddedUnsaved(int k) { return k; }
                        void caller() { newlyAddedUnsaved(42); }
                    }
                    """;
            env.editor.replaceAll(uri, unsaved);
            Hover unsavedHover = env.editor.hover(uri, new Position(3, 25));
            assertNotNull(unsavedHover, "Hover must resolve unsaved in-memory method");
            assertTrue(unsavedHover.getContents().toString().contains("newlyAddedUnsaved"));
        }
    }

    @Test
    @DisplayName("Contract 7: Quick Fix auto-import and Rename WorkspaceEdit apply cleanly to zero errors")
    void contract7_quickFixImportAndRenameApplyCleanlyToZeroErrors(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Path fixFile = env.srcRoot.resolve("demo/app/RefactorDemo.java");
            URI uri = fixFile.toUri();
            String missingImportSrc = """
                    package demo.app;
                    public class RefactorDemo {
                        void run() {
                            IscSSOUserBean bean = new IscSSOUserBean();
                            bean.getUsername();
                        }
                    }
                    """;
            Files.writeString(fixFile, missingImportSrc);
            env.editor.open(uri, "java", missingImportSrc);

            List<Diagnostic> diags = env.errors(uri);
            assertFalse(diags.isEmpty(), "Expected missing import diagnostic for IscSSOUserBean");

            // 1. Trigger Quick Fix and apply WorkspaceEdit
            List<Either<Command, CodeAction>> actions = env.editor.codeActions(uri, diags.get(0).getRange(), diags);
            CodeAction importFix = actions.stream()
                    .filter(Either::isRight)
                    .map(Either::getRight)
                    .filter(a -> a.getTitle() != null && a.getTitle().contains("demo.model.IscSSOUserBean"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected import quick fix for demo.model.IscSSOUserBean"));
            env.editor.applyWorkspaceEdit(importFix.getEdit());
            assertTrue(env.editor.getText(uri).contains("import demo.model.IscSSOUserBean;"));
            assertTrue(env.errors(uri).isEmpty(), "Expected 0 errors after Quick Fix import, got: " + env.errors(uri));

            // 2. PrepareRename + Rename local variable `bean` -> `ssoUser` and apply WorkspaceEdit
            String afterImportText = env.editor.getText(uri);
            int beanOffset = afterImportText.indexOf("bean = new");
            assertTrue(beanOffset > 0, "Expected 'bean' declaration after import:\n" + afterImportText);
            Position beanPos = VsCodeEditorHarness.offsetToPosition(afterImportText, beanOffset + 1);
            assertNotNull(env.editor.prepareRename(uri, beanPos), "prepareRename should accept local variable 'bean'");
            WorkspaceEdit renameEdit = env.editor.rename(uri, beanPos, "ssoUser");
            env.editor.applyWorkspaceEdit(renameEdit);
            String renamedText = env.editor.getText(uri);
            assertTrue(renamedText.contains("IscSSOUserBean ssoUser = new IscSSOUserBean();"), renamedText);
            assertTrue(renamedText.contains("ssoUser.getUsername();"), renamedText);
            assertTrue(env.errors(uri).isEmpty(), "Expected 0 errors after rename, got: " + env.errors(uri));
        }
    }

    @Test
    @DisplayName("Contract 8: Unused/redundant import diagnostics + QuickFix and IDEA default import ordering")
    void contract8_unusedImportDiagnosticsAndIdeaImportOrdering(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            // 1. Unused, duplicate, same-package redundant, and java.lang redundant imports
            Path unusedFile = env.srcRoot.resolve("demo/app/ImportContractDemo.java");
            URI unusedUri = unusedFile.toUri();
            String unusedSrc = """
                    package demo.app;

                    import demo.app.ImportContractDemo;
                    import demo.model.AuthBuilder;
                    import demo.model.AuthBuilder;
                    import demo.model.IscSSOUserBean;
                    import java.lang.String;
                    import java.util.List;

                    /**
                     * Keeps {@link List} used via Javadoc.
                     */
                    public class ImportContractDemo {
                        AuthBuilder builder;
                        String label;
                    }
                    """;
            Files.writeString(unusedFile, unusedSrc);
            env.editor.open(unusedUri, "java", unusedSrc);

            assertTrue(env.errors(unusedUri).isEmpty(), "Expected 0 errors, got: " + env.errors(unusedUri));
            List<Diagnostic> unusedDiags = env.allDiagnostics(unusedUri).stream()
                    .filter(d -> d.getSeverity() == DiagnosticSeverity.Warning
                            && d.getTags() != null
                            && d.getTags().contains(DiagnosticTag.Unnecessary))
                    .toList();

            List<String> msgs = unusedDiags.stream().map(Diagnostic::getMessage).toList();
            assertEquals(4, unusedDiags.size(), "Expected 4 unnecessary import warnings, got: " + msgs);
            assertTrue(msgs.stream().anyMatch(m -> m.contains("demo.app.ImportContractDemo")), "Missing same-pkg redundant warning: " + msgs);
            assertTrue(msgs.stream().anyMatch(m -> m.contains("Duplicate import 'demo.model.AuthBuilder'")), "Missing duplicate warning: " + msgs);
            assertTrue(msgs.stream().anyMatch(m -> m.contains("demo.model.IscSSOUserBean")), "Missing unused warning: " + msgs);
            assertTrue(msgs.stream().anyMatch(m -> m.contains("java.lang.String")), "Missing java.lang redundant warning: " + msgs);
            assertTrue(msgs.stream().noneMatch(m -> m.contains("java.util.List")), "Javadoc-referenced List must not be flagged: " + msgs);

            // Apply Quick Fix to remove unused IscSSOUserBean import
            Diagnostic unusedBeanDiag = unusedDiags.stream()
                    .filter(d -> d.getMessage().contains("IscSSOUserBean"))
                    .findFirst()
                    .orElseThrow();
            List<Either<Command, CodeAction>> actions = env.editor.codeActions(
                    unusedUri, unusedBeanDiag.getRange(), List.of(unusedBeanDiag));
            CodeAction removeFix = actions.stream()
                    .filter(Either::isRight)
                    .map(Either::getRight)
                    .filter(a -> "Remove unused import".equals(a.getTitle()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected 'Remove unused import' quick fix"));
            env.editor.applyWorkspaceEdit(removeFix.getEdit());
            assertFalse(env.editor.getText(unusedUri).contains("import demo.model.IscSSOUserBean;"),
                    "Expected unused import removed:\n" + env.editor.getText(unusedUri));

            // 2. IDEA default import layout when adding imports (other -> blank -> javax + java -> blank -> static)
            Path orderFile = env.srcRoot.resolve("demo/app/ImportOrderDemo.java");
            URI orderUri = orderFile.toUri();
            String baseOrderSrc = """
                    package demo.app;

                    import java.util.List;

                    import static java.lang.Math.max;

                    public class ImportOrderDemo {
                        List<String> list;
                        int m = max(1, 2);
                    }
                    """;
            Files.writeString(orderFile, baseOrderSrc);
            env.editor.open(orderUri, "java", baseOrderSrc);

            // Sequentially add: other package (demo.model.IscSSOUserBean), javax.*, java.* (ArrayList)
            String step1 = applySingleEdit(baseOrderSrc, JavaImportManager.createImportEdit(baseOrderSrc, "demo.model.IscSSOUserBean"));
            String step2 = applySingleEdit(step1, JavaImportManager.createImportEdit(step1, "javax.net.SocketFactory"));
            String step3 = applySingleEdit(step2, JavaImportManager.createImportEdit(step2, "java.util.ArrayList"));

            String expectedBlock = """
                    package demo.app;

                    import demo.model.IscSSOUserBean;

                    import javax.net.SocketFactory;
                    import java.util.ArrayList;
                    import java.util.List;

                    import static java.lang.Math.max;

                    public class ImportOrderDemo {""";
            assertTrue(step3.startsWith(expectedBlock),
                    "Imports must follow IDEA default grouping & lexicographical order.\nExpected prefix:\n"
                            + expectedBlock + "\nActual:\n" + step3);
        }
    }

    @Test
    @DisplayName("Contract 9: Class declaration never self-imports; unknown type yields no camelCase variable completion")
    void contract9_noSelfImportOnClassDeclarationAndNoVarSuggestionForUnknownType(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            // 1a. Class declaration header: partial class name must not emit auto-import for itself or any other class
            Path selfFile = env.srcRoot.resolve("demo/app/SelfDeclDemo.java");
            URI selfUri = selfFile.toUri();
            var partialDecl = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class SelfDecl$0 {
                    }
                    """);
            Files.writeString(selfFile, partialDecl.text());
            env.editor.open(selfUri, "java", partialDecl.text());

            CompletionList partialList = env.editor.complete(selfUri, partialDecl.cursor());
            for (CompletionItem item : partialList.getItems()) {
                assertTrue(item.getAdditionalTextEdits() == null || item.getAdditionalTextEdits().isEmpty(),
                        "Class declaration header must never emit import edits, got: " + item.getLabel()
                                + " -> " + item.getAdditionalTextEdits());
            }

            // 1b. Class declaration header with complete name matching another package's class (`ConflictItem`)
            Path conflictFile = env.srcRoot.resolve("demo/app/ConflictItem.java");
            URI conflictUri = conflictFile.toUri();
            var completeDecl = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class ConflictItem$0 {
                    }
                    """);
            Files.writeString(conflictFile, completeDecl.text());
            env.editor.open(conflictUri, "java", completeDecl.text());

            CompletionList completeDeclList = env.editor.complete(conflictUri, completeDecl.cursor());
            assertTrue(completeDeclList.getItems().isEmpty(),
                    "Completed class declaration name must not offer self/cross-package import completions, got: "
                            + completeDeclList.getItems().stream().map(CompletionItem::getLabel).toList());

            // 1c. Inside class body, referencing own class must neither duplicate nor emit self-import
            var bodySelfRef = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class SelfDeclDemo {
                        void f() {
                            SelfDecl$0
                        }
                    }
                    """);
            env.editor.replaceAll(selfUri, bodySelfRef.text());
            CompletionList bodyList = env.editor.complete(selfUri, bodySelfRef.cursor());
            List<CompletionItem> selfItems = bodyList.getItems().stream()
                    .filter(i -> "SelfDeclDemo".equals(i.getLabel()))
                    .toList();
            assertEquals(1, selfItems.size(), "Own class should appear exactly once in body completion");
            assertTrue(selfItems.get(0).getAdditionalTextEdits() == null || selfItems.get(0).getAdditionalTextEdits().isEmpty(),
                    "Own class must never emit self-import edit");

            // 2a. Unknown/non-existent type followed by space or prefix must NOT suggest camelCase variable names
            var unknownTypeBlank = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class SelfDeclDemo {
                        void f() {
                            NonExistentFooBar $0
                        }
                    }
                    """);
            env.editor.replaceAll(selfUri, unknownTypeBlank.text());
            CompletionList unknownBlankList = env.editor.complete(selfUri, unknownTypeBlank.cursor());
            assertTrue(unknownBlankList.getItems().isEmpty(),
                    "Non-existent type must yield empty completion instead of camelCase variable names, got: "
                            + unknownBlankList.getItems().stream().map(CompletionItem::getLabel).toList());

            var unknownTypePrefixed = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class SelfDeclDemo {
                        void f() {
                            NonExistentFooBar n$0
                        }
                    }
                    """);
            env.editor.replaceAll(selfUri, unknownTypePrefixed.text());
            CompletionList unknownPrefixList = env.editor.complete(selfUri, unknownTypePrefixed.cursor());
            assertTrue(unknownPrefixList.getItems().isEmpty(),
                    "Non-existent type with prefix must yield empty completion, got: "
                            + unknownPrefixList.getItems().stream().map(CompletionItem::getLabel).toList());

            // 2b. Existing type (workspace & JDK) still suggests camelCase variable names normally
            var knownType = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class SelfDeclDemo {
                        void f() {
                            IscSSOUserBean $0
                        }
                    }
                    """);
            env.editor.replaceAll(selfUri, knownType.text());
            List<String> knownLabels = env.editor.complete(selfUri, knownType.cursor()).getItems().stream()
                    .map(CompletionItem::getLabel).toList();
            assertTrue(knownLabels.contains("iscSsoUserBean"),
                    "Existing class should still suggest camelCase variable names, got: " + knownLabels);
        }
    }

    @Test
    @DisplayName("Contract 10: Deleted/renamed file clears stale diagnostics; public-class-filename mismatch suppresses cascading Lombok errors")
    void contract10_deletedRenamedFileClearsDiagnosticsAndSuppressesCascadingLombokErrors(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, true)) {
            java.util.Map<String, List<Diagnostic>> publishedByUri = new java.util.concurrent.ConcurrentHashMap<>();
            env.server.connect(new org.eclipse.lsp4j.services.LanguageClient() {
                @Override
                public void telemetryEvent(Object object) {
                }

                @Override
                public void publishDiagnostics(org.eclipse.lsp4j.PublishDiagnosticsParams diagnostics) {
                    if (diagnostics != null && diagnostics.getUri() != null) {
                        publishedByUri.put(diagnostics.getUri(), diagnostics.getDiagnostics());
                    }
                }

                @Override
                public void showMessage(org.eclipse.lsp4j.MessageParams messageParams) {
                }

                @Override
                public java.util.concurrent.CompletableFuture<org.eclipse.lsp4j.MessageActionItem> showMessageRequest(
                        org.eclipse.lsp4j.ShowMessageRequestParams requestParams) {
                    return java.util.concurrent.CompletableFuture.completedFuture(null);
                }

                @Override
                public void logMessage(org.eclipse.lsp4j.MessageParams message) {
                }
            });

            // 1. Create and open OldEntity.java (uses @Data + @Slf4j + LombokUser)
            Path oldFile = env.srcRoot.resolve("demo/app/OldEntity.java");
            URI oldUri = oldFile.toUri();
            String entitySrc = """
                    package demo.app;

                    import demo.model.LombokUser;
                    import lombok.Data;
                    import lombok.extern.slf4j.Slf4j;

                    @Data
                    @Slf4j
                    public class OldEntity {
                        private String title;

                        void check(LombokUser user) {
                            log.info(getTitle() + user.getName());
                            LombokUser built = LombokUser.builder().name("ok").active(true).build();
                            log.info(built.getName());
                        }
                    }
                    """;
            Files.writeString(oldFile, entitySrc);
            env.editor.open(oldUri, "java", entitySrc);
            assertTrue(env.errors(oldUri).isEmpty(), "Valid Lombok entity should have 0 errors, got: " + env.errors(oldUri));

            // 2. Rename OldEntity.java -> NewEntity.java on disk while class declaration is still `public class OldEntity`
            Path newFile = env.srcRoot.resolve("demo/app/NewEntity.java");
            URI newUri = newFile.toUri();
            Files.move(oldFile, newFile);

            // Simulate VS Code sending didClose(oldUri) + didChangeWatchedFiles(Deleted: oldUri, Created: newUri)
            env.server.getTextDocumentService().didClose(
                    new org.eclipse.lsp4j.DidCloseTextDocumentParams(new org.eclipse.lsp4j.TextDocumentIdentifier(oldUri.toString())));
            env.server.getWorkspaceService().didChangeWatchedFiles(new org.eclipse.lsp4j.DidChangeWatchedFilesParams(List.of(
                    new org.eclipse.lsp4j.FileEvent(oldUri.toString(), org.eclipse.lsp4j.FileChangeType.Deleted),
                    new org.eclipse.lsp4j.FileEvent(newUri.toString(), org.eclipse.lsp4j.FileChangeType.Created)
            )));

            // 2a. Deleted old file must have its diagnostics explicitly cleared to empty list
            assertTrue(publishedByUri.containsKey(oldUri.toString()),
                    "Expected publishDiagnostics([]) for deleted/closed old file URI");
            assertTrue(publishedByUri.get(oldUri.toString()).isEmpty(),
                    "Deleted file must have empty diagnostics in Problems panel, got: " + publishedByUri.get(oldUri.toString()));
            assertTrue(env.errors(oldUri).isEmpty(),
                    "Direct diagnose() on deleted file must return empty errors, got: " + env.errors(oldUri));

            // 2b. Renamed NewEntity.java still declaring `public class OldEntity`:
            //     must report ONLY the public-class-filename mismatch error and NO cascading Lombok errors
            env.editor.open(newUri, "java", entitySrc);
            List<Diagnostic> renamedErrors = env.errors(newUri);
            assertEquals(1, renamedErrors.size(),
                    "Expected ONLY the public-class-filename mismatch error without cascading Lombok errors, got: " + renamedErrors);
            String msg = renamedErrors.get(0).getMessage();
            assertTrue(msg.contains("OldEntity") && (msg.contains("OldEntity.java") || msg.contains("公共")),
                    "Expected public-class-filename mismatch message, got: " + msg);

            // 3. Fix class declaration to `public class NewEntity` -> 0 errors immediately
            env.editor.replaceAll(newUri, entitySrc.replace("public class OldEntity", "public class NewEntity"));
            assertTrue(env.errors(newUri).isEmpty(),
                    "Expected 0 errors once class name matches renamed file, got: " + env.errors(newUri));
        }
    }

    @Test
    @DisplayName("Contract 11: Package completion, filename-based public class completion, and top-level class rename file sync")
    void contract11_packageCompletionFileClassCompletionAndClassRenameFileSync(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Path targetFile = env.srcRoot.resolve("demo/app/OrderService.java");
            URI uri = targetFile.toUri();

            // 1a. Package completion right after `package |`
            var pkgBlank = VsCodeEditorHarness.MarkedDocument.parse("package $0\n");
            Files.writeString(targetFile, pkgBlank.text());
            env.editor.open(uri, "java", pkgBlank.text());
            CompletionList pkgBlankList = env.editor.complete(uri, pkgBlank.cursor());
            CompletionItem pkgItem = pkgBlankList.getItems().stream()
                    .filter(i -> "demo.app".equals(i.getLabel()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected inferred package 'demo.app', got: "
                            + pkgBlankList.getItems().stream().map(CompletionItem::getLabel).toList()));
            String afterPkg = env.editor.applyCompletion(uri, pkgBlank.cursor(), pkgItem);
            assertEquals("package demo.app;\n", afterPkg);

            // 1b. Package completion after dot `package demo.|` survives VS Code local filtering
            var pkgDot = VsCodeEditorHarness.MarkedDocument.parse("package demo.$0\n");
            env.editor.replaceAll(uri, pkgDot.text());
            CompletionList pkgDotList = env.editor.complete(uri, pkgDot.cursor());
            List<CompletionItem> visibleAfterDot = VsCodeEditorHarness.filterAndSortLikeVsCode(pkgDotList.getItems(), "");
            assertTrue(visibleAfterDot.stream().anyMatch(i -> "demo.app".equals(i.getLabel())),
                    "Expected 'demo.app' after `package demo.`, got: " + visibleAfterDot.stream().map(CompletionItem::getLabel).toList());
            String afterDotPkg = env.editor.applyCompletion(uri, pkgDot.cursor(), visibleAfterDot.get(0));
            assertEquals("package demo.app;\n", afterDotPkg);

            // 1c. Top-of-file `pac|` offers full `package demo.app;` shortcut
            var pkgShortcut = VsCodeEditorHarness.MarkedDocument.parse("pac$0\n");
            env.editor.replaceAll(uri, pkgShortcut.text());
            CompletionList shortcutList = env.editor.complete(uri, pkgShortcut.cursor());
            assertTrue(shortcutList.getItems().stream().anyMatch(i -> "package demo.app;".equals(i.getLabel())),
                    "Expected top-of-file 'package demo.app;' shortcut, got: "
                            + shortcutList.getItems().stream().map(CompletionItem::getLabel).toList());

            // 2a. Hand-written `public class |` auto-completes filename `OrderService` (and `{ ... }` snippet) with zero imports
            var classBlank = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class $0
                    """);
            env.editor.replaceAll(uri, classBlank.text());
            CompletionList classBlankList = env.editor.complete(uri, classBlank.cursor());
            assertTrue(classBlankList.getItems().stream().anyMatch(i -> "OrderService".equals(i.getLabel())),
                    "Expected filename-based class completion 'OrderService', got: "
                            + classBlankList.getItems().stream().map(CompletionItem::getLabel).toList());
            assertTrue(classBlankList.getItems().stream().anyMatch(i -> "OrderService { ... }".equals(i.getLabel())),
                    "Expected snippet 'OrderService { ... }'");
            for (CompletionItem ci : classBlankList.getItems()) {
                assertTrue(ci.getAdditionalTextEdits() == null || ci.getAdditionalTextEdits().isEmpty(),
                        "Class declaration completion must not add import edits");
            }

            // 2b. Hand-written `public c|` offers `class OrderService` snippet
            var pubCls = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public c$0
                    """);
            env.editor.replaceAll(uri, pubCls.text());
            CompletionList pubClsList = env.editor.complete(uri, pubCls.cursor());
            assertTrue(pubClsList.getItems().stream().anyMatch(i -> "class OrderService".equals(i.getLabel())),
                    "Expected 'class OrderService' shortcut on `public c|`, got: "
                            + pubClsList.getItems().stream().map(CompletionItem::getLabel).toList());

            // 3a. LSP rename on top-level `public class OrderService` -> `OrderManager` emits RenameFile in documentChanges
            String fullClassSrc = """
                    package demo.app;
                    public class OrderService {
                        public OrderService() {}
                    }
                    """;
            Files.writeString(targetFile, fullClassSrc);
            env.editor.replaceAll(uri, fullClassSrc);
            Position classNamePos = VsCodeEditorHarness.offsetToPosition(fullClassSrc, fullClassSrc.indexOf("OrderService") + 2);
            WorkspaceEdit renameEdit = env.editor.rename(uri, classNamePos, "OrderManager");
            assertNotNull(renameEdit.getDocumentChanges(), "Expected documentChanges with RenameFile for top-level class rename");
            boolean hasTextEdit = renameEdit.getDocumentChanges().stream().anyMatch(Either::isLeft);
            org.eclipse.lsp4j.RenameFile renameFileOp = renameEdit.getDocumentChanges().stream()
                    .filter(Either::isRight)
                    .map(Either::getRight)
                    .filter(op -> op instanceof org.eclipse.lsp4j.RenameFile)
                    .map(op -> (org.eclipse.lsp4j.RenameFile) op)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected RenameFile operation in WorkspaceEdit.documentChanges"));
            assertTrue(hasTextEdit, "Expected TextDocumentEdit alongside RenameFile");
            assertEquals(targetFile.toAbsolutePath().normalize().toUri().toString(), renameFileOp.getOldUri());
            assertEquals(targetFile.resolveSibling("OrderManager.java").toAbsolutePath().normalize().toUri().toString(),
                    renameFileOp.getNewUri());

            // 3b. Manual edit to `public class OrderManager` inside `OrderService.java` -> QuickFix offers `Rename file to 'OrderManager.java'`
            String mismatchedSrc = fullClassSrc.replace("OrderService", "OrderManager");
            env.editor.replaceAll(uri, mismatchedSrc);
            List<Diagnostic> mismatchErrors = env.errors(uri);
            assertEquals(1, mismatchErrors.size(), "Expected public-class-filename mismatch error, got: " + mismatchErrors);
            List<Either<Command, CodeAction>> fixes = env.editor.codeActions(uri, mismatchErrors.get(0).getRange(), mismatchErrors);
            CodeAction renameFileFix = fixes.stream()
                    .filter(Either::isRight)
                    .map(Either::getRight)
                    .filter(a -> "Rename file to 'OrderManager.java'".equals(a.getTitle()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected 'Rename file to OrderManager.java' quick fix, got: "
                            + fixes.stream().filter(Either::isRight).map(e -> e.getRight().getTitle()).toList()));
            assertNotNull(renameFileFix.getEdit().getDocumentChanges());
            assertTrue(renameFileFix.getEdit().getDocumentChanges().stream()
                    .anyMatch(e -> e.isRight() && e.getRight() instanceof org.eclipse.lsp4j.RenameFile rf
                            && rf.getNewUri().endsWith("/OrderManager.java")));
        }
    }

    @Test
    @DisplayName("Contract 12: Newly created empty sibling file populated later never sticks in javac file-manager contentCache")
    void contract12_newlyCreatedEmptyFilePopulatedLaterResolvesWithoutStaleContentCache(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            // 1. Create a new empty file IscLoginUser.java (0 bytes) and a second new file LoginController.java importing it
            Path modelFile = env.srcRoot.resolve("demo/model/IscLoginUser.java");
            Path callerFile = env.srcRoot.resolve("demo/app/LoginController.java");
            Files.writeString(modelFile, "");
            String callerSrc = """
                    package demo.app;

                    import demo.model.IscLoginUser;

                    public class LoginController {
                        IscLoginUser current;
                        String check() {
                            return current.getAccount();
                        }
                    }
                    """;
            Files.writeString(callerFile, callerSrc);
            URI modelUri = modelFile.toUri();
            URI callerUri = callerFile.toUri();

            // 2. Open and diagnose LoginController.java while IscLoginUser.java is still empty on disk.
            //    This warms workspaceFileManagers' StandardJavaFileManager with IscLoginUser.java = "".
            env.editor.open(callerUri, "java", callerSrc);
            List<Diagnostic> initialErrors = env.errors(callerUri);
            assertFalse(initialErrors.isEmpty(), "Expected error while IscLoginUser.java is empty");

            // 3. Populate IscLoginUser.java on disk (simulating user writing, saving, and closing the tab)
            String modelSrc = """
                    package demo.model;

                    public class IscLoginUser {
                        public String getAccount() {
                            return "admin";
                        }
                    }
                    """;
            Files.writeString(modelFile, modelSrc);
            env.server.getWorkspaceService().didChangeWatchedFiles(new org.eclipse.lsp4j.DidChangeWatchedFilesParams(List.of(
                    new org.eclipse.lsp4j.FileEvent(modelUri.toString(), org.eclipse.lsp4j.FileChangeType.Changed)
            )));

            // 4. Re-diagnose LoginController.java -> must read fresh disk content, NOT cached "" ("file does not contain class")
            List<Diagnostic> afterDiskWriteErrors = env.errors(callerUri);
            assertTrue(afterDiskWriteErrors.isEmpty(),
                    "Expected 0 errors after newly created sibling file is populated on disk, got: " + afterDiskWriteErrors);

            // 5. Further unsaved edit in IscLoginUser.java adding getRole() is immediately visible to LoginController.java
            env.editor.open(modelUri, "java", modelSrc.replace("return \"admin\";", "return \"admin\"; } public String getRole() { return \"r\";"));
            env.editor.replaceAll(callerUri, callerSrc.replace("current.getAccount()", "current.getRole()"));
            assertTrue(env.errors(callerUri).isEmpty(),
                    "Expected 0 errors when calling newly added unsaved method on sibling file, got: " + env.errors(callerUri));
        }
    }

    @Test
    @DisplayName("Contract 13: Moving Java file or package directory updates package declarations and all cross-file imports")
    void contract13_moveFileAndDirectoryUpdatesPackageAndReferences(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Files.createDirectories(env.srcRoot.resolve("demo/oldpkg/sub"));
            Files.createDirectories(env.srcRoot.resolve("demo/newpkg"));

            // 1. Setup: Helper stays in demo.oldpkg, Target moves demo.oldpkg -> demo.newpkg,
            //    Caller (in demo.app) imports Target (normal + static + FQN),
            //    DestSibling (in demo.newpkg) imports demo.oldpkg.Target (should be dropped once Target moves into demo.newpkg).
            Path helperFile = env.srcRoot.resolve("demo/oldpkg/OldHelper.java");
            Path targetFile = env.srcRoot.resolve("demo/oldpkg/MoveTarget.java");
            Path callerFile = env.srcRoot.resolve("demo/app/MoveCaller.java");
            Path destSiblingFile = env.srcRoot.resolve("demo/newpkg/DestSibling.java");

            String helperSrc = """
                    package demo.oldpkg;

                    public class OldHelper {
                        MoveTarget ref;
                        public static String tag() { return "h"; }
                    }
                    """;
            String targetSrc = """
                    package demo.oldpkg;

                    import demo.newpkg.DestSibling;

                    public class MoveTarget {
                        public static final String CONST = "c";
                        OldHelper helper;
                        DestSibling sibling;
                    }
                    """;
            String callerSrc = """
                    package demo.app;

                    import demo.oldpkg.MoveTarget;
                    import java.util.List;

                    import static demo.oldpkg.MoveTarget.CONST;

                    public class MoveCaller {
                        MoveTarget t;
                        List<String> list;
                        String s = CONST;
                        demo.oldpkg.MoveTarget fqnRef;
                    }
                    """;
            String destSiblingSrc = """
                    package demo.newpkg;

                    import demo.oldpkg.MoveTarget;

                    public class DestSibling {
                        MoveTarget target;
                    }
                    """;
            Files.writeString(helperFile, helperSrc);
            Files.writeString(targetFile, targetSrc);
            Files.writeString(callerFile, callerSrc);
            Files.writeString(destSiblingFile, destSiblingSrc);

            env.editor.open(helperFile.toUri(), "java", helperSrc);
            env.editor.open(targetFile.toUri(), "java", targetSrc);
            env.editor.open(callerFile.toUri(), "java", callerSrc);
            env.editor.open(destSiblingFile.toUri(), "java", destSiblingSrc);

            // 2. Single-file move: demo/oldpkg/MoveTarget.java -> demo/newpkg/MoveTarget.java
            Path movedTargetPath = env.srcRoot.resolve("demo/newpkg/MoveTarget.java");
            WorkspaceEdit moveEdit = env.server.getWorkspaceService().willRenameFiles(
                    new org.eclipse.lsp4j.RenameFilesParams(List.of(
                            new org.eclipse.lsp4j.FileRename(targetFile.toUri().toString(), movedTargetPath.toUri().toString())
                    ))
            ).get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertNotNull(moveEdit, "Expected WorkspaceEdit from willRenameFiles");
            env.editor.applyWorkspaceEdit(moveEdit);

            String updatedTarget = env.editor.getText(targetFile.toUri());
            String updatedHelper = env.editor.getText(helperFile.toUri());
            String updatedCaller = env.editor.getText(callerFile.toUri());
            String updatedDest = env.editor.getText(destSiblingFile.toUri());

            // Target: package updated to demo.newpkg, OldHelper imported, redundant DestSibling import removed
            assertTrue(updatedTarget.contains("package demo.newpkg;"), updatedTarget);
            assertTrue(updatedTarget.contains("import demo.oldpkg.OldHelper;"), updatedTarget);
            assertFalse(updatedTarget.contains("import demo.newpkg.DestSibling;"), updatedTarget);

            // OldHelper (stayed in demo.oldpkg): automatically gains import demo.newpkg.MoveTarget;
            assertTrue(updatedHelper.contains("import demo.newpkg.MoveTarget;"), updatedHelper);

            // MoveCaller: normal import, static import, and FQN all updated to demo.newpkg.MoveTarget
            assertTrue(updatedCaller.contains("import demo.newpkg.MoveTarget;"), updatedCaller);
            assertFalse(updatedCaller.contains("import demo.oldpkg.MoveTarget;"), updatedCaller);
            assertTrue(updatedCaller.contains("import static demo.newpkg.MoveTarget.CONST;"), updatedCaller);
            assertTrue(updatedCaller.contains("demo.newpkg.MoveTarget fqnRef;"), updatedCaller);

            // DestSibling (already in demo.newpkg): redundant import removed
            assertFalse(updatedDest.contains("import demo.oldpkg.MoveTarget;"), updatedDest);
            assertFalse(updatedDest.contains("import demo.newpkg.MoveTarget;"), updatedDest);

            // Persist edits and move file on disk, then verify 0 compiler errors across all files
            Files.writeString(helperFile, updatedHelper);
            Files.writeString(callerFile, updatedCaller);
            Files.writeString(destSiblingFile, updatedDest);
            Files.delete(targetFile);
            Files.writeString(movedTargetPath, updatedTarget);
            env.server.getTextDocumentService().didClose(
                    new org.eclipse.lsp4j.DidCloseTextDocumentParams(new org.eclipse.lsp4j.TextDocumentIdentifier(targetFile.toUri().toString())));
            env.editor.open(movedTargetPath.toUri(), "java", updatedTarget);

            assertTrue(env.errors(movedTargetPath.toUri()).isEmpty(), "Moved file errors: " + env.errors(movedTargetPath.toUri()));
            assertTrue(env.errors(helperFile.toUri()).isEmpty(), "OldHelper errors: " + env.errors(helperFile.toUri()));
            assertTrue(env.errors(callerFile.toUri()).isEmpty(), "MoveCaller errors: " + env.errors(callerFile.toUri()));
            assertTrue(env.errors(destSiblingFile.toUri()).isEmpty(), "DestSibling errors: " + env.errors(destSiblingFile.toUri()));

            // 3. Directory move: move entire `demo/newpkg` folder -> `demo/v2/newpkg`
            Path oldDir = env.srcRoot.resolve("demo/newpkg");
            Path newDir = env.srcRoot.resolve("demo/v2/newpkg");
            WorkspaceEdit dirMoveEdit = env.server.getWorkspaceService().willRenameFiles(
                    new org.eclipse.lsp4j.RenameFilesParams(List.of(
                            new org.eclipse.lsp4j.FileRename(oldDir.toUri().toString(), newDir.toUri().toString())
                    ))
            ).get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertNotNull(dirMoveEdit, "Expected WorkspaceEdit for folder move");
            env.editor.applyWorkspaceEdit(dirMoveEdit);

            assertTrue(env.editor.getText(movedTargetPath.toUri()).contains("package demo.v2.newpkg;"),
                    env.editor.getText(movedTargetPath.toUri()));
            assertTrue(env.editor.getText(destSiblingFile.toUri()).contains("package demo.v2.newpkg;"),
                    env.editor.getText(destSiblingFile.toUri()));
            assertTrue(env.editor.getText(callerFile.toUri()).contains("import demo.v2.newpkg.MoveTarget;"),
                    env.editor.getText(callerFile.toUri()));
            assertTrue(env.editor.getText(callerFile.toUri()).contains("import static demo.v2.newpkg.MoveTarget.CONST;"),
                    env.editor.getText(callerFile.toUri()));
            assertTrue(env.editor.getText(helperFile.toUri()).contains("import demo.v2.newpkg.MoveTarget;"),
                    env.editor.getText(helperFile.toUri()));
        }
    }

    @Test
    @DisplayName("Contract 14: Declared package mismatch or missing package reports Error diagnostic with QuickFix")
    void contract14_packageMismatchAndMissingPackageDiagnosticWithQuickFix(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Path file = env.srcRoot.resolve("demo/model/WrongPkgBean.java");
            URI uri = file.toUri();

            // 1. Declared package does not match directory path (`demo.wrong` vs `demo.model`)
            String wrongPkgSrc = """
                    package demo.wrong;

                    public class WrongPkgBean {
                    }
                    """;
            Files.writeString(file, wrongPkgSrc);
            env.editor.open(uri, "java", wrongPkgSrc);

            List<Diagnostic> wrongErrors = env.errors(uri);
            assertEquals(1, wrongErrors.size(), "Expected package mismatch Error diagnostic, got: " + wrongErrors);
            Diagnostic mismatchDiag = wrongErrors.get(0);
            assertEquals(0, mismatchDiag.getRange().getStart().getLine());
            assertTrue(mismatchDiag.getMessage().contains("demo.wrong") && mismatchDiag.getMessage().contains("demo.model"),
                    "Expected actual and expected package in message, got: " + mismatchDiag.getMessage());

            // Apply preferred QuickFix -> changes package to demo.model and clears errors
            List<Either<Command, CodeAction>> fixes = env.editor.codeActions(uri, mismatchDiag.getRange(), wrongErrors);
            CodeAction fixPkg = fixes.stream()
                    .filter(Either::isRight)
                    .map(Either::getRight)
                    .filter(a -> "Change package declaration to 'demo.model'".equals(a.getTitle()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected Change package QuickFix, got: "
                            + fixes.stream().filter(Either::isRight).map(e -> e.getRight().getTitle()).toList()));
            env.editor.applyWorkspaceEdit(fixPkg.getEdit());
            assertTrue(env.editor.getText(uri).startsWith("package demo.model;"), env.editor.getText(uri));
            assertTrue(env.errors(uri).isEmpty(), "Expected 0 errors after fixing package, got: " + env.errors(uri));

            // 2. Missing package declaration inside a non-root package directory
            String missingPkgSrc = """
                    public class WrongPkgBean {
                    }
                    """;
            env.editor.replaceAll(uri, missingPkgSrc);
            List<Diagnostic> missingErrors = env.errors(uri);
            assertEquals(1, missingErrors.size(), "Expected missing package Error diagnostic, got: " + missingErrors);
            assertTrue(missingErrors.get(0).getMessage().contains("demo.model"),
                    "Expected expected package name in message, got: " + missingErrors.get(0).getMessage());

            List<Either<Command, CodeAction>> addFixes = env.editor.codeActions(uri, missingErrors.get(0).getRange(), missingErrors);
            CodeAction addPkg = addFixes.stream()
                    .filter(Either::isRight)
                    .map(Either::getRight)
                    .filter(a -> "Add package declaration 'demo.model'".equals(a.getTitle()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected Add package QuickFix"));
            env.editor.applyWorkspaceEdit(addPkg.getEdit());
            assertTrue(env.editor.getText(uri).startsWith("package demo.model;"), env.editor.getText(uri));
            assertTrue(env.errors(uri).isEmpty(), "Expected 0 errors after adding package, got: " + env.errors(uri));
        }
    }

    @Test
    @DisplayName("Contract 15: Auto-import completion on `new Clazz()` / `new ArrayList<>()` never duplicates parentheses")
    void contract15_newExpressionAutoImportNeverDuplicatesParens(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Path file = env.srcRoot.resolve("demo/app/NewCtorDemo.java");
            URI uri = file.toUri();

            // 1. `new IscSSOUserBean|()` -> auto-imports and keeps single `()`
            var withParens = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class NewCtorDemo {
                        void f() {
                            Object a = new IscSSOUserBean$0();
                        }
                    }
                    """);
            Files.writeString(file, withParens.text());
            env.editor.open(uri, "java", withParens.text());
            CompletionList list1 = env.editor.complete(uri, withParens.cursor());
            CompletionItem beanItem = list1.getItems().stream()
                    .filter(i -> "IscSSOUserBean".equals(i.getLabel()))
                    .findFirst()
                    .orElseThrow();
            String res1 = env.editor.applyCompletion(uri, withParens.cursor(), beanItem);
            assertTrue(res1.contains("import demo.model.IscSSOUserBean;"), res1);
            assertTrue(res1.contains("new IscSSOUserBean();"), res1);
            assertFalse(res1.contains("new IscSSOUserBean()()"), "Must not produce double parens:\n" + res1);
            assertTrue(env.errors(uri).isEmpty(), "Expected 0 errors, got: " + env.errors(uri));

            // 2. `new ArrayList|<>()` -> auto-imports and keeps `<>()` without inserting `()` before `<>`
            var withDiamond = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class NewCtorDemo {
                        void f() {
                            Object b = new ArrayList$0<>();
                        }
                    }
                    """);
            env.editor.replaceAll(uri, withDiamond.text());
            CompletionList list2 = env.editor.complete(uri, withDiamond.cursor());
            CompletionItem arrayListItem = list2.getItems().stream()
                    .filter(i -> "ArrayList".equals(i.getLabel()) && "java.util.ArrayList".equals(i.getDetail()))
                    .findFirst()
                    .orElseThrow();
            String res2 = env.editor.applyCompletion(uri, withDiamond.cursor(), arrayListItem);
            assertTrue(res2.contains("import java.util.ArrayList;"), res2);
            assertTrue(res2.contains("new ArrayList<>();"), res2);
            assertFalse(res2.contains("ArrayList()<>"), "Must not insert parens before diamond:\n" + res2);
            assertTrue(env.errors(uri).isEmpty(), "Expected 0 errors, got: " + env.errors(uri));

            // 3. `new IscSSOUserBean|[2]` -> keeps array brackets without inserting `()`
            var withArray = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class NewCtorDemo {
                        void f() {
                            Object c = new IscSSOUserBean$0[2];
                        }
                    }
                    """);
            env.editor.replaceAll(uri, withArray.text());
            CompletionList list3 = env.editor.complete(uri, withArray.cursor());
            CompletionItem arrItem = list3.getItems().stream()
                    .filter(i -> "IscSSOUserBean".equals(i.getLabel()))
                    .findFirst()
                    .orElseThrow();
            String res3 = env.editor.applyCompletion(uri, withArray.cursor(), arrItem);
            assertTrue(res3.contains("new IscSSOUserBean[2];"), res3);
            assertFalse(res3.contains("IscSSOUserBean()["), res3);

            // 4. `new IscSSOUserBean|` (no trailing parens yet) -> still appends `()`
            var noParens = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class NewCtorDemo {
                        void f() {
                            Object d = new IscSSOUserBean$0;
                        }
                    }
                    """);
            env.editor.replaceAll(uri, noParens.text());
            CompletionList list4 = env.editor.complete(uri, noParens.cursor());
            CompletionItem freshItem = list4.getItems().stream()
                    .filter(i -> "IscSSOUserBean".equals(i.getLabel()))
                    .findFirst()
                    .orElseThrow();
            String res4 = env.editor.applyCompletion(uri, noParens.cursor(), freshItem);
            assertTrue(res4.contains("new IscSSOUserBean();"), res4);
            assertTrue(env.errors(uri).isEmpty(), "Expected 0 errors, got: " + env.errors(uri));
        }
    }

    @Test
    @DisplayName("Contract 16: Constructor go-to-definition jumps to exact overloaded constructor (workspace, this/super, anonymous, JDK)")
    void contract16_constructorGoToDefinitionJumpsToExactConstructor(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Path targetFile = env.srcRoot.resolve("demo/model/CtorTarget.java");
            String targetSrc = """
                    package demo.model;

                    public class CtorTarget {
                        public CtorTarget() {
                            this("default", 0);
                        }

                        public CtorTarget(String name) {
                            this(name, 1);
                        }

                        public CtorTarget(String name, int age) {
                        }
                    }
                    """;
            Files.writeString(targetFile, targetSrc);

            Path subFile = env.srcRoot.resolve("demo/app/CtorCaller.java");
            String callerSrc = """
                    package demo.app;

                    import demo.model.CtorTarget;

                    public class CtorCaller extends CtorTarget {
                        public CtorCaller() {
                            super("parent", 42);
                        }

                        void run() {
                            CtorTarget a = new CtorTarget();
                            CtorTarget b = new CtorTarget("onlyName");
                            CtorTarget c = new CtorTarget("both", 7);
                            CtorTarget d = new CtorTarget("anon") {};
                            StringBuilder sb = new StringBuilder("hello");
                        }
                    }
                    """;
            Files.writeString(subFile, callerSrc);
            URI targetUri = targetFile.toUri();
            URI callerUri = subFile.toUri();
            env.editor.open(callerUri, "java", callerSrc);

            // Expected 0-based lines in CtorTarget.java:
            // line 2: public class CtorTarget {
            // line 3: public CtorTarget() {
            // line 7: public CtorTarget(String name) {
            // line 11: public CtorTarget(String name, int age) {
            int lineNoArg = 3;
            int lineOneArg = 7;
            int lineTwoArg = 11;

            // 1. Cross-file overloaded constructors: `new CtorTarget()`, `new CtorTarget("onlyName")`, `new CtorTarget("both", 7)`
            Position p0 = VsCodeEditorHarness.offsetToPosition(callerSrc, callerSrc.indexOf("new CtorTarget()") + 6);
            List<? extends LocationLink> l0 = env.editor.definitionLinks(callerUri, p0);
            assertFalse(l0.isEmpty(), "Expected definition for new CtorTarget()");
            assertEquals(lineNoArg, l0.get(0).getTargetRange().getStart().getLine(),
                    "new CtorTarget() must jump to 0-arg constructor (line 3), not class declaration");

            Position p1 = VsCodeEditorHarness.offsetToPosition(callerSrc, callerSrc.indexOf("new CtorTarget(\"onlyName\")") + 6);
            List<? extends LocationLink> l1 = env.editor.definitionLinks(callerUri, p1);
            assertFalse(l1.isEmpty());
            assertEquals(lineOneArg, l1.get(0).getTargetRange().getStart().getLine(),
                    "new CtorTarget(String) must jump to 1-arg constructor (line 7)");

            Position p2 = VsCodeEditorHarness.offsetToPosition(callerSrc, callerSrc.indexOf("new CtorTarget(\"both\", 7)") + 6);
            List<? extends LocationLink> l2 = env.editor.definitionLinks(callerUri, p2);
            assertFalse(l2.isEmpty());
            assertEquals(lineTwoArg, l2.get(0).getTargetRange().getStart().getLine(),
                    "new CtorTarget(String, int) must jump to 2-arg constructor (line 11)");

            // 2. Anonymous subclass `new CtorTarget("anon") {}` -> 1-arg superclass constructor
            Position pAnon = VsCodeEditorHarness.offsetToPosition(callerSrc, callerSrc.indexOf("new CtorTarget(\"anon\")") + 6);
            List<? extends LocationLink> lAnon = env.editor.definitionLinks(callerUri, pAnon);
            assertFalse(lAnon.isEmpty());
            assertEquals(lineOneArg, lAnon.get(0).getTargetRange().getStart().getLine(),
                    "Anonymous subclass new CtorTarget(\"anon\") {} must jump to 1-arg superclass constructor");

            // 3. `super("parent", 42)` -> 2-arg superclass constructor
            Position pSuper = VsCodeEditorHarness.offsetToPosition(callerSrc, callerSrc.indexOf("super(\"parent\"") + 2);
            List<? extends LocationLink> lSuper = env.editor.definitionLinks(callerUri, pSuper);
            assertFalse(lSuper.isEmpty(), "Expected definition for super(\"parent\", 42)");
            assertEquals(lineTwoArg, lSuper.get(0).getTargetRange().getStart().getLine(),
                    "super(\"parent\", 42) must jump to 2-arg superclass constructor");

            // 4. `this("default", 0)` inside CtorTarget.java -> 2-arg constructor
            env.editor.open(targetUri, "java", targetSrc);
            Position pThis = VsCodeEditorHarness.offsetToPosition(targetSrc, targetSrc.indexOf("this(\"default\"") + 2);
            List<? extends LocationLink> lThis = env.editor.definitionLinks(targetUri, pThis);
            assertFalse(lThis.isEmpty(), "Expected definition for this(\"default\", 0)");
            assertEquals(lineTwoArg, lThis.get(0).getTargetRange().getStart().getLine(),
                    "this(\"default\", 0) must jump to 2-arg constructor");

            // 5. External JDK class `new StringBuilder("hello")` -> jumps to constructor line (not class declaration line)
            Position pSb = VsCodeEditorHarness.offsetToPosition(callerSrc, callerSrc.indexOf("new StringBuilder(\"hello\")") + 6);
            List<? extends LocationLink> lSb = env.editor.definitionLinks(callerUri, pSb);
            assertFalse(lSb.isEmpty(), "Expected definition for new StringBuilder(\"hello\")");
            Position pSbType = VsCodeEditorHarness.offsetToPosition(callerSrc, callerSrc.indexOf("StringBuilder sb") + 3);
            List<? extends LocationLink> lSbType = env.editor.definitionLinks(callerUri, pSbType);
            assertFalse(lSbType.isEmpty());
            // When JDK src.zip is present, constructor line must be strictly after class declaration line
            if (lSbType.get(0).getTargetRange().getStart().getLine() > 0) {
                assertTrue(lSb.get(0).getTargetRange().getStart().getLine() > lSbType.get(0).getTargetRange().getStart().getLine(),
                        "new StringBuilder(String) should jump to constructor line after class declaration, ctor="
                                + lSb.get(0).getTargetRange() + ", class=" + lSbType.get(0).getTargetRange());
            }
        }
    }

    @Test
    @DisplayName("Contract 17: Typing setXxx never ranks or pollutes with getXxx via 1-char typo tolerance")
    void contract17_setPrefixNeverRanksOrPollutesWithGetMethods(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, true)) {
            Path beanFile = env.srcRoot.resolve("demo/model/AccountBean.java");
            Files.writeString(beanFile, """
                    package demo.model;
                    public class AccountBean {
                        private String username;
                        private String email;
                        public String getUsername() { return username; }
                        public void setUsername(String username) { this.username = username; }
                        public String getEmail() { return email; }
                        public void setEmail(String email) { this.email = email; }
                        public String getReadOnlyCode() { return "R"; }
                    }
                    """);

            Path appFile = env.srcRoot.resolve("demo/app/SetterCompletionDemo.java");
            URI uri = appFile.toUri();

            // 1. `bean.set|` -> must ONLY show set* methods, NEVER get* methods
            var setShort = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.model.AccountBean;
                    public class SetterCompletionDemo {
                        void f(AccountBean bean) {
                            bean.set$0
                        }
                    }
                    """);
            Files.writeString(appFile, setShort.text());
            env.editor.open(uri, "java", setShort.text());
            List<CompletionItem> setShortVisible = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, setShort.cursor()).getItems(), "set");
            List<String> setShortLabels = setShortVisible.stream().map(CompletionItem::getLabel).toList();
            assertFalse(setShortLabels.isEmpty(), "Expected setter completions for bean.set");
            assertTrue(setShortLabels.get(0).startsWith("set"),
                    "Top completion for bean.set must be a setter, got: " + setShortLabels);
            assertTrue(setShortLabels.stream().noneMatch(l -> l.startsWith("get")),
                    "bean.set must never be polluted by get* methods via typo distance, got: " + setShortLabels);

            // 2. `bean.setUser|` -> top item must be setUsername(...), and getUsername() must not appear
            var setUser = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.model.AccountBean;
                    public class SetterCompletionDemo {
                        void f(AccountBean bean) {
                            bean.setUser$0
                        }
                    }
                    """);
            env.editor.replaceAll(uri, setUser.text());
            List<CompletionItem> setUserVisible = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, setUser.cursor()).getItems(), "setUser");
            List<String> setUserLabels = setUserVisible.stream().map(CompletionItem::getLabel).toList();
            assertFalse(setUserLabels.isEmpty());
            assertTrue(setUserLabels.get(0).startsWith("setUsername("),
                    "Top completion for bean.setUser must be setUsername, got: " + setUserLabels);
            assertTrue(setUserLabels.stream().noneMatch(l -> l.startsWith("getUsername(")),
                    "bean.setUser must not include getUsername via typo distance, got: " + setUserLabels);

            // 3. `bean.setReadOnlyCode|` (only getReadOnlyCode exists, no setter) -> must NOT suggest getReadOnlyCode
            var setMissing = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.model.AccountBean;
                    public class SetterCompletionDemo {
                        void f(AccountBean bean) {
                            bean.setReadOnlyCode$0
                        }
                    }
                    """);
            env.editor.replaceAll(uri, setMissing.text());
            List<String> setMissingLabels = env.editor.complete(uri, setMissing.cursor()).getItems().stream()
                    .map(CompletionItem::getLabel).toList();
            assertTrue(setMissingLabels.stream().noneMatch(l -> l.startsWith("getReadOnlyCode(")),
                    "Non-existent setter must not suggest getter with different leading char, got: " + setMissingLabels);
        }
    }

    @Test
    @DisplayName("Contract 18: CamelCase completion (upper, mixed, and lowercase humps) across classes, annotations, members, and scope")
    void contract18_camelCaseCompletionAcrossClassesAnnotationsMembersAndScope(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Path appFile = env.srcRoot.resolve("demo/app/CamelDemo.java");
            URI uri = appFile.toUri();

            // 1. Global class CamelCase (uppercase `NPE` and lowercase `npe`, plus workspace `IscSUB` / `isub`)
            var npeDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class CamelDemo {
                        void f() {
                            NPE$0
                        }
                    }
                    """);
            Files.writeString(appFile, npeDoc.text());
            env.editor.open(uri, "java", npeDoc.text());
            List<CompletionItem> npeVisible = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, npeDoc.cursor()).getItems(), "NPE");
            assertTrue(npeVisible.stream().anyMatch(i -> "NullPointerException".equals(i.getLabel())),
                    "Expected NullPointerException for NPE, got: " + npeVisible.stream().map(CompletionItem::getLabel).toList());

            var npeLowerDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class CamelDemo {
                        void f() {
                            npe$0
                        }
                    }
                    """);
            env.editor.replaceAll(uri, npeLowerDoc.text());
            List<CompletionItem> npeLowerVisible = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, npeLowerDoc.cursor()).getItems(), "npe");
            assertTrue(npeLowerVisible.stream().anyMatch(i -> "NullPointerException".equals(i.getLabel())),
                    "Expected NullPointerException for lowercase npe, got: " + npeLowerVisible.stream().map(CompletionItem::getLabel).toList());

            var wsCamelDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class CamelDemo {
                        void f() {
                            IscSUB$0
                        }
                    }
                    """);
            env.editor.replaceAll(uri, wsCamelDoc.text());
            List<CompletionItem> wsVisible = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, wsCamelDoc.cursor()).getItems(), "IscSUB");
            CompletionItem beanItem = wsVisible.stream()
                    .filter(i -> "IscSSOUserBean".equals(i.getLabel()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected IscSSOUserBean for IscSUB, got: "
                            + wsVisible.stream().map(CompletionItem::getLabel).toList()));
            String afterWsApply = env.editor.applyCompletion(uri, wsCamelDoc.cursor(), beanItem);
            assertTrue(afterWsApply.contains("import demo.model.IscSSOUserBean;"), afterWsApply);
            assertTrue(afterWsApply.contains("IscSSOUserBean"), afterWsApply);

            // 2. Annotation CamelCase (`@SW` and `@sw` -> `@SuppressWarnings`)
            var annoDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    @SW$0
                    public class CamelDemo {}
                    """);
            env.editor.replaceAll(uri, annoDoc.text());
            List<CompletionItem> annoVisible = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, annoDoc.cursor()).getItems(), "SW");
            assertTrue(annoVisible.stream().anyMatch(i -> "SuppressWarnings".equals(i.getLabel())),
                    "Expected SuppressWarnings for @SW, got: " + annoVisible.stream().map(CompletionItem::getLabel).toList());

            // 3. Member method CamelCase (`b.gDUDS` and lowercase `b.gduds` -> `getDefaultUserDetailsService()`)
            var memberDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.model.AuthBuilder;
                    public class CamelDemo {
                        void f(AuthBuilder b) {
                            b.gduds$0
                        }
                    }
                    """);
            env.editor.replaceAll(uri, memberDoc.text());
            List<CompletionItem> memberVisible = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, memberDoc.cursor()).getItems(), "gduds");
            assertFalse(memberVisible.isEmpty(), "Expected getDefaultUserDetailsService for gduds");
            assertTrue(memberVisible.get(0).getLabel().startsWith("getDefaultUserDetailsService("),
                    "Top match for gduds must be getDefaultUserDetailsService(), got: "
                            + memberVisible.stream().map(CompletionItem::getLabel).toList());

            // 4. Local variable & scope method CamelCase (`aMB` / `amb` -> `authManagerBuilder`)
            var scopeDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class CamelDemo {
                        void f(String authManagerBuilder) {
                            amb$0
                        }
                    }
                    """);
            env.editor.replaceAll(uri, scopeDoc.text());
            List<CompletionItem> scopeVisible = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, scopeDoc.cursor()).getItems(), "amb");
            assertTrue(scopeVisible.stream().anyMatch(i -> "authManagerBuilder".equals(i.getLabel())),
                    "Expected local variable authManagerBuilder for amb, got: "
                            + scopeVisible.stream().map(CompletionItem::getLabel).toList());
        }
    }

    @Test
    @DisplayName("Contract 19: Annotation attribute completion (@Scheduled(...)) and locality ordering (own/same-file first, Object last)")
    void contract19_annotationAttributeCompletionAndLocalityOrdering(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            // 1. Define a @Scheduled-style annotation with required + optional String/long/array/Class attributes
            Files.createDirectories(env.srcRoot.resolve("demo/anno"));
            Files.writeString(env.srcRoot.resolve("demo/anno/Scheduled.java"), """
                    package demo.anno;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface Scheduled {
                        String name();
                        String cron() default "";
                        long fixedRate() default -1L;
                        long fixedDelay() default -1L;
                        String[] tags() default {};
                        Class<?> targetType() default Object.class;
                    }
                    """);
            Files.writeString(env.srcRoot.resolve("demo/model/BaseWorker.java"), """
                    package demo.model;
                    public class BaseWorker {
                        public String getParentCode() { return "p"; }
                    }
                    """);
            Files.writeString(env.srcRoot.resolve("demo/model/ChildWorker.java"), """
                    package demo.model;
                    public class ChildWorker extends BaseWorker {
                        public String getOwnVeryLongName() { return "o"; }
                    }
                    """);

            Path appFile = env.srcRoot.resolve("demo/app/AnnoAndOrderDemo.java");
            URI uri = appFile.toUri();

            // 1a. `@Scheduled(|)` triggered by '(' -> suggests all attributes with required `name` first & typed snippets
            var annoEmpty = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.anno.Scheduled;
                    public class AnnoAndOrderDemo {
                        @Scheduled($0)
                        void job() {}
                    }
                    """);
            Files.writeString(appFile, annoEmpty.text());
            env.editor.open(uri, "java", annoEmpty.text());
            List<CompletionItem> openParenItems = env.server.getCompilerEngine()
                    .complete(uri, annoEmpty.cursor(), true);
            List<String> attrLabels = openParenItems.stream().map(CompletionItem::getLabel).toList();
            assertEquals("name", attrLabels.get(0), "Required annotation attribute 'name' must rank first, got: " + attrLabels);
            assertTrue(attrLabels.containsAll(List.of("cron", "fixedRate", "fixedDelay", "tags", "targetType")),
                    "Expected all @Scheduled attributes, got: " + attrLabels);

            CompletionItem cronItem = openParenItems.stream().filter(i -> "cron".equals(i.getLabel())).findFirst().orElseThrow();
            assertEquals("cron = \"$1\"", cronItem.getInsertText());
            CompletionItem fixedRateItem = openParenItems.stream().filter(i -> "fixedRate".equals(i.getLabel())).findFirst().orElseThrow();
            assertEquals("fixedRate = $1", fixedRateItem.getInsertText());
            CompletionItem tagsItem = openParenItems.stream().filter(i -> "tags".equals(i.getLabel())).findFirst().orElseThrow();
            assertEquals("tags = {$1}", tagsItem.getInsertText());
            CompletionItem targetTypeItem = openParenItems.stream().filter(i -> "targetType".equals(i.getLabel())).findFirst().orElseThrow();
            assertEquals("targetType = $1.class", targetTypeItem.getInsertText());

            // 1b. `@Scheduled(cron = "0 0 1 * * ?", fR|)` -> excludes used `cron`, matches `fixedRate` via CamelCase
            var annoSecond = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.anno.Scheduled;
                    public class AnnoAndOrderDemo {
                        @Scheduled(cron = "0 0 1 * * ?", fR$0)
                        void job() {}
                    }
                    """);
            env.editor.replaceAll(uri, annoSecond.text());
            List<CompletionItem> secondVisible = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, annoSecond.cursor()).getItems(), "fR");
            List<String> secondLabels = secondVisible.stream().map(CompletionItem::getLabel).toList();
            assertTrue(secondLabels.contains("fixedRate"), "Expected fixedRate for fR, got: " + secondLabels);
            assertFalse(secondLabels.contains("cron"), "Already-specified 'cron' must be excluded, got: " + secondLabels);

            // 1c. Normal method call `job(|)` triggered by '(' must return empty (never block SignatureHelp)
            var normalParen = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class AnnoAndOrderDemo {
                        void job(String s) {}
                        void run() { job($0); }
                    }
                    """);
            env.editor.replaceAll(uri, normalParen.text());
            assertTrue(env.server.getCompilerEngine().complete(uri, normalParen.cursor(), true).isEmpty(),
                    "openParenTriggerOnly must return empty for normal method calls");

            // 2a. Member completion locality: own-class > inherited > java.lang.Object (even when Object method name is shorter!)
            var memberOrderDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    import demo.model.ChildWorker;
                    public class AnnoAndOrderDemo {
                        void run(ChildWorker w) {
                            w.g$0
                        }
                    }
                    """);
            env.editor.replaceAll(uri, memberOrderDoc.text());
            List<String> memberLabels = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, memberOrderDoc.cursor()).getItems(), "g")
                    .stream().map(CompletionItem::getLabel).toList();
            int ownIdx = indexOfPrefix(memberLabels, "getOwnVeryLongName(");
            int parentIdx = indexOfPrefix(memberLabels, "getParentCode(");
            int objIdx = indexOfPrefix(memberLabels, "getClass(");
            assertTrue(ownIdx >= 0 && parentIdx >= 0 && objIdx >= 0, "Expected own/parent/Object methods, got: " + memberLabels);
            assertTrue(ownIdx < parentIdx, "Own class method must rank before inherited method: " + memberLabels);
            assertTrue(parentIdx < objIdx, "Inherited method must rank before java.lang.Object.getClass(): " + memberLabels);

            // 2b. Scope completion locality: same-file class ranks before global/JDK classes (and java.lang.Object sits back)
            var scopeOrderDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class AnnoAndOrderDemo {
                        static class ObjLocalHelper {}
                        void run() {
                            Obj$0
                        }
                    }
                    """);
            env.editor.replaceAll(uri, scopeOrderDoc.text());
            List<String> scopeLabels = VsCodeEditorHarness.filterAndSortLikeVsCode(
                    env.editor.complete(uri, scopeOrderDoc.cursor()).getItems(), "Obj")
                    .stream().map(CompletionItem::getLabel).toList();
            int localClassIdx = scopeLabels.indexOf("ObjLocalHelper");
            int jdkObjectIdx = scopeLabels.indexOf("Object");
            assertTrue(localClassIdx >= 0, "Expected same-file class ObjLocalHelper, got: " + scopeLabels);
            assertEquals(0, localClassIdx, "Same-file class ObjLocalHelper must rank first, got: " + scopeLabels);
            if (jdkObjectIdx >= 0) {
                assertTrue(localClassIdx < jdkObjectIdx, "Same-file class must rank ahead of java.lang.Object: " + scopeLabels);
            }
        }
    }

    @Test
    @DisplayName("Contract 20: Class and annotation completions always populate labelDetails.description (package) and detail (full FQN)")
    void contract20_classAndAnnotationCompletionsAlwaysPopulatePackageLabelDetails(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Path appFile = env.srcRoot.resolve("demo/app/LabelDetailsDemo.java");
            URI uri = appFile.toUri();

            // 1. Global classes (both workspace `ConflictItem` in demo.model / demo.alt and JDK `ArrayList`) + same-file class
            var classDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    public class LabelDetailsDemo {
                        static class ConflictLocal {}
                        void f() {
                            Conflict$0
                        }
                    }
                    """);
            Files.writeString(appFile, classDoc.text());
            env.editor.open(uri, "java", classDoc.text());
            List<CompletionItem> items = env.editor.complete(uri, classDoc.cursor()).getItems();

            CompletionItem localCls = items.stream()
                    .filter(i -> "ConflictLocal".equals(i.getLabel()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected ConflictLocal"));
            assertNotNull(localCls.getLabelDetails(), "Same-file class must set labelDetails");
            assertEquals("demo.app", localCls.getLabelDetails().getDescription());
            assertEquals("demo.app.ConflictLocal", localCls.getDetail());

            List<CompletionItem> globalConflicts = items.stream()
                    .filter(i -> "ConflictItem".equals(i.getLabel()))
                    .toList();
            assertEquals(2, globalConflicts.size(), "Expected both demo.model.ConflictItem and demo.alt.ConflictItem");
            for (CompletionItem ci : globalConflicts) {
                assertNotNull(ci.getLabelDetails(), "Every global class must set labelDetails.description for always-visible package");
                assertNotNull(ci.getLabelDetails().getDescription());
                assertTrue(ci.getDetail().startsWith(ci.getLabelDetails().getDescription() + "."),
                        "detail should be full FQN matching labelDetails.description, detail=" + ci.getDetail()
                                + ", desc=" + ci.getLabelDetails().getDescription());
            }

            // 2. Annotation completions also set labelDetails.description = packageName and detail = @fqn
            var annoDoc = VsCodeEditorHarness.MarkedDocument.parse("""
                    package demo.app;
                    @SuppressW$0
                    public class LabelDetailsDemo {}
                    """);
            env.editor.replaceAll(uri, annoDoc.text());
            CompletionItem sw = env.editor.complete(uri, annoDoc.cursor()).getItems().stream()
                    .filter(i -> "SuppressWarnings".equals(i.getLabel()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected SuppressWarnings"));
            assertNotNull(sw.getLabelDetails(), "Annotation completion must set labelDetails");
            assertEquals("java.lang", sw.getLabelDetails().getDescription());
            assertEquals("@java.lang.SuppressWarnings", sw.getDetail());
        }
    }

    @Test
    @DisplayName("Contract Cron: Standalone Cron string literals provide InlayHint summary and Hover next execution times")
    void contractCron_standaloneCronStringLiteralsProvideInlayHintAndHover(@TempDir Path tempDir) throws Exception {
        try (Env env = createEnv(tempDir, false)) {
            Path cronFile = env.srcRoot.resolve("demo/app/CronDemo.java");
            URI uri = cronFile.toUri();
            String src = """
                    package demo.app;
                    @interface Scheduled {
                        String cron() default "";
                        String zone() default "";
                    }
                    public class CronDemo {
                        private static final String EVERY_FIVE_MIN = "0 */5 * * * ?";
                        private static final String NOT_PURE_CRON = "cron: 0 */5 * * * ?";

                        @Scheduled(cron = "0 30 8 * * 1-5", zone = "Asia/Shanghai")
                        void morningJob() {
                            String raw = "0 0 12 * * ?";
                            String ref = EVERY_FIVE_MIN;
                        }
                    }
                    """;
            Files.writeString(cronFile, src);
            env.editor.open(uri, "java", src);

            List<org.eclipse.lsp4j.InlayHint> hints = InlayHintProvider.provide(
                    env.server.getCompilerEngine(),
                    uri,
                    new Range(new Position(0, 0), new Position(20, 0))
            );
            List<String> cronLabels = hints.stream()
                    .filter(h -> h.getKind() == null)
                    .map(h -> h.getLabel().getLeft())
                    .filter(l -> l != null && !l.isBlank())
                    .toList();
            assertEquals(3, cronLabels.size(), "Expected 3 cron inlay hints, got: " + cronLabels);
            assertTrue(cronLabels.stream().noneMatch(l -> l.startsWith("↳")), "Cron inlay hint must not have ↳ prefix: " + cronLabels);
            assertTrue(cronLabels.stream().anyMatch(l -> l.contains("每 5 分钟") || l.contains("Every 5 minutes")), "Got: " + cronLabels);
            assertTrue(cronLabels.stream().anyMatch(l -> l.contains("每周一至周五 08:30:00") || l.contains("Mon-Fri at 08:30:00")), "Got: " + cronLabels);
            assertTrue(cronLabels.stream().anyMatch(l -> l.contains("每天 12:00:00") || l.contains("Daily at 12:00:00")), "Got: " + cronLabels);

            int schedLine = 9;
            int schedCol = src.split("\n", -1)[schedLine].indexOf("0 30 8") + 2;
            Hover schedHover = env.editor.hover(uri, new Position(schedLine, schedCol));
            assertNotNull(schedHover, "Expected Hover on @Scheduled cron string literal");
            String schedMd = schedHover.getContents().getRight().getValue();
            assertTrue(schedMd.contains("每周一至周五 08:30:00") || schedMd.contains("Mon-Fri at 08:30:00"), schedMd);
            assertTrue(schedMd.contains("Asia/Shanghai"), schedMd);
            assertTrue(schedMd.contains("接下来 5 次执行时间") || schedMd.contains("Next 5 executions:"), schedMd);

            int rawLine = 11;
            int rawCol = src.split("\n", -1)[rawLine].indexOf("0 0 12") + 2;
            Hover rawHover = env.editor.hover(uri, new Position(rawLine, rawCol));
            assertNotNull(rawHover, "Expected Hover on standalone plain String cron literal");
            String rawMd = rawHover.getContents().getRight().getValue();
            assertTrue(rawMd.contains("每天 12:00:00") || rawMd.contains("Daily at 12:00:00"), rawMd);

            int refLine = 12;
            int refCol = src.split("\n", -1)[refLine].indexOf("EVERY_FIVE_MIN") + 3;
            Hover refHover = env.editor.hover(uri, new Position(refLine, refCol));
            assertNotNull(refHover);
            String refMd = refHover.getContents().getRight().getValue();
            assertTrue(refMd.contains("每 5 分钟") || refMd.contains("Every 5 minutes"),
                    "Expected cron info on constant hover, got: " + refMd);

            int badLine = 7;
            int badCol = src.split("\n", -1)[badLine].indexOf("cron:") + 2;
            Hover badHover = env.editor.hover(uri, new Position(badLine, badCol));
            assertNull(badHover, "Non-pure cron string must not trigger cron hover");
        }
    }

    private static int indexOfPrefix(List<String> labels, String prefix) {
        for (int i = 0; i < labels.size(); i++) {
            if (labels.get(i).startsWith(prefix)) {
                return i;
            }
        }
        return -1;
    }

    private static String applySingleEdit(String source, org.eclipse.lsp4j.TextEdit edit) {
        assertNotNull(edit, "Expected non-null TextEdit");
        int start = positionToOffset(source, edit.getRange().getStart());
        int end = positionToOffset(source, edit.getRange().getEnd());
        return source.substring(0, start) + edit.getNewText() + source.substring(end);
    }

    private static int positionToOffset(String text, Position pos) {
        int line = 0;
        int i = 0;
        while (i < text.length() && line < pos.getLine()) {
            if (text.charAt(i) == '\n') {
                line++;
            }
            i++;
        }
        return Math.min(text.length(), i + pos.getCharacter());
    }
}
