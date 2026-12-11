package dev.kblang.api.plugin;

import java.net.URI;
import java.util.Map;
import java.util.Optional;

/**
 * Host-owned in-memory document store shared across all loaded language plugins in {@code kb-lsp-host}.
 */
public interface SharedDocumentStore {

    /**
     * Returns the latest in-memory content if open, otherwise empty.
     */
    Optional<String> getOpenContent(URI uri);

    /**
     * Returns the latest in-memory content if open, falling back to UTF-8 disk content.
     */
    String readCurrentContent(URI uri);

    /**
     * Snapshot of all currently open documents keyed by normalized file URI.
     */
    Map<URI, String> snapshotOpenDocuments();

    /**
     * Monotonically increasing revision incremented on every open/change/close mutation.
     */
    long revision();
}
