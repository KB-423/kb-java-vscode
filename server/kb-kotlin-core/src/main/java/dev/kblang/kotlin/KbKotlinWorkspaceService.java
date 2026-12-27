package dev.kblang.kotlin;

import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.WorkspaceService;

import java.util.List;
import java.util.concurrent.CompletableFuture;

public class KbKotlinWorkspaceService implements WorkspaceService {
    private final KotlinCompilerEngine engine;
    private final KbKotlinTextDocumentService textDocumentService;

    public KbKotlinWorkspaceService(
            KotlinCompilerEngine engine,
            KbKotlinTextDocumentService textDocumentService
    ) {
        this.engine = engine;
        this.textDocumentService = textDocumentService;
    }

    @Override
    public CompletableFuture<Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>>> symbol(
            WorkspaceSymbolParams params
    ) {
        return CompletableFuture.supplyAsync(() -> {
            String query = params != null ? params.getQuery() : "";
            return Either.forLeft(engine.workspaceSymbols(query));
        });
    }

    @Override
    public void didChangeConfiguration(DidChangeConfigurationParams params) {
    }

    @Override
    public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
        if (params != null && params.getChanges() != null) {
            for (org.eclipse.lsp4j.FileEvent change : params.getChanges()) {
                if (change != null && change.getType() == org.eclipse.lsp4j.FileChangeType.Deleted) {
                    textDocumentService.handleFileDeleted(change.getUri());
                }
            }
            engine.handleWatchedFilesChanged(params.getChanges());
        }
        textDocumentService.recheckOpenDocuments();
    }
}
