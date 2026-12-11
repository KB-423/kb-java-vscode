package dev.kblang.kotlin.k2;

import java.nio.file.Path;

/**
 * Pure-Java type hierarchy node returned by K2 supertypes/subtypes queries.
 */
public record K2TypeHierarchyNode(
        String name,
        boolean isInterface,
        Path file,
        int startOffset,
        int endOffset,
        int nameStartOffset,
        int nameEndOffset
) {
}
