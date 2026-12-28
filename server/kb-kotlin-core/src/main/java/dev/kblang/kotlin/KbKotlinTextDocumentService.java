package dev.kblang.kotlin;

import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams;
import org.eclipse.lsp4j.CallHierarchyPrepareParams;
import org.eclipse.lsp4j.CodeAction;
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
import org.eclipse.lsp4j.DocumentRangeFormattingParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.FoldingRange;
import org.eclipse.lsp4j.FoldingRangeRequestParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.ImplementationParams;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.InlayHintParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.PrepareRenameDefaultBehavior;
import org.eclipse.lsp4j.PrepareRenameParams;
import org.eclipse.lsp4j.PrepareRenameResult;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ReferenceParams;
import org.eclipse.lsp4j.RenameParams;
import org.eclipse.lsp4j.SelectionRange;
import org.eclipse.lsp4j.SelectionRangeParams;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensParams;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureHelpParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.TypeDefinitionParams;
import org.eclipse.lsp4j.TypeHierarchyItem;
import org.eclipse.lsp4j.TypeHierarchyPrepareParams;
import org.eclipse.lsp4j.TypeHierarchySubtypesParams;
import org.eclipse.lsp4j.TypeHierarchySupertypesParams;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.CompletableFutures;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.TextDocumentService;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

public class KbKotlinTextDocumentService implements TextDocumentService {
    private static final long DIAGNOSTIC_DEBOUNCE_MS = 220;
    private static final long OPEN_SEMANTIC_DIAGNOSTIC_DELAY_MS = 900;

    private static final String UNTITLED_SCHEME = "untitled";
    private static final java.nio.file.Path UNTITLED_BACKING_DIR = java.nio.file.Path.of(
            System.getProperty("java.io.tmpdir", "."), "kb-lang-untitled"
    ).toAbsolutePath().normalize();

    private final KotlinCompilerEngine engine;
    private final Set<URI> openUris = ConcurrentHashMap.newKeySet();
    private final Map<URI, String> openRawUris = new ConcurrentHashMap<>();
    private final Map<URI, ScheduledFuture<?>> pendingDiagnostics = new ConcurrentHashMap<>();
    private final ScheduledExecutorService diagScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "kb-kotlin-diag-debounce");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService requestExecutor = Executors.newFixedThreadPool(
            Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors())),
            r -> {
                Thread t = new Thread(r, "kb-kotlin-lsp-worker");
                t.setDaemon(true);
                return t;
            }
    );
    private volatile LanguageClient client;

    public KbKotlinTextDocumentService(KotlinCompilerEngine engine) {
        this.engine = engine;
    }

    public void shutdown() {
        diagScheduler.shutdownNow();
        requestExecutor.shutdownNow();
    }

    private <T> CompletableFuture<T> runCancelable(Supplier<T> action) {
        return CompletableFutures.computeAsync(requestExecutor, cancelChecker -> {
            cancelChecker.checkCanceled();
            return action.get();
        });
    }

    public void setClient(LanguageClient client) {
        this.client = client;
    }

    static boolean isEditableUri(String rawUri) {
        return rawUri != null && (rawUri.startsWith("file:") || rawUri.startsWith(UNTITLED_SCHEME + ":"));
    }

    static URI resolveAnalysisUri(String rawUri) {
        if (rawUri != null && rawUri.startsWith(UNTITLED_SCHEME + ":")) {
            String suffix = rawUri.substring((UNTITLED_SCHEME + ":").length());
            String sanitized = suffix.replaceAll("[^A-Za-z0-9_]", "_");
            if (sanitized.isEmpty() || !Character.isJavaIdentifierStart(sanitized.charAt(0))) {
                sanitized = "Untitled_" + sanitized;
            }
            String hash = Integer.toHexString(rawUri.hashCode());
            return UNTITLED_BACKING_DIR.resolve(sanitized + "_" + hash + ".kt").toUri();
        }
        URI uri = URI.create(rawUri);
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return java.nio.file.Path.of(uri).toAbsolutePath().normalize().toUri();
        }
        return uri;
    }

    private String remapOutboundUri(String uriStr) {
        if (uriStr == null || openRawUris.isEmpty()) {
            return uriStr;
        }
        try {
            URI norm = resolveAnalysisUri(uriStr);
            return openRawUris.getOrDefault(norm, uriStr);
        } catch (Exception e) {
            return uriStr;
        }
    }

    private List<Location> remapLocations(List<Location> locations) {
        if (locations == null || locations.isEmpty() || openRawUris.isEmpty()) {
            return locations;
        }
        for (Location loc : locations) {
            if (loc != null && loc.getUri() != null) {
                loc.setUri(remapOutboundUri(loc.getUri()));
            }
        }
        return locations;
    }

    private List<LocationLink> remapLocationLinks(List<LocationLink> links) {
        if (links == null || links.isEmpty() || openRawUris.isEmpty()) {
            return links;
        }
        for (LocationLink link : links) {
            if (link != null && link.getTargetUri() != null) {
                link.setTargetUri(remapOutboundUri(link.getTargetUri()));
            }
        }
        return links;
    }

    private WorkspaceEdit remapWorkspaceEdit(WorkspaceEdit edit) {
        if (edit == null || edit.getChanges() == null || edit.getChanges().isEmpty() || openRawUris.isEmpty()) {
            return edit;
        }
        Map<String, List<TextEdit>> remapped = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, List<TextEdit>> entry : edit.getChanges().entrySet()) {
            remapped.put(remapOutboundUri(entry.getKey()), entry.getValue());
        }
        edit.setChanges(remapped);
        return edit;
    }

    @Override
    public void didOpen(DidOpenTextDocumentParams params) {
        String rawUri = params.getTextDocument().getUri();
        if (!isEditableUri(rawUri)) {
            return;
        }
        URI uri = resolveAnalysisUri(rawUri);
        openUris.add(uri);
        openRawUris.put(uri, rawUri);
        engine.openDocument(uri, params.getTextDocument().getText());
        publishSyntaxDiagnosticsNow(uri);
        scheduleDiagnostics(uri, OPEN_SEMANTIC_DIAGNOSTIC_DELAY_MS);
    }

    @Override
    public void didChange(DidChangeTextDocumentParams params) {
        String rawUri = params.getTextDocument().getUri();
        if (!isEditableUri(rawUri) || params.getContentChanges().isEmpty()) {
            return;
        }
        URI uri = resolveAnalysisUri(rawUri);
        openUris.add(uri);
        openRawUris.put(uri, rawUri);
        engine.applyIncrementalChanges(uri, params.getContentChanges());
        scheduleDiagnostics(uri, DIAGNOSTIC_DEBOUNCE_MS);
    }

    @Override
    public void didClose(DidCloseTextDocumentParams params) {
        String rawUri = params.getTextDocument().getUri();
        if (!isEditableUri(rawUri)) {
            return;
        }
        URI uri = resolveAnalysisUri(rawUri);
        openUris.remove(uri);
        String prevRaw = openRawUris.remove(uri);
        ScheduledFuture<?> prev = pendingDiagnostics.remove(uri);
        if (prev != null) {
            prev.cancel(false);
        }
        engine.closeDocument(uri);
        LanguageClient c = this.client;
        if (c != null) {
            c.publishDiagnostics(new PublishDiagnosticsParams(prevRaw != null ? prevRaw : rawUri, List.of()));
        }
    }

    public void handleFileDeleted(String rawUri) {
        if (rawUri == null || !rawUri.startsWith("file:")) {
            return;
        }
        try {
            URI uri = resolveAnalysisUri(rawUri);
            openUris.remove(uri);
            openRawUris.remove(uri);
            ScheduledFuture<?> prev = pendingDiagnostics.remove(uri);
            if (prev != null) {
                prev.cancel(false);
            }
            engine.closeDocument(uri);
            LanguageClient c = this.client;
            if (c != null) {
                c.publishDiagnostics(new PublishDiagnosticsParams(rawUri, List.of()));
            }
        } catch (IllegalArgumentException ignored) {
        }
    }

    @Override
    public void didSave(DidSaveTextDocumentParams params) {
        String rawUri = params.getTextDocument().getUri();
        if (!rawUri.startsWith("file:")) {
            return;
        }
        publishDiagnosticsNow(resolveAnalysisUri(rawUri));
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(
            DefinitionParams params
    ) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return Either.forRight(List.of());
            }
            return Either.forRight(remapLocationLinks(
                    engine.goToDefinitionLinks(resolveAnalysisUri(rawUri), params.getPosition())
            ));
        });
    }

    @Override
    public CompletableFuture<List<? extends Location>> references(ReferenceParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return List.of();
            }
            boolean inc = params.getContext() != null && params.getContext().isIncludeDeclaration();
            return remapLocations(engine.references(resolveAnalysisUri(rawUri), params.getPosition(), inc));
        });
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> implementation(
            ImplementationParams params
    ) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return Either.forLeft(List.of());
            return Either.forLeft(remapLocations(engine.implementation(resolveAnalysisUri(rawUri), params.getPosition())));
        });
    }

    @Override
    public CompletableFuture<Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior>> prepareRename(
            PrepareRenameParams params
    ) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return null;
            Range r = engine.prepareRename(resolveAnalysisUri(rawUri), params.getPosition());
            return r != null ? Either3.forFirst(r) : null;
        });
    }

    @Override
    public CompletableFuture<WorkspaceEdit> rename(RenameParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return new WorkspaceEdit();
            }
            return remapWorkspaceEdit(engine.rename(resolveAnalysisUri(rawUri), params.getPosition(), params.getNewName()));
        });
    }

    @Override
    public CompletableFuture<Hover> hover(HoverParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return null;
            }
            return engine.hover(resolveAnalysisUri(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completion(CompletionParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return Either.forLeft(List.of());
            }
            if (params.getContext() != null && "(".equals(params.getContext().getTriggerCharacter())) {
                return Either.forLeft(List.of());
            }
            return Either.forLeft(engine.complete(resolveAnalysisUri(rawUri), params.getPosition()));
        });
    }

    @Override
    public CompletableFuture<SignatureHelp> signatureHelp(SignatureHelpParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return new SignatureHelp(List.of(), 0, 0);
            }
            return engine.signatureHelp(resolveAnalysisUri(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> documentSymbol(
            DocumentSymbolParams params
    ) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return List.of();
            }
            return engine.documentSymbols(resolveAnalysisUri(rawUri));
        });
    }

    @Override
    public CompletableFuture<SemanticTokens> semanticTokensFull(SemanticTokensParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return new SemanticTokens(List.of());
            }
            return engine.semanticTokensFull(resolveAnalysisUri(rawUri));
        });
    }

    @Override
    public CompletableFuture<List<? extends TextEdit>> formatting(DocumentFormattingParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return List.of();
            }
            return engine.format(resolveAnalysisUri(rawUri), params.getOptions());
        });
    }

    @Override
    public CompletableFuture<List<? extends TextEdit>> rangeFormatting(DocumentRangeFormattingParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return List.of();
            return engine.rangeFormat(resolveAnalysisUri(rawUri), params.getRange(), params.getOptions());
        });
    }

    @Override
    public CompletableFuture<List<InlayHint>> inlayHint(InlayHintParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return List.of();
            return KotlinInlayHintProvider.provide(engine, resolveAnalysisUri(rawUri), params.getRange());
        });
    }

    @Override
    public CompletableFuture<List<Either<Command, CodeAction>>> codeAction(CodeActionParams params) {
        return runCancelable(() -> KotlinCodeActionProvider.provide(engine, params));
    }

    @Override
    public CompletableFuture<List<? extends DocumentHighlight>> documentHighlight(DocumentHighlightParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return List.of();
            return KotlinIdeaFeatures.documentHighlight(engine, resolveAnalysisUri(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<List<SelectionRange>> selectionRange(SelectionRangeParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return List.of();
            return KotlinIdeaFeatures.selectionRange(engine, resolveAnalysisUri(rawUri), params.getPositions());
        });
    }

    @Override
    public CompletableFuture<List<FoldingRange>> foldingRange(FoldingRangeRequestParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return List.of();
            return KotlinIdeaFeatures.foldingRange(engine, resolveAnalysisUri(rawUri));
        });
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> typeDefinition(
            TypeDefinitionParams params
    ) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return Either.forLeft(List.of());
            return Either.forLeft(remapLocations(
                    KotlinIdeaFeatures.typeDefinition(engine, resolveAnalysisUri(rawUri), params.getPosition())
            ));
        });
    }

    @Override
    public CompletableFuture<List<CallHierarchyItem>> prepareCallHierarchy(CallHierarchyPrepareParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return List.of();
            return KotlinIdeaFeatures.prepareCallHierarchy(engine, resolveAnalysisUri(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<List<CallHierarchyIncomingCall>> callHierarchyIncomingCalls(
            CallHierarchyIncomingCallsParams params
    ) {
        return runCancelable(() -> KotlinIdeaFeatures.incomingCalls(engine, params.getItem()));
    }

    @Override
    public CompletableFuture<List<CallHierarchyOutgoingCall>> callHierarchyOutgoingCalls(
            CallHierarchyOutgoingCallsParams params
    ) {
        return runCancelable(() -> KotlinIdeaFeatures.outgoingCalls(engine, params.getItem()));
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> prepareTypeHierarchy(TypeHierarchyPrepareParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return List.of();
            return KotlinIdeaFeatures.prepareTypeHierarchy(engine, resolveAnalysisUri(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> typeHierarchySupertypes(TypeHierarchySupertypesParams params) {
        return runCancelable(() -> KotlinIdeaFeatures.supertypes(engine, params.getItem()));
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> typeHierarchySubtypes(TypeHierarchySubtypesParams params) {
        return runCancelable(() -> KotlinIdeaFeatures.subtypes(engine, params.getItem()));
    }

    @Override
    public CompletableFuture<List<? extends CodeLens>> codeLens(CodeLensParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return List.of();
            return KotlinIdeaFeatures.codeLens(engine, resolveAnalysisUri(rawUri));
        });
    }

    public void recheckOpenDocuments() {
        for (URI uri : openUris) {
            publishDiagnosticsNow(uri);
        }
    }

    public void refreshInlayHints() {
        LanguageClient c = this.client;
        if (c == null) {
            return;
        }
        try {
            c.refreshInlayHints().exceptionally(ex -> null);
        } catch (Exception ignored) {
        }
    }

    public void clearOpenDiagnostics() {
        for (ScheduledFuture<?> future : pendingDiagnostics.values()) {
            future.cancel(false);
        }
        pendingDiagnostics.clear();
        LanguageClient currentClient = this.client;
        if (currentClient == null) {
            return;
        }
        for (URI uri : openUris) {
            currentClient.publishDiagnostics(new PublishDiagnosticsParams(
                    openRawUris.getOrDefault(uri, uri.toString()), List.of()));
        }
    }

    private void scheduleDiagnostics(URI uri, long delayMs) {
        ScheduledFuture<?> prev = pendingDiagnostics.get(uri);
        if (prev != null) {
            prev.cancel(false);
        }
        long gen = nextDiagGeneration(uri);
        ScheduledFuture<?> next = diagScheduler.schedule(
                () -> CompletableFuture.runAsync(() -> publishDiagnosticsSync(uri, gen)),
                delayMs, TimeUnit.MILLISECONDS);
        pendingDiagnostics.put(uri, next);
    }

    private final Map<URI, java.util.concurrent.atomic.AtomicLong> diagGenerations = new ConcurrentHashMap<>();

    private long nextDiagGeneration(URI uri) {
        return diagGenerations.computeIfAbsent(uri, k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
    }

    private void publishDiagnosticsNow(URI uri) {
        long gen = nextDiagGeneration(uri);
        ScheduledFuture<?> prev = pendingDiagnostics.remove(uri);
        if (prev != null) {
            prev.cancel(false);
        }
        CompletableFuture.runAsync(() -> publishDiagnosticsSync(uri, gen));
    }

    private void publishSyntaxDiagnosticsNow(URI uri) {
        if (engine.isSyncInProgress()) {
            return;
        }
        long gen = nextDiagGeneration(uri);
        CompletableFuture.runAsync(() -> {
            if (engine.isSyncInProgress() || !openUris.contains(uri)) {
                return;
            }
            java.util.concurrent.atomic.AtomicLong currentGen = diagGenerations.get(uri);
            if (currentGen != null && currentGen.get() != gen) {
                return;
            }
            List<Diagnostic> syntaxDiags = engine.diagnoseSyntax(uri);
            if (!openUris.contains(uri) || (currentGen != null && currentGen.get() != gen)) {
                return;
            }
            LanguageClient currentClient = this.client;
            if (currentClient != null) {
                currentClient.publishDiagnostics(
                        new PublishDiagnosticsParams(openRawUris.getOrDefault(uri, uri.toString()), syntaxDiags)
                );
            }
        });
    }

    private void publishDiagnosticsSync(URI uri, long expectedGen) {
        LanguageClient c = this.client;
        if (c == null || !openUris.contains(uri)) {
            return;
        }
        java.util.concurrent.atomic.AtomicLong currentGen = diagGenerations.get(uri);
        if (currentGen != null && currentGen.get() != expectedGen) {
            return;
        }
        List<Diagnostic> diags = engine.diagnose(uri);
        if (!openUris.contains(uri) || (currentGen != null && currentGen.get() != expectedGen)) {
            return;
        }
        c.publishDiagnostics(new PublishDiagnosticsParams(openRawUris.getOrDefault(uri, uri.toString()), diags));
    }
}
