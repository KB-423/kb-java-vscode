package dev.kblang.api.plugin;

import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class VineflowerSharedDecompilerTest {

    @Test
    void defaultCacheDirPointsToUserCacheDecompile() {
        Path expected = Path.of(System.getProperty("user.home", "."), ".cache", "kb-lang", "decompile")
                .toAbsolutePath()
                .normalize();
        assertEquals(expected, VineflowerSharedDecompiler.defaultCacheDir());
    }

    @Test
    void decompilesInMemoryHitsLruAndDiskCacheAcrossColdRestarts(@TempDir Path tempDir) throws Exception {
        Path cacheDir = tempDir.resolve("decompile-cache");
        Path clsDir = compileJavaSources(tempDir.resolve("build"), Map.of(
                "com/demo/SampleA.java", """
                        package com.demo;
                        public class SampleA {
                            public static class Inner {
                                public String ping() { return "pong"; }
                            }
                            public int add(int x, int y) { return x + y; }
                        }
                        """,
                "com/demo/SampleB.java", """
                        package com.demo;
                        public class SampleB {
                            public String greet(String who) { return "hi " + who; }
                        }
                        """
        ));

        byte[] aBytes = Files.readAllBytes(clsDir.resolve("com/demo/SampleA.class"));
        byte[] aInnerBytes = Files.readAllBytes(clsDir.resolve("com/demo/SampleA$Inner.class"));
        byte[] bBytes = Files.readAllBytes(clsDir.resolve("com/demo/SampleB.class"));

        // LRU capacity = 1 to verify eviction + disk fallback
        VineflowerSharedDecompiler decompiler = new VineflowerSharedDecompiler(cacheDir, 1, 2);

        String srcA1 = decompiler.decompile(
                "com/demo/SampleA.class", aBytes, Map.of("com/demo/SampleA$Inner.class", aInnerBytes)
        );
        assertEquals(1, decompiler.getDecompileCount());
        assertEquals(0, decompiler.getMemoryHitCount());
        assertEquals(0, decompiler.getDiskHitCount());
        assertTrue(srcA1.contains("class SampleA"));
        assertTrue(srcA1.contains("class Inner"));
        assertTrue(srcA1.contains("return x + y"));

        // Second lookup hits in-memory LRU
        String srcA2 = decompiler.decompile(
                "com/demo/SampleA.class", aBytes, Map.of("com/demo/SampleA$Inner.class", aInnerBytes)
        );
        assertEquals(1, decompiler.getDecompileCount());
        assertEquals(1, decompiler.getMemoryHitCount());
        assertEquals(srcA1, srcA2);

        // Decompiling SampleB evicts SampleA from 1-entry memory LRU
        String srcB = decompiler.decompile("com/demo/SampleB.class", bBytes);
        assertEquals(2, decompiler.getDecompileCount());
        assertTrue(srcB.contains("class SampleB"));

        // Re-requesting SampleA hits disk cache without invoking Vineflower again
        String srcAFromDisk = decompiler.decompile(
                "com/demo/SampleA.class", aBytes, Map.of("com/demo/SampleA$Inner.class", aInnerBytes)
        );
        assertEquals(2, decompiler.getDecompileCount());
        assertEquals(1, decompiler.getDiskHitCount());
        assertEquals(srcA1, srcAFromDisk);

        // Simulated cold restart: brand-new instance hits disk cache immediately
        VineflowerSharedDecompiler coldRestart = new VineflowerSharedDecompiler(cacheDir);
        String srcACold = coldRestart.decompile(
                "com/demo/SampleA.class", aBytes, Map.of("com/demo/SampleA$Inner.class", aInnerBytes)
        );
        assertEquals(0, coldRestart.getDecompileCount());
        assertEquals(1, coldRestart.getDiskHitCount());
        assertEquals(srcA1, srcACold);
    }

    @Test
    void resolvedEntryLruEvictsOldestAndClearsOnTrimMemory(@TempDir Path tempDir) {
        VineflowerSharedDecompiler decompiler = new VineflowerSharedDecompiler(tempDir.resolve("c"), 4, 2);
        ResolveJarEntryResult r1 = new ResolveJarEntryResult("class One {}", true, "vineflower");
        ResolveJarEntryResult r2 = new ResolveJarEntryResult("class Two {}", true, "vineflower");
        ResolveJarEntryResult r3 = new ResolveJarEntryResult("class Three {}", true, "vineflower");

        decompiler.putCachedEntry("kb-jar:///a.jar!/One.class", r1);
        decompiler.putCachedEntry("kb-jar:///a.jar!/Two.class", r2);
        // Touch One so Two becomes least-recently-used
        assertTrue(decompiler.getCachedEntry("kb-jar:///a.jar!/One.class").isPresent());
        decompiler.putCachedEntry("kb-jar:///a.jar!/Three.class", r3);

        assertTrue(decompiler.getCachedEntry("kb-jar:///a.jar!/One.class").isPresent());
        assertTrue(decompiler.getCachedEntry("kb-jar:///a.jar!/Three.class").isPresent());
        assertTrue(decompiler.getCachedEntry("kb-jar:///a.jar!/Two.class").isEmpty(),
                "Least-recently-used resolved entry must be evicted when capacity is exceeded");

        decompiler.trimMemory();
        assertTrue(decompiler.getCachedEntry("kb-jar:///a.jar!/One.class").isEmpty());
        assertTrue(decompiler.getCachedEntry("kb-jar:///a.jar!/Three.class").isEmpty());
    }

    private static Path compileJavaSources(Path workDir, Map<String, String> sources) throws Exception {
        Path srcDir = Files.createDirectories(workDir.resolve("src"));
        Path clsDir = Files.createDirectories(workDir.resolve("cls"));
        List<String> args = new ArrayList<>(List.of("-g", "-d", clsDir.toString()));
        for (Map.Entry<String, String> e : sources.entrySet()) {
            Path f = srcDir.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
            args.add(f.toString());
        }
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, args.toArray(String[]::new)));
        return clsDir;
    }
}
