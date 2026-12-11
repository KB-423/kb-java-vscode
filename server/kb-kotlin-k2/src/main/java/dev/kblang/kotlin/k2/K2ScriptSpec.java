package dev.kblang.kotlin.k2;

import java.nio.file.Path;
import java.util.List;

/**
 * Pure-Java specification of a {@code .kts} / {@code .gradle.kts} script for {@link K2AnalysisFacade}.
 */
public record K2ScriptSpec(
        Path scriptFile,
        List<Path> classpath
) {
    public K2ScriptSpec {
        classpath = classpath != null ? List.copyOf(classpath) : List.of();
    }
}
