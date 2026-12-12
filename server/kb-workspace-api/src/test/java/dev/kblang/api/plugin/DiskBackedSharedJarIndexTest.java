package dev.kblang.api.plugin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class DiskBackedSharedJarIndexTest {

    @Test
    void defaultCacheDirPointsToUserCacheJarIndex() {
        Path expected = Path.of(System.getProperty("user.home", "."), ".cache", "kb-lang", "jar-index")
                .toAbsolutePath()
                .normalize();
        assertEquals(expected, DiskBackedSharedJarIndex.defaultCacheDir());
    }

    @Test
    void persistsJarShardToDiskReusesOnColdStartAndInvalidatesOnJarChange(@TempDir Path tempDir) throws Exception {
        Path cacheDir = tempDir.resolve("jar-index");
        Path jarV1 = buildJar(tempDir.resolve("v1"), "demo-lib.jar", Map.of(
                "com/demo/Alpha.java", "package com.demo; public class Alpha {}",
                "com/demo/MyTag.java", "package com.demo; public @interface MyTag {}"
        ));

        // 1. Cold scan -> disk miss + persists shard file
        DiskBackedSharedJarIndex first = new DiskBackedSharedJarIndex(cacheDir);
        Map<String, SharedJarIndex.JarSymbolEntry> entries1 = first.getJarSymbols(jarV1);
        assertEquals(1, first.getDiskMissCount());
        assertEquals(0, first.getDiskHitCount());
        assertTrue(entries1.containsKey("com.demo.Alpha"));
        assertFalse(entries1.get("com.demo.Alpha").isAnnotation());
        assertTrue(entries1.containsKey("com.demo.MyTag"));
        assertTrue(entries1.get("com.demo.MyTag").isAnnotation());

        // 2. Repeated lookup on same instance -> memory hit
        Map<String, SharedJarIndex.JarSymbolEntry> entriesMem = first.getJarSymbols(jarV1);
        assertEquals(1, first.getMemoryHitCount());
        assertEquals(entries1.keySet(), entriesMem.keySet());

        // 3. New instance (simulated cold restart) -> disk hit, zero misses
        DiskBackedSharedJarIndex coldRestart = new DiskBackedSharedJarIndex(cacheDir);
        Map<String, SharedJarIndex.JarSymbolEntry> entriesDisk = coldRestart.getJarSymbols(jarV1);
        assertEquals(1, coldRestart.getDiskHitCount());
        assertEquals(0, coldRestart.getDiskMissCount());
        assertEquals(entries1, entriesDisk);

        // 4. Rebuild JAR in place with an additional class + newer mtime -> invalidates automatically
        Path rebuilt = buildJar(tempDir.resolve("v2"), "demo-lib-rebuilt.jar", Map.of(
                "com/demo/Alpha.java", "package com.demo; public class Alpha {}",
                "com/demo/MyTag.java", "package com.demo; public @interface MyTag {}",
                "com/demo/Beta.java", "package com.demo; public class Beta {}"
        ));
        Files.copy(rebuilt, jarV1, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.setLastModifiedTime(jarV1, FileTime.fromMillis(System.currentTimeMillis() + 5000));

        Map<String, SharedJarIndex.JarSymbolEntry> entriesAfterRebuild = coldRestart.getJarSymbols(jarV1);
        assertEquals(1, coldRestart.getDiskMissCount());
        assertTrue(entriesAfterRebuild.containsKey("com.demo.Beta"),
                "Rebuilt JAR must invalidate shard and expose newly added Beta class");
    }

    @Test
    void persistsJdkShardToDiskAndReusesOnColdStart(@TempDir Path tempDir) {
        Path cacheDir = tempDir.resolve("jdk-index");

        DiskBackedSharedJarIndex first = new DiskBackedSharedJarIndex(cacheDir);
        Map<String, SharedJarIndex.JarSymbolEntry> jdk1 = first.getJdkSymbols();
        assertEquals(1, first.getDiskMissCount());
        assertTrue(jdk1.containsKey("java.lang.String"));
        assertEquals("java.base", jdk1.get("java.lang.String").jdkModule());
        assertTrue(jdk1.containsKey("java.lang.Override"));
        assertTrue(jdk1.get("java.lang.Override").isAnnotation());

        DiskBackedSharedJarIndex second = new DiskBackedSharedJarIndex(cacheDir);
        Map<String, SharedJarIndex.JarSymbolEntry> jdk2 = second.getJdkSymbols();
        assertEquals(1, second.getDiskHitCount());
        assertEquals(0, second.getDiskMissCount());
        assertEquals(jdk1.size(), jdk2.size());
        assertTrue(jdk2.get("java.lang.Override").isAnnotation());
    }

    @Test
    void persistsKotlinMetadataCallablesToDiskAndReusesOnColdStart(@TempDir Path tempDir) throws Exception {
        Path cacheDir = tempDir.resolve("kt-meta-index");
        Path jar = buildJar(tempDir.resolve("lib"), "kt-ext.jar", Map.of(
                "com/demo/StringExtKt.java", "package com.demo; public final class StringExtKt {}"
        ));

        SharedJarIndex.KotlinMetadataExtractor extractor = (internalPath, bytes) -> {
            if ("com/demo/StringExtKt.class".equals(internalPath)) {
                return List.of(
                        new SharedJarIndex.JarCallableEntry("shout", "com.demo", "com.demo.shout", "kotlin.String", false),
                        new SharedJarIndex.JarCallableEntry("compute", "com.demo", "com.demo.compute", "", false)
                );
            }
            return List.of();
        };

        DiskBackedSharedJarIndex first = new DiskBackedSharedJarIndex(cacheDir);
        first.registerKotlinMetadataExtractor(extractor);
        List<SharedJarIndex.JarCallableEntry> callables1 = first.getJarKotlinCallables(jar);
        assertEquals(2, callables1.size());
        assertTrue(callables1.stream().anyMatch(c -> c.isExtension() && "com.demo.shout".equals(c.fqn()) && "kotlin.String".equals(c.receiverTypeFqn())));
        assertTrue(callables1.stream().anyMatch(c -> !c.isExtension() && "com.demo.compute".equals(c.fqn())));

        // Cold restart loads Kotlin callable shard directly from disk without re-invoking extractor
        DiskBackedSharedJarIndex coldRestart = new DiskBackedSharedJarIndex(cacheDir);
        coldRestart.registerKotlinMetadataExtractor((p, b) -> {
            fail("Cold restart should read persisted Kotlin callable shard from disk");
            return List.of();
        });
        List<SharedJarIndex.JarCallableEntry> callables2 = coldRestart.getJarKotlinCallables(jar);
        assertEquals(callables1, callables2);
    }

    private static Path buildJar(Path workDir, String jarName, Map<String, String> sources) throws Exception {
        Path srcDir = Files.createDirectories(workDir.resolve("src"));
        Path clsDir = Files.createDirectories(workDir.resolve("cls"));
        List<String> args = new ArrayList<>(List.of("-d", clsDir.toString()));
        for (Map.Entry<String, String> e : sources.entrySet()) {
            Path f = srcDir.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
            args.add(f.toString());
        }
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, args.toArray(String[]::new)));

        Path jarPath = workDir.resolve(jarName);
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            for (String relJava : sources.keySet()) {
                String relClass = relJava.replace(".java", ".class");
                jos.putNextEntry(new JarEntry(relClass));
                jos.write(Files.readAllBytes(clsDir.resolve(relClass)));
                jos.closeEntry();
            }
        }
        return jarPath;
    }
}
