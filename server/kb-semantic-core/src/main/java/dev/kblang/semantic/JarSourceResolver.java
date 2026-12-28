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
import dev.kblang.api.plugin.SharedDecompiler;
import dev.kblang.api.plugin.VineflowerSharedDecompiler;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.VariableElement;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Resolves {@code kb-jar://} virtual document URIs from {@code -sources.jar}, JDK {@code src.zip},
 * or Vineflower bytecode decompilation, and locates target symbol positions inside the resolved source.
 */
public class JarSourceResolver {
    public static final String SCHEME = "kb-jar";
    public static final String CLASS_SCHEME = "kb-class";

    private final WorkspaceIndex workspaceIndex;
    private volatile SharedDecompiler sharedDecompiler = VineflowerSharedDecompiler.defaultInstance();
    private volatile Path configuredJavaHome;
    private static final int MAX_CACHE_ENTRIES = 2048;
    private final Set<String> sourceMissCache = ConcurrentHashMap.newKeySet();
    private final Map<String, Map<String, Range>> symbolRangeCache = new ConcurrentHashMap<>();
    private final Map<String, ParsedSymbolIndex> parsedIndexCache = new ConcurrentHashMap<>();

    public JarSourceResolver(WorkspaceIndex workspaceIndex) {
        this.workspaceIndex = workspaceIndex;
    }

    public void setSharedDecompiler(SharedDecompiler sharedDecompiler) {
        if (sharedDecompiler != null) {
            this.sharedDecompiler = sharedDecompiler;
        }
    }

    public SharedDecompiler getSharedDecompiler() {
        return sharedDecompiler;
    }

    public void setConfiguredJavaHome(Path javaHome) {
        this.configuredJavaHome = javaHome;
        clearCache();
    }

    public void clearCache() {
        sharedDecompiler.clearEntryCache();
        sourceMissCache.clear();
        symbolRangeCache.clear();
        parsedIndexCache.clear();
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

    /**
     * Builds a canonical read-only URI for a local {@code .class} file.
     */
    public static String toClassUri(Path classFile) {
        String normalized = classFile.toAbsolutePath().normalize().toString().replace('\\', '/');
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        return CLASS_SCHEME + "://" + normalized;
    }

    public ResolveJarEntryResult resolve(String rawUri) throws IOException {
        String uri = rawUri != null && rawUri.startsWith(CLASS_SCHEME + ":")
                ? rawUri
                : normalizeKbJarUri(rawUri);
        Optional<ResolveJarEntryResult> cached = sharedDecompiler.getCachedEntry(uri);
        if (cached.isPresent()) {
            return cached.get();
        }

        ResolveJarEntryResult result;
        if (uri.startsWith(CLASS_SCHEME + ":")) {
            result = resolveLocalClassUri(uri);
        } else if (uri.startsWith(SCHEME + "://jrt/")) {
            result = resolveJrtUri(uri);
        } else if (uri.startsWith(SCHEME + "://")) {
            result = resolveJarFileUri(uri);
        } else {
            throw new IllegalArgumentException("Unsupported URI scheme: " + rawUri);
        }

        sharedDecompiler.putCachedEntry(uri, result);
        return result;
    }

    private ResolveJarEntryResult resolveLocalClassUri(String uri) throws IOException {
        String pathText = URI.create(uri).getPath();
        if (pathText == null || pathText.isBlank()) {
            throw new IllegalArgumentException("Invalid class URI: " + uri);
        }
        Path classFile = localPath(pathText);
        if (!Files.isRegularFile(classFile)) {
            throw new IOException("Class file not found: " + classFile);
        }
        try {
            String decompiled = decompileClassBytes(
                    classFile.getFileName().toString(), Files.readAllBytes(classFile)
            );
            return new ResolveJarEntryResult(decompiled, true, "vineflower");
        } catch (IOException decompileError) {
            String outline = readJavapOutline(classFile);
            if (outline.isBlank()) {
                throw decompileError;
            }
            return new ResolveJarEntryResult(outline, true, "javap");
        }
    }

    private String readJavapOutline(Path classFile) {
        try {
            String executable = System.getProperty("os.name", "")
                    .toLowerCase()
                    .contains("win") ? "javap.exe" : "javap";
            Path home = resolveEffectiveJavaHome();
            Path javap = home != null ? home.resolve("bin").resolve(executable) : null;
            if (javap == null || !Files.isRegularFile(javap)) {
                return "";
            }
            Process process = new ProcessBuilder(
                    javap.toString(), "-p", classFile.toAbsolutePath().normalize().toString()
            ).redirectErrorStream(true).start();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "";
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return process.exitValue() == 0 ? output : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static String normalizeKbJarUri(String rawUri) {
        if (rawUri == null) {
            return "";
        }
        String decoded = java.net.URLDecoder.decode(rawUri, StandardCharsets.UTF_8);
        if (decoded.startsWith(CLASS_SCHEME + ":")) {
            return decoded;
        }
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
     * VS Code typically serializes a Windows local path as {@code /c:/...}.
     * Java's Windows path parser rejects that leading slash before the drive letter.
     */
    static String normalizeLocalPathText(String rawPath) {
        if (rawPath != null
                && rawPath.length() >= 3
                && rawPath.charAt(0) == '/'
                && Character.isLetter(rawPath.charAt(1))
                && rawPath.charAt(2) == ':') {
            return rawPath.substring(1);
        }
        return rawPath;
    }

    static Path localPath(String rawPath) {
        return Path.of(normalizeLocalPathText(rawPath)).toAbsolutePath().normalize();
    }

    /**
     * Resolves only from real sources ({@code -sources.jar}, JDK {@code src.zip}, or embedded {@code .java}).
     * Never triggers Vineflower bytecode decompilation and caches misses so repeated hovers do zero disk I/O.
     */
    public Optional<ResolveJarEntryResult> resolveFromSourcesOnly(String rawUri) {
        String uri = normalizeKbJarUri(rawUri);
        Optional<ResolveJarEntryResult> cached = sharedDecompiler.getCachedEntry(uri);
        if (cached.isPresent()) {
            return cached.get().isDecompiled() ? Optional.empty() : cached;
        }
        if (sourceMissCache.contains(uri)) {
            return Optional.empty();
        }
        try {
            Optional<ResolveJarEntryResult> found;
            if (uri.startsWith(CLASS_SCHEME + ":")) {
                return Optional.empty();
            } else if (uri.startsWith(SCHEME + "://jrt/")) {
                found = resolveJrtFromSourcesOnly(uri);
            } else if (uri.startsWith(SCHEME + "://")) {
                found = resolveJarFileFromSourcesOnly(uri);
            } else {
                return Optional.empty();
            }
            if (found.isPresent()) {
                sharedDecompiler.putCachedEntry(uri, found.get());
                return found;
            }
            if (sourceMissCache.size() > MAX_CACHE_ENTRIES) {
                sourceMissCache.clear();
            }
            sourceMissCache.add(uri);
            return Optional.empty();
        } catch (Exception e) {
            if (sourceMissCache.size() > MAX_CACHE_ENTRIES) {
                sourceMissCache.clear();
            }
            sourceMissCache.add(uri);
            return Optional.empty();
        }
    }

    /**
     * Fast symbol location for {@code Ctrl+Hover} / {@code goToDefinition}:
     * uses cached content (including previously decompiled classes) or real source JARs,
     * and returns {@code 0:0} without triggering Vineflower decompilation when no source is cached/available.
     */
    public Range locateSymbolFast(String rawUri, String targetSymbolName) {
        String uri = normalizeKbJarUri(rawUri);
        String content = resolveFastContent(uri);
        if (content != null) {
            return lookupCachedSymbolRange(uri, content, targetSymbolName);
        }
        return new Range(new Position(0, 0), new Position(0, 0));
    }

    /**
     * Fast element-aware location for {@code goToDefinition} / {@code hover}:
     * distinguishes constructors (and overloaded constructors/methods by parameter count &amp; simple types)
     * from their enclosing class declaration.
     */
    public Range locateElementFast(String rawUri, Element element) {
        if (element == null) {
            return new Range(new Position(0, 0), new Position(0, 0));
        }
        String uri = normalizeKbJarUri(rawUri);
        String content = resolveFastContent(uri);
        if (content == null) {
            return new Range(new Position(0, 0), new Position(0, 0));
        }
        if (parsedIndexCache.size() > MAX_CACHE_ENTRIES) {
            parsedIndexCache.clear();
        }
        ParsedSymbolIndex parsed = parsedIndexCache.computeIfAbsent(uri, k -> buildParsedSymbolIndex(content));
        Range matched = parsed.locate(element);
        if (matched != null) {
            return matched;
        }
        String fallbackName = element.getKind() == ElementKind.CONSTRUCTOR && element.getEnclosingElement() != null
                ? element.getEnclosingElement().getSimpleName().toString()
                : element.getSimpleName().toString();
        return lookupCachedSymbolRange(uri, content, fallbackName);
    }

    private String resolveFastContent(String normalizedUri) {
        ResolveJarEntryResult cached = sharedDecompiler.getCachedEntry(normalizedUri).orElse(null);
        if (cached == null && normalizedUri.startsWith(CLASS_SCHEME + ":")) {
            try {
                cached = resolve(normalizedUri);
            } catch (IOException e) {
                System.err.println("[kb-java-server] Failed to resolve class file "
                        + normalizedUri + ": " + e.getMessage());
                return null;
            }
        }
        if (cached != null) {
            return cached.getContent();
        }
        Optional<ResolveJarEntryResult> src = resolveFromSourcesOnly(normalizedUri);
        return src.map(ResolveJarEntryResult::getContent).orElse(null);
    }

    /**
     * Resolves the source for {@code uri} and finds the 0-based LSP {@link Range} for the requested symbol.
     */
    public Range resolveAndLocateSymbol(String uri, String targetSymbolName) {
        try {
            String normalized = normalizeKbJarUri(uri);
            ResolveJarEntryResult resolved = resolve(normalized);
            return lookupCachedSymbolRange(normalized, resolved.getContent(), targetSymbolName);
        } catch (Exception e) {
            System.err.println("[kb-java-server] Failed to locate symbol in " + uri + ": " + e.getMessage());
            return new Range(new Position(0, 0), new Position(0, 0));
        }
    }

    private Optional<ResolveJarEntryResult> resolveJrtFromSourcesOnly(String uri) throws IOException {
        String rest = uri.substring((SCHEME + "://jrt/").length());
        int slashIdx = rest.indexOf('/');
        if (slashIdx <= 0) {
            return Optional.empty();
        }
        String moduleName = rest.substring(0, slashIdx);
        String entryPath = rest.substring(slashIdx + 1);
        String javaEntryPath = toTopLevelJavaPath(entryPath);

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
                        return Optional.of(new ResolveJarEntryResult(content, false, "src-zip"));
                    }
                }
            }
        }
        return Optional.empty();
    }

    private ResolveJarEntryResult resolveJrtUri(String uri) throws IOException {
        if (!sourceMissCache.contains(uri)) {
            Optional<ResolveJarEntryResult> fromSrc = resolveJrtFromSourcesOnly(uri);
            if (fromSrc.isPresent()) {
                return fromSrc.get();
            }
            sourceMissCache.add(uri);
        }

        String rest = uri.substring((SCHEME + "://jrt/").length());
        int slashIdx = rest.indexOf('/');
        if (slashIdx <= 0) {
            throw new IllegalArgumentException("Invalid jrt URI: " + uri);
        }
        String moduleName = rest.substring(0, slashIdx);
        String entryPath = rest.substring(slashIdx + 1);

        // Fallback: decompile from jrt:/modules/<module>/<entryPath>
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

    private Optional<ResolveJarEntryResult> resolveJarFileFromSourcesOnly(String uri) throws IOException {
        String withoutScheme = uri.substring((SCHEME + "://").length());
        int bangIdx = withoutScheme.indexOf("!/");
        if (bangIdx <= 0) {
            return Optional.empty();
        }
        String jarPathStr = withoutScheme.substring(0, bangIdx);
        String entryPath = withoutScheme.substring(bangIdx + 2);
        Path jarPath = localPath(jarPathStr);
        String javaEntryPath = toTopLevelJavaPath(entryPath);

        // 1. Try matching -sources.jar
        Optional<Path> sourceJar = workspaceIndex.findSourceJarForBinaryJar(jarPath);
        if (sourceJar.isPresent()) {
            Optional<String> fromSrcJar = readEntryFromJar(sourceJar.get(), javaEntryPath);
            if (fromSrcJar.isPresent()) {
                return Optional.of(new ResolveJarEntryResult(fromSrcJar.get(), false, "sources-jar"));
            }
        }

        // 2. Try all known source JARs in workspace
        for (Path knownSrcJar : workspaceIndex.getAllKnownSourceJars()) {
            Optional<String> fromKnown = readEntryFromJar(knownSrcJar, javaEntryPath);
            if (fromKnown.isPresent()) {
                return Optional.of(new ResolveJarEntryResult(fromKnown.get(), false, "sources-jar"));
            }
        }

        // 3. Try .java directly inside the JAR
        Optional<String> directJava = readEntryFromJar(jarPath, javaEntryPath);
        if (directJava.isPresent()) {
            return Optional.of(new ResolveJarEntryResult(directJava.get(), false, "sources-jar"));
        }

        return Optional.empty();
    }

    private ResolveJarEntryResult resolveJarFileUri(String uri) throws IOException {
        if (!sourceMissCache.contains(uri)) {
            Optional<ResolveJarEntryResult> fromSrc = resolveJarFileFromSourcesOnly(uri);
            if (fromSrc.isPresent()) {
                return fromSrc.get();
            }
            sourceMissCache.add(uri);
        }

        String withoutScheme = uri.substring((SCHEME + "://").length());
        int bangIdx = withoutScheme.indexOf("!/");
        if (bangIdx <= 0) {
            throw new IllegalArgumentException("Invalid kb-jar URI (missing !/): " + uri);
        }
        String jarPathStr = withoutScheme.substring(0, bangIdx);
        String entryPath = withoutScheme.substring(bangIdx + 2);
        Path jarPath = localPath(jarPathStr);

        // Fallback: decompile .class with Vineflower
        String classEntryPath = entryPath.endsWith(".java")
                ? entryPath.substring(0, entryPath.length() - 5) + ".class"
                : entryPath;
        byte[] classBytes = readBytesFromJar(jarPath, classEntryPath)
                .orElseThrow(() -> new IOException("Entry not found in " + jarPath + ": " + classEntryPath));
        Map<String, byte[]> innerClasses = readInnerClassBytesFromJar(jarPath, classEntryPath);
        String decompiled = decompileClassBytes(classEntryPath, classBytes, innerClasses);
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

    private Path resolveEffectiveJavaHome() {
        Path custom = this.configuredJavaHome;
        if (custom != null && Files.isDirectory(custom)) {
            return custom;
        }
        String sysHome = System.getProperty("java.home");
        return (sysHome != null && !sysHome.isBlank()) ? Path.of(sysHome) : null;
    }

    private Optional<Path> findJdkSrcZip() {
        Path home = resolveEffectiveJavaHome();
        if (home == null) {
            return Optional.empty();
        }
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

    private static Map<String, byte[]> readInnerClassBytesFromJar(Path jarPath, String classPath) {
        return VineflowerSharedDecompiler.readInnerClassBytesFromJar(jarPath, classPath);
    }

    private String decompileClassBytes(String internalClassPath, byte[] classBytes) throws IOException {
        return sharedDecompiler.decompile(internalClassPath, classBytes);
    }

    private String decompileClassBytes(
            String internalClassPath,
            byte[] classBytes,
            Map<String, byte[]> innerClasses
    ) throws IOException {
        return sharedDecompiler.decompile(internalClassPath, classBytes, innerClasses);
    }

    private Range lookupCachedSymbolRange(String normalizedUri, String sourceContent, String symbolName) {
        if (symbolName == null || symbolName.isBlank()) {
            return new Range(new Position(0, 0), new Position(0, 0));
        }
        if (symbolRangeCache.size() > MAX_CACHE_ENTRIES) {
            symbolRangeCache.clear();
        }
        Map<String, Range> index = symbolRangeCache.computeIfAbsent(normalizedUri, k -> indexSymbolRanges(sourceContent));
        return index.getOrDefault(symbolName, new Range(new Position(0, 0), new Position(0, 0)));
    }

    private static Map<String, Range> indexSymbolRanges(String sourceContent) {
        Map<String, Range> index = new HashMap<>();
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null || sourceContent == null || sourceContent.isBlank()) {
            return index;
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

            for (CompilationUnitTree unit : units) {
                LineMap lineMap = unit.getLineMap();
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitClass(ClassTree node, Void unused) {
                        recordRange(index, node.getSimpleName().toString(), unit, node, positions, lineMap);
                        return super.visitClass(node, unused);
                    }

                    @Override
                    public Void visitMethod(MethodTree node, Void unused) {
                        recordRange(index, node.getName().toString(), unit, node, positions, lineMap);
                        return super.visitMethod(node, unused);
                    }

                    @Override
                    public Void visitVariable(VariableTree node, Void unused) {
                        recordRange(index, node.getName().toString(), unit, node, positions, lineMap);
                        return super.visitVariable(node, unused);
                    }
                }.scan(unit, null);
            }
        } catch (Exception ignored) {
            // Fallback to partial/empty index
        }
        return index;
    }

    private static void recordRange(
            Map<String, Range> index,
            String name,
            CompilationUnitTree unit,
            Tree node,
            SourcePositions positions,
            LineMap lineMap
    ) {
        if (name == null || name.isEmpty() || index.containsKey(name)) {
            return;
        }
        long start = positions.getStartPosition(unit, node);
        if (start >= 0) {
            Position pos = JavaCompilerEngine.offsetToPosition(lineMap, start);
            index.put(name, new Range(pos, pos));
        }
    }

    private record MethodDeclEntry(
            String ownerSimpleName,
            boolean isConstructor,
            String name,
            List<String> paramSimpleTypes,
            Range range
    ) {
    }

    private record FieldDeclEntry(
            String ownerSimpleName,
            String name,
            Range range
    ) {
    }

    private static final class ParsedSymbolIndex {
        private final Map<String, Range> classes = new HashMap<>();
        private final List<MethodDeclEntry> methods = new ArrayList<>();
        private final List<FieldDeclEntry> fields = new ArrayList<>();

        Range locate(Element element) {
            ElementKind kind = element.getKind();
            String ownerSimple = element.getEnclosingElement() != null
                    ? element.getEnclosingElement().getSimpleName().toString()
                    : "";

            if (kind == ElementKind.CLASS || kind == ElementKind.INTERFACE
                    || kind == ElementKind.ENUM || kind == ElementKind.RECORD
                    || kind == ElementKind.ANNOTATION_TYPE) {
                return classes.get(element.getSimpleName().toString());
            }

            if ((kind == ElementKind.CONSTRUCTOR || kind == ElementKind.METHOD)
                    && element instanceof ExecutableElement exec) {
                boolean isCtor = kind == ElementKind.CONSTRUCTOR;
                String targetName = isCtor ? "<init>" : exec.getSimpleName().toString();
                List<String> expectedParams = new ArrayList<>(exec.getParameters().size());
                for (VariableElement param : exec.getParameters()) {
                    expectedParams.add(simplifyTypeForMatch(param.asType().toString()));
                }

                Range exactMatch = null;
                Range arityMatch = null;
                Range firstMatch = null;
                for (MethodDeclEntry entry : methods) {
                    if (entry.isConstructor() != isCtor) {
                        continue;
                    }
                    if (!isCtor && !targetName.equals(entry.name())) {
                        continue;
                    }
                    if (!ownerSimple.isEmpty() && !ownerSimple.equals(entry.ownerSimpleName())) {
                        continue;
                    }
                    if (firstMatch == null) {
                        firstMatch = entry.range();
                    }
                    if (entry.paramSimpleTypes().size() == expectedParams.size()) {
                        if (arityMatch == null) {
                            arityMatch = entry.range();
                        }
                        if (paramsMatch(entry.paramSimpleTypes(), expectedParams)) {
                            exactMatch = entry.range();
                            break;
                        }
                    }
                }
                if (exactMatch != null) return exactMatch;
                if (arityMatch != null) return arityMatch;
                if (firstMatch != null) return firstMatch;
                if (isCtor && !ownerSimple.isEmpty()) {
                    return classes.get(ownerSimple);
                }
                return null;
            }

            if (kind == ElementKind.FIELD || kind == ElementKind.ENUM_CONSTANT
                    || kind == ElementKind.RECORD_COMPONENT) {
                String name = element.getSimpleName().toString();
                for (FieldDeclEntry f : fields) {
                    if (name.equals(f.name()) && (ownerSimple.isEmpty() || ownerSimple.equals(f.ownerSimpleName()))) {
                        return f.range();
                    }
                }
            }
            return null;
        }
    }

    private static ParsedSymbolIndex buildParsedSymbolIndex(String sourceContent) {
        ParsedSymbolIndex parsed = new ParsedSymbolIndex();
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null || sourceContent == null || sourceContent.isBlank()) {
            return parsed;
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

            for (CompilationUnitTree unit : units) {
                LineMap lineMap = unit.getLineMap();
                java.util.Deque<String> ownerStack = new java.util.ArrayDeque<>();
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitClass(ClassTree node, Void unused) {
                        String clsName = node.getSimpleName().toString();
                        if (!clsName.isEmpty()) {
                            Range r = JavaCompilerEngine.findDeclNameRangePublic(
                                    unit, node, positions, lineMap, sourceContent, clsName);
                            parsed.classes.putIfAbsent(clsName, r);
                        }
                        ownerStack.push(clsName);
                        try {
                            return super.visitClass(node, unused);
                        } finally {
                            ownerStack.pop();
                        }
                    }

                    @Override
                    public Void visitMethod(MethodTree node, Void unused) {
                        String owner = ownerStack.isEmpty() ? "" : ownerStack.peek();
                        String n = node.getName().toString();
                        boolean isCtor = "<init>".equals(n);
                        String declName = isCtor ? owner : n;
                        List<String> paramTypes = new ArrayList<>(node.getParameters().size());
                        for (VariableTree p : node.getParameters()) {
                            String rawType = p.getType() != null ? p.getType().toString() : "";
                            paramTypes.add(simplifyTypeForMatch(rawType));
                        }
                        Range r = JavaCompilerEngine.findDeclNameRangePublic(
                                unit, node, positions, lineMap, sourceContent, declName);
                        parsed.methods.add(new MethodDeclEntry(owner, isCtor, n, paramTypes, r));
                        return super.visitMethod(node, unused);
                    }

                    @Override
                    public Void visitVariable(VariableTree node, Void unused) {
                        String owner = ownerStack.isEmpty() ? "" : ownerStack.peek();
                        String n = node.getName().toString();
                        if (!n.isEmpty()) {
                            Range r = JavaCompilerEngine.findDeclNameRangePublic(
                                    unit, node, positions, lineMap, sourceContent, n);
                            parsed.fields.add(new FieldDeclEntry(owner, n, r));
                        }
                        return super.visitVariable(node, unused);
                    }
                }.scan(unit, null);
            }
        } catch (Exception ignored) {
        }
        return parsed;
    }

    static String simplifyTypeForMatch(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return "";
        }
        // Strip annotations like @Nullable and generics like <String, Integer>
        String s = rawType.replaceAll("@[A-Za-z0-9_$.]+(?:\\([^)]*\\))?\\s*", "").trim();
        s = stripGenericsBalanced(s);
        // Normalize varargs `...` to `[]`
        s = s.replace("...", "[]").replaceAll("\\s+", "");
        int arrayIdx = s.indexOf('[');
        String base = arrayIdx >= 0 ? s.substring(0, arrayIdx) : s;
        String suffix = arrayIdx >= 0 ? s.substring(arrayIdx) : "";
        int lastDot = base.lastIndexOf('.');
        if (lastDot >= 0) {
            base = base.substring(lastDot + 1);
        }
        return base + suffix;
    }

    private static String stripGenericsBalanced(String type) {
        StringBuilder sb = new StringBuilder(type.length());
        int depth = 0;
        for (int i = 0; i < type.length(); i++) {
            char c = type.charAt(i);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                if (depth > 0) depth--;
            } else if (depth == 0) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static boolean paramsMatch(List<String> declared, List<String> expected) {
        if (declared.size() != expected.size()) {
            return false;
        }
        for (int i = 0; i < declared.size(); i++) {
            String d = declared.get(i);
            String e = expected.get(i);
            if (!d.equals(e)) {
                return false;
            }
        }
        return true;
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
