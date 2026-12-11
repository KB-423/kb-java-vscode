package dev.kblang.api.plugin;

import org.eclipse.lsp4j.Location;

import java.util.List;
import java.util.Set;

/**
 * In-process cross-language bridge hosted by {@code kb-lsp-host} for mixed Java/Kotlin workspaces.
 */
public interface CrossLanguageBridge {

    /**
     * Returns synthesized in-memory Java stubs for Kotlin declarations in the given module.
     * Triggers lazy initialization of the Kotlin plugin if it is registered but not yet loaded.
     */
    List<VirtualJavaStub> getKotlinJavaStubs(String workspaceId, String moduleName);

    /**
     * Notifies the host (and Java plugin) that Kotlin public signatures in a module have changed.
     */
    void notifyStubsInvalidated(String workspaceId, String moduleName, Set<String> affectedFqns);

    /**
     * Queries other loaded language plugins for cross-language references matching a JVM symbol key.
     */
    List<Location> findCrossLanguageReferences(String originPluginId, String symbolFqn, String memberName, boolean includeDeclaration);

    /**
     * Queries other loaded language plugins for cross-language implementations of a JVM type/method.
     */
    List<Location> findCrossLanguageImplementations(String originPluginId, String symbolFqn, String memberName);
}
