package dev.kblang.semantic;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Asynchronous global index of class/interface/enum names across workspace sources,
 * dependency JARs, and JDK modules. Powers auto-import completion, quick fixes, and {@code workspace/symbol}.
 */
public class GlobalClassIndex {

    public enum SourceOrigin {
        WORKSPACE,
        DEPENDENCY_JAR,
        JDK
    }

    public record ClassEntry(
            String simpleName,
            String packageName,
            String fqn,
            SourceOrigin origin,
            String locationUri,
            boolean isAnnotation
    ) {
    }

    private final Map<String, ClassEntry> workspaceClasses = new ConcurrentHashMap<>();
    private final Map<String, ClassEntry> jarClasses = new ConcurrentHashMap<>();
    private final Map<String, ClassEntry> jdkClasses = new ConcurrentHashMap<>();
    private final Map<Path, Map<String, ClassEntry>> sourceRootClasses = new ConcurrentHashMap<>();
    private final Map<Path, Map<String, ClassEntry>> jarFileClasses = new ConcurrentHashMap<>();
    private volatile boolean jdkIndexed = false;

    public void reindexWorkspaceAsync(WorkspaceIndex workspaceIndex) {
        CompletableFuture.runAsync(() -> {
            ensureJdkIndexed();
            reindexWorkspaceSync(workspaceIndex);
        });
    }

    public void reindexWorkspaceSync(WorkspaceIndex workspaceIndex) {
        ensureJdkIndexed();
        Map<String, ClassEntry> newWs = new LinkedHashMap<>();
        Map<String, ClassEntry> newJars = new LinkedHashMap<>();
        Map<Path, Map<String, ClassEntry>> newBySourceRoot = new LinkedHashMap<>();
        Map<Path, Map<String, ClassEntry>> newByJar = new LinkedHashMap<>();
        Set<Path> scannedRoots = new java.util.LinkedHashSet<>();
        Set<Path> scannedJars = new java.util.LinkedHashSet<>();

        for (WorkspaceContext ctx : workspaceIndex.getWorkspaces()) {
            for (ModuleInfo mod : ctx.getModules()) {
                indexSourceRoots(mod.getSourceRoots(), scannedRoots, newBySourceRoot, newWs);
                if (mod.getGeneratedSourceRoots() != null && !mod.getGeneratedSourceRoots().isEmpty()) {
                    indexSourceRoots(mod.getGeneratedSourceRoots(), scannedRoots, newBySourceRoot, newWs);
                } else if (mod.getRootDir() != null) {
                    Path root = Path.of(mod.getRootDir());
                    indexSourceRoots(List.of(
                            root.resolve("target/generated-sources/annotations").toString(),
                            root.resolve("build/generated/sources/annotationProcessor/java/main").toString()
                    ), scannedRoots, newBySourceRoot, newWs);
                }
                indexSourceRoots(mod.getTestSourceRoots(), scannedRoots, newBySourceRoot, null);
                if (mod.getTestGeneratedSourceRoots() != null && !mod.getTestGeneratedSourceRoots().isEmpty()) {
                    indexSourceRoots(mod.getTestGeneratedSourceRoots(), scannedRoots, newBySourceRoot, null);
                } else if (mod.getRootDir() != null) {
                    Path root = Path.of(mod.getRootDir());
                    indexSourceRoots(List.of(
                            root.resolve("target/generated-test-sources/test-annotations").toString(),
                            root.resolve("build/generated/sources/annotationProcessor/java/test").toString()
                    ), scannedRoots, newBySourceRoot, null);
                }

                indexJars(mod.getClasspath(), scannedJars, newByJar, newJars);
                indexJars(mod.getTestClasspath(), scannedJars, newByJar, null);
            }
        }

        workspaceClasses.clear();
        workspaceClasses.putAll(newWs);
        jarClasses.clear();
        jarClasses.putAll(newJars);
        sourceRootClasses.clear();
        sourceRootClasses.putAll(newBySourceRoot);
        jarFileClasses.clear();
        jarFileClasses.putAll(newByJar);
    }

    private static void indexSourceRoots(
            List<String> rawRoots,
            Set<Path> scannedRoots,
            Map<Path, Map<String, ClassEntry>> bySourceRoot,
            Map<String, ClassEntry> flatTarget
    ) {
        if (rawRoots == null) {
            return;
        }
        for (String rootStr : rawRoots) {
            Path root = Path.of(rootStr).toAbsolutePath().normalize();
            if (scannedRoots.add(root)) {
                Map<String, ClassEntry> perRoot = new LinkedHashMap<>();
                scanJavaSourceRoot(root, perRoot);
                if (!perRoot.isEmpty()) {
                    bySourceRoot.put(root, perRoot);
                    if (flatTarget != null) {
                        for (Map.Entry<String, ClassEntry> e : perRoot.entrySet()) {
                            flatTarget.putIfAbsent(e.getKey(), e.getValue());
                        }
                    }
                }
            }
        }
    }

    private static void indexJars(
            List<String> rawJars,
            Set<Path> scannedJars,
            Map<Path, Map<String, ClassEntry>> byJar,
            Map<String, ClassEntry> flatTarget
    ) {
        if (rawJars == null) {
            return;
        }
        for (String cpStr : rawJars) {
            Path cp = Path.of(cpStr).toAbsolutePath().normalize();
            if (cpStr.endsWith(".jar") && Files.isRegularFile(cp) && scannedJars.add(cp)) {
                Map<String, ClassEntry> perJar = new LinkedHashMap<>();
                scanJar(cp, perJar);
                if (!perJar.isEmpty()) {
                    byJar.put(cp, perJar);
                    if (flatTarget != null) {
                        for (Map.Entry<String, ClassEntry> e : perJar.entrySet()) {
                            flatTarget.putIfAbsent(e.getKey(), e.getValue());
                        }
                    }
                }
            }
        }
    }

    public List<ClassEntry> searchByPrefix(String prefix, String currentPackage, int limit) {
        return searchByPrefix(prefix, currentPackage, limit, null, null);
    }

    /**
     * Searches visible workspace source classes, visible dependency JAR classes, and JDK classes.
     * When {@code visibleSourceRoots} / {@code visibleJars} are non-null, only classes from those
     * roots/JARs are returned, enforcing strict module and main/test scope isolation.
     */
    public List<ClassEntry> searchByPrefix(
            String prefix,
            String currentPackage,
            int limit,
            Set<Path> visibleSourceRoots,
            Set<Path> visibleJars
    ) {
        ensureJdkIndexed();
        String lower = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        Map<String, ClassEntry> dedup = new LinkedHashMap<>();
        collectVisible(visibleSourceRoots, sourceRootClasses, workspaceClasses, lower, false, dedup);
        collectVisible(visibleJars, jarFileClasses, jarClasses, lower, false, dedup);
        collectMatchingDedup(jdkClasses, lower, false, dedup);

        List<ClassEntry> candidates = new ArrayList<>(dedup.values());
        candidates.sort(Comparator
                .comparingInt((ClassEntry e) -> score(e, lower, currentPackage))
                .thenComparing(ClassEntry::simpleName)
                .thenComparing(ClassEntry::fqn));

        if (candidates.size() > limit) {
            return candidates.subList(0, limit);
        }
        return candidates;
    }

    /**
     * Searches only source classes.
     */
    public List<ClassEntry> searchWorkspaceByPrefix(String prefix, String currentPackage, int limit) {
        String lower = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<ClassEntry> candidates = new ArrayList<>();
        collectMatching(workspaceClasses, lower, candidates);
        candidates.sort(Comparator
                .comparingInt((ClassEntry e) -> score(e, lower, currentPackage))
                .thenComparing(ClassEntry::simpleName)
                .thenComparing(ClassEntry::fqn));
        if (candidates.size() > limit) {
            return candidates.subList(0, limit);
        }
        return candidates;
    }

    public List<ClassEntry> searchAnnotationsByPrefix(String prefix, String currentPackage, int limit) {
        return searchAnnotationsByPrefix(prefix, currentPackage, limit, null, null);
    }

    public List<ClassEntry> searchAnnotationsByPrefix(
            String prefix,
            String currentPackage,
            int limit,
            Set<Path> visibleSourceRoots,
            Set<Path> visibleJars
    ) {
        ensureJdkIndexed();
        String lower = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        Map<String, ClassEntry> dedup = new LinkedHashMap<>();
        collectVisible(visibleSourceRoots, sourceRootClasses, workspaceClasses, lower, true, dedup);
        collectVisible(visibleJars, jarFileClasses, jarClasses, lower, true, dedup);
        collectMatchingDedup(jdkClasses, lower, true, dedup);

        List<ClassEntry> candidates = new ArrayList<>(dedup.values());
        candidates.sort(Comparator
                .comparingInt((ClassEntry e) -> scoreAnnotation(e, lower, currentPackage))
                .thenComparing(ClassEntry::simpleName)
                .thenComparing(ClassEntry::fqn));

        if (candidates.size() > limit) {
            return candidates.subList(0, limit);
        }
        return candidates;
    }

    private static void collectVisible(
            Set<Path> visibleKeys,
            Map<Path, Map<String, ClassEntry>> scopedMap,
            Map<String, ClassEntry> fallbackAll,
            String lowerPrefix,
            boolean annotationsOnly,
            Map<String, ClassEntry> out
    ) {
        if (visibleKeys == null) {
            collectMatchingDedup(fallbackAll, lowerPrefix, annotationsOnly, out);
            return;
        }
        for (Path key : visibleKeys) {
            Map<String, ClassEntry> bucket = scopedMap.get(key.toAbsolutePath().normalize());
            if (bucket != null) {
                collectMatchingDedup(bucket, lowerPrefix, annotationsOnly, out);
            }
        }
    }

    private static void collectMatchingDedup(
            Map<String, ClassEntry> map,
            String lowerPrefix,
            boolean annotationsOnly,
            Map<String, ClassEntry> out
    ) {
        for (ClassEntry e : map.values()) {
            if (annotationsOnly && !e.isAnnotation()) {
                continue;
            }
            if (lowerPrefix.isEmpty() || e.simpleName().toLowerCase(Locale.ROOT).startsWith(lowerPrefix)) {
                out.putIfAbsent(e.fqn(), e);
            }
        }
    }

    private static int scoreAnnotation(ClassEntry e, String lowerPrefix, String currentPackage) {
        int s = score(e, lowerPrefix, currentPackage);
        if ("java.lang.Override".equals(e.fqn())
                || "java.lang.SuppressWarnings".equals(e.fqn())
                || "java.lang.Deprecated".equals(e.fqn())
                || "java.lang.FunctionalInterface".equals(e.fqn())) {
            s -= 20;
        }
        return s;
    }

    public List<ClassEntry> findExactBySimpleName(String simpleName) {
        return findExactBySimpleName(simpleName, null, null);
    }

    public List<ClassEntry> findExactBySimpleName(
            String simpleName,
            Set<Path> visibleSourceRoots,
            Set<Path> visibleJars
    ) {
        ensureJdkIndexed();
        Map<String, ClassEntry> dedup = new LinkedHashMap<>();
        collectExactVisible(visibleSourceRoots, sourceRootClasses, workspaceClasses, simpleName, dedup);
        collectExactVisible(visibleJars, jarFileClasses, jarClasses, simpleName, dedup);
        for (ClassEntry e : jdkClasses.values()) {
            if (e.simpleName().equals(simpleName)) {
                dedup.putIfAbsent(e.fqn(), e);
            }
        }
        List<ClassEntry> matches = new ArrayList<>(dedup.values());
        matches.sort(Comparator.comparingInt(e -> score(e, simpleName.toLowerCase(Locale.ROOT), "")));
        return matches;
    }

    private static void collectExactVisible(
            Set<Path> visibleKeys,
            Map<Path, Map<String, ClassEntry>> scopedMap,
            Map<String, ClassEntry> fallbackAll,
            String simpleName,
            Map<String, ClassEntry> out
    ) {
        if (visibleKeys == null) {
            for (ClassEntry e : fallbackAll.values()) {
                if (e.simpleName().equals(simpleName)) {
                    out.putIfAbsent(e.fqn(), e);
                }
            }
            return;
        }
        for (Path key : visibleKeys) {
            Map<String, ClassEntry> bucket = scopedMap.get(key.toAbsolutePath().normalize());
            if (bucket == null) {
                continue;
            }
            for (ClassEntry e : bucket.values()) {
                if (e.simpleName().equals(simpleName)) {
                    out.putIfAbsent(e.fqn(), e);
                }
            }
        }
    }

    public List<ClassEntry> searchWorkspaceSymbols(String query, int limit) {
        String lower = query == null ? "" : query.toLowerCase(Locale.ROOT);
        List<ClassEntry> matches = new ArrayList<>();
        for (ClassEntry e : workspaceClasses.values()) {
            if (lower.isEmpty()
                    || e.simpleName().toLowerCase(Locale.ROOT).contains(lower)
                    || e.fqn().toLowerCase(Locale.ROOT).contains(lower)) {
                matches.add(e);
            }
        }
        matches.sort(Comparator.comparing(ClassEntry::simpleName));
        if (matches.size() > limit) {
            return matches.subList(0, limit);
        }
        return matches;
    }

    private static void collectMatching(
            Map<String, ClassEntry> map,
            String lowerPrefix,
            List<ClassEntry> out
    ) {
        for (ClassEntry e : map.values()) {
            if (lowerPrefix.isEmpty() || e.simpleName().toLowerCase(Locale.ROOT).startsWith(lowerPrefix)) {
                out.add(e);
            }
        }
    }

    private static int score(ClassEntry e, String lowerPrefix, String currentPackage) {
        int s = 0;
        if (!e.simpleName().toLowerCase(Locale.ROOT).equals(lowerPrefix)) {
            s += 10;
        }
        if (currentPackage != null && !currentPackage.isEmpty() && e.packageName().equals(currentPackage)) {
            s -= 5;
        }
        switch (e.origin()) {
            case WORKSPACE -> s += 0;
            case DEPENDENCY_JAR -> s += 2;
            case JDK -> {
                if (e.packageName().equals("java.lang") || e.packageName().equals("java.util")) {
                    s += 1;
                } else if (e.packageName().startsWith("java.")) {
                    s += 3;
                } else {
                    s += 6;
                }
            }
        }
        return s;
    }

    private static void scanJavaSourceRoot(Path root, Map<String, ClassEntry> out) {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .forEach(file -> {
                        Path rel = root.relativize(file);
                        String relStr = rel.toString().replace('\\', '/');
                        String withoutExt = relStr.substring(0, relStr.length() - 5);
                        int lastSlash = withoutExt.lastIndexOf('/');
                        String pkg = lastSlash > 0 ? withoutExt.substring(0, lastSlash).replace('/', '.') : "";
                        String simple = lastSlash >= 0 ? withoutExt.substring(lastSlash + 1) : withoutExt;
                        if (!"package-info".equals(simple) && !"module-info".equals(simple)) {
                            String fqn = pkg.isEmpty() ? simple : pkg + "." + simple;
                            boolean isAnno = false;
                            try {
                                String content = Files.readString(file);
                                isAnno = content.contains("@interface " + simple);
                            } catch (IOException ignored) {
                            }
                            out.putIfAbsent(fqn, new ClassEntry(
                                    simple, pkg, fqn, SourceOrigin.WORKSPACE, file.toUri().toString(), isAnno
                            ));
                        }
                    });
        } catch (IOException ignored) {
        }
    }

    private static void scanJar(Path jarPath, Map<String, ClassEntry> out) {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!entry.isDirectory() && name.endsWith(".class") && !name.contains("$")) {
                    boolean isAnno = false;
                    try (InputStream is = jar.getInputStream(entry)) {
                        isAnno = isAnnotationClassBytes(is);
                    } catch (IOException ignored) {
                    }
                    addClassEntry(name, SourceOrigin.DEPENDENCY_JAR, JarSourceResolver.toJarUri(jarPath, name), isAnno, out);
                }
            }
        } catch (IOException ignored) {
        }
    }

    private synchronized void ensureJdkIndexed() {
        if (jdkIndexed) {
            return;
        }
        try {
            FileSystem jrtFs = FileSystems.getFileSystem(URI.create("jrt:/"));
            Path modulesDir = jrtFs.getPath("modules");
            try (Stream<Path> modStream = Files.list(modulesDir)) {
                modStream.filter(Files::isDirectory).forEach(modDir -> {
                    String modName = modDir.getFileName().toString();
                    if (!modName.startsWith("java.") && !modName.startsWith("jdk.")) {
                        return;
                    }
                    try (Stream<Path> files = Files.walk(modDir)) {
                        files.filter(p -> p.toString().endsWith(".class"))
                                .forEach(p -> {
                                    String rel = modDir.relativize(p).toString().replace('\\', '/');
                                    if (!rel.contains("$")) {
                                        boolean isAnno = false;
                                        try (InputStream is = Files.newInputStream(p)) {
                                            isAnno = isAnnotationClassBytes(is);
                                        } catch (IOException ignored) {
                                        }
                                        addClassEntry(rel, SourceOrigin.JDK,
                                                JarSourceResolver.toJrtUri(modName, rel), isAnno, jdkClasses);
                                    }
                                });
                    } catch (IOException ignored) {
                    }
                });
            }
        } catch (Exception e) {
            System.err.println("[kb-java-server] Failed to index JDK modules: " + e.getMessage());
        }
        jdkIndexed = true;
    }

    private static final Set<String> EXCLUDED_PREFIXES = Set.of(
            "sun/", "com/sun/", "jdk/internal/", "META-INF/", "module-info", "package-info"
    );

    private static void addClassEntry(
            String internalPath,
            SourceOrigin origin,
            String locationUri,
            boolean isAnnotation,
            Map<String, ClassEntry> out
    ) {
        for (String excluded : EXCLUDED_PREFIXES) {
            if (internalPath.startsWith(excluded)) {
                return;
            }
        }
        String withoutExt = internalPath.substring(0, internalPath.length() - 6);
        int lastSlash = withoutExt.lastIndexOf('/');
        if (lastSlash <= 0) {
            return; // skip default-package internal classes
        }
        String pkg = withoutExt.substring(0, lastSlash).replace('/', '.');
        String simple = withoutExt.substring(lastSlash + 1);
        String fqn = pkg + "." + simple;
        out.putIfAbsent(fqn, new ClassEntry(simple, pkg, fqn, origin, locationUri, isAnnotation));
    }

    /**
     * Reads JVM classfile header up to {@code access_flags} to detect {@code ACC_ANNOTATION (0x2000)}.
     */
    private static boolean isAnnotationClassBytes(InputStream raw) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(raw, 512));
        int magic = in.readInt();
        if (magic != 0xCAFEBABE) {
            return false;
        }
        in.readUnsignedShort(); // minor
        in.readUnsignedShort(); // major
        int cpCount = in.readUnsignedShort();
        for (int i = 1; i < cpCount; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> { // Utf8
                    int len = in.readUnsignedShort();
                    in.skipBytes(len);
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
                case 5, 6 -> { // Long, Double occupy 2 slots
                    in.skipBytes(8);
                    i++;
                }
                case 7, 8, 16, 19, 20 -> in.skipBytes(2);
                case 15 -> in.skipBytes(3);
                default -> {
                    return false;
                }
            }
        }
        int accessFlags = in.readUnsignedShort();
        return (accessFlags & 0x2000) != 0;
    }
}
