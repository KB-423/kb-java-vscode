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
                        "Not a Gradle project: " + rootDir, null));
            }
            System.err.println("[kb-gradle-server] Importing project: " + rootDir);
            try {
                WorkspaceContext ctx = importer.importProject(rootDir, params);
                System.err.println("[kb-gradle-server] Imported " + ctx.getModules().size() + " module(s)"
                        + (ctx.isFromCache() ? " [cache]" : "") + " in " + ctx.getImportDurationMs() + "ms");
                return ctx;
            } catch (Exception e) {
                e.printStackTrace(System.err);
                throw new java.util.concurrent.CompletionException(e);
            }
        });
    }

    @Override
    public CompletableFuture<HealthResponse> health() {
        return CompletableFuture.completedFuture(
                new HealthResponse("ok", "kb-gradle-server", "0.1.0")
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
