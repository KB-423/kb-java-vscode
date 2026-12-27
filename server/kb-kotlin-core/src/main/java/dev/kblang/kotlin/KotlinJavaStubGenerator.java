package dev.kblang.kotlin;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.plugin.SharedDocumentStore;
import dev.kblang.api.plugin.VirtualJavaStub;
import dev.kblang.kotlin.k2.K2JavaStub;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Generates lightweight in-memory {@link VirtualJavaStub} sources from Kotlin files so {@code javac}
 * can resolve uncompiled Kotlin classes, objects, companion objects, constructors, methods, properties,
 * and top-level {@code *Kt} facade functions in mixed Java/Kotlin modules.
 *
 * <p>Prefers K2 Analysis API FIR declaration export when a {@link KotlinCompilerEngine} is provided,
 * caching per-file API signature hashes so body-only edits do not invalidate Java compiler caches.</p>
 */
final class KotlinJavaStubGenerator {

    private static final Pattern PACKAGE_PATTERN = Pattern.compile("^\\s*package\\s+([A-Za-z0-9_.]+)");
    private static final Pattern CLASS_PATTERN = Pattern.compile(
            "^\\s*(?:(?:public|internal|open|abstract|sealed|data|final|enum)\\s+)*(class|interface|object)\\s+([A-Za-z_][A-Za-z0-9_]*)"
    );
    private static final Pattern TOP_LEVEL_FUN_PATTERN = Pattern.compile(
            "^(?:(?:public|internal|inline|suspend|tailrec|infix|operator)\\s+)*fun\\s+(?:<[^>]+>\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s*\\(([^)]*)\\)(?:\\s*:\\s*([A-Za-z0-9_?.<> ,]+))?"
    );

    record CachedFileStubs(List<VirtualJavaStub> stubs, String combinedApiHash) {
    }

    record InvalidationResult(boolean apiChanged, Set<String> affectedFqns) {
    }

    private final Map<Path, CachedFileStubs> fileStubCache = new ConcurrentHashMap<>();

    KotlinJavaStubGenerator() {
    }

    void clearCache() {
        fileStubCache.clear();
    }

    List<VirtualJavaStub> generateForModule(
            ModuleInfo module,
            SharedDocumentStore docs,
            KotlinCompilerEngine engine
    ) {
        if (module == null) {
            return List.of();
        }
        List<String> roots = new ArrayList<>();
        if (module.getSourceRoots() != null) roots.addAll(module.getSourceRoots());
        if (module.getGeneratedSourceRoots() != null) roots.addAll(module.getGeneratedSourceRoots());
        if (module.getTestSourceRoots() != null) roots.addAll(module.getTestSourceRoots());
        if (module.getTestGeneratedSourceRoots() != null) roots.addAll(module.getTestGeneratedSourceRoots());
        if (roots.isEmpty()) {
            return List.of();
        }
        List<VirtualJavaStub> stubs = new ArrayList<>();
        for (String rootStr : roots) {
            Path root = Path.of(rootStr);
            if (!Files.isDirectory(root)) continue;
            try (Stream<Path> walk = Files.walk(root)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".kt"))
                        .forEach(ktFile -> {
                            Path norm = ktFile.toAbsolutePath().normalize();
                            String content = docs != null
                                    ? docs.readCurrentContent(norm.toUri())
                                    : readQuietly(norm);
                            if (content != null && !content.isBlank()) {
                                CachedFileStubs computed = computeAndCache(norm, content, engine);
                                stubs.addAll(computed.stubs());
                            }
                        });
            } catch (IOException ignored) {
            }
        }
        return stubs;
    }

    /**
     * Recomputes stubs for {@code ktFile} and compares the combined public API signature hash against
     * the previous cached entry. Returns {@code apiChanged = false} when only method bodies changed.
     */
    InvalidationResult refreshFileAndDetectApiChange(
            Path ktFile,
            String newContent,
            KotlinCompilerEngine engine
    ) {
        if (ktFile == null) {
            return new InvalidationResult(false, Set.of());
        }
        Path norm = ktFile.toAbsolutePath().normalize();
        CachedFileStubs previous = fileStubCache.get(norm);
        if (newContent == null || newContent.isBlank()) {
            fileStubCache.remove(norm);
            if (previous == null || previous.stubs().isEmpty()) {
                return new InvalidationResult(false, Set.of());
            }
            Set<String> fqns = new LinkedHashSet<>();
            for (VirtualJavaStub s : previous.stubs()) fqns.add(s.fqn());
            return new InvalidationResult(true, fqns);
        }

        CachedFileStubs next = computeAndCache(norm, newContent, engine);
        if (previous != null && previous.combinedApiHash().equals(next.combinedApiHash())) {
            return new InvalidationResult(false, Set.of());
        }
        Set<String> affected = new LinkedHashSet<>();
        if (previous != null) {
            for (VirtualJavaStub s : previous.stubs()) affected.add(s.fqn());
        }
        for (VirtualJavaStub s : next.stubs()) affected.add(s.fqn());
        return new InvalidationResult(true, affected);
    }

    private CachedFileStubs computeAndCache(Path normFile, String content, KotlinCompilerEngine engine) {
        List<VirtualJavaStub> generated = null;
        if (engine != null) {
            List<K2JavaStub> k2Stubs = engine.exportK2JavaStubs(normFile.toUri(), content);
            if (!k2Stubs.isEmpty()) {
                generated = new ArrayList<>(k2Stubs.size());
                for (K2JavaStub ks : k2Stubs) {
                    generated.add(new VirtualJavaStub(
                            ks.fqn(),
                            ks.packageName(),
                            ks.javaSource(),
                            normFile.toUri(),
                            ks.memberLines(),
                            sha256(ks.javaSource())
                    ));
                }
            }
        }
        if (generated == null) {
            generated = generateForFile(normFile, content);
        }
        StringBuilder hashInput = new StringBuilder();
        for (VirtualJavaStub s : generated) {
            hashInput.append(s.fqn()).append(':').append(s.apiHash()).append('\n');
        }
        CachedFileStubs entry = new CachedFileStubs(List.copyOf(generated), sha256(hashInput.toString()));
        fileStubCache.put(normFile, entry);
        return entry;
    }

    static List<VirtualJavaStub> generateForModule(ModuleInfo module, SharedDocumentStore docs) {
        return new KotlinJavaStubGenerator().generateForModule(module, docs, null);
    }

    static List<VirtualJavaStub> generateForFile(Path ktFile, String content) {
        List<VirtualJavaStub> out = new ArrayList<>();
        String[] lines = content.replace("\r\n", "\n").split("\n", -1);
        String pkg = "";
        List<String> topLevelMethods = new ArrayList<>();
        Map<String, Integer> facadeLines = new LinkedHashMap<>();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (pkg.isEmpty()) {
                Matcher pm = PACKAGE_PATTERN.matcher(line);
                if (pm.find()) {
                    pkg = pm.group(1);
                    continue;
                }
            }
            Matcher cm = CLASS_PATTERN.matcher(line);
            if (cm.find() && !line.startsWith(" ") && !line.startsWith("\t")) {
                String kind = cm.group(1);
                String name = cm.group(2);
                String fqn = pkg.isEmpty() ? name : pkg + "." + name;
                String javaKind = "interface".equals(kind) ? "interface" : "class";
                StringBuilder sb = new StringBuilder();
                if (!pkg.isEmpty()) sb.append("package ").append(pkg).append(";\n\n");
                sb.append("public ").append(javaKind).append(" ").append(name).append(" {\n");
                if ("object".equals(kind)) {
                    sb.append("    public static final ").append(name).append(" INSTANCE = new ").append(name).append("();\n");
                }
                sb.append("}\n");
                String src = sb.toString();
                out.add(new VirtualJavaStub(fqn, pkg, src, ktFile.toUri(), Map.of(name, i), sha256(src)));
                continue;
            }
            Matcher fm = TOP_LEVEL_FUN_PATTERN.matcher(line);
            if (fm.find()) {
                String fnName = fm.group(1);
                String rawParams = fm.group(2) != null ? fm.group(2).trim() : "";
                String rawRet = fm.group(3) != null ? fm.group(3).trim() : "Unit";
                String javaRet = mapKotlinTypeToJava(rawRet);
                String javaParams = mapParamsToJava(rawParams);
                topLevelMethods.add("    public static " + javaRet + " " + fnName + "(" + javaParams + ") { throw new RuntimeException(\"Stub\"); }");
                facadeLines.putIfAbsent(fnName, i);
            }
        }

        if (!topLevelMethods.isEmpty()) {
            String fileName = ktFile.getFileName().toString();
            String base = fileName.endsWith(".kt") ? fileName.substring(0, fileName.length() - 3) : fileName;
            String facadeName = Character.toUpperCase(base.charAt(0)) + base.substring(1) + "Kt";
            String fqn = pkg.isEmpty() ? facadeName : pkg + "." + facadeName;
            StringBuilder sb = new StringBuilder();
            if (!pkg.isEmpty()) sb.append("package ").append(pkg).append(";\n\n");
            sb.append("public final class ").append(facadeName).append(" {\n");
            for (String m : topLevelMethods) {
                sb.append(m).append("\n");
            }
            sb.append("}\n");
            String src = sb.toString();
            out.add(new VirtualJavaStub(fqn, pkg, src, ktFile.toUri(), facadeLines, sha256(src)));
        }
        return out;
    }

    private static String mapParamsToJava(String rawParams) {
        if (rawParams.isEmpty()) return "";
        String[] parts = rawParams.split(",");
        List<String> mapped = new ArrayList<>();
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            int eq = part.indexOf('=');
            if (eq >= 0) part = part.substring(0, eq).trim();
            int colon = part.indexOf(':');
            if (colon > 0) {
                String pName = part.substring(0, colon).replace("vararg ", "").trim();
                String pType = mapKotlinTypeToJava(part.substring(colon + 1).trim());
                mapped.add(pType + " " + pName);
            } else {
                mapped.add("Object arg" + i);
            }
        }
        return String.join(", ", mapped);
    }

    private static String mapKotlinTypeToJava(String kt) {
        String clean = kt.endsWith("?") ? kt.substring(0, kt.length() - 1).trim() : kt.trim();
        return switch (clean) {
            case "Unit" -> "void";
            case "Int" -> kt.endsWith("?") ? "Integer" : "int";
            case "Long" -> kt.endsWith("?") ? "Long" : "long";
            case "Double" -> kt.endsWith("?") ? "Double" : "double";
            case "Float" -> kt.endsWith("?") ? "Float" : "float";
            case "Boolean" -> kt.endsWith("?") ? "Boolean" : "boolean";
            case "Short" -> kt.endsWith("?") ? "Short" : "short";
            case "Byte" -> kt.endsWith("?") ? "Byte" : "byte";
            case "Char" -> kt.endsWith("?") ? "Character" : "char";
            case "Any" -> "Object";
            case "String" -> "String";
            default -> "Object";
        };
    }

    private static String readQuietly(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }
}
