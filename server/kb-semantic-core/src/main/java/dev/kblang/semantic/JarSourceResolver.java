package dev.kblang.semantic;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.jetbrains.java.decompiler.main.decompiler.ConsoleDecompiler;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Resolves {@code kb-jar://} virtual document URIs from {@code -sources.jar}, JDK {@code src.zip},
 * or Vineflower bytecode decompilation, and locates target symbol positions inside the resolved source.
 */
public class JarSourceResolver {
    public static final String SCHEME = "kb-jar";

    private final WorkspaceIndex workspaceIndex;
    private final Map<String, ResolveJarEntryResult> cache = new ConcurrentHashMap<>();

    public JarSourceResolver(WorkspaceIndex workspaceIndex) {
        this.workspaceIndex = workspaceIndex;
    }

    /**
     * Builds a canonical {@code kb-jar://} URI for a class inside a JAR file.
     */
    public static String toJarUri(Path jarPath, String internalClassPath) {
        String normalizedJar = jarPath.toAbsolutePath().normalize().toString().replace('\\', '/');
        if (!normalizedJar.startsWith("/")) {
            normalizedJar = "/" + normalizedJar;
        }
        String entry = internalClassPath.startsWith("/") ? internalClassPath.substring(1) : internalClassPath;
        return SCHEME + "://" + normalizedJar + "!/" + entry;
    }

    /**
     * Builds a canonical {@code kb-jar://} URI for a JDK JRT class (e.g. {@code java.base/java/lang/String.class}).
     */
    public static String toJrtUri(String moduleName, String internalClassPath) {
        String entry = internalClassPath.startsWith("/") ? internalClassPath.substring(1) : internalClassPath;
        return SCHEME + "://jrt/" + moduleName + "/" + entry;
    }

    public ResolveJarEntryResult resolve(String rawUri) throws IOException {
        String uri = normalizeKbJarUri(rawUri);
        ResolveJarEntryResult cached = cache.get(uri);
        if (cached != null) {
            return cached;
        }

        ResolveJarEntryResult result;
        if (uri.startsWith(SCHEME + "://jrt/")) {
            result = resolveJrtUri(uri);
        } else if (uri.startsWith(SCHEME + "://")) {
            result = resolveJarFileUri(uri);
        } else {
            throw new IllegalArgumentException("Unsupported URI scheme: " + rawUri);
        }

        cache.put(uri, result);
        return result;
    }

    private static String normalizeKbJarUri(String rawUri) {
        if (rawUri == null) {
            return "";
        }
        String decoded = java.net.URLDecoder.decode(rawUri, StandardCharsets.UTF_8);
        if (decoded.startsWith(SCHEME + "://jrt/")) {
            return decoded;
        }
        if (decoded.startsWith(SCHEME + ":/jrt/")) {
            return SCHEME + "://jrt/" + decoded.substring((SCHEME + ":/jrt/").length());
        }
        if (decoded.startsWith(SCHEME + ":/") && !decoded.startsWith(SCHEME + "://")) {
            return SCHEME + "://" + decoded.substring((SCHEME + ":").length());
        }
        return decoded;
    }

    /**
     * Resolves the source for {@code uri} and finds the 0-based LSP {@link Range} for the requested symbol.
     */
    public Range resolveAndLocateSymbol(String uri, String targetSymbolName) {
        try {
            ResolveJarEntryResult resolved = resolve(uri);
            return findSymbolRange(resolved.getContent(), targetSymbolName);
        } catch (Exception e) {
            System.err.println("[kb-java-server] Failed to locate symbol in " + uri + ": " + e.getMessage());
            return new Range(new Position(0, 0), new Position(0, 0));
        }
    }

    private ResolveJarEntryResult resolveJrtUri(String uri) throws IOException {
        String rest = uri.substring((SCHEME + "://jrt/").length());
        int slashIdx = rest.indexOf('/');
        if (slashIdx <= 0) {
            throw new IllegalArgumentException("Invalid jrt URI: " + uri);
        }
        String moduleName = rest.substring(0, slashIdx);
        String entryPath = rest.substring(slashIdx + 1);
        String javaEntryPath = toTopLevelJavaPath(entryPath);

        // 1. Try JDK src.zip
        Optional<Path> srcZip = findJdkSrcZip();
        if (srcZip.isPresent()) {
            try (JarFile jar = new JarFile(srcZip.get().toFile())) {
                JarEntry entry = jar.getJarEntry(moduleName + "/" + javaEntryPath);
                if (entry == null) {
                    entry = jar.getJarEntry(javaEntryPath);
                }
                if (entry != null) {
                    try (InputStream is = jar.getInputStream(entry)) {
                        String content = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                        return new ResolveJarEntryResult(content, false, "src-zip");
                    }
                }
            }
        }

        // 2. Fallback: decompile from jrt:/modules/<module>/<entryPath>
        String classEntryPath = entryPath.endsWith(".java")
                ? entryPath.substring(0, entryPath.length() - 5) + ".class"
                : entryPath;
        FileSystem jrtFs = FileSystems.getFileSystem(URI.create("jrt:/"));
        Path classFile = jrtFs.getPath("modules", moduleName, classEntryPath);
        if (!Files.exists(classFile)) {
            throw new IOException("JRT class not found: " + classFile);
        }
        byte[] bytes = Files.readAllBytes(classFile);
        String decompiled = decompileClassBytes(classEntryPath, bytes);
        return new ResolveJarEntryResult(decompiled, true, "vineflower");
    }

    private ResolveJarEntryResult resolveJarFileUri(String uri) throws IOException {
        String withoutScheme = uri.substring((SCHEME + "://").length());
        int bangIdx = withoutScheme.indexOf("!/");
        if (bangIdx <= 0) {
            throw new IllegalArgumentException("Invalid kb-jar URI (missing !/): " + uri);
        }
        String jarPathStr = withoutScheme.substring(0, bangIdx);
        String entryPath = withoutScheme.substring(bangIdx + 2);
        Path jarPath = Path.of(jarPathStr).toAbsolutePath().normalize();
        String javaEntryPath = toTopLevelJavaPath(entryPath);

        // 1. Try matching -sources.jar
        Optional<Path> sourceJar = workspaceIndex.findSourceJarForBinaryJar(jarPath);
        if (sourceJar.isPresent()) {
            Optional<String> fromSrcJar = readEntryFromJar(sourceJar.get(), javaEntryPath);
            if (fromSrcJar.isPresent()) {
                return new ResolveJarEntryResult(fromSrcJar.get(), false, "sources-jar");
            }
        }

        // 2. Try all known source JARs in workspace
        for (Path knownSrcJar : workspaceIndex.getAllKnownSourceJars()) {
            Optional<String> fromKnown = readEntryFromJar(knownSrcJar, javaEntryPath);
            if (fromKnown.isPresent()) {
                return new ResolveJarEntryResult(fromKnown.get(), false, "sources-jar");
            }
        }

        // 3. Try .java directly inside the JAR
        Optional<String> directJava = readEntryFromJar(jarPath, javaEntryPath);
        if (directJava.isPresent()) {
            return new ResolveJarEntryResult(directJava.get(), false, "sources-jar");
        }

        // 4. Fallback: decompile .class with Vineflower
        String classEntryPath = entryPath.endsWith(".java")
                ? entryPath.substring(0, entryPath.length() - 5) + ".class"
                : entryPath;
        byte[] classBytes = readBytesFromJar(jarPath, classEntryPath)
                .orElseThrow(() -> new IOException("Entry not found in " + jarPath + ": " + classEntryPath));
        String decompiled = decompileClassBytes(classEntryPath, classBytes);
        return new ResolveJarEntryResult(decompiled, true, "vineflower");
    }

    private static String toTopLevelJavaPath(String entryPath) {
        String noExt = entryPath.endsWith(".class")
                ? entryPath.substring(0, entryPath.length() - 6)
                : (entryPath.endsWith(".java") ? entryPath.substring(0, entryPath.length() - 5) : entryPath);
        int dollarIdx = noExt.indexOf('$');
        if (dollarIdx > 0) {
            int lastSlash = noExt.lastIndexOf('/');
            if (dollarIdx > lastSlash) {
                noExt = noExt.substring(0, dollarIdx);
            }
        }
        return noExt + ".java";
    }

    private static Optional<String> readEntryFromJar(Path jarPath, String entryPath) throws IOException {
        if (!Files.exists(jarPath)) {
            return Optional.empty();
        }
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            JarEntry entry = jar.getJarEntry(entryPath);
            if (entry == null) {
                return Optional.empty();
            }
            try (InputStream is = jar.getInputStream(entry)) {
                return Optional.of(new String(is.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
    }

    private static Optional<byte[]> readBytesFromJar(Path jarPath, String entryPath) throws IOException {
        if (!Files.exists(jarPath)) {
            return Optional.empty();
        }
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            JarEntry entry = jar.getJarEntry(entryPath);
            if (entry == null) {
                return Optional.empty();
            }
            try (InputStream is = jar.getInputStream(entry)) {
                return Optional.of(is.readAllBytes());
            }
        }
    }

    private static Optional<Path> findJdkSrcZip() {
        String javaHome = System.getProperty("java.home");
        if (javaHome == null) {
            return Optional.empty();
        }
        Path home = Path.of(javaHome);
        List<Path> candidates = List.of(
                home.resolve("lib/src.zip"),
                home.resolve("src.zip")
        );
        for (Path p : candidates) {
            if (Files.exists(p)) {
                return Optional.of(p);
            }
        }
        return Optional.empty();
    }

    private String decompileClassBytes(String internalClassPath, byte[] classBytes) throws IOException {
        Path tempRoot = Files.createTempDirectory("kb-vineflower-");
        try {
            Path inputDir = tempRoot.resolve("in");
            Path outputDir = tempRoot.resolve("out");
            Path classFile = inputDir.resolve(internalClassPath);
            Files.createDirectories(classFile.getParent());
            Files.createDirectories(outputDir);
            Files.write(classFile, classBytes);

            // Also include nested inner classes if present? Single class file is fast and clean for MVP.
            Map<String, Object> options = Map.of(
                    IFernflowerPreferences.DECOMPILE_GENERIC_SIGNATURES, "1",
                    IFernflowerPreferences.REMOVE_SYNTHETIC, "1",
                    IFernflowerPreferences.INDENT_STRING, "    "
            );

            ConsoleDecompiler decompiler = new ConsoleDecompiler(outputDir.toFile(), options, IFernflowerLogger.NO_OP) {};
            decompiler.addSource(classFile.toFile());
            decompiler.decompileContext();

            String expectedJavaName = classFile.getFileName().toString().replace(".class", ".java");
            Path outJava = outputDir.resolve(expectedJavaName);
            if (!Files.exists(outJava)) {
                // Search recursively inside outputDir
                try (var stream = Files.walk(outputDir)) {
                    outJava = stream.filter(p -> p.toString().endsWith(".java"))
                            .findFirst()
                            .orElseThrow(() -> new IOException("Vineflower produced no output for " + internalClassPath));
                }
            }
            return "// Decompiled by Vineflower\n" + Files.readString(outJava, StandardCharsets.UTF_8);
        } finally {
            deleteRecursively(tempRoot);
        }
    }

    private static Range findSymbolRange(String sourceContent, String symbolName) {
        if (symbolName == null || symbolName.isBlank()) {
            return new Range(new Position(0, 0), new Position(0, 0));
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return new Range(new Position(0, 0), new Position(0, 0));
        }

        JavaFileObject fileObj = new SimpleJavaFileObject(
                URI.create("string:///Decompiled.java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return sourceContent;
            }
        };

        try {
            JavacTask task = (JavacTask) compiler.getTask(null, null, d -> {}, List.of(), null, List.of(fileObj));
            Iterable<? extends CompilationUnitTree> units = task.parse();
            Trees trees = Trees.instance(task);
            SourcePositions positions = trees.getSourcePositions();

            List<Range> matches = new ArrayList<>();
            for (CompilationUnitTree unit : units) {
                LineMap lineMap = unit.getLineMap();
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitClass(ClassTree node, Void unused) {
                        if (symbolName.equals(node.getSimpleName().toString())) {
                            addRange(unit, node, positions, lineMap, matches);
                        }
                        return super.visitClass(node, unused);
                    }

                    @Override
                    public Void visitMethod(MethodTree node, Void unused) {
                        if (symbolName.equals(node.getName().toString())) {
                            addRange(unit, node, positions, lineMap, matches);
                        }
                        return super.visitMethod(node, unused);
                    }

                    @Override
                    public Void visitVariable(VariableTree node, Void unused) {
                        if (symbolName.equals(node.getName().toString())) {
                            addRange(unit, node, positions, lineMap, matches);
                        }
                        return super.visitVariable(node, unused);
                    }
                }.scan(unit, null);
            }
            if (!matches.isEmpty()) {
                return matches.get(0);
            }
        } catch (Exception ignored) {
            // Fallback below
        }
        return new Range(new Position(0, 0), new Position(0, 0));
    }

    private static void addRange(
            CompilationUnitTree unit,
            Tree node,
            SourcePositions positions,
            LineMap lineMap,
            List<Range> out
    ) {
        long start = positions.getStartPosition(unit, node);
        if (start >= 0) {
            int line = (int) lineMap.getLineNumber(start) - 1;
            int col = (int) lineMap.getColumnNumber(start) - 1;
            Position pos = new Position(Math.max(0, line), Math.max(0, col));
            out.add(new Range(pos, pos));
        }
    }

    private static void deleteRecursively(Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
