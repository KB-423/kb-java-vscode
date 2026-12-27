package dev.kblang.semantic;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Thread-safe index of active {@link WorkspaceContext}s, source files, classpath JARs, and source JARs.
 */
public class WorkspaceIndex {
    /** Synthetic groupId the Gradle importer assigns to {@code project(...)} dependencies. */
    private static final String GRADLE_PROJECT_GROUP = "project";

    private final Map<String, WorkspaceContext> workspaces = new ConcurrentHashMap<>();
    private final Map<String, Path> jarToSourceJar = new ConcurrentHashMap<>();

    public void updateWorkspace(WorkspaceContext context) {
        if (context == null || context.getWorkspaceId() == null) {
            return;
        }
        workspaces.put(context.getWorkspaceId(), context);
        indexSourceJars(context);
    }

    public void removeWorkspace(String workspaceId) {
        if (workspaceId != null && workspaces.remove(workspaceId) != null) {
            jarToSourceJar.clear();
            for (WorkspaceContext remaining : workspaces.values()) {
                indexSourceJars(remaining);
            }
        }
    }

    public Collection<WorkspaceContext> getWorkspaces() {
        return workspaces.values();
    }

    public Optional<WorkspaceContext> findWorkspaceForFile(Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        WorkspaceContext best = null;
        int bestLen = -1;
        for (WorkspaceContext ctx : workspaces.values()) {
            Collection<Path> candidateRoots = new ArrayList<>();
            if (ctx.getProjectRoot() != null) {
                candidateRoots.add(Path.of(ctx.getProjectRoot()));
            }
            for (ModuleInfo module : ctx.getModules()) {
                if (module.getRootDir() != null) {
                    candidateRoots.add(Path.of(module.getRootDir()));
                }
            }
            for (Path root : candidateRoots) {
                Path normalizedRoot = root.toAbsolutePath().normalize();
                if (normalized.startsWith(normalizedRoot)) {
                    int len = normalizedRoot.toString().length();
                    if (len > bestLen) {
                        best = ctx;
                        bestLen = len;
                    }
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Selects the Gradle/Maven module that owns a file, falling back to the deepest module root.
     */
    public Optional<ModuleInfo> findModuleForFile(WorkspaceContext context, Path file) {
        if (context == null || file == null) {
            return Optional.empty();
        }
        Path normalized = file.toAbsolutePath().normalize();
        ModuleInfo best = null;
        int bestLen = -1;
        for (ModuleInfo module : context.getModules()) {
            List<String> roots = new ArrayList<>();
            roots.addAll(module.getSourceRoots());
            roots.addAll(module.getGeneratedSourceRoots());
            roots.addAll(module.getTestSourceRoots());
            roots.addAll(module.getTestGeneratedSourceRoots());
            for (String rawRoot : roots) {
                Path root = Path.of(rawRoot).toAbsolutePath().normalize();
                if (normalized.startsWith(root) && root.toString().length() > bestLen) {
                    best = module;
                    bestLen = root.toString().length();
                }
            }
            if (module.getRootDir() != null) {
                Path root = Path.of(module.getRootDir()).toAbsolutePath().normalize();
                if (normalized.startsWith(root) && root.toString().length() > bestLen) {
                    best = module;
                    bestLen = root.toString().length();
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Whether a file belongs to a module's test or generated-test source roots.
     */
    public boolean isTestFile(ModuleInfo module, Path file) {
        if (module == null || file == null) {
            return false;
        }
        Path normalized = file.toAbsolutePath().normalize();
        return module.getTestSourceRoots().stream().anyMatch(
                root -> normalized.startsWith(Path.of(root).toAbsolutePath().normalize())
        ) || module.getTestGeneratedSourceRoots().stream().anyMatch(
                root -> normalized.startsWith(Path.of(root).toAbsolutePath().normalize())
        );
    }

    /**
     * Collects the classpath visible from a single module instead of flattening every module.
     */
    public List<Path> collectClasspath(WorkspaceContext context, ModuleInfo module, boolean test) {
        if (module == null) {
            return collectClasspath(context);
        }
        Set<Path> cp = new LinkedHashSet<>();
        addExistingPaths(module.getClasspath(), cp);
        addExistingPaths(module.getClassesDirs(), cp);
        if (module.getOutputDir() != null) {
            addExistingPaths(List.of(module.getOutputDir()), cp);
        }
        if (test) {
            addExistingPaths(module.getTestClasspath(), cp);
            addExistingPaths(module.getTestClassesDirs(), cp);
        }
        for (ModuleInfo dependency : projectDependencies(context, module)) {
            addExistingPaths(dependency.getClassesDirs(), cp);
            if (dependency.getOutputDir() != null) {
                addExistingPaths(List.of(dependency.getOutputDir()), cp);
            }
        }
        return new ArrayList<>(cp);
    }

    /**
     * Collects the runtime classpath for running/debugging a single module, respecting
     * {@code runtime} vs {@code testRuntime} scopes and falling back to compile classpath when
     * runtime lists are not populated.
     */
    public List<Path> collectRuntimeClasspath(WorkspaceContext context, ModuleInfo module, boolean test) {
        if (module == null) {
            return collectClasspath(context);
        }
        Set<Path> cp = new LinkedHashSet<>();
        if (test) {
            if (module.getTestRuntimeClasspath() != null && !module.getTestRuntimeClasspath().isEmpty()) {
                addExistingPaths(module.getTestRuntimeClasspath(), cp);
            } else {
                addExistingPaths(module.getClasspath(), cp);
                addExistingPaths(module.getRuntimeClasspath(), cp);
                addExistingPaths(module.getTestClasspath(), cp);
            }
            addExistingPaths(module.getClassesDirs(), cp);
            addExistingPaths(module.getTestClassesDirs(), cp);
        } else {
            if (module.getRuntimeClasspath() != null && !module.getRuntimeClasspath().isEmpty()) {
                addExistingPaths(module.getRuntimeClasspath(), cp);
            } else {
                addExistingPaths(module.getClasspath(), cp);
            }
            addExistingPaths(module.getClassesDirs(), cp);
        }
        if (module.getOutputDir() != null) {
            addExistingPaths(List.of(module.getOutputDir()), cp);
        }
        for (ModuleInfo dependency : projectDependencies(context, module)) {
            addExistingPaths(dependency.getClassesDirs(), cp);
            if (dependency.getOutputDir() != null) {
                addExistingPaths(List.of(dependency.getOutputDir()), cp);
            }
        }
        return new ArrayList<>(cp);
    }

    /**
     * Returns the owning module followed by all workspace modules it transitively depends on.
     */
    public List<ModuleInfo> collectVisibleModules(WorkspaceContext context, ModuleInfo module) {
        if (context == null || module == null) {
            return List.of();
        }
        List<ModuleInfo> visible = new ArrayList<>();
        visible.add(module);
        visible.addAll(projectDependencies(context, module));
        return visible;
    }

    /**
     * Collects source roots for the owning module and its project dependencies.
     */
    public List<Path> collectSourceRoots(WorkspaceContext context, ModuleInfo module, boolean test) {
        if (module == null) {
            return collectAllSourceRoots(context);
        }
        Set<Path> roots = new LinkedHashSet<>();
        addFocusedSourceRoots(module, test, roots);
        for (ModuleInfo dependency : projectDependencies(context, module)) {
            addFocusedSourceRoots(dependency, false, roots);
        }
        return new ArrayList<>(roots);
    }

    /**
     * Collects annotation processor paths for the owning module and its project dependencies.
     */
    public List<Path> collectAnnotationProcessorPath(WorkspaceContext context, ModuleInfo module) {
        if (module == null) {
            return collectAnnotationProcessorPath(context);
        }
        Set<Path> paths = new LinkedHashSet<>();
        addExistingPaths(module.getAnnotationProcessorPath(), paths);
        addExistingPaths(module.getClasspath(), paths);
        addExistingPaths(module.getTestClasspath(), paths);
        for (ModuleInfo dependency : projectDependencies(context, module)) {
            addExistingPaths(dependency.getAnnotationProcessorPath(), paths);
            addExistingPaths(dependency.getClasspath(), paths);
        }
        return new ArrayList<>(paths);
    }

    private void addFocusedSourceRoots(ModuleInfo module, boolean test, Set<Path> roots) {
        addExistingDirs(module.getSourceRoots(), roots);
        if (module.getGeneratedSourceRoots() != null && !module.getGeneratedSourceRoots().isEmpty()) {
            addExistingDirs(module.getGeneratedSourceRoots(), roots);
        } else if (module.getRootDir() != null) {
            Path root = Path.of(module.getRootDir());
            addExistingDirs(List.of(
                    root.resolve("target/generated-sources/annotations").toString(),
                    root.resolve("build/generated/sources/annotationProcessor/java/main").toString()
            ), roots);
        }
        if (test) {
            addExistingDirs(module.getTestSourceRoots(), roots);
            if (module.getTestGeneratedSourceRoots() != null && !module.getTestGeneratedSourceRoots().isEmpty()) {
                addExistingDirs(module.getTestGeneratedSourceRoots(), roots);
            } else if (module.getRootDir() != null) {
                Path root = Path.of(module.getRootDir());
                addExistingDirs(List.of(
                        root.resolve("target/generated-test-sources/test-annotations").toString(),
                        root.resolve("build/generated/sources/annotationProcessor/java/test").toString()
                ), roots);
            }
        }
    }

    /**
     * Walks the module graph breadth-first from {@code module} and returns every other workspace module it
     * depends on, transitively (including reactor modules reached through transitive {@code children} nodes).
     * Importers identify project dependencies in one of two ways:
     * <ul>
     *   <li>Gradle: the synthetic group {@code "project"} plus the module name as artifactId.</li>
     *   <li>Maven: the reactor module's real {@code groupId:artifactId}, where the module name is the
     *   artifactId. Such siblings are kept out of the classpath, so they can only be resolved from their
     *   source roots.</li>
     * </ul>
     */
    private static List<ModuleInfo> projectDependencies(
            WorkspaceContext context,
            ModuleInfo module
    ) {
        if (context == null || module == null) {
            return List.of();
        }
        Map<String, ModuleInfo> byName = new LinkedHashMap<>();
        Map<String, ModuleInfo> byCoordinates = new LinkedHashMap<>();
        for (ModuleInfo candidate : context.getModules()) {
            byName.put(candidate.getName(), candidate);
            if (candidate.getGroupId() != null && !candidate.getGroupId().isBlank()
                    && candidate.getName() != null) {
                byCoordinates.putIfAbsent(candidate.getGroupId() + ":" + candidate.getName(), candidate);
            }
        }
        List<ModuleInfo> result = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();
        ArrayDeque<ModuleInfo> queue = new ArrayDeque<>();
        queue.add(module);
        visited.add(module.getName());
        while (!queue.isEmpty()) {
            ModuleInfo current = queue.removeFirst();
            collectProjectTargetsFromDeps(current.getDependencies(), byName, byCoordinates, visited, result, queue);
        }
        return result;
    }

    private static void collectProjectTargetsFromDeps(
            List<DependencyInfo> dependencies,
            Map<String, ModuleInfo> byName,
            Map<String, ModuleInfo> byCoordinates,
            Set<String> visited,
            List<ModuleInfo> result,
            ArrayDeque<ModuleInfo> queue
    ) {
        if (dependencies == null) {
            return;
        }
        for (DependencyInfo dependency : dependencies) {
            if (dependency == null) {
                continue;
            }
            ModuleInfo target = workspaceModule(byName, byCoordinates, dependency);
            if (target != null && visited.add(target.getName())) {
                result.add(target);
                queue.addLast(target);
            }
            if (dependency.getChildren() != null && !dependency.getChildren().isEmpty()) {
                collectProjectTargetsFromDeps(dependency.getChildren(), byName, byCoordinates, visited, result, queue);
            }
        }
    }

    private static ModuleInfo workspaceModule(
            Map<String, ModuleInfo> byName,
            Map<String, ModuleInfo> byCoordinates,
            DependencyInfo dependency
    ) {
        if (dependency == null) {
            return null;
        }
        if (GRADLE_PROJECT_GROUP.equals(dependency.getGroupId())) {
            return byName.get(dependency.getArtifactId());
        }
        if (dependency.getGroupId() == null || dependency.getGroupId().isBlank()
                || dependency.getArtifactId() == null || dependency.getArtifactId().isBlank()) {
            return null;
        }
        return byCoordinates.get(dependency.getGroupId() + ":" + dependency.getArtifactId());
    }

    private static void addExistingPaths(List<String> rawPaths, Set<Path> out) {
        if (rawPaths == null) {
            return;
        }
        for (String rawPath : rawPaths) {
            Path path = Path.of(rawPath).toAbsolutePath().normalize();
            if (Files.exists(path)) {
                out.add(path);
            }
        }
    }

    public List<Path> collectAllSourceRoots(WorkspaceContext context) {
        Set<Path> roots = new LinkedHashSet<>();
        if (context == null) {
            return List.of();
        }
        for (ModuleInfo module : context.getModules()) {
            addExistingDirs(module.getSourceRoots(), roots);
            addExistingDirs(module.getTestSourceRoots(), roots);
            if (module.getGeneratedSourceRoots() != null && !module.getGeneratedSourceRoots().isEmpty()) {
                addExistingDirs(module.getGeneratedSourceRoots(), roots);
            } else if (module.getRootDir() != null) {
                Path root = Path.of(module.getRootDir());
                addExistingDirs(List.of(
                        root.resolve("target/generated-sources/annotations").toString(),
                        root.resolve("build/generated/sources/annotationProcessor/java/main").toString()
                ), roots);
            }
            if (module.getTestGeneratedSourceRoots() != null && !module.getTestGeneratedSourceRoots().isEmpty()) {
                addExistingDirs(module.getTestGeneratedSourceRoots(), roots);
            } else if (module.getRootDir() != null) {
                Path root = Path.of(module.getRootDir());
                addExistingDirs(List.of(
                        root.resolve("target/generated-test-sources/test-annotations").toString(),
                        root.resolve("build/generated/sources/annotationProcessor/java/test").toString()
                ), roots);
            }
        }
        return new ArrayList<>(roots);
    }

    private static void addExistingDirs(List<String> rawDirs, Set<Path> out) {
        if (rawDirs == null) {
            return;
        }
        for (String d : rawDirs) {
            Path p = Path.of(d).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) {
                out.add(p);
            }
        }
    }

    public List<Path> collectAllJavaSourceFiles(WorkspaceContext context) {
        Set<Path> files = new LinkedHashSet<>();
        if (context == null) {
            return List.of();
        }
        for (ModuleInfo module : context.getModules()) {
            collectFromRoots(module.getSourceRoots(), files);
            collectFromRoots(module.getTestSourceRoots(), files);
            if (module.getGeneratedSourceRoots() != null && !module.getGeneratedSourceRoots().isEmpty()) {
                collectFromRoots(module.getGeneratedSourceRoots(), files);
            } else if (module.getRootDir() != null) {
                Path root = Path.of(module.getRootDir());
                collectFromRoots(List.of(
                        root.resolve("target/generated-sources/annotations").toString(),
                        root.resolve("build/generated/sources/annotationProcessor/java/main").toString()
                ), files);
            }
            if (module.getTestGeneratedSourceRoots() != null && !module.getTestGeneratedSourceRoots().isEmpty()) {
                collectFromRoots(module.getTestGeneratedSourceRoots(), files);
            } else if (module.getRootDir() != null) {
                Path root = Path.of(module.getRootDir());
                collectFromRoots(List.of(
                        root.resolve("target/generated-test-sources/test-annotations").toString(),
                        root.resolve("build/generated/sources/annotationProcessor/java/test").toString()
                ), files);
            }
        }
        return new ArrayList<>(files);
    }

    public List<Path> collectClasspath(WorkspaceContext context) {
        Set<Path> cp = new LinkedHashSet<>();
        if (context == null || context.getModules() == null) {
            return List.of();
        }
        for (ModuleInfo module : context.getModules()) {
            if (module == null || module.getClasspath() == null) {
                continue;
            }
            for (String entry : module.getClasspath()) {
                if (entry == null || entry.isBlank()) {
                    continue;
                }
                Path p = Path.of(entry);
                if (Files.exists(p)) {
                    cp.add(p.toAbsolutePath().normalize());
                }
            }
        }
        return new ArrayList<>(cp);
    }

    public List<Path> collectAnnotationProcessorPath(WorkspaceContext context) {
        Set<Path> ap = new LinkedHashSet<>();
        if (context == null) {
            return List.of();
        }
        for (ModuleInfo module : context.getModules()) {
            if (module.getAnnotationProcessorPath() != null) {
                for (String entry : module.getAnnotationProcessorPath()) {
                    Path p = Path.of(entry);
                    if (Files.exists(p)) {
                        ap.add(p.toAbsolutePath().normalize());
                    }
                }
            }
            // Also include classpath & testClasspath JARs so compileOnly/testCompileOnly/provided Lombok & APT JARs are discovered
            for (String entry : module.getClasspath()) {
                Path p = Path.of(entry);
                if (Files.exists(p)) {
                    ap.add(p.toAbsolutePath().normalize());
                }
            }
            if (module.getTestClasspath() != null) {
                for (String entry : module.getTestClasspath()) {
                    Path p = Path.of(entry);
                    if (Files.exists(p)) {
                        ap.add(p.toAbsolutePath().normalize());
                    }
                }
            }
        }
        return new ArrayList<>(ap);
    }

    public Optional<Path> findSourceJarForBinaryJar(Path binaryJar) {
        Path normalized = binaryJar.toAbsolutePath().normalize();
        Path mapped = jarToSourceJar.get(normalized.toString());
        if (mapped != null && Files.exists(mapped)) {
            return Optional.of(mapped);
        }
        String fileName = normalized.getFileName().toString();
        if (fileName.endsWith(".jar")) {
            Path sibling = normalized.getParent().resolve(
                    fileName.substring(0, fileName.length() - 4) + "-sources.jar"
            );
            if (Files.exists(sibling)) {
                return Optional.of(sibling);
            }
        }
        return Optional.empty();
    }

    public Set<Path> getAllKnownSourceJars() {
        Set<Path> result = new LinkedHashSet<>();
        for (WorkspaceContext ctx : workspaces.values()) {
            for (ModuleInfo m : ctx.getModules()) {
                for (String sj : m.getSourceJars()) {
                    Path p = Path.of(sj);
                    if (Files.exists(p)) {
                        result.add(p);
                    }
                }
            }
        }
        return result;
    }

    private void indexSourceJars(WorkspaceContext context) {
        for (ModuleInfo module : context.getModules()) {
            for (String srcJarStr : module.getSourceJars()) {
                Path srcJar = Path.of(srcJarStr).toAbsolutePath().normalize();
                if (!Files.exists(srcJar)) {
                    continue;
                }
                String srcName = srcJar.getFileName().toString();
                if (srcName.endsWith("-sources.jar")) {
                    String expectedBinName = srcName.substring(0, srcName.length() - "-sources.jar".length()) + ".jar";
                    for (String cpStr : module.getClasspath()) {
                        Path cp = Path.of(cpStr).toAbsolutePath().normalize();
                        if (cp.getFileName().toString().equals(expectedBinName)) {
                            jarToSourceJar.put(cp.toString(), srcJar);
                        }
                    }
                    if (module.getTestClasspath() != null) {
                        for (String cpStr : module.getTestClasspath()) {
                            Path cp = Path.of(cpStr).toAbsolutePath().normalize();
                            if (cp.getFileName().toString().equals(expectedBinName)) {
                                jarToSourceJar.put(cp.toString(), srcJar);
                            }
                        }
                    }
                }
            }
        }
    }

    private static void collectFromRoots(List<String> roots, Set<Path> out) {
        for (String root : roots) {
            Path dir = Path.of(root);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> stream = Files.walk(dir)) {
                stream.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".java"))
                        .forEach(p -> out.add(p.toAbsolutePath().normalize()));
            } catch (IOException e) {
                System.err.println("[kb-java-server] Failed to scan source root " + dir + ": " + e.getMessage());
            }
        }
    }
}
