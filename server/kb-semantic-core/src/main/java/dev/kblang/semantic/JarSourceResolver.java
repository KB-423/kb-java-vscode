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
import org.jetbrains.java.decompiler.main.Fernflower;
import org.jetbrains.java.decompiler.main.extern.IContextSource;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;
import org.jetbrains.java.decompiler.main.extern.IResultSaver;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Resolves {@code kb-jar://} virtual document URIs from {@code -sources.jar}, JDK {@code src.zip},
 * or Vineflower bytecode decompilation, and locates target symbol positions inside the resolved source.
 */
public class JarSourceResolver {
    public static final String SCHEME = "kb-jar";
    public static final String CLASS_SCHEME = "kb-class";

    private final WorkspaceIndex workspaceIndex;
    private final Map<String, ResolveJarEntryResult> cache = new ConcurrentHashMap<>();
    private final Set<String> sourceMissCache = ConcurrentHashMap.newKeySet();
    private final Map<String, Map<String, Range>> symbolRangeCache = new ConcurrentHashMap<>();

    public JarSourceResolver(WorkspaceIndex workspaceIndex) {
        this.workspaceIndex = workspaceIndex;
    }

    public void clearCache() {
        cache.clear();
        sourceMissCache.clear();
        symbolRangeCache.clear();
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
        ResolveJarEntryResult cached = cache.get(uri);
        if (cached != null) {
            return cached;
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

        cache.put(uri, result);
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

    private static String readJavapOutline(Path classFile) {
        try {
            String executable = System.getProperty("os.name", "")
                    .toLowerCase()
                    .contains("win") ? "javap.exe" : "javap";
            Path javap = Path.of(System.getProperty("java.home"), "bin", executable);
            if (!Files.isRegularFile(javap)) {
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
        ResolveJarEntryResult cached = cache.get(uri);
        if (cached != null) {
            return cached.isDecompiled() ? Optional.empty() : Optional.of(cached);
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
                cache.put(uri, found.get());
                return found;
            }
            sourceMissCache.add(uri);
            return Optional.empty();
        } catch (Exception e) {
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
        ResolveJarEntryResult cached = cache.get(uri);
        if (cached == null && uri.startsWith(CLASS_SCHEME + ":")) {
            try {
                cached = resolve(uri);
            } catch (IOException e) {
                System.err.println("[kb-java-server] Failed to resolve class file "
                        + uri + ": " + e.getMessage());
                return new Range(new Position(0, 0), new Position(0, 0));
            }
        }
        if (cached != null) {
            return lookupCachedSymbolRange(uri, cached.getContent(), targetSymbolName);
        }
        Optional<ResolveJarEntryResult> src = resolveFromSourcesOnly(uri);
        if (src.isPresent()) {
            return lookupCachedSymbolRange(uri, src.get().getContent(), targetSymbolName);
        }
        return new Range(new Position(0, 0), new Position(0, 0));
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

    private static Map<String, byte[]> readInnerClassBytesFromJar(Path jarPath, String classPath) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        if (!Files.isRegularFile(jarPath) || !classPath.endsWith(".class")) {
            return out;
        }
        String prefix = classPath.substring(0, classPath.length() - 6) + "$";
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> en = jar.entries();
            while (en.hasMoreElements()) {
                JarEntry je = en.nextElement();
                String name = je.getName();
                if (!je.isDirectory() && name.startsWith(prefix) && name.endsWith(".class")) {
                    try (InputStream is = jar.getInputStream(je)) {
                        out.put(name, is.readAllBytes());
                    } catch (IOException ignored) {
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    private static final String DECOMPILER_CACHE_VERSION = "vf-1.11.1-mem-v1";
    private static final Path DISK_CACHE_DIR = Path.of(
            System.getProperty("user.home", "."), ".cache", "kb-lang", "decompile"
    );

    private String decompileClassBytes(String internalClassPath, byte[] classBytes) throws IOException {
        return decompileClassBytes(internalClassPath, classBytes, Map.of());
    }

    private String decompileClassBytes(
            String internalClassPath,
            byte[] classBytes,
            Map<String, byte[]> innerClasses
    ) throws IOException {
        String cacheKey = computeDecompileCacheKey(internalClassPath, classBytes, innerClasses);
        Optional<String> diskHit = readDiskCache(cacheKey);
        if (diskHit.isPresent()) {
            return diskHit.get();
        }

        Map<String, byte[]> entries = new LinkedHashMap<>();
        String normalizedMain = normalizeClassPath(internalClassPath);
        entries.put(normalizedMain, classBytes);
        if (innerClasses != null) {
            for (Map.Entry<String, byte[]> inner : innerClasses.entrySet()) {
                entries.put(normalizeClassPath(inner.getKey()), inner.getValue());
            }
        }

        Map<String, Object> options = Map.of(
                IFernflowerPreferences.DECOMPILE_GENERIC_SIGNATURES, "1",
                IFernflowerPreferences.REMOVE_SYNTHETIC, "1",
                IFernflowerPreferences.BYTECODE_SOURCE_MAPPING, "1",
                IFernflowerPreferences.INDENT_STRING, "    "
        );

        AtomicReference<String> captured = new AtomicReference<>();
        String mainQualified = normalizedMain.endsWith(".class")
                ? normalizedMain.substring(0, normalizedMain.length() - 6)
                : normalizedMain;

        IContextSource memorySource = new IContextSource() {
            @Override
            public String getName() {
                return "kb-memory";
            }

            @Override
            public Entries getEntries() {
                List<Entry> classes = new ArrayList<>(entries.size());
                for (String key : entries.keySet()) {
                    String base = key.endsWith(".class") ? key.substring(0, key.length() - 6) : key;
                    classes.add(Entry.atBase(base));
                }
                return new Entries(classes, List.of(), List.of());
            }

            @Override
            public InputStream getInputStream(String resource) {
                String norm = normalizeClassPath(resource);
                byte[] data = entries.get(norm);
                if (data == null && !norm.endsWith(".class")) {
                    data = entries.get(norm + ".class");
                }
                return data != null ? new ByteArrayInputStream(data) : null;
            }

            @Override
            public IOutputSink createOutputSink(IResultSaver saver) {
                return new IOutputSink() {
                    @Override public void begin() {}
                    @Override
                    public void acceptClass(String qualifiedName, String fileName, String content, int[] mapping) {
                        if (content == null) return;
                        if (qualifiedName != null && qualifiedName.equals(mainQualified)) {
                            captured.set(content);
                        } else {
                            captured.compareAndSet(null, content);
                        }
                    }
                    @Override public void acceptDirectory(String directory) {}
                    @Override public void acceptOther(String path) {}
                    @Override public void close() {}
                };
            }
        };

        IResultSaver noopSaver = new IResultSaver() {
            @Override public void saveFolder(String path) {}
            @Override public void copyFile(String source, String path, String entryName) {}
            @Override public void saveClassFile(String path, String qualifiedName, String entryName, String content, int[] mapping) {
                if (content != null) {
                    captured.compareAndSet(null, content);
                }
            }
            @Override public void createArchive(String path, String archiveName, Manifest manifest) {}
            @Override public void saveDirEntry(String path, String archiveName, String entryName) {}
            @Override public void copyEntry(String source, String path, String archiveName, String entryName) {}
            @Override public void saveClassEntry(String path, String archiveName, String qualifiedName, String entryName, String content) {
                if (content != null) {
                    captured.compareAndSet(null, content);
                }
            }
            @Override public void closeArchive(String path, String archiveName) {}
        };

        Fernflower fernflower = new Fernflower(noopSaver, options, IFernflowerLogger.NO_OP);
        try {
            fernflower.addSource(memorySource);
            fernflower.decompileContext();
        } finally {
            fernflower.clearContext();
        }

        String raw = captured.get();
        if (raw == null || raw.isBlank()) {
            throw new IOException("Vineflower produced no output for " + internalClassPath);
        }
        String result = "// Decompiled by Vineflower\n" + raw;
        writeDiskCache(cacheKey, result);
        return result;
    }

    private static String normalizeClassPath(String p) {
        String s = p.replace('\\', '/');
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        return s;
    }

    private static String computeDecompileCacheKey(
            String internalClassPath,
            byte[] classBytes,
            Map<String, byte[]> innerClasses
    ) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(DECOMPILER_CACHE_VERSION.getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(internalClassPath.getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(classBytes);
            if (innerClasses != null && !innerClasses.isEmpty()) {
                for (Map.Entry<String, byte[]> e : innerClasses.entrySet()) {
                    md.update((byte) 0);
                    md.update(e.getKey().getBytes(StandardCharsets.UTF_8));
                    md.update(e.getValue());
                }
            }
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static Optional<String> readDiskCache(String cacheKey) {
        if (cacheKey == null) return Optional.empty();
        try {
            Path file = DISK_CACHE_DIR.resolve(cacheKey.substring(0, 2)).resolve(cacheKey + ".java");
            if (Files.isRegularFile(file)) {
                return Optional.of(Files.readString(file, StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
        return Optional.empty();
    }

    private static void writeDiskCache(String cacheKey, String content) {
        if (cacheKey == null || content == null) return;
        try {
            Path dir = DISK_CACHE_DIR.resolve(cacheKey.substring(0, 2));
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(cacheKey + ".java"), content, StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    private Range lookupCachedSymbolRange(String normalizedUri, String sourceContent, String symbolName) {
        if (symbolName == null || symbolName.isBlank()) {
            return new Range(new Position(0, 0), new Position(0, 0));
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
            int line = (int) lineMap.getLineNumber(start) - 1;
            int col = (int) lineMap.getColumnNumber(start) - 1;
            Position pos = new Position(Math.max(0, line), Math.max(0, col));
            index.put(name, new Range(pos, pos));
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
