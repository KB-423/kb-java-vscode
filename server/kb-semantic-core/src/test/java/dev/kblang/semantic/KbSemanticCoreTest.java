package dev.kblang.semantic;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.ResolveJarEntryParams;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class KbSemanticCoreTest {

    @Test
    void goToDefinitionAcrossWorkspaceFilesAndExternalJarAndJdk(@TempDir Path tempDir) throws Exception {
        // 1. Build a real third-party JAR (without sources.jar) to exercise Vineflower decompilation
        Path libSrcDir = tempDir.resolve("lib-src/com/ext");
        Files.createDirectories(libSrcDir);
        Path extJava = libSrcDir.resolve("Greeter.java");
        Files.writeString(extJava, """
                package com.ext;
                public class Greeter {
                    public static String hello(String who) {
                        return "Hello " + who;
                    }
                }
                """);

        Path libClassesDir = tempDir.resolve("lib-classes");
        Files.createDirectories(libClassesDir);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        int rc = javac.run(null, null, null, "-d", libClassesDir.toString(), extJava.toString());
        assertEquals(0, rc);

        Path extJar = tempDir.resolve("ext-greeter-1.0.0.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(extJar))) {
            Path classFile = libClassesDir.resolve("com/ext/Greeter.class");
            jos.putNextEntry(new JarEntry("com/ext/Greeter.class"));
            jos.write(Files.readAllBytes(classFile));
            jos.closeEntry();
        }

        // 2. Create a workspace with two Java files
        Path projectRoot = tempDir.resolve("app");
        Path srcDir = projectRoot.resolve("src/main/java/app");
        Files.createDirectories(srcDir);

        Path helperFile = srcDir.resolve("Helper.java");
        Files.writeString(helperFile, """
                package app;
                public class Helper {
                    public static int compute(int x) {
                        return x * 2;
                    }
                }
                """);

        Path mainFile = srcDir.resolve("Main.java");
        String mainSource = """
                package app;
                import com.ext.Greeter;
                public class Main {
                    public static void main(String[] args) {
                        String msg = Greeter.hello("world");
                        int v = Helper.compute(21);
                    }
                }
                """;
        Files.writeString(mainFile, mainSource);

        // 3. Configure KbJavaLanguageServer via kb/updateWorkspace
        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "gradle");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("app", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        module.setClasspath(List.of(extJar.toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        URI mainUri = mainFile.toUri();
        JavaCompilerEngine engine = server.getCompilerEngine();

        // 3a. F12 on Helper.compute -> Helper.java
        int computeLine = 5;
        int computeCol = mainSource.lines().skip(computeLine).findFirst().orElseThrow().indexOf("compute") + 2;
        List<Location> helperLocs = engine.goToDefinition(mainUri, new Position(computeLine, computeCol));
        assertFalse(helperLocs.isEmpty(), "Expected F12 location for Helper.compute");
        assertTrue(helperLocs.get(0).getUri().endsWith("Helper.java"));
        assertEquals(2, helperLocs.get(0).getRange().getStart().getLine());

        // 3b. F12 on Greeter.hello -> kb-jar://.../ext-greeter-1.0.0.jar!/com/ext/Greeter.class
        int helloLine = 4;
        int helloCol = mainSource.lines().skip(helloLine).findFirst().orElseThrow().indexOf("hello") + 2;
        List<Location> jarLocs = engine.goToDefinition(mainUri, new Position(helloLine, helloCol));
        assertFalse(jarLocs.isEmpty(), "Expected F12 location for Greeter.hello");
        String jarLocUri = jarLocs.get(0).getUri();
        assertTrue(jarLocUri.startsWith("kb-jar://"), "Expected kb-jar:// URI, got: " + jarLocUri);
        assertTrue(jarLocUri.endsWith("!/com/ext/Greeter.class"));

        ResolveJarEntryResult jarContent = server.resolveJarEntry(new ResolveJarEntryParams(jarLocUri)).get();
        assertTrue(jarContent.isDecompiled());
        assertEquals("vineflower", jarContent.getSourceOrigin());
        assertTrue(jarContent.getContent().contains("public static String hello"));

        // 3c. F12 on String -> kb-jar://jrt/java.base/java/lang/String.class
        int stringCol = mainSource.lines().skip(helloLine).findFirst().orElseThrow().indexOf("String") + 2;
        List<Location> jdkLocs = engine.goToDefinition(mainUri, new Position(helloLine, stringCol));
        assertFalse(jdkLocs.isEmpty(), "Expected F12 location for java.lang.String");
        String jdkUri = jdkLocs.get(0).getUri();
        assertEquals("kb-jar://jrt/java.base/java/lang/String.class", jdkUri);

        ResolveJarEntryResult jdkContent = server.resolveJarEntry(new ResolveJarEntryParams(jdkUri)).get();
        assertTrue(jdkContent.getContent().contains("class String"));
    }

    @Test
    void reportsDiagnosticsForBrokenJavaCode(@TempDir Path tempDir) throws Exception {
        Path broken = tempDir.resolve("Broken.java");
        Files.writeString(broken, """
                public class Broken {
                    void test() {
                        UnknownType x = null;
                    }
                }
                """);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        Map<URI, List<Diagnostic>> diags = server.getCompilerEngine().diagnose(broken.toUri());
        List<Diagnostic> fileDiags = diags.get(broken.toAbsolutePath().normalize().toUri());
        assertNotNull(fileDiags);
        assertFalse(fileDiags.isEmpty());
        assertEquals(DiagnosticSeverity.Error, fileDiags.get(0).getSeverity());
    }
}
