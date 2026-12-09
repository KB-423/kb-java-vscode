package dev.kblang.kotlin;

import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.jetbrains.java.decompiler.main.decompiler.ConsoleDecompiler;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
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

    private final Map<String, ResolveJarEntryResult> sourceCache = new ConcurrentHashMap<>();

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
        String withoutScheme = uri.substring(PREFIX.length());
        int bang = withoutScheme.indexOf("!/");
        if (bang <= 0) {
            throw new IllegalArgumentException("Invalid Kotlin JAR URI: " + uri);
        }
        Path jarPath = Path.of(withoutScheme.substring(0, bang));
        String entryPath = withoutScheme.substring(bang + 2);
        String javaPath = toTopLevelJavaPath(entryPath);

        Optional<String> source = Optional.empty();
        Optional<Path> siblingSources = siblingSourcesJar(jarPath);
        if (siblingSources.isPresent()) {
            source = readEntryFromJar(siblingSources.get(), javaPath);
        }
        if (source.isEmpty()) {
            source = readEntryFromJar(jarPath, javaPath);
        }
        if (source.isPresent()) {
            return new ResolveJarEntryResult(source.get(), false, "sources-jar");
        }

        String classPath = entryPath.endsWith(".java")
                ? entryPath.substring(0, entryPath.length() - 5) + ".class"
                : entryPath;
        byte[] bytes = readBytesFromJar(jarPath, classPath)
                .orElseThrow(() -> new IOException(
                        "Entry not found in " + jarPath + ": " + classPath
                ));
        try {
            return new ResolveJarEntryResult(
                    decompileClassBytes(classPath, bytes), true, "vineflower"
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
                    decompileClassBytes(classPath, Files.readAllBytes(classFile)),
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

    private static String decompileClassBytes(String internalClassPath, byte[] classBytes)
            throws IOException {
        Path root = Files.createTempDirectory("kb-kotlin-vineflower-");
        try {
            Path input = root.resolve("in");
            Path output = root.resolve("out");
            Path classFile = input.resolve(internalClassPath);
            Files.createDirectories(classFile.getParent());
            Files.createDirectories(output);
            Files.write(classFile, classBytes);

            Map<String, Object> options = Map.of(
                    IFernflowerPreferences.DECOMPILE_GENERIC_SIGNATURES, "1",
                    IFernflowerPreferences.REMOVE_SYNTHETIC, "1",
                    IFernflowerPreferences.INDENT_STRING, "    "
            );
            ConsoleDecompiler decompiler = new ConsoleDecompiler(
                    output.toFile(), options, IFernflowerLogger.NO_OP
            ) {
            };
            decompiler.addSource(classFile.toFile());
            decompiler.decompileContext();

            try (Stream<Path> files = Files.walk(output)) {
                Path javaFile = files
                        .filter(path -> path.toString().endsWith(".java"))
                        .findFirst()
                        .orElseThrow(() -> new IOException(
                                "Vineflower produced no output for " + internalClassPath
                        ));
                return "// Decompiled by Vineflower\n"
                        + Files.readString(javaFile, StandardCharsets.UTF_8);
            }
        } finally {
            try (Stream<Path> files = Files.walk(root)) {
                files.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                    }
                });
            }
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
