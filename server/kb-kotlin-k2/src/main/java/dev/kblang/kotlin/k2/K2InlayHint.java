package dev.kblang.kotlin.k2;

/**
 * Pure-Java inlay hint produced by K2 Analysis API ({@code kind} is {@code "PARAMETER"} or {@code "TYPE"}).
 */
public record K2InlayHint(
        int offset,
        String label,
        String kind
) {
}
