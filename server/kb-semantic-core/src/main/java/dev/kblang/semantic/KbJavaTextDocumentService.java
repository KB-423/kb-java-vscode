package dev.kblang.semantic;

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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

public class KbJavaTextDocumentService implements TextDocumentService {
    private static final long DIAGNOSTIC_DEBOUNCE_MS = 180;

    private final JavaCompilerEngine compilerEngine;
    private final Set<URI> openUris = ConcurrentHashMap.newKeySet();
    private final Map<URI, String> openRawUris = new ConcurrentHashMap<>();
    private final Map<URI, ScheduledFuture<?>> pendingDiagnostics = new ConcurrentHashMap<>();
    private final ScheduledExecutorService diagScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "kb-java-diag-debounce");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService interactiveExecutor = createPool("kb-java-interactive",
            Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors())));
    private final ExecutorService backgroundExecutor = createPool("kb-java-background",
            Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors())));
    private volatile LanguageClient client;

    private static ExecutorService createPool(String prefix, int threads) {
        AtomicInteger seq = new AtomicInteger(1);
        return Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, prefix + "-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    public void shutdown() {
        diagScheduler.shutdownNow();
        interactiveExecutor.shutdownNow();
        backgroundExecutor.shutdownNow();
    }

    private <T> CompletableFuture<T> runInteractive(Supplier<T> action) {
        return CompletableFutures.computeAsync(interactiveExecutor, cancelChecker -> {
            cancelChecker.checkCanceled();
            return action.get();
        });
    }

    private <T> CompletableFuture<T> runBackground(Supplier<T> action) {
        return CompletableFutures.computeAsync(backgroundExecutor, cancelChecker -> {
            cancelChecker.checkCanceled();
            return action.get();
        });
    }

    public KbJavaTextDocumentService(JavaCompilerEngine compilerEngine) {
        this.compilerEngine = compilerEngine;
    }

    public void setClient(LanguageClient client) {
        this.client = client;
    }

    private static boolean isVirtualUri(String rawUri) {
        return rawUri != null && (rawUri.startsWith(JarSourceResolver.SCHEME + ":")
                || rawUri.startsWith(JarSourceResolver.CLASS_SCHEME + ":"));
    }

    private static boolean isEditableUri(String rawUri) {
        return JavaCompilerEngine.isEditableUri(rawUri);
    }

    private static boolean isSupportedUri(String rawUri) {
        return isEditableUri(rawUri) || isVirtualUri(rawUri);
    }

    private static URI resolveUri(String rawUri) {
        return JavaCompilerEngine.resolveAnalysisUri(rawUri);
    }

    private String remapOutboundUri(String uriStr) {
        if (uriStr == null || openRawUris.isEmpty()) {
            return uriStr;
        }
        try {
            URI norm = normalizeFileUri(URI.create(uriStr));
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
        if (edit == null || openRawUris.isEmpty()) {
            return edit;
        }
        if (edit.getChanges() != null && !edit.getChanges().isEmpty()) {
            Map<String, List<TextEdit>> remapped = new java.util.LinkedHashMap<>();
            for (Map.Entry<String, List<TextEdit>> entry : edit.getChanges().entrySet()) {
                remapped.put(remapOutboundUri(entry.getKey()), entry.getValue());
            }
            edit.setChanges(remapped);
        }
        if (edit.getDocumentChanges() != null && !edit.getDocumentChanges().isEmpty()) {
            for (Either<org.eclipse.lsp4j.TextDocumentEdit, org.eclipse.lsp4j.ResourceOperation> item : edit.getDocumentChanges()) {
                if (item == null) {
                    continue;
                }
                if (item.isLeft() && item.getLeft() != null && item.getLeft().getTextDocument() != null) {
                    var td = item.getLeft().getTextDocument();
                    td.setUri(remapOutboundUri(td.getUri()));
                } else if (item.isRight() && item.getRight() != null) {
                    org.eclipse.lsp4j.ResourceOperation op = item.getRight();
                    if (op instanceof org.eclipse.lsp4j.RenameFile rf) {
                        rf.setOldUri(remapOutboundUri(rf.getOldUri()));
                        rf.setNewUri(remapOutboundUri(rf.getNewUri()));
                    } else if (op instanceof org.eclipse.lsp4j.CreateFile cf) {
                        cf.setUri(remapOutboundUri(cf.getUri()));
                    } else if (op instanceof org.eclipse.lsp4j.DeleteFile df) {
                        df.setUri(remapOutboundUri(df.getUri()));
                    }
                }
            }
        }
        return edit;
    }

    @Override
    public void didOpen(DidOpenTextDocumentParams params) {
        String rawUri = params.getTextDocument().getUri();
        if (isVirtualUri(rawUri)) {
            compilerEngine.openVirtualDocument(URI.create(rawUri), params.getTextDocument().getText());
            return;
        }
        if (!isEditableUri(rawUri)) {
            return;
        }
        URI normalized = resolveUri(rawUri);
        openUris.add(normalized);
        openRawUris.put(normalized, rawUri);
        compilerEngine.openDocument(normalized, params.getTextDocument().getText());
        publishDiagnosticsNow(normalized);
    }

    @Override
    public void didChange(DidChangeTextDocumentParams params) {
        if (params == null || params.getTextDocument() == null) {
            return;
        }
        String rawUri = params.getTextDocument().getUri();
        if (rawUri == null || !isEditableUri(rawUri) || params.getContentChanges() == null || params.getContentChanges().isEmpty()) {
            return;
        }
        URI normalized = resolveUri(rawUri);
        openUris.add(normalized);
        openRawUris.put(normalized, rawUri);
        compilerEngine.applyIncrementalChanges(normalized, params.getContentChanges());
        scheduleDiagnostics(normalized);
    }

    @Override
    public void didClose(DidCloseTextDocumentParams params) {
        if (params == null || params.getTextDocument() == null) {
            return;
        }
        String rawUri = params.getTextDocument().getUri();
        if (rawUri == null) {
            return;
        }
        if (isVirtualUri(rawUri)) {
            compilerEngine.closeVirtualDocument(URI.create(rawUri));
            return;
        }
        if (!isEditableUri(rawUri)) {
            return;
        }
        URI normalized = resolveUri(rawUri);
        openUris.remove(normalized);
        String prevRaw = openRawUris.remove(normalized);
        ScheduledFuture<?> prev = pendingDiagnostics.remove(normalized);
        if (prev != null) {
            prev.cancel(false);
        }
        compilerEngine.closeDocument(normalized);
        clearDiagnosticsForUri(prevRaw != null ? prevRaw : rawUri, normalized);
    }

    @Override
    public void didSave(DidSaveTextDocumentParams params) {
        String rawUri = params.getTextDocument().getUri();
        if (!rawUri.startsWith("file:")) {
            return;
        }
        URI normalized = normalizeFileUri(URI.create(rawUri));
        compilerEngine.invalidateSessionCache();
        publishDiagnosticsNow(normalized);
        for (URI other : openUris) {
            if (!other.equals(normalized)) {
                publishDiagnosticsNow(other);
            }
        }
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(
            DefinitionParams params
    ) {
        return runInteractive(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isSupportedUri(rawUri)) {
                return Either.forRight(List.of());
            }
            return Either.forRight(remapLocationLinks(
                    compilerEngine.goToDefinitionLinks(resolveUri(rawUri), params.getPosition())
            ));
        });
    }

    @Override
    public CompletableFuture<List<? extends Location>> references(ReferenceParams params) {
        return runBackground(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return List.of();
            }
            boolean includeDecl = params.getContext() != null && params.getContext().isIncludeDeclaration();
            return remapLocations(compilerEngine.references(resolveUri(rawUri), params.getPosition(), includeDecl));
        });
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> implementation(
            ImplementationParams params
    ) {
        return runBackground(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return Either.forLeft(List.of());
            }
            return Either.forLeft(remapLocations(compilerEngine.implementation(resolveUri(rawUri), params.getPosition())));
        });
    }

    @Override
    public CompletableFuture<Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior>> prepareRename(
            PrepareRenameParams params
    ) {
        return runInteractive(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return null;
            }
            Range range = compilerEngine.prepareRename(resolveUri(rawUri), params.getPosition());
            return range != null ? Either3.forFirst(range) : null;
        });
    }

    @Override
    public CompletableFuture<WorkspaceEdit> rename(RenameParams params) {
        return runBackground(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return new WorkspaceEdit();
            }
            return remapWorkspaceEdit(compilerEngine.rename(resolveUri(rawUri), params.getPosition(), params.getNewName()));
        });
    }

    @Override
    public CompletableFuture<Hover> hover(HoverParams params) {
        return runInteractive(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isSupportedUri(rawUri)) {
                return null;
            }
            return compilerEngine.hover(resolveUri(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<SignatureHelp> signatureHelp(SignatureHelpParams params) {
        return runInteractive(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return new SignatureHelp(List.of(), 0, 0);
            }
            return compilerEngine.signatureHelp(resolveUri(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completion(CompletionParams params) {
        return runInteractive(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return Either.forLeft(List.of());
            }
            // Marking the list incomplete makes VS Code ask again after each identifier character. The
            // server can therefore rank fuzzy members and return exact replacement ranges.
            boolean openParenTrigger = params.getContext() != null
                    && "(".equals(params.getContext().getTriggerCharacter());
            List<CompletionItem> items = compilerEngine.complete(
                    resolveUri(rawUri), params.getPosition(), openParenTrigger);
            return Either.forRight(new CompletionList(true, items));
        });
    }

    @Override
    public CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> documentSymbol(
            DocumentSymbolParams params
    ) {
        return runBackground(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isSupportedUri(rawUri)) {
                return List.of();
            }
            return compilerEngine.documentSymbols(resolveUri(rawUri));
        });
    }

    @Override
    public CompletableFuture<List<? extends TextEdit>> formatting(DocumentFormattingParams params) {
        return runBackground(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return List.of();
            }
            return compilerEngine.format(resolveUri(rawUri), params.getOptions());
        });
    }

    @Override
    public CompletableFuture<List<? extends TextEdit>> rangeFormatting(DocumentRangeFormattingParams params) {
        return runBackground(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return List.of();
            }
            return compilerEngine.rangeFormat(resolveUri(rawUri), params.getRange(), params.getOptions());
        });
    }

    @Override
    public CompletableFuture<SemanticTokens> semanticTokensFull(SemanticTokensParams params) {
        return runBackground(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isSupportedUri(rawUri)) {
                return new SemanticTokens(List.of());
            }
            return compilerEngine.semanticTokensFull(resolveUri(rawUri));
        });
    }

    @Override
    public CompletableFuture<List<InlayHint>> inlayHint(InlayHintParams params) {
        return runBackground(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) {
                return List.of();
            }
            return InlayHintProvider.provide(compilerEngine, resolveUri(rawUri), params.getRange());
        });
    }

    @Override
    public CompletableFuture<List<Either<Command, CodeAction>>> codeAction(CodeActionParams params) {
        return runInteractive(() -> CodeActionProvider.provide(compilerEngine, params));
    }

    @Override
    public CompletableFuture<List<? extends DocumentHighlight>> documentHighlight(DocumentHighlightParams params) {
        return runInteractive(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isSupportedUri(rawUri)) return List.of();
            return JavaIdeaFeatures.documentHighlight(compilerEngine, resolveUri(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<List<SelectionRange>> selectionRange(SelectionRangeParams params) {
        return runInteractive(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isSupportedUri(rawUri)) return List.of();
            return JavaIdeaFeatures.selectionRange(compilerEngine, resolveUri(rawUri), params.getPositions());
        });
    }

    @Override
    public CompletableFuture<List<FoldingRange>> foldingRange(FoldingRangeRequestParams params) {
        return runBackground(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isSupportedUri(rawUri)) return List.of();
            return JavaIdeaFeatures.foldingRange(compilerEngine, resolveUri(rawUri));
        });
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> typeDefinition(
            TypeDefinitionParams params
    ) {
        return runInteractive(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isSupportedUri(rawUri)) return Either.forLeft(List.of());
            return Either.forLeft(remapLocations(
                    JavaIdeaFeatures.typeDefinition(compilerEngine, resolveUri(rawUri), params.getPosition())
            ));
        });
    }

    @Override
    public CompletableFuture<List<CallHierarchyItem>> prepareCallHierarchy(CallHierarchyPrepareParams params) {
        return runBackground(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return List.of();
            return JavaIdeaFeatures.prepareCallHierarchy(compilerEngine, resolveUri(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<List<CallHierarchyIncomingCall>> callHierarchyIncomingCalls(
            CallHierarchyIncomingCallsParams params
    ) {
        return runBackground(() -> JavaIdeaFeatures.incomingCalls(compilerEngine, params.getItem()));
    }

    @Override
    public CompletableFuture<List<CallHierarchyOutgoingCall>> callHierarchyOutgoingCalls(
            CallHierarchyOutgoingCallsParams params
    ) {
        return runBackground(() -> JavaIdeaFeatures.outgoingCalls(compilerEngine, params.getItem()));
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> prepareTypeHierarchy(TypeHierarchyPrepareParams params) {
        return runBackground(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return List.of();
            return JavaIdeaFeatures.prepareTypeHierarchy(compilerEngine, resolveUri(rawUri), params.getPosition());
        });
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> typeHierarchySupertypes(TypeHierarchySupertypesParams params) {
        return runBackground(() -> JavaIdeaFeatures.supertypes(compilerEngine, params.getItem()));
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> typeHierarchySubtypes(TypeHierarchySubtypesParams params) {
        return runBackground(() -> JavaIdeaFeatures.subtypes(compilerEngine, params.getItem()));
    }

    @Override
    public CompletableFuture<List<? extends CodeLens>> codeLens(CodeLensParams params) {
        return runBackground(() -> {
            String rawUri = params.getTextDocument().getUri();
            if (!isEditableUri(rawUri)) return List.of();
            return JavaIdeaFeatures.codeLens(compilerEngine, resolveUri(rawUri));
        });
    }

    public void clearOpenDiagnostics() {
        for (ScheduledFuture<?> future : pendingDiagnostics.values()) {
            future.cancel(false);
        }
        pendingDiagnostics.clear();
        LanguageClient c = this.client;
        if (c == null) {
            return;
        }
        for (URI uri : openUris) {
            clearDiagnosticsForUri(openRawUris.get(uri), uri);
        }
    }

    public void handleFileDeleted(String rawUri) {
        if (rawUri == null || !rawUri.startsWith("file:")) {
            return;
        }
        try {
            URI uri = URI.create(rawUri);
            URI normalized = normalizeFileUri(uri);
            openUris.remove(normalized);
            String prevRaw = openRawUris.remove(normalized);
            ScheduledFuture<?> prev = pendingDiagnostics.remove(normalized);
            if (prev != null) {
                prev.cancel(false);
            }
            compilerEngine.closeDocument(uri);
            clearDiagnosticsForUri(prevRaw != null ? prevRaw : rawUri, normalized);
        } catch (IllegalArgumentException ignored) {
        }
    }

    private void clearDiagnosticsForUri(String rawUri, URI normalizedUri) {
        LanguageClient c = this.client;
        if (c == null) {
            return;
        }
        String normStr = normalizedUri != null ? normalizedUri.toString() : null;
        if (rawUri != null && !rawUri.isBlank()) {
            c.publishDiagnostics(new PublishDiagnosticsParams(rawUri, List.of()));
        }
        if (normStr != null && !normStr.equals(rawUri)) {
            c.publishDiagnostics(new PublishDiagnosticsParams(normStr, List.of()));
        }
    }

    private static URI normalizeFileUri(URI uri) {
        try {
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                return java.nio.file.Path.of(uri).toAbsolutePath().normalize().toUri();
            }
        } catch (Exception ignored) {
        }
        return uri;
    }

    public void recheckOpenDocuments() {
        for (URI uri : openUris) {
            publishDiagnosticsNow(uri);
        }
        LanguageClient c = this.client;
        if (c != null) {
            try {
                c.refreshSemanticTokens().exceptionally(ex -> null);
            } catch (Exception ignored) {
            }
            try {
                c.refreshInlayHints().exceptionally(ex -> null);
            } catch (Exception ignored) {
            }
            try {
                c.refreshCodeLenses().exceptionally(ex -> null);
            } catch (Exception ignored) {
            }
        }
    }

    private final Map<URI, java.util.concurrent.atomic.AtomicLong> diagGenerations = new ConcurrentHashMap<>();

    private long nextDiagGeneration(URI uri) {
        return diagGenerations.computeIfAbsent(uri, k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
    }

    private void scheduleDiagnostics(URI uri) {
        long gen = nextDiagGeneration(uri);
        ScheduledFuture<?> prev = pendingDiagnostics.get(uri);
        if (prev != null) {
            prev.cancel(false);
        }
        ScheduledFuture<?> next = diagScheduler.schedule(
                () -> CompletableFuture.runAsync(() -> publishDiagnosticsSync(uri, gen), backgroundExecutor),
                DIAGNOSTIC_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        pendingDiagnostics.put(uri, next);
    }

    private void publishDiagnosticsNow(URI uri) {
        long gen = nextDiagGeneration(uri);
        ScheduledFuture<?> prev = pendingDiagnostics.remove(uri);
        if (prev != null) {
            prev.cancel(false);
        }
        CompletableFuture.runAsync(() -> publishDiagnosticsSync(uri, gen), backgroundExecutor);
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
        Map<URI, List<Diagnostic>> diagMap = compilerEngine.diagnose(uri);
        if (!openUris.contains(uri)) {
            return;
        }
        if (currentGen != null && currentGen.get() != expectedGen) {
            return;
        }
        for (Map.Entry<URI, List<Diagnostic>> entry : diagMap.entrySet()) {
            String targetUri = openRawUris.getOrDefault(entry.getKey(), entry.getKey().toString());
            c.publishDiagnostics(new PublishDiagnosticsParams(targetUri, entry.getValue()));
        }
    }
}
