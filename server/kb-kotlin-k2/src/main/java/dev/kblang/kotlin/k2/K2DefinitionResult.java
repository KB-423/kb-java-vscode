package dev.kblang.kotlin.k2;

import java.util.List;

/**
 * Pure-Java definition result carrying the exact origin token offset span and resolved target symbols.
 */
public record K2DefinitionResult(
        int originStartOffset,
        int originEndOffset,
        List<K2ResolvedSymbol> symbols
) {
    public K2DefinitionResult {
        symbols = symbols != null ? List.copyOf(symbols) : List.of();
    }
}
