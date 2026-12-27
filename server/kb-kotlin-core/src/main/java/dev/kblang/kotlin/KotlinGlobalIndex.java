package dev.kblang.kotlin;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.DiskBackedSharedJarIndex;
import dev.kblang.api.plugin.SharedJarIndex;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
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
 * Global index of Kotlin, Java, Gradle API, and JDK types/annotations for {@code kb-kotlin-server}.
 */
public class KotlinGlobalIndex {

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

    public record ExtensionEntry(
            String name,
            String packageName,
            String fqn,
            String receiverTypeFqn,
            boolean isProperty,
            SourceOrigin origin
    ) {
    }

    private volatile Map<String, ClassEntry> workspaceClasses = Map.of();
    private volatile Map<String, ClassEntry> jarClasses = Map.of();
    private final Map<String, ClassEntry> jdkClasses = new ConcurrentHashMap<>();
    private volatile Map<String, ClassEntry> workspaceTopLevelSymbols = Map.of();
    private volatile Map<String, ClassEntry> jarTopLevelSymbols = Map.of();
    private final Map<String, ClassEntry> stdlibTopLevelSymbols = new ConcurrentHashMap<>();
    private volatile Map<String, List<ExtensionEntry>> workspaceExtensionsByReceiver = Map.of();
    private volatile Map<String, List<ExtensionEntry>> jarExtensionsByReceiver = Map.of();
    private final Object reindexLock = new Object();
    private volatile SharedJarIndex sharedJarIndex = DiskBackedSharedJarIndex.defaultInstance();
    private volatile boolean jdkIndexed = false;

    public KotlinGlobalIndex() {
        this.sharedJarIndex.registerKotlinMetadataExtractor(KotlinMetadataStubRenderer::extractPublicCallables);
        seedStandardTopLevelSymbols();
    }

    public void setSharedJarIndex(SharedJarIndex sharedJarIndex) {
        if (sharedJarIndex != null) {
            sharedJarIndex.registerKotlinMetadataExtractor(KotlinMetadataStubRenderer::extractPublicCallables);
            if (sharedJarIndex != this.sharedJarIndex) {
                this.sharedJarIndex = sharedJarIndex;
                this.jdkIndexed = false;
                this.jdkClasses.clear();
            }
        }
    }

    public SharedJarIndex getSharedJarIndex() {
        return sharedJarIndex;
    }

    private void seedStandardTopLevelSymbols() {
        String[][] stdFns = {
                {"min", "kotlin.math"}, {"max", "kotlin.math"}, {"abs", "kotlin.math"},
                {"ceil", "kotlin.math"}, {"floor", "kotlin.math"}, {"round", "kotlin.math"},
                {"roundToInt", "kotlin.math"}, {"roundToLong", "kotlin.math"},
                {"sqrt", "kotlin.math"}, {"pow", "kotlin.math"}, {"sin", "kotlin.math"},
                {"cos", "kotlin.math"}, {"tan", "kotlin.math"}, {"ln", "kotlin.math"},
                {"log10", "kotlin.math"}, {"exp", "kotlin.math"}, {"sign", "kotlin.math"},
                {"PI", "kotlin.math"}, {"E", "kotlin.math"},
                {"min", "java.lang.Math"}, {"max", "java.lang.Math"}, {"abs", "java.lang.Math"}
        };
        for (String[] pair : stdFns) {
            String fqn = pair[1] + "." + pair[0];
            stdlibTopLevelSymbols.put(fqn, new ClassEntry(
                    pair[0], pair[1], fqn, SourceOrigin.DEPENDENCY_JAR, "", false
            ));
        }
    }

    public void reindexWorkspaceSourcesSync(Collection<WorkspaceContext> workspaces) {
        Map<String, ClassEntry> newWs = new LinkedHashMap<>();
        Map<String, ClassEntry> newTopLevel = new LinkedHashMap<>();
        Map<String, List<ExtensionEntry>> newWsExt = new LinkedHashMap<>();
        for (WorkspaceContext ctx : workspaces) {
            for (ModuleInfo mod : ctx.getModules()) {
                for (String rootStr : mod.getSourceRoots()) {
                    scanSourceRoot(Path.of(rootStr), newWs, newTopLevel, newWsExt);
                }
                if (mod.getGeneratedSourceRoots() != null) {
                    for (String rootStr : mod.getGeneratedSourceRoots()) {
                        scanSourceRoot(Path.of(rootStr), newWs, newTopLevel, newWsExt);
                    }
                }
                if (mod.getTestSourceRoots() != null) {
                    for (String rootStr : mod.getTestSourceRoots()) {
                        scanSourceRoot(Path.of(rootStr), newWs, newTopLevel, newWsExt);
                    }
                }
            }
        }
        synchronized (reindexLock) {
            this.workspaceClasses = java.util.Collections.unmodifiableMap(newWs);
            this.workspaceTopLevelSymbols = java.util.Collections.unmodifiableMap(newTopLevel);
            this.workspaceExtensionsByReceiver = java.util.Collections.unmodifiableMap(newWsExt);
        }
    }

    public List<ClassEntry> findTopLevelExact(String simpleName) {
        Map<String, ClassEntry> dedup = new LinkedHashMap<>();
        for (ClassEntry e : workspaceTopLevelSymbols.values()) {
            if (e.simpleName().equals(simpleName)) dedup.putIfAbsent(e.fqn(), e);
        }
        for (ClassEntry e : jarTopLevelSymbols.values()) {
            if (e.simpleName().equals(simpleName)) dedup.putIfAbsent(e.fqn(), e);
        }
        for (ClassEntry e : stdlibTopLevelSymbols.values()) {
            if (e.simpleName().equals(simpleName)) dedup.putIfAbsent(e.fqn(), e);
        }
        List<ClassEntry> matches = new ArrayList<>(dedup.values());
        matches.sort(Comparator.comparingInt(e -> score(e, simpleName.toLowerCase(Locale.ROOT), "")));
        return matches;
    }

    public List<ClassEntry> searchTopLevelByPrefix(String prefix, String currentPkg, int limit) {
        String lower = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        Map<String, ClassEntry> dedup = new LinkedHashMap<>();
        for (ClassEntry e : workspaceTopLevelSymbols.values()) {
            if (lower.isEmpty() || e.simpleName().toLowerCase(Locale.ROOT).startsWith(lower)) {
                dedup.putIfAbsent(e.fqn(), e);
            }
        }
        for (ClassEntry e : jarTopLevelSymbols.values()) {
            if (lower.isEmpty() || e.simpleName().toLowerCase(Locale.ROOT).startsWith(lower)) {
                dedup.putIfAbsent(e.fqn(), e);
            }
        }
        for (ClassEntry e : stdlibTopLevelSymbols.values()) {
            if (lower.isEmpty() || e.simpleName().toLowerCase(Locale.ROOT).startsWith(lower)) {
                dedup.putIfAbsent(e.fqn(), e);
            }
        }
        List<ClassEntry> matches = new ArrayList<>(dedup.values());
        matches.sort(Comparator
                .comparingInt((ClassEntry e) -> score(e, lower, currentPkg))
                .thenComparing(ClassEntry::simpleName)
                .thenComparing(ClassEntry::fqn));
        return matches.size() > limit ? matches.subList(0, limit) : matches;
    }

    /**
     * Searches workspace and dependency-JAR extension functions/properties applicable to any of
     * {@code receiverFqns} (the receiver type and its supertypes).
     */
    public List<ExtensionEntry> searchExtensionsForReceivers(
            Set<String> receiverFqns,
            String prefix,
            int limit
    ) {
        if (receiverFqns == null || receiverFqns.isEmpty()) {
            return List.of();
        }
        String lower = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        Map<String, ExtensionEntry> dedup = new LinkedHashMap<>();
        for (String rFqn : receiverFqns) {
            collectMatchingExtensions(workspaceExtensionsByReceiver.get(rFqn), lower, dedup);
            collectMatchingExtensions(jarExtensionsByReceiver.get(rFqn), lower, dedup);
        }
        List<ExtensionEntry> out = new ArrayList<>(dedup.values());
        out.sort(Comparator
                .comparingInt((ExtensionEntry e) -> e.origin() == SourceOrigin.WORKSPACE ? 0 : 1)
                .thenComparing(ExtensionEntry::name)
                .thenComparing(ExtensionEntry::fqn));
        return out.size() > limit ? out.subList(0, limit) : out;
    }

    private static void collectMatchingExtensions(
            List<ExtensionEntry> bucket,
            String lowerPrefix,
            Map<String, ExtensionEntry> out
    ) {
        if (bucket == null) return;
        for (ExtensionEntry e : bucket) {
            if (lowerPrefix.isEmpty() || e.name().toLowerCase(Locale.ROOT).startsWith(lowerPrefix)) {
                out.putIfAbsent(e.fqn(), e);
            }
        }
    }

    public void reindexAsync(Collection<WorkspaceContext> workspaces) {
        CompletableFuture.runAsync(() -> reindexSync(workspaces));
    }

    public void reindexSync(Collection<WorkspaceContext> workspaces) {
        reindexWorkspaceSourcesSync(workspaces);
        ensureJdkIndexed();
        Map<String, ClassEntry> newJars = new LinkedHashMap<>();
        Map<String, ClassEntry> newJarTopLevel = new LinkedHashMap<>();
        Map<String, List<ExtensionEntry>> newJarExt = new LinkedHashMap<>();

        for (WorkspaceContext ctx : workspaces) {
            if (ctx.getScriptClasspath() != null) {
                for (String cp : ctx.getScriptClasspath()) {
                    Path p = Path.of(cp);
                    if (Files.isRegularFile(p) && cp.endsWith(".jar")) {
                        scanJar(p, newJars, newJarTopLevel, newJarExt);
                    }
                }
            }
            for (ModuleInfo mod : ctx.getModules()) {
                for (String cp : mod.getClasspath()) {
                    Path p = Path.of(cp);
                    if (Files.isRegularFile(p) && cp.endsWith(".jar")) {
                        scanJar(p, newJars, newJarTopLevel, newJarExt);
                    }
                }
                if (mod.getTestClasspath() != null) {
                    for (String cp : mod.getTestClasspath()) {
                        Path p = Path.of(cp);
                        if (Files.isRegularFile(p) && cp.endsWith(".jar")) {
                            scanJar(p, newJars, newJarTopLevel, newJarExt);
                        }
                    }
                }
            }
        }

        synchronized (reindexLock) {
            this.jarClasses = java.util.Collections.unmodifiableMap(newJars);
            this.jarTopLevelSymbols = java.util.Collections.unmodifiableMap(newJarTopLevel);
            this.jarExtensionsByReceiver = java.util.Collections.unmodifiableMap(newJarExt);
        }
    }

    public List<ClassEntry> searchByPrefix(String prefix, String currentPkg, int limit) {
        ensureJdkIndexed();
        String lower = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<ClassEntry> matches = new ArrayList<>();
        collectMatching(workspaceClasses, lower, false, matches);
        collectMatching(jarClasses, lower, false, matches);
        collectMatching(jdkClasses, lower, false, matches);
        matches.sort(Comparator
                .comparingInt((ClassEntry e) -> score(e, lower, currentPkg))
                .thenComparing(ClassEntry::simpleName)
                .thenComparing(ClassEntry::fqn));
        return matches.size() > limit ? matches.subList(0, limit) : matches;
    }

    public List<ClassEntry> searchAnnotationsByPrefix(String prefix, String currentPkg, int limit) {
        ensureJdkIndexed();
        String lower = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<ClassEntry> matches = new ArrayList<>();
        collectMatching(workspaceClasses, lower, true, matches);
        collectMatching(jarClasses, lower, true, matches);
        collectMatching(jdkClasses, lower, true, matches);
        matches.sort(Comparator
                .comparingInt((ClassEntry e) -> score(e, lower, currentPkg))
                .thenComparing(ClassEntry::simpleName)
                .thenComparing(ClassEntry::fqn));
        return matches.size() > limit ? matches.subList(0, limit) : matches;
    }

    public List<ClassEntry> findExactBySimpleName(String simpleName) {
        ensureJdkIndexed();
        List<ClassEntry> matches = new ArrayList<>();
        for (ClassEntry e : workspaceClasses.values()) {
            if (e.simpleName().equals(simpleName)) matches.add(e);
        }
        for (ClassEntry e : jarClasses.values()) {
            if (e.simpleName().equals(simpleName)) matches.add(e);
        }
        for (ClassEntry e : jdkClasses.values()) {
            if (e.simpleName().equals(simpleName)) matches.add(e);
        }
        matches.sort(Comparator.comparingInt(e -> score(e, simpleName.toLowerCase(Locale.ROOT), "")));
        return matches;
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
        return matches.size() > limit ? matches.subList(0, limit) : matches;
    }

    private static void collectMatching(
            Map<String, ClassEntry> map,
            String lowerPrefix,
            boolean onlyAnnotations,
            List<ClassEntry> out
    ) {
        for (ClassEntry e : map.values()) {
            if (onlyAnnotations && !e.isAnnotation()) {
                continue;
            }
            if (lowerPrefix.isEmpty() || e.simpleName().toLowerCase(Locale.ROOT).startsWith(lowerPrefix)) {
                out.add(e);
            }
        }
    }

    private static int score(ClassEntry e, String lowerPrefix, String currentPkg) {
        int s = 0;
        if (!e.simpleName().toLowerCase(Locale.ROOT).equals(lowerPrefix)) {
            s += 10;
        }
        if (currentPkg != null && !currentPkg.isEmpty() && e.packageName().equals(currentPkg)) {
            s -= 5;
        }
        switch (e.origin()) {
            case WORKSPACE -> s += 0;
            case DEPENDENCY_JAR -> {
                if (e.packageName().startsWith("kotlin") || e.packageName().startsWith("org.gradle")) {
                    s += 1;
                } else {
                    s += 3;
                }
            }
            case JDK -> {
                if (e.packageName().equals("java.lang") || e.packageName().equals("java.util")) {
                    s += 2;
                } else {
                    s += 5;
                }
            }
        }
        return s;
    }

    private static final java.util.regex.Pattern KT_PACKAGE_RE =
            java.util.regex.Pattern.compile("^\\s*package\\s+([A-Za-z0-9_.]+)", java.util.regex.Pattern.MULTILINE);
    private static final java.util.regex.Pattern KT_TOP_TYPE_RE =
            java.util.regex.Pattern.compile("^(?:(?:public|internal|open|abstract|sealed|data|final|enum|annotation|value)\\s+)*(?:class|interface|object|typealias)\\s+([A-Za-z_][A-Za-z0-9_]*)", java.util.regex.Pattern.MULTILINE);
    private static final java.util.regex.Pattern KT_TOP_FUN_RE =
            java.util.regex.Pattern.compile("^(?:(?:public|internal|inline|suspend|tailrec|infix|operator|external)\\s+)*fun\\s+(?:<[^>]+>\\s+)?(?:([A-Za-z0-9_.<>?]+)\\.)?([A-Za-z_][A-Za-z0-9_]*)\\s*\\(", java.util.regex.Pattern.MULTILINE);
    private static final java.util.regex.Pattern KT_TOP_PROP_RE =
            java.util.regex.Pattern.compile("^(?:(?:public|internal|const|lateinit)\\s+)*(?:val|var)\\s+(?:<[^>]+>\\s+)?(?:([A-Za-z0-9_.<>?]+)\\.)?([A-Za-z_][A-Za-z0-9_]*)\\b", java.util.regex.Pattern.MULTILINE);

    private static void scanSourceRoot(
            Path root,
            Map<String, ClassEntry> out,
            Map<String, ClassEntry> topLevelOut,
            Map<String, List<ExtensionEntry>> extensionsOut
    ) {
        if (!Files.isDirectory(root)) return;
        try (Stream<Path> stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".kt") || p.toString().endsWith(".java"))
                    .forEach(file -> {
                        String fileName = file.getFileName().toString();
                        String simple = fileName.substring(0, fileName.lastIndexOf('.'));
                        if ("package-info".equals(simple) || "module-info".equals(simple)) return;
                        Path rel = root.relativize(file);
                        String relStr = rel.toString().replace('\\', '/');
                        int lastSlash = relStr.lastIndexOf('/');
                        String pkg = lastSlash > 0 ? relStr.substring(0, lastSlash).replace('/', '.') : "";
                        String uri = file.toUri().toString();
                        boolean isAnno = false;
                        String content = null;
                        try {
                            content = Files.readString(file);
                            java.util.regex.Matcher pm = KT_PACKAGE_RE.matcher(content);
                            if (pm.find()) {
                                pkg = pm.group(1);
                            }
                            isAnno = content.contains("annotation class " + simple)
                                    || content.contains("@interface " + simple);
                        } catch (IOException ignored) {
                        }
                        String fqn = pkg.isEmpty() ? simple : pkg + "." + simple;
                        out.putIfAbsent(fqn, new ClassEntry(
                                simple, pkg, fqn, SourceOrigin.WORKSPACE, uri, isAnno
                        ));
                        if (content != null && fileName.endsWith(".kt")) {
                            java.util.regex.Matcher tm = KT_TOP_TYPE_RE.matcher(content);
                            while (tm.find()) {
                                String typeName = tm.group(1);
                                String typeFqn = pkg.isEmpty() ? typeName : pkg + "." + typeName;
                                boolean typeAnno = content.contains("annotation class " + typeName);
                                out.putIfAbsent(typeFqn, new ClassEntry(
                                        typeName, pkg, typeFqn, SourceOrigin.WORKSPACE, uri, typeAnno
                                ));
                            }
                            java.util.regex.Matcher fm = KT_TOP_FUN_RE.matcher(content);
                            while (fm.find()) {
                                String rawReceiver = fm.group(1);
                                String fnName = fm.group(2);
                                String fnFqn = pkg.isEmpty() ? fnName : pkg + "." + fnName;
                                topLevelOut.putIfAbsent(fnFqn, new ClassEntry(
                                        fnName, pkg, fnFqn, SourceOrigin.WORKSPACE, uri, false
                                ));
                                if (rawReceiver != null && !rawReceiver.isBlank()) {
                                    String recFqn = normalizeSourceReceiverFqn(rawReceiver, pkg);
                                    if (!recFqn.isEmpty()) {
                                        extensionsOut.computeIfAbsent(recFqn, k -> new ArrayList<>())
                                                .add(new ExtensionEntry(fnName, pkg, fnFqn, recFqn, false, SourceOrigin.WORKSPACE));
                                    }
                                }
                            }
                            java.util.regex.Matcher prm = KT_TOP_PROP_RE.matcher(content);
                            while (prm.find()) {
                                String rawReceiver = prm.group(1);
                                String propName = prm.group(2);
                                String propFqn = pkg.isEmpty() ? propName : pkg + "." + propName;
                                topLevelOut.putIfAbsent(propFqn, new ClassEntry(
                                        propName, pkg, propFqn, SourceOrigin.WORKSPACE, uri, false
                                ));
                                if (rawReceiver != null && !rawReceiver.isBlank()) {
                                    String recFqn = normalizeSourceReceiverFqn(rawReceiver, pkg);
                                    if (!recFqn.isEmpty()) {
                                        extensionsOut.computeIfAbsent(recFqn, k -> new ArrayList<>())
                                                .add(new ExtensionEntry(propName, pkg, propFqn, recFqn, true, SourceOrigin.WORKSPACE));
                                    }
                                }
                            }
                        }
                    });
        } catch (IOException ignored) {
        }
    }

    private static String normalizeSourceReceiverFqn(String raw, String currentPkg) {
        String clean = raw.trim();
        int lt = clean.indexOf('<');
        if (lt > 0) clean = clean.substring(0, lt);
        if (clean.endsWith("?")) clean = clean.substring(0, clean.length() - 1);
        if (clean.contains(".")) return clean;
        return switch (clean) {
            case "String", "CharSequence", "Int", "Long", "Double", "Float", "Boolean",
                 "Short", "Byte", "Char", "Any", "Number", "Comparable", "Throwable", "Array" -> "kotlin." + clean;
            case "List", "MutableList", "Set", "MutableSet", "Map", "MutableMap",
                 "Collection", "MutableCollection", "Iterable", "MutableIterable" -> "kotlin.collections." + clean;
            default -> currentPkg.isEmpty() ? clean : currentPkg + "." + clean;
        };
    }

    private void scanJar(
            Path jarPath,
            Map<String, ClassEntry> out,
            Map<String, ClassEntry> topLevelOut,
            Map<String, List<ExtensionEntry>> extensionsOut
    ) {
        Path normalized = jarPath.toAbsolutePath().normalize();
        Map<String, SharedJarIndex.JarSymbolEntry> sharedEntries = this.sharedJarIndex.getJarSymbols(normalized);
        for (SharedJarIndex.JarSymbolEntry se : sharedEntries.values()) {
            String kbUri = "kb-jar://" + normalized + "!/" + se.internalPath();
            out.putIfAbsent(se.fqn(), new ClassEntry(
                    se.simpleName(),
                    se.packageName(),
                    se.fqn(),
                    SourceOrigin.DEPENDENCY_JAR,
                    kbUri,
                    se.isAnnotation()
            ));
        }
        for (SharedJarIndex.JarCallableEntry ce : this.sharedJarIndex.getJarKotlinCallables(normalized)) {
            topLevelOut.putIfAbsent(ce.fqn(), new ClassEntry(
                    ce.name(),
                    ce.packageName(),
                    ce.fqn(),
                    SourceOrigin.DEPENDENCY_JAR,
                    "",
                    false
            ));
            if (ce.isExtension()) {
                extensionsOut.computeIfAbsent(ce.receiverTypeFqn(), k -> new ArrayList<>())
                        .add(new ExtensionEntry(
                                ce.name(),
                                ce.packageName(),
                                ce.fqn(),
                                ce.receiverTypeFqn(),
                                ce.isProperty(),
                                SourceOrigin.DEPENDENCY_JAR
                        ));
            }
        }
    }

    private synchronized void ensureJdkIndexed() {
        if (jdkIndexed) return;
        Map<String, SharedJarIndex.JarSymbolEntry> sharedJdk = this.sharedJarIndex.getJdkSymbols();
        for (SharedJarIndex.JarSymbolEntry se : sharedJdk.values()) {
            jdkClasses.putIfAbsent(se.fqn(), new ClassEntry(
                    se.simpleName(),
                    se.packageName(),
                    se.fqn(),
                    SourceOrigin.JDK,
                    "kb-jar://jrt/" + se.jdkModule() + "/" + se.internalPath(),
                    se.isAnnotation()
            ));
        }
        jdkIndexed = true;
    }
}
