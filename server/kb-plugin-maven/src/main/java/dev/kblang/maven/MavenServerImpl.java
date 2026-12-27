package dev.kblang.maven;

import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.BuildAnalyzerRpc;
import dev.kblang.api.rpc.HealthResponse;
import dev.kblang.api.rpc.ImportProjectParams;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public class MavenServerImpl implements BuildAnalyzerRpc {
    private final MavenProjectImporter importer = new MavenProjectImporter();
    private final java.util.concurrent.ExecutorService importExecutor =
            java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "kb-maven-import");
                t.setDaemon(true);
                return t;
            });

    @Override
    public CompletableFuture<WorkspaceContext> importProject(ImportProjectParams params) {
        return CompletableFuture.supplyAsync(() -> {
            if (params == null || params.getRootDir() == null || params.getRootDir().isBlank()) {
                throw new ResponseErrorException(new ResponseError(
                        ResponseErrorCode.InvalidParams, "rootDir is required", null));
            }
            Path rootDir = Path.of(params.getRootDir());
            if (!importer.supports(rootDir)) {
                throw new ResponseErrorException(new ResponseError(
                        ResponseErrorCode.InvalidParams,
                        "Not a Maven project: " + rootDir, null));
            }
            try {
                System.err.println("[kb-maven-server] Importing project: " + rootDir);
                WorkspaceContext ctx = importer.importProject(rootDir, params);
                System.err.println("[kb-maven-server] Imported " + ctx.getModules().size() + " module(s)"
                        + (ctx.isFromCache() ? " [cache]" : "") + " in " + ctx.getImportDurationMs() + "ms");
                return ctx;
            } catch (Exception e) {
                e.printStackTrace(System.err);
                throw new CompletionException(new ResponseErrorException(new ResponseError(
                        ResponseErrorCode.InternalError,
                        "Failed to import Maven project: " + e.getMessage(), null)));
            }
        }, importExecutor);
    }

    @Override
    public CompletableFuture<HealthResponse> health() {
        return CompletableFuture.completedFuture(
                new HealthResponse("ok", "kb-maven-server", "0.1.0")
        );
    }
}
