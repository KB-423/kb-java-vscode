package dev.kblang.kotlin;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.CrossLanguageSymbol;
import dev.kblang.api.plugin.HostServices;
import dev.kblang.api.plugin.LanguagePlugin;
import dev.kblang.api.plugin.VirtualJavaStub;
import dev.kblang.api.rpc.RemoveWorkspaceParams;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.SemanticTokensLegend;
import org.eclipse.lsp4j.services.LanguageServer;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * {@link LanguagePlugin} adapter exposing {@code kb-kotlin-core} ({@link KbKotlinLanguageServer})
 * to the single-JVM {@code kb-lsp-host} microkernel with lazy initialization and in-memory
 * {@link VirtualJavaStub} generation for mixed Java/Kotlin modules.
 */
public final class KotlinLanguagePlugin implements LanguagePlugin {

    private final KbKotlinLanguageServer server = new KbKotlinLanguageServer();
    private volatile HostServices host;

    @Override
    public String id() {
        return "kotlin";
    }

    @Override
    public Set<String> supportedLanguageIds() {
        return Set.of("kotlin");
    }

    @Override
    public Set<String> supportedExtensions() {
        return Set.of(".kt", ".kts");
    }

    @Override
    public Set<String> supportedUriSchemes() {
        return Set.of("kb-kt-jar");
    }

    @Override
    public void initialize(HostServices host) {
        this.host = host;
        if (host != null) {
            server.getEngine().setSharedDocumentStore(host.documents());
            server.getEngine().setCrossLanguageBridge(host.bridge());
            if (host.jarIndex() != null) {
                server.getEngine().getGlobalIndex().setSharedJarIndex(host.jarIndex());
            }
            if (host.decompiler() != null) {
                server.getEngine().getJarSourceResolver().setSharedDecompiler(host.decompiler());
            }
        }
    }

    @Override
    public LanguageServer languageServer() {
        return server;
    }

    @Override
    public SemanticTokensLegend semanticTokensLegend() {
        return KotlinCompilerEngine.SEMANTIC_LEGEND;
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
        KbKotlinLanguageServer.SyncStatusParams params = new KbKotlinLanguageServer.SyncStatusParams();
        params.setSyncing(syncing);
        server.syncStatus(params);
    }

    @Override
    public void onRecheckWorkspace() {
        server.getEngine().trimMemory();
    }

    @Override
    public ResolveJarEntryResult resolveJarEntry(String uri) throws IOException {
        return server.getEngine().resolveJarEntry(uri);
    }

    @Override
    public List<VirtualJavaStub> provideJavaStubs(String workspaceId, String moduleName) {
        if (host == null || workspaceId == null || moduleName == null) {
            return List.of();
        }
        for (WorkspaceContext ws : host.workspaces()) {
            if (workspaceId.equals(ws.getWorkspaceId())) {
                for (ModuleInfo mod : ws.getModules()) {
                    if (moduleName.equals(mod.getName())) {
                        return server.getEngine().generateJavaStubsForModule(mod);
                    }
                }
            }
        }
        return List.of();
    }

    @Override
    public Optional<CrossLanguageSymbol> resolveSymbolKey(URI uri, Position position) {
        return KotlinCrossLanguageResolver.resolveSymbolKey(host, uri, position);
    }

    @Override
    public List<Location> findReferencesBySymbol(String symbolFqn, String memberName, boolean includeDeclaration) {
        return KotlinCrossLanguageResolver.findReferences(host, symbolFqn, memberName, includeDeclaration);
    }

    @Override
    public List<Location> findImplementationsBySymbol(String symbolFqn, String memberName) {
        return KotlinCrossLanguageResolver.findImplementations(host, symbolFqn, memberName);
    }

    @Override
    public void trimMemory() {
        server.getEngine().trimMemory();
    }

    @Override
    public void close() {
        server.shutdown();
    }
}
