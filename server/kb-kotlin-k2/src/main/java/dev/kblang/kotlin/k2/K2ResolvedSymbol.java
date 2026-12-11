package dev.kblang.kotlin.k2;

import java.nio.file.Path;

/**
 * Pure-Java representation of a symbol resolved by Kotlin K2 Analysis API.
 */
public record K2ResolvedSymbol(
        String kind,
        String name,
        String fqName,
        String renderedSignature,
        Path targetFile,
        int targetOffset,
        int targetEndOffset,
        boolean javaSource,
        String jarEntryUri
) {
}
