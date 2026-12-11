package dev.kblang.api.plugin;

import java.net.URI;
import java.util.Map;

/**
 * Lightweight in-memory Java source stub synthesized from a Kotlin source file so {@code javac}
 * can resolve uncompiled Kotlin declarations in mixed Java/Kotlin modules without waiting for a build.
 */
public record VirtualJavaStub(
        String fqn,
        String packageName,
        String javaSource,
        URI originKotlinUri,
        Map<String, Integer> symbolLines,
        String apiHash
) {
}
