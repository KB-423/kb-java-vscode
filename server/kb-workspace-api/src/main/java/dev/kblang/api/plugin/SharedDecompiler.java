package dev.kblang.api.plugin;

import dev.kblang.api.rpc.ResolveJarEntryResult;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/**
 * Host-level shared bytecode decompiler and virtual-document cache shared by both
 * Java ({@code kb-semantic-core}) and Kotlin ({@code kb-kotlin-core}).
 *
 * <p>Provides a bounded in-memory LRU cache plus an atomic persistent disk cache under
 * {@code ~/.cache/kb-lang/decompile/} so identical bytecode entries are decompiled at most once
 * across languages and server restarts.</p>
 */
public interface SharedDecompiler {

    /**
     * Decompiles JVM bytecode in memory (including optional inner class entries) using the
     * shared in-memory LRU and disk cache.
     */
    String decompile(
            String internalClassPath,
            byte[] classBytes,
            Map<String, byte[]> innerClasses
    ) throws IOException;

    default String decompile(String internalClassPath, byte[] classBytes) throws IOException {
        return decompile(internalClassPath, classBytes, Map.of());
    }

    /**
     * Looks up a previously resolved virtual JAR/JRT document from the shared bounded LRU cache.
     */
    Optional<ResolveJarEntryResult> getCachedEntry(String cacheKey);

    /**
     * Stores a resolved virtual JAR/JRT document into the shared bounded LRU cache.
     */
    void putCachedEntry(String cacheKey, ResolveJarEntryResult result);

    /**
     * Clears only the in-memory resolved virtual-document LRU cache (keeping disk cache intact).
     */
    void clearEntryCache();

    /**
     * Releases all in-memory LRU caches while preserving the persistent disk cache.
     */
    void trimMemory();

    /**
     * Returns the persistent disk cache directory (default {@code ~/.cache/kb-lang/decompile/}).
     */
    Path cacheDir();
}
