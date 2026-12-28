package dev.kblang.kotlin.k2;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java workspace specification passed to {@link K2AnalysisFacade#create(K2WorkspaceSpec)}.
 */
public record K2WorkspaceSpec(
        Path jdkHome,
        List<K2ModuleSpec> modules,
        List<K2ScriptSpec> scripts,
        Map<Path, String> unsavedOverrides,
        List<Path> sourceJars
) {
    public K2WorkspaceSpec(Path jdkHome, List<K2ModuleSpec> modules, List<K2ScriptSpec> scripts) {
        this(jdkHome, modules, scripts, Map.of(), List.of());
    }

    public K2WorkspaceSpec(
            Path jdkHome,
            List<K2ModuleSpec> modules,
            List<K2ScriptSpec> scripts,
            Map<Path, String> unsavedOverrides
    ) {
        this(jdkHome, modules, scripts, unsavedOverrides, List.of());
    }

    public K2WorkspaceSpec {
        modules = modules != null ? List.copyOf(modules) : List.of();
        scripts = scripts != null ? List.copyOf(scripts) : List.of();
        unsavedOverrides = unsavedOverrides != null ? Map.copyOf(unsavedOverrides) : Map.of();
        sourceJars = sourceJars != null ? List.copyOf(sourceJars) : List.of();
    }
}
