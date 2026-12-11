package dev.kblang.kotlin.k2;

/**
 * Pure-Java completion candidate extracted from K2 {@code KaScopeContext}.
 */
public record K2ScopeCandidate(
        String name,
        String kind,
        String detail
) {
}
