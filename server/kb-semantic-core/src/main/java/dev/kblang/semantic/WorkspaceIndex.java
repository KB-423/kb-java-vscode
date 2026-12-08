package dev.kblang.semantic;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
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
        if (workspaceId != null) {
            workspaces.remove(workspaceId);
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
            if (ctx.getProjectRoot() == null) {
                continue;
            }
            Path root = Path.of(ctx.getProjectRoot()).toAbsolutePath().normalize();
            if (normalized.startsWith(root)) {
                int len = root.toString().length();
                if (len > bestLen) {
                    best = ctx;
                    bestLen = len;
                }
            }
        }
        return Optional.ofNullable(best);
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
                        root.resolve("target/generated-test-sources/test-annotations").toString(),
                        root.resolve("build/generated/sources/annotationProcessor/java/main").toString(),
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
                        root.resolve("target/generated-test-sources/test-annotations").toString(),
                        root.resolve("build/generated/sources/annotationProcessor/java/main").toString(),
                        root.resolve("build/generated/sources/annotationProcessor/java/test").toString()
                ), files);
            }
        }
        return new ArrayList<>(files);
    }

    public List<Path> collectClasspath(WorkspaceContext context) {
        Set<Path> cp = new LinkedHashSet<>();
        if (context == null) {
            return List.of();
        }
        for (ModuleInfo module : context.getModules()) {
            for (String entry : module.getClasspath()) {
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
            // Also include classpath JARs so compileOnly/provided Lombok & APT JARs are discovered
            for (String entry : module.getClasspath()) {
                Path p = Path.of(entry);
                if (Files.exists(p)) {
                    ap.add(p.toAbsolutePath().normalize());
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
