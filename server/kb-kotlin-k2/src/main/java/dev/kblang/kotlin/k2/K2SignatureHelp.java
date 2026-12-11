package dev.kblang.kotlin.k2;

import java.util.List;

/**
 * Pure-Java signature help result produced by K2 Analysis API.
 */
public record K2SignatureHelp(
        List<Signature> signatures,
        int activeParameter
) {
    public K2SignatureHelp {
        signatures = signatures != null ? List.copyOf(signatures) : List.of();
    }

    public record Signature(
            String label,
            List<String> parameters
    ) {
        public Signature {
            parameters = parameters != null ? List.copyOf(parameters) : List.of();
        }
    }
}
