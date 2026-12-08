package dev.kblang.semantic;

import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JarSourceResolverTest {

    @Test
    void stripsLeadingSlashBeforeWindowsDriveLetter() {
        assertEquals(
                "C:/Users/demo/lib.jar",
                JarSourceResolver.normalizeLocalPathText("/C:/Users/demo/lib.jar")
        );
        assertEquals(
                "/home/demo/lib.jar",
                JarSourceResolver.normalizeLocalPathText("/home/demo/lib.jar")
        );
    }

    @Test
    void resolvesKbJarUriForWindowsSerializedPath(@TempDir Path tempDir) throws Exception {
        Path jar = tempDir.resolve("sample.jar");
        try (OutputStream output = Files.newOutputStream(jar);
             JarOutputStream jarOutput = new JarOutputStream(output)) {
            jarOutput.putNextEntry(new JarEntry("demo/Foo.java"));
            jarOutput.write("package demo; public class Foo {}".getBytes(StandardCharsets.UTF_8));
            jarOutput.closeEntry();
        }

        String uri = JarSourceResolver.toJarUri(jar, "demo/Foo.class");
        ResolveJarEntryResult result = new JarSourceResolver(new WorkspaceIndex()).resolve(uri);

        assertFalse(result.isDecompiled());
        assertTrue(result.getContent().contains("class Foo"));
    }
}
