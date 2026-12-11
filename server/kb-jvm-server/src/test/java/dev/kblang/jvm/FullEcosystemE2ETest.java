package dev.kblang.jvm;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.RegisterLanguagePluginParams;
import dev.kblang.api.rpc.ResolveJarEntryParams;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionContext;
import org.eclipse.lsp4j.CodeActionKind;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DocumentFormattingParams;
import org.eclipse.lsp4j.DocumentHighlight;
import org.eclipse.lsp4j.DocumentHighlightParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.FoldingRange;
import org.eclipse.lsp4j.FoldingRangeRequestParams;
import org.eclipse.lsp4j.FormattingOptions;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.ImplementationParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PrepareRenameDefaultBehavior;
import org.eclipse.lsp4j.PrepareRenameParams;
import org.eclipse.lsp4j.PrepareRenameResult;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ReferenceContext;
import org.eclipse.lsp4j.ReferenceParams;
import org.eclipse.lsp4j.SelectionRange;
import org.eclipse.lsp4j.SelectionRangeParams;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensParams;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import org.eclipse.lsp4j.services.LanguageClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full-ecosystem end-to-end test suite exercising the real {@link KbJvmLanguageServer} with
 * ClassLoader-isolated {@code kb-semantic-core} (Java) and {@code kb-kotlin-core} (Kotlin) plugins
 * against {@code test-fixtures/kb-ecosystem-fixture}.
 *
 * <p>Covers all leaf test IDs defined in {@code docs/e2e-test-matrix.md} (T1.* through T6.*).</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FullEcosystemE2ETest {

    private static final long TIMEOUT_SEC = 20;

    private Path fixtureRoot;
    private KbJvmLanguageServer server;
    private final Map<String, List<Diagnostic>> publishedDiagnostics = new ConcurrentHashMap<>();

    private Path coreUtilJava;
    private Path coreModelsKt;
    private Path javaMathHelper;
    private Path multiStringJava;
    private Path brokenJava;
    private Path kotlinMathExt;
    private Path brokenKotlin;
    private Path mixedJavaTest;
    private Path mixedKotlinTest;
    private Path buildGradleKts;

    @BeforeAll
    void setUp() throws Exception {
        String fixtureDir = System.getProperty("kb.fixture.dir");
        assertNotNull(fixtureDir, "kb.fixture.dir system property must be set");

        fixtureRoot = Path.of(fixtureDir).toAbsolutePath().normalize();
        assertTrue(Files.isDirectory(fixtureRoot), "Fixture root must exist: " + fixtureRoot);

        coreUtilJava = fixtureRoot.resolve("mod-core/src/main/java/demo/core/CoreUtil.java");
        coreModelsKt = fixtureRoot.resolve("mod-core/src/main/kotlin/demo/core/CoreModels.kt");
        javaMathHelper = fixtureRoot.resolve("mod-mixed/src/main/java/demo/mixed/JavaMathHelper.java");
        multiStringJava = fixtureRoot.resolve("mod-mixed/src/main/java/demo/mixed/MultiStringJava.java");
        brokenJava = fixtureRoot.resolve("mod-mixed/src/main/java/demo/mixed/BrokenJava.java");
        kotlinMathExt = fixtureRoot.resolve("mod-mixed/src/main/kotlin/demo/mixed/KotlinMathExt.kt");
        brokenKotlin = fixtureRoot.resolve("mod-mixed/src/main/kotlin/demo/mixed/BrokenKotlin.kt");
        mixedJavaTest = fixtureRoot.resolve("mod-mixed/src/test/java/demo/mixed/MixedJavaTest.java");
        mixedKotlinTest = fixtureRoot.resolve("mod-mixed/src/test/kotlin/demo/mixed/MixedKotlinTest.kt");
        buildGradleKts = fixtureRoot.resolve("build.gradle.kts");

        // T2.1: Unified single-JVM server with built-in Java & Kotlin language modules (no external pluginDir)
        server = new KbJvmLanguageServer();
        server.connect(new RecordingClient(publishedDiagnostics));
        server.initialize(new InitializeParams()).get(TIMEOUT_SEC, TimeUnit.SECONDS);

        // Publish multi-module WorkspaceContext matching test-fixtures/kb-ecosystem-fixture
        server.updateWorkspace(buildFixtureWorkspace(fixtureRoot));

        // Open primary fixture files
        openFile(coreUtilJava, "java");
        openFile(coreModelsKt, "kotlin");
        openFile(javaMathHelper, "java");
        openFile(multiStringJava, "java");
        openFile(brokenJava, "java");
        openFile(kotlinMathExt, "kotlin");
        openFile(brokenKotlin, "kotlin");
        openFile(mixedJavaTest, "java");
        openFile(mixedKotlinTest, "kotlin");
        openFile(buildGradleKts, "kotlin");
    }

    @AfterAll
    void tearDown() throws Exception {
        if (server != null) {
            server.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
        }
    }

    @Test
    @Order(1)
    @DisplayName("T2.1 & T2.3: Real PluginClassLoader loaded both Java & Kotlin plugins and shares open document store")
    void t2_pluginClassLoaderAndSharedDocuments() {
        assertTrue(server.getRegistry().isPluginLoaded("java"), "Java plugin must be loaded");
        assertTrue(server.getRegistry().isPluginLoaded("kotlin"), "Kotlin plugin must be loaded after opening .kt");
        assertTrue(server.getDocumentStore().getOpenContent(multiStringJava.toUri()).isPresent());
        assertTrue(server.getDocumentStore().getOpenContent(kotlinMathExt.toUri()).isPresent());
        assertNotNull(server.getRegistry().jarIndex(), "Host SharedJarIndex must be initialized");
        assertTrue(server.getRegistry().jarIndex().cacheDir().toString().endsWith("jar-index"));
        assertNotNull(server.getRegistry().decompiler(), "Host SharedDecompiler must be initialized");
        assertTrue(server.getRegistry().decompiler().cacheDir().toString().endsWith("decompile"));
    }

    @Test
    @Order(2)
    @DisplayName("T1.1, T1.4, T3.1-T3.4: Diagnostics - 0 errors on valid Java/Kotlin/mixed files; real readable errors on broken files")
    void t1_t3_diagnosticsAcrossJavaKotlinAndMixed() throws Exception {
        // Trigger diagnostics via didSave (immediate publish) and wait briefly
        saveFile(multiStringJava);
        saveFile(brokenJava);
        saveFile(kotlinMathExt);
        saveFile(brokenKotlin);
        saveFile(mixedJavaTest);
        saveFile(mixedKotlinTest);

        List<Diagnostic> validJavaDiags = awaitDiagnostics(multiStringJava, 10_000, false);
        assertTrue(errorsOf(validJavaDiags).isEmpty(),
                "T3.1/T1.4b: MultiStringJava (calling CoreUtil + uncompiled KotlinMathExtKt) must have 0 errors, got: " + validJavaDiags);

        List<Diagnostic> brokenJavaDiags = awaitDiagnostics(brokenJava, 10_000, true);
        assertFalse(errorsOf(brokenJavaDiags).isEmpty(),
                "T3.2: BrokenJava must report error diagnostics");

        List<Diagnostic> validKtDiags = awaitDiagnostics(kotlinMathExt, 10_000, false);
        assertTrue(errorsOf(validKtDiags).isEmpty(),
                "T3.3/T1.4a: KotlinMathExt (import kotlin.math.min/max + uncompiled JavaMathHelper.clamp) must have 0 errors, got: " + validKtDiags);

        List<Diagnostic> brokenKtDiags = awaitDiagnostics(brokenKotlin, 10_000, true);
        List<Diagnostic> brokenKtErrors = errorsOf(brokenKtDiags);
        assertFalse(brokenKtErrors.isEmpty(), "T3.4: BrokenKotlin must report error diagnostics");
        assertTrue(brokenKtErrors.stream().anyMatch(d -> d.getMessage() != null && d.getMessage().contains(" ")),
                "T3.4: Kotlin diagnostics must render human-readable messages, got: " + brokenKtErrors);
    }

    @Test
    @Order(3)
    @DisplayName("T4.1 & T4.2: Multiple String occurrences in Java return distinct LocationLink originSelectionRange & Hover.range")
    void t4_javaMultipleStringDistinctRanges() throws Exception {
        String src = Files.readString(multiStringJava);
        Position pos1 = findNthPos(src, "String", 1); // private String firstLabel;
        Position pos2 = findNthPos(src, "String", 2); // private String secondLabel;
        assertNotEquals(pos1.getLine(), pos2.getLine());

        List<LocationLink> links1 = definitionLinks(multiStringJava, pos1);
        List<LocationLink> links2 = definitionLinks(multiStringJava, pos2);
        assertEquals(1, links1.size(), "T4.1: Expected LocationLink for 1st String");
        assertEquals(1, links2.size(), "T4.1: Expected LocationLink for 2nd String");
        assertNotNull(links1.get(0).getOriginSelectionRange());
        assertNotNull(links2.get(0).getOriginSelectionRange());
        assertEquals(pos1.getLine(), links1.get(0).getOriginSelectionRange().getStart().getLine());
        assertEquals(pos2.getLine(), links2.get(0).getOriginSelectionRange().getStart().getLine());
        assertNotEquals(links1.get(0).getOriginSelectionRange(), links2.get(0).getOriginSelectionRange());

        Hover hover1 = hover(multiStringJava, pos1);
        Hover hover2 = hover(multiStringJava, pos2);
        assertNotNull(hover1);
        assertNotNull(hover2);
        assertNotNull(hover1.getRange(), "T4.2: Hover on 1st String must carry exact range");
        assertNotNull(hover2.getRange(), "T4.2: Hover on 2nd String must carry exact range");
        assertEquals(pos1.getLine(), hover1.getRange().getStart().getLine());
        assertEquals(pos2.getLine(), hover2.getRange().getStart().getLine());
    }

    @Test
    @Order(4)
    @DisplayName("T4.3 & T4.4: Kotlin overloaded import kotlin.math.min/max & multiple String occurrences return exact Hover/Definition ranges")
    void t4_kotlinOverloadedImportsAndMultipleStrings() throws Exception {
        String src = Files.readString(kotlinMathExt);

        // T4.3: import kotlin.math.min & import kotlin.math.max
        Position minImportPos = findPosInLine(src, "import kotlin.math.min", "min");
        Position maxImportPos = findPosInLine(src, "import kotlin.math.max", "max");

        Hover minHover = hover(kotlinMathExt, minImportPos);
        assertNotNull(minHover, "T4.3: Hover on `import kotlin.math.min` must not be null");
        assertTrue(minHover.getContents().getRight().getValue().contains("min("),
                "T4.3: Hover must show overloaded min signatures");
        assertNotNull(minHover.getRange(), "T4.3: Hover on `import kotlin.math.min` must have exact range");
        assertEquals(minImportPos.getLine(), minHover.getRange().getStart().getLine());

        List<LocationLink> maxDefs = definitionLinks(kotlinMathExt, maxImportPos);
        assertFalse(maxDefs.isEmpty(), "T4.3: Definition on `import kotlin.math.max` must resolve");
        assertEquals(maxImportPos.getLine(), maxDefs.get(0).getOriginSelectionRange().getStart().getLine());
        assertTrue(maxDefs.get(0).getTargetUri().startsWith("kb-kt-jar://"),
                "T4.3: Expected kb-kt-jar:// target for kotlin.math.max, got: " + maxDefs.get(0).getTargetUri());

        // T4.4: Multiple String occurrences in KotlinMathExt.kt
        Position ktStr1 = findNthPos(src, "String", 1);
        Position ktStr2 = findNthPos(src, "String", 2);
        assertNotEquals(ktStr1.getLine(), ktStr2.getLine());
        Hover ktH1 = hover(kotlinMathExt, ktStr1);
        Hover ktH2 = hover(kotlinMathExt, ktStr2);
        assertNotNull(ktH1.getRange());
        assertNotNull(ktH2.getRange());
        assertEquals(ktStr1.getLine(), ktH1.getRange().getStart().getLine());
        assertEquals(ktStr2.getLine(), ktH2.getRange().getStart().getLine());
    }

    @Test
    @Order(5)
    @DisplayName("T4.5-T4.8: Cross-module navigation, mixed Java<->Kotlin jump, and kb/resolveJarEntry")
    void t4_crossModuleMixedAndJarNavigation() throws Exception {
        String javaSrc = Files.readString(multiStringJava);
        String ktSrc = Files.readString(kotlinMathExt);

        // T4.7a: Java -> uncompiled Kotlin .kt jump (`KotlinMathExtKt.clampScore`)
        Position stubCallPos = findPosInLine(javaSrc, "KotlinMathExtKt.clampScore", "clampScore");
        List<LocationLink> javaToKt = definitionLinks(multiStringJava, stubCallPos);
        assertFalse(javaToKt.isEmpty(), "T4.7a: Expected Java -> Kotlin jump for clampScore");
        assertTrue(javaToKt.get(0).getTargetUri().endsWith("KotlinMathExt.kt"),
                "T4.7a: Expected KotlinMathExt.kt target, got: " + javaToKt.get(0).getTargetUri());

        // T4.5: Java -> cross-module mod-core CoreUtil.formatBadge
        Position coreCallPos = findPosInLine(javaSrc, "CoreUtil.formatBadge", "formatBadge");
        List<LocationLink> javaToCore = definitionLinks(multiStringJava, coreCallPos);
        assertFalse(javaToCore.isEmpty());
        assertTrue(javaToCore.get(0).getTargetUri().endsWith("CoreUtil.java"));

        // T4.6: Kotlin -> cross-module mod-core Greeter.greet + implementation
        Position greetPos = findPosInLine(ktSrc, "greeter.greet", ".greet");
        greetPos = new Position(greetPos.getLine(), greetPos.getCharacter() + 1);
        List<LocationLink> ktToCore = definitionLinks(kotlinMathExt, greetPos);
        assertFalse(ktToCore.isEmpty());
        assertTrue(ktToCore.get(0).getTargetUri().endsWith("CoreModels.kt"),
                "T4.6: Expected CoreModels.kt target, got: " + ktToCore.get(0).getTargetUri());

        String coreKtSrc = Files.readString(coreModelsKt);
        Position ifacePos = findPosInLine(coreKtSrc, "interface Greeter", "Greeter");
        Either<List<? extends Location>, List<? extends LocationLink>> impls = server.getTextDocumentService()
                .implementation(new ImplementationParams(
                        new TextDocumentIdentifier(coreModelsKt.toUri().toString()), ifacePos
                )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(impls.isLeft() && !impls.getLeft().isEmpty(),
                "T4.6: Expected DefaultGreeter implementation for Greeter");

        // T4.8: Resolve JDK & Kotlin JAR virtual documents via kb-jvm-server
        ResolveJarEntryResult jdkRes = server.resolveJarEntry(
                new ResolveJarEntryParams("kb-jar://jrt/java.base/java/lang/String.class")
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(jdkRes);
        assertTrue(jdkRes.getContent().contains("class String"));

        List<LocationLink> maxDefs = definitionLinks(kotlinMathExt, findPosInLine(ktSrc, "import kotlin.math.max", "max"));
        ResolveJarEntryResult ktJarRes = server.resolveJarEntry(
                new ResolveJarEntryParams(maxDefs.get(0).getTargetUri())
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(ktJarRes);
        assertFalse(ktJarRes.getContent().isBlank());
    }

    @Test
    @Order(6)
    @DisplayName("T5.1-T5.4: Kotlin qualified import completion (`kotlin.math.mi`, `java.lang.Math.ma`, `demo.core.`) & Java member completion")
    void t5_completionAcrossJavaAndKotlin() throws Exception {
        // Use scratch edits in memory (restored afterward)
        String originalKt = Files.readString(kotlinMathExt);
        try {
            // T5.1a: `import kotlin.math.mi` -> `min`
            String importMath = "package demo.mixed\n\nimport kotlin.math.mi\n";
            replaceDoc(kotlinMathExt, 2, importMath);
            List<String> mathLabels = completionLabels(kotlinMathExt, new Position(2, 21));
            assertTrue(mathLabels.contains("min"),
                    "T5.1a: Expected 'min' in `import kotlin.math.mi`, got: " + mathLabels);

            // T5.1b: `import java.lang.Math.ma` -> `max`
            String importJavaMath = "package demo.mixed\n\nimport java.lang.Math.ma\n";
            replaceDoc(kotlinMathExt, 3, importJavaMath);
            List<String> javaMathLabels = completionLabels(kotlinMathExt, new Position(2, 24));
            assertTrue(javaMathLabels.contains("max"),
                    "T5.1b: Expected 'max' in `import java.lang.Math.ma`, got: " + javaMathLabels);

            // T5.2: `import demo.core.` -> `Greeter` & `clampRange`
            String importCore = "package demo.mixed\n\nimport demo.core.\n";
            replaceDoc(kotlinMathExt, 4, importCore);
            List<String> coreLabels = completionLabels(kotlinMathExt, new Position(2, 17));
            assertTrue(coreLabels.contains("Greeter"),
                    "T5.2: Expected 'Greeter' in `import demo.core.`, got: " + coreLabels);
            assertTrue(coreLabels.contains("clampRange"),
                    "T5.2: Expected top-level 'clampRange' in `import demo.core.`, got: " + coreLabels);
        } finally {
            replaceDoc(kotlinMathExt, 5, originalKt);
        }

        // T5.4: Java dot completion on cross-module CoreUtil
        String originalJava = Files.readString(multiStringJava);
        try {
            String dotJava = originalJava.replace("CoreUtil.formatBadge(firstLabel)", "CoreUtil.for");
            replaceDoc(multiStringJava, 2, dotJava);
            Position dotPos = findPosInLine(dotJava, "CoreUtil.for", ".for");
            List<String> javaLabels = completionLabels(multiStringJava, new Position(dotPos.getLine(), dotPos.getCharacter() + 3));
            assertTrue(javaLabels.stream().anyMatch(l -> l.startsWith("formatBadge")),
                    "T5.4: Expected 'formatBadge' in Java CoreUtil. completion, got: " + javaLabels);
        } finally {
            replaceDoc(multiStringJava, 3, originalJava);
        }
    }

    @Test
    @Order(7)
    @DisplayName("T6.1-T6.3: SemanticTokens, DocumentSymbol, WorkspaceSymbol aggregation, Highlight, Folding, QuickFix & Formatting")
    void t6_semanticTokensSymbolsQuickFixAndFormatting() throws Exception {
        // T6.1: SemanticTokens for both Java & Kotlin (valid 5-tuples)
        SemanticTokens javaTokens = server.getTextDocumentService().semanticTokensFull(
                new SemanticTokensParams(new TextDocumentIdentifier(multiStringJava.toUri().toString()))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(javaTokens.getData().isEmpty());
        assertEquals(0, javaTokens.getData().size() % 5);

        SemanticTokens ktTokens = server.getTextDocumentService().semanticTokensFull(
                new SemanticTokensParams(new TextDocumentIdentifier(kotlinMathExt.toUri().toString()))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(ktTokens.getData().isEmpty());
        assertEquals(0, ktTokens.getData().size() % 5);

        // T6.2: Unified workspace/symbol returns both Java & Kotlin symbols
        Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>> wsSyms =
                server.getWorkspaceService().symbol(new WorkspaceSymbolParams("MultiString"))
                        .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(wsSyms.isLeft() && wsSyms.getLeft().stream().anyMatch(s -> s.getName().contains("MultiStringJava")),
                "T6.2: Expected Java symbol in unified workspace/symbol");

        Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>> ktWsSyms =
                server.getWorkspaceService().symbol(new WorkspaceSymbolParams("MixedPresenter"))
                        .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(ktWsSyms.isLeft() && ktWsSyms.getLeft().stream().anyMatch(s -> s.getName().contains("MixedPresenter")),
                "T6.2: Expected Kotlin symbol in unified workspace/symbol");

        // DocumentSymbol, FoldingRange, SelectionRange, DocumentHighlight
        List<Either<SymbolInformation, DocumentSymbol>> ktOutline = server.getTextDocumentService().documentSymbol(
                new DocumentSymbolParams(new TextDocumentIdentifier(kotlinMathExt.toUri().toString()))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(ktOutline.isEmpty());

        List<FoldingRange> folds = server.getTextDocumentService().foldingRange(
                new FoldingRangeRequestParams(new TextDocumentIdentifier(kotlinMathExt.toUri().toString()))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(folds.isEmpty());

        String ktSrc = Files.readString(kotlinMathExt);
        Position minCallPos = findPosInLine(ktSrc, "val lo = min(", "min");
        List<? extends DocumentHighlight> highlights = server.getTextDocumentService().documentHighlight(
                new DocumentHighlightParams(new TextDocumentIdentifier(kotlinMathExt.toUri().toString()), minCallPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(highlights.isEmpty(), "T6.2: Expected documentHighlight on overloaded min call/import");

        List<SelectionRange> selRanges = server.getTextDocumentService().selectionRange(
                new SelectionRangeParams(new TextDocumentIdentifier(kotlinMathExt.toUri().toString()), List.of(minCallPos))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(selRanges.isEmpty());

        // T6.3: QuickFix auto-import for unresolved `min` -> suggests `kotlin.math.min`
        Diagnostic fakeMinDiag = new Diagnostic(
                new Range(minCallPos, new Position(minCallPos.getLine(), minCallPos.getCharacter() + 3)),
                "Unresolved reference: min",
                DiagnosticSeverity.Error,
                "kotlinc"
        );
        String noImportKt = ktSrc.replace("import kotlin.math.min\n", "");
        try {
            replaceDoc(kotlinMathExt, 6, noImportKt);
            Position shiftedMinPos = findPosInLine(noImportKt, "val lo = min(", "min");
            int minStartCol = shiftedMinPos.getCharacter() - 1;
            fakeMinDiag.setRange(new Range(
                    new Position(shiftedMinPos.getLine(), minStartCol),
                    new Position(shiftedMinPos.getLine(), minStartCol + 3)
            ));
            List<Either<Command, CodeAction>> actions = server.getTextDocumentService().codeAction(
                    new CodeActionParams(
                            new TextDocumentIdentifier(kotlinMathExt.toUri().toString()),
                            fakeMinDiag.getRange(),
                            new CodeActionContext(List.of(fakeMinDiag), List.of(CodeActionKind.QuickFix))
                    )
            ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
            assertTrue(actions.stream().anyMatch(a -> a.isRight() && a.getRight().getTitle().contains("kotlin.math.min")),
                    "T6.3: Expected QuickFix importing kotlin.math.min, got: " + actions);
        } finally {
            replaceDoc(kotlinMathExt, 7, ktSrc);
        }

        // PrepareRename & Formatting
        Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior> prepRename =
                server.getTextDocumentService().prepareRename(new PrepareRenameParams(
                        new TextDocumentIdentifier(kotlinMathExt.toUri().toString()),
                        findPosInLine(ktSrc, "fun clampScore", "clampScore")
                )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(prepRename);

        List<? extends TextEdit> fmtEdits = server.getTextDocumentService().formatting(
                new DocumentFormattingParams(
                        new TextDocumentIdentifier(multiStringJava.toUri().toString()),
                        new FormattingOptions(4, true)
                )
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(fmtEdits);

        // References across modules
        List<? extends Location> refs = server.getTextDocumentService().references(new ReferenceParams(
                new TextDocumentIdentifier(coreModelsKt.toUri().toString()),
                findPosInLine(Files.readString(coreModelsKt), "fun greet(", "greet"),
                new ReferenceContext(true)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(refs.isEmpty());
    }

    @Test
    @Order(8)
    @DisplayName("Cross-language References & Rename aggregation across Java and Kotlin (CoreUtil.formatBadge & KotlinMathExtKt.clampScore)")
    void t6_4_crossLanguageReferencesAndRenameAggregation() throws Exception {
        // 1. Java method CoreUtil.formatBadge -> references must aggregate BOTH MultiStringJava.java AND KotlinMathExt.kt
        String coreUtilSrc = Files.readString(coreUtilJava);
        Position formatBadgePos = findPosInLine(coreUtilSrc, "public static String formatBadge(", "formatBadge");
        List<? extends Location> javaToKtRefs = server.getTextDocumentService().references(new ReferenceParams(
                new TextDocumentIdentifier(coreUtilJava.toUri().toString()),
                formatBadgePos,
                new ReferenceContext(true)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(javaToKtRefs.stream().anyMatch(l -> l.getUri().endsWith("MultiStringJava.java")),
                "Expected Java reference in MultiStringJava.java, got: " + javaToKtRefs);
        assertTrue(javaToKtRefs.stream().anyMatch(l -> l.getUri().endsWith("KotlinMathExt.kt")),
                "Expected cross-language Kotlin reference in KotlinMathExt.kt, got: " + javaToKtRefs);

        // 2. Kotlin top-level function clampScore -> references must aggregate Java *Kt stub caller MultiStringJava.java
        String ktSrc = Files.readString(kotlinMathExt);
        Position clampScorePos = findPosInLine(ktSrc, "fun clampScore(", "clampScore");
        List<? extends Location> ktToJavaRefs = server.getTextDocumentService().references(new ReferenceParams(
                new TextDocumentIdentifier(kotlinMathExt.toUri().toString()),
                clampScorePos,
                new ReferenceContext(true)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(ktToJavaRefs.stream().anyMatch(l -> l.getUri().endsWith("MultiStringJava.java")),
                "Expected cross-language Java *Kt caller in MultiStringJava.java, got: " + ktToJavaRefs);

        // 3. Cross-language rename on CoreUtil.formatBadge -> WorkspaceEdit spans Java & Kotlin files
        org.eclipse.lsp4j.WorkspaceEdit renameEdit = server.getTextDocumentService().rename(
                new org.eclipse.lsp4j.RenameParams(
                        new TextDocumentIdentifier(coreUtilJava.toUri().toString()),
                        formatBadgePos,
                        "renderBadge"
                )
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(renameEdit);
        assertNotNull(renameEdit.getChanges());
        assertTrue(renameEdit.getChanges().keySet().stream().anyMatch(u -> u.endsWith("CoreUtil.java")),
                "Expected rename edit in CoreUtil.java, got: " + renameEdit.getChanges().keySet());
        assertTrue(renameEdit.getChanges().keySet().stream().anyMatch(u -> u.endsWith("MultiStringJava.java")),
                "Expected rename edit in MultiStringJava.java, got: " + renameEdit.getChanges().keySet());
        assertTrue(renameEdit.getChanges().keySet().stream().anyMatch(u -> u.endsWith("KotlinMathExt.kt")),
                "Expected cross-language rename edit in KotlinMathExt.kt, got: " + renameEdit.getChanges().keySet());
    }

    @Test
    @Order(9)
    @DisplayName("Unsaved Java edits in SharedDocumentStore are immediately visible to Kotlin K2 diagnostics, completion, and definition")
    void unsavedJavaEditsVisibleToKotlinK2Immediately() throws Exception {
        String origJava = Files.readString(coreUtilJava);
        String origKt = Files.readString(kotlinMathExt);
        try {
            // 1. Add a brand-new method `liveEcho(String)` to CoreUtil.java in memory ONLY (never saved to disk)
            int lastBrace = origJava.lastIndexOf('}');
            String updatedJava = origJava.substring(0, lastBrace)
                    + "    public static String liveEcho(String msg) { return \"echo:\" + msg; }\n}\n";
            replaceDoc(coreUtilJava, 20, updatedJava);

            // 2. Call CoreUtil.liveEcho(...) from KotlinMathExt.kt in memory
            publishedDiagnostics.remove(kotlinMathExt.toUri().normalize().toString());
            String updatedKt = origKt.replace(
                    "val badge: String = CoreUtil.formatBadge(primaryTitle)",
                    "val badge: String = CoreUtil.formatBadge(primaryTitle) + CoreUtil.liveEcho(primaryTitle)"
            );
            assertNotEquals(origKt, updatedKt, "Replacement in KotlinMathExt.kt must match");
            replaceDoc(kotlinMathExt, 20, updatedKt);

            // 3. Kotlin K2 diagnostics must see CoreUtil.liveEcho with 0 errors
            List<Diagnostic> ktErrors = awaitDiagnostics(kotlinMathExt, 8_000, false).stream()
                    .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                    .toList();
            assertEquals(List.of(), ktErrors,
                    "Expected 0 errors when Kotlin calls unsaved Java method CoreUtil.liveEcho, got: " + ktErrors);

            // 4. Kotlin Go-to-Definition on `liveEcho` resolves to CoreUtil.java
            Position livePos = findPosInLine(updatedKt, "CoreUtil.liveEcho", "liveEcho");
            List<LocationLink> defs = definitionLinks(kotlinMathExt, livePos);
            assertEquals(1, defs.size(), "Expected definition link for unsaved Java method CoreUtil.liveEcho");
            assertTrue(defs.get(0).getTargetUri().endsWith("CoreUtil.java"),
                    "Expected CoreUtil.java target, got: " + defs.get(0).getTargetUri());

            // 5. Kotlin dot-completion on `CoreUtil.` surfaces `liveEcho`
            String dotKt = origKt.replace(
                    "val badge: String = CoreUtil.formatBadge(primaryTitle)",
                    "val badge: String = CoreUtil."
            );
            replaceDoc(kotlinMathExt, 21, dotKt);
            Position dotPos = findPosInLine(dotKt, "CoreUtil.", "CoreUtil.");
            List<String> labels = completionLabels(kotlinMathExt,
                    new Position(dotPos.getLine(), dotPos.getCharacter() + "CoreUtil.".length()));
            assertTrue(labels.contains("liveEcho"),
                    "Expected unsaved Java method 'liveEcho' in Kotlin CoreUtil. completion, got: " + labels);
        } finally {
            replaceDoc(coreUtilJava, 22, origJava);
            replaceDoc(kotlinMathExt, 22, origKt);
        }
    }

    // --- Helpers ---

    private static WorkspaceContext buildFixtureWorkspace(Path root) {
        Path coreRoot = root.resolve("mod-core");
        Path mixedRoot = root.resolve("mod-mixed");
        Path isolatedRoot = root.resolve("mod-isolated");

        ModuleInfo modCore = new ModuleInfo("mod-core", coreRoot.toString());
        modCore.setGroupId("demo.fixture");
        modCore.setSourceRoots(List.of(
                coreRoot.resolve("src/main/java").toString(),
                coreRoot.resolve("src/main/kotlin").toString()
        ));
        modCore.setLanguages(List.of("java", "kotlin"));

        ModuleInfo modMixed = new ModuleInfo("mod-mixed", mixedRoot.toString());
        modMixed.setGroupId("demo.fixture");
        modMixed.setSourceRoots(List.of(
                mixedRoot.resolve("src/main/java").toString(),
                mixedRoot.resolve("src/main/kotlin").toString()
        ));
        modMixed.setTestSourceRoots(List.of(
                mixedRoot.resolve("src/test/java").toString(),
                mixedRoot.resolve("src/test/kotlin").toString()
        ));
        modMixed.setLanguages(List.of("java", "kotlin"));
        modMixed.getDependencies().add(new DependencyInfo(
                "project", "mod-core", "1.0.0", "compile", null, null
        ));

        ModuleInfo modIsolated = new ModuleInfo("mod-isolated", isolatedRoot.toString());
        modIsolated.setGroupId("demo.fixture");
        modIsolated.setSourceRoots(List.of(
                isolatedRoot.resolve("src/main/java").toString(),
                isolatedRoot.resolve("src/main/kotlin").toString()
        ));
        modIsolated.setLanguages(List.of("java", "kotlin"));

        WorkspaceContext ctx = new WorkspaceContext(root.toString(), root.toString(), "gradle");
        ctx.setTargetJavaVersion("17");
        ctx.setModules(List.of(modCore, modMixed, modIsolated));
        return ctx;
    }

    private void openFile(Path file, String languageId) throws Exception {
        String content = Files.readString(file);
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(file.toUri().toString(), languageId, 1, content)
        ));
    }

    private void saveFile(Path file) {
        server.getTextDocumentService().didSave(new org.eclipse.lsp4j.DidSaveTextDocumentParams(
                new TextDocumentIdentifier(file.toUri().toString())
        ));
    }

    private void replaceDoc(Path file, int version, String newText) {
        server.getTextDocumentService().didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(file.toUri().toString(), version),
                List.of(new TextDocumentContentChangeEvent(newText))
        ));
    }

    private List<Diagnostic> awaitDiagnostics(Path file, long timeoutMs, boolean expectNonEmpty) throws Exception {
        String key = file.toUri().normalize().toString();
        long deadline = System.currentTimeMillis() + timeoutMs;
        List<Diagnostic> last = List.of();
        while (System.currentTimeMillis() < deadline) {
            List<Diagnostic> cur = publishedDiagnostics.get(key);
            if (cur != null) {
                last = cur;
                if (!expectNonEmpty || !errorsOf(cur).isEmpty()) {
                    return cur;
                }
            }
            Thread.sleep(80);
        }
        return last;
    }

    private static List<Diagnostic> errorsOf(List<Diagnostic> diags) {
        return diags.stream().filter(d -> d.getSeverity() == DiagnosticSeverity.Error).toList();
    }

    private Hover hover(Path file, Position pos) throws Exception {
        return server.getTextDocumentService().hover(new HoverParams(
                new TextDocumentIdentifier(file.toUri().toString()), pos
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
    }

    private List<LocationLink> definitionLinks(Path file, Position pos) throws Exception {
        Either<List<? extends Location>, List<? extends LocationLink>> res = server.getTextDocumentService()
                .definition(new DefinitionParams(new TextDocumentIdentifier(file.toUri().toString()), pos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        if (res == null) return List.of();
        if (res.isRight()) {
            return new ArrayList<>(res.getRight());
        }
        return List.of();
    }

    private List<String> completionLabels(Path file, Position pos) throws Exception {
        Either<List<CompletionItem>, CompletionList> res = server.getTextDocumentService()
                .completion(new CompletionParams(new TextDocumentIdentifier(file.toUri().toString()), pos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        List<CompletionItem> items = res.isRight() ? res.getRight().getItems() : res.getLeft();
        return items.stream().map(CompletionItem::getLabel).toList();
    }

    private static Position findNthPos(String text, String token, int nth) {
        String[] lines = text.split("\n", -1);
        int seen = 0;
        for (int i = 0; i < lines.length; i++) {
            int idx = 0;
            while ((idx = lines[i].indexOf(token, idx)) >= 0) {
                seen++;
                if (seen == nth) {
                    return new Position(i, idx + 1);
                }
                idx += token.length();
            }
        }
        throw new IllegalArgumentException("Could not find occurrence #" + nth + " of " + token);
    }

    private static Position findPosInLine(String text, String lineSubstring, String token) {
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains(lineSubstring)) {
                int idx = lines[i].indexOf(token);
                if (idx >= 0) {
                    return new Position(i, idx + 1);
                }
            }
        }
        throw new IllegalArgumentException("Could not find '" + token + "' in line containing '" + lineSubstring + "'");
    }

    private static final class RecordingClient implements LanguageClient {
        private final Map<String, List<Diagnostic>> diags;

        RecordingClient(Map<String, List<Diagnostic>> diags) {
            this.diags = diags;
        }

        @Override
        public void telemetryEvent(Object object) {
        }

        @Override
        public void publishDiagnostics(PublishDiagnosticsParams diagnostics) {
            if (diagnostics != null && diagnostics.getUri() != null) {
                diags.put(diagnostics.getUri(), List.copyOf(diagnostics.getDiagnostics()));
            }
        }

        @Override
        public void showMessage(MessageParams messageParams) {
        }

        @Override
        public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams requestParams) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void logMessage(MessageParams message) {
        }
    }
}
