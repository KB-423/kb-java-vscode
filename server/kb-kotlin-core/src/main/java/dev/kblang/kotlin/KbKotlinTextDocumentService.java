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

    private final KotlinCompilerEngine engine;
    private final Set<URI> openUris = ConcurrentHashMap.newKeySet();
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

    @Override
    public void didOpen(DidOpenTextDocumentParams params) {
        String rawUri = params.getTextDocument().getUri();
        if (!rawUri.startsWith("file:")) {
            return;
        }
        URI uri = URI.create(rawUri);
        openUris.add(uri);
        engine.openDocument(uri, params.getTextDocument().getText());
        publishSyntaxDiagnosticsNow(uri);
        scheduleDiagnostics(uri, OPEN_SEMANTIC_DIAGNOSTIC_DELAY_MS);
    }

    @Override
    public void didChange(DidChangeTextDocumentParams params) {
        String rawUri = params.getTextDocument().getUri();
        if (!rawUri.startsWith("file:") || params.getContentChanges().isEmpty()) {
            return;
        }
        URI uri = URI.create(rawUri);
        engine.applyIncrementalChanges(uri, params.getContentChanges());
        scheduleDiagnostics(uri, DIAGNOSTIC_DEBOUNCE_MS);
    }

    @Override
    public void didClose(DidCloseTextDocumentParams params) {
        String rawUri = params.getTextDocument().getUri();
        if (!rawUri.startsWith("file:")) {
            return;
        }
        URI uri = URI.create(rawUri);
        openUris.remove(uri);
        ScheduledFuture<?> prev = pendingDiagnostics.remove(uri);
        if (prev != null) {
            prev.cancel(false);
        }
        engine.closeDocument(uri);
        LanguageClient c = this.client;
        if (c != null) {
            c.publishDiagnostics(new PublishDiagnosticsParams(rawUri, List.of()));
        }
    }

    public void handleFileDeleted(String rawUri) {
        if (rawUri == null || !rawUri.startsWith("file:")) {
            return;
        }
        try {
            URI uri = URI.create(rawUri);
            openUris.remove(uri);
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
        publishDiagnosticsNow(URI.create(rawUri));
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(
            DefinitionParams params
    ) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) {
                return Either.forRight(List.of());
            }
            return Either.forRight(engine.goToDefinitionLinks(URI.create(rawUri), params.getPosition()));
        });
    }

    @Override
    public CompletableFuture<List<? extends Location>> references(ReferenceParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) {
                return List.of();
            }
            boolean inc = params.getContext() != null && params.getContext().isIncludeDeclaration();
            return engine.references(URI.create(rawUri), params.getPosition(), inc);
        });
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> implementation(
            ImplementationParams params
    ) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) return Either.forLeft(List.of());
            return Either.forLeft(engine.implementation(URI.create(rawUri), params.getPosition()));
        });
    }

    @Override
    public CompletableFuture<Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior>> prepareRename(
            PrepareRenameParams params
    ) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) return null;
            Range r = engine.prepareRename(URI.create(rawUri), params.getPosition());
            return r != null ? Either3.forFirst(r) : null;
        });
    }

    @Override
    public CompletableFuture<WorkspaceEdit> rename(RenameParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) {
                return new WorkspaceEdit();
            }
            return engine.rename(URI.create(rawUri), params.getPosition(), params.getNewName());
        });
    }

    @Override
    public CompletableFuture<Hover> hover(HoverParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) {
                return null;
            }
            return engine.hover(URI.create(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completion(CompletionParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) {
                return Either.forLeft(List.of());
            }
            if (params.getContext() != null && "(".equals(params.getContext().getTriggerCharacter())) {
                return Either.forLeft(List.of());
            }
            return Either.forLeft(engine.complete(URI.create(rawUri), params.getPosition()));
        });
    }

    @Override
    public CompletableFuture<SignatureHelp> signatureHelp(SignatureHelpParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) {
                return new SignatureHelp(List.of(), 0, 0);
            }
            return engine.signatureHelp(URI.create(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> documentSymbol(
            DocumentSymbolParams params
    ) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) {
                return List.of();
            }
            return engine.documentSymbols(URI.create(rawUri));
        });
    }

    @Override
    public CompletableFuture<SemanticTokens> semanticTokensFull(SemanticTokensParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) {
                return new SemanticTokens(List.of());
            }
            return engine.semanticTokensFull(URI.create(rawUri));
        });
    }

    @Override
    public CompletableFuture<List<? extends TextEdit>> formatting(DocumentFormattingParams params) {
        return CompletableFuture.supplyAsync(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) {
                return List.of();
            }
            return engine.format(URI.create(rawUri), params.getOptions());
        });
    }

    @Override
    public CompletableFuture<List<? extends TextEdit>> rangeFormatting(DocumentRangeFormattingParams params) {
        return CompletableFuture.supplyAsync(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) return List.of();
            return engine.rangeFormat(URI.create(rawUri), params.getRange(), params.getOptions());
        });
    }

    @Override
    public CompletableFuture<List<InlayHint>> inlayHint(InlayHintParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) return List.of();
            return KotlinInlayHintProvider.provide(engine, URI.create(rawUri), params.getRange());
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
            if (!rawUri.startsWith("file:")) return List.of();
            return KotlinIdeaFeatures.documentHighlight(engine, URI.create(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<List<SelectionRange>> selectionRange(SelectionRangeParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) return List.of();
            return KotlinIdeaFeatures.selectionRange(engine, URI.create(rawUri), params.getPositions());
        });
    }

    @Override
    public CompletableFuture<List<FoldingRange>> foldingRange(FoldingRangeRequestParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) return List.of();
            return KotlinIdeaFeatures.foldingRange(engine, URI.create(rawUri));
        });
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> typeDefinition(
            TypeDefinitionParams params
    ) {
        return CompletableFuture.supplyAsync(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) return Either.forLeft(List.of());
            return Either.forLeft(KotlinIdeaFeatures.typeDefinition(engine, URI.create(rawUri), params.getPosition()));
        });
    }

    @Override
    public CompletableFuture<List<CallHierarchyItem>> prepareCallHierarchy(CallHierarchyPrepareParams params) {
        return CompletableFuture.supplyAsync(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) return List.of();
            return KotlinIdeaFeatures.prepareCallHierarchy(engine, URI.create(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<List<CallHierarchyIncomingCall>> callHierarchyIncomingCalls(
            CallHierarchyIncomingCallsParams params
    ) {
        return CompletableFuture.supplyAsync(() -> KotlinIdeaFeatures.incomingCalls(engine, params.getItem()));
    }

    @Override
    public CompletableFuture<List<CallHierarchyOutgoingCall>> callHierarchyOutgoingCalls(
            CallHierarchyOutgoingCallsParams params
    ) {
        return CompletableFuture.supplyAsync(() -> KotlinIdeaFeatures.outgoingCalls(engine, params.getItem()));
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> prepareTypeHierarchy(TypeHierarchyPrepareParams params) {
        return CompletableFuture.supplyAsync(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) return List.of();
            return KotlinIdeaFeatures.prepareTypeHierarchy(engine, URI.create(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> typeHierarchySupertypes(TypeHierarchySupertypesParams params) {
        return CompletableFuture.supplyAsync(() -> KotlinIdeaFeatures.supertypes(engine, params.getItem()));
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> typeHierarchySubtypes(TypeHierarchySubtypesParams params) {
        return CompletableFuture.supplyAsync(() -> KotlinIdeaFeatures.subtypes(engine, params.getItem()));
    }

    @Override
    public CompletableFuture<List<? extends CodeLens>> codeLens(CodeLensParams params) {
        return runCancelable(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!rawUri.startsWith("file:")) return List.of();
            return KotlinIdeaFeatures.codeLens(engine, URI.create(rawUri));
        });
    }

    public void recheckOpenDocuments() {
        for (URI uri : openUris) {
            publishDiagnosticsNow(uri);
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
            currentClient.publishDiagnostics(new PublishDiagnosticsParams(uri.toString(), List.of()));
        }
    }

    private void scheduleDiagnostics(URI uri, long delayMs) {
        ScheduledFuture<?> prev = pendingDiagnostics.get(uri);
        if (prev != null) {
            prev.cancel(false);
        }
        ScheduledFuture<?> next = diagScheduler.schedule(() -> publishDiagnosticsSync(uri),
                delayMs, TimeUnit.MILLISECONDS);
        pendingDiagnostics.put(uri, next);
    }

    private void publishDiagnosticsNow(URI uri) {
        CompletableFuture.runAsync(() -> publishDiagnosticsSync(uri));
    }

    private void publishSyntaxDiagnosticsNow(URI uri) {
        if (engine.isSyncInProgress()) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            if (engine.isSyncInProgress()) {
                return;
            }
            LanguageClient currentClient = this.client;
            if (currentClient != null) {
                currentClient.publishDiagnostics(
                        new PublishDiagnosticsParams(uri.toString(), engine.diagnoseSyntax(uri))
                );
            }
        });
    }

    private void publishDiagnosticsSync(URI uri) {
        LanguageClient c = this.client;
        if (c == null || !openUris.contains(uri)) {
            return;
        }
        List<Diagnostic> diags = engine.diagnose(uri);
        if (!openUris.contains(uri)) {
            return;
        }
        c.publishDiagnostics(new PublishDiagnosticsParams(uri.toString(), diags));
    }
}
