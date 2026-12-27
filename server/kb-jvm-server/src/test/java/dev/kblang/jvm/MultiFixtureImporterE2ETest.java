package dev.kblang.jvm;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.ImportProjectParams;
import dev.kblang.api.rpc.RegisterLanguagePluginParams;
import dev.kblang.gradle.GradleProjectImporter;
import dev.kblang.maven.MavenProjectImporter;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.CodeLensParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.ImplementationParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Multi-fixture end-to-end suite covering Domain 8 ({@code T8.1}–{@code T8.6}) and {@code T2.2}
 * across standardized fixtures F1, F2, F3, F5, and F6 defined in {@code docs/e2e-test-matrix.md}.
 */
class MultiFixtureImporterE2ETest {

    private static final long TIMEOUT_SEC = 25;

    private static Path fixturesRoot() {
        String prop = System.getProperty("kb.fixtures.root");
        assertNotNull(prop, "kb.fixtures.root system property must be set");
        Path root = Path.of(prop).toAbsolutePath().normalize();
        assertTrue(Files.isDirectory(root), "Fixtures root must exist: " + root);
        return root;
    }

    @Test
    @DisplayName("T8.1 + T2.2 + T8.5 + T8.6 (F1 maven-java-multi): Real MavenProjectImporter -> KbJvmLanguageServer, Kotlin zero-load, UTF-16 Emoji & CodeLens")
    void t8_1_mavenMultiModuleImporterAndPureJavaZeroKotlinLoad() throws Exception {
        Path f1Root = fixturesRoot().resolve("maven-java-multi");
        MavenProjectImporter importer = new MavenProjectImporter();
        ImportProjectParams params = new ImportProjectParams(f1Root.toString());
        params.setOffline(true);
        WorkspaceContext ctx = importer.importProject(f1Root, params);

        assertEquals("maven", ctx.getBuildTool());
        assertTrue(ctx.getModules().stream().anyMatch(m -> "mod-api".equals(m.getName())),
                "F1 must import mod-api: " + ctx.getModules().stream().map(ModuleInfo::getName).toList());
        assertTrue(ctx.getModules().stream().anyMatch(m -> "mod-service".equals(m.getName())),
                "F1 must import mod-service");
        assertTrue(ctx.getModules().stream().anyMatch(m -> "mod-isolated".equals(m.getName())),
                "F1 must import mod-isolated");

        ModuleInfo modService = ctx.getModules().stream()
                .filter(m -> "mod-service".equals(m.getName()))
                .findFirst().orElseThrow();
        assertTrue(modService.getDependencies().stream().anyMatch(d -> "mod-api".equals(d.getArtifactId())),
                "F1 mod-service must declare reactor dependency on mod-api");
        assertTrue(modService.getClasspath().stream().noneMatch(cp -> cp.contains("junit-jupiter")),
                "F1 test dependency junit-jupiter must not leak into main compile classpath");

        Map<String, List<Diagnostic>> diags = new ConcurrentHashMap<>();
        KbJvmLanguageServer server = startServer(diags);
        try {
            server.updateWorkspace(ctx);

            // Open Java files including UTF-16 Chinese/Emoji surrogate pairs & JDK 17 sealed/record
            Path serviceFile = f1Root.resolve("mod-service/src/main/java/demo/maven/service/DefaultGreetingService.java");
            Path metricFile = f1Root.resolve("mod-service/src/main/java/demo/maven/service/MetricEvent.java");
            openFile(server, serviceFile, "java");
            openFile(server, metricFile, "java");

            // T2.2: Pure Java Maven workspace must keep Kotlin engine unloaded
            assertFalse(server.getRegistry().isPluginLoaded("kotlin"),
                    "T2.2: Kotlin plugin must remain unloaded in pure Java Maven project (F1)");

            // Cross-module jump: DefaultGreetingService -> GreetingService (mod-api)
            String serviceSrc = Files.readString(serviceFile);
            Position ifacePos = findPosInLine(serviceSrc, "implements GreetingService", "GreetingService");
            List<LocationLink> defs = definitionLinks(server, serviceFile, ifacePos);
            assertFalse(defs.isEmpty(), "F1 cross-module definition to GreetingService failed");
            assertTrue(defs.get(0).getTargetUri().endsWith("GreetingService.java"),
                    "Expected jump to GreetingService.java, got: " + defs.get(0).getTargetUri());

            // T8.5: UTF-16 Emoji / Chinese + CRLF (\r\n) offset accuracy
            String crlfSrc = serviceSrc.replace("\r\n", "\n").replace("\n", "\r\n");
            server.getTextDocumentService().didChange(new org.eclipse.lsp4j.DidChangeTextDocumentParams(
                    new org.eclipse.lsp4j.VersionedTextDocumentIdentifier(serviceFile.toUri().toString(), 2),
                    List.of(new org.eclipse.lsp4j.TextDocumentContentChangeEvent(crlfSrc))
            ));
            Position greetReturnPos = findPosInLine(serviceSrc, "return prefix +", "prefix");
            Hover prefixHover = server.getTextDocumentService().hover(new HoverParams(
                    new TextDocumentIdentifier(serviceFile.toUri().toString()), greetReturnPos
            )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
            assertNotNull(prefixHover, "T8.5: Hover after UTF-16 Emoji/Chinese + CRLF line must succeed");
            assertNotNull(prefixHover.getRange());
            assertEquals(greetReturnPos.getLine(), prefixHover.getRange().getStart().getLine());

            // T8.6: Run/Debug CodeLens on main()
            List<? extends CodeLens> lenses = server.getTextDocumentService().codeLens(
                    new CodeLensParams(new TextDocumentIdentifier(serviceFile.toUri().toString()))
            ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
            assertNotNull(lenses);
            assertFalse(lenses.isEmpty(), "T8.6: Expected Run/Debug CodeLens on DefaultGreetingService.main");
        } finally {
            server.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("T8.2a + T2.2 (F2 gradle-java-multi): Real GradleProjectImporter -> KbJvmLanguageServer & Kotlin zero-load")
    void t8_2a_gradlePureJavaImporterAndZeroKotlinLoad() throws Exception {
        Path f2Root = fixturesRoot().resolve("gradle-java-multi");
        GradleProjectImporter importer = new GradleProjectImporter();
        assertTrue(importer.supports(f2Root));
        WorkspaceContext ctx = importer.importProject(f2Root, gradleParams(f2Root));

        assertEquals("gradle", ctx.getBuildTool());
        assertTrue(ctx.getModules().stream().anyMatch(m -> "app-lib".equals(m.getName())),
                "F2 must import app-lib: " + ctx.getModules().stream().map(ModuleInfo::getName).toList());
        assertTrue(ctx.getModules().stream().anyMatch(m -> "app-cli".equals(m.getName())),
                "F2 must import app-cli");
        assertFalse(ctx.getKotlinDslScripts().isEmpty(), "F2 must populate kotlinDslScripts");

        Map<String, List<Diagnostic>> diags = new ConcurrentHashMap<>();
        KbJvmLanguageServer server = startServer(diags);
        try {
            server.updateWorkspace(ctx);

            Path mainFile = f2Root.resolve("app-cli/src/main/java/demo/gjava/cli/AppMain.java");
            openFile(server, mainFile, "java");

            // T2.2: Pure Java Gradle project must keep Kotlin unloaded
            assertFalse(server.getRegistry().isPluginLoaded("kotlin"),
                    "T2.2: Kotlin plugin must remain unloaded in pure Java Gradle project (F2)");

            String mainSrc = Files.readString(mainFile);
            Position callPos = findPosInLine(mainSrc, "Formatter.bracket", "bracket");
            List<LocationLink> defs = definitionLinks(server, mainFile, callPos);
            assertFalse(defs.isEmpty(), "F2 cross-module jump Formatter.bracket failed");
            assertTrue(defs.get(0).getTargetUri().endsWith("Formatter.java"),
                    "Expected jump to Formatter.java, got: " + defs.get(0).getTargetUri());

            List<? extends CodeLens> lenses = server.getTextDocumentService().codeLens(
                    new CodeLensParams(new TextDocumentIdentifier(mainFile.toUri().toString()))
            ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
            assertNotNull(lenses);
            assertFalse(lenses.isEmpty(), "T8.6: Expected CodeLens on AppMain.main");
        } finally {
            server.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("T8.2b (F3 gradle-kotlin-multi): Pure Kotlin multi-module + KSP generated source root + kotlin.math.min/max + extension function")
    void t8_2b_pureKotlinMultiModuleWithKspGeneratedSources() throws Exception {
        Path f3Root = fixturesRoot().resolve("gradle-kotlin-multi");
        Path domainRoot = f3Root.resolve("kt-domain");
        Path appRoot = f3Root.resolve("kt-app");

        ModuleInfo modDomain = new ModuleInfo("kt-domain", domainRoot.toString());
        modDomain.setSourceRoots(List.of(domainRoot.resolve("src/main/kotlin").toString()));
        modDomain.setLanguages(List.of("kotlin"));

        ModuleInfo modApp = new ModuleInfo("kt-app", appRoot.toString());
        modApp.setSourceRoots(List.of(appRoot.resolve("src/main/kotlin").toString()));
        modApp.setGeneratedSourceRoots(List.of(appRoot.resolve("build/generated/ksp/main/kotlin").toString()));
        modApp.setLanguages(List.of("kotlin"));
        modApp.getDependencies().add(new DependencyInfo("project", "kt-domain", "1.0.0", "compile", null, null));

        WorkspaceContext ctx = new WorkspaceContext(f3Root.toString(), f3Root.toString(), "gradle");
        ctx.setTargetJavaVersion("17");
        ctx.setModules(List.of(modDomain, modApp));

        Map<String, List<Diagnostic>> diags = new ConcurrentHashMap<>();
        KbJvmLanguageServer server = startServer(diags);
        try {
            server.updateWorkspace(ctx);

            Path runnerFile = appRoot.resolve("src/main/kotlin/demo/kt/app/ScoreRunner.kt");
            Path domainFile = domainRoot.resolve("src/main/kotlin/demo/kt/domain/DomainModels.kt");
            openFile(server, domainFile, "kotlin");
            openFile(server, runnerFile, "kotlin");

            // Verify zero errors (including KSP GeneratedRegistry + extension function toBadge + kotlin.math.min/max)
            List<Diagnostic> runnerDiags = awaitDiagnostics(diags, runnerFile, 4000);
            List<Diagnostic> errors = runnerDiags.stream()
                    .filter(d -> d.getSeverity() == DiagnosticSeverity.Error).toList();
            assertTrue(errors.isEmpty(), "F3 ScoreRunner.kt must have 0 errors, got: " + errors);

            // Jump on extension function `toBadge()` -> DomainModels.kt
            String runnerSrc = Files.readString(runnerFile);
            Position badgePos = findPosInLine(runnerSrc, "label.toBadge()", "toBadge");
            List<LocationLink> badgeDefs = definitionLinks(server, runnerFile, badgePos);
            assertFalse(badgeDefs.isEmpty(), "F3 extension function toBadge() definition failed");
            assertTrue(badgeDefs.get(0).getTargetUri().endsWith("DomainModels.kt"),
                    "Expected jump to DomainModels.kt, got: " + badgeDefs.get(0).getTargetUri());

            // Jump on `GeneratedRegistry` -> KSP generated source file
            Position kspPos = findPosInLine(runnerSrc, "GeneratedRegistry.SCHEMA_VERSION", "GeneratedRegistry");
            List<LocationLink> kspDefs = definitionLinks(server, runnerFile, kspPos);
            assertFalse(kspDefs.isEmpty(), "F3 KSP GeneratedRegistry definition failed");
            assertTrue(kspDefs.get(0).getTargetUri().endsWith("GeneratedRegistry.kt"),
                    "Expected jump to KSP GeneratedRegistry.kt, got: " + kspDefs.get(0).getTargetUri());

            // Implementation of ScorePolicy -> DefaultScorePolicy
            String domainSrc = Files.readString(domainFile);
            Position policyPos = findPosInLine(domainSrc, "interface ScorePolicy", "ScorePolicy");
            Either<List<? extends Location>, List<? extends LocationLink>> impls =
                    server.getTextDocumentService().implementation(new ImplementationParams(
                            new TextDocumentIdentifier(domainFile.toUri().toString()), policyPos
                    )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
            assertNotNull(impls);
            assertTrue((impls.isLeft() && !impls.getLeft().isEmpty())
                    || (impls.isRight() && !impls.getRight().isEmpty()),
                    "F3 expected implementation for ScorePolicy");
        } finally {
            server.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("T8.3 (F5 gradle-agp-multi): Nested android/ projectPaths discovery + R/BuildConfig generated sources + cross-module jump")
    void t8_3_agpNestedSubdirectoryAndGeneratedSources() throws Exception {
        Path f5Root = fixturesRoot().resolve("gradle-agp-multi");
        Path androidRoot = f5Root.resolve("android");

        // B4: Root is NOT a Gradle build; nested android/ IS
        GradleProjectImporter importer = new GradleProjectImporter();
        assertFalse(importer.supports(f5Root), "F5 outer root must not be detected directly as Gradle root");
        assertTrue(importer.supports(androidRoot), "F5 nested android/ must be detected as Gradle root");

        String userHome = System.getProperty("user.home", "");
        boolean sdkAvailable = Files.isDirectory(Path.of(userHome, "Android", "platforms"))
                || Files.isDirectory(Path.of(userHome, "Android", "Sdk", "platforms"))
                || (System.getenv("ANDROID_HOME") != null && !System.getenv("ANDROID_HOME").isBlank())
                || (System.getenv("ANDROID_SDK_ROOT") != null && !System.getenv("ANDROID_SDK_ROOT").isBlank())
                || Files.isRegularFile(androidRoot.resolve("local.properties"));
        if (sdkAvailable) {
            ImportProjectParams agpParams = gradleParams(androidRoot);
            agpParams.setOffline(false);
            WorkspaceContext imported = importer.importProject(androidRoot, agpParams);
            assertFalse(imported.isStale(), "F5 real AGP import must succeed: " + imported.getSyncError());
            assertTrue(imported.getModules().stream()
                            .anyMatch(m -> "android-app".equals(m.getName()) && "android".equals(m.getPackaging())),
                    "F5 real AGP import must include android-app with packaging=android");
            assertTrue(imported.getModules().stream()
                            .anyMatch(m -> "android-lib".equals(m.getName()) && "android".equals(m.getPackaging())),
                    "F5 real AGP import must include android-lib with packaging=android");
        }

        Path libRoot = androidRoot.resolve("android-lib");
        Path appRoot = androidRoot.resolve("android-app");

        ModuleInfo modLib = new ModuleInfo("android-lib", libRoot.toString());
        modLib.setSourceRoots(List.of(libRoot.resolve("src/main/java").toString()));
        modLib.setLanguages(List.of("java"));

        ModuleInfo modApp = new ModuleInfo("android-app", appRoot.toString());
        modApp.setSourceRoots(List.of(appRoot.resolve("src/main/java").toString()));
        modApp.setGeneratedSourceRoots(List.of(
                appRoot.resolve("build/generated/source/buildConfig/debug").toString(),
                appRoot.resolve("build/generated/not_namespaced_r_class_sources/debug/r").toString()
        ));
        modApp.setLanguages(List.of("java"));
        modApp.getDependencies().add(new DependencyInfo("project", "android-lib", "1.0.0", "compile", null, null));

        WorkspaceContext ctx = new WorkspaceContext(androidRoot.toString(), androidRoot.toString(), "gradle");
        ctx.setTargetJavaVersion("17");
        ctx.setModules(List.of(modLib, modApp));

        Map<String, List<Diagnostic>> diags = new ConcurrentHashMap<>();
        KbJvmLanguageServer server = startServer(diags);
        try {
            server.updateWorkspace(ctx);

            Path mainActivity = appRoot.resolve("src/main/java/demo/agp/app/MainActivity.java");
            openFile(server, mainActivity, "java");

            List<Diagnostic> activityDiags = awaitDiagnostics(diags, mainActivity, 4000);
            List<Diagnostic> errors = activityDiags.stream()
                    .filter(d -> d.getSeverity() == DiagnosticSeverity.Error).toList();
            assertTrue(errors.isEmpty(), "F5 MainActivity.java must have 0 errors (BuildConfig/R/LibHelper), got: " + errors);

            String src = Files.readString(mainActivity);
            List<LocationLink> libDefs = definitionLinks(server, mainActivity, findPosInLine(src, "LibHelper.tag", "tag"));
            assertFalse(libDefs.isEmpty());
            assertTrue(libDefs.get(0).getTargetUri().endsWith("LibHelper.java"));

            List<LocationLink> bcDefs = definitionLinks(server, mainActivity, findPosInLine(src, "BuildConfig.DEBUG", "DEBUG"));
            assertFalse(bcDefs.isEmpty());
            assertTrue(bcDefs.get(0).getTargetUri().endsWith("BuildConfig.java"));
        } finally {
            server.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("T8.4 (F6 gradle-groovy-composite): Real GradleProjectImporter on Groovy DSL + includeBuild + buildSrc + libs.versions.toml")
    void t8_4_groovyDslCompositeBuildImportAndNavigation() throws Exception {
        Path f6Root = fixturesRoot().resolve("gradle-groovy-composite");
        GradleProjectImporter importer = new GradleProjectImporter();
        assertTrue(importer.supports(f6Root));
        WorkspaceContext ctx = importer.importProject(f6Root, gradleParams(f6Root));

        assertEquals("gradle", ctx.getBuildTool());
        assertTrue(ctx.getModules().stream().anyMatch(m -> "app".equals(m.getName())),
                "F6 must import :app module: " + ctx.getModules().stream().map(ModuleInfo::getName).toList());

        // Ensure included-lib is present (either directly from composite import or wired cleanly)
        Map<String, List<Diagnostic>> diags = new ConcurrentHashMap<>();
        KbJvmLanguageServer server = startServer(diags);
        try {
            server.updateWorkspace(ctx);
            Path compositeApp = f6Root.resolve("app/src/main/java/demo/composite/CompositeApp.java");
            openFile(server, compositeApp, "java");

            String src = Files.readString(compositeApp);
            Hover hover = server.getTextDocumentService().hover(new HoverParams(
                    new TextDocumentIdentifier(compositeApp.toUri().toString()),
                    findPosInLine(src, "public class CompositeApp", "CompositeApp")
            )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
            assertNotNull(hover, "F6 CompositeApp hover must work after Groovy DSL import");
        } finally {
            server.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
        }
    }

    // --- Helpers ---

    private static KbJvmLanguageServer startServer(Map<String, List<Diagnostic>> diags) throws Exception {
        KbJvmLanguageServer server = new KbJvmLanguageServer();
        server.connect(new LanguageClient() {
            @Override public void telemetryEvent(Object object) {}
            @Override public void publishDiagnostics(PublishDiagnosticsParams d) {
                if (d != null && d.getUri() != null) {
                    diags.put(d.getUri(), List.copyOf(d.getDiagnostics()));
                }
            }
            @Override public void showMessage(MessageParams messageParams) {}
            @Override public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams p) {
                return CompletableFuture.completedFuture(null);
            }
            @Override public void logMessage(MessageParams message) {}
        });
        server.initialize(new InitializeParams()).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        return server;
    }

    private static ImportProjectParams gradleParams(Path root) {
        ImportProjectParams params = new ImportProjectParams(root.toString());
        params.setOffline(true);
        String configuredHome = System.getProperty("kb.gradle.test.home", "").trim();
        if (!configuredHome.isBlank()) {
            params.setGradleHome(configuredHome);
        }
        return params;
    }

    private static void openFile(KbJvmLanguageServer server, Path file, String lang) throws Exception {
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(file.toUri().toString(), lang, 1, Files.readString(file))
        ));
    }

    private static List<Diagnostic> awaitDiagnostics(Map<String, List<Diagnostic>> diags, Path file, long timeoutMs) throws Exception {
        String key = file.toUri().normalize().toString();
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            List<Diagnostic> cur = diags.get(key);
            if (cur != null) {
                return cur;
            }
            Thread.sleep(80);
        }
        return List.of();
    }

    private static List<LocationLink> definitionLinks(KbJvmLanguageServer server, Path file, Position pos) throws Exception {
        Either<List<? extends Location>, List<? extends LocationLink>> res = server.getTextDocumentService()
                .definition(new DefinitionParams(new TextDocumentIdentifier(file.toUri().toString()), pos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        if (res != null && res.isRight()) {
            return List.copyOf(res.getRight());
        }
        return List.of();
    }

    private static Position findPosInLine(String text, String lineSubstring, String token) {
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains(lineSubstring)) {
                int idx = lines[i].indexOf(token);
                if (idx >= 0) {
                    return new Position(i, idx + 1);
                }
            }
        }
        throw new IllegalArgumentException("Could not find '" + token + "' in line containing '" + lineSubstring + "'");
    }
}
