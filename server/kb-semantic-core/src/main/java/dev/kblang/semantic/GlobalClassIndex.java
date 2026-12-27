package dev.kblang.semantic;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.DiskBackedSharedJarIndex;
import dev.kblang.api.plugin.SharedJarIndex;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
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

    private volatile Map<String, ClassEntry> workspaceClasses = Map.of();
    private volatile Map<String, ClassEntry> jarClasses = Map.of();
    private final Map<String, ClassEntry> jdkClasses = new ConcurrentHashMap<>();
    private volatile Map<Path, Map<String, ClassEntry>> sourceRootClasses = Map.of();
    private volatile Map<Path, Map<String, ClassEntry>> jarFileClasses = Map.of();
    private final Object reindexLock = new Object();
    private volatile SharedJarIndex sharedJarIndex = DiskBackedSharedJarIndex.defaultInstance();
    private volatile boolean jdkIndexed = false;

    public void setSharedJarIndex(SharedJarIndex sharedJarIndex) {
        if (sharedJarIndex != null && sharedJarIndex != this.sharedJarIndex) {
            this.sharedJarIndex = sharedJarIndex;
            this.jdkIndexed = false;
            this.jdkClasses.clear();
        }
    }

    public SharedJarIndex getSharedJarIndex() {
        return sharedJarIndex;
    }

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

        synchronized (reindexLock) {
            this.workspaceClasses = java.util.Collections.unmodifiableMap(newWs);
            this.jarClasses = java.util.Collections.unmodifiableMap(newJars);
            this.sourceRootClasses = java.util.Collections.unmodifiableMap(newBySourceRoot);
            this.jarFileClasses = java.util.Collections.unmodifiableMap(newByJar);
        }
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

    private void indexJars(
            List<String> rawJars,
            Set<Path> scannedJars,
            Map<Path, Map<String, ClassEntry>> byJar,
            Map<String, ClassEntry> flatTarget
    ) {
        if (rawJars == null) {
            return;
        }
        SharedJarIndex jarIdx = this.sharedJarIndex;
        for (String cpStr : rawJars) {
            Path cp = Path.of(cpStr).toAbsolutePath().normalize();
            if (cpStr.endsWith(".jar") && Files.isRegularFile(cp) && scannedJars.add(cp)) {
                Map<String, SharedJarIndex.JarSymbolEntry> sharedEntries = jarIdx.getJarSymbols(cp);
                if (!sharedEntries.isEmpty()) {
                    Map<String, ClassEntry> perJar = new LinkedHashMap<>(sharedEntries.size());
                    for (SharedJarIndex.JarSymbolEntry se : sharedEntries.values()) {
                        ClassEntry ce = new ClassEntry(
                                se.simpleName(),
                                se.packageName(),
                                se.fqn(),
                                SourceOrigin.DEPENDENCY_JAR,
                                JarSourceResolver.toJarUri(cp, se.internalPath()),
                                se.isAnnotation()
                        );
                        perJar.put(se.fqn(), ce);
                    }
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
        String query = prefix == null ? "" : prefix;
        Map<String, ClassEntry> dedup = new LinkedHashMap<>();
        collectVisible(visibleSourceRoots, sourceRootClasses, workspaceClasses, query, false, dedup);
        collectVisible(visibleJars, jarFileClasses, jarClasses, query, false, dedup);
        collectMatchingDedup(jdkClasses, query, false, dedup);

        List<ClassEntry> candidates = new ArrayList<>(dedup.values());
        candidates.sort(Comparator
                .comparingInt((ClassEntry e) -> score(e, query, currentPackage))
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
        String query = prefix == null ? "" : prefix;
        List<ClassEntry> candidates = new ArrayList<>();
        collectMatching(workspaceClasses, query, candidates);
        candidates.sort(Comparator
                .comparingInt((ClassEntry e) -> score(e, query, currentPackage))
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
        String query = prefix == null ? "" : prefix;
        Map<String, ClassEntry> dedup = new LinkedHashMap<>();
        collectVisible(visibleSourceRoots, sourceRootClasses, workspaceClasses, query, true, dedup);
        collectVisible(visibleJars, jarFileClasses, jarClasses, query, true, dedup);
        collectMatchingDedup(jdkClasses, query, true, dedup);

        List<ClassEntry> candidates = new ArrayList<>(dedup.values());
        candidates.sort(Comparator
                .comparingInt((ClassEntry e) -> scoreAnnotation(e, query, currentPackage))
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
            String query,
            boolean annotationsOnly,
            Map<String, ClassEntry> out
    ) {
        if (visibleKeys == null) {
            collectMatchingDedup(fallbackAll, query, annotationsOnly, out);
            return;
        }
        for (Path key : visibleKeys) {
            Map<String, ClassEntry> bucket = scopedMap.get(key.toAbsolutePath().normalize());
            if (bucket != null) {
                collectMatchingDedup(bucket, query, annotationsOnly, out);
            }
        }
    }

    private static void collectMatchingDedup(
            Map<String, ClassEntry> map,
            String query,
            boolean annotationsOnly,
            Map<String, ClassEntry> out
    ) {
        for (ClassEntry e : map.values()) {
            if (annotationsOnly && !e.isAnnotation()) {
                continue;
            }
            if (query.isEmpty() || CamelCaseMatcher.matches(e.simpleName(), query)) {
                out.putIfAbsent(e.fqn(), e);
            }
        }
    }

    private static int scoreAnnotation(ClassEntry e, String query, String currentPackage) {
        int s = score(e, query, currentPackage);
        if ("java.lang.Override".equals(e.fqn())
                || "java.lang.SuppressWarnings".equals(e.fqn())
                || "java.lang.Deprecated".equals(e.fqn())
                || "java.lang.FunctionalInterface".equals(e.fqn())) {
            s -= 120;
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
        String raw = query == null ? "" : query.trim();
        String lower = raw.toLowerCase(Locale.ROOT);
        List<ClassEntry> matches = new ArrayList<>();
        for (ClassEntry e : workspaceClasses.values()) {
            if (raw.isEmpty()
                    || CamelCaseMatcher.matches(e.simpleName(), raw)
                    || e.simpleName().toLowerCase(Locale.ROOT).contains(lower)
                    || e.fqn().toLowerCase(Locale.ROOT).contains(lower)) {
                matches.add(e);
            }
        }
        matches.sort(Comparator
                .comparingInt((ClassEntry e) -> {
                    int camel = CamelCaseMatcher.matchScore(e.simpleName(), raw);
                    return camel >= 0 ? camel : 10_000;
                })
                .thenComparing(ClassEntry::simpleName));
        if (matches.size() > limit) {
            return matches.subList(0, limit);
        }
        return matches;
    }

    private static void collectMatching(
            Map<String, ClassEntry> map,
            String query,
            List<ClassEntry> out
    ) {
        for (ClassEntry e : map.values()) {
            if (query.isEmpty() || CamelCaseMatcher.matches(e.simpleName(), query)) {
                out.add(e);
            }
        }
    }

    private static int score(ClassEntry e, String query, String currentPackage) {
        int s = 0;
        if (query != null && !query.isEmpty()) {
            int match = CamelCaseMatcher.matchScore(e.simpleName(), query);
            if (match < 0) {
                s += 50_000;
            } else if (match < CamelCaseMatcher.TIER_PREFIX_CS) {
                // Exact match
                s += 0;
            } else if (match < CamelCaseMatcher.TIER_CAMEL_CS) {
                // Prefix match (case-sensitive slightly preferred over case-insensitive)
                s += 10_000 + (match >= CamelCaseMatcher.TIER_PREFIX_IC ? 100 : 0) + (match % 1000) / 10;
            } else if (match < CamelCaseMatcher.TIER_CAMEL_IC) {
                // Case-sensitive CamelCase match
                s += 20_000 + (match - CamelCaseMatcher.TIER_CAMEL_CS);
            } else {
                // Case-insensitive / lowercase CamelCase match
                s += 30_000 + (match - CamelCaseMatcher.TIER_CAMEL_IC);
            }
        }
        if (currentPackage != null && !currentPackage.isEmpty() && e.packageName().equals(currentPackage)) {
            s -= 500;
        }
        switch (e.origin()) {
            case WORKSPACE -> s += 0;
            case DEPENDENCY_JAR -> s += 200;
            case JDK -> {
                if ("java.lang.Object".equals(e.fqn()) && !"Object".equals(query)) {
                    s += 900;
                } else if (e.packageName().equals("java.lang") || e.packageName().equals("java.util")) {
                    s += 100;
                } else if (e.packageName().startsWith("java.")) {
                    s += 300;
                } else {
                    s += 600;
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

    private synchronized void ensureJdkIndexed() {
        if (jdkIndexed) {
            return;
        }
        Map<String, SharedJarIndex.JarSymbolEntry> sharedJdk = this.sharedJarIndex.getJdkSymbols();
        for (SharedJarIndex.JarSymbolEntry se : sharedJdk.values()) {
            jdkClasses.putIfAbsent(se.fqn(), new ClassEntry(
                    se.simpleName(),
                    se.packageName(),
                    se.fqn(),
                    SourceOrigin.JDK,
                    JarSourceResolver.toJrtUri(se.jdkModule(), se.internalPath()),
                    se.isAnnotation()
            ));
        }
        jdkIndexed = true;
    }
}
