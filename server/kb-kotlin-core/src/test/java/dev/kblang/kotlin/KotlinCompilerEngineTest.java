package dev.kblang.kotlin;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import dev.kblang.api.DependencyInfo;
import dev.kblang.api.KotlinDslScriptInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.CrossLanguageBridge;
import dev.kblang.api.plugin.DiskBackedSharedJarIndex;
import dev.kblang.api.plugin.SharedJarIndex;
import dev.kblang.api.plugin.VirtualJavaStub;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KotlinCompilerEngineTest {

    @Test
    void kotlinDefinitionResolvesMavenReactorSiblingModules(@TempDir Path tempDir) throws Exception {
        Path systemRoot = tempDir.resolve("imessage-system");
        Path coreRoot = tempDir.resolve("wlwk-core");
        Path systemSource = systemRoot.resolve("src/main/kotlin/demo");
        Path coreSource = coreRoot.resolve("src/main/kotlin/demo");
        Files.createDirectories(systemSource);
        Files.createDirectories(coreSource);

        Path systemUser = systemSource.resolve("SystemUser.kt");
        String systemUserText = """
                package demo
                class SystemUser {
                    fun label(): String = "system"
                }
                """;
        Files.writeString(systemUser, systemUserText);
        Path caller = coreSource.resolve("Caller.kt");
        String callerText = """
                package demo
                fun use(user: SystemUser): String {
                    return user.label()
                }
                """;
        Files.writeString(caller, callerText);

        WorkspaceContext context = new WorkspaceContext(
                tempDir.toString(), tempDir.toString(), "maven"
        );
        context.setTargetJavaVersion("17");
        ModuleInfo system = mavenModule("imessage-system", systemRoot);
        ModuleInfo core = mavenModule("wlwk-core", coreRoot, system);
        context.setModules(List.of(system, core));

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.updateWorkspace(context);
        engine.openDocument(caller.toUri(), callerText);
        engine.openDocument(systemUser.toUri(), systemUserText);

        int line = 2;
        int column = callerText.lines().skip(line).findFirst().orElseThrow().indexOf("label") + 1;
        List<LocationLink> locations = engine.goToDefinitionLinks(caller.toUri(), new Position(line, column));
        assertEquals(1, locations.size(), "Expected definition in the Maven reactor sibling");
        assertTrue(locations.get(0).getTargetUri().endsWith("/imessage-system/src/main/kotlin/demo/SystemUser.kt"),
                () -> "Expected imessage-system definition, got " + locations.get(0).getTargetUri());
        assertEquals("label", textAt(callerText, locations.get(0).getOriginSelectionRange()));
        assertEquals("label", textAt(systemUserText, locations.get(0).getTargetSelectionRange()));

        List<Diagnostic> errors = engine.diagnose(caller.toUri()).stream()
                .filter(diagnostic -> diagnostic.getSeverity() == DiagnosticSeverity.Error)
                .toList();
        assertTrue(errors.isEmpty(), () -> "Expected reactor sibling symbols to resolve, got " + errors);
    }

    @Test
    void resolvesDefinitionInsideOwningModule(@TempDir Path tempDir) throws Exception {
        Path alphaRoot = tempDir.resolve("alpha");
        Path betaRoot = tempDir.resolve("beta");
        Path alphaSource = alphaRoot.resolve("src/main/kotlin/demo");
        Path betaSource = betaRoot.resolve("src/main/kotlin/demo");
        Files.createDirectories(alphaSource);
        Files.createDirectories(betaSource);

        Path alphaHelper = alphaSource.resolve("Helper.kt");
        Files.writeString(alphaHelper, """
                package demo
                class Helper {
                    fun greet(): String = "alpha"
                }
                """);
        Path betaHelper = betaSource.resolve("Helper.kt");
        Files.writeString(betaHelper, """
                package demo
                class Helper {
                    fun greet(): String = "beta"
                }
                """);
        Path caller = betaSource.resolve("Caller.kt");
        String callerText = """
                package demo
                fun use(helper: Helper): String {
                    return helper.greet()
                }
                """;
        Files.writeString(caller, callerText);

        WorkspaceContext context = new WorkspaceContext(
                tempDir.toString(), tempDir.toString(), "gradle"
        );
        context.setTargetJavaVersion("17");
        ModuleInfo alpha = module("alpha", alphaRoot);
        ModuleInfo beta = module("beta", betaRoot);
        context.setModules(List.of(alpha, beta));

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.updateWorkspace(context);
        engine.openDocument(caller.toUri(), callerText);
        engine.openDocument(alphaHelper.toUri(), Files.readString(alphaHelper));
        engine.openDocument(betaHelper.toUri(), Files.readString(betaHelper));

        int line = 2;
        int column = callerText.lines().skip(line).findFirst().orElseThrow().indexOf("greet") + 1;
        List<Location> locations = engine.goToDefinition(caller.toUri(), new Position(line, column));

        assertFalse(locations.isEmpty(), "Expected Kotlin definition navigation result");
        assertTrue(locations.get(0).getUri().endsWith("/beta/src/main/kotlin/demo/Helper.kt"),
                () -> "Expected beta module definition, got " + locations.get(0).getUri());

        Hover hover = engine.hover(caller.toUri(), new Position(line, column));
        assertTrue(hover != null && hover.getContents().getRight().getValue().contains("greet"),
                "Expected Kotlin hover documentation for greet");

        List<Location> references = engine.references(
                caller.toUri(), new Position(line, column), true
        );
        assertTrue(references.size() >= 2, "Expected declaration and call references");

        List<LocationLink> classLinks = engine.goToDefinitionLinks(
                caller.toUri(),
                new Position(1, callerText.lines().skip(1).findFirst().orElseThrow().lastIndexOf("Helper") + 1)
        );
        assertEquals(1, classLinks.size(), "Expected a class definition link");
        assertEquals("Helper", textAt(callerText, classLinks.get(0).getOriginSelectionRange()));
        assertEquals("Helper", textAt(Files.readString(betaHelper), classLinks.get(0).getTargetSelectionRange()));

        List<LocationLink> methodLinks = engine.goToDefinitionLinks(caller.toUri(), new Position(line, column));
        assertEquals(1, methodLinks.size(), "Expected a method definition link");
        assertEquals("greet", textAt(callerText, methodLinks.get(0).getOriginSelectionRange()));
        assertEquals("greet", textAt(Files.readString(betaHelper), methodLinks.get(0).getTargetSelectionRange()));

        List<LocationLink> variableLinks = engine.goToDefinitionLinks(caller.toUri(), new Position(line, 12));
        assertEquals(1, variableLinks.size(), "Expected a variable definition link");
        assertEquals("helper", textAt(callerText, variableLinks.get(0).getOriginSelectionRange()));
        assertEquals("helper", textAt(callerText, variableLinks.get(0).getTargetSelectionRange()));

        KbKotlinTextDocumentService service = new KbKotlinTextDocumentService(engine);
        var definitionResponse = service.definition(new DefinitionParams(
                new TextDocumentIdentifier(caller.toUri().toString()),
                new Position(line, column)
        )).get();
        assertTrue(definitionResponse.isRight(), "LSP definition must use LocationLink responses");
        assertEquals("greet", textAt(
                Files.readString(betaHelper),
                definitionResponse.getRight().get(0).getTargetSelectionRange()
        ));
    }

    @Test
    void resolvesDependencyJarThroughKotlinOwnedVirtualDocument() throws Exception {
        Path dependencyJar = Path.of(
                Location.class.getProtectionDomain().getCodeSource().getLocation().toURI()
        );
        String uri = KotlinJarSourceResolver.toKotlinJarUri(
                "kb-jar://" + dependencyJar + "!/org/eclipse/lsp4j/Location.class"
        );
        KotlinJarSourceResolver resolver = new KotlinJarSourceResolver();

        var resolved = resolver.resolve(uri);
        assertTrue(resolved.getContent().contains("class Location"));
        Range target = resolver.locateSymbol(uri, "Location", false);
        assertTrue(target.getStart().getLine() >= 0);
        assertTrue(textAt(resolved.getContent(), target).contains("Location"));

        KbKotlinLanguageServer server = new KbKotlinLanguageServer();
        var response = server.resolveJarEntry(
                new dev.kblang.api.rpc.ResolveJarEntryParams(uri)
        ).get();
        assertNotNull(response);
        assertTrue(response.getContent().contains("class Location"));
    }

    @Test
    void reusesModuleAnalysisWhenOpeningAnotherSourceFile(@TempDir Path tempDir) throws Exception {
        Path root = tempDir.resolve("module");
        Path sourceRoot = root.resolve("src/main/kotlin/demo");
        Files.createDirectories(sourceRoot);
        Path alpha = sourceRoot.resolve("Alpha.kt");
        Path beta = sourceRoot.resolve("Beta.kt");
        String alphaText = """
                package demo
                class Alpha {
                    fun value(): String = "alpha"
                }
                """;
        String betaText = """
                package demo
                class Beta {
                    fun use(alpha: Alpha): String = alpha.value()
                }
                """;
        Files.writeString(alpha, alphaText);
        Files.writeString(beta, betaText);

        WorkspaceContext context = new WorkspaceContext(
                tempDir.toString(), tempDir.toString(), "gradle"
        );
        context.setTargetJavaVersion("17");
        context.setModules(List.of(module("module", root)));

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.updateWorkspace(context);
        engine.openDocument(alpha.toUri(), alphaText);
        engine.warmAnalysis(alpha.toUri());
        engine.openDocument(beta.toUri(), betaText);

        assertTrue(engine.hasCachedAnalysis(beta.toUri()),
                "Opening another file in the same module must reuse the analyzed snapshot");
        long startedAt = System.nanoTime();
        engine.warmAnalysis(beta.toUri());
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
        assertTrue(elapsedMs < 500, "Reused Kotlin analysis took " + elapsedMs + "ms");
    }

    @Test
    void ktsDefinitionRangesAreShiftedBackToOriginalDocument(@TempDir Path tempDir) throws Exception {
        Path script = tempDir.resolve("scratch.kts");
        String scriptText = """
                val localValue = 1
                println(localValue)
                """;
        Files.writeString(script, scriptText);

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.openDocument(script.toUri(), scriptText);
        List<LocationLink> links = engine.goToDefinitionLinks(
                script.toUri(),
                new Position(1, scriptText.lines().skip(1).findFirst().orElseThrow().indexOf("localValue") + 1)
        );

        assertEquals(1, links.size(), "Expected a local KTS definition");
        assertEquals("localValue", textAt(scriptText, links.get(0).getOriginSelectionRange()));
        assertEquals("localValue", textAt(scriptText, links.get(0).getTargetSelectionRange()));
        assertEquals(
                "kb-kt-jar:///tmp/dependency.jar!/demo/Example.class",
                KotlinJarSourceResolver.toKotlinJarUri(
                        "kb-kt-jar:/tmp/dependency.jar!/demo/Example.class"
                )
        );
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "KB_KOTLIN_KTS_FILE", matches = ".+")
    void resolvesRealAndroidKtsSymbols() throws Exception {
        Path file = Path.of(System.getenv("KB_KOTLIN_KTS_FILE"))
                .toAbsolutePath()
                .normalize();
        Path snapshot = Path.of(System.getenv("KB_KOTLIN_SNAPSHOT"));
        WorkspaceContext context = new Gson().fromJson(
                JsonParser.parseString(Files.readString(snapshot))
                        .getAsJsonObject()
                        .getAsJsonObject("context"),
                WorkspaceContext.class
        );
        String source = Files.readString(file);
        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.updateWorkspace(context);
        engine.openDocument(file.toUri(), source);

        List<String> unresolved = new java.util.ArrayList<>();
        List<String> lines = source.lines().toList();
        Map<String, String> probes = Map.of(
                "android", "android {",
                "namespace", "namespace =",
                "compileSdk", "compileSdk =",
                "kotlin", "kotlin {",
                "sourceCompatibility", "sourceCompatibility =",
                "targetCompatibility", "targetCompatibility ="
        );
        for (Map.Entry<String, String> probe : probes.entrySet()) {
            String token = probe.getKey();
            int line = lines.indexOf(lines.stream()
                    .filter(text -> text.contains(probe.getValue()))
                    .findFirst()
                    .orElseThrow());
            int character = source.lines().skip(line).findFirst().orElseThrow().indexOf(token) + 1;
            List<LocationLink> links = engine.goToDefinitionLinks(
                    file.toUri(), new Position(line, character)
            );
            if (links.isEmpty()) {
                unresolved.add(token);
            }
        }
        int sourceLine = lines.indexOf(lines.stream()
                .filter(text -> text.contains("sourceCompatibility ="))
                .findFirst()
                .orElseThrow());
        List<LocationLink> sourceLinks = engine.goToDefinitionLinks(
                file.toUri(),
                new Position(sourceLine, lines.get(sourceLine).indexOf("sourceCompatibility") + 1)
        );
        assertEquals(1, sourceLinks.size());
        String resolvedSource = engine.resolveJarEntry(sourceLinks.get(0).getTargetUri()).getContent();
        assertTrue(textAt(resolvedSource, sourceLinks.get(0).getTargetSelectionRange())
                .contains("setSourceCompatibility"));
        List<org.eclipse.lsp4j.Diagnostic> diagnostics = engine.diagnose(file.toUri());
        assertTrue(unresolved.isEmpty(), () -> "Unresolved KTS symbols " + unresolved
                + " diagnostics=" + diagnostics);
    }

    @Test
    @EnabledIfSystemProperty(named = "kb.gradle.integration.project", matches = ".+")
    void resolvesRealProjectKotlinClassWithinResponseBudget() throws Exception {
        String relFile = System.getProperty("kb.kotlin.integration.file", "");
        String targetSymbol = System.getProperty("kb.kotlin.integration.symbol", "");
        String expectedTargetSuffix = System.getProperty("kb.kotlin.integration.target", "");
        if (relFile.isBlank() || targetSymbol.isBlank()) {
            return;
        }
        Path androidRoot = Path.of(System.getProperty("kb.gradle.integration.project"))
                .toAbsolutePath()
                .normalize();
        Path snapshotRoot = Path.of(
                System.getProperty("user.home"), ".cache", "kb-lang", "snapshots"
        );
        Path snapshot;
        try (var files = Files.list(snapshotRoot)) {
            snapshot = files
                    .filter(path -> path.getFileName().toString().startsWith("gradle-"))
                    .filter(path -> path.toString().endsWith(".json"))
                    .filter(path -> {
                        try {
                            var root = JsonParser.parseString(Files.readString(path))
                                    .getAsJsonObject()
                                    .getAsJsonObject("context")
                                    .get("projectRoot");
                            return root != null && androidRoot.toString().equals(root.getAsString());
                        } catch (Exception ignored) {
                            return false;
                        }
                    })
                    .max(Comparator.comparing(path -> {
                        try {
                            return Files.getLastModifiedTime(path);
                        } catch (Exception ignored) {
                            return FileTime.fromMillis(0);
                        }
                    }))
                    .orElseThrow();
        }
        WorkspaceContext context = new Gson().fromJson(
                JsonParser.parseString(Files.readString(snapshot))
                        .getAsJsonObject()
                        .getAsJsonObject("context"),
                WorkspaceContext.class
        );
        Path mainActivity = androidRoot.resolve(relFile);
        String source = Files.readString(mainActivity);

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.updateWorkspace(context);
        engine.openDocument(mainActivity.toUri(), source);
        engine.diagnose(mainActivity.toUri());

        String[] lines = source.split("\n", -1);
        int line = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains(targetSymbol)) {
                line = i;
                break;
            }
        }
        assertTrue(line >= 0);
        int column = lines[line].indexOf(targetSymbol) + 1;
        long startedAt = System.nanoTime();
        List<Location> locations = engine.goToDefinition(
                mainActivity.toUri(), new Position(line, column)
        );
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;

        assertFalse(locations.isEmpty(), "Expected real project Kotlin class navigation");
        if (!expectedTargetSuffix.isBlank()) {
            assertTrue(locations.get(0).getUri().endsWith(expectedTargetSuffix));
        }
        assertTrue(elapsedMs < 10_000, "Kotlin definition took " + elapsedMs + "ms");

        long cachedStartedAt = System.nanoTime();
        List<Location> cachedLocations = engine.goToDefinition(
                mainActivity.toUri(), new Position(line, column)
        );
        long cachedElapsedMs = (System.nanoTime() - cachedStartedAt) / 1_000_000;
        assertFalse(cachedLocations.isEmpty());
        assertTrue(cachedElapsedMs < 500,
                "Cached Kotlin definition took " + cachedElapsedMs + "ms");
    }

    @Test
    void gradleKtsCompilesWithNativeKotlinProjectScriptTemplate(@TempDir Path tempDir) throws Exception {
        Path gradleLib = Path.of(System.getProperty("user.home"),
                ".gradle/wrapper/dists/gradle-9.7.1-bin/1w1c7tv4s851m17nbqdsro2tv/gradle-9.7.1/lib");
        Path genApi = Path.of(System.getProperty("user.home"),
                ".gradle/caches/9.7.1/generated-gradle-jars/gradle-api-9.7.1.jar");
        if (!Files.isDirectory(gradleLib) || !Files.isRegularFile(genApi)) {
            return;
        }
        List<String> scriptCp = new java.util.ArrayList<>();
        scriptCp.add(genApi.toString());
        try (var stream = Files.walk(gradleLib, 2)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .forEach(p -> scriptCp.add(p.toString()));
        }

        Path buildKts = tempDir.resolve("build.gradle.kts");
        String buildText = """
                plugins {
                    java
                }
                repositories {
                    mavenCentral()
                }
                tasks.register("hello") {
                    doLast {
                        println(project.name)
                    }
                }
                val targetProp = objects.property(String::class.java)
                targetProp = "JVM_17"
                """;
        Files.writeString(buildKts, buildText);

        KotlinDslScriptInfo info = new KotlinDslScriptInfo(buildKts.toAbsolutePath().normalize().toString());
        info.setClassPath(scriptCp);
        info.setImplicitImports(List.of("org.gradle.api.*", "org.gradle.kotlin.dsl.*"));

        Path settingsKts = tempDir.resolve("settings.gradle.kts");
        String settingsText = """
                rootProject.name = "demo"
                include("app")
                """;
        Files.writeString(settingsKts, settingsText);

        KotlinDslScriptInfo settingsInfo = new KotlinDslScriptInfo(settingsKts.toAbsolutePath().normalize().toString());
        settingsInfo.setClassPath(scriptCp);
        settingsInfo.setImplicitImports(List.of("org.gradle.api.*", "org.gradle.api.initialization.*", "org.gradle.kotlin.dsl.*"));

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "gradle");
        ctx.setScriptClasspath(scriptCp);
        ctx.setKotlinDslScripts(java.util.Map.of(
                info.getScriptFile(), info,
                settingsInfo.getScriptFile(), settingsInfo
        ));

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.updateWorkspace(ctx);
        engine.openDocument(buildKts.toUri(), buildText);
        engine.openDocument(settingsKts.toUri(), settingsText);

        List<org.eclipse.lsp4j.Diagnostic> errors = engine.diagnose(buildKts.toUri()).stream()
                .filter(d -> d.getSeverity() == org.eclipse.lsp4j.DiagnosticSeverity.Error)
                .toList();
        assertTrue(errors.isEmpty(), "Expected no errors in build.gradle.kts, got: " + errors);

        List<org.eclipse.lsp4j.Diagnostic> settingsErrors = engine.diagnose(settingsKts.toUri()).stream()
                .filter(d -> d.getSeverity() == org.eclipse.lsp4j.DiagnosticSeverity.Error)
                .toList();
        assertTrue(settingsErrors.isEmpty(), "Expected no errors in settings.gradle.kts, got: " + settingsErrors);
        assertTrue(engine.hasCachedAnalysis(buildKts.toUri()), "Expected cached K2 script session for build.gradle.kts");
    }

    @Test
    void suppressesSemanticDiagnosticsBeforeAndDuringSync(@TempDir Path tempDir) throws Exception {
        Path gradleLib = Path.of(System.getProperty("user.home"),
                ".gradle/wrapper/dists/gradle-9.7.1-bin/1w1c7tv4s851m17nbqdsro2tv/gradle-9.7.1/lib");
        Path genApi = Path.of(System.getProperty("user.home"),
                ".gradle/caches/9.7.1/generated-gradle-jars/gradle-api-9.7.1.jar");
        if (!Files.isDirectory(gradleLib) || !Files.isRegularFile(genApi)) {
            return;
        }
        List<String> scriptCp = new java.util.ArrayList<>();
        scriptCp.add(genApi.toString());
        try (var stream = Files.walk(gradleLib, 2)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .forEach(p -> scriptCp.add(p.toString()));
        }

        Path buildKts = tempDir.resolve("build.gradle.kts");
        String buildText = "val bad: String = 123\n";
        Files.writeString(buildKts, buildText);

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.openDocument(buildKts.toUri(), buildText);

        // 1. Before first sync finishes (workspaces empty), no semantic errors should be published
        assertTrue(engine.diagnose(buildKts.toUri()).isEmpty(),
                "Expected no semantic errors in build.gradle.kts before first sync");

        // 2. After sync completes with real KotlinDslScriptInfo, semantic errors should be reported
        KotlinDslScriptInfo info = new KotlinDslScriptInfo(buildKts.toAbsolutePath().normalize().toString());
        info.setClassPath(scriptCp);
        info.setImplicitImports(List.of("org.gradle.api.*", "org.gradle.kotlin.dsl.*"));
        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "gradle");
        ctx.setScriptClasspath(scriptCp);
        ctx.setKotlinDslScripts(java.util.Map.of(info.getScriptFile(), info));
        engine.updateWorkspace(ctx);
        assertFalse(engine.diagnose(buildKts.toUri()).isEmpty(),
                "Expected semantic error in build.gradle.kts after sync completes");

        // 3. While a re-sync is in progress, diagnostics must be suppressed
        engine.setSyncInProgress(true);
        assertTrue(engine.diagnose(buildKts.toUri()).isEmpty(),
                "Expected diagnostics suppressed while syncInProgress=true");

        // 4. After re-sync finishes, semantic errors return
        engine.setSyncInProgress(false);
        assertFalse(engine.diagnose(buildKts.toUri()).isEmpty(),
                "Expected semantic error after syncInProgress returns to false");
    }

    @Test
    void javaStubIncrementalInvalidationIgnoresBodyOnlyEditsAndNotifiesOnSignatureChange(@TempDir Path tempDir) throws Exception {
        Path modRoot = tempDir.resolve("mod-mixed");
        Path ktDir = modRoot.resolve("src/main/kotlin/demo");
        Files.createDirectories(ktDir);

        Path ktFile = ktDir.resolve("Service.kt");
        String v1 = """
                package demo

                class Service {
                    fun compute(x: Int): Int {
                        return x + 1
                    }
                }
                """;
        Files.writeString(ktFile, v1);

        ModuleInfo mod = module("mod-mixed", modRoot);
        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "gradle");
        ctx.setModules(List.of(mod));

        List<java.util.Set<String>> invalidations = new java.util.ArrayList<>();
        CrossLanguageBridge recordingBridge = new CrossLanguageBridge() {
            @Override
            public List<VirtualJavaStub> getKotlinJavaStubs(String workspaceId, String moduleName) {
                return List.of();
            }

            @Override
            public void notifyStubsInvalidated(String workspaceId, String moduleName, java.util.Set<String> affectedFqns) {
                invalidations.add(affectedFqns);
            }

            @Override
            public List<Location> findCrossLanguageReferences(String originPluginId, String symbolFqn, String memberName, boolean includeDeclaration) {
                return List.of();
            }

            @Override
            public List<Location> findCrossLanguageImplementations(String originPluginId, String symbolFqn, String memberName) {
                return List.of();
            }
        };

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.setCrossLanguageBridge(recordingBridge);
        engine.updateWorkspace(ctx);
        engine.openDocument(ktFile.toUri(), v1);

        // Prime cache via module stub generation
        List<VirtualJavaStub> initialStubs = engine.generateJavaStubsForModule(mod);
        assertTrue(initialStubs.stream().anyMatch(s -> "demo.Service".equals(s.fqn())
                && s.javaSource().contains("public int compute(int x)")),
                "Expected initial K2 Java stub for demo.Service");
        assertTrue(invalidations.isEmpty());

        // 1. Body-only edit -> must NOT trigger Java stub invalidation
        String v2BodyOnly = v1.replace("return x + 1", "return x * 2 + 10");
        engine.applyIncrementalChanges(ktFile.toUri(), List.of(new TextDocumentContentChangeEvent(v2BodyOnly)));
        assertTrue(invalidations.isEmpty(),
                "Body-only Kotlin edit must NOT invalidate Java stubs, but got: " + invalidations);

        // 2. Public signature edit -> MUST trigger Java stub invalidation for demo.Service
        String v3SigChange = v2BodyOnly.replace("fun compute(x: Int): Int", "fun compute(x: Int, factor: Long): Long");
        engine.applyIncrementalChanges(ktFile.toUri(), List.of(new TextDocumentContentChangeEvent(v3SigChange)));
        assertEquals(1, invalidations.size(), "Expected exactly 1 invalidation on signature change");
        assertTrue(invalidations.get(0).contains("demo.Service"),
                "Expected demo.Service in affectedFqns, got: " + invalidations.get(0));
    }

    @Test
    void dotCompletionAutoImportsWorkspaceAndJarMetadataExtensions(@TempDir Path tempDir) throws Exception {
        Path modRoot = tempDir.resolve("mod-ext");
        Path extDir = modRoot.resolve("src/main/kotlin/demo/ext");
        Path appDir = modRoot.resolve("src/main/kotlin/demo/app");
        Files.createDirectories(extDir);
        Files.createDirectories(appDir);

        Files.writeString(extDir.resolve("StringExtras.kt"), """
                package demo.ext

                fun String.exclaimLoudly(): String = uppercase() + "!!!"
                """);

        Path caller = appDir.resolve("Caller.kt");
        String callerSrc = """
                package demo.app

                fun run(title: String) {
                    val x = title.exclaim
                }
                """;
        Files.writeString(caller, callerSrc);

        // Locate real kotlin-stdlib JAR on classpath to verify @kotlin.Metadata JAR callable extraction too
        Path stdlibJar = Path.of(kotlin.Unit.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        DiskBackedSharedJarIndex isolatedJarIndex = new DiskBackedSharedJarIndex(tempDir.resolve("jar-cache"));

        ModuleInfo mod = module("mod-ext", modRoot);
        mod.setClasspath(List.of(stdlibJar.toString()));
        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "gradle");
        ctx.setModules(List.of(mod));

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.getGlobalIndex().setSharedJarIndex(isolatedJarIndex);
        engine.updateWorkspace(ctx);
        engine.getGlobalIndex().reindexSync(List.of(ctx));
        engine.openDocument(caller.toUri(), callerSrc);

        // 1. Verify @kotlin.Metadata extracted stdlib top-level & extension callables into SharedJarIndex
        List<SharedJarIndex.JarCallableEntry> stdlibCallables = isolatedJarIndex.getJarKotlinCallables(stdlibJar);
        assertFalse(stdlibCallables.isEmpty(), "Expected @kotlin.Metadata callables from kotlin-stdlib JAR");
        assertTrue(stdlibCallables.stream().anyMatch(c -> "kotlin.math.min".equals(c.fqn())),
                "Expected kotlin.math.min extracted from kotlin-stdlib @Metadata");
        assertTrue(stdlibCallables.stream().anyMatch(c -> c.isExtension() && "kotlin.CharSequence".equals(c.receiverTypeFqn())),
                "Expected CharSequence extension functions extracted from kotlin-stdlib @Metadata");

        // 2. Verify dot completion on `title.exclaim` surfaces unimported `demo.ext.exclaimLoudly` with auto-import edit
        int line = 3;
        int col = callerSrc.lines().skip(line).findFirst().orElseThrow().indexOf("exclaim") + "exclaim".length();
        List<CompletionItem> items = engine.complete(caller.toUri(), new Position(line, col));
        CompletionItem extItem = items.stream()
                .filter(ci -> "exclaimLoudly".equals(ci.getLabel()))
                .findFirst()
                .orElse(null);
        assertNotNull(extItem, "Expected unimported extension 'exclaimLoudly' in dot completion, got: "
                + items.stream().map(CompletionItem::getLabel).toList());
        assertNotNull(extItem.getAdditionalTextEdits(), "Expected auto-import additionalTextEdits for exclaimLoudly");
        assertTrue(extItem.getAdditionalTextEdits().stream().anyMatch(e -> e.getNewText().contains("import demo.ext.exclaimLoudly")),
                "Expected `import demo.ext.exclaimLoudly` edit, got: " + extItem.getAdditionalTextEdits());
    }

    @Test
    void doesNotFlashRedErrorsBeforeOwningProjectWorkspaceArrivesInMultiProjectWorkspace(@TempDir Path tempDir) throws Exception {
        Path otherRoot = tempDir.resolve("other-synced-project");
        Files.createDirectories(otherRoot.resolve("src/main/kotlin"));
        Files.writeString(otherRoot.resolve("build.gradle.kts"), "plugins { kotlin(\"jvm\") apply false }\n");

        Path pendingRoot = tempDir.resolve("pending-gradle-project");
        Path pendingKt = pendingRoot.resolve("src/main/kotlin/demo/PendingService.kt");
        Files.createDirectories(pendingKt.getParent());
        Files.writeString(pendingRoot.resolve("settings.gradle.kts"), "rootProject.name = \"pending-gradle-project\"\n");
        Files.writeString(pendingRoot.resolve("build.gradle.kts"), "plugins { kotlin(\"jvm\") apply false }\n");
        String pendingSrc = """
                package demo

                import external.lib.ExternalHelper

                fun useHelper(): ExternalHelper = ExternalHelper()
                """;
        Files.writeString(pendingKt, pendingSrc);

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.openDocument(pendingKt.toUri(), pendingSrc);

        // Even after another project finishes syncing and publishes its WorkspaceContext,
        // a file inside an unimported Gradle project must NOT fall back to standalone mode and report false errors.
        WorkspaceContext otherCtx = new WorkspaceContext(otherRoot.toString(), otherRoot.toString(), "gradle");
        otherCtx.getModules().add(module("other-synced-project", otherRoot));
        engine.updateWorkspace(otherCtx);

        List<Diagnostic> beforeOwnSync = engine.diagnose(pendingKt.toUri());
        assertTrue(beforeOwnSync.isEmpty(),
                "Expected no K2 semantic false errors before owning project workspace arrives, got: " + beforeOwnSync);

        // Once the owning project workspace with the dependency JAR arrives, K2 semantic diagnostics evaluate normally.
        Path srcDir = Files.createDirectories(tempDir.resolve("dep-src"));
        Path clsDir = Files.createDirectories(tempDir.resolve("dep-cls"));
        Path helperJava = srcDir.resolve("external/lib/ExternalHelper.java");
        Files.createDirectories(helperJava.getParent());
        Files.writeString(helperJava, "package external.lib; public class ExternalHelper {}");
        javax.tools.JavaCompiler javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, "-d", clsDir.toString(), helperJava.toString()));
        Path depJar = tempDir.resolve("dep-jar/external-lib.jar");
        Files.createDirectories(depJar.getParent());
        try (java.util.jar.JarOutputStream jos = new java.util.jar.JarOutputStream(Files.newOutputStream(depJar))) {
            jos.putNextEntry(new java.util.jar.JarEntry("external/lib/ExternalHelper.class"));
            jos.write(Files.readAllBytes(clsDir.resolve("external/lib/ExternalHelper.class")));
            jos.closeEntry();
        }
        ModuleInfo pendingMod = module("pending-gradle-project", pendingRoot);
        pendingMod.setClasspath(List.of(depJar.toString()));
        WorkspaceContext pendingCtx = new WorkspaceContext(pendingRoot.toString(), pendingRoot.toString(), "gradle");
        pendingCtx.getModules().add(pendingMod);
        engine.updateWorkspace(pendingCtx);

        List<Diagnostic> afterOwnSync = engine.diagnose(pendingKt.toUri());
        assertTrue(afterOwnSync.isEmpty(),
                "Expected clean K2 diagnostics once owning project workspace arrives, got: " + afterOwnSync);
    }

    @Test
    void gradleKtsAwaitingOrUnbackedSkipsCachingAndPlainKtsDoesNotBorrowScriptClasspath(@TempDir Path tempDir) throws Exception {
        Path fakeGradleJar = tempDir.resolve("fake-gradle-script-lib.jar");
        try (java.util.jar.JarOutputStream jos = new java.util.jar.JarOutputStream(Files.newOutputStream(fakeGradleJar))) {
            jos.putNextEntry(new java.util.jar.JarEntry("META-INF/MANIFEST.MF"));
            jos.write("Manifest-Version: 1.0\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jos.closeEntry();
        }

        Path buildKts = tempDir.resolve("build.gradle.kts");
        String buildSrc = "val answer = 42\n";
        Files.writeString(buildKts, buildSrc);

        Path plainKts = tempDir.resolve("helper.kts");
        String plainSrc = "val msg = \"hello\"\n";
        Files.writeString(plainKts, plainSrc);

        KotlinCompilerEngine engine = new KotlinCompilerEngine();
        engine.openDocument(buildKts.toUri(), buildSrc);
        engine.openDocument(plainKts.toUri(), plainSrc);

        // 1. Unimported build.gradle.kts must wait for owning workspace instead of caching a degraded K2 session.
        assertTrue(engine.collectK2InlayHints(buildKts.toUri()).isEmpty());
        assertFalse(engine.hasCachedAnalysis(buildKts.toUri()),
                "Unimported build.gradle.kts must not cache a degraded K2 script session");

        // 2. Imported Gradle workspace without valid Gradle script template JARs must also refuse fallback caching.
        WorkspaceContext ws = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "gradle");
        ws.setScriptClasspath(List.of(fakeGradleJar.toString()));
        engine.updateWorkspace(ws);

        assertTrue(engine.collectK2InlayHints(buildKts.toUri()).isEmpty());
        assertFalse(engine.hasCachedAnalysis(buildKts.toUri()),
                "build.gradle.kts without Gradle template classes must not fall back to ScriptTemplateWithArgs");

        // 3. Plain .kts inside a Gradle workspace must NOT borrow ws.getScriptClasspath().
        List<java.io.File> plainCp = engine.collectClasspath(ws, plainKts.toUri());
        assertTrue(plainCp.stream().noneMatch(f -> f.getAbsolutePath().equals(fakeGradleJar.toAbsolutePath().normalize().toString())),
                "Plain .kts must not borrow Gradle scriptClasspath, got: " + plainCp);
    }

    private static ModuleInfo module(String name, Path root) {
        ModuleInfo module = new ModuleInfo(name, root.toString());
        module.setSourceRoots(List.of(root.resolve("src/main/kotlin").toString()));
        module.setLanguages(List.of("kotlin"));
        return module;
    }

    /**
     * Mirrors {@code MavenProjectImporter}: a reactor sibling keeps its real coordinates and has no
     * classpath entry.
     */
    private static ModuleInfo mavenModule(String name, Path root, ModuleInfo... reactorDependencies) {
        ModuleInfo module = module(name, root);
        module.setGroupId("com.example.reactor");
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

    private static String textAt(String source, Range range) {
        String[] lines = source.split("\n", -1);
        String line = lines[range.getStart().getLine()];
        return line.substring(range.getStart().getCharacter(), range.getEnd().getCharacter());
    }
}
