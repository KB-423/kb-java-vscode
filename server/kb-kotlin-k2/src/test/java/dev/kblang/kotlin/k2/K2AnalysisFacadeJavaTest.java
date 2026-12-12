package dev.kblang.kotlin.k2;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java test verifying {@link K2AnalysisFacade} without any Kotlin boilerplate at call sites.
 */
class K2AnalysisFacadeJavaTest {

    private static Path stdlibJar() throws Exception {
        return Path.of(kotlin.Pair.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static Path jdkHome() {
        return Path.of(System.getProperty("java.home"));
    }

    @Test
    void pureJavaCallerExercisesDiagnosticsResolutionHoverAndScopeCompletion(@TempDir Path tempDir) throws Exception {
        Path coreJava = tempDir.resolve("mod-core/src/main/java");
        Path mixedJava = tempDir.resolve("mod-mixed/src/main/java");
        Path mixedKt = tempDir.resolve("mod-mixed/src/main/kotlin");
        Files.createDirectories(coreJava.resolve("demo/core"));
        Files.createDirectories(mixedJava.resolve("demo/mixed"));
        Files.createDirectories(mixedKt.resolve("demo/mixed"));

        Path coreUtilFile = coreJava.resolve("demo/core/CoreUtil.java");
        Files.writeString(coreUtilFile, """
                package demo.core;
                public final class CoreUtil {
                    public static String formatBadge(String label) { return "[" + label + "]"; }
                }
                """);

        Path mathHelperFile = mixedJava.resolve("demo/mixed/JavaMathHelper.java");
        Files.writeString(mathHelperFile, """
                package demo.mixed;
                public final class JavaMathHelper {
                    public static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
                    public static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }
                }
                """);

        Path validKtFile = mixedKt.resolve("demo/mixed/KotlinMathExt.kt");
        String validKtSource = """
                package demo.mixed

                import demo.core.CoreUtil
                import demo.mixed.JavaMathHelper.clamp
                import kotlin.math.max
                import kotlin.math.min

                fun clampScore(raw: Int, title: String): String {
                    val bounded = clamp(raw, 0, 100)
                    val lo = min(bounded, 100)
                    val hi = max(lo, 0)
                    val badge: String = CoreUtil.formatBadge(title)
                    return "$badge:$hi"
                }
                """;
        Files.writeString(validKtFile, validKtSource);

        Path brokenKtFile = mixedKt.resolve("demo/mixed/Broken.kt");
        Files.writeString(brokenKtFile, """
                package demo.mixed

                fun bad(): Int {
                    val x: MissingType = TODO()
                    return "not-an-int"
                }
                """);

        K2WorkspaceSpec spec = new K2WorkspaceSpec(
                jdkHome(),
                List.of(
                        new K2ModuleSpec("mod-core", List.of(coreJava), List.of(), List.of()),
                        new K2ModuleSpec("mod-mixed", List.of(mixedJava, mixedKt), List.of(stdlibJar()), List.of("mod-core"))
                ),
                List.of()
        );

        try (K2AnalysisFacade facade = K2AnalysisFacade.create(spec)) {
            // 1. Diagnostics: valid file has 0 errors, broken file reports errors with readable messages
            List<K2Diagnostic> validErrors = facade.collectDiagnostics(validKtFile).stream()
                    .filter(d -> "ERROR".equals(d.severity()))
                    .toList();
            assertEquals(List.of(), validErrors, "Expected 0 errors in valid mixed Kotlin file");

            List<K2Diagnostic> brokenErrors = facade.collectDiagnostics(brokenKtFile).stream()
                    .filter(d -> "ERROR".equals(d.severity()))
                    .toList();
            assertFalse(brokenErrors.isEmpty(), "Expected errors in Broken.kt");
            assertTrue(brokenErrors.stream().anyMatch(d -> d.message().contains("MissingType")),
                    "Expected human-readable diagnostic mentioning MissingType, got: " + brokenErrors);

            // 2. Multi-target resolution on `import kotlin.math.min`
            int minImportOffset = validKtSource.indexOf("import kotlin.math.min") + "import kotlin.math.".length() + 1;
            List<K2ResolvedSymbol> minSymbols = facade.resolveSymbolsAt(validKtFile, minImportOffset);
            assertTrue(minSymbols.size() >= 4, "Expected >=4 overloaded min symbols, got: " + minSymbols);
            assertTrue(minSymbols.stream().allMatch(s -> "min".equals(s.name())));

            // 3. Uncompiled Java call `clamp(raw, 0, 100)` resolves to JavaMathHelper.java
            int clampOffset = validKtSource.indexOf("clamp(raw") + 1;
            List<K2ResolvedSymbol> clampSymbols = facade.resolveSymbolsAt(validKtFile, clampOffset);
            assertEquals(1, clampSymbols.size());
            assertTrue(clampSymbols.get(0).javaSource());
            assertEquals(mathHelperFile.toAbsolutePath().normalize(), clampSymbols.get(0).targetFile());

            // 4. Cross-module Java call `CoreUtil.formatBadge(title)` resolves to CoreUtil.java
            int badgeOffset = validKtSource.indexOf("formatBadge(title)") + 1;
            List<K2ResolvedSymbol> badgeSymbols = facade.resolveSymbolsAt(validKtFile, badgeOffset);
            assertEquals(1, badgeSymbols.size());
            assertTrue(badgeSymbols.get(0).javaSource());
            assertEquals(coreUtilFile.toAbsolutePath().normalize(), badgeSymbols.get(0).targetFile());

            // 5. Hover on overloaded `min` import & distinct ranges for two `String` occurrences
            Optional<K2HoverInfo> minHover = facade.hoverAt(validKtFile, minImportOffset);
            assertTrue(minHover.isPresent());
            assertTrue(minHover.get().signatures().size() >= 4);

            int firstString = validKtSource.indexOf("String");
            int secondString = validKtSource.indexOf("String", firstString + 6);
            K2HoverInfo h1 = facade.hoverAt(validKtFile, firstString + 1).orElseThrow();
            K2HoverInfo h2 = facade.hoverAt(validKtFile, secondString + 1).orElseThrow();
            assertNotEquals(h1.startOffset(), h2.startOffset(), "Two String hovers must have distinct ranges");

            // 6. Scope-based completion candidates inside `clampScore`
            int bodyOffset = validKtSource.indexOf("val hi = max") + 10;
            List<K2ScopeCandidate> candidates = facade.collectScopeCandidates(validKtFile, bodyOffset, "");
            assertTrue(candidates.stream().anyMatch(c -> "bounded".equals(c.name())),
                    "Expected local variable 'bounded' in scope, got: " + candidates);
            assertTrue(candidates.stream().anyMatch(c -> "raw".equals(c.name())),
                    "Expected parameter 'raw' in scope");
            assertTrue(candidates.stream().anyMatch(c -> "min".equals(c.name())),
                    "Expected imported 'min' in scope");

            // 7. Unsaved in-memory edits (analyzeCopy) reflect immediately without touching disk
            String unsavedBroken = validKtSource.replace("val lo = min(bounded, 100)", "val lo: String = 12345");
            List<K2Diagnostic> unsavedErrors = facade.collectDiagnostics(validKtFile, unsavedBroken).stream()
                    .filter(d -> "ERROR".equals(d.severity()))
                    .toList();
            assertFalse(unsavedErrors.isEmpty(), "Expected K2 error on unsaved type mismatch");

            // 8. Dummy-identifier `.` member completion on Kotlin instance (`title.`) and Java static class (`CoreUtil.`)
            String unsavedDotInstance = validKtSource.replace(
                    "return \"$badge:$hi\"",
                    "val n = title.\n    return \"$badge:$hi\""
            );
            int instanceDotOffset = unsavedDotInstance.indexOf("title.") + "title.".length();
            List<K2ScopeCandidate> strMembers = facade.collectMemberCandidates(validKtFile, unsavedDotInstance, instanceDotOffset, "len");
            assertTrue(strMembers.stream().anyMatch(c -> "length".equals(c.name())),
                    "Expected String.length in K2 member completion, got: " + strMembers);

            String unsavedDotJavaStatic = validKtSource.replace(
                    "CoreUtil.formatBadge(title)",
                    "CoreUtil."
            );
            int javaDotOffset = unsavedDotJavaStatic.indexOf("CoreUtil.") + "CoreUtil.".length();
            List<K2ScopeCandidate> javaStaticMembers = facade.collectMemberCandidates(validKtFile, unsavedDotJavaStatic, javaDotOffset, "for");
            assertTrue(javaStaticMembers.stream().anyMatch(c -> "formatBadge".equals(c.name())),
                    "Expected Java CoreUtil.formatBadge in K2 static member completion, got: " + javaStaticMembers);

            // 9. Semantic tokens include package/function/parameter/variable/class tokens
            List<K2SemanticToken> semTokens = facade.collectSemanticTokens(validKtFile, null);
            assertTrue(semTokens.size() >= 10, "Expected rich K2 semantic tokens, got: " + semTokens.size());
            assertTrue(semTokens.stream().anyMatch(t -> t.tokenType() == 5), "Expected function semantic token");
            assertTrue(semTokens.stream().anyMatch(t -> t.tokenType() == 8), "Expected parameter semantic token");

            // 10. Signature help inside `min(bounded, 100)` reports activeParameter = 1 on second arg
            int minSecondArgOffset = validKtSource.indexOf("min(bounded, 100)") + "min(bounded, ".length();
            Optional<K2SignatureHelp> sigHelp = facade.signatureHelpAt(validKtFile, null, minSecondArgOffset);
            assertTrue(sigHelp.isPresent(), "Expected K2 signature help for min(...)");
            assertEquals(1, sigHelp.get().activeParameter());
            assertTrue(sigHelp.get().signatures().stream().anyMatch(s -> s.label().startsWith("min(")));

            // 11. Inlay hints include inferred type `: Int` for `val bounded = clamp(...)`
            List<K2InlayHint> inlayHints = facade.collectInlayHints(validKtFile, null);
            assertTrue(inlayHints.stream().anyMatch(h -> "TYPE".equals(h.kind()) && h.label().contains("Int")),
                    "Expected inferred `: Int` K2 type inlay hint, got: " + inlayHints);

            // 12. Document highlights, references, typeDefinition, and prepareRename on local `bounded`
            int boundedDeclOffset = validKtSource.indexOf("val bounded") + "val ".length() + 1;
            List<K2TextSpan> highlights = facade.documentHighlightsAt(validKtFile, null, boundedDeclOffset);
            assertEquals(2, highlights.size(), "Expected declaration + usage highlight for 'bounded', got: " + highlights);
            assertTrue(highlights.stream().anyMatch(K2TextSpan::writeAccess));

            List<K2TextSpan> refs = facade.findReferencesAt(validKtFile, null, boundedDeclOffset, true);
            assertEquals(2, refs.size(), "Expected 2 references (decl + read) for 'bounded', got: " + refs);

            Optional<K2ResolvedSymbol> typeDef = facade.typeDefinitionAt(validKtFile, null, boundedDeclOffset);
            assertTrue(typeDef.isPresent(), "Expected K2 typeDefinition for 'bounded'");
            assertEquals("Int", typeDef.get().name());

            Optional<K2TextSpan> prepRename = facade.prepareRenameAt(validKtFile, null, boundedDeclOffset);
            assertTrue(prepRename.isPresent(), "Expected K2 prepareRename span for 'bounded'");
            assertEquals("bounded".length(), prepRename.get().endOffset() - prepRename.get().startOffset());
        }
    }

    @Test
    void workspaceContextBuilderEnforcesModuleAndScopeIsolation(@TempDir Path tempDir) throws Exception {
        Path coreKt = tempDir.resolve("mod-core/src/main/kotlin");
        Path appMainKt = tempDir.resolve("mod-app/src/main/kotlin");
        Path appTestKt = tempDir.resolve("mod-app/src/test/kotlin");
        Path isolatedKt = tempDir.resolve("mod-isolated/src/main/kotlin");
        Files.createDirectories(coreKt.resolve("demo/core"));
        Files.createDirectories(appMainKt.resolve("demo/app"));
        Files.createDirectories(appTestKt.resolve("demo/app"));
        Files.createDirectories(isolatedKt.resolve("demo/isolated"));

        Files.writeString(coreKt.resolve("demo/core/CoreApi.kt"), "package demo.core\nfun corePing(): String = \"ok\"\n");
        Files.writeString(isolatedKt.resolve("demo/isolated/Secret.kt"), "package demo.isolated\nfun secret(): String = \"nope\"\n");
        Path testHelper = appTestKt.resolve("demo/app/TestOnly.kt");
        Files.writeString(testHelper, "package demo.app\nimport demo.core.corePing\nfun testOnly(): String = corePing()\n");
        Path appMain = appMainKt.resolve("demo/app/AppMain.kt");
        String mainTryingIllegalRefs = """
                package demo.app
                import demo.core.corePing
                import demo.isolated.secret
                fun runApp(): String = corePing() + secret() + testOnly()
                """;
        Files.writeString(appMain, mainTryingIllegalRefs);

        ModuleInfo modCore = new ModuleInfo("mod-core", tempDir.resolve("mod-core").toString());
        modCore.setSourceRoots(List.of(coreKt.toString()));
        modCore.setLanguages(List.of("kotlin"));

        ModuleInfo modApp = new ModuleInfo("mod-app", tempDir.resolve("mod-app").toString());
        modApp.setSourceRoots(List.of(appMainKt.toString()));
        modApp.setTestSourceRoots(List.of(appTestKt.toString()));
        modApp.setLanguages(List.of("kotlin"));
        modApp.getDependencies().add(new DependencyInfo("project", "mod-core", "1.0.0", "compile", null, null));

        ModuleInfo modIsolated = new ModuleInfo("mod-isolated", tempDir.resolve("mod-isolated").toString());
        modIsolated.setSourceRoots(List.of(isolatedKt.toString()));
        modIsolated.setLanguages(List.of("kotlin"));

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "gradle");
        ctx.setModules(List.of(modCore, modApp, modIsolated));

        K2WorkspaceSpec spec = K2WorkspaceSpecBuilder.fromWorkspaceContext(ctx, jdkHome(), List.of(stdlibJar()));
        try (K2AnalysisFacade facade = K2AnalysisFacade.create(spec)) {
            // Test module sees main + mod-core -> 0 errors
            List<K2Diagnostic> testErrors = facade.collectDiagnostics(testHelper).stream()
                    .filter(d -> "ERROR".equals(d.severity()))
                    .toList();
            assertEquals(List.of(), testErrors, "Test source must resolve mod-core cleanly: " + testErrors);

            // Main module MUST reject unrelated sibling `secret` (A3) and `testOnly` from test scope (A2)
            List<K2Diagnostic> mainErrors = facade.collectDiagnostics(appMain).stream()
                    .filter(d -> "ERROR".equals(d.severity()))
                    .toList();
            assertTrue(mainErrors.stream().anyMatch(d -> d.message().contains("isolated") || d.message().contains("secret")),
                    "A3: main must NOT see unrelated sibling mod-isolated, got: " + mainErrors);
            assertTrue(mainErrors.stream().anyMatch(d -> d.message().contains("testOnly")),
                    "A2: main must NOT see test scope symbol testOnly, got: " + mainErrors);
        }
    }

    @Test
    void pureJavaCallerAnalyzesGradleKtsScript(@TempDir Path tempDir) throws Exception {
        Path script = tempDir.resolve("build.gradle.kts");
        String src = """
                import kotlin.math.max

                val release = max(17, 21)
                """;
        Files.writeString(script, src);

        K2WorkspaceSpec spec = new K2WorkspaceSpec(
                jdkHome(),
                List.of(),
                List.of(new K2ScriptSpec(script, List.of(stdlibJar())))
        );

        try (K2AnalysisFacade facade = K2AnalysisFacade.create(spec)) {
            List<K2Diagnostic> errors = facade.collectDiagnostics(script).stream()
                    .filter(d -> "ERROR".equals(d.severity()))
                    .toList();
            assertEquals(List.of(), errors, "Expected 0 errors in build.gradle.kts");

            int maxOffset = src.indexOf("import kotlin.math.max") + "import kotlin.math.".length() + 1;
            List<K2ResolvedSymbol> maxSymbols = facade.resolveSymbolsAt(script, maxOffset);
            assertTrue(maxSymbols.size() >= 4, "Expected overloaded max symbols in .gradle.kts, got: " + maxSymbols);
        }
    }

    @Test
    void semanticOrganizeImportsPreservesOperatorsExtensionsDelegatesAndRemovesUnused(@TempDir Path tempDir) throws Exception {
        Path srcRoot = tempDir.resolve("src/main/kotlin");
        Files.createDirectories(srcRoot.resolve("demo/ops"));
        Files.createDirectories(srcRoot.resolve("demo/app"));

        Files.writeString(srcRoot.resolve("demo/ops/Ops.kt"), """
                package demo.ops

                import kotlin.reflect.KProperty

                data class Vec(val x: Int)
                class Box(val v: String)

                operator fun Vec.plus(other: Vec): Vec = Vec(x + other.x)
                operator fun Box.getValue(thisRef: Any?, prop: KProperty<*>): String = v
                fun String.shout(): String = uppercase() + "!"
                """);

        Path consumer = srcRoot.resolve("demo/app/Consumer.kt");
        Files.writeString(consumer, """
                package demo.app

                import java.util.UUID
                import java.util.Date as UnusedDate
                import demo.ops.Vec as V
                import demo.ops.Box
                import demo.ops.plus
                import demo.ops.getValue
                import demo.ops.shout
                import kotlin.math.min
                import kotlin.math.max

                fun run(box: Box): String {
                    val sum = V(1) + V(2)
                    val label by box
                    val lo = min(sum.x, 10)
                    return "$label:$lo".shout()
                }
                """);

        K2WorkspaceSpec spec = new K2WorkspaceSpec(
                jdkHome(),
                List.of(new K2ModuleSpec("app", List.of(srcRoot), List.of(stdlibJar()), List.of())),
                List.of()
        );

        try (K2AnalysisFacade facade = K2AnalysisFacade.create(spec)) {
            K2OrganizeImportsResult result = facade.organizeImports(consumer, null).orElseThrow();
            List<String> kept = result.keptImports();
            assertEquals(
                    List.of(
                            "import demo.ops.Box",
                            "import demo.ops.Vec as V",
                            "import demo.ops.getValue",
                            "import demo.ops.plus",
                            "import demo.ops.shout",
                            "import kotlin.math.min"
                    ),
                    kept,
                    "Expected K2 Organize Imports to preserve operators/extensions/delegates/used-alias and drop unused imports"
            );
        }
    }

    @Test
    void unsavedJavaOverridesAreImmediatelyVisibleToKotlinAnalysis(@TempDir Path tempDir) throws Exception {
        Path javaRoot = tempDir.resolve("src/main/java");
        Path ktRoot = tempDir.resolve("src/main/kotlin");
        Files.createDirectories(javaRoot.resolve("demo"));
        Files.createDirectories(ktRoot.resolve("demo"));

        // Disk version of JavaUtil only has oldMethod()
        Path javaUtil = javaRoot.resolve("demo/JavaUtil.java");
        Files.writeString(javaUtil, """
                package demo;
                public final class JavaUtil {
                    public static String oldMethod() { return "old"; }
                }
                """);

        // Brand-new unsaved Java class (does not exist on disk yet)
        Path unsavedNewJava = javaRoot.resolve("demo/BrandNewJava.java");
        String brandNewJavaContent = """
                package demo;
                public final class BrandNewJava {
                    public static int magicNumber() { return 42; }
                }
                """;

        // Unsaved modified JavaUtil adds liveMethod(String)
        String unsavedJavaUtilContent = """
                package demo;
                public final class JavaUtil {
                    public static String oldMethod() { return "old"; }
                    public static String liveMethod(String name) { return "live:" + name; }
                }
                """;

        Path ktCaller = ktRoot.resolve("demo/Caller.kt");
        String ktSrc = """
                package demo

                fun callUnsavedJava(): String {
                    val a = JavaUtil.liveMethod("ok")
                    val b = BrandNewJava.magicNumber()
                    return "$a:$b"
                }
                """;
        Files.writeString(ktCaller, ktSrc);

        K2WorkspaceSpec spec = new K2WorkspaceSpec(
                jdkHome(),
                List.of(new K2ModuleSpec("app", List.of(javaRoot, ktRoot), List.of(stdlibJar()), List.of())),
                List.of(),
                Map.of(
                        javaUtil, unsavedJavaUtilContent,
                        unsavedNewJava, brandNewJavaContent
                )
        );

        try (K2AnalysisFacade facade = K2AnalysisFacade.create(spec)) {
            List<K2Diagnostic> errors = facade.collectDiagnostics(ktCaller).stream()
                    .filter(d -> "ERROR".equals(d.severity()))
                    .toList();
            assertEquals(List.of(), errors, "Expected 0 errors when calling unsaved Java methods, got: " + errors);

            int liveOffset = ktSrc.indexOf("liveMethod(") + 2;
            K2DefinitionResult def = facade.resolveDefinitionAt(ktCaller, null, liveOffset).orElseThrow();
            assertFalse(def.symbols().isEmpty());
            assertTrue(def.symbols().get(0).javaSource());
            assertEquals(javaUtil.toAbsolutePath().normalize(), def.symbols().get(0).targetFile());

            int dotOffset = ktSrc.indexOf("JavaUtil.liveMethod") + "JavaUtil.".length();
            String dotUnsaved = ktSrc.replace("JavaUtil.liveMethod(\"ok\")", "JavaUtil.");
            List<K2ScopeCandidate> members = facade.collectMemberCandidates(ktCaller, dotUnsaved, dotOffset, "live");
            assertTrue(members.stream().anyMatch(c -> "liveMethod".equals(c.name())),
                    "Expected unsaved Java method 'liveMethod' in K2 member completion, got: " + members);
        }
    }

    @Test
    void exportJavaStubsAndResolveDotReceiverTypes(@TempDir Path tempDir) throws Exception {
        Path ktRoot = tempDir.resolve("src/main/kotlin");
        Files.createDirectories(ktRoot.resolve("demo/stub"));

        Path ktFile = ktRoot.resolve("demo/stub/Greeter.kt");
        String srcV1 = """
                package demo.stub

                class Greeter(val prefix: String) {
                    fun format(name: String): String {
                        return "$prefix:$name"
                    }

                    companion object {
                        @JvmStatic
                        fun defaultGreeter(): Greeter = Greeter("hi")
                    }
                }

                object SingletonTag {
                    fun tag(): String = "v1"
                }

                fun topHelper(x: Int): Int = x + 1
                """;
        Files.writeString(ktFile, srcV1);

        K2WorkspaceSpec spec = new K2WorkspaceSpec(
                jdkHome(),
                List.of(new K2ModuleSpec("app", List.of(ktRoot), List.of(stdlibJar()), List.of())),
                List.of()
        );

        try (K2AnalysisFacade facade = K2AnalysisFacade.create(spec)) {
            List<K2JavaStub> stubsV1 = facade.exportJavaStubs(ktFile, null);
            assertTrue(stubsV1.stream().anyMatch(s -> "demo.stub.Greeter".equals(s.fqn())
                    && s.javaSource().contains("public java.lang.String format(java.lang.String name)")
                    && s.javaSource().contains("public static demo.stub.Greeter defaultGreeter()")),
                    "Expected K2 Java stub for Greeter + @JvmStatic companion, got: " + stubsV1);
            assertTrue(stubsV1.stream().anyMatch(s -> "demo.stub.SingletonTag".equals(s.fqn())
                    && s.javaSource().contains("INSTANCE")),
                    "Expected K2 Java stub for object SingletonTag, got: " + stubsV1);
            assertTrue(stubsV1.stream().anyMatch(s -> "demo.stub.GreeterKt".equals(s.fqn())
                    && s.javaSource().contains("public static int topHelper(int x)")),
                    "Expected K2 Java stub for top-level facade GreeterKt, got: " + stubsV1);

            // Body-only edit must produce identical Java stub sources
            String srcBodyOnly = srcV1.replace("return \"$prefix:$name\"", "return \"[$prefix] $name\"");
            List<K2JavaStub> stubsBodyOnly = facade.exportJavaStubs(ktFile, srcBodyOnly);
            assertEquals(
                    stubsV1.stream().map(K2JavaStub::javaSource).toList(),
                    stubsBodyOnly.stream().map(K2JavaStub::javaSource).toList(),
                    "Body-only edit must not change exported Java stub signatures"
            );

            // Signature edit must change exported Java stub source
            String srcSigChanged = srcV1.replace("fun topHelper(x: Int): Int = x + 1", "fun topHelper(x: Int, y: Int): Long = (x + y).toLong()");
            List<K2JavaStub> stubsSigChanged = facade.exportJavaStubs(ktFile, srcSigChanged);
            assertTrue(stubsSigChanged.stream().anyMatch(s -> "demo.stub.GreeterKt".equals(s.fqn())
                    && s.javaSource().contains("public static long topHelper(int x, int y)")),
                    "Signature edit must update exported Java stub");

            // Dot receiver types on `prefix.` include kotlin.String and kotlin.CharSequence
            String dotSrc = srcV1.replace("return \"$prefix:$name\"", "val x = prefix.\nreturn x.toString()");
            int dotOffset = dotSrc.indexOf("prefix.") + "prefix.".length();
            java.util.Set<String> receivers = facade.resolveDotReceiverTypes(ktFile, dotSrc, dotOffset);
            assertTrue(receivers.contains("kotlin.String"), "Expected kotlin.String in receiver types, got: " + receivers);
            assertTrue(receivers.contains("kotlin.CharSequence"), "Expected supertype kotlin.CharSequence in receiver types, got: " + receivers);
        }
    }

    @Test
    void resolvesKotlinBuiltinTypesAndMembersViaJavaToKotlinClassMap(@TempDir Path tempDir) throws Exception {
        Path ktRoot = tempDir.resolve("src/main/kotlin");
        Files.createDirectories(ktRoot.resolve("demo/builtins"));

        Path ktFile = ktRoot.resolve("demo/builtins/BuiltinNav.kt");
        String src = """
                package demo.builtins

                fun exerciseBuiltins(
                    result: MutableList<String>,
                    map: MutableMap<String, Int>,
                    entry: Map.Entry<String, Int>,
                    text: String
                ) {
                    result.add("hello")
                    map.put("k", 1)
                    val len = text.length
                    val list = ArrayList<String>()
                    list.add(entry.key)
                    val set = java.util.HashSet<String>()
                    set.add(text)
                    println(len)
                }
                """;
        Files.writeString(ktFile, src);

        K2WorkspaceSpec spec = new K2WorkspaceSpec(
                jdkHome(),
                List.of(new K2ModuleSpec("app", List.of(ktRoot), List.of(stdlibJar()), List.of())),
                List.of()
        );

        try (K2AnalysisFacade facade = K2AnalysisFacade.create(spec)) {
            // 1. MutableList.add(...) -> java.util.List or java.util.Collection in JRT
            int addOffset = src.indexOf("result.add(") + "result.".length() + 1;
            K2DefinitionResult addDef = facade.resolveDefinitionAt(ktFile, null, addOffset).orElseThrow();
            assertFalse(addDef.symbols().isEmpty());
            String addUri = addDef.symbols().get(0).jarEntryUri();
            assertNotNull(addUri, "Expected JRT jarEntryUri for MutableList.add");
            assertTrue(
                    "kb-kt-jar://jrt/java.base/java/util/List.class".equals(addUri)
                            || "kb-kt-jar://jrt/java.base/java/util/Collection.class".equals(addUri),
                    "Expected java.util.List or Collection JRT URI for MutableList.add, got: " + addUri
            );

            // 2. MutableList type -> java.util.List
            int listTypeOffset = src.indexOf("MutableList<") + 2;
            K2DefinitionResult listTypeDef = facade.resolveDefinitionAt(ktFile, null, listTypeOffset).orElseThrow();
            assertEquals(
                    "kb-kt-jar://jrt/java.base/java/util/List.class",
                    listTypeDef.symbols().get(0).jarEntryUri()
            );

            // 3. MutableMap.put(...) -> java.util.Map
            int putOffset = src.indexOf("map.put(") + "map.".length() + 1;
            K2DefinitionResult putDef = facade.resolveDefinitionAt(ktFile, null, putOffset).orElseThrow();
            assertEquals(
                    "kb-kt-jar://jrt/java.base/java/util/Map.class",
                    putDef.symbols().get(0).jarEntryUri()
            );

            // 4. Nested built-in Map.Entry -> java/util/Map$Entry.class
            int entryOffset = src.indexOf("Map.Entry<") + "Map.".length() + 1;
            K2DefinitionResult entryDef = facade.resolveDefinitionAt(ktFile, null, entryOffset).orElseThrow();
            assertEquals(
                    "kb-kt-jar://jrt/java.base/java/util/Map$Entry.class",
                    entryDef.symbols().get(0).jarEntryUri()
            );

            // 5. String type -> java.lang.String
            int strOffset = src.indexOf("text: String") + "text: ".length() + 2;
            K2DefinitionResult strDef = facade.resolveDefinitionAt(ktFile, null, strOffset).orElseThrow();
            assertEquals(
                    "kb-kt-jar://jrt/java.base/java/lang/String.class",
                    strDef.symbols().get(0).jarEntryUri()
            );

            // 6. Typealias ArrayList -> java.util.ArrayList
            int arrayListOffset = src.indexOf("ArrayList<") + 2;
            K2DefinitionResult arrayListDef = facade.resolveDefinitionAt(ktFile, null, arrayListOffset).orElseThrow();
            assertEquals(
                    "kb-kt-jar://jrt/java.base/java/util/ArrayList.class",
                    arrayListDef.symbols().get(0).jarEntryUri(),
                    "Unexpected ArrayList symbol: " + arrayListDef.symbols().get(0)
            );

            // 7. Direct JDK class java.util.HashSet -> JRT URI (never raw `!/modules/...`)
            int hashSetOffset = src.indexOf("HashSet<") + 2;
            K2DefinitionResult hashSetDef = facade.resolveDefinitionAt(ktFile, null, hashSetOffset).orElseThrow();
            assertEquals(
                    "kb-kt-jar://jrt/java.base/java/util/HashSet.class",
                    hashSetDef.symbols().get(0).jarEntryUri(),
                    "Expected JRT URI without raw !/modules/, got: " + hashSetDef.symbols().get(0)
            );
        }
    }
}
