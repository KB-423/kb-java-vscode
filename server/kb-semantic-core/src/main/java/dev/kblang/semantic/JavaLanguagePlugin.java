package dev.kblang.semantic;

import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.CrossLanguageSymbol;
import dev.kblang.api.plugin.HostServices;
import dev.kblang.api.plugin.LanguagePlugin;
import dev.kblang.api.rpc.RemoveWorkspaceParams;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.SemanticTokensLegend;
import org.eclipse.lsp4j.services.LanguageServer;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * {@link LanguagePlugin} adapter exposing {@code kb-semantic-core} ({@link KbJavaLanguageServer})
 * to the single-JVM {@code kb-lsp-host} microkernel.
 */
public final class JavaLanguagePlugin implements LanguagePlugin {

    private final KbJavaLanguageServer server = new KbJavaLanguageServer();
    private volatile HostServices host;

    @Override
    public String id() {
        return "java";
    }

    @Override
    public Set<String> supportedLanguageIds() {
        return Set.of("java");
    }

    @Override
    public Set<String> supportedExtensions() {
        return Set.of(".java");
    }

    @Override
    public Set<String> supportedUriSchemes() {
        return Set.of("kb-jar", "kb-class");
    }

    @Override
    public void initialize(HostServices host) {
        this.host = host;
        server.getCompilerEngine().setHostServices(host);
    }

    @Override
    public LanguageServer languageServer() {
        return server;
    }

    @Override
    public SemanticTokensLegend semanticTokensLegend() {
        return SemanticTokensCollector.legend();
    }

    @Override
    public void onWorkspaceUpdated(WorkspaceContext context) {
        server.updateWorkspace(context);
    }

    @Override
    public void onWorkspaceRemoved(String workspaceId) {
        RemoveWorkspaceParams params = new RemoveWorkspaceParams();
        params.setWorkspaceId(workspaceId);
        server.removeWorkspace(params);
    }

    @Override
    public void onSyncStatusChanged(boolean syncing) {
        KbJavaLanguageServer.SyncStatusParams params = new KbJavaLanguageServer.SyncStatusParams();
        params.setSyncing(syncing);
        server.syncStatus(params);
    }

    @Override
    public void onRecheckWorkspace() {
        server.recheckWorkspace();
    }

    @Override
    public CompletableFuture<Object> compileWorkspace(Map<String, Object> params) {
        return server.compileWorkspace(params).thenApply(res -> (Object) res);
    }

    @Override
    public CompletableFuture<Integer> startDebugSession() {
        return server.startDebugSession();
    }

    @Override
    public ResolveJarEntryResult resolveJarEntry(String uri) throws IOException {
        return server.getJarSourceResolver().resolve(uri);
    }

    @Override
    public Optional<String> resolveTypeLocation(String fqn, String fileName) {
        return Optional.ofNullable(server.resolveTypeSourceUri(fqn, fileName));
    }

    @Override
    public Optional<String> resolveTypeLocation(String fqn, String fileName, String jarFileName) {
        return Optional.ofNullable(server.resolveTypeSourceUri(fqn, fileName, jarFileName));
    }

    @Override
    public Optional<CrossLanguageSymbol> resolveSymbolKey(URI uri, Position position) {
        return JavaCrossLanguageResolver.resolveSymbolKey(host, uri, position);
    }

    @Override
    public List<Location> findReferencesBySymbol(String symbolFqn, String memberName, boolean includeDeclaration) {
        return JavaCrossLanguageResolver.findReferences(host, symbolFqn, memberName, includeDeclaration);
    }

    @Override
    public List<Location> findImplementationsBySymbol(String symbolFqn, String memberName) {
        return JavaCrossLanguageResolver.findImplementations(host, symbolFqn, memberName);
    }

    @Override
    public void close() {
        server.shutdown();
    }
}
