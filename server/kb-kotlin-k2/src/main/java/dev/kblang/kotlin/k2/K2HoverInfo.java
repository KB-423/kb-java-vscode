package dev.kblang.kotlin.k2;

import java.util.List;

/**
 * Pure-Java hover result carrying the exact token offset span and one or more rendered signatures.
 */
public record K2HoverInfo(
        int startOffset,
        int endOffset,
        List<String> signatures
) {
    public K2HoverInfo {
        signatures = signatures != null ? List.copyOf(signatures) : List.of();
    }
}
