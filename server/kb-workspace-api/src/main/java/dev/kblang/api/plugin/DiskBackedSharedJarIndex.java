package dev.kblang.api.plugin;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Default {@link SharedJarIndex} implementation with per-JAR in-memory shards and atomic
 * disk-sharded persistence under {@code ~/.cache/kb-lang/jar-index/}.
 *
 * <p>Each shard is validated by {@code (normalizedPath, fileSize, mtimeMillis, schemaVersion)} so
 * rebuilt SNAPSHOT JARs or JDK upgrades invalidate automatically without manual intervention.</p>
 */
public final class DiskBackedSharedJarIndex implements SharedJarIndex {

    private static final String SCHEMA_VERSION = "v1";
    private static final String JAR_HEADER_MAGIC = "KB_JAR_INDEX";
    private static final String KT_HEADER_MAGIC = "KB_KT_META_INDEX";
    private static final String JDK_HEADER_MAGIC = "KB_JDK_INDEX";

    private static final Set<String> EXCLUDED_PREFIXES = Set.of(
            "sun/", "com/sun/", "jdk/internal/", "META-INF/", "module-info", "package-info"
    );

    private static final DiskBackedSharedJarIndex DEFAULT_INSTANCE =
            new DiskBackedSharedJarIndex(defaultCacheDir());

    private record CachedJarShard(long size, long mtimeMillis, Map<String, JarSymbolEntry> entries) {
    }

    private record CachedCallableShard(long size, long mtimeMillis, List<JarCallableEntry> entries) {
    }

    private static final int MAX_MEMORY_SHARDS = 512;

    private final Path cacheDir;
    private final ConcurrentHashMap<Path, CachedJarShard> jarShards = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Path, CachedCallableShard> callableShards = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Path, Object> jarLocks = new ConcurrentHashMap<>();
    private final Object jdkLock = new Object();
    private volatile Map<String, JarSymbolEntry> jdkSymbols;
    private volatile KotlinMetadataExtractor kotlinMetadataExtractor;

    private final AtomicLong memoryHits = new AtomicLong();
    private final AtomicLong diskHits = new AtomicLong();
    private final AtomicLong diskMisses = new AtomicLong();

    public DiskBackedSharedJarIndex() {
        this(defaultCacheDir());
    }

    public DiskBackedSharedJarIndex(Path cacheDir) {
        this.cacheDir = (cacheDir != null ? cacheDir : defaultCacheDir()).toAbsolutePath().normalize();
    }

    public static DiskBackedSharedJarIndex defaultInstance() {
        return DEFAULT_INSTANCE;
    }

    public static Path defaultCacheDir() {
        return Path.of(System.getProperty("user.home", "."), ".cache", "kb-lang", "jar-index")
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

    public long getDiskMissCount() {
        return diskMisses.get();
    }

    @Override
    public Map<String, JarSymbolEntry> getJarSymbols(Path rawJarPath) {
        if (rawJarPath == null) {
            return Map.of();
        }
        Path jarPath = rawJarPath.toAbsolutePath().normalize();
        if (!jarPath.toString().endsWith(".jar") || !Files.isRegularFile(jarPath)) {
            return Map.of();
        }

        long size;
        long mtime;
        try {
            size = Files.size(jarPath);
            mtime = Files.getLastModifiedTime(jarPath).toMillis();
        } catch (IOException e) {
            return Map.of();
        }

        CachedJarShard existing = jarShards.get(jarPath);
        if (existing != null && existing.size() == size && existing.mtimeMillis() == mtime) {
            memoryHits.incrementAndGet();
            return existing.entries();
        }

        Object lock = jarLocks.computeIfAbsent(jarPath, k -> new Object());
        synchronized (lock) {
            existing = jarShards.get(jarPath);
            if (existing != null && existing.size() == size && existing.mtimeMillis() == mtime) {
                memoryHits.incrementAndGet();
                return existing.entries();
            }

            Path shardFile = jarShardPath(jarPath);
            Map<String, JarSymbolEntry> loaded = readJarShardFromDisk(shardFile, jarPath.toString(), size, mtime);
            if (loaded != null) {
                diskHits.incrementAndGet();
                Map<String, JarSymbolEntry> unmodifiable = Collections.unmodifiableMap(loaded);
                evictIfFull(jarShards);
                jarShards.put(jarPath, new CachedJarShard(size, mtime, unmodifiable));
                return unmodifiable;
            }

            diskMisses.incrementAndGet();
            Map<String, JarSymbolEntry> scanned = scanJar(jarPath);
            Map<String, JarSymbolEntry> unmodifiable = Collections.unmodifiableMap(scanned);
            evictIfFull(jarShards);
            jarShards.put(jarPath, new CachedJarShard(size, mtime, unmodifiable));
            writeJarShardToDisk(shardFile, jarPath.toString(), size, mtime, unmodifiable);
            return unmodifiable;
        }
    }

    @Override
    public Map<String, JarSymbolEntry> getJdkSymbols() {
        Map<String, JarSymbolEntry> cached = this.jdkSymbols;
        if (cached != null) {
            memoryHits.incrementAndGet();
            return cached;
        }
        synchronized (jdkLock) {
            cached = this.jdkSymbols;
            if (cached != null) {
                memoryHits.incrementAndGet();
                return cached;
            }

            String javaHome = System.getProperty("java.home", "");
            String javaVersion = System.getProperty("java.version", "");
            String modulesFingerprint = computeJdkModulesFingerprint(javaHome);
            Path shardFile = jdkShardPath(javaHome, javaVersion, modulesFingerprint);

            Map<String, JarSymbolEntry> loaded = readJdkShardFromDisk(
                    shardFile, javaHome, javaVersion, modulesFingerprint
            );
            if (loaded != null) {
                diskHits.incrementAndGet();
                Map<String, JarSymbolEntry> unmodifiable = Collections.unmodifiableMap(loaded);
                this.jdkSymbols = unmodifiable;
                return unmodifiable;
            }

            diskMisses.incrementAndGet();
            Map<String, JarSymbolEntry> scanned = scanJdkModules();
            Map<String, JarSymbolEntry> unmodifiable = Collections.unmodifiableMap(scanned);
            this.jdkSymbols = unmodifiable;
            if (!unmodifiable.isEmpty()) {
                writeJdkShardToDisk(shardFile, javaHome, javaVersion, modulesFingerprint, unmodifiable);
            }
            return unmodifiable;
        }
    }

    @Override
    public void registerKotlinMetadataExtractor(KotlinMetadataExtractor extractor) {
        if (extractor != null) {
            this.kotlinMetadataExtractor = extractor;
        }
    }

    @Override
    public List<JarCallableEntry> getJarKotlinCallables(Path rawJarPath) {
        KotlinMetadataExtractor extractor = this.kotlinMetadataExtractor;
        if (extractor == null || rawJarPath == null) {
            return List.of();
        }
        Path jarPath = rawJarPath.toAbsolutePath().normalize();
        if (!jarPath.toString().endsWith(".jar") || !Files.isRegularFile(jarPath)) {
            return List.of();
        }
        long size;
        long mtime;
        try {
            size = Files.size(jarPath);
            mtime = Files.getLastModifiedTime(jarPath).toMillis();
        } catch (IOException e) {
            return List.of();
        }

        CachedCallableShard existing = callableShards.get(jarPath);
        if (existing != null && existing.size() == size && existing.mtimeMillis() == mtime) {
            memoryHits.incrementAndGet();
            return existing.entries();
        }

        Object lock = jarLocks.computeIfAbsent(jarPath, k -> new Object());
        synchronized (lock) {
            existing = callableShards.get(jarPath);
            if (existing != null && existing.size() == size && existing.mtimeMillis() == mtime) {
                memoryHits.incrementAndGet();
                return existing.entries();
            }

            Path shardFile = kotlinCallableShardPath(jarPath);
            List<JarCallableEntry> loaded = readCallableShardFromDisk(shardFile, jarPath.toString(), size, mtime);
            if (loaded != null) {
                diskHits.incrementAndGet();
                List<JarCallableEntry> unmodifiable = List.copyOf(loaded);
                evictIfFull(callableShards);
                callableShards.put(jarPath, new CachedCallableShard(size, mtime, unmodifiable));
                return unmodifiable;
            }

            diskMisses.incrementAndGet();
            List<JarCallableEntry> scanned = scanJarKotlinCallables(jarPath, extractor);
            List<JarCallableEntry> unmodifiable = List.copyOf(scanned);
            evictIfFull(callableShards);
            callableShards.put(jarPath, new CachedCallableShard(size, mtime, unmodifiable));
            writeCallableShardToDisk(shardFile, jarPath.toString(), size, mtime, unmodifiable);
            return unmodifiable;
        }
    }

    private static <K, V> void evictIfFull(ConcurrentHashMap<K, V> map) {
        if (map.size() < MAX_MEMORY_SHARDS) {
            return;
        }
        int toRemove = Math.max(1, map.size() - MAX_MEMORY_SHARDS + 64);
        var it = map.keySet().iterator();
        while (toRemove > 0 && it.hasNext()) {
            it.next();
            it.remove();
            toRemove--;
        }
    }

    @Override
    public void trimMemory() {
        jarShards.clear();
        callableShards.clear();
        synchronized (jdkLock) {
            jdkSymbols = null;
        }
    }

    private Path jarShardPath(Path normalizedJarPath) {
        return cacheDir.resolve("jar-" + sha256Hex(normalizedJarPath.toString()) + ".idx");
    }

    private Path kotlinCallableShardPath(Path normalizedJarPath) {
        return cacheDir.resolve("kt-" + sha256Hex(normalizedJarPath.toString()) + ".idx");
    }

    private static List<JarCallableEntry> scanJarKotlinCallables(
            Path jarPath,
            KotlinMetadataExtractor extractor
    ) {
        Set<String> dedup = new LinkedHashSet<>();
        List<JarCallableEntry> out = new ArrayList<>();
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!entry.isDirectory() && name.endsWith(".class") && !name.contains("$") && !isExcludedInternalPath(name)) {
                    try (InputStream is = jar.getInputStream(entry)) {
                        byte[] bytes = is.readAllBytes();
                        List<JarCallableEntry> extracted = extractor.extract(name, bytes);
                        if (extracted != null) {
                            for (JarCallableEntry ce : extracted) {
                                if (ce == null) continue;
                                String key = ce.fqn() + "|" + ce.receiverTypeFqn() + "|" + ce.isProperty();
                                if (dedup.add(key)) {
                                    out.add(ce);
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    private static List<JarCallableEntry> readCallableShardFromDisk(
            Path shardFile,
            String expectedJarPath,
            long expectedSize,
            long expectedMtime
    ) {
        if (!Files.isRegularFile(shardFile)) {
            return null;
        }
        try (BufferedReader reader = Files.newBufferedReader(shardFile, StandardCharsets.UTF_8)) {
            String header = reader.readLine();
            if (header == null) return null;
            String[] hp = header.split("\t", -1);
            if (hp.length != 5
                    || !KT_HEADER_MAGIC.equals(hp[0])
                    || !SCHEMA_VERSION.equals(hp[1])
                    || !expectedJarPath.equals(hp[2])
                    || Long.parseLong(hp[3]) != expectedSize
                    || Long.parseLong(hp[4]) != expectedMtime) {
                return null;
            }
            List<JarCallableEntry> out = new ArrayList<>();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] parts = line.split("\t", -1);
                if (parts.length != 5) return null;
                out.add(new JarCallableEntry(parts[0], parts[1], parts[2], parts[3], "1".equals(parts[4])));
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private void writeCallableShardToDisk(
            Path shardFile,
            String jarPath,
            long size,
            long mtime,
            List<JarCallableEntry> entries
    ) {
        Path tmp = null;
        try {
            Files.createDirectories(cacheDir);
            tmp = Files.createTempFile(cacheDir, "kt-shard-", ".tmp");
            try (BufferedWriter writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                writer.write(KT_HEADER_MAGIC);
                writer.write('\t');
                writer.write(SCHEMA_VERSION);
                writer.write('\t');
                writer.write(jarPath);
                writer.write('\t');
                writer.write(Long.toString(size));
                writer.write('\t');
                writer.write(Long.toString(mtime));
                writer.newLine();
                for (JarCallableEntry e : entries) {
                    writer.write(e.name());
                    writer.write('\t');
                    writer.write(e.packageName());
                    writer.write('\t');
                    writer.write(e.fqn());
                    writer.write('\t');
                    writer.write(e.receiverTypeFqn() != null ? e.receiverTypeFqn() : "");
                    writer.write('\t');
                    writer.write(e.isProperty() ? '1' : '0');
                    writer.newLine();
                }
            }
            moveAtomically(tmp, shardFile);
        } catch (IOException ignored) {
            deleteQuietly(tmp);
        }
    }

    private Path jdkShardPath(String javaHome, String javaVersion, String modulesFingerprint) {
        String key = javaHome + "|" + javaVersion + "|" + modulesFingerprint + "|" + SCHEMA_VERSION;
        return cacheDir.resolve("jdk-" + sha256Hex(key) + ".idx");
    }

    private static String computeJdkModulesFingerprint(String javaHome) {
        if (javaHome == null || javaHome.isBlank()) {
            return "unknown";
        }
        Path modulesFile = Path.of(javaHome, "lib", "modules");
        if (Files.isRegularFile(modulesFile)) {
            try {
                return Files.size(modulesFile) + ":" + Files.getLastModifiedTime(modulesFile).toMillis();
            } catch (IOException ignored) {
            }
        }
        return "no-modules-file";
    }

    private static Map<String, JarSymbolEntry> readJarShardFromDisk(
            Path shardFile,
            String expectedJarPath,
            long expectedSize,
            long expectedMtime
    ) {
        if (!Files.isRegularFile(shardFile)) {
            return null;
        }
        try (BufferedReader reader = Files.newBufferedReader(shardFile, StandardCharsets.UTF_8)) {
            String header = reader.readLine();
            if (header == null) {
                return null;
            }
            String[] hp = header.split("\t", -1);
            if (hp.length != 5
                    || !JAR_HEADER_MAGIC.equals(hp[0])
                    || !SCHEMA_VERSION.equals(hp[1])
                    || !expectedJarPath.equals(hp[2])
                    || Long.parseLong(hp[3]) != expectedSize
                    || Long.parseLong(hp[4]) != expectedMtime) {
                return null;
            }
            Map<String, JarSymbolEntry> out = new LinkedHashMap<>();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] parts = line.split("\t", -1);
                if (parts.length != 5) {
                    return null; // corrupted shard -> rescan
                }
                String fqn = parts[0];
                out.putIfAbsent(fqn, new JarSymbolEntry(
                        parts[1], parts[2], fqn, parts[3], "", "1".equals(parts[4])
                ));
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private void writeJarShardToDisk(
            Path shardFile,
            String jarPath,
            long size,
            long mtime,
            Map<String, JarSymbolEntry> entries
    ) {
        Path tmp = null;
        try {
            Files.createDirectories(cacheDir);
            tmp = Files.createTempFile(cacheDir, "jar-shard-", ".tmp");
            try (BufferedWriter writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                writer.write(JAR_HEADER_MAGIC);
                writer.write('\t');
                writer.write(SCHEMA_VERSION);
                writer.write('\t');
                writer.write(jarPath);
                writer.write('\t');
                writer.write(Long.toString(size));
                writer.write('\t');
                writer.write(Long.toString(mtime));
                writer.newLine();
                for (JarSymbolEntry e : entries.values()) {
                    writer.write(e.fqn());
                    writer.write('\t');
                    writer.write(e.simpleName());
                    writer.write('\t');
                    writer.write(e.packageName());
                    writer.write('\t');
                    writer.write(e.internalPath());
                    writer.write('\t');
                    writer.write(e.isAnnotation() ? '1' : '0');
                    writer.newLine();
                }
            }
            moveAtomically(tmp, shardFile);
        } catch (IOException ignored) {
            deleteQuietly(tmp);
        }
    }

    private static Map<String, JarSymbolEntry> readJdkShardFromDisk(
            Path shardFile,
            String expectedHome,
            String expectedVersion,
            String expectedFingerprint
    ) {
        if (!Files.isRegularFile(shardFile)) {
            return null;
        }
        try (BufferedReader reader = Files.newBufferedReader(shardFile, StandardCharsets.UTF_8)) {
            String header = reader.readLine();
            if (header == null) {
                return null;
            }
            String[] hp = header.split("\t", -1);
            if (hp.length != 5
                    || !JDK_HEADER_MAGIC.equals(hp[0])
                    || !SCHEMA_VERSION.equals(hp[1])
                    || !expectedHome.equals(hp[2])
                    || !expectedVersion.equals(hp[3])
                    || !expectedFingerprint.equals(hp[4])) {
                return null;
            }
            Map<String, JarSymbolEntry> out = new LinkedHashMap<>();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] parts = line.split("\t", -1);
                if (parts.length != 6) {
                    return null;
                }
                String fqn = parts[0];
                out.putIfAbsent(fqn, new JarSymbolEntry(
                        parts[1], parts[2], fqn, parts[3], parts[4], "1".equals(parts[5])
                ));
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private void writeJdkShardToDisk(
            Path shardFile,
            String javaHome,
            String javaVersion,
            String modulesFingerprint,
            Map<String, JarSymbolEntry> entries
    ) {
        Path tmp = null;
        try {
            Files.createDirectories(cacheDir);
            tmp = Files.createTempFile(cacheDir, "jdk-shard-", ".tmp");
            try (BufferedWriter writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                writer.write(JDK_HEADER_MAGIC);
                writer.write('\t');
                writer.write(SCHEMA_VERSION);
                writer.write('\t');
                writer.write(javaHome);
                writer.write('\t');
                writer.write(javaVersion);
                writer.write('\t');
                writer.write(modulesFingerprint);
                writer.newLine();
                for (JarSymbolEntry e : entries.values()) {
                    writer.write(e.fqn());
                    writer.write('\t');
                    writer.write(e.simpleName());
                    writer.write('\t');
                    writer.write(e.packageName());
                    writer.write('\t');
                    writer.write(e.internalPath());
                    writer.write('\t');
                    writer.write(e.jdkModule());
                    writer.write('\t');
                    writer.write(e.isAnnotation() ? '1' : '0');
                    writer.newLine();
                }
            }
            moveAtomically(tmp, shardFile);
        } catch (IOException ignored) {
            deleteQuietly(tmp);
        }
    }

    private static void moveAtomically(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteQuietly(Path p) {
        if (p != null) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {
            }
        }
    }

    private static Map<String, JarSymbolEntry> scanJar(Path jarPath) {
        Map<String, JarSymbolEntry> out = new LinkedHashMap<>();
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!entry.isDirectory() && name.endsWith(".class") && !name.contains("$")) {
                    if (isExcludedInternalPath(name)) {
                        continue;
                    }
                    boolean isAnno = false;
                    try (InputStream is = jar.getInputStream(entry)) {
                        isAnno = isAnnotationClassBytes(is);
                    } catch (IOException ignored) {
                    }
                    addEntry(name, "", isAnno, out);
                }
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    private static Map<String, JarSymbolEntry> scanJdkModules() {
        Map<String, JarSymbolEntry> out = new LinkedHashMap<>();
        try {
            FileSystem jrtFs = FileSystems.getFileSystem(URI.create("jrt:/"));
            Path modulesDir = jrtFs.getPath("modules");
            try (Stream<Path> modStream = Files.list(modulesDir)) {
                modStream.filter(Files::isDirectory).forEach(modDir -> {
                    String modName = modDir.getFileName().toString();
                    if (!modName.startsWith("java.") && !modName.startsWith("jdk.")) {
                        return;
                    }
                    try (Stream<Path> files = Files.walk(modDir)) {
                        files.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                            String rel = modDir.relativize(p).toString().replace('\\', '/');
                            if (!rel.contains("$") && !isExcludedInternalPath(rel)) {
                                boolean isAnno = false;
                                try (InputStream is = Files.newInputStream(p)) {
                                    isAnno = isAnnotationClassBytes(is);
                                } catch (IOException ignored) {
                                }
                                addEntry(rel, modName, isAnno, out);
                            }
                        });
                    } catch (IOException ignored) {
                    }
                });
            }
        } catch (Exception e) {
            System.err.println("[kb-lang] Failed to index JDK modules: " + e.getMessage());
        }
        return out;
    }

    private static boolean isExcludedInternalPath(String internalPath) {
        for (String excluded : EXCLUDED_PREFIXES) {
            if (internalPath.startsWith(excluded)) {
                return true;
            }
        }
        return false;
    }

    private static void addEntry(
            String internalPath,
            String jdkModule,
            boolean isAnnotation,
            Map<String, JarSymbolEntry> out
    ) {
        String withoutExt = internalPath.substring(0, internalPath.length() - 6);
        int lastSlash = withoutExt.lastIndexOf('/');
        if (lastSlash <= 0) {
            return;
        }
        String pkg = withoutExt.substring(0, lastSlash).replace('/', '.');
        String simple = withoutExt.substring(lastSlash + 1);
        String fqn = pkg + "." + simple;
        out.putIfAbsent(fqn, new JarSymbolEntry(simple, pkg, fqn, internalPath, jdkModule, isAnnotation));
    }

    /**
     * Reads JVM classfile header up to {@code access_flags} to detect {@code ACC_ANNOTATION (0x2000)}.
     */
    private static boolean isAnnotationClassBytes(InputStream raw) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(raw, 512));
        if (in.readInt() != 0xCAFEBABE) {
            return false;
        }
        in.readUnsignedShort(); // minor
        in.readUnsignedShort(); // major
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

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
