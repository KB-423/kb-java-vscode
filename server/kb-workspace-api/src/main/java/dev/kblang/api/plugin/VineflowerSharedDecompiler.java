package dev.kblang.api.plugin;

import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.jetbrains.java.decompiler.main.Fernflower;
import org.jetbrains.java.decompiler.main.extern.IContextSource;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;
import org.jetbrains.java.decompiler.main.extern.IResultSaver;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Default {@link SharedDecompiler} backed by Vineflower's in-memory {@link Fernflower} API,
 * bounded in-memory LRU caches, and atomic disk persistence under {@code ~/.cache/kb-lang/decompile/}.
 */
public final class VineflowerSharedDecompiler implements SharedDecompiler {

    public static final String DECOMPILER_CACHE_VERSION = "vf-1.11.1-mem-v1";
    public static final int DEFAULT_DECOMPILED_LRU_CAPACITY = 256;
    public static final int DEFAULT_RESOLVED_LRU_CAPACITY = 512;

    private static final VineflowerSharedDecompiler DEFAULT_INSTANCE =
            new VineflowerSharedDecompiler(
                    defaultCacheDir(),
                    DEFAULT_DECOMPILED_LRU_CAPACITY,
                    DEFAULT_RESOLVED_LRU_CAPACITY
            );

    private final Path cacheDir;
    private final Object decompiledLruLock = new Object();
    private final Map<String, String> decompiledLru;
    private final Object resolvedLruLock = new Object();
    private final Map<String, ResolveJarEntryResult> resolvedLru;

    private final AtomicLong memoryHits = new AtomicLong();
    private final AtomicLong diskHits = new AtomicLong();
    private final AtomicLong decompileCount = new AtomicLong();

    public VineflowerSharedDecompiler() {
        this(defaultCacheDir(), DEFAULT_DECOMPILED_LRU_CAPACITY, DEFAULT_RESOLVED_LRU_CAPACITY);
    }

    public VineflowerSharedDecompiler(Path cacheDir) {
        this(cacheDir, DEFAULT_DECOMPILED_LRU_CAPACITY, DEFAULT_RESOLVED_LRU_CAPACITY);
    }

    public VineflowerSharedDecompiler(Path cacheDir, int decompiledLruCapacity, int resolvedLruCapacity) {
        this.cacheDir = (cacheDir != null ? cacheDir : defaultCacheDir()).toAbsolutePath().normalize();
        int maxDecompiled = Math.max(1, decompiledLruCapacity);
        int maxResolved = Math.max(1, resolvedLruCapacity);
        this.decompiledLru = new LinkedHashMap<>(Math.min(64, maxDecompiled), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                return size() > maxDecompiled;
            }
        };
        this.resolvedLru = new LinkedHashMap<>(Math.min(64, maxResolved), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, ResolveJarEntryResult> eldest) {
                return size() > maxResolved;
            }
        };
    }

    public static VineflowerSharedDecompiler defaultInstance() {
        return DEFAULT_INSTANCE;
    }

    public static Path defaultCacheDir() {
        return Path.of(System.getProperty("user.home", "."), ".cache", "kb-lang", "decompile")
                .toAbsolutePath()
                .normalize();
    }

    @Override
    public Path cacheDir() {
        return cacheDir;
    }

    public long getMemoryHitCount() {
        return memoryHits.get();
    }

    public long getDiskHitCount() {
        return diskHits.get();
    }

    public long getDecompileCount() {
        return decompileCount.get();
    }

    @Override
    public Optional<ResolveJarEntryResult> getCachedEntry(String cacheKey) {
        if (cacheKey == null || cacheKey.isEmpty()) {
            return Optional.empty();
        }
        synchronized (resolvedLruLock) {
            return Optional.ofNullable(resolvedLru.get(cacheKey));
        }
    }

    @Override
    public void putCachedEntry(String cacheKey, ResolveJarEntryResult result) {
        if (cacheKey == null || cacheKey.isEmpty() || result == null) {
            return;
        }
        synchronized (resolvedLruLock) {
            resolvedLru.put(cacheKey, result);
        }
    }

    @Override
    public void clearEntryCache() {
        synchronized (resolvedLruLock) {
            resolvedLru.clear();
        }
    }

    @Override
    public void trimMemory() {
        synchronized (resolvedLruLock) {
            resolvedLru.clear();
        }
        synchronized (decompiledLruLock) {
            decompiledLru.clear();
        }
    }

    @Override
    public String decompile(
            String internalClassPath,
            byte[] classBytes,
            Map<String, byte[]> innerClasses
    ) throws IOException {
        if (internalClassPath == null || classBytes == null) {
            throw new IOException("Missing class path or class bytes for decompilation");
        }
        String cacheKey = computeDecompileCacheKey(internalClassPath, classBytes, innerClasses);

        if (cacheKey != null) {
            synchronized (decompiledLruLock) {
                String memHit = decompiledLru.get(cacheKey);
                if (memHit != null) {
                    memoryHits.incrementAndGet();
                    return memHit;
                }
            }
            Optional<String> diskHit = readDiskCache(cacheKey);
            if (diskHit.isPresent()) {
                diskHits.incrementAndGet();
                String content = diskHit.get();
                synchronized (decompiledLruLock) {
                    decompiledLru.put(cacheKey, content);
                }
                return content;
            }
        }

        decompileCount.incrementAndGet();
        String result = runVineflower(internalClassPath, classBytes, innerClasses);

        if (cacheKey != null) {
            synchronized (decompiledLruLock) {
                decompiledLru.put(cacheKey, result);
            }
            writeDiskCache(cacheKey, result);
        }
        return result;
    }

    /**
     * Reads sibling inner-class {@code Outer$*.class} entries from {@code jarPath} so Vineflower
     * can reconstruct nested classes, anonymous classes, lambdas, and Kotlin companion objects.
     */
    public static Map<String, byte[]> readInnerClassBytesFromJar(Path jarPath, String classPath) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        if (jarPath == null || classPath == null || !Files.isRegularFile(jarPath) || !classPath.endsWith(".class")) {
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

    private static String runVineflower(
            String internalClassPath,
            byte[] classBytes,
            Map<String, byte[]> innerClasses
    ) throws IOException {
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
                return "kb-shared-memory";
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
            @Override
            public void saveClassFile(String path, String qualifiedName, String entryName, String content, int[] mapping) {
                if (content != null) {
                    captured.compareAndSet(null, content);
                }
            }
            @Override public void createArchive(String path, String archiveName, Manifest manifest) {}
            @Override public void saveDirEntry(String path, String archiveName, String entryName) {}
            @Override public void copyEntry(String source, String path, String archiveName, String entryName) {}
            @Override
            public void saveClassEntry(String path, String archiveName, String qualifiedName, String entryName, String content) {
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
        return "// Decompiled by Vineflower\n" + raw;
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
            md.update(normalizeClassPath(internalClassPath).getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(classBytes);
            if (innerClasses != null && !innerClasses.isEmpty()) {
                List<Map.Entry<String, byte[]>> sortedEntries = new ArrayList<>(innerClasses.entrySet());
                sortedEntries.sort(java.util.Comparator.comparing(e -> normalizeClassPath(e.getKey())));
                for (Map.Entry<String, byte[]> e : sortedEntries) {
                    md.update((byte) 0);
                    md.update(normalizeClassPath(e.getKey()).getBytes(StandardCharsets.UTF_8));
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

    private Optional<String> readDiskCache(String cacheKey) {
        if (cacheKey == null || cacheKey.length() < 2) {
            return Optional.empty();
        }
        try {
            Path file = cacheDir.resolve(cacheKey.substring(0, 2)).resolve(cacheKey + ".java");
            if (Files.isRegularFile(file)) {
                return Optional.of(Files.readString(file, StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
        return Optional.empty();
    }

    private void writeDiskCache(String cacheKey, String content) {
        if (cacheKey == null || cacheKey.length() < 2 || content == null) {
            return;
        }
        Path tmp = null;
        try {
            Path dir = cacheDir.resolve(cacheKey.substring(0, 2));
            Files.createDirectories(dir);
            tmp = Files.createTempFile(dir, "vf-", ".tmp");
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            Path target = dir.resolve(cacheKey + ".java");
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ignored) {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored2) {
                }
            }
        }
    }
}
