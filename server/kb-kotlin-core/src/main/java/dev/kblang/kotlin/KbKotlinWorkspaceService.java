package dev.kblang.kotlin;

import com.google.gson.JsonObject;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.RenameFilesParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.WorkspaceService;

import java.util.List;
import java.util.Map;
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
        if (params == null || params.getSettings() == null) {
            return;
        }
        boolean shouldRefreshHints = false;
        String javaHome = extractJavaHomeConfig(params.getSettings());
        if (javaHome != null && engine.setConfiguredJavaHome(javaHome)) {
            textDocumentService.recheckOpenDocuments();
            shouldRefreshHints = true;
        }
        String paramNamesMode = extractInlayHintsParameterNames(params.getSettings());
        if (paramNamesMode != null && engine.setInlayHintsParameterNames(paramNamesMode)) {
            shouldRefreshHints = true;
        }
        if (shouldRefreshHints) {
            textDocumentService.refreshInlayHints();
        }
    }

    private static String extractJavaHomeConfig(Object settings) {
        if (settings instanceof JsonObject root) {
            JsonObject cur = root;
            if (cur.has("kb") && cur.get("kb").isJsonObject()) cur = cur.getAsJsonObject("kb");
            if (cur.has("java") && cur.get("java").isJsonObject()) cur = cur.getAsJsonObject("java");
            if (cur.has("javaHome") && cur.get("javaHome").isJsonPrimitive()) {
                return cur.get("javaHome").getAsString();
            }
        } else if (settings instanceof Map<?, ?> map) {
            Object cur = map;
            if (cur instanceof Map<?, ?> m && m.get("kb") instanceof Map<?, ?> kb) cur = kb;
            if (cur instanceof Map<?, ?> m && m.get("java") instanceof Map<?, ?> java) cur = java;
            if (cur instanceof Map<?, ?> m && m.get("javaHome") instanceof String s) {
                return s;
            }
        }
        return null;
    }

    private static String extractInlayHintsParameterNames(Object settings) {
        if (settings instanceof JsonObject root) {
            JsonObject cur = root;
            if (cur.has("kb") && cur.get("kb").isJsonObject()) cur = cur.getAsJsonObject("kb");
            if (cur.has("java") && cur.get("java").isJsonObject()) cur = cur.getAsJsonObject("java");
            if (cur.has("inlayHints") && cur.get("inlayHints").isJsonObject()) {
                JsonObject hints = cur.getAsJsonObject("inlayHints");
                if (hints.has("parameterNames") && hints.get("parameterNames").isJsonPrimitive()) {
                    return hints.get("parameterNames").getAsString();
                }
            }
        } else if (settings instanceof Map<?, ?> map) {
            Object cur = map;
            if (cur instanceof Map<?, ?> m && m.get("kb") instanceof Map<?, ?> kb) cur = kb;
            if (cur instanceof Map<?, ?> m && m.get("java") instanceof Map<?, ?> java) cur = java;
            if (cur instanceof Map<?, ?> m && m.get("inlayHints") instanceof Map<?, ?> hints
                    && hints.get("parameterNames") instanceof String s) {
                return s;
            }
        }
        return null;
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

    @Override
    public CompletableFuture<WorkspaceEdit> willRenameFiles(RenameFilesParams params) {
        return CompletableFuture.supplyAsync(() -> KotlinMoveRefactor.computeWillRenameEdits(engine, params));
    }
}
