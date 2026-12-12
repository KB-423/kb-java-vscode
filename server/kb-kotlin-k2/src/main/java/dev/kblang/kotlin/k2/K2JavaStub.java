package dev.kblang.kotlin.k2;

import java.util.Map;

/**
 * Pure-Java representation of a lightweight Java stub synthesized from Kotlin K2 FIR declarations.
 */
public record K2JavaStub(
        String fqn,
        String packageName,
        String javaSource,
        Map<String, Integer> memberLines
) {
    public K2JavaStub {
        memberLines = memberLines != null ? Map.copyOf(memberLines) : Map.of();
    }
}
