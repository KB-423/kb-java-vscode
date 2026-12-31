package dev.kblang.gradle;

import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.AnalyzeGroovyScriptParams;
import dev.kblang.api.rpc.AnalyzeGroovyScriptResult;
import dev.kblang.api.rpc.BuildAnalyzerRpc;
import dev.kblang.api.rpc.HealthResponse;
import dev.kblang.api.rpc.ImportProjectParams;
import dev.kblang.api.rpc.ResolveGradleApiClassParams;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

public class GradleServerImpl implements BuildAnalyzerRpc {
    private final GradleProjectImporter importer = new GradleProjectImporter();
    private final java.util.concurrent.ExecutorService importExecutor =
            java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "kb-gradle-import");
                t.setDaemon(true);
                return t;
            });

    @Override
    public CompletableFuture<WorkspaceContext> importProject(ImportProjectParams params) {
        org.gradle.tooling.CancellationTokenSource cts = org.gradle.tooling.GradleConnector.newCancellationTokenSource();
        CompletableFuture<WorkspaceContext> future = CompletableFuture.supplyAsync(() -> {
            if (params == null || params.getRootDir() == null || params.getRootDir().isBlank()) {
                throw new ResponseErrorException(new ResponseError(
                        ResponseErrorCode.InvalidParams, "rootDir is required", null));
            }
            Path rootDir = Path.of(params.getRootDir());
            if (!importer.supports(rootDir)) {
                throw new ResponseErrorException(new ResponseError(
                        ResponseErrorCode.InvalidParams,
                        "Not a Gradle project: " + rootDir, null));
            }
            System.err.println("[kb-gradle-server] Importing project: " + rootDir);
            try {
                WorkspaceContext ctx = importer.importProject(rootDir, params, cts.token());
                System.err.println("[kb-gradle-server] Imported " + ctx.getModules().size() + " module(s)"
                        + (ctx.isFromCache() ? " [cache]" : "") + " in " + ctx.getImportDurationMs() + "ms");
                return ctx;
            } catch (Exception e) {
                e.printStackTrace(System.err);
                throw new java.util.concurrent.CompletionException(new ResponseErrorException(new ResponseError(
                        ResponseErrorCode.InternalError,
                        "Failed to import Gradle project: " + e.getMessage(), null)));
            }
        }, importExecutor);
        future.whenComplete((r, err) -> {
            if (future.isCancelled()) {
                cts.cancel();
            }
        });
        return future;
    }

    @Override
    public CompletableFuture<HealthResponse> health() {
        return CompletableFuture.completedFuture(
                new HealthResponse("ok", "kb-gradle-server", "0.3.0")
        );
    }

    @Override
    public CompletableFuture<AnalyzeGroovyScriptResult> analyzeGroovyScript(AnalyzeGroovyScriptParams params) {
        return CompletableFuture.supplyAsync(() -> GroovyScriptAnalyzer.analyze(params));
    }

    @Override
    public CompletableFuture<String> resolveGradleApiClass(ResolveGradleApiClassParams params) {
        return CompletableFuture.supplyAsync(() -> params == null
                ? null
                : GroovyScriptAnalyzer.resolveGradleApiClass(params.getFqn(), params.getScriptClasspath()));
    }
}
