package dev.kblang.api.rpc;

import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest;
import org.eclipse.lsp4j.jsonrpc.services.JsonSegment;

import java.util.concurrent.CompletableFuture;

/**
 * Shared JSON-RPC contract implemented by {@code kb-gradle-server} and {@code kb-maven-server}.
 */
@JsonSegment("kb")
public interface BuildAnalyzerRpc {
    @JsonRequest
    CompletableFuture<WorkspaceContext> importProject(ImportProjectParams params);

    @JsonRequest
    CompletableFuture<HealthResponse> health();

    @JsonRequest
    default CompletableFuture<AnalyzeGroovyScriptResult> analyzeGroovyScript(AnalyzeGroovyScriptParams params) {
        return CompletableFuture.completedFuture(new AnalyzeGroovyScriptResult());
    }

    @JsonRequest
    default CompletableFuture<String> resolveGradleApiClass(ResolveGradleApiClassParams params) {
        return CompletableFuture.completedFuture(null);
    }
}
