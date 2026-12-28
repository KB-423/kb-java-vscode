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
    private final java.util.function.Consumer<Object> hostConfigListener;

    public UnifiedWorkspaceService(PluginRegistry registry) {
        this(registry, null);
    }

    public UnifiedWorkspaceService(PluginRegistry registry, java.util.function.Consumer<Object> hostConfigListener) {
        this.registry = registry;
        this.hostConfigListener = hostConfigListener;
    }

    @Override
    public void didChangeConfiguration(DidChangeConfigurationParams params) {
        if (hostConfigListener != null && params != null && params.getSettings() != null) {
            try {
                hostConfigListener.accept(params.getSettings());
            } catch (Exception e) {
                System.err.println("[kb-jvm-server] host didChangeConfiguration failed: " + e.getMessage());
            }
        }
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
            List<org.eclipse.lsp4j.jsonrpc.messages.Either<org.eclipse.lsp4j.TextDocumentEdit, org.eclipse.lsp4j.ResourceOperation>> mergedDocChanges = new ArrayList<>();
            boolean hasDocChanges = false;
            for (CompletableFuture<WorkspaceEdit> f : futures) {
                WorkspaceEdit edit = f.join();
                if (edit == null) {
                    continue;
                }
                if (edit.getDocumentChanges() != null && !edit.getDocumentChanges().isEmpty()) {
                    hasDocChanges = true;
                    mergedDocChanges.addAll(edit.getDocumentChanges());
                }
                if (edit.getChanges() != null) {
                    for (Map.Entry<String, List<TextEdit>> e : edit.getChanges().entrySet()) {
                        mergedChanges.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).addAll(e.getValue());
                    }
                }
            }
            if (hasDocChanges) {
                for (Map.Entry<String, List<TextEdit>> e : mergedChanges.entrySet()) {
                    mergedDocChanges.add(Either.forLeft(new org.eclipse.lsp4j.TextDocumentEdit(
                            new org.eclipse.lsp4j.VersionedTextDocumentIdentifier(e.getKey(), null),
                            e.getValue()
                    )));
                }
                WorkspaceEdit unified = new WorkspaceEdit();
                unified.setDocumentChanges(mergedDocChanges);
                return unified;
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
            try {
                CompletableFuture<Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>>> f =
                        plugin.languageServer().getWorkspaceService().symbol(params);
                if (f != null) {
                    futures.add(f.exceptionally(err -> Either.forLeft(List.of())));
                }
            } catch (Exception e) {
                System.err.println("[kb-jvm-server] workspace/symbol failed for " + plugin.id() + ": " + e.getMessage());
            }
        }
        if (futures.isEmpty()) {
            return CompletableFuture.completedFuture(Either.forLeft(List.of()));
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).thenApply(v -> {
            List<SymbolInformation> merged = new ArrayList<>();
            for (var f : futures) {
                Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>> res = f.join();
                if (res != null && res.isLeft() && res.getLeft() != null) {
                    merged.addAll(res.getLeft());
                } else if (res != null && res.isRight() && res.getRight() != null) {
                    for (WorkspaceSymbol ws : res.getRight()) {
                        if (ws != null && ws.getLocation() != null && ws.getLocation().isLeft()) {
                            SymbolInformation si = new SymbolInformation();
                            si.setName(ws.getName());
                            si.setKind(ws.getKind());
                            si.setContainerName(ws.getContainerName());
                            si.setLocation(ws.getLocation().getLeft());
                            merged.add(si);
                        }
                    }
                }
            }
            return Either.forLeft(merged);
        });
    }
}
