package dev.kblang.kotlin.k2;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.KotlinDslScriptInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Converts a platform {@link WorkspaceContext} into a {@link K2WorkspaceSpec} with strict
 * module graph isolation (A1/A2/A3):
 * <ul>
 *   <li>Each module's {@code main} source/generated roots depend only on {@code compile} classpath
 *       and declared sibling modules' {@code main} modules (never {@code test}, never unrelated siblings).</li>
 *   <li>Each module's {@code test} source/generated roots form a separate {@code <name>:test} module
 *       depending on its own {@code main} module, declared siblings' {@code main} modules, and {@code testClasspath}.</li>
 *   <li>Gradle {@code kotlinDslScripts} are mapped to {@link K2ScriptSpec} entries.</li>
 * </ul>
 */
public final class K2WorkspaceSpecBuilder {

    private K2WorkspaceSpecBuilder() {
    }

    public static K2WorkspaceSpec fromWorkspaceContext(
            WorkspaceContext context,
            Path jdkHome,
            List<Path> extraStdlibJars
    ) {
        return fromWorkspaceContext(context, jdkHome, extraStdlibJars, true);
    }

    public static K2WorkspaceSpec fromWorkspaceContext(
            WorkspaceContext context,
            Path jdkHome,
            List<Path> extraStdlibJars,
            boolean includeScripts
    ) {
        return fromWorkspaceContext(context, jdkHome, extraStdlibJars, includeScripts, Map.of());
    }

    public static K2WorkspaceSpec fromWorkspaceContext(
            WorkspaceContext context,
            Path jdkHome,
            List<Path> extraStdlibJars,
            boolean includeScripts,
            Map<Path, String> unsavedOverrides
    ) {
        if (context == null) {
            return new K2WorkspaceSpec(jdkHome, List.of(), List.of(), unsavedOverrides);
        }
        List<ModuleInfo> rawModules = context.getModules() != null ? context.getModules() : List.of();
        Map<String, String> byName = new HashMap<>();
        Map<String, String> byGa = new HashMap<>();
        for (ModuleInfo mod : rawModules) {
            if (mod.getName() != null && !mod.getName().isBlank()) {
                byName.put(mod.getName(), mod.getName());
                if (mod.getGroupId() != null && !mod.getGroupId().isBlank()) {
                    byGa.put(mod.getGroupId() + ":" + mod.getName(), mod.getName());
                }
            }
        }

        List<K2ModuleSpec> k2Modules = new ArrayList<>();
        Set<Path> allSourceJars = new LinkedHashSet<>();
        for (ModuleInfo mod : rawModules) {
            if (mod.getSourceJars() != null) {
                for (String sj : mod.getSourceJars()) {
                    if (sj != null && !sj.isBlank()) {
                        Path p = Path.of(sj).toAbsolutePath().normalize();
                        if (Files.isRegularFile(p)) {
                            allSourceJars.add(p);
                        }
                    }
                }
            }
            String modName = mod.getName();
            if (modName == null || modName.isBlank()) continue;

            List<Path> mainSources = collectExistingPaths(mod.getSourceRoots(), mod.getGeneratedSourceRoots());
            List<Path> testSources = collectExistingPaths(mod.getTestSourceRoots(), mod.getTestGeneratedSourceRoots());

            List<String> mainDeps = resolveWorkspaceDeps(mod, byName, byGa, false);
            List<Path> mainBins = collectBinaryRoots(mod.getClasspath(), extraStdlibJars);

            String effectiveJvmTarget = (mod.getKotlinJvmTarget() != null && !mod.getKotlinJvmTarget().isBlank())
                    ? mod.getKotlinJvmTarget()
                    : (mod.getTargetJavaVersion() != null && !mod.getTargetJavaVersion().isBlank()
                            ? mod.getTargetJavaVersion()
                            : context.getTargetJavaVersion());

            if (!mainSources.isEmpty() || !testSources.isEmpty()) {
                k2Modules.add(new K2ModuleSpec(modName, mainSources, mainBins, mainDeps, effectiveJvmTarget));
            }

            if (!testSources.isEmpty()) {
                Set<String> testDeps = new LinkedHashSet<>();
                testDeps.add(modName);
                testDeps.addAll(mainDeps);
                testDeps.addAll(resolveWorkspaceDeps(mod, byName, byGa, true));

                List<Path> testBins = new ArrayList<>(mainBins);
                for (Path p : collectBinaryRoots(mod.getTestClasspath(), List.of())) {
                    if (!testBins.contains(p)) {
                        testBins.add(p);
                    }
                }
                k2Modules.add(new K2ModuleSpec(modName + ":test", testSources, testBins, new ArrayList<>(testDeps), effectiveJvmTarget));
            }
        }

        List<K2ScriptSpec> k2Scripts = new ArrayList<>();
        Map<String, KotlinDslScriptInfo> scripts = includeScripts ? context.getKotlinDslScripts() : null;
        if (scripts != null) {
            for (Map.Entry<String, KotlinDslScriptInfo> entry : scripts.entrySet()) {
                Path scriptPath = Path.of(entry.getKey()).toAbsolutePath().normalize();
                if (!Files.isRegularFile(scriptPath)) continue;
                KotlinDslScriptInfo info = entry.getValue();
                List<Path> cp = collectBinaryRoots(
                        info != null ? info.getClassPath() : List.of(),
                        extraStdlibJars
                );
                k2Scripts.add(new K2ScriptSpec(scriptPath, cp));
            }
        }

        return new K2WorkspaceSpec(jdkHome, k2Modules, k2Scripts, unsavedOverrides, new ArrayList<>(allSourceJars));
    }

    private static List<String> resolveWorkspaceDeps(
            ModuleInfo mod,
            Map<String, String> byName,
            Map<String, String> byGa,
            boolean includeTestScope
    ) {
        Set<String> resolved = new LinkedHashSet<>();
        if (mod.getDependencies() != null) {
            collectDepsRecursive(mod.getName(), mod.getDependencies(), byName, byGa, includeTestScope, resolved);
        }
        return new ArrayList<>(resolved);
    }

    private static void collectDepsRecursive(
            String selfName,
            List<DependencyInfo> deps,
            Map<String, String> byName,
            Map<String, String> byGa,
            boolean includeTestScope,
            Set<String> out
    ) {
        for (DependencyInfo dep : deps) {
            if (dep == null) continue;
            String scope = dep.getScope() != null ? dep.getScope().toLowerCase() : "compile";
            boolean isTest = scope.contains("test");
            if (isTest && !includeTestScope) {
                continue;
            }
            String matched = null;
            if ("project".equals(dep.getGroupId()) && dep.getArtifactId() != null) {
                matched = byName.get(dep.getArtifactId());
            } else if (dep.getGroupId() != null && dep.getArtifactId() != null) {
                matched = byGa.get(dep.getGroupId() + ":" + dep.getArtifactId());
            }
            if (matched != null && !matched.equals(selfName)) {
                out.add(matched);
            }
            if (dep.getChildren() != null && !dep.getChildren().isEmpty()) {
                collectDepsRecursive(selfName, dep.getChildren(), byName, byGa, includeTestScope, out);
            }
        }
    }

    private static List<Path> collectExistingPaths(List<String> first, List<String> second) {
        Set<Path> out = new LinkedHashSet<>();
        addExisting(out, first);
        addExisting(out, second);
        return new ArrayList<>(out);
    }

    private static void addExisting(Set<Path> out, List<String> raw) {
        if (raw == null) return;
        for (String s : raw) {
            if (s == null || s.isBlank()) continue;
            Path p = Path.of(s).toAbsolutePath().normalize();
            if (Files.exists(p)) {
                out.add(p);
            }
        }
    }

    private static List<Path> collectBinaryRoots(List<String> classpath, List<Path> extras) {
        Set<Path> out = new LinkedHashSet<>();
        addExisting(out, classpath);
        boolean hasStdlib = out.stream().anyMatch(p -> {
            Path fn = p.getFileName();
            return fn != null && fn.toString().startsWith("kotlin-stdlib");
        });
        if (!hasStdlib && extras != null) {
            for (Path p : extras) {
                if (p != null && Files.exists(p)) {
                    out.add(p.toAbsolutePath().normalize());
                }
            }
        }
        return new ArrayList<>(out);
    }
}
