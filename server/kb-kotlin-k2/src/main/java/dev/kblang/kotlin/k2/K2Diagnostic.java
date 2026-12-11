package dev.kblang.kotlin.k2;

/**
 * Pure-Java representation of a K2 FIR semantic diagnostic.
 */
public record K2Diagnostic(
        int startOffset,
        int endOffset,
        String severity,
        String factoryName,
        String message
) {
}
