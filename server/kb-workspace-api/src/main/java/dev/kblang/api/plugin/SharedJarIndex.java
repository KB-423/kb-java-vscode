package dev.kblang.api.plugin;

import java.nio.file.Path;
import java.util.Map;

/**
 * Host-level shared symbol index for dependency JARs and JDK modules, sharded by JAR path
 * and backed by a persistent disk cache under {@code ~/.cache/kb-lang/jar-index/}.
 *
 * <p>Both Java ({@code kb-semantic-core}) and Kotlin ({@code kb-kotlin-core}) share the same
 * in-memory shards and disk cache so cold starts and multi-language workspaces avoid duplicate
 * JAR/JRT bytecode scanning.</p>
 */
public interface SharedJarIndex {

    /**
     * Indexed class/interface/enum/annotation entry extracted from a JAR or JDK module.
     *
     * @param simpleName   simple class name (e.g. {@code String})
     * @param packageName  dot-separated package name (e.g. {@code java.lang})
     * @param fqn          fully qualified class name (e.g. {@code java.lang.String})
     * @param internalPath slash-separated class entry path (e.g. {@code java/lang/String.class})
     * @param jdkModule    JDK module name (e.g. {@code java.base}) or empty string for regular JARs
     * @param isAnnotation whether the bytecode {@code access_flags} has {@code ACC_ANNOTATION (0x2000)}
     */
    record JarSymbolEntry(
            String simpleName,
            String packageName,
            String fqn,
            String internalPath,
            String jdkModule,
            boolean isAnnotation
    ) {
    }

    /**
     * Returns an unmodifiable FQN-keyed map of indexed class symbols for {@code jarPath}.
     * Automatically validates {@code (path, size, mtime, schemaVersion)} against memory and disk shards.
     */
    Map<String, JarSymbolEntry> getJarSymbols(Path jarPath);

    /**
     * Returns an unmodifiable FQN-keyed map of indexed class symbols across JDK {@code java.*} and
     * {@code jdk.*} modules.
     */
    Map<String, JarSymbolEntry> getJdkSymbols();

    /**
     * Releases in-memory shards while preserving the persistent disk cache.
     */
    void trimMemory();

    /**
     * Returns the directory storing persisted index shards (default {@code ~/.cache/kb-lang/jar-index/}).
     */
    Path cacheDir();
}
