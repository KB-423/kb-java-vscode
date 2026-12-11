package dev.kblang.kotlin;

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
import java.util.Collection;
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

    private static final Set<String> EXCLUDED_PREFIXES = Set.of(
            "sun/", "com/sun/", "jdk/internal/", "META-INF/", "module-info", "package-info"
    );

    private final Map<String, ClassEntry> workspaceClasses = new ConcurrentHashMap<>();
    private final Map<String, ClassEntry> jarClasses = new ConcurrentHashMap<>();
    private final Map<String, ClassEntry> jdkClasses = new ConcurrentHashMap<>();
    private final Map<String, ClassEntry> workspaceTopLevelSymbols = new ConcurrentHashMap<>();
    private final Map<String, ClassEntry> stdlibTopLevelSymbols = new ConcurrentHashMap<>();
    private volatile boolean jdkIndexed = false;

    public KotlinGlobalIndex() {
        seedStandardTopLevelSymbols();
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
        for (WorkspaceContext ctx : workspaces) {
            for (ModuleInfo mod : ctx.getModules()) {
                for (String rootStr : mod.getSourceRoots()) {
                    scanSourceRoot(Path.of(rootStr), newWs, newTopLevel);
                }
            }
        }
        workspaceClasses.clear();
        workspaceClasses.putAll(newWs);
        workspaceTopLevelSymbols.clear();
        workspaceTopLevelSymbols.putAll(newTopLevel);
    }

    public List<ClassEntry> findTopLevelExact(String simpleName) {
        List<ClassEntry> matches = new ArrayList<>();
        for (ClassEntry e : workspaceTopLevelSymbols.values()) {
            if (e.simpleName().equals(simpleName)) matches.add(e);
        }
        for (ClassEntry e : stdlibTopLevelSymbols.values()) {
            if (e.simpleName().equals(simpleName)) matches.add(e);
        }
        matches.sort(Comparator.comparingInt(e -> score(e, simpleName.toLowerCase(Locale.ROOT), "")));
        return matches;
    }

    public List<ClassEntry> searchTopLevelByPrefix(String prefix, String currentPkg, int limit) {
        String lower = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<ClassEntry> matches = new ArrayList<>();
        collectMatching(workspaceTopLevelSymbols, lower, false, matches);
        collectMatching(stdlibTopLevelSymbols, lower, false, matches);
        matches.sort(Comparator
                .comparingInt((ClassEntry e) -> score(e, lower, currentPkg))
                .thenComparing(ClassEntry::simpleName)
                .thenComparing(ClassEntry::fqn));
        return matches.size() > limit ? matches.subList(0, limit) : matches;
    }

    public void reindexAsync(Collection<WorkspaceContext> workspaces) {
        CompletableFuture.runAsync(() -> reindexSync(workspaces));
    }

    public void reindexSync(Collection<WorkspaceContext> workspaces) {
        reindexWorkspaceSourcesSync(workspaces);
        ensureJdkIndexed();
        Map<String, ClassEntry> newJars = new LinkedHashMap<>();

        for (WorkspaceContext ctx : workspaces) {
            if (ctx.getScriptClasspath() != null) {
                for (String cp : ctx.getScriptClasspath()) {
                    Path p = Path.of(cp);
                    if (Files.isRegularFile(p) && cp.endsWith(".jar")) {
                        scanJar(p, newJars);
                    }
                }
            }
            for (ModuleInfo mod : ctx.getModules()) {
                for (String cp : mod.getClasspath()) {
                    Path p = Path.of(cp);
                    if (Files.isRegularFile(p) && cp.endsWith(".jar")) {
                        scanJar(p, newJars);
                    }
                }
            }
        }

        jarClasses.clear();
        jarClasses.putAll(newJars);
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
            java.util.regex.Pattern.compile("^(?:(?:public|internal|inline|suspend|tailrec|infix|operator|external)\\s+)*fun\\s+(?:<[^>]+>\\s+)?(?:[A-Za-z0-9_.<>?]+\\.)?([A-Za-z_][A-Za-z0-9_]*)\\s*\\(", java.util.regex.Pattern.MULTILINE);
    private static final java.util.regex.Pattern KT_TOP_PROP_RE =
            java.util.regex.Pattern.compile("^(?:(?:public|internal|const|lateinit)\\s+)*(?:val|var)\\s+(?:<[^>]+>\\s+)?(?:[A-Za-z0-9_.<>?]+\\.)?([A-Za-z_][A-Za-z0-9_]*)\\b", java.util.regex.Pattern.MULTILINE);

    private static void scanSourceRoot(Path root, Map<String, ClassEntry> out, Map<String, ClassEntry> topLevelOut) {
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
                                String fnName = fm.group(1);
                                String fnFqn = pkg.isEmpty() ? fnName : pkg + "." + fnName;
                                topLevelOut.putIfAbsent(fnFqn, new ClassEntry(
                                        fnName, pkg, fnFqn, SourceOrigin.WORKSPACE, uri, false
                                ));
                            }
                            java.util.regex.Matcher prm = KT_TOP_PROP_RE.matcher(content);
                            while (prm.find()) {
                                String propName = prm.group(1);
                                String propFqn = pkg.isEmpty() ? propName : pkg + "." + propName;
                                topLevelOut.putIfAbsent(propFqn, new ClassEntry(
                                        propName, pkg, propFqn, SourceOrigin.WORKSPACE, uri, false
                                ));
                            }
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
                    String kbUri = "kb-jar://" + jarPath.toAbsolutePath().normalize() + "!/" + name;
                    addClassEntry(name, SourceOrigin.DEPENDENCY_JAR, kbUri, isAnno, out);
                }
            }
        } catch (IOException ignored) {
        }
    }

    private synchronized void ensureJdkIndexed() {
        if (jdkIndexed) return;
        try {
            FileSystem jrtFs = FileSystems.getFileSystem(URI.create("jrt:/"));
            Path modulesDir = jrtFs.getPath("modules");
            try (Stream<Path> modStream = Files.list(modulesDir)) {
                modStream.filter(Files::isDirectory).forEach(modDir -> {
                    String modName = modDir.getFileName().toString();
                    if (!modName.startsWith("java.") && !modName.startsWith("jdk.")) return;
                    try (Stream<Path> files = Files.walk(modDir)) {
                        files.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                            String rel = modDir.relativize(p).toString().replace('\\', '/');
                            if (!rel.contains("$")) {
                                boolean isAnno = false;
                                try (InputStream is = Files.newInputStream(p)) {
                                    isAnno = isAnnotationClassBytes(is);
                                } catch (IOException ignored) {
                                }
                                addClassEntry(rel, SourceOrigin.JDK,
                                        "kb-jar://jrt/" + modName + "/" + rel, isAnno, jdkClasses);
                            }
                        });
                    } catch (IOException ignored) {
                    }
                });
            }
        } catch (Exception ignored) {
        }
        jdkIndexed = true;
    }

    private static void addClassEntry(
            String internalPath,
            SourceOrigin origin,
            String locationUri,
            boolean isAnnotation,
            Map<String, ClassEntry> out
    ) {
        for (String excluded : EXCLUDED_PREFIXES) {
            if (internalPath.startsWith(excluded)) return;
        }
        String withoutExt = internalPath.substring(0, internalPath.length() - 6);
        int lastSlash = withoutExt.lastIndexOf('/');
        if (lastSlash <= 0) return;
        String pkg = withoutExt.substring(0, lastSlash).replace('/', '.');
        String simple = withoutExt.substring(lastSlash + 1);
        String fqn = pkg + "." + simple;
        out.putIfAbsent(fqn, new ClassEntry(simple, pkg, fqn, origin, locationUri, isAnnotation));
    }

    private static boolean isAnnotationClassBytes(InputStream raw) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(raw, 512));
        if (in.readInt() != 0xCAFEBABE) return false;
        in.readUnsignedShort();
        in.readUnsignedShort();
        int cpCount = in.readUnsignedShort();
        for (int i = 1; i < cpCount; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> in.skipBytes(in.readUnsignedShort());
                case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
                case 5, 6 -> {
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
        return (in.readUnsignedShort() & 0x2000) != 0;
    }
}
