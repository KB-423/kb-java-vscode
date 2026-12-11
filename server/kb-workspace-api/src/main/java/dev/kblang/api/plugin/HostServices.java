package dev.kblang.api.plugin;

import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.services.LanguageClient;

import java.util.Collection;
import java.util.concurrent.ExecutorService;

/**
 * Shared services injected by {@code kb-lsp-host} into each {@link LanguagePlugin}.
 */
public interface HostServices {

    SharedDocumentStore documents();

    Collection<WorkspaceContext> workspaces();

    CrossLanguageBridge bridge();

    LanguageClient client();

    ExecutorService pluginExecutor(String pluginId);

    default SharedJarIndex jarIndex() {
        return DiskBackedSharedJarIndex.defaultInstance();
    }

    default SharedDecompiler decompiler() {
        return VineflowerSharedDecompiler.defaultInstance();
    }
}
