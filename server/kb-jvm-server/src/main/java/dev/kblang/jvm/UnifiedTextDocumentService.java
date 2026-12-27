package dev.kblang.jvm;

import dev.kblang.api.plugin.CrossLanguageSymbol;
import dev.kblang.api.plugin.LanguagePlugin;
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
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import org.eclipse.lsp4j.services.TextDocumentService;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Routes LSP {@link TextDocumentService} calls by document URI / languageId to the owning
 * Java or Kotlin {@link LanguagePlugin}, updating {@link InMemoryDocumentStore} first so
 * cross-language plugins observe unsaved edits in real time.
 */
public final class UnifiedTextDocumentService implements TextDocumentService {

    private final InMemoryDocumentStore documentStore;
    private final PluginRegistry registry;

    public UnifiedTextDocumentService(InMemoryDocumentStore documentStore, PluginRegistry registry) {
        this.documentStore = documentStore;
        this.registry = registry;
    }

    @Override
    public void didOpen(DidOpenTextDocumentParams params) {
        if (params == null || params.getTextDocument() == null) return;
        String rawUri = params.getTextDocument().getUri();
        String langId = params.getTextDocument().getLanguageId();
        Optional<LanguagePlugin> plugin = registry.resolveForLanguageId(langId);
        if (plugin.isEmpty()) {
            plugin = registry.resolveForUri(rawUri);
        }
        try {
            documentStore.open(URI.create(rawUri), langId, params.getTextDocument().getText());
        } catch (IllegalArgumentException ignored) {
        }
        plugin.ifPresent(p -> p.languageServer().getTextDocumentService().didOpen(params));
    }

    @Override
    public void didChange(DidChangeTextDocumentParams params) {
        if (params == null || params.getTextDocument() == null) return;
        String rawUri = params.getTextDocument().getUri();
        try {
            documentStore.applyChanges(URI.create(rawUri), params.getContentChanges());
        } catch (IllegalArgumentException ignored) {
        }
        registry.resolveForUri(rawUri)
                .ifPresent(p -> p.languageServer().getTextDocumentService().didChange(params));
    }

    @Override
    public void didClose(DidCloseTextDocumentParams params) {
        if (params == null || params.getTextDocument() == null) return;
        String rawUri = params.getTextDocument().getUri();
        Optional<LanguagePlugin> plugin = registry.resolveForUri(rawUri);
        try {
            documentStore.close(URI.create(rawUri));
        } catch (IllegalArgumentException ignored) {
        }
        plugin.ifPresent(p -> p.languageServer().getTextDocumentService().didClose(params));
    }

    @Override
    public void didSave(DidSaveTextDocumentParams params) {
        if (params == null || params.getTextDocument() == null) return;
        registry.resolveForUri(params.getTextDocument().getUri())
                .ifPresent(p -> p.languageServer().getTextDocumentService().didSave(params));
    }

    private <T> CompletableFuture<T> route(
            String rawUri,
            Function<TextDocumentService, CompletableFuture<T>> call,
            T fallback
    ) {
        Optional<LanguagePlugin> plugin = registry.resolveForUri(rawUri);
        if (plugin.isEmpty()) {
            return CompletableFuture.completedFuture(fallback);
        }
        try {
            return call.apply(plugin.get().languageServer().getTextDocumentService());
        } catch (Exception e) {
            System.err.println("[kb-jvm-server] Routed call failed for " + rawUri + ": " + e.getMessage());
            return CompletableFuture.completedFuture(fallback);
        }
    }

    private static String extractUri(org.eclipse.lsp4j.TextDocumentIdentifier id) {
        return id != null ? id.getUri() : null;
    }

    @Override
    public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completion(CompletionParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.completion(params), Either.forLeft(List.of()));
    }

    @Override
    public CompletableFuture<Hover> hover(HoverParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.hover(params), null);
    }

    @Override
    public CompletableFuture<SignatureHelp> signatureHelp(SignatureHelpParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.signatureHelp(params), new SignatureHelp(List.of(), 0, 0));
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(DefinitionParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.definition(params), Either.forRight(List.of()));
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> typeDefinition(TypeDefinitionParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.typeDefinition(params), Either.forLeft(List.of()));
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> implementation(ImplementationParams params) {
        String rawUri = params != null ? extractUri(params.getTextDocument()) : null;
        if (rawUri == null) {
            return CompletableFuture.completedFuture(Either.forLeft(List.of()));
        }
        Optional<LanguagePlugin> originOpt = registry.resolveForUri(rawUri);
        if (originOpt.isEmpty()) {
            return CompletableFuture.completedFuture(Either.forLeft(List.of()));
        }
        LanguagePlugin origin = originOpt.get();
        CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> primaryFuture;
        try {
            primaryFuture = origin.languageServer().getTextDocumentService().implementation(params);
        } catch (Exception e) {
            return CompletableFuture.completedFuture(Either.forLeft(List.of()));
        }
        if (primaryFuture == null) {
            return CompletableFuture.completedFuture(Either.forLeft(List.of()));
        }
        return primaryFuture.exceptionally(err -> Either.forLeft(List.of())).thenApply(res -> {
            if (!registry.hasMixedLanguageWorkspace()) {
                return res;
            }
            Optional<CrossLanguageSymbol> symOpt = safeResolveSymbol(origin, rawUri, params.getPosition());
            if (symOpt.isEmpty()) {
                return res;
            }
            CrossLanguageSymbol sym = symOpt.get();
            List<Location> extra = registry.findCrossLanguageImplementations(origin.id(), sym.fqn(), sym.memberName());
            if (extra.isEmpty()) {
                return res;
            }
            List<Location> merged = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            if (res != null && res.isLeft() && res.getLeft() != null) {
                for (Location loc : res.getLeft()) {
                    if (loc != null && loc.getUri() != null && loc.getRange() != null && seen.add(locKey(loc))) {
                        merged.add(loc);
                    }
                }
            } else if (res != null && res.isRight() && res.getRight() != null) {
                for (LocationLink link : res.getRight()) {
                    if (link != null && link.getTargetUri() != null) {
                        Range r = link.getTargetSelectionRange() != null ? link.getTargetSelectionRange() : link.getTargetRange();
                        if (r != null) {
                            Location loc = new Location(link.getTargetUri(), r);
                            if (seen.add(locKey(loc))) {
                                merged.add(loc);
                            }
                        }
                    }
                }
            }
            for (Location loc : extra) {
                if (loc != null && loc.getUri() != null && loc.getRange() != null && seen.add(locKey(loc))) {
                    merged.add(loc);
                }
            }
            return Either.forLeft(merged);
        });
    }

    @Override
    public CompletableFuture<List<? extends Location>> references(ReferenceParams params) {
        String rawUri = params != null ? extractUri(params.getTextDocument()) : null;
        if (rawUri == null) {
            return CompletableFuture.completedFuture(List.of());
        }
        Optional<LanguagePlugin> originOpt = registry.resolveForUri(rawUri);
        if (originOpt.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }
        LanguagePlugin origin = originOpt.get();
        boolean includeDecl = params.getContext() != null && params.getContext().isIncludeDeclaration();
        CompletableFuture<List<? extends Location>> primaryFuture;
        try {
            primaryFuture = origin.languageServer().getTextDocumentService().references(params);
        } catch (Exception e) {
            return CompletableFuture.completedFuture(List.of());
        }
        if (primaryFuture == null) {
            return CompletableFuture.completedFuture(List.of());
        }
        return primaryFuture.exceptionally(err -> List.of()).thenApply(primary -> {
            if (!registry.hasMixedLanguageWorkspace()) {
                return primary != null ? primary : List.of();
            }
            Optional<CrossLanguageSymbol> symOpt = safeResolveSymbol(origin, rawUri, params.getPosition());
            if (symOpt.isEmpty()) {
                return primary != null ? primary : List.of();
            }
            CrossLanguageSymbol sym = symOpt.get();
            List<Location> extra = registry.findCrossLanguageReferences(origin.id(), sym.fqn(), sym.memberName(), includeDecl);
            if (extra.isEmpty()) {
                return primary != null ? primary : List.of();
            }
            List<Location> merged = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            if (primary != null) {
                for (Location loc : primary) {
                    if (loc != null && loc.getUri() != null && loc.getRange() != null && seen.add(locKey(loc))) {
                        merged.add(loc);
                    }
                }
            }
            for (Location loc : extra) {
                if (loc != null && loc.getUri() != null && loc.getRange() != null && seen.add(locKey(loc))) {
                    merged.add(loc);
                }
            }
            return merged;
        });
    }

    @Override
    public CompletableFuture<List<? extends DocumentHighlight>> documentHighlight(DocumentHighlightParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.documentHighlight(params), List.of());
    }

    @Override
    public CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> documentSymbol(DocumentSymbolParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.documentSymbol(params), List.of());
    }

    @Override
    public CompletableFuture<List<Either<Command, CodeAction>>> codeAction(CodeActionParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.codeAction(params), List.of());
    }

    @Override
    public CompletableFuture<List<? extends CodeLens>> codeLens(CodeLensParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.codeLens(params), List.of());
    }

    @Override
    public CompletableFuture<List<? extends TextEdit>> formatting(DocumentFormattingParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.formatting(params), List.of());
    }

    @Override
    public CompletableFuture<List<? extends TextEdit>> rangeFormatting(DocumentRangeFormattingParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.rangeFormatting(params), List.of());
    }

    @Override
    public CompletableFuture<Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior>> prepareRename(PrepareRenameParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.prepareRename(params), null);
    }

    @Override
    public CompletableFuture<WorkspaceEdit> rename(RenameParams params) {
        String rawUri = params != null ? extractUri(params.getTextDocument()) : null;
        if (rawUri == null) {
            return CompletableFuture.completedFuture(new WorkspaceEdit());
        }
        Optional<LanguagePlugin> originOpt = registry.resolveForUri(rawUri);
        if (originOpt.isEmpty()) {
            return CompletableFuture.completedFuture(new WorkspaceEdit());
        }
        LanguagePlugin origin = originOpt.get();
        CompletableFuture<WorkspaceEdit> primaryFuture;
        try {
            primaryFuture = origin.languageServer().getTextDocumentService().rename(params);
        } catch (Exception e) {
            return CompletableFuture.completedFuture(new WorkspaceEdit());
        }
        if (primaryFuture == null) {
            return CompletableFuture.completedFuture(new WorkspaceEdit());
        }
        return primaryFuture.exceptionally(err -> new WorkspaceEdit()).thenApply(edit -> {
            if (!registry.hasMixedLanguageWorkspace()) {
                return edit != null ? edit : new WorkspaceEdit();
            }
            Optional<CrossLanguageSymbol> symOpt = safeResolveSymbol(origin, rawUri, params.getPosition());
            if (symOpt.isEmpty()) {
                return edit != null ? edit : new WorkspaceEdit();
            }
            CrossLanguageSymbol sym = symOpt.get();
            List<Location> extra = registry.findCrossLanguageReferences(origin.id(), sym.fqn(), sym.memberName(), true);
            if (extra.isEmpty()) {
                return edit != null ? edit : new WorkspaceEdit();
            }
            WorkspaceEdit result = edit != null ? edit : new WorkspaceEdit();
            if (result.getDocumentChanges() != null && !result.getDocumentChanges().isEmpty()) {
                Map<String, List<TextEdit>> extraByUri = new LinkedHashMap<>();
                for (Location loc : extra) {
                    List<TextEdit> list = extraByUri.computeIfAbsent(loc.getUri(), k -> new ArrayList<>());
                    boolean duplicate = list.stream().anyMatch(te ->
                            te.getRange() != null
                                    && te.getRange().getStart().getLine() == loc.getRange().getStart().getLine()
                                    && te.getRange().getStart().getCharacter() == loc.getRange().getStart().getCharacter()
                    );
                    if (!duplicate) {
                        list.add(new TextEdit(loc.getRange(), params.getNewName()));
                    }
                }
                List<Either<org.eclipse.lsp4j.TextDocumentEdit, org.eclipse.lsp4j.ResourceOperation>> docChanges =
                        new ArrayList<>(result.getDocumentChanges());
                for (Map.Entry<String, List<TextEdit>> e : extraByUri.entrySet()) {
                    docChanges.add(Either.forLeft(new org.eclipse.lsp4j.TextDocumentEdit(
                            new org.eclipse.lsp4j.VersionedTextDocumentIdentifier(e.getKey(), null),
                            e.getValue()
                    )));
                }
                result.setDocumentChanges(docChanges);
                return result;
            }
            Map<String, List<TextEdit>> changes = result.getChanges() != null
                    ? new LinkedHashMap<>(result.getChanges())
                    : new LinkedHashMap<>();
            for (Location loc : extra) {
                List<TextEdit> list = new ArrayList<>(changes.getOrDefault(loc.getUri(), List.of()));
                boolean duplicate = list.stream().anyMatch(te ->
                        te.getRange() != null
                                && te.getRange().getStart().getLine() == loc.getRange().getStart().getLine()
                                && te.getRange().getStart().getCharacter() == loc.getRange().getStart().getCharacter()
                );
                if (!duplicate) {
                    list.add(new TextEdit(loc.getRange(), params.getNewName()));
                }
                changes.put(loc.getUri(), list);
            }
            result.setChanges(changes);
            return result;
        });
    }

    private static Optional<CrossLanguageSymbol> safeResolveSymbol(
            LanguagePlugin plugin,
            String rawUri,
            org.eclipse.lsp4j.Position position
    ) {
        if (rawUri == null || position == null) {
            return Optional.empty();
        }
        try {
            return plugin.resolveSymbolKey(URI.create(rawUri), position);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static String locKey(Location loc) {
        if (loc == null || loc.getUri() == null || loc.getRange() == null || loc.getRange().getStart() == null) {
            return "";
        }
        return loc.getUri() + ":" + loc.getRange().getStart().getLine() + ":" + loc.getRange().getStart().getCharacter();
    }

    @Override
    public CompletableFuture<SemanticTokens> semanticTokensFull(SemanticTokensParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.semanticTokensFull(params), new SemanticTokens(List.of()));
    }

    @Override
    public CompletableFuture<List<InlayHint>> inlayHint(InlayHintParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.inlayHint(params), List.of());
    }

    @Override
    public CompletableFuture<List<FoldingRange>> foldingRange(FoldingRangeRequestParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.foldingRange(params), List.of());
    }

    @Override
    public CompletableFuture<List<SelectionRange>> selectionRange(SelectionRangeParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.selectionRange(params), List.of());
    }

    @Override
    public CompletableFuture<List<CallHierarchyItem>> prepareCallHierarchy(CallHierarchyPrepareParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.prepareCallHierarchy(params), List.of());
    }

    @Override
    public CompletableFuture<List<CallHierarchyIncomingCall>> callHierarchyIncomingCalls(CallHierarchyIncomingCallsParams params) {
        String uri = params != null && params.getItem() != null ? params.getItem().getUri() : null;
        return route(uri, s -> s.callHierarchyIncomingCalls(params), List.of());
    }

    @Override
    public CompletableFuture<List<CallHierarchyOutgoingCall>> callHierarchyOutgoingCalls(CallHierarchyOutgoingCallsParams params) {
        String uri = params != null && params.getItem() != null ? params.getItem().getUri() : null;
        return route(uri, s -> s.callHierarchyOutgoingCalls(params), List.of());
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> prepareTypeHierarchy(TypeHierarchyPrepareParams params) {
        return route(params != null ? extractUri(params.getTextDocument()) : null, s -> s.prepareTypeHierarchy(params), List.of());
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> typeHierarchySupertypes(TypeHierarchySupertypesParams params) {
        String uri = params != null && params.getItem() != null ? params.getItem().getUri() : null;
        return route(uri, s -> s.typeHierarchySupertypes(params), List.of());
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> typeHierarchySubtypes(TypeHierarchySubtypesParams params) {
        String uri = params != null && params.getItem() != null ? params.getItem().getUri() : null;
        return route(uri, s -> s.typeHierarchySubtypes(params), List.of());
    }
}
