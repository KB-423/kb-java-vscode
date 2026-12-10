package dev.kblang.semantic;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.ResolveJarEntryParams;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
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

    @Test
    void javaDefinitionUsesOwningModuleInsteadOfWorkspaceUnion(@TempDir Path tempDir) throws Exception {
        Path alphaRoot = tempDir.resolve("alpha");
        Path betaRoot = tempDir.resolve("beta");
        Path alphaSource = alphaRoot.resolve("src/main/java/demo");
        Path betaSource = betaRoot.resolve("src/main/java/demo");
        Files.createDirectories(alphaSource);
        Files.createDirectories(betaSource);

        Path alphaHelper = alphaSource.resolve("Helper.java");
        Files.writeString(alphaHelper, """
                package demo;
                public class Helper {
                    public static String greet() { return "alpha"; }
                }
                """);
        Path betaHelper = betaSource.resolve("Helper.java");
        Files.writeString(betaHelper, """
                package demo;
                public class Helper {
                    public static String greet() { return "beta"; }
                }
                """);
        Path caller = betaSource.resolve("Caller.java");
        String callerText = """
                package demo;
                public class Caller {
                    String value = Helper.greet();
                }
                """;
        Files.writeString(caller, callerText);

        WorkspaceContext context = new WorkspaceContext(
                tempDir.toString(), tempDir.toString(), "gradle"
        );
        context.setTargetJavaVersion("21");
        context.setModules(List.of(
                module("alpha", alphaRoot),
                module("beta", betaRoot)
        ));

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        server.updateWorkspace(context);

        int line = 2;
        int column = callerText.lines().skip(line).findFirst().orElseThrow().indexOf("greet") + 1;
        List<Location> locations = server.getCompilerEngine()
                .goToDefinition(caller.toUri(), new Position(line, column));

        assertFalse(locations.isEmpty(), "Expected Java definition navigation result");
        assertTrue(locations.get(0).getUri().endsWith("/beta/src/main/java/demo/Helper.java"),
                () -> "Expected beta module definition, got " + locations.get(0).getUri());
    }

    @Test
    void javaDefinitionResolvesMavenReactorSiblingModules(@TempDir Path tempDir) throws Exception {
        // The Maven importer reports reactor siblings with their real groupId:artifactId (it never emits the
        // synthetic "project" group used for Gradle) and keeps them out of the classpath, so sibling classes
        // can only be resolved through the module graph, from the sibling modules' source roots.
        Path commonRoot = tempDir.resolve("mod-common");
        Path systemRoot = tempDir.resolve("mod-system");
        Path coreRoot = tempDir.resolve("mod-core");
        Path unrelatedRoot = tempDir.resolve("mod-unrelated");
        Path commonPkg = commonRoot.resolve("src/main/java/common");
        Path systemPkg = systemRoot.resolve("src/main/java/system");
        Path corePkg = coreRoot.resolve("src/main/java/core");
        Path unrelatedPkg = unrelatedRoot.resolve("src/main/java/system");
        Files.createDirectories(commonPkg);
        Files.createDirectories(systemPkg);
        Files.createDirectories(corePkg);
        Files.createDirectories(unrelatedPkg);

        Files.writeString(commonPkg.resolve("BaseEntity.java"), """
                package common;
                public class BaseEntity {
                    public String id() { return "base"; }
                }
                """);
        Path sysUser = systemPkg.resolve("SysUser.java");
        Files.writeString(sysUser, """
                package system;
                import common.BaseEntity;
                public class SysUser extends BaseEntity {
                    public static String name() { return "system"; }
                }
                """);
        Files.writeString(unrelatedPkg.resolve("SysUser.java"), """
                package system;
                public class SysUser {
                    public static String name() { return "unrelated"; }
                }
                """);
        Files.writeString(unrelatedPkg.resolve("UnrelatedOnly.java"), """
                package system;
                public class UnrelatedOnly {
                }
                """);
        Path caller = corePkg.resolve("Caller.java");
        String callerText = """
                package core;
                import common.BaseEntity;
                import system.SysUser;
                public class Caller {
                    String value = SysUser.name();
                    BaseEntity entity = null;
                }
                """;
        Files.writeString(caller, callerText);
        Path leaky = corePkg.resolve("Leaky.java");
        String leakyText = """
                package core;
                import system.UnrelatedOnly;
                public class Leaky {
                    UnrelatedOnly leaked;
                }
                """;
        Files.writeString(leaky, leakyText);

        WorkspaceContext context = new WorkspaceContext(
                tempDir.toString(), tempDir.toString(), "maven"
        );
        context.setTargetJavaVersion("21");
        ModuleInfo common = mavenModule("mod-common", commonRoot);
        ModuleInfo system = mavenModule("mod-system", systemRoot, common);
        ModuleInfo unrelated = mavenModule("mod-unrelated", unrelatedRoot);
        ModuleInfo core = mavenModule("mod-core", coreRoot, system);
        context.setModules(List.of(common, system, unrelated, core));

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        server.updateWorkspace(context);
        JavaCompilerEngine engine = server.getCompilerEngine();

        int nameLine = 4;
        int nameColumn = callerText.lines().skip(nameLine).findFirst().orElseThrow().indexOf("name") + 1;
        List<Location> systemLocations = engine.goToDefinition(caller.toUri(), new Position(nameLine, nameColumn));
        assertFalse(systemLocations.isEmpty(), "Expected definition of the reactor sibling class system.SysUser");
        assertEquals(
                sysUser.toAbsolutePath().normalize().toUri().toString(),
                normalizeUri(systemLocations.get(0).getUri()),
                "Expected system.SysUser from the mod-system dependency"
        );

        int entityLine = 5;
        int entityColumn = callerText.lines().skip(entityLine).findFirst().orElseThrow().indexOf("BaseEntity") + 1;
        List<Location> commonLocations = engine.goToDefinition(caller.toUri(), new Position(entityLine, entityColumn));
        assertFalse(commonLocations.isEmpty(), "Expected definition of the transitive reactor sibling common.BaseEntity");
        assertEquals(
                commonPkg.resolve("BaseEntity.java").toAbsolutePath().normalize().toUri().toString(),
                normalizeUri(commonLocations.get(0).getUri()),
                "Expected common.BaseEntity reached transitively through mod-system"
        );

        List<Diagnostic> callerDiagnostics = engine.diagnose(caller.toUri())
                .get(caller.toAbsolutePath().normalize().toUri());
        assertNotNull(callerDiagnostics);
        assertTrue(callerDiagnostics.stream().noneMatch(diagnostic -> diagnostic.getSeverity() == DiagnosticSeverity.Error),
                () -> "Expected reactor sibling classes to resolve, got " + callerDiagnostics);

        // Modules outside the dependency graph must stay invisible to the owning module.
        List<Diagnostic> leakyDiagnostics = engine.diagnose(leaky.toUri())
                .get(leaky.toAbsolutePath().normalize().toUri());
        assertNotNull(leakyDiagnostics);
        assertTrue(leakyDiagnostics.stream().anyMatch(diagnostic -> diagnostic.getSeverity() == DiagnosticSeverity.Error),
                () -> "Expected system.UnrelatedOnly of an unrelated module to stay unresolved, got " + leakyDiagnostics);
    }

    @Test
    void javaDefinitionOpensCompiledClassesDirectoryEntry(@TempDir Path tempDir) throws Exception {
        Path librarySource = tempDir.resolve("library-src/demo/CompiledHelper.java");
        Files.createDirectories(librarySource.getParent());
        Files.writeString(librarySource, """
                package demo;
                public class CompiledHelper {
                    public static String answer() {
                        return "compiled";
                    }
                }
                """);
        Path classesDir = tempDir.resolve("library-classes");
        Files.createDirectories(classesDir);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(
                null, null, null,
                "-d", classesDir.toString(),
                librarySource.toString()
        ));

        Path projectRoot = tempDir.resolve("consumer");
        Path caller = projectRoot.resolve("src/main/java/demo/Caller.java");
        Files.createDirectories(caller.getParent());
        String callerText = """
                package demo;
                public class Caller {
                    String value = CompiledHelper.answer();
                }
                """;
        Files.writeString(caller, callerText);

        WorkspaceContext context = new WorkspaceContext(
                projectRoot.toString(), projectRoot.toString(), "gradle"
        );
        context.setTargetJavaVersion("21");
        ModuleInfo module = module("consumer", projectRoot);
        module.setClasspath(List.of(classesDir.toString()));
        context.setModules(List.of(module));

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        server.updateWorkspace(context);

        int line = 2;
        int column = callerText.lines().skip(line).findFirst().orElseThrow().indexOf("answer") + 1;
        List<Location> locations = server.getCompilerEngine()
                .goToDefinition(caller.toUri(), new Position(line, column));

        assertFalse(locations.isEmpty(), "Expected compiled class navigation result");
        String uri = locations.get(0).getUri();
        assertTrue(uri.startsWith("kb-class://"), "Expected kb-class URI, got: " + uri);
        ResolveJarEntryResult content = server.resolveJarEntry(new ResolveJarEntryParams(uri)).get();
        assertTrue(content.getContent().contains("answer"));
    }

    @Test
    @EnabledIfSystemProperty(named = "kb.gradle.integration.project", matches = ".+")
    void resolvesFlutterPluginClassFromRealBuildClassesDirectory() throws Exception {
        Path androidRoot = Path.of(System.getProperty("kb.gradle.integration.project"))
                .toAbsolutePath()
                .normalize();
        Path pluginBuild = androidRoot.getParent().resolve("build/device_info_plus");
        Path classFile;
        try (var files = Files.walk(pluginBuild)) {
            classFile = files
                    .filter(path -> path.toString().endsWith(
                            "/debug/dev/fluttercommunity/plus/device_info/DeviceInfoPlusPlugin.class"
                    ))
                    .findFirst()
                    .orElseThrow();
        }

        JarSourceResolver resolver = new JarSourceResolver(new WorkspaceIndex());
        ResolveJarEntryResult result = resolver.resolve(
                JarSourceResolver.toClassUri(classFile)
        );
        assertTrue(result.isDecompiled());
        assertTrue(result.getContent().contains("DeviceInfoPlusPlugin"));
    }

    private static ModuleInfo module(String name, Path root) {
        ModuleInfo module = new ModuleInfo(name, root.toString());
        module.setSourceRoots(List.of(root.resolve("src/main/java").toString()));
        module.setLanguages(List.of("java"));
        return module;
    }

    /**
     * Mirrors {@code MavenProjectImporter}: the module keeps its real groupId and a reactor sibling is
     * listed with the same groupId plus the sibling module's name, without any classpath entry.
     */
    private static ModuleInfo mavenModule(String name, Path root, ModuleInfo... reactorDependencies) {
        ModuleInfo module = module(name, root);
        module.setGroupId("dev.kblang.reactor");
        for (ModuleInfo dependency : reactorDependencies) {
            module.getDependencies().add(new DependencyInfo(
                    module.getGroupId(),
                    dependency.getName(),
                    "1.0.0-SNAPSHOT",
                    "compile",
                    Path.of(dependency.getRootDir()).resolve("pom.xml").toString(),
                    null
            ));
        }
        return module;
    }

    private static String normalizeUri(String uri) {
        return URI.create(uri).normalize().toString();
    }
}
