package dev.kblang.api.plugin;

import dev.kblang.api.WorkspaceContext;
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
 * SPI implemented by each pluggable language backend ({@code kb-semantic-core}, {@code kb-kotlin-core})
 * loaded into {@code kb-lsp-host} via an isolated Parent-Last {@code URLClassLoader}.
 */
public interface LanguagePlugin extends AutoCloseable {

    String id();

    Set<String> supportedLanguageIds();

    Set<String> supportedExtensions();

    Set<String> supportedUriSchemes();

    void initialize(HostServices host);

    LanguageServer languageServer();

    SemanticTokensLegend semanticTokensLegend();

    void onWorkspaceUpdated(WorkspaceContext context);

    void onWorkspaceRemoved(String workspaceId);

    void onSyncStatusChanged(boolean syncing);

    default void onRecheckWorkspace() {
    }

    default CompletableFuture<Object> compileWorkspace(Map<String, Object> params) {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException("Plugin " + id() + " does not support kb/compileWorkspace")
        );
    }

    default CompletableFuture<Integer> startDebugSession() {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException("Plugin " + id() + " does not support kb/startDebugSession")
        );
    }

    default ResolveJarEntryResult resolveJarEntry(String uri) throws IOException {
        throw new UnsupportedOperationException("Plugin " + id() + " does not handle JAR entry: " + uri);
    }

    /**
     * Optional: resolves a JVM type name (FQN or abbreviated Logback-style package name) and optional
     * source file name to a workspace {@code file://} or virtual {@code kb-jar://}/{@code kb-class://} URI.
     */
    default Optional<String> resolveTypeLocation(String fqn, String fileName) {
        return Optional.empty();
    }

    /**
     * Optional: resolves a JVM type name with an optional JAR filename hint (e.g. from Logback
     * {@code ~[netty-common-4.1.123.Final.jar:4.1.123.Final]} frames) to handle runtime-only JARs.
     */
    default Optional<String> resolveTypeLocation(String fqn, String fileName, String jarFileName) {
        return resolveTypeLocation(fqn, fileName);
    }

    /**
     * Optional: synthesizes lightweight in-memory Java stubs for Kotlin declarations in a module.
     */
    default List<VirtualJavaStub> provideJavaStubs(String workspaceId, String moduleName) {
        return List.of();
    }

    /**
     * Optional: resolves the canonical JVM symbol key at a cursor position for cross-language queries.
     */
    default Optional<CrossLanguageSymbol> resolveSymbolKey(URI uri, Position position) {
        return Optional.empty();
    }

    /**
     * Optional: finds references to the given JVM symbol across this plugin's source files.
     */
    default List<Location> findReferencesBySymbol(String symbolFqn, String memberName, boolean includeDeclaration) {
        return List.of();
    }

    /**
     * Optional: finds implementations/overrides of the given JVM type/member across this plugin's source files.
     */
    default List<Location> findImplementationsBySymbol(String symbolFqn, String memberName) {
        return List.of();
    }

    /**
     * Optional: release idle caches when no documents for this language remain open.
     */
    default void trimMemory() {
    }

    @Override
    default void close() throws Exception {
    }
}
