package dev.kblang.kotlin;

import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class KotlinJarSourceResolverTest {

    @Test
    void rendersKotlinMetadataStubForClassAndMultiFileFacadeAndSupportsJavaView() throws Exception {
        // Locate kotlin-stdlib JAR from the runtime classpath
        Path stdlibJar = Path.of(kotlin.Pair.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertTrue(Files.isRegularFile(stdlibJar), "Expected kotlin-stdlib JAR on classpath: " + stdlibJar);

        KotlinJarSourceResolver resolver = new KotlinJarSourceResolver();

        // 1. Kotlin Class (@kotlin.Metadata k=1): kotlin.Pair
        String pairUri = "kb-kt-jar://" + stdlibJar.toAbsolutePath().normalize().toString().replace('\\', '/')
                + "!/kotlin/Pair.class";
        ResolveJarEntryResult pairRes = resolver.resolve(pairUri);
        assertTrue(pairRes.isDecompiled());
        assertEquals("kotlin-metadata", pairRes.getSourceOrigin());
        assertTrue(pairRes.getContent().contains("data class Pair"), pairRes.getContent());
        assertTrue(pairRes.getContent().contains("val first:"), pairRes.getContent());

        // 2. Kotlin MultiFileClassFacade (@kotlin.Metadata k=4): kotlin.math.MathKt
        String mathUri = "kb-kt-jar://" + stdlibJar.toAbsolutePath().normalize().toString().replace('\\', '/')
                + "!/kotlin/math/MathKt.class";
        ResolveJarEntryResult mathRes = resolver.resolve(mathUri);
        assertTrue(mathRes.isDecompiled());
        assertEquals("kotlin-metadata", mathRes.getSourceOrigin());
        assertTrue(mathRes.getContent().contains("package kotlin.math"), mathRes.getContent());
        assertTrue(mathRes.getContent().contains("fun "), mathRes.getContent());

        // 3. Explicit ?view=java forces in-memory Vineflower Java decompilation
        ResolveJarEntryResult javaView = resolver.resolve(pairUri + "?view=java");
        assertTrue(javaView.isDecompiled());
        assertEquals("vineflower", javaView.getSourceOrigin());
        assertTrue(javaView.getContent().contains("class Pair"), javaView.getContent());
    }
}
