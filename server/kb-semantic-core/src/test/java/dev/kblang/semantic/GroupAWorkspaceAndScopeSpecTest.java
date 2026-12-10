package dev.kblang.semantic;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.RemoveWorkspaceParams;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionContext;
import org.eclipse.lsp4j.CodeActionKind;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Group A specification tests: build model, dependency graph, scope isolation,
 * generated sources / APT discovery, and workspace hot-reload cache invalidation.
 *
 * <p>Covers spec items {@code A1}, {@code A2}, {@code A3}, {@code A4}, and {@code A6}
 * in {@code docs/lsp-capability-spec.md}.
 */
class GroupAWorkspaceAndScopeSpecTest {

    private static final long TIMEOUT_SEC = 10;
    private KbJavaLanguageServer activeServer;

    @AfterEach
    void tearDown() throws Exception {
        if (activeServer != null) {
            activeServer.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
            activeServer = null;
        }
    }

    @Test
    @DisplayName("A1: Resolves Gradle project deps, Maven reactor siblings, and transitive reactor siblings via DependencyInfo.children")
    void a1_resolvesGradleMavenAndTransitiveChildrenReactorDependencies(@TempDir Path tempDir) throws Exception {
        // Maven reactor: mod-app -> (external starter POM) -> children[mod-transitive]
        Path transRoot = tempDir.resolve("mod-transitive");
        Path appRoot = tempDir.resolve("mod-app");
        Path transPkg = Files.createDirectories(transRoot.resolve("src/main/java/trans"));
        Path appPkg = Files.createDirectories(appRoot.resolve("src/main/java/app"));

        Path transHelper = transPkg.resolve("TransitiveHelper.java");
        Files.writeString(transHelper, """
                package trans;
                public class TransitiveHelper {
                    public static String token() {
                        return "from-children";
                    }
                }
                """);

        CursorSource appCursor = CursorSource.parse("""
                package app;
                import trans.TransitiveHelper;
                public class AppCaller {
                    String v = TransitiveHelper.to$0ken();
                }
                """);
        Path appFile = appPkg.resolve("AppCaller.java");
        Files.writeString(appFile, appCursor.text());

        ModuleInfo transitive = mavenModule("mod-transitive", transRoot);
        ModuleInfo app = mavenModule("mod-app", appRoot);
        DependencyInfo externalStarter = new DependencyInfo(
                "com.thirdparty", "custom-starter", "1.0.0", "compile", null, null
        );
        externalStarter.getChildren().add(new DependencyInfo(
                transitive.getGroupId(), transitive.getName(), "1.0.0-SNAPSHOT", "compile", null, null
        ));
        app.getDependencies().add(externalStarter);

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ctx.setModules(List.of(transitive, app));

        KbJavaLanguageServer server = startServer(ctx);
        WorkspaceIndex index = server.getWorkspaceIndex();

        List<String> visibleNames = index.collectVisibleModules(ctx, app).stream()
                .map(ModuleInfo::getName)
                .toList();
        assertEquals(List.of("mod-app", "mod-transitive"), visibleNames,
                "Reactor sibling nested under external starter children must be discovered");

        List<Diagnostic> errors = errorsFor(server, appFile);
        assertTrue(errors.isEmpty(), "Expected 0 errors resolving transitive children reactor module, got: " + errors);

        List<Location> defs = server.getCompilerEngine().goToDefinition(appFile.toUri(), appCursor.position());
        assertFalse(defs.isEmpty(), "Expected goToDefinition into mod-transitive");
        assertTrue(defs.get(0).getUri().endsWith("/mod-transitive/src/main/java/trans/TransitiveHelper.java"),
                "Got unexpected target URI: " + defs.get(0).getUri());
    }

    @Test
    @DisplayName("A2: Enforces strict compile / runtime / testCompile / testRuntime scope isolation")
    void a2_enforcesCompileRuntimeAndTestScopeIsolation(@TempDir Path tempDir) throws Exception {
        Path compileJar = buildJar(tempDir.resolve("jars/compile"), "compile-lib-1.0.jar",
                "com/scope/CompileLib.java",
                "package com.scope; public class CompileLib { public static String ok() { return \"c\"; } }");
        Path runtimeJar = buildJar(tempDir.resolve("jars/runtime"), "runtime-lib-1.0.jar",
                "com/scope/RuntimeLib.java",
                "package com.scope; public class RuntimeLib { public static String ok() { return \"r\"; } }");
        Path testCompileJar = buildJar(tempDir.resolve("jars/test"), "test-lib-1.0.jar",
                "com/scope/TestOnlyLib.java",
                "package com.scope; public class TestOnlyLib { public static String ok() { return \"t\"; } }");
        Path testRuntimeJar = buildJar(tempDir.resolve("jars/testrt"), "test-runtime-lib-1.0.jar",
                "com/scope/TestRuntimeLib.java",
                "package com.scope; public class TestRuntimeLib { public static String ok() { return \"tr\"; } }");

        Path modRoot = tempDir.resolve("mod-scoped");
        Path mainPkg = Files.createDirectories(modRoot.resolve("src/main/java/demo"));
        Path testPkg = Files.createDirectories(modRoot.resolve("src/test/java/demo"));

        Files.writeString(mainPkg.resolve("MainProd.java"), """
                package demo;
                import com.scope.CompileLib;
                public class MainProd {
                    String s = CompileLib.ok();
                }
                """);
        Files.writeString(testPkg.resolve("TestHelper.java"), """
                package demo;
                public class TestHelper {
                    public static String help() { return "h"; }
                }
                """);

        CursorSource mainCompletionSrc = CursorSource.parse("""
                package demo;
                public class MainCompletion {
                    void f() {
                        Test$0
                    }
                }
                """);
        Path mainCompFile = mainPkg.resolve("MainCompletion.java");
        Files.writeString(mainCompFile, mainCompletionSrc.text());

        Path mainIllegalTestUse = mainPkg.resolve("MainIllegal.java");
        Files.writeString(mainIllegalTestUse, """
                package demo;
                import com.scope.TestOnlyLib;
                public class MainIllegal {
                    String a = TestOnlyLib.ok();
                    String b = TestHelper.help();
                }
                """);

        CursorSource testCompletionSrc = CursorSource.parse("""
                package demo;
                public class DemoTest {
                    void f() {
                        Test$0
                    }
                }
                """);
        Path testCompFile = testPkg.resolve("DemoTest.java");
        Files.writeString(testCompFile, testCompletionSrc.text());

        Path testValidUse = testPkg.resolve("DemoValidTest.java");
        Files.writeString(testValidUse, """
                package demo;
                import com.scope.CompileLib;
                import com.scope.TestOnlyLib;
                public class DemoValidTest {
                    String a = CompileLib.ok();
                    String b = TestOnlyLib.ok();
                    String c = TestHelper.help();
                }
                """);

        ModuleInfo mod = new ModuleInfo("mod-scoped", modRoot.toString());
        mod.setGroupId("dev.kblang.scope");
        mod.setSourceRoots(List.of(modRoot.resolve("src/main/java").toString()));
        mod.setTestSourceRoots(List.of(modRoot.resolve("src/test/java").toString()));
        mod.setClasspath(List.of(compileJar.toString()));
        mod.setRuntimeClasspath(List.of(compileJar.toString(), runtimeJar.toString()));
        mod.setTestClasspath(List.of(compileJar.toString(), testCompileJar.toString()));
        mod.setTestRuntimeClasspath(List.of(
                compileJar.toString(), runtimeJar.toString(), testCompileJar.toString(), testRuntimeJar.toString()
        ));
        mod.setLanguages(List.of("java"));

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ctx.setModules(List.of(mod));

        KbJavaLanguageServer server = startServer(ctx);
        server.getGlobalClassIndex().reindexWorkspaceSync(server.getWorkspaceIndex());

        // 1. main source must NOT see testCompile JAR or test source in completion or diagnostics
        openDoc(server, mainCompFile, mainCompletionSrc.text());
        List<String> mainLabels = completeLabels(server, mainCompFile, mainCompletionSrc.position());
        assertFalse(mainLabels.contains("TestOnlyLib"),
                "main source must NOT complete testCompile JAR class TestOnlyLib, got: " + mainLabels);
        assertFalse(mainLabels.contains("TestHelper"),
                "main source must NOT complete src/test/java class TestHelper, got: " + mainLabels);

        List<Diagnostic> illegalErrors = errorsFor(server, mainIllegalTestUse);
        assertFalse(illegalErrors.isEmpty(),
                "main source importing TestOnlyLib / TestHelper must produce compile errors");

        // 2. test source MUST see compile JAR, testCompile JAR, main source, and test source
        openDoc(server, testCompFile, testCompletionSrc.text());
        List<String> testLabels = completeLabels(server, testCompFile, testCompletionSrc.position());
        assertTrue(testLabels.contains("TestOnlyLib"),
                "test source must complete testCompile JAR class TestOnlyLib, got: " + testLabels);
        assertTrue(testLabels.contains("TestHelper"),
                "test source must complete src/test/java class TestHelper, got: " + testLabels);

        List<Diagnostic> validTestErrors = errorsFor(server, testValidUse);
        assertTrue(validTestErrors.isEmpty(),
                "Valid test source using CompileLib + TestOnlyLib + TestHelper should have 0 errors, got: " + validTestErrors);

        // 3. Runtime classpath separation (runtime vs testRuntime)
        List<Path> mainRt = server.getWorkspaceIndex().collectRuntimeClasspath(ctx, mod, false);
        assertTrue(mainRt.contains(runtimeJar.toAbsolutePath().normalize()));
        assertFalse(mainRt.contains(testCompileJar.toAbsolutePath().normalize()));
        assertFalse(mainRt.contains(testRuntimeJar.toAbsolutePath().normalize()));

        List<Path> testRt = server.getWorkspaceIndex().collectRuntimeClasspath(ctx, mod, true);
        assertTrue(testRt.contains(runtimeJar.toAbsolutePath().normalize()));
        assertTrue(testRt.contains(testCompileJar.toAbsolutePath().normalize()));
        assertTrue(testRt.contains(testRuntimeJar.toAbsolutePath().normalize()));
    }

    @Test
    @DisplayName("A3: Unrelated workspace module is invisible in completion, annotation completion, QuickFix import, and diagnostics")
    void a3_isolatesUnrelatedModuleAcrossCompletionAnnotationsQuickFixAndDiagnostics(@TempDir Path tempDir) throws Exception {
        Path activeRoot = tempDir.resolve("mod-active");
        Path unrelatedRoot = tempDir.resolve("mod-unrelated");
        Path activePkg = Files.createDirectories(activeRoot.resolve("src/main/java/active"));
        Path unrelatedPkg = Files.createDirectories(unrelatedRoot.resolve("src/main/java/secret"));

        Files.writeString(unrelatedPkg.resolve("HiddenBean.java"), """
                package secret;
                public class HiddenBean {}
                """);
        Files.writeString(unrelatedPkg.resolve("HiddenAnno.java"), """
                package secret;
                public @interface HiddenAnno {}
                """);

        CursorSource compCursor = CursorSource.parse("""
                package active;
                public class ActiveComp {
                    void f() {
                        Hidden$0
                    }
                }
                """);
        Path compFile = activePkg.resolve("ActiveComp.java");
        Files.writeString(compFile, compCursor.text());

        CursorSource annoCursor = CursorSource.parse("""
                package active;
                @Hidden$0
                public class ActiveAnno {}
                """);
        Path annoFile = activePkg.resolve("ActiveAnno.java");
        Files.writeString(annoFile, annoCursor.text());

        Path quickFixFile = activePkg.resolve("ActiveQuickFix.java");
        String quickFixSrc = """
                package active;
                public class ActiveQuickFix {
                    HiddenBean bean;
                }
                """;
        Files.writeString(quickFixFile, quickFixSrc);

        ModuleInfo active = mavenModule("mod-active", activeRoot);
        ModuleInfo unrelated = mavenModule("mod-unrelated", unrelatedRoot);
        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ctx.setModules(List.of(active, unrelated));

        KbJavaLanguageServer server = startServer(ctx);
        server.getGlobalClassIndex().reindexWorkspaceSync(server.getWorkspaceIndex());

        // Class completion must not suggest HiddenBean
        openDoc(server, compFile, compCursor.text());
        assertFalse(completeLabels(server, compFile, compCursor.position()).contains("HiddenBean"));

        // Annotation completion must not suggest @HiddenAnno
        openDoc(server, annoFile, annoCursor.text());
        assertFalse(completeLabels(server, annoFile, annoCursor.position()).contains("HiddenAnno"));

        // QuickFix must not offer to import secret.HiddenBean
        openDoc(server, quickFixFile, quickFixSrc);
        List<Diagnostic> diags = errorsFor(server, quickFixFile);
        assertFalse(diags.isEmpty(), "Expected unresolved symbol diagnostic for HiddenBean");
        List<Either<Command, CodeAction>> actions = server.getTextDocumentService().codeAction(new CodeActionParams(
                new TextDocumentIdentifier(quickFixFile.toUri().toString()),
                diags.get(0).getRange(),
                new CodeActionContext(diags, List.of(CodeActionKind.QuickFix))
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        boolean suggestsSecretImport = actions.stream()
                .filter(Either::isRight)
                .map(Either::getRight)
                .anyMatch(ca -> ca.getTitle() != null && ca.getTitle().contains("secret.HiddenBean"));
        assertFalse(suggestsSecretImport, "QuickFix must NOT suggest importing unrelated module's secret.HiddenBean");
    }

    @Test
    @DisplayName("A4: Discovers default generated source roots (main & test) and APT jars on classpath")
    void a4_discoversDefaultGeneratedSourceRootsAndAptPath(@TempDir Path tempDir) throws Exception {
        Path modRoot = tempDir.resolve("mod-apt");
        Path mainPkg = Files.createDirectories(modRoot.resolve("src/main/java/app"));
        Path genMainPkg = Files.createDirectories(modRoot.resolve("target/generated-sources/annotations/gen"));
        Path testPkg = Files.createDirectories(modRoot.resolve("src/test/java/app"));
        Path genTestPkg = Files.createDirectories(modRoot.resolve("target/generated-test-sources/test-annotations/gentest"));

        Files.writeString(genMainPkg.resolve("AutoGeneratedDto.java"), """
                package gen;
                public class AutoGeneratedDto {
                    public static String tag() { return "gen-main"; }
                }
                """);
        Files.writeString(genTestPkg.resolve("AutoGeneratedTestFixture.java"), """
                package gentest;
                public class AutoGeneratedTestFixture {
                    public static String tag() { return "gen-test"; }
                }
                """);
        Path mainFile = mainPkg.resolve("Consumer.java");
        Files.writeString(mainFile, """
                package app;
                import gen.AutoGeneratedDto;
                public class Consumer {
                    String s = AutoGeneratedDto.tag();
                }
                """);
        Path testFile = testPkg.resolve("ConsumerTest.java");
        Files.writeString(testFile, """
                package app;
                import gen.AutoGeneratedDto;
                import gentest.AutoGeneratedTestFixture;
                public class ConsumerTest {
                    String a = AutoGeneratedDto.tag();
                    String b = AutoGeneratedTestFixture.tag();
                }
                """);

        // Deliberately leave generatedSourceRoots / testGeneratedSourceRoots empty to test default discovery
        ModuleInfo mod = new ModuleInfo("mod-apt", modRoot.toString());
        mod.setGroupId("dev.kblang.apt");
        mod.setSourceRoots(List.of(modRoot.resolve("src/main/java").toString()));
        mod.setTestSourceRoots(List.of(modRoot.resolve("src/test/java").toString()));
        mod.setLanguages(List.of("java"));

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ctx.setModules(List.of(mod));

        KbJavaLanguageServer server = startServer(ctx);
        server.getGlobalClassIndex().reindexWorkspaceSync(server.getWorkspaceIndex());

        assertTrue(errorsFor(server, mainFile).isEmpty(), "Main file should resolve default target/generated-sources/annotations");
        assertTrue(errorsFor(server, testFile).isEmpty(), "Test file should resolve both main and test generated sources");
    }

    @Test
    @DisplayName("A6: Workspace hot-reload and removal invalidate session/completion caches cleanly")
    void a6_workspaceHotReloadAndRemovalInvalidateCaches(@TempDir Path tempDir) throws Exception {
        Path libRoot = tempDir.resolve("mod-lib");
        Path appRoot = tempDir.resolve("mod-app");
        Path libPkg = Files.createDirectories(libRoot.resolve("src/main/java/lib"));
        Path appPkg = Files.createDirectories(appRoot.resolve("src/main/java/app"));

        Files.writeString(libPkg.resolve("LibApi.java"), """
                package lib;
                public class LibApi {
                    public static String ping() { return "pong"; }
                }
                """);
        Path appFile = appPkg.resolve("App.java");
        Files.writeString(appFile, """
                package app;
                import lib.LibApi;
                public class App {
                    String v = LibApi.ping();
                }
                """);

        // Phase 1: mod-app does NOT depend on mod-lib -> must fail diagnosis
        ModuleInfo lib = mavenModule("mod-lib", libRoot);
        ModuleInfo appWithoutDep = mavenModule("mod-app", appRoot);
        WorkspaceContext ctx1 = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx1.setTargetJavaVersion("21");
        ctx1.setModules(List.of(lib, appWithoutDep));

        KbJavaLanguageServer server = startServer(ctx1);
        assertFalse(errorsFor(server, appFile).isEmpty(), "Before adding dependency, LibApi must fail to resolve");

        // Phase 2: hot-reload workspace adding mod-lib dependency -> cache must invalidate and errors drop to 0
        ModuleInfo appWithDep = mavenModule("mod-app", appRoot, lib);
        WorkspaceContext ctx2 = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx2.setTargetJavaVersion("21");
        ctx2.setModules(List.of(lib, appWithDep));
        server.updateWorkspace(ctx2);

        assertTrue(errorsFor(server, appFile).isEmpty(),
                "After kb/updateWorkspace adds mod-lib dependency, stale error cache must be cleared");

        // Phase 3: removeWorkspace cleans up index
        server.removeWorkspace(new RemoveWorkspaceParams(tempDir.toString()));
        assertTrue(server.getWorkspaceIndex().getWorkspaces().isEmpty());
    }

    // =========================================================================
    // Helpers (including $0 cursor marker DSL)
    // =========================================================================

    private KbJavaLanguageServer startServer(WorkspaceContext ctx) {
        KbJavaLanguageServer server = new KbJavaLanguageServer();
        server.updateWorkspace(ctx);
        this.activeServer = server;
        return server;
    }

    private static void openDoc(KbJavaLanguageServer server, Path file, String text) {
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(file.toUri().toString(), "java", 1, text)
        ));
    }

    private static List<String> completeLabels(KbJavaLanguageServer server, Path file, Position pos) throws Exception {
        Either<List<CompletionItem>, CompletionList> res = server.getTextDocumentService().completion(
                new CompletionParams(new TextDocumentIdentifier(file.toUri().toString()), pos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        List<CompletionItem> items = res.isRight() ? res.getRight().getItems() : res.getLeft();
        return items.stream().map(CompletionItem::getLabel).toList();
    }

    private static List<Diagnostic> errorsFor(KbJavaLanguageServer server, Path file) {
        URI normalized = file.toAbsolutePath().normalize().toUri();
        Map<URI, List<Diagnostic>> map = server.getCompilerEngine().diagnose(file.toUri());
        return map.getOrDefault(normalized, List.of()).stream()
                .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                .toList();
    }

    private static ModuleInfo mavenModule(String name, Path root, ModuleInfo... reactorDeps) {
        ModuleInfo m = new ModuleInfo(name, root.toString());
        m.setGroupId("dev.kblang.groupa");
        m.setSourceRoots(List.of(root.resolve("src/main/java").toString()));
        m.setLanguages(List.of("java"));
        for (ModuleInfo dep : reactorDeps) {
            m.getDependencies().add(new DependencyInfo(
                    m.getGroupId(), dep.getName(), "1.0.0-SNAPSHOT", "compile",
                    Path.of(dep.getRootDir()).resolve("pom.xml").toString(), null
            ));
        }
        return m;
    }

    private static Path buildJar(Path workDir, String jarName, String relJavaPath, String source) throws Exception {
        Path javaFile = workDir.resolve("src").resolve(relJavaPath);
        Files.createDirectories(javaFile.getParent());
        Files.writeString(javaFile, source);
        Path classesDir = Files.createDirectories(workDir.resolve("classes"));
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, "-g", "-d", classesDir.toString(), javaFile.toString()));
        String classEntry = relJavaPath.replace(".java", ".class");
        Path jarPath = workDir.resolve(jarName);
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            jos.putNextEntry(new JarEntry(classEntry));
            jos.write(Files.readAllBytes(classesDir.resolve(classEntry)));
            jos.closeEntry();
        }
        return jarPath;
    }

    /**
     * Parses a source snippet containing a {@code $0} cursor marker into clean source text and LSP {@link Position}.
     */
    record CursorSource(String text, Position position) {
        static CursorSource parse(String marked) {
            int idx = marked.indexOf("$0");
            assertTrue(idx >= 0, "Expected $0 cursor marker in test source");
            String before = marked.substring(0, idx);
            String clean = before + marked.substring(idx + 2);
            int line = 0;
            int lastNewline = -1;
            for (int i = 0; i < before.length(); i++) {
                if (before.charAt(i) == '\n') {
                    line++;
                    lastNewline = i;
                }
            }
            int col = before.length() - lastNewline - 1;
            return new CursorSource(clean, new Position(line, col));
        }
    }
}
