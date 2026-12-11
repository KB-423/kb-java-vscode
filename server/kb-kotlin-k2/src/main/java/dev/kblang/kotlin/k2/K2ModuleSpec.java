package dev.kblang.kotlin.k2;

import java.nio.file.Path;
import java.util.List;

/**
 * Pure-Java specification of a single source module for {@link K2AnalysisFacade}.
 */
public record K2ModuleSpec(
        String name,
        List<Path> sourceRoots,
        List<Path> binaryRoots,
        List<String> moduleDependencies
) {
    public K2ModuleSpec {
        sourceRoots = sourceRoots != null ? List.copyOf(sourceRoots) : List.of();
        binaryRoots = binaryRoots != null ? List.copyOf(binaryRoots) : List.of();
        moduleDependencies = moduleDependencies != null ? List.copyOf(moduleDependencies) : List.of();
    }
}
