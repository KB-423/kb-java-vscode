package dev.kblang.kotlin.k2;

import java.nio.file.Path;

/**
 * Pure-Java call hierarchy edge returned by K2 incoming/outgoing call queries.
 */
public record K2CallHierarchyEdge(
        String targetName,
        Path targetFile,
        int targetStartOffset,
        int targetEndOffset,
        int targetNameStartOffset,
        int targetNameEndOffset,
        int callStartOffset,
        int callEndOffset
) {
}
