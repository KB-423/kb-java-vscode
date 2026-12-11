package dev.kblang.kotlin.k2;

import java.util.List;

/**
 * Pure-Java result of K2 semantic Organize Imports analysis.
 */
public record K2OrganizeImportsResult(
        int startOffset,
        int endOffset,
        List<String> keptImports
) {
    public K2OrganizeImportsResult {
        keptImports = keptImports != null ? List.copyOf(keptImports) : List.of();
    }
}
