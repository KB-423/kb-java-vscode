package dev.kblang.kotlin;

import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.jetbrains.java.decompiler.main.Fernflower;
import org.jetbrains.java.decompiler.main.extern.IContextSource;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;
import org.jetbrains.java.decompiler.main.extern.IResultSaver;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Resolves Kotlin definition targets that live in dependency JARs or the JDK.
 *
 * <p>VS Code must be able to create a text model for the definition target before it renders
 * Ctrl/Cmd-hover link underlines. Using a Kotlin-owned virtual scheme keeps that path independent
 * from the optional Java extension and its language server lifecycle.</p>
 */
final class KotlinJarSourceResolver {
    static final String SCHEME = "kb-kt-jar";
    private static final String PREFIX = SCHEME + "://";
    private static final String JRT_PREFIX = PREFIX + "jrt/";

    private final Map<String, ResolveJarEntryResult> sourceCache = new ConcurrentHashMap<>();
    private final Map<Path, Map<String, String>> sourcesJarIndexCache = new ConcurrentHashMap<>();

    static String toKotlinJarUri(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            return rawUri;
        }
        if (rawUri.startsWith(PREFIX)) {
            return rawUri;
        }
        if (rawUri.startsWith("kb-kt-jar:/")) {
            String rest = rawUri.substring("kb-kt-jar:".length());
            return rest.startsWith("/jrt/")
                    ? PREFIX + rest.substring(1)
                    : PREFIX + rest;
        }
        if (rawUri.startsWith("kb-jar://")) {
            return PREFIX + rawUri.substring("kb-jar://".length());
        }
        return rawUri;
    }

    ResolveJarEntryResult resolve(String rawUri) throws IOException {
        String uri = normalize(rawUri);
        ResolveJarEntryResult cached = sourceCache.get(uri);
        if (cached != null) {
            return cached;
        }

        ResolveJarEntryResult resolved;
        synchronized (sourceCache) {
            cached = sourceCache.get(uri);
            if (cached != null) {
                return cached;
            }
            resolved = uri.startsWith(JRT_PREFIX)
                    ? resolveJrt(uri)
                    : resolveJarFile(uri);
            sourceCache.put(uri, resolved);
        }
        return resolved;
    }

    Range locateSymbol(String rawUri, String symbolName, boolean constructor) {
        if (symbolName == null || symbolName.isBlank()) {
            return origin();
        }
        try {
            String content = resolve(rawUri).getContent();
            if (symbolName == null || symbolName.isBlank() || "<init>".equals(symbolName)) {
                return origin();
            }
            String[] lines = content.split("\n", -1);
            Pattern methodPattern = Pattern.compile(
                    "\\b" + Pattern.quote(symbolName) + "(?=\\s*\\()"
            );
            Pattern symbolPattern = Pattern.compile(
                    "\\b" + Pattern.quote(symbolName) + "\\b"
            );
            Pattern preferred = methodPattern;
            Range found = null;
            found = findRange(lines, preferred);
            if (found == null && preferred != symbolPattern) {
                found = findRange(lines, symbolPattern);
            }
            return found != null ? found : origin();
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] Failed to resolve " + rawUri + ": " + e.getMessage());
            return origin();
        }
    }

    private ResolveJarEntryResult resolveJarFile(String uri) throws IOException {
        boolean forceJavaView = false;
        String baseUri = uri;
        int qIdx = uri.indexOf('?');
        if (qIdx >= 0) {
            String query = uri.substring(qIdx + 1);
            forceJavaView = query.contains("view=java");
            baseUri = uri.substring(0, qIdx);
        }
        String withoutScheme = baseUri.substring(PREFIX.length());
        int bang = withoutScheme.indexOf("!/");
        if (bang <= 0) {
            throw new IllegalArgumentException("Invalid Kotlin JAR URI: " + uri);
        }
        Path jarPath = Path.of(withoutScheme.substring(0, bang));
        String entryPath = withoutScheme.substring(bang + 2);
        String javaPath = toTopLevelJavaPath(entryPath);

        String classPath = entryPath.endsWith(".java")
                ? entryPath.substring(0, entryPath.length() - 5) + ".class"
                : entryPath.endsWith(".kt")
                ? entryPath.substring(0, entryPath.length() - 3) + ".class"
                : entryPath;
        Optional<byte[]> classBytesOpt = readBytesFromJar(jarPath, classPath);
        String sourceFileAttr = classBytesOpt.map(KotlinJarSourceResolver::readSourceFileAttribute).orElse(null);

        if (!forceJavaView) {
            List<String> candidateSourceFiles = new ArrayList<>();
            if (sourceFileAttr != null && !sourceFileAttr.isBlank()) {
                candidateSourceFiles.add(sourceFileAttr);
            }
            if (classBytesOpt.isPresent()) {
                for (String partInternal : KotlinMetadataStubRenderer.extractMultiFilePartNames(classBytesOpt.get())) {
                    String partPath = partInternal.endsWith(".class") ? partInternal : partInternal + ".class";
                    readBytesFromJar(jarPath, partPath)
                            .map(KotlinJarSourceResolver::readSourceFileAttribute)
                            .filter(s -> s != null && !s.isBlank())
                            .ifPresent(candidateSourceFiles::add);
                }
            }

            Optional<String> source = Optional.empty();
            Optional<Path> siblingSources = siblingSourcesJar(jarPath);
            if (siblingSources.isPresent()) {
                for (String sf : candidateSourceFiles) {
                    source = findSourceInJar(siblingSources.get(), entryPath, javaPath, sf);
                    if (source.isPresent()) break;
                }
                if (source.isEmpty()) {
                    source = findSourceInJar(siblingSources.get(), entryPath, javaPath, null);
                }
            }
            if (source.isEmpty()) {
                source = findSourceInJar(jarPath, entryPath, javaPath, sourceFileAttr);
            }
            if (source.isPresent()) {
                return new ResolveJarEntryResult(source.get(), false, "sources-jar");
            }
        }

        byte[] bytes = classBytesOpt.orElseThrow(() -> new IOException(
                "Entry not found in " + jarPath + ": " + classPath
        ));

        // Dual-path decompilation: Kotlin .class defaults to fast @kotlin.Metadata declaration stub
        if (!forceJavaView) {
            Optional<String> ktStub = KotlinMetadataStubRenderer.render(
                    classPath,
                    bytes,
                    entry -> {
                        try {
                            return readBytesFromJar(jarPath, entry);
                        } catch (IOException ignored) {
                            return Optional.empty();
                        }
                    }
            );
            if (ktStub.isPresent()) {
                return new ResolveJarEntryResult(ktStub.get(), true, "kotlin-metadata");
            }
        }

        Map<String, byte[]> innerClasses = readInnerClassBytesFromJar(jarPath, classPath);
        try {
            return new ResolveJarEntryResult(
                    decompileClassBytes(classPath, bytes, innerClasses), true, "vineflower"
            );
        } catch (IOException decompileError) {
            String outline = readJavapOutline(jarPath, classPath);
            if (outline.isBlank()) {
                throw decompileError;
            }
            return new ResolveJarEntryResult(outline, true, "javap");
        }
    }

    private ResolveJarEntryResult resolveJrt(String uri) throws IOException {
        String rest = uri.substring(JRT_PREFIX.length());
        int slash = rest.indexOf('/');
        if (slash <= 0) {
            throw new IllegalArgumentException("Invalid Kotlin JRT URI: " + uri);
        }
        String moduleName = rest.substring(0, slash);
        String entryPath = rest.substring(slash + 1);
        String javaPath = toTopLevelJavaPath(entryPath);

        Optional<Path> srcZip = findJdkSrcZip();
        if (srcZip.isPresent()) {
            Optional<String> source = readEntryFromJar(
                    srcZip.get(), moduleName + "/" + javaPath
            );
            if (source.isEmpty()) {
                source = readEntryFromJar(srcZip.get(), javaPath);
            }
            if (source.isPresent()) {
                return new ResolveJarEntryResult(source.get(), false, "src-zip");
            }
        }

        String classPath = entryPath.endsWith(".java")
                ? entryPath.substring(0, entryPath.length() - 5) + ".class"
                : entryPath;
        FileSystem jrtFs = FileSystems.getFileSystem(URI.create("jrt:/"));
        Path classFile = jrtFs.getPath("modules", moduleName, classPath);
        if (!Files.exists(classFile)) {
            throw new IOException("JRT class not found: " + classFile);
        }
        try {
            return new ResolveJarEntryResult(
                    decompileClassBytes(classPath, Files.readAllBytes(classFile), Map.of()),
                    true,
                    "vineflower"
            );
        } catch (IOException decompileError) {
            String outline = readJavapModuleOutline(moduleName, classPath);
            if (outline.isBlank()) {
                throw decompileError;
            }
            return new ResolveJarEntryResult(outline, true, "javap");
        }
    }

    private static Range findRange(String[] lines, Pattern pattern) {
        for (int lineNumber = 0; lineNumber < lines.length; lineNumber++) {
            String line = lines[lineNumber];
            String stripped = line.stripLeading();
            if (stripped.startsWith("//") || stripped.startsWith("*")) {
                continue;
            }
            Matcher matcher = pattern.matcher(line);
            if (matcher.find()) {
                return new Range(
                        new Position(lineNumber, matcher.start()),
                        new Position(lineNumber, matcher.end())
                );
            }
        }
        return null;
    }

    private static Optional<Path> siblingSourcesJar(Path binaryJar) {
        String name = binaryJar.getFileName().toString();
        if (!name.endsWith(".jar")) {
            return Optional.empty();
        }
        Path sourceJar = binaryJar.resolveSibling(
                name.substring(0, name.length() - 4) + "-sources.jar"
        );
        return Files.isRegularFile(sourceJar) ? Optional.of(sourceJar) : Optional.empty();
    }

    private static Optional<Path> findJdkSrcZip() {
        String javaHome = System.getProperty("java.home");
        if (javaHome == null || javaHome.isBlank()) {
            return Optional.empty();
        }
        Path home = Path.of(javaHome);
        return Stream.of(home.resolve("lib/src.zip"), home.resolve("src.zip"))
                .filter(Files::isRegularFile)
                .findFirst();
    }

    private static Optional<String> readEntryFromJar(Path jarPath, String entryPath) throws IOException {
        if (!Files.isRegularFile(jarPath)) {
            return Optional.empty();
        }
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            JarEntry entry = jar.getJarEntry(entryPath);
            if (entry == null) {
                return Optional.empty();
            }
            try (InputStream input = jar.getInputStream(entry)) {
                return Optional.of(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
    }

    private static Optional<byte[]> readBytesFromJar(Path jarPath, String entryPath) throws IOException {
        if (!Files.isRegularFile(jarPath)) {
            return Optional.empty();
        }
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            JarEntry entry = jar.getJarEntry(entryPath);
            if (entry == null) {
                return Optional.empty();
            }
            try (InputStream input = jar.getInputStream(entry)) {
                return Optional.of(input.readAllBytes());
            }
        }
    }

    private static String readJavapOutline(Path jarPath, String entryPath) {
        String binaryName = entryPath.endsWith(".class")
                ? entryPath.substring(0, entryPath.length() - 6).replace('/', '.')
                : entryPath;
        return runJavap(
                "-p",
                "-classpath", jarPath.toAbsolutePath().normalize().toString(),
                binaryName
        );
    }

    private static String readJavapModuleOutline(String moduleName, String entryPath) {
        String binaryName = entryPath.endsWith(".class")
                ? entryPath.substring(0, entryPath.length() - 6).replace('/', '.')
                : entryPath;
        return runJavap("-p", "--module", moduleName, binaryName);
    }

    private static String runJavap(String... arguments) {
        try {
            String name = System.getProperty("os.name", "")
                    .toLowerCase()
                    .contains("win") ? "javap.exe" : "javap";
            Path javap = Path.of(System.getProperty("java.home"), "bin", name);
            if (!Files.isRegularFile(javap)) {
                return "";
            }
            String[] command = new String[arguments.length + 1];
            command[0] = javap.toString();
            System.arraycopy(arguments, 0, command, 1, arguments.length);
            Process process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "";
            }
            String output = new String(
                    process.getInputStream().readAllBytes(), StandardCharsets.UTF_8
            );
            return process.exitValue() == 0 ? output : "";
        } catch (Exception e) {
            return "";
        }
    }

    private Optional<String> findSourceInJar(
            Path jarPath,
            String entryPath,
            String javaPath,
            String sourceFileAttr
    ) throws IOException {
        String pkgDir = "";
        int lastSlash = entryPath.lastIndexOf('/');
        if (lastSlash > 0) {
            pkgDir = entryPath.substring(0, lastSlash + 1);
        }
        // 1. Exact SourceFile attribute match (e.g. kotlin/math/MathJVM.kt)
        if (sourceFileAttr != null && !sourceFileAttr.isBlank()) {
            String exact = pkgDir + sourceFileAttr;
            Optional<String> hit = readEntryFromJar(jarPath, exact);
            if (hit.isPresent()) return hit;
            String mapped = resolveMultiplatformSourceEntry(jarPath, pkgDir, sourceFileAttr);
            if (mapped != null) {
                hit = readEntryFromJar(jarPath, mapped);
                if (hit.isPresent()) return hit;
            }
        }
        // 2. Direct .kt / .java top-level path match
        String ktPath = javaPath.endsWith(".java")
                ? javaPath.substring(0, javaPath.length() - 5) + ".kt"
                : javaPath;
        Optional<String> ktHit = readEntryFromJar(jarPath, ktPath);
        if (ktHit.isPresent()) return ktHit;
        Optional<String> javaHit = readEntryFromJar(jarPath, javaPath);
        if (javaHit.isPresent()) return javaHit;

        String ktMapped = resolveMultiplatformSourceEntry(jarPath, pkgDir,
                ktPath.substring(ktPath.lastIndexOf('/') + 1));
        if (ktMapped != null) {
            return readEntryFromJar(jarPath, ktMapped);
        }
        return Optional.empty();
    }

    private String resolveMultiplatformSourceEntry(Path jarPath, String pkgDir, String fileName) {
        Map<String, String> idx = sourcesJarIndexCache.computeIfAbsent(jarPath, p -> {
            Map<String, String> map = new LinkedHashMap<>();
            if (!Files.isRegularFile(p)) return map;
            try (JarFile jar = new JarFile(p.toFile())) {
                Enumeration<JarEntry> en = jar.entries();
                while (en.hasMoreElements()) {
                    JarEntry je = en.nextElement();
                    if (je.isDirectory()) continue;
                    String name = je.getName();
                    if (name.endsWith(".kt") || name.endsWith(".java")) {
                        map.putIfAbsent(name, name);
                        int slash = name.lastIndexOf('/');
                        String base = slash >= 0 ? name.substring(slash + 1) : name;
                        map.putIfAbsent("FILE:" + base, name);
                    }
                }
            } catch (IOException ignored) {
            }
            return map;
        });
        String suffix = "/" + pkgDir + fileName;
        for (String full : idx.values()) {
            if (full.endsWith(suffix) || full.equals(pkgDir + fileName)) {
                return full;
            }
        }
        return idx.get("FILE:" + fileName);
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

    private static String readSourceFileAttribute(byte[] classBytes) {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new ByteArrayInputStream(classBytes)))) {
            if (in.readInt() != 0xCAFEBABE) return null;
            in.readUnsignedShort(); // minor
            in.readUnsignedShort(); // major
            int cpCount = in.readUnsignedShort();
            String[] utf8 = new String[cpCount];
            for (int i = 1; i < cpCount; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf8[i] = in.readUTF();
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
                    case 5, 6 -> {
                        in.skipBytes(8);
                        i++;
                    }
                    case 7, 8, 16, 19, 20 -> in.skipBytes(2);
                    case 15 -> in.skipBytes(3);
                    default -> {
                        return null;
                    }
                }
            }
            in.skipBytes(6); // access, this, super
            int ifaces = in.readUnsignedShort();
            in.skipBytes(ifaces * 2);
            skipMembers(in); // fields
            skipMembers(in); // methods
            int attrCount = in.readUnsignedShort();
            for (int i = 0; i < attrCount; i++) {
                int nameIdx = in.readUnsignedShort();
                int len = in.readInt();
                if (nameIdx > 0 && nameIdx < utf8.length && "SourceFile".equals(utf8[nameIdx]) && len == 2) {
                    int sfIdx = in.readUnsignedShort();
                    return (sfIdx > 0 && sfIdx < utf8.length) ? utf8[sfIdx] : null;
                }
                in.skipBytes(len);
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private static void skipMembers(DataInputStream in) throws IOException {
        int count = in.readUnsignedShort();
        for (int i = 0; i < count; i++) {
            in.skipBytes(6);
            int attrs = in.readUnsignedShort();
            for (int j = 0; j < attrs; j++) {
                in.skipBytes(2);
                int len = in.readInt();
                in.skipBytes(len);
            }
        }
    }

    private static final String DECOMPILER_CACHE_VERSION = "vf-1.11.1-mem-v1";
    private static final Path DISK_CACHE_DIR = Path.of(
            System.getProperty("user.home", "."), ".cache", "kb-lang", "decompile"
    );

    private static String decompileClassBytes(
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
                return "kb-kotlin-memory";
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
                if (content != null) captured.compareAndSet(null, content);
            }
            @Override public void createArchive(String path, String archiveName, Manifest manifest) {}
            @Override public void saveDirEntry(String path, String archiveName, String entryName) {}
            @Override public void copyEntry(String source, String path, String archiveName, String entryName) {}
            @Override public void saveClassEntry(String path, String archiveName, String qualifiedName, String entryName, String content) {
                if (content != null) captured.compareAndSet(null, content);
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

    private static String toTopLevelJavaPath(String entryPath) {
        String noExtension = entryPath.endsWith(".class")
                ? entryPath.substring(0, entryPath.length() - 6)
                : entryPath.endsWith(".java")
                ? entryPath.substring(0, entryPath.length() - 5)
                : entryPath;
        int dollar = noExtension.indexOf('$');
        if (dollar > 0 && dollar > noExtension.lastIndexOf('/')) {
            noExtension = noExtension.substring(0, dollar);
        }
        return noExtension + ".java";
    }

    private static String normalize(String rawUri) {
        String uri = toKotlinJarUri(rawUri);
        if (uri == null || !uri.startsWith(PREFIX)) {
            throw new IllegalArgumentException("Not a Kotlin JAR URI: " + rawUri);
        }
        return uri;
    }

    private static Range origin() {
        return new Range(new Position(0, 0), new Position(0, 0));
    }
}
