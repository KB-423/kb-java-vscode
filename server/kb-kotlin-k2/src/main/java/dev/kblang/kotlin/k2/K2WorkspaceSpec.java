package dev.kblang.kotlin.k2;

import java.nio.file.Path;
import java.util.List;

/**
 * Pure-Java workspace specification passed to {@link K2AnalysisFacade#create(K2WorkspaceSpec)}.
 */
public record K2WorkspaceSpec(
        Path jdkHome,
        List<K2ModuleSpec> modules,
        List<K2ScriptSpec> scripts
) {
    public K2WorkspaceSpec {
        modules = modules != null ? List.copyOf(modules) : List.of();
        scripts = scripts != null ? List.copyOf(scripts) : List.of();
    }
}
