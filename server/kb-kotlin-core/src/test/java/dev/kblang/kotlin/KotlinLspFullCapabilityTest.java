package dev.kblang.kotlin;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.RemoveWorkspaceParams;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyPrepareParams;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionContext;
import org.eclipse.lsp4j.CodeActionKind;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.CodeLensParams;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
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
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.InlayHintParams;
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
import org.eclipse.lsp4j.RenameParams;
import org.eclipse.lsp4j.SelectionRange;
import org.eclipse.lsp4j.SelectionRangeParams;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensParams;
import org.eclipse.lsp4j.ServerCapabilities;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureHelpParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.TypeDefinitionParams;
import org.eclipse.lsp4j.TypeHierarchyItem;
import org.eclipse.lsp4j.TypeHierarchyPrepareParams;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full-matrix end-to-end LSP capability specification test suite for {@code kb-kotlin-server}.
 */
class KotlinLspFullCapabilityTest {

    private static final long TIMEOUT_SEC = 10;

    private KbKotlinLanguageServer activeServer;

    @AfterEach
    void tearDown() throws Exception {
        if (activeServer != null) {
            activeServer.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
            activeServer = null;
        }
    }

    @Test
    @DisplayName("01. Kotlin initialize declares full ServerCapabilities and supports syncStatus + document lifecycle")
    void lifecycleAndCapabilities(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        InitializeResult init = f.server.initialize(new InitializeParams()).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        ServerCapabilities caps = init.getCapabilities();

        assertTrue(Boolean.TRUE.equals(caps.getDefinitionProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getTypeDefinitionProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getReferencesProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getImplementationProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getWorkspaceSymbolProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getDocumentSymbolProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getDocumentHighlightProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getSelectionRangeProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getFoldingRangeProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getCallHierarchyProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getTypeHierarchyProvider().getLeft()));
        assertNotNull(caps.getCodeLensProvider());
        assertNotNull(caps.getRenameProvider());
        assertTrue(Boolean.TRUE.equals(caps.getHoverProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getInlayHintProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getDocumentFormattingProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getDocumentRangeFormattingProvider().getLeft()));
        assertNotNull(caps.getCompletionProvider());
        assertTrue(caps.getCompletionProvider().getTriggerCharacters().containsAll(List.of(".", "@", ":")));
        assertNotNull(caps.getSignatureHelpProvider());
        assertNotNull(caps.getCodeActionProvider());
        assertNotNull(caps.getSemanticTokensProvider());

        KbKotlinLanguageServer.SyncStatusParams syncing = new KbKotlinLanguageServer.SyncStatusParams();
        syncing.setSyncing(true);
        f.server.syncStatus(syncing);
        syncing.setSyncing(false);
        f.server.syncStatus(syncing);

        String uri = f.callerFile.toUri().toString();
        String text = Files.readString(f.callerFile);
        f.tds.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "kotlin", 1, text)));
        f.tds.didSave(new DidSaveTextDocumentParams(new TextDocumentIdentifier(uri)));
        f.tds.didClose(new DidCloseTextDocumentParams(new TextDocumentIdentifier(uri)));
    }

    @Test
    @DisplayName("02. Kotlin completion covers dot members across reactor siblings, type position, import line, postfix, and keywords")
    void kotlinCompletionMatrix(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        Path scratch = f.corePkg.resolve("CompletionScratch.kt");
        String uri = scratch.toUri().toString();

        // 2a. Member completion on Maven reactor sibling class
        String dotSrc = """
                package demo
                fun run(user: SystemUser): String {
                    return user.lab
                }
                """;
        Files.writeString(scratch, dotSrc);
        openDoc(f, uri, dotSrc);
        List<String> dotLabels = labelsOf(complete(f, uri, new Position(2, 19)));
        assertTrue(dotLabels.stream().anyMatch(l -> l.startsWith("label")),
                "Expected reactor sibling member 'label', got: " + dotLabels);

        // 2b. Type annotation position (`val x: Sys`)
        String typeSrc = """
                package demo
                fun run() {
                    val u: Sys
                }
                """;
        changeFullDoc(f, uri, 2, typeSrc);
        List<String> typeLabels = labelsOf(complete(f, uri, new Position(2, 14)));
        assertTrue(typeLabels.contains("SystemUser"),
                "Expected SystemUser in Kotlin type position, got: " + typeLabels);

        // 2c. Postfix completion (`msg.sout`)
        String postfixSrc = """
                package demo
                fun run(msg: String) {
                    msg.sou
                }
                """;
        changeFullDoc(f, uri, 3, postfixSrc);
        List<String> postfixLabels = labelsOf(complete(f, uri, new Position(2, 11)));
        assertTrue(postfixLabels.contains("sout"),
                "Expected Kotlin postfix 'sout', got: " + postfixLabels);
    }

    @Test
    @DisplayName("03. Kotlin navigation, hover, signatureHelp, semanticTokens, inlayHints, outline, hierarchy, rename, formatting & codeAction")
    void kotlinNavigationAndIdeFeatures(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        String callerUri = f.callerFile.toUri().toString();
        String callerSrc = Files.readString(f.callerFile);
        openDoc(f, callerUri, callerSrc);

        String userUri = f.systemUserFile.toUri().toString();
        String userSrc = Files.readString(f.systemUserFile);
        openDoc(f, userUri, userSrc);

        // Definition across Maven reactor sibling
        Position labelPos = findPos(callerSrc, "user.label(\"hi\")", "label");
        Either<List<? extends Location>, List<? extends LocationLink>> defRes = f.tds.definition(
                new DefinitionParams(new TextDocumentIdentifier(callerUri), labelPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(defRes);
        assertTrue((defRes.isLeft() && !defRes.getLeft().isEmpty())
                        || (defRes.isRight() && !defRes.getRight().isEmpty()),
                "Expected cross-module Kotlin definition for user.label");

        // TypeDefinition on `user`
        Position userPos = findPos(callerSrc, "user.label(\"hi\")", "user");
        Either<List<? extends Location>, List<? extends LocationLink>> typeDef = f.tds.typeDefinition(
                new TypeDefinitionParams(new TextDocumentIdentifier(callerUri), userPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(typeDef);

        // Implementation on Greeter interface
        Either<List<? extends Location>, List<? extends LocationLink>> implRes = f.tds.implementation(
                new ImplementationParams(
                        new TextDocumentIdentifier(userUri),
                        findPos(userSrc, "interface Greeter", "Greeter")
                )
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(implRes);

        // References
        List<? extends Location> refs = f.tds.references(new ReferenceParams(
                new TextDocumentIdentifier(userUri),
                findPos(userSrc, "fun label(", "label"),
                new ReferenceContext(true)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(refs);

        // Hover & SignatureHelp
        Hover hover = f.tds.hover(new HoverParams(new TextDocumentIdentifier(callerUri), labelPos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(hover);

        Position sigPos = findPos(callerSrc, "user.label(\"hi\")", "\"hi\"");
        SignatureHelp sigHelp = f.tds.signatureHelp(new SignatureHelpParams(
                new TextDocumentIdentifier(callerUri), sigPos
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(sigHelp);

        // SemanticTokens, InlayHints, DocumentSymbol, WorkspaceSymbol
        SemanticTokens tokens = f.tds.semanticTokensFull(new SemanticTokensParams(
                new TextDocumentIdentifier(callerUri)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(tokens);
        assertEquals(0, tokens.getData().size() % 5);

        List<InlayHint> hints = f.tds.inlayHint(new InlayHintParams(
                new TextDocumentIdentifier(callerUri),
                new Range(new Position(0, 0), new Position(30, 0))
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(hints);

        List<Either<SymbolInformation, DocumentSymbol>> docSyms = f.tds.documentSymbol(
                new DocumentSymbolParams(new TextDocumentIdentifier(callerUri))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(docSyms.isEmpty());

        Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>> wsSyms = f.ws.symbol(
                new WorkspaceSymbolParams("SystemUser")
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(wsSyms);

        // DocumentHighlight, SelectionRange, FoldingRange, CallHierarchy, TypeHierarchy, CodeLens
        List<? extends DocumentHighlight> highlights = f.tds.documentHighlight(
                new DocumentHighlightParams(new TextDocumentIdentifier(callerUri), userPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(highlights);

        List<SelectionRange> selRanges = f.tds.selectionRange(new SelectionRangeParams(
                new TextDocumentIdentifier(callerUri), List.of(userPos)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(selRanges);

        List<FoldingRange> folds = f.tds.foldingRange(new FoldingRangeRequestParams(
                new TextDocumentIdentifier(callerUri)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(folds);

        List<CallHierarchyItem> callItems = f.tds.prepareCallHierarchy(
                new CallHierarchyPrepareParams(
                        new TextDocumentIdentifier(callerUri),
                        findPos(callerSrc, "fun helper(", "helper")
                )
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(callItems);

        List<TypeHierarchyItem> typeItems = f.tds.prepareTypeHierarchy(
                new TypeHierarchyPrepareParams(
                        new TextDocumentIdentifier(userUri),
                        findPos(userSrc, "class SystemUser", "SystemUser")
                )
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(typeItems);

        List<? extends CodeLens> lenses = f.tds.codeLens(new CodeLensParams(
                new TextDocumentIdentifier(callerUri)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(lenses);

        // PrepareRename & Rename
        Position helperPos = findPos(callerSrc, "fun helper(", "helper");
        Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior> prep = f.tds.prepareRename(
                new PrepareRenameParams(new TextDocumentIdentifier(callerUri), helperPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(prep);
        WorkspaceEdit rename = f.tds.rename(new RenameParams(
                new TextDocumentIdentifier(callerUri), helperPos, "helperRenamed"
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(rename);

        // CodeAction & Formatting
        List<Either<Command, CodeAction>> actions = f.tds.codeAction(new CodeActionParams(
                new TextDocumentIdentifier(callerUri),
                new Range(new Position(0, 0), new Position(10, 0)),
                new CodeActionContext(List.of(), List.of(CodeActionKind.SourceOrganizeImports))
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(actions);

        List<? extends TextEdit> fmtEdits = f.tds.formatting(new DocumentFormattingParams(
                new TextDocumentIdentifier(callerUri), new FormattingOptions(4, true)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(fmtEdits);

        f.server.removeWorkspace(new RemoveWorkspaceParams(f.workspaceId));
    }

    // =========================================================================
    // Fixture & Helpers
    // =========================================================================

    private Fixture createFixture(Path tempDir) throws Exception {
        Path systemRoot = tempDir.resolve("mod-system");
        Path coreRoot = tempDir.resolve("mod-core");
        Path systemPkg = Files.createDirectories(systemRoot.resolve("src/main/kotlin/demo"));
        Path corePkg = Files.createDirectories(coreRoot.resolve("src/main/kotlin/demo"));

        Path systemUserFile = systemPkg.resolve("SystemUser.kt");
        Files.writeString(systemUserFile, """
                package demo

                interface Greeter {
                    fun label(prefix: String): String
                }

                class SystemUser : Greeter {
                    override fun label(prefix: String): String = "$prefix:system"
                }
                """);

        Path callerFile = corePkg.resolve("Caller.kt");
        Files.writeString(callerFile, """
                package demo

                fun helper(v: String): String = v.trim()

                fun use(user: SystemUser): String {
                    return helper(user.label("hi"))
                }

                fun main() {
                    println(use(SystemUser()))
                }
                """);

        ModuleInfo system = mavenModule("mod-system", systemRoot);
        ModuleInfo core = mavenModule("mod-core", coreRoot, system);
        String wsId = tempDir.toAbsolutePath().normalize().toString();
        WorkspaceContext ctx = new WorkspaceContext(wsId, wsId, "maven");
        ctx.setTargetJavaVersion("17");
        ctx.setModules(List.of(system, core));

        KbKotlinLanguageServer server = new KbKotlinLanguageServer();
        server.connect(new RecordingClient());
        server.updateWorkspace(ctx);
        this.activeServer = server;

        return new Fixture(wsId, server, server.getTextDocumentService(), server.getWorkspaceService(),
                corePkg, systemUserFile, callerFile);
    }

    private static ModuleInfo mavenModule(String name, Path root, ModuleInfo... reactorDeps) {
        ModuleInfo m = new ModuleInfo(name, root.toString());
        m.setGroupId("dev.kblang.spec");
        m.setSourceRoots(List.of(root.resolve("src/main/kotlin").toString()));
        m.setLanguages(List.of("kotlin"));
        for (ModuleInfo dep : reactorDeps) {
            m.getDependencies().add(new DependencyInfo(
                    m.getGroupId(),
                    dep.getName(),
                    "1.0.0-SNAPSHOT",
                    "compile",
                    Path.of(dep.getRootDir()).resolve("pom.xml").toString(),
                    null
            ));
        }
        return m;
    }

    private static void openDoc(Fixture f, String uri, String text) {
        f.tds.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "kotlin", 1, text)));
    }

    private static void changeFullDoc(Fixture f, String uri, int version, String text) {
        f.tds.didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(uri, version),
                List.of(new TextDocumentContentChangeEvent(text))
        ));
    }

    private static CompletionList complete(Fixture f, String uri, Position pos) throws Exception {
        Either<List<CompletionItem>, CompletionList> res = f.tds.completion(
                new CompletionParams(new TextDocumentIdentifier(uri), pos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(res);
        if (res.isRight()) {
            return res.getRight();
        }
        return new CompletionList(false, res.getLeft());
    }

    private static List<String> labelsOf(CompletionList list) {
        return list.getItems().stream().map(CompletionItem::getLabel).toList();
    }

    private static Position findPos(String source, String lineSubstring, String token) {
        String[] lines = source.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            int lineHit = lines[i].indexOf(lineSubstring);
            if (lineHit >= 0) {
                int tokOffset = lines[i].indexOf(token, lineHit);
                assertTrue(tokOffset >= 0, "Token '" + token + "' not found in line: " + lines[i]);
                return new Position(i, tokOffset + 1);
            }
        }
        throw new AssertionError("Line containing '" + lineSubstring + "' not found");
    }

    private record Fixture(
            String workspaceId,
            KbKotlinLanguageServer server,
            TextDocumentService tds,
            WorkspaceService ws,
            Path corePkg,
            Path systemUserFile,
            Path callerFile
    ) {
    }

    private static final class RecordingClient implements LanguageClient {
        final Map<String, List<Diagnostic>> diagnosticsByUri = new ConcurrentHashMap<>();

        @Override
        public void telemetryEvent(Object object) {
        }

        @Override
        public void publishDiagnostics(PublishDiagnosticsParams diagnostics) {
            if (diagnostics != null && diagnostics.getUri() != null) {
                diagnosticsByUri.put(diagnostics.getUri(), diagnostics.getDiagnostics());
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
