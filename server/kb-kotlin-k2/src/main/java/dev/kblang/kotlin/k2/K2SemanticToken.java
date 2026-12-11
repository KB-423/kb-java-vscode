package dev.kblang.kotlin.k2;

/**
 * Pure-Java semantic token produced by K2 Analysis API, matching {@code KotlinCompilerEngine.SEMANTIC_LEGEND}.
 */
public record K2SemanticToken(
        int startOffset,
        int endOffset,
        int tokenType,
        int tokenModifiers
) {
}
