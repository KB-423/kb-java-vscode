package dev.kblang.semantic;

import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.WorkspaceService;

import java.util.List;
import java.util.concurrent.CompletableFuture;

public class KbJavaWorkspaceService implements WorkspaceService {
    private final JavaCompilerEngine compilerEngine;
    private final KbJavaTextDocumentService textDocumentService;

    public KbJavaWorkspaceService(
            JavaCompilerEngine compilerEngine,
            KbJavaTextDocumentService textDocumentService
    ) {
        this.compilerEngine = compilerEngine;
        this.textDocumentService = textDocumentService;
    }

    @Override
    public CompletableFuture<Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>>> symbol(
            WorkspaceSymbolParams params
    ) {
        return CompletableFuture.supplyAsync(() -> {
            String query = params != null ? params.getQuery() : "";
            return Either.forLeft(compilerEngine.workspaceSymbols(query));
        });
    }

    @Override
    public void didChangeConfiguration(DidChangeConfigurationParams params) {
    }

    @Override
    public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
        if (params != null && params.getChanges() != null && !params.getChanges().isEmpty()) {
            compilerEngine.getGlobalClassIndex().reindexWorkspaceAsync(compilerEngine.getWorkspaceIndex());
            textDocumentService.recheckOpenDocuments();
        }
    }
}
