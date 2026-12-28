package dev.kblang.kotlin;

import dev.kblang.api.plugin.SharedDecompiler;
import dev.kblang.api.plugin.VineflowerSharedDecompiler;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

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
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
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

    private final Object resolveLock = new Object();
    private volatile SharedDecompiler sharedDecompiler = VineflowerSharedDecompiler.defaultInstance();
    private volatile Path configuredJavaHome;
    private final Map<Path, Map<String, String>> sourcesJarIndexCache = new ConcurrentHashMap<>();

    void setSharedDecompiler(SharedDecompiler sharedDecompiler) {
        if (sharedDecompiler != null) {
            this.sharedDecompiler = sharedDecompiler;
        }
    }

    void setConfiguredJavaHome(Path javaHome) {
        this.configuredJavaHome = javaHome;
        clearCache();
    }

    SharedDecompiler getSharedDecompiler() {
        return sharedDecompiler;
    }

    static String toKotlinJarUri(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            return rawUri;
        }
        String normalized = rawUri.replace('\\', '/');
        int modulesIdx = normalized.indexOf("!/modules/");
        if (modulesIdx >= 0) {
            return JRT_PREFIX + normalized.substring(modulesIdx + "!/modules/".length());
        }
        if (normalized.startsWith(PREFIX)) {
            return normalized;
        }
        if (normalized.startsWith("kb-kt-jar:/")) {
            String rest = normalized.substring("kb-kt-jar:".length());
            return rest.startsWith("/jrt/")
                    ? PREFIX + rest.substring(1)
                    : PREFIX + rest;
        }
        if (normalized.startsWith("kb-jar://")) {
            return PREFIX + normalized.substring("kb-jar://".length());
        }
        return rawUri;
    }

    ResolveJarEntryResult resolve(String rawUri) throws IOException {
        String uri = normalize(rawUri);
        Optional<ResolveJarEntryResult> cached = sharedDecompiler.getCachedEntry(uri);
        if (cached.isPresent()) {
            return cached.get();
        }

        ResolveJarEntryResult resolved;
        synchronized (resolveLock) {
            cached = sharedDecompiler.getCachedEntry(uri);
            if (cached.isPresent()) {
                return cached.get();
            }
            resolved = uri.startsWith(JRT_PREFIX)
                    ? resolveJrt(uri)
                    : resolveJarFile(uri);
            sharedDecompiler.putCachedEntry(uri, resolved);
        }
        return resolved;
    }

    public void clearCache() {
        sourcesJarIndexCache.clear();
    }

    Range locateSymbol(String rawUri, String symbolName, boolean constructor) {
        if (symbolName == null || symbolName.isBlank()) {
            return origin();
        }
        try {
            String content = resolve(rawUri).getContent();
            if ("<init>".equals(symbolName)) {
                return origin();
            }
            String[] lines = content.split("\n", -1);
            Range found = null;
            if (constructor) {
                Pattern ctorDecl = Pattern.compile("\\b(?:class|constructor)\\s+(?:" + Pattern.quote(symbolName) + "\\b|\\()");
                found = findRange(lines, ctorDecl);
            }
            if (found == null) {
                Pattern declPattern = Pattern.compile(
                        "\\b(?:fun|val|var|class|interface|object)\\s+(" + Pattern.quote(symbolName) + ")\\b"
                );
                found = findRange(lines, declPattern);
            }
            if (found == null) {
                Pattern methodPattern = Pattern.compile(
                        "\\b" + Pattern.quote(symbolName) + "(?=\\s*\\()"
                );
                found = findRange(lines, methodPattern);
            }
            if (found == null) {
                Pattern symbolPattern = Pattern.compile(
                        "\\b" + Pattern.quote(symbolName) + "\\b"
                );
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

    private Path resolveEffectiveJavaHome() {
        Path custom = this.configuredJavaHome;
        if (custom != null && Files.isDirectory(custom)) {
            return custom;
        }
        String javaHome = System.getProperty("java.home");
        return (javaHome != null && !javaHome.isBlank()) ? Path.of(javaHome) : null;
    }

    private Optional<Path> findJdkSrcZip() {
        Path home = resolveEffectiveJavaHome();
        if (home == null) {
            return Optional.empty();
        }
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

    private String readJavapOutline(Path jarPath, String entryPath) {
        String binaryName = entryPath.endsWith(".class")
                ? entryPath.substring(0, entryPath.length() - 6).replace('/', '.')
                : entryPath;
        return runJavap(
                "-p",
                "-classpath", jarPath.toAbsolutePath().normalize().toString(),
                binaryName
        );
    }

    private String readJavapModuleOutline(String moduleName, String entryPath) {
        String binaryName = entryPath.endsWith(".class")
                ? entryPath.substring(0, entryPath.length() - 6).replace('/', '.')
                : entryPath;
        return runJavap("-p", "--module", moduleName, binaryName);
    }

    private String runJavap(String... arguments) {
        try {
            String name = System.getProperty("os.name", "")
                    .toLowerCase()
                    .contains("win") ? "javap.exe" : "javap";
            Path home = resolveEffectiveJavaHome();
            Path javap = home != null ? home.resolve("bin").resolve(name) : null;
            if (javap == null || !Files.isRegularFile(javap)) {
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
        return VineflowerSharedDecompiler.readInnerClassBytesFromJar(jarPath, classPath);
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

    private String decompileClassBytes(
            String internalClassPath,
            byte[] classBytes,
            Map<String, byte[]> innerClasses
    ) throws IOException {
        return sharedDecompiler.decompile(internalClassPath, classBytes, innerClasses);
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
