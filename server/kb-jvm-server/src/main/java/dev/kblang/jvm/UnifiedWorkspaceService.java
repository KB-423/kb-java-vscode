package dev.kblang.jvm;

import dev.kblang.api.plugin.LanguagePlugin;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.RenameFilesParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.WorkspaceService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Fans out workspace notifications and aggregates {@code workspace/symbol} across loaded JVM plugins.
 */
public final class UnifiedWorkspaceService implements WorkspaceService {

    private final PluginRegistry registry;

    public UnifiedWorkspaceService(PluginRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void didChangeConfiguration(DidChangeConfigurationParams params) {
        for (LanguagePlugin plugin : registry.loadedPlugins()) {
            try {
                plugin.languageServer().getWorkspaceService().didChangeConfiguration(params);
            } catch (Exception e) {
                System.err.println("[kb-jvm-server] didChangeConfiguration failed for " + plugin.id() + ": " + e.getMessage());
            }
        }
    }

    @Override
    public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
        for (LanguagePlugin plugin : registry.loadedPlugins()) {
            try {
                plugin.languageServer().getWorkspaceService().didChangeWatchedFiles(params);
            } catch (Exception e) {
                System.err.println("[kb-jvm-server] didChangeWatchedFiles failed for " + plugin.id() + ": " + e.getMessage());
            }
        }
    }

    @Override
    public CompletableFuture<WorkspaceEdit> willRenameFiles(RenameFilesParams params) {
        List<LanguagePlugin> loaded = registry.loadedPlugins();
        if (loaded.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        List<CompletableFuture<WorkspaceEdit>> futures = new ArrayList<>(loaded.size());
        for (LanguagePlugin plugin : loaded) {
            try {
                CompletableFuture<WorkspaceEdit> f = plugin.languageServer().getWorkspaceService().willRenameFiles(params);
                if (f != null) {
                    futures.add(f.exceptionally(err -> null));
                }
            } catch (UnsupportedOperationException ignored) {
            } catch (Exception e) {
                System.err.println("[kb-jvm-server] willRenameFiles failed for " + plugin.id() + ": " + e.getMessage());
            }
        }
        if (futures.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).thenApply(v -> {
            Map<String, List<TextEdit>> mergedChanges = new LinkedHashMap<>();
            for (CompletableFuture<WorkspaceEdit> f : futures) {
                WorkspaceEdit edit = f.join();
                if (edit != null && edit.getChanges() != null) {
                    for (Map.Entry<String, List<TextEdit>> e : edit.getChanges().entrySet()) {
                        mergedChanges.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).addAll(e.getValue());
                    }
                }
            }
            return mergedChanges.isEmpty() ? null : new WorkspaceEdit(mergedChanges);
        });
    }

    @Override
    public CompletableFuture<Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>>> symbol(
            WorkspaceSymbolParams params
    ) {
        List<LanguagePlugin> loaded = registry.loadedPlugins();
        if (loaded.isEmpty()) {
            return CompletableFuture.completedFuture(Either.forLeft(List.of()));
        }
        List<CompletableFuture<Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>>>> futures =
                new ArrayList<>(loaded.size());
        for (LanguagePlugin plugin : loaded) {
            futures.add(plugin.languageServer().getWorkspaceService().symbol(params)
                    .exceptionally(err -> Either.forLeft(List.of())));
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).thenApply(v -> {
            List<SymbolInformation> merged = new ArrayList<>();
            for (var f : futures) {
                Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>> res = f.join();
                if (res != null && res.isLeft() && res.getLeft() != null) {
                    merged.addAll(res.getLeft());
                }
            }
            return Either.forLeft(merged);
        });
    }
}
