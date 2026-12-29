package dev.kblang.semantic;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.ResolveJarEntryParams;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensParams;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class SemanticTokensAndPerformanceTest {

    private record DecodedToken(int line, int col, int length, String type, int modifiers) {
    }

    private static List<DecodedToken> decodeTokens(SemanticTokens tokens) {
        List<Integer> data = tokens.getData();
        List<String> types = SemanticTokensCollector.legend().getTokenTypes();
        List<DecodedToken> result = new ArrayList<>();
        int line = 0;
        int col = 0;
        for (int i = 0; i + 4 < data.size(); i += 5) {
            int dl = data.get(i);
            int dc = data.get(i + 1);
            int len = data.get(i + 2);
            int typeIdx = data.get(i + 3);
            int mods = data.get(i + 4);
            line += dl;
            col = dl == 0 ? col + dc : dc;
            String typeName = typeIdx >= 0 && typeIdx < types.size() ? types.get(typeIdx) : "unknown";
            result.add(new DecodedToken(line, col, len, typeName, mods));
        }
        return result;
    }

    private static DecodedToken findToken(List<DecodedToken> tokens, String[] lines, int lineIdx, String text) {
        int col = lines[lineIdx].indexOf(text);
        assertTrue(col >= 0, "Text '" + text + "' not found on line " + lineIdx + ": " + lines[lineIdx]);
        return tokens.stream()
                .filter(t -> t.line() == lineIdx && t.col() == col && t.length() == text.length())
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "No semantic token for '" + text + "' at " + lineIdx + ":" + col + ". Tokens on line: "
                                + tokens.stream().filter(t -> t.line() == lineIdx).toList()));
    }

    @Test
    void annotationImportAndStaticImportsReceiveCorrectSemanticTokensAndNavigation(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("proj");
        Path annoDir = projectRoot.resolve("src/main/java/com/demo/anno");
        Path demoDir = projectRoot.resolve("src/main/java/com/demo");
        Files.createDirectories(annoDir);
        Files.createDirectories(demoDir);

        Files.writeString(annoDir.resolve("MyAnno.java"), """
                package com.demo.anno;
                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface MyAnno {}
                """);

        Path constantsFile = demoDir.resolve("Constants.java");
        Files.writeString(constantsFile, """
                package com.demo;
                public class Constants {
                    public static final String API_KEY = "secret";
                    public static int calc() {
                        return 42;
                    }
                    public enum Mode {
                        FAST, SLOW
                    }
                }
                """);

        Path usageFile = demoDir.resolve("Usage.java");
        String usageSource = """
                package com.demo;
                import com.demo.anno.MyAnno;
                import static com.demo.Constants.API_KEY;
                import static com.demo.Constants.calc;
                import static com.demo.Constants.Mode.FAST;
                @MyAnno
                public class Usage {
                    String k = API_KEY;
                    int v = calc();
                    Object m = FAST;
                }
                """;
        Files.writeString(usageFile, usageSource);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("proj", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        JavaCompilerEngine engine = server.getCompilerEngine();
        URI usageUri = usageFile.toUri();
        List<DecodedToken> tokens = decodeTokens(engine.semanticTokensFull(usageUri));
        String[] lines = usageSource.split("\n", -1);

        // 1. Legend uses "annotation" (not "decorator")
        assertTrue(SemanticTokensCollector.legend().getTokenTypes().contains("annotation"));
        assertFalse(SemanticTokensCollector.legend().getTokenTypes().contains("decorator"));

        // 2. import com.demo.anno.MyAnno; and @MyAnno both emit "annotation"
        DecodedToken importAnno = findToken(tokens, lines, 1, "MyAnno");
        assertEquals("annotation", importAnno.type());
        DecodedToken useAnno = findToken(tokens, lines, 5, "MyAnno");
        assertEquals("annotation", useAnno.type());

        // 3. import static constants, methods, and enum constants
        int modStatic = 1 << 1;
        int modReadonly = 1 << 2;

        DecodedToken importConst = findToken(tokens, lines, 2, "API_KEY");
        assertEquals("property", importConst.type());
        assertEquals(modStatic | modReadonly, importConst.modifiers());

        DecodedToken importOwner = findToken(tokens, lines, 2, "Constants");
        assertEquals("class", importOwner.type());

        DecodedToken importMethod = findToken(tokens, lines, 3, "calc");
        assertEquals("method", importMethod.type());
        assertEquals(modStatic, importMethod.modifiers());

        DecodedToken importEnumVal = findToken(tokens, lines, 4, "FAST");
        assertEquals("enumMember", importEnumVal.type());
        assertEquals(modStatic | modReadonly, importEnumVal.modifiers());

        // 4. Hover & Go to Definition on import static API_KEY
        int apiKeyCol = lines[2].indexOf("API_KEY") + 2;
        Hover hover = engine.hover(usageUri, new Position(2, apiKeyCol));
        assertNotNull(hover, "Expected hover on import static constant");
        assertTrue(hover.getContents().getRight().getValue().contains("API_KEY"));

        List<Location> defs = engine.goToDefinition(usageUri, new Position(2, apiKeyCol));
        assertFalse(defs.isEmpty(), "Expected definition for import static constant");
        assertTrue(defs.get(0).getUri().endsWith("Constants.java"));
        assertEquals(2, defs.get(0).getRange().getStart().getLine());

        server.shutdown();
    }

    @Test
    void hoverAndDefinitionAvoidEagerDecompilationAndUnmodifiedOpenDoesNotBumpRevision(@TempDir Path tempDir) throws Exception {
        // Build external JAR without -sources.jar
        Path libSrcDir = tempDir.resolve("lib-src/com/nosrc");
        Files.createDirectories(libSrcDir);
        Path libJava = libSrcDir.resolve("NoSources.java");
        Files.writeString(libJava, """
                package com.nosrc;
                public class NoSources {
                    public static int pad1() { return 1; }
                    public static int pad2() { return 2; }
                    public static String ping() {
                        return "pong";
                    }
                }
                """);

        Path libClassesDir = tempDir.resolve("lib-classes");
        Files.createDirectories(libClassesDir);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, "-d", libClassesDir.toString(), libJava.toString()));

        Path extJar = tempDir.resolve("nosrc-1.0.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(extJar))) {
            jos.putNextEntry(new JarEntry("com/nosrc/NoSources.class"));
            jos.write(Files.readAllBytes(libClassesDir.resolve("com/nosrc/NoSources.class")));
            jos.closeEntry();
        }

        Path projectRoot = tempDir.resolve("app");
        Path srcDir = projectRoot.resolve("src/main/java/app");
        Files.createDirectories(srcDir);
        Path mainFile = srcDir.resolve("Main.java");
        String mainSource = """
                package app;
                import com.nosrc.NoSources;
                public class Main {
                    void run() {
                        NoSources.ping();
                    }
                }
                """;
        Files.writeString(mainFile, mainSource);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("app", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        module.setClasspath(List.of(extJar.toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        JavaCompilerEngine engine = server.getCompilerEngine();
        URI mainUri = mainFile.toUri();
        int pingLine = 4;
        int pingCol = mainSource.split("\n", -1)[pingLine].indexOf("ping") + 2;

        // 1. Hover works without triggering Vineflower decompilation
        Hover hover = engine.hover(mainUri, new Position(pingLine, pingCol));
        assertNotNull(hover);
        assertTrue(hover.getContents().getRight().getValue().contains("ping"));

        // 2. First goToDefinition (e.g. Ctrl+Hover) does NOT decompile; returns kb-jar:// at 0:0
        List<Location> firstDefs = engine.goToDefinition(mainUri, new Position(pingLine, pingCol));
        assertFalse(firstDefs.isEmpty());
        String jarUri = firstDefs.get(0).getUri();
        assertTrue(jarUri.startsWith("kb-jar://"));
        assertEquals(0, firstDefs.get(0).getRange().getStart().getLine(),
                "Expected 0:0 before explicit decompilation so Ctrl+Hover stays instant");

        // 3. After explicit kb/resolveJarEntry (Ctrl+Click opens virtual doc), decompilation runs & caches
        ResolveJarEntryResult decompiled = server.resolveJarEntry(new ResolveJarEntryParams(jarUri)).get();
        assertTrue(decompiled.isDecompiled());
        assertEquals("vineflower", decompiled.getSourceOrigin());

        // 4. Subsequent goToDefinition hits cache and jumps to the exact ping() line
        List<Location> cachedDefs = engine.goToDefinition(mainUri, new Position(pingLine, pingCol));
        assertFalse(cachedDefs.isEmpty());
        assertTrue(cachedDefs.get(0).getRange().getStart().getLine() > 0,
                "Expected exact line after cached decompilation");

        // 5. Opening & closing unmodified document does not increment stateRevision
        long revBefore = engine.getStateRevision();
        engine.openDocument(mainUri, mainSource);
        assertEquals(revBefore, engine.getStateRevision(), "Opening unmodified file should not bump revision");
        engine.closeDocument(mainUri);
        assertEquals(revBefore, engine.getStateRevision(), "Closing unmodified file should not bump revision");

        engine.openDocument(mainUri, mainSource + "\n// edited\n");
        assertTrue(engine.getStateRevision() > revBefore, "Opening modified content should bump revision");

        server.shutdown();
    }

    @Test
    void inlayHintsOnlyShowForRealLiteralArgumentsAndNeverOnAnnotations(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("inlay");
        Path srcDir = projectRoot.resolve("src/main/java/demo");
        Files.createDirectories(srcDir);

        Path file = srcDir.resolve("Sample.java");
        String source = """
                package demo;
                @SuppressWarnings("unchecked")
                public class Sample {
                    void greet(String target, int times) {}
                    void run(String name) {
                        greet("world", 3);
                        greet(name, 1);
                    }
                }
                """;
        Files.writeString(file, source);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("inlay", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        List<InlayHint> hints = InlayHintProvider.provide(
                server.getCompilerEngine(), file.toUri(), new Range(new Position(0, 0), new Position(10, 0)));

        // Never emit hints on @SuppressWarnings line (line 1)
        assertTrue(hints.stream().noneMatch(h -> h.getPosition().getLine() == 1),
                "Annotations must never receive parameter inlay hints");
        // Line 5: greet("world", 3) -> target: and times:
        assertEquals(2, hints.stream().filter(h -> h.getPosition().getLine() == 5).count());
        // Line 6: greet(name, 1) -> only literal `1` gets `times:`, variable `name` does not
        List<InlayHint> line6 = hints.stream().filter(h -> h.getPosition().getLine() == 6).toList();
        assertEquals(1, line6.size());
        assertEquals("times:", line6.get(0).getLabel().getLeft());

        server.shutdown();
    }

    @Test
    void javaInlayHintsSupportClassLiteralsAllModeNoiseReductionAndKeepCronInNoneMode(@TempDir Path tempDir) throws Exception {
        // Build a real interface JAR with BOTH a default method (has LVT) and an abstract generic method (no LVT),
        // plus an attached -sources.jar, to verify lazy source-based parameter recovery without hardcoded fallbacks.
        Path ifaceSrcDir = tempDir.resolve("iface-src/demo/iface");
        Files.createDirectories(ifaceSrcDir);
        Path ifaceFile = ifaceSrcDir.resolve("Box.java");
        String ifaceSrc = """
                package demo.iface;
                public interface Box<E> {
                    boolean add(E element);
                    default int sizeHint(int base) {
                        return base + 1;
                    }
                }
                """;
        Files.writeString(ifaceFile, ifaceSrc);
        Path ifaceClassesDir = tempDir.resolve("iface-classes");
        Files.createDirectories(ifaceClassesDir);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, "-g", "-d", ifaceClassesDir.toString(), ifaceFile.toString()));

        Path boxJar = tempDir.resolve("box-1.0.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(boxJar))) {
            jos.putNextEntry(new JarEntry("demo/iface/Box.class"));
            jos.write(Files.readAllBytes(ifaceClassesDir.resolve("demo/iface/Box.class")));
            jos.closeEntry();
        }
        Path boxSourcesJar = tempDir.resolve("box-1.0-sources.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(boxSourcesJar))) {
            jos.putNextEntry(new JarEntry("demo/iface/Box.java"));
            jos.write(ifaceSrc.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jos.closeEntry();
        }

        Path projectRoot = tempDir.resolve("inlay-modes");
        Path srcDir = projectRoot.resolve("src/main/java/demo");
        Files.createDirectories(srcDir);

        Path file = srcDir.resolve("App.java");
        String source = """
                package demo;
                import demo.iface.Box;
                public class App {
                    static void launch(Class<?> primarySource, String[] args) {}
                    void setTitle(String title) {}
                    public static void main(String[] args) {
                        launch(App.class, args);
                        String[] extra = args;
                        launch(App.class, extra);
                        System.out.println("启动成功");
                        new App().setTitle("demo");
                        String cron = "0 */10 * * * *";
                        Box<String> box = e -> true;
                        String item = "hello";
                        box.add(item);
                    }
                }
                """;
        Files.writeString(file, source);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("inlay-modes", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        module.setClasspath(List.of(boxJar.toString()));
        module.setSourceJars(List.of(boxSourcesJar.toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        Range fullRange = new Range(new Position(0, 0), new Position(25, 0));
        int lineLaunchSame = 6;
        int lineLaunchExtra = 8;
        int linePrintln = 9;
        int lineSetter = 10;
        int lineCron = 11;
        int lineBoxAdd = 14;

        // 1. Default `literals` mode: App.class gets `primarySource:`, `println` & `setTitle` suppressed
        List<InlayHint> literalsHints = InlayHintProvider.provide(server.getCompilerEngine(), file.toUri(), fullRange);
        List<String> line5 = literalsHints.stream().filter(h -> h.getPosition().getLine() == lineLaunchSame)
                .map(h -> h.getLabel().getLeft()).toList();
        assertEquals(List.of("primarySource:"), line5, "Class literal should receive parameter hint in literals mode");
        List<String> line7 = literalsHints.stream().filter(h -> h.getPosition().getLine() == lineLaunchExtra)
                .map(h -> h.getLabel().getLeft()).toList();
        assertEquals(List.of("primarySource:"), line7, "Variable `extra` should not get hint in literals mode");
        assertTrue(literalsHints.stream().noneMatch(h -> h.getPosition().getLine() == linePrintln),
                "System.out.println(\"启动成功\") must not emit noisy `x:` hint in literals mode");
        assertTrue(literalsHints.stream().noneMatch(h -> h.getPosition().getLine() == lineSetter),
                "Single-arg setter setTitle(\"demo\") must be suppressed in literals mode");
        assertTrue(literalsHints.stream().anyMatch(h -> h.getPosition().getLine() == lineCron),
                "Cron hint should be emitted");

        // 2. `all` mode: `extra` gets `args:`, same-name `args` stays suppressed, and `Box.add(item)` resolves param name from -sources.jar
        assertTrue(server.getCompilerEngine().setInlayHintsParameterNames("all"));
        List<InlayHint> allHints = InlayHintProvider.provide(server.getCompilerEngine(), file.toUri(), fullRange);
        List<String> allLine5 = allHints.stream().filter(h -> h.getPosition().getLine() == lineLaunchSame)
                .map(h -> h.getLabel().getLeft()).toList();
        assertEquals(List.of("primarySource:"), allLine5, "Same-name variable `args` must stay suppressed in all mode");
        List<String> allLine7 = allHints.stream().filter(h -> h.getPosition().getLine() == lineLaunchExtra)
                .map(h -> h.getLabel().getLeft()).toList();
        assertEquals(List.of("primarySource:", "args:"), allLine7, "Distinct variable `extra` should get `args:` in all mode");
        List<String> allBoxAdd = allHints.stream().filter(h -> h.getPosition().getLine() == lineBoxAdd)
                .map(h -> h.getLabel().getLeft()).toList();
        assertEquals(List.of("element:"), allBoxAdd, "Generic interface abstract method Box.add(E element) must resolve `element:` from -sources.jar in all mode");

        // 3. `none` mode: no parameter hints, but Cron hint still present
        assertTrue(server.getCompilerEngine().setInlayHintsParameterNames("none"));
        List<InlayHint> noneHints = InlayHintProvider.provide(server.getCompilerEngine(), file.toUri(), fullRange);
        assertTrue(noneHints.stream().noneMatch(h -> h.getKind() == org.eclipse.lsp4j.InlayHintKind.Parameter),
                "No parameter hints should be emitted in none mode");
        assertTrue(noneHints.stream().anyMatch(h -> h.getPosition().getLine() == lineCron),
                "Cron inlay hint must still be preserved in none mode");

        server.shutdown();
    }

    @Test
    void virtualJarDocumentsSupportSemanticTokensHoverDefinitionAndOutline(@TempDir Path tempDir) throws Exception {
        Path libSrcDir = tempDir.resolve("lib-src/com/vdoc");
        Files.createDirectories(libSrcDir);
        Path libJava = libSrcDir.resolve("Greeter.java");
        Files.writeString(libJava, """
                package com.vdoc;
                public class Greeter {
                    public static String hello(String who) {
                        return "Hi " + who;
                    }
                }
                """);

        Path libClassesDir = tempDir.resolve("lib-classes");
        Files.createDirectories(libClassesDir);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, "-d", libClassesDir.toString(), libJava.toString()));

        Path extJar = tempDir.resolve("vdoc-1.0.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(extJar))) {
            jos.putNextEntry(new JarEntry("com/vdoc/Greeter.class"));
            jos.write(Files.readAllBytes(libClassesDir.resolve("com/vdoc/Greeter.class")));
            jos.closeEntry();
        }

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        String jarUri = JarSourceResolver.toJarUri(extJar, "com/vdoc/Greeter.class");
        ResolveJarEntryResult resolved = server.resolveJarEntry(new ResolveJarEntryParams(jarUri)).get();
        String content = resolved.getContent();

        var docService = server.getTextDocumentService();
        docService.didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(jarUri, "java", 1, content)));

        // 1. Semantic tokens are emitted for kb-jar://
        SemanticTokens semTokens = docService.semanticTokensFull(
                new SemanticTokensParams(new TextDocumentIdentifier(jarUri))).get();
        assertFalse(semTokens.getData().isEmpty(), "Expected semantic tokens for kb-jar:// class file");

        // 2. Document symbols (Outline) work for kb-jar://
        var symbols = docService.documentSymbol(
                new DocumentSymbolParams(new TextDocumentIdentifier(jarUri))).get();
        assertFalse(symbols.isEmpty(), "Expected outline symbols for kb-jar:// class file");

        // 3. Hover & Go to Definition on `String` inside the decompiled class work (jumping to JDK jrt)
        String[] lines = content.split("\n", -1);
        int stringLine = -1;
        int stringCol = -1;
        for (int i = 0; i < lines.length; i++) {
            int idx = lines[i].indexOf("String");
            if (idx >= 0) {
                stringLine = i;
                stringCol = idx + 2;
                break;
            }
        }
        assertTrue(stringLine >= 0, "Expected String in decompiled content");

        Hover hover = docService.hover(new HoverParams(
                new TextDocumentIdentifier(jarUri), new Position(stringLine, stringCol))).get();
        assertNotNull(hover, "Expected hover inside kb-jar:// class file");
        assertTrue(hover.getContents().getRight().getValue().contains("java.lang.String"));

        var defEither = docService.definition(new DefinitionParams(
                new TextDocumentIdentifier(jarUri), new Position(stringLine, stringCol))).get();
        assertTrue(defEither.isRight() && !defEither.getRight().isEmpty(),
                "Expected go-to-definition LocationLink from kb-jar:// to JDK String");
        assertEquals("kb-jar://jrt/java.base/java/lang/String.class", defEither.getRight().get(0).getTargetUri());
        assertNotNull(defEither.getRight().get(0).getOriginSelectionRange(),
                "Expected originSelectionRange on LocationLink");
        assertNotNull(hover.getRange(), "Expected exact token range on Hover");

        server.shutdown();
    }

    @Test
    void unresolvedSymbolsAreNotClassifiedAsStaticClassTokens(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("err-sym");
        Path srcDir = projectRoot.resolve("src/main/java/demo");
        Files.createDirectories(srcDir);

        Path file = srcDir.resolve("BrokenCall.java");
        String source = """
                package demo;
                public class BrokenCall {
                    void test(MissingType execution) {
                        execution.getVariable("x");
                    }
                }
                """;
        Files.writeString(file, source);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("err-sym", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        JavaCompilerEngine engine = server.getCompilerEngine();
        List<DecodedToken> tokens = decodeTokens(engine.semanticTokensFull(file.toUri()));
        String[] lines = source.split("\n", -1);
        int getVarCol = lines[3].indexOf("getVariable");

        // getVariable must NOT be emitted as a class token when MissingType is unresolved
        boolean hasFakeClassToken = tokens.stream()
                .anyMatch(t -> t.line() == 3 && t.col() == getVarCol && "class".equals(t.type()));
        assertFalse(hasFakeClassToken, "Unresolved method call must not be classified as 'class'");

        // Diagnostics must still report the missing symbol error
        var diags = engine.diagnose(file.toUri()).get(file.toAbsolutePath().normalize().toUri());
        assertNotNull(diags);
        assertFalse(diags.isEmpty(), "Expected compile error diagnostic for MissingType");

        server.shutdown();
    }

    @Test
    void signatureHelpShowsMethodOverloadsAndConstructorsWhileTyping(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("sighelp");
        Path srcDir = projectRoot.resolve("src/main/java/demo");
        Files.createDirectories(srcDir);

        Files.writeString(srcDir.resolve("Box.java"), """
                package demo;
                public class Box {
                    public Box() {}
                    public Box(String label) {}
                    public Box(String label, int size) {}
                    public void put(int x) {}
                    public void put(String k, int v) {}
                    public void put(String k, int v, boolean overwrite) {}
                }
                """);

        Path callerFile = srcDir.resolve("Caller.java");
        String callerSource = """
                package demo;
                public class Caller {
                    void test(Box box) {
                        box.put(
                        new Box(
                    }
                }
                """;
        Files.writeString(callerFile, callerSource);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("sighelp", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        JavaCompilerEngine engine = server.getCompilerEngine();
        URI callerUri = callerFile.toUri();
        String[] lines = callerSource.split("\n", -1);

        // 1. Typing `box.put(` (unclosed!) returns all 3 overloads so VS Code shows 1/3 arrows
        int putAfterParen = lines[3].indexOf("put(") + 4;
        SignatureHelp methodSig = engine.signatureHelp(callerUri, new Position(3, putAfterParen));
        assertEquals(3, methodSig.getSignatures().size(),
                "Expected all 3 overloads for box.put(, got: " + methodSig.getSignatures());

        // 2. Typing `new Box(` (unclosed!) returns all 3 constructors
        int boxAfterParen = lines[4].indexOf("Box(") + 4;
        SignatureHelp ctorSig = engine.signatureHelp(callerUri, new Position(4, boxAfterParen));
        assertEquals(3, ctorSig.getSignatures().size(),
                "Expected all 3 constructors for new Box(, got: " + ctorSig.getSignatures());
        assertTrue(ctorSig.getSignatures().stream().anyMatch(s -> s.getLabel().contains("String label, int size")));

        // 3. Completion after `new Bo` inserts `Box($1)` and triggers parameter hints
        String newSource = """
                package demo;
                public class Caller {
                    void test() {
                        new Bo
                    }
                }
                """;
        engine.openDocument(callerUri, newSource);
        int afterBo = newSource.split("\n", -1)[3].indexOf("Bo") + 2;
        List<CompletionItem> items = engine.complete(callerUri, new Position(3, afterBo));
        CompletionItem boxItem = items.stream()
                .filter(i -> "Box".equals(i.getLabel()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected Box completion after `new Bo`"));
        assertEquals("Box($1)", boxItem.getInsertText());
        assertNotNull(boxItem.getCommand());
        assertEquals("editor.action.triggerParameterHints", boxItem.getCommand().getCommand());

        server.shutdown();
    }

    @Test
    void suppressesSemanticAnalysisWhileAwaitingMavenOrGradleWorkspaceImport(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("pending-maven");
        Path srcDir = projectRoot.resolve("src/main/java/demo");
        Files.createDirectories(srcDir);
        Files.writeString(projectRoot.resolve("pom.xml"), "<project/>");

        Path appFile = srcDir.resolve("App.java");
        Files.writeString(appFile, """
                package demo;
                import com.missing.BeforeImport;
                public class App {
                    BeforeImport x;
                }
                """);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        JavaCompilerEngine engine = server.getCompilerEngine();
        URI appUri = appFile.toUri();

        // Before kb/updateWorkspace arrives: no false diagnostics and no semantic tokens
        assertTrue(engine.isAwaitingWorkspaceImport(appUri));
        var preDiags = engine.diagnose(appUri).get(appFile.toAbsolutePath().normalize().toUri());
        assertNotNull(preDiags);
        assertTrue(preDiags.isEmpty(), "Expected no diagnostics while waiting for workspace import");
        assertTrue(engine.semanticTokensFull(appUri).getData().isEmpty(),
                "Expected no semantic tokens while waiting for workspace import");

        // An unrelated workspace arriving first must NOT prematurely unblock this pending project
        Path otherRoot = tempDir.resolve("other-synced");
        Files.createDirectories(otherRoot.resolve("src/main/java"));
        WorkspaceContext otherCtx = new WorkspaceContext(otherRoot.toString(), otherRoot.toString(), "maven");
        otherCtx.setTargetJavaVersion("21");
        ModuleInfo otherMod = new ModuleInfo("other-synced", otherRoot.toString());
        otherMod.setSourceRoots(List.of(otherRoot.resolve("src/main/java").toString()));
        otherCtx.setModules(List.of(otherMod));
        server.updateWorkspace(otherCtx);

        assertTrue(engine.isAwaitingWorkspaceImport(appUri),
                "Unrelated workspace must not clear awaiting-import state for pending project");
        assertTrue(engine.diagnose(appUri).get(appFile.toAbsolutePath().normalize().toUri()).isEmpty(),
                "Expected no false diagnostics when only an unrelated workspace is loaded");

        // Once the owning kb/updateWorkspace arrives: semantic analysis activates normally
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("pending-maven", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        assertFalse(engine.isAwaitingWorkspaceImport(appUri));
        assertFalse(engine.semanticTokensFull(appUri).getData().isEmpty());

        server.shutdown();
    }

    @Test
    void goToDefinitionOnGeneratedTableDefJumpsToRealGeneratedSourcesDirectory(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("gen-proj");
        Path srcDir = projectRoot.resolve("src/main/java/demo");
        Path genDir = projectRoot.resolve("target/generated-sources/annotations/demo/table");
        Files.createDirectories(srcDir);
        Files.createDirectories(genDir);

        Path tableDefFile = genDir.resolve("OrderTableDef.java");
        Files.writeString(tableDefFile, """
                package demo.table;
                public class OrderTableDef {
                    public static final OrderTableDef ORDER = new OrderTableDef();
                }
                """);

        Path serviceFile = srcDir.resolve("OrderService.java");
        String serviceSource = """
                package demo;
                import static demo.table.OrderTableDef.ORDER;
                public class OrderService {
                    Object ref = ORDER;
                }
                """;
        Files.writeString(serviceFile, serviceSource);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("gen-proj", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        module.setGeneratedSourceRoots(List.of(projectRoot.resolve("target/generated-sources/annotations").toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        int col = serviceSource.split("\n", -1)[1].indexOf("ORDER") + 2;
        List<Location> defs = server.getCompilerEngine().goToDefinition(serviceFile.toUri(), new Position(1, col));
        assertFalse(defs.isEmpty(), "Expected definition for generated TableDef constant");
        assertEquals(tableDefFile.toAbsolutePath().normalize().toUri().toString(), defs.get(0).getUri());
        assertEquals(2, defs.get(0).getRange().getStart().getLine());

        server.shutdown();
    }

    @Test
    void recoversRealParameterNamesFromJarLocalVariableTableInsteadOfArg0(@TempDir Path tempDir) throws Exception {
        // Compile a JAR with `-g` ONLY (no `-parameters` and no `-sources.jar`)
        Path libSrcDir = tempDir.resolve("lib-src/com/lvt");
        Files.createDirectories(libSrcDir);
        Path libJava = libSrcDir.resolve("Notifier.java");
        Files.writeString(libJava, """
                package com.lvt;
                public class Notifier {
                    public Notifier(String channelName, long timeoutMs) {}
                    public static void send(String targetUser, int retryCount, double delaySec) {
                        System.out.println(targetUser + retryCount + delaySec);
                    }
                }
                """);

        Path libClassesDir = tempDir.resolve("lib-classes");
        Files.createDirectories(libClassesDir);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, "-g", "-d", libClassesDir.toString(), libJava.toString()));

        Path extJar = tempDir.resolve("lvt-1.0.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(extJar))) {
            jos.putNextEntry(new JarEntry("com/lvt/Notifier.class"));
            jos.write(Files.readAllBytes(libClassesDir.resolve("com/lvt/Notifier.class")));
            jos.closeEntry();
        }

        Path projectRoot = tempDir.resolve("app");
        Path srcDir = projectRoot.resolve("src/main/java/app");
        Files.createDirectories(srcDir);
        Path mainFile = srcDir.resolve("Main.java");
        String mainSource = """
                package app;
                import com.lvt.Notifier;
                public class Main {
                    void run() {
                        Notifier n = new Notifier("email", 5000L);
                        Notifier.send("alice", 3, 1.5);
                    }
                }
                """;
        Files.writeString(mainFile, mainSource);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("app", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        module.setClasspath(List.of(extJar.toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        JavaCompilerEngine engine = server.getCompilerEngine();
        URI mainUri = mainFile.toUri();
        String[] lines = mainSource.split("\n", -1);

        // 1. SignatureHelp on Notifier.send(...) shows targetUser, retryCount, delaySec (not arg0, arg1, arg2)
        int insideSend = lines[5].indexOf("\"alice\"");
        SignatureHelp sendSig = engine.signatureHelp(mainUri, new Position(5, insideSend));
        assertFalse(sendSig.getSignatures().isEmpty());
        String sigLabel = sendSig.getSignatures().get(0).getLabel();
        assertTrue(sigLabel.contains("String targetUser") && sigLabel.contains("int retryCount")
                        && sigLabel.contains("double delaySec"),
                "Expected real param names from LocalVariableTable, got: " + sigLabel);

        // 2. Hover on `send` shows real param names
        int onSend = lines[5].indexOf("send") + 2;
        Hover sendHover = engine.hover(mainUri, new Position(5, onSend));
        assertNotNull(sendHover);
        assertTrue(sendHover.getContents().getRight().getValue().contains("targetUser"),
                "Expected real param names in hover, got: " + sendHover.getContents().getRight().getValue());

        // 3. Hover on `Notifier` in `new Notifier(...)` shows constructor signature with real param names
        int onCtor = lines[4].indexOf("new Notifier") + 6;
        Hover ctorHover = engine.hover(mainUri, new Position(4, onCtor));
        assertNotNull(ctorHover);
        String ctorMd = ctorHover.getContents().getRight().getValue();
        assertTrue(ctorMd.contains("Notifier(String channelName, long timeoutMs)"),
                "Expected constructor signature with real param names on hover, got: " + ctorMd);

        // 4. InlayHints show real param names instead of skipping arg0/arg1
        List<InlayHint> hints = InlayHintProvider.provide(
                engine, mainUri, new Range(new Position(0, 0), new Position(10, 0)));
        assertTrue(hints.stream().anyMatch(h -> "targetUser:".equals(h.getLabel().getLeft())),
                "Expected targetUser: inlay hint, got: " + hints);
        assertTrue(hints.stream().anyMatch(h -> "channelName:".equals(h.getLabel().getLeft())),
                "Expected channelName: inlay hint, got: " + hints);

        server.shutdown();
    }

    @Test
    void constructorCallUsesMethodSemanticsForTokensHoverAndDefinition(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("ctor-sem");
        Path srcDir = projectRoot.resolve("src/main/java/demo");
        Files.createDirectories(srcDir);

        Path boxFile = srcDir.resolve("Box.java");
        Files.writeString(boxFile, """
                package demo;
                public class Box<T> {
                    public Box() {}
                    public Box(String label, int size) {}
                }
                """);

        Path useFile = srcDir.resolve("Use.java");
        String useSource = """
                package demo;
                public class Use {
                    void run() {
                        Box<String> b = new Box<>("demo", 5);
                    }
                }
                """;
        Files.writeString(useFile, useSource);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("ctor-sem", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        JavaCompilerEngine engine = server.getCompilerEngine();
        URI useUri = useFile.toUri();
        String[] lines = useSource.split("\n", -1);
        int ctorCol = lines[3].indexOf("new Box") + 4;

        // 1. Semantic token for `Box` in `new Box<>("demo", 5)` is `method` (not `class`)
        List<DecodedToken> tokens = decodeTokens(engine.semanticTokensFull(useUri));
        DecodedToken ctorToken = tokens.stream()
                .filter(t -> t.line() == 3 && t.col() == ctorCol && t.length() == 3)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing semantic token for constructor call"));
        assertEquals("method", ctorToken.type());

        // 2. Hover on `Box` in `new Box<>("demo", 5)` shows constructor signature
        Hover hover = engine.hover(useUri, new Position(3, ctorCol + 1));
        assertNotNull(hover);
        assertTrue(hover.getContents().getRight().getValue().contains("Box(String label, int size)"),
                "Expected constructor hover, got: " + hover.getContents().getRight().getValue());

        // 3. Go to Definition jumps to the 2-arg constructor (line 3 in Box.java), not the class header (line 1)
        List<Location> defs = engine.goToDefinition(useUri, new Position(3, ctorCol + 1));
        assertFalse(defs.isEmpty());
        assertEquals(3, defs.get(0).getRange().getStart().getLine());

        server.shutdown();
    }

    @Test
    void diagnosticRangeSpansFullSymbolAndImportConflictInsertsFqn(@TempDir Path tempDir) throws Exception {
        // 1. Diagnostic range spans full identifier, not just 1 character
        Path broken = tempDir.resolve("FullRange.java");
        Files.writeString(broken, """
                public class FullRange {
                    void f() {
                        UnknownSymbolName x = null;
                    }
                }
                """);
        KbJavaLanguageServer server = new KbJavaLanguageServer();
        var diags = server.getCompilerEngine().diagnose(broken.toUri())
                .get(broken.toAbsolutePath().normalize().toUri());
        assertNotNull(diags);
        assertFalse(diags.isEmpty());
        Range range = diags.get(0).getRange();
        int width = range.getEnd().getCharacter() - range.getStart().getCharacter();
        assertTrue(width >= "UnknownSymbolName".length(),
                "Expected full symbol diagnostic range, got width=" + width + " range=" + range);

        // 2. Simple-name import conflict detection
        var imports = java.util.Set.of("java.util.Date");
        assertTrue(JavaCompilerEngine.hasSimpleNameConflict("Date", "java.sql.Date", imports));
        assertFalse(JavaCompilerEngine.hasSimpleNameConflict("Date", "java.util.Date", imports));
        assertFalse(JavaCompilerEngine.hasSimpleNameConflict("List", "java.util.List", imports));

        server.shutdown();
    }

    @Test
    void fastCompletionWorksForSystemOutPrintlnAndUnsavedSiblingSourcePath(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("comp-proj");
        Path srcDir = projectRoot.resolve("src/main/java/demo");
        Files.createDirectories(srcDir);

        Path modelFile = srcDir.resolve("UserModel.java");
        Files.writeString(modelFile, """
                package demo;
                public class UserModel {
                    public String getName() { return "a"; }
                }
                """);

        Path appFile = srcDir.resolve("App.java");
        Files.writeString(appFile, """
                package demo;
                public class App {
                    void run(UserModel u) {
                        Syste
                    }
                }
                """);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("comp-proj", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        JavaCompilerEngine engine = server.getCompilerEngine();
        URI appUri = appFile.toUri();

        // 1. Syste -> System
        List<CompletionItem> syste = engine.complete(appUri, new Position(3, 13));
        assertTrue(syste.stream().anyMatch(i -> "System".equals(i.getLabel())),
                "Expected System for Syste, got: " + syste.stream().map(CompletionItem::getLabel).limit(10).toList());

        // 2. System.ou -> out
        engine.openDocument(appUri, """
                package demo;
                public class App {
                    void run(UserModel u) {
                        System.ou
                    }
                }
                """);
        List<CompletionItem> sysOut = engine.complete(appUri, new Position(3, 17));
        assertTrue(sysOut.stream().anyMatch(i -> "out".equals(i.getLabel())),
                "Expected out for System.ou, got: " + sysOut.stream().map(CompletionItem::getLabel).toList());

        // 3. System.out.printl -> println
        engine.openDocument(appUri, """
                package demo;
                public class App {
                    void run(UserModel u) {
                        System.out.printl
                    }
                }
                """);
        List<CompletionItem> println = engine.complete(appUri, new Position(3, 25));
        assertTrue(println.stream().anyMatch(i -> i.getLabel().startsWith("println(")),
                "Expected println for System.out.printl, got: " + println.stream().map(CompletionItem::getLabel).toList());

        // 3a. A one-character typo still finds println. The item replaces the whole typed prefix and uses
        // filterText=prefix because VS Code filters the incomplete list locally between LSP refreshes.
        engine.openDocument(appUri, """
                package demo;
                public class App {
                    void run(UserModel u) {
                        System.out.pringln
                    }
                }
                """);
        List<CompletionItem> typo = engine.complete(appUri, new Position(3, 26));
        CompletionItem typoPrintln = typo.stream()
                .filter(i -> i.getLabel().startsWith("println("))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "Expected println for System.out.pringln, got: " + typo.stream()
                                .map(CompletionItem::getLabel)
                                .toList()
                ));
        assertEquals("pringln", typoPrintln.getFilterText());
        var textEdit = typoPrintln.getTextEdit().getLeft();
        assertNotNull(textEdit);
        assertEquals("println()", textEdit.getNewText());
        assertEquals(19, textEdit.getRange().getStart().getCharacter());
        assertEquals(26, textEdit.getRange().getEnd().getCharacter());

        // 3b. Repeated typing after the same receiver reuses the receiver's compilation session.
        engine.openDocument(appUri, """
                package demo;
                public class App {
                    void run(UserModel u) {
                        System.out.pr
                    }
                }
                """);
        List<CompletionItem> prefixTwo = engine.complete(appUri, new Position(3, 21));
        assertTrue(prefixTwo.stream().anyMatch(i -> i.getLabel().startsWith("println(")));
        long startedAt = System.nanoTime();
        prefixTwo = engine.complete(appUri, new Position(3, 23));
        assertTrue(prefixTwo.stream().anyMatch(i -> i.getLabel().startsWith("println(")));
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
        assertTrue(elapsedMs < 50, "Cached receiver completion took " + elapsedMs + "ms");

        // The editor must ask again while the user types so server-side fuzzy ranking can replace its
        // local strict filter. isIncomplete is the LSP signal that requests that behavior.
        KbJavaTextDocumentService service = new KbJavaTextDocumentService(engine);
        Either<List<CompletionItem>, CompletionList> completionResponse = service
                .completion(new CompletionParams(
                        new TextDocumentIdentifier(appUri.toString()), new Position(3, 21)
                ))
                .get(5, TimeUnit.SECONDS);
        assertTrue(completionResponse.isRight(), "Completion must use CompletionList for incremental requery");
        assertTrue(completionResponse.getRight().isIncomplete());

        // 4. Unsaved edit in sibling UserModel.java is visible via InMemorySourceFileManager on SOURCE_PATH
        engine.openDocument(modelFile.toUri(), """
                package demo;
                public class UserModel {
                    public String getName() { return "a"; }
                    public int getUnsavedAge() { return 18; }
                }
                """);
        engine.openDocument(appUri, """
                package demo;
                public class App {
                    void run(UserModel u) {
                        u.getUnsaved
                    }
                }
                """);
        List<CompletionItem> unsaved = engine.complete(appUri, new Position(3, 20));
        assertTrue(unsaved.stream().anyMatch(i -> i.getLabel().startsWith("getUnsavedAge(")),
                "Expected unsaved sibling method via SOURCE_PATH, got: " + unsaved.stream().map(CompletionItem::getLabel).toList());

        server.shutdown();
    }

    @Test
    void debugServerStartsMicrosoftDapSessionAndCodeLensProvidesRunAndDebug(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("dbg-proj");
        Path srcDir = projectRoot.resolve("src/main/java/demo");
        Files.createDirectories(srcDir);
        Path mainFile = srcDir.resolve("MainApp.java");
        Files.writeString(mainFile, """
                package demo;
                public class MainApp {
                    public static void main(String[] args) {
                        System.out.println("hi");
                    }
                }
                """);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("dbg-proj", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        // 1. CodeLens emits both Run and Debug commands
        var lenses = JavaIdeaFeatures.codeLens(server.getCompilerEngine(), mainFile.toUri());
        assertTrue(lenses.stream().anyMatch(l -> "kb.java.runMain".equals(l.getCommand().getCommand())),
                "Expected kb.java.runMain CodeLens");
        assertTrue(lenses.stream().anyMatch(l -> "kb.java.debugMain".equals(l.getCommand().getCommand())),
                "Expected kb.java.debugMain CodeLens");

        // 2. kb/startDebugSession starts Microsoft java-debug-core DAP server & responds to `initialize`
        int port = server.startDebugSession().get();
        assertTrue(port > 0, "Expected valid ephemeral DAP port");

        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            String reqBody = "{\"seq\":1,\"type\":\"request\",\"command\":\"initialize\","
                    + "\"arguments\":{\"adapterID\":\"kb-java\",\"linesStartAt1\":true,\"columnsStartAt1\":true}}";
            byte[] bodyBytes = reqBody.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String header = "Content-Length: " + bodyBytes.length + "\r\n\r\n";
            socket.getOutputStream().write(header.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            socket.getOutputStream().write(bodyBytes);
            socket.getOutputStream().flush();

            var in = socket.getInputStream();
            StringBuilder raw = new StringBuilder();
            byte[] buf = new byte[4096];
            int n = in.read(buf);
            if (n > 0) {
                raw.append(new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8));
            }
            String response = raw.toString();
            assertTrue(response.contains("\"command\":\"initialize\"") && response.contains("\"success\":true"),
                    "Expected Microsoft DAP initialize success response, got: " + response);
        }

        server.shutdown();
    }

    @Test
    void incrementalCompileWorkspaceCompilesOnlyDirtyFilesAndSkipsUnchanged(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("inc-proj");
        Path srcDir = projectRoot.resolve("src/main/java/demo");
        Path outDir = projectRoot.resolve("target/classes");
        Files.createDirectories(srcDir);
        Files.createDirectories(outDir);

        Path appFile = srcDir.resolve("Hello.java");
        Files.writeString(appFile, """
                package demo;
                public class Hello {
                    public static int val() { return 1; }
                }
                """);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("inc-proj", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        module.setOutputDir(outDir.toString());
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        // 1. Empty outputDir -> needsFullBuild = true
        var cold = server.getCompilerEngine().compileWorkspaceIncremental(ctx.getWorkspaceId());
        assertFalse(cold.success());
        assertTrue(cold.needsFullBuild());

        // Seed initial .class file with older timestamp
        Path classFile = outDir.resolve("demo/Hello.class");
        Files.createDirectories(classFile.getParent());
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, "-d", outDir.toString(), appFile.toString()));

        // 2. Unchanged -> 0 files compiled, instant success
        var clean = server.getCompilerEngine().compileWorkspaceIncremental(ctx.getWorkspaceId());
        assertTrue(clean.success());
        assertFalse(clean.needsFullBuild());
        assertEquals(0, clean.compiledFiles());

        // 3. Touch/modify Hello.java -> compiles exactly 1 file incrementally
        Thread.sleep(20);
        Files.writeString(appFile, """
                package demo;
                public class Hello {
                    public static int val() { return 2; }
                }
                """);
        var dirty = server.getCompilerEngine().compileWorkspaceIncremental(ctx.getWorkspaceId());
        assertTrue(dirty.success(), "Expected incremental compile success, errors: " + dirty.errors());
        assertEquals(1, dirty.compiledFiles());

        // 4. Existing JDK 8 .class (major 52) must be preserved even if workspace targetJavaVersion is 21
        assertEquals(0, javac.run(null, null, null, "--release", "8", "-d", outDir.toString(), appFile.toString()));
        assertEquals("8", JavaCompilerEngine.readClassfileJavaVersion(classFile));
        Thread.sleep(20);
        Files.writeString(appFile, """
                package demo;
                public class Hello {
                    public static int val() { return 3; }
                }
                """);
        var aligned = server.getCompilerEngine().compileWorkspaceIncremental(ctx.getWorkspaceId());
        assertTrue(aligned.success(), "Expected JDK 8 aligned incremental compile success, errors: " + aligned.errors());
        assertEquals("8", JavaCompilerEngine.readClassfileJavaVersion(classFile),
                "Incremental compile must preserve existing classfile major version to avoid HCR attribute drift");

        // 5. includeTests=true must compile test sources even when target/test-classes does not exist yet
        Path testSrcRoot = projectRoot.resolve("src/test/java");
        Path testFile = testSrcRoot.resolve("demo/HelloTestMain.java");
        Files.createDirectories(testFile.getParent());
        Files.writeString(testFile, """
                package demo;
                public class HelloTestMain {
                    public static int check() { return Hello.val(); }
                }
                """);
        module.setTestSourceRoots(List.of(testSrcRoot.toString()));
        Path testOutDir = projectRoot.resolve("target/test-classes");
        module.setTestClassesDirs(List.of(testOutDir.toString()));
        assertFalse(Files.exists(testOutDir));
        var withTests = server.getCompilerEngine().compileWorkspaceIncremental(ctx.getWorkspaceId(), true);
        assertTrue(withTests.success(), "Expected test incremental compile success, errors: " + withTests.errors());
        assertTrue(Files.isRegularFile(testOutDir.resolve("demo/HelloTestMain.class")),
                "Expected target/test-classes/demo/HelloTestMain.class to be created");

        // 6. Standalone referencedLibraries must resolve external classes in LSP analysis without a workspace
        Path standaloneDir = tempDir.resolve("standalone-ref-test");
        Path extSrcDir = standaloneDir.resolve("ext-src/extlib");
        Path extClassesDir = standaloneDir.resolve("ext-classes");
        Files.createDirectories(extSrcDir);
        Files.createDirectories(extClassesDir);
        Path extJava = extSrcDir.resolve("Greeter.java");
        Files.writeString(extJava, """
                package extlib;
                public class Greeter {
                    public static String hi() { return "hi"; }
                }
                """);
        assertEquals(0, javac.run(null, null, null, "-d", extClassesDir.toString(), extJava.toString()));

        Path standaloneJava = standaloneDir.resolve("StandaloneApp.java");
        String standaloneSrc = """
                import extlib.Greeter;
                public class StandaloneApp {
                    public static void main(String[] args) {
                        System.out.println(Greeter.hi());
                    }
                }
                """;
        Files.writeString(standaloneJava, standaloneSrc);
        server.getCompilerEngine().openDocument(standaloneJava.toUri(), standaloneSrc);
        var beforeDiags = server.getCompilerEngine().diagnose(standaloneJava.toUri())
                .getOrDefault(standaloneJava.toUri().normalize(), List.of());
        assertFalse(beforeDiags.isEmpty(),
                "Expected diagnostic before referencedLibraries is configured");

        assertTrue(server.getCompilerEngine().setReferencedLibraries(List.of(extClassesDir.toString())));
        var afterDiags = server.getCompilerEngine().diagnose(standaloneJava.toUri())
                .getOrDefault(standaloneJava.toUri().normalize(), List.of());
        assertTrue(afterDiags.isEmpty(),
                "Expected 0 diagnostics after configuring referencedLibraries, got: " + afterDiags);

        server.shutdown();
    }

    @Test
    void palantirFormatterSupportsPresetsAndCustomVariables() {
        String messy = "import java.util.List;\nimport java.util.Map;\npublic class Demo{void f(int a,int b){int c=a+b;List<String> x=null;}}\n";
        var lspOpts = new org.eclipse.lsp4j.FormattingOptions(4, true);

        // 1. Palantir preset (4 spaces, operator spacing)
        var palantirEdits = JavaCodeFormatter.format(messy, lspOpts,
                new JavaCodeFormatter.FormatSettings("palantir", true, false, 0, false, true, true));
        assertFalse(palantirEdits.isEmpty());
        String palantirOut = JavaCodeFormatter.applyEdits(messy, palantirEdits);
        assertTrue(palantirOut.contains("    void f(int a, int b) {"), "Expected 4-space Palantir format:\n" + palantirOut);
        assertTrue(palantirOut.contains("int c = a + b;"));

        // 2. Google preset (2 spaces)
        var googleEdits = JavaCodeFormatter.format(messy, lspOpts,
                new JavaCodeFormatter.FormatSettings("google", true, false, 0, false, true, true));
        String googleOut = JavaCodeFormatter.applyEdits(messy, googleEdits);
        assertTrue(googleOut.contains("  void f(int a, int b) {"), "Expected 2-space Google format:\n" + googleOut);

        // 3. Custom variables: fixImports removes unused Map import + useTabs indents with \t
        var customEdits = JavaCodeFormatter.format(messy, lspOpts,
                new JavaCodeFormatter.FormatSettings("palantir", true, true, 0, true, true, true));
        String customOut = JavaCodeFormatter.applyEdits(messy, customEdits);
        assertFalse(customOut.contains("java.util.Map"), "Expected unused import removed:\n" + customOut);
        assertTrue(customOut.contains("\tvoid f(int a, int b) {"), "Expected tab indentation:\n" + customOut);

        // 4. Default settings enable fixImports and sort imports in IDEA blank-line layout; can be disabled via settings
        assertTrue(JavaCodeFormatter.FormatSettings.defaults().fixImports(), "fixImports should be enabled by default");
        String unsortedImports = """
                package demo;
                import static java.util.Collections.emptyList;
                import java.util.List;
                import java.util.Map;
                import javax.sql.DataSource;
                import com.example.Foo;
                public class Demo {
                    Foo foo;
                    DataSource ds;
                    List<String> list = emptyList();
                }
                """;
        String defaultFormatted = JavaCodeFormatter.applyEdits(
                unsortedImports,
                JavaCodeFormatter.format(unsortedImports, lspOpts, JavaCodeFormatter.FormatSettings.defaults())
        );
        assertFalse(defaultFormatted.contains("java.util.Map"), "Expected unused import removed by default:\n" + defaultFormatted);
        String expectedImportBlock = String.join("\n",
                "import com.example.Foo;",
                "",
                "import javax.sql.DataSource;",
                "import java.util.List;",
                "",
                "import static java.util.Collections.emptyList;");
        assertTrue(defaultFormatted.contains(expectedImportBlock),
                "Expected IDEA grouped import layout during formatting:\n" + defaultFormatted);

        String disabledFormatted = JavaCodeFormatter.applyEdits(
                unsortedImports,
                JavaCodeFormatter.format(
                        unsortedImports, lspOpts,
                        new JavaCodeFormatter.FormatSettings("palantir", true, false, 0, false, true, true)
                )
        );
        assertTrue(disabledFormatted.contains("import java.util.Map;"),
                "Expected imports untouched when fixImports=false:\n" + disabledFormatted);
        assertTrue(disabledFormatted.indexOf("import static java.util.Collections.emptyList;")
                        < disabledFormatted.indexOf("import com.example.Foo;"),
                "Expected original import order preserved when fixImports=false:\n" + disabledFormatted);
    }

    @Test
    void annotationStringLiteralsAreNeverOverpaintedBySyntheticValueOrDeclarationNames(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("ann-strings");
        Path srcDir = projectRoot.resolve("src/main/java/demo");
        Files.createDirectories(srcDir);

        Files.writeString(srcDir.resolve("RequestMapping.java"), """
                package demo;
                public @interface RequestMapping {
                    String value() default "";
                }
                """);
        Files.writeString(srcDir.resolve("GetMapping.java"), """
                package demo;
                public @interface GetMapping {
                    String value() default "";
                }
                """);
        Files.writeString(srcDir.resolve("RequestParam.java"), """
                package demo;
                public @interface RequestParam {
                    String value() default "";
                }
                """);

        Path controllerFile = srcDir.resolve("WlwkBizPurposeController.java");
        String source = """
                package demo;

                @RequestMapping("/core/bizPurpose")
                public class WlwkBizPurposeController {
                    @GetMapping("/areas/counties")
                    public String counties(@RequestParam("cityAreaCode") String cityAreaCode) {
                        return cityAreaCode;
                    }

                    @GetMapping(value = "/areas/cities")
                    public String cities() {
                        return "";
                    }
                }
                """;
        Files.writeString(controllerFile, source);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("ann-strings", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        SemanticTokens st = server.getCompilerEngine().semanticTokensFull(controllerFile.toUri());
        assertNotNull(st);
        List<Integer> data = st.getData();
        String[] lines = source.split("\n", -1);

        // Decode LSP delta-encoded semantic tokens into (line, col, len, type)
        record DecodedToken(int line, int col, int len, String type) {}
        List<DecodedToken> decoded = new java.util.ArrayList<>();
        int curLine = 0;
        int curCol = 0;
        for (int i = 0; i + 4 < data.size(); i += 5) {
            int dLine = data.get(i);
            int dCol = data.get(i + 1);
            int len = data.get(i + 2);
            int typeIdx = data.get(i + 3);
            curLine += dLine;
            curCol = dLine == 0 ? (curCol + dCol) : dCol;
            decoded.add(new DecodedToken(curLine, curCol, len, SemanticTokensCollector.TOKEN_TYPES.get(typeIdx)));
        }

        // 1. Line 2: @RequestMapping("/core/bizPurpose") -> no token may overlap the string literal
        int reqStrStart = lines[2].indexOf("\"/core/bizPurpose\"");
        int reqStrEnd = reqStrStart + "\"/core/bizPurpose\"".length();
        assertTrue(decoded.stream().noneMatch(t -> t.line() == 2 && t.col() < reqStrEnd && (t.col() + t.len()) > reqStrStart),
                "No semantic token should overlap \"/core/bizPurpose\", got: " + decoded.stream().filter(t -> t.line() == 2).toList());

        // 2. Line 4: @GetMapping("/areas/counties") -> neither synthetic 'value' nor method name 'counties' may overlap the string
        int getStrStart = lines[4].indexOf("\"/areas/counties\"");
        int getStrEnd = getStrStart + "\"/areas/counties\"".length();
        assertTrue(decoded.stream().noneMatch(t -> t.line() == 4 && t.col() < getStrEnd && (t.col() + t.len()) > getStrStart),
                "No semantic token should overlap \"/areas/counties\", got: " + decoded.stream().filter(t -> t.line() == 4).toList());

        // 3. Line 5: public String counties(@RequestParam("cityAreaCode") String cityAreaCode)
        //    - 'counties' must be highlighted as method on line 5
        //    - no token may overlap "cityAreaCode" string literal
        //    - parameter 'cityAreaCode' must be highlighted at the actual parameter declaration
        int countiesCol = lines[5].indexOf("counties");
        assertTrue(decoded.stream().anyMatch(t -> t.line() == 5 && t.col() == countiesCol && t.len() == "counties".length() && "method".equals(t.type())),
                "Expected 'counties' method token on line 5, got: " + decoded.stream().filter(t -> t.line() == 5).toList());
        int paramStrStart = lines[5].indexOf("\"cityAreaCode\"");
        int paramStrEnd = paramStrStart + "\"cityAreaCode\"".length();
        assertTrue(decoded.stream().noneMatch(t -> t.line() == 5 && t.col() < paramStrEnd && (t.col() + t.len()) > paramStrStart),
                "No semantic token should overlap \"cityAreaCode\", got: " + decoded.stream().filter(t -> t.line() == 5).toList());
        int paramDeclCol = lines[5].lastIndexOf("cityAreaCode");
        assertTrue(decoded.stream().anyMatch(t -> t.line() == 5 && t.col() == paramDeclCol && t.len() == "cityAreaCode".length() && "parameter".equals(t.type())),
                "Expected 'cityAreaCode' parameter token at declaration on line 5, got: " + decoded.stream().filter(t -> t.line() == 5).toList());

        // 4. Line 9: @GetMapping(value = "/areas/cities") -> explicit 'value' IS highlighted as method, string is untouched
        int explicitValCol = lines[9].indexOf("value");
        assertTrue(decoded.stream().anyMatch(t -> t.line() == 9 && t.col() == explicitValCol && t.len() == "value".length() && "method".equals(t.type())),
                "Expected explicit 'value' attribute highlighted as method on line 9, got: " + decoded.stream().filter(t -> t.line() == 9).toList());
        int citiesStrStart = lines[9].indexOf("\"/areas/cities\"");
        int citiesStrEnd = citiesStrStart + "\"/areas/cities\"".length();
        assertTrue(decoded.stream().noneMatch(t -> t.line() == 9 && t.col() < citiesStrEnd && (t.col() + t.len()) > citiesStrStart),
                "No semantic token should overlap \"/areas/cities\", got: " + decoded.stream().filter(t -> t.line() == 9).toList());

        server.shutdown();
    }

    @Test
    void methodReferencesResolveForHoverDefinitionTokensReferencesHighlightsRenameAndCompletion(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("mref");
        Path srcDir = projectRoot.resolve("src/main/java/demo");
        Files.createDirectories(srcDir);

        Path svcFile = srcDir.resolve("PurposeService.java");
        String source = """
                package demo;
                import java.util.List;
                import java.util.stream.Collectors;

                public class PurposeService {
                    public List<String> list(List<String> items) {
                        return items.stream().map(this::toVO).collect(Collectors.toList());
                    }

                    private String toVO(String raw) {
                        return raw.trim();
                    }
                }
                """;
        Files.writeString(svcFile, source);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(projectRoot.toString(), projectRoot.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("mref", projectRoot.toString());
        module.setSourceRoots(List.of(projectRoot.resolve("src/main/java").toString()));
        ctx.setModules(List.of(module));
        server.updateWorkspace(ctx);

        JavaCompilerEngine engine = server.getCompilerEngine();
        URI uri = svcFile.toUri();
        String[] lines = source.split("\n", -1);
        int refLine = 6;
        int refCol = lines[refLine].indexOf("toVO");
        int declLine = 9;
        Position refPos = new Position(refLine, refCol + 1);

        // 1. Hover on this::toVO
        Hover hover = engine.hover(uri, refPos);
        assertNotNull(hover, "Expected hover on this::toVO");
        assertTrue(hover.getContents().getRight().getValue().contains("toVO"),
                "Hover should mention toVO: " + hover.getContents().getRight().getValue());

        // 2. Go-to-Definition on this::toVO (with exact originSelectionRange = "toVO")
        var links = engine.goToDefinitionLinks(uri, refPos);
        assertFalse(links.isEmpty(), "Expected definition link for this::toVO");
        assertEquals(declLine, links.get(0).getTargetSelectionRange().getStart().getLine());
        assertNotNull(links.get(0).getOriginSelectionRange());
        assertEquals(refCol, links.get(0).getOriginSelectionRange().getStart().getCharacter());
        assertEquals(refCol + "toVO".length(), links.get(0).getOriginSelectionRange().getEnd().getCharacter());

        // 3. Semantic Tokens on this::toVO -> 'toVO' highlighted as method
        SemanticTokens st = engine.semanticTokensFull(uri);
        List<Integer> data = st.getData();
        boolean foundMethodToken = false;
        int curLine = 0, curCol = 0;
        for (int i = 0; i + 4 < data.size(); i += 5) {
            int dLine = data.get(i), dCol = data.get(i + 1), len = data.get(i + 2), typeIdx = data.get(i + 3);
            curLine += dLine;
            curCol = dLine == 0 ? (curCol + dCol) : dCol;
            if (curLine == refLine && curCol == refCol && len == "toVO".length()
                    && "method".equals(SemanticTokensCollector.TOKEN_TYPES.get(typeIdx))) {
                foundMethodToken = true;
            }
        }
        assertTrue(foundMethodToken, "Expected 'toVO' in this::toVO to receive 'method' semantic token");

        // 4. Find References from declaration finds this::toVO
        int declCol = lines[declLine].indexOf("toVO");
        List<Location> refs = engine.references(uri, new Position(declLine, declCol + 1), true);
        assertTrue(refs.stream().anyMatch(r -> r.getRange().getStart().getLine() == refLine
                        && r.getRange().getStart().getCharacter() == refCol),
                "Expected references to include this::toVO, got: " + refs);

        // 5. Document Highlight includes this::toVO
        var highlights = JavaIdeaFeatures.documentHighlight(engine, uri, refPos);
        assertTrue(highlights.size() >= 2, "Expected both declaration and this::toVO highlighted, got: " + highlights);

        // 6. Prepare Rename on this::toVO returns exact 'toVO' range
        Range renameRange = engine.prepareRename(uri, refPos);
        assertNotNull(renameRange, "Expected prepareRename range on this::toVO");
        assertEquals(refCol, renameRange.getStart().getCharacter());
        assertEquals(refCol + "toVO".length(), renameRange.getEnd().getCharacter());

        // 7. Completion after this::to suggests toVO without parentheses
        String edited = source.replace("this::toVO", "this::to");
        engine.openDocument(uri, edited);
        int compCol = edited.split("\n", -1)[refLine].indexOf("this::to") + "this::to".length();
        var completions = engine.complete(uri, new Position(refLine, compCol));
        assertTrue(completions.stream().anyMatch(c -> "toVO".equals(c.getLabel())),
                "Expected 'toVO' in method reference completion after 'this::to', got: " + completions);

        server.shutdown();
    }

    @Test
    void tabIndentedSourceHasExactUtf16ColumnsForTokensHoverAndDefinition(@TempDir Path tempDir) throws Exception {
        Path srcDir = tempDir.resolve("src/main/java");
        Path pkgDir = srcDir.resolve("com/demo/tab");
        Files.createDirectories(pkgDir);

        String source = "package com.demo.tab;\n"
                + "import java.util.ArrayList;\n"
                + "import java.util.List;\n"
                + "public class AuthenticationManagerBuilder {\n"
                + "\tprivate final List<String> authenticationProviders = new ArrayList<>();\n"
                + "\tpublic AuthenticationManagerBuilder authenticationProvider(String authenticationProvider) {\n"
                + "\t\tthis.authenticationProviders.add(authenticationProvider);\n"
                + "\t\treturn this;\n"
                + "\t}\n"
                + "}\n";
        Path file = pkgDir.resolve("AuthenticationManagerBuilder.java");
        Files.writeString(file, source);

        ModuleInfo mod = new ModuleInfo();
        mod.setName("app");
        mod.setRootDir(tempDir.toString());
        mod.setSourceRoots(List.of(srcDir.toString()));
        mod.setClasspath(List.of());

        WorkspaceContext ctx = new WorkspaceContext();
        ctx.setWorkspaceId("ws-tab-columns");
        ctx.setBuildTool("gradle");
        ctx.setProjectRoot(tempDir.toString());
        ctx.setModules(List.of(mod));

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        server.updateWorkspace(ctx);

        JavaCompilerEngine engine = server.getCompilerEngine();
        URI uri = file.toUri();
        engine.openDocument(uri, source);

        String[] lines = source.split("\n", -1);
        int sigLine = 5;  // "\tpublic AuthenticationManagerBuilder authenticationProvider(String authenticationProvider) {"
        int bodyLine = 6; // "\t\tthis.authenticationProviders.add(authenticationProvider);"

        int retTypeCol = lines[sigLine].indexOf("AuthenticationManagerBuilder");
        int methodNameCol = lines[sigLine].indexOf("authenticationProvider(");
        int paramTypeCol = lines[sigLine].indexOf("String");
        int paramNameCol = lines[sigLine].lastIndexOf("authenticationProvider");

        int fieldAccessCol = lines[bodyLine].indexOf("authenticationProviders");
        int addCallCol = lines[bodyLine].indexOf("add(");
        int argCol = lines[bodyLine].indexOf("authenticationProvider)");

        List<DecodedToken> tokens = decodeTokens(engine.semanticTokensFull(uri));

        assertTrue(tokens.stream().anyMatch(t -> t.line() == sigLine
                        && t.col() == retTypeCol
                        && t.length() == "AuthenticationManagerBuilder".length()
                        && "class".equals(t.type())),
                "Expected exact UTF-16 column for return type on tab-indented line, got: " + tokens);
        assertTrue(tokens.stream().anyMatch(t -> t.line() == sigLine
                        && t.col() == methodNameCol
                        && t.length() == "authenticationProvider".length()
                        && "method".equals(t.type())),
                "Expected exact UTF-16 column for method name on tab-indented line, got: " + tokens);
        assertTrue(tokens.stream().anyMatch(t -> t.line() == sigLine
                        && t.col() == paramTypeCol
                        && t.length() == "String".length()
                        && "class".equals(t.type())),
                "Expected exact UTF-16 column for parameter type on tab-indented line, got: " + tokens);
        assertTrue(tokens.stream().anyMatch(t -> t.line() == sigLine
                        && t.col() == paramNameCol
                        && t.length() == "authenticationProvider".length()
                        && "parameter".equals(t.type())),
                "Expected exact UTF-16 column for parameter name on tab-indented line, got: " + tokens);
        assertTrue(tokens.stream().anyMatch(t -> t.line() == bodyLine
                        && t.col() == fieldAccessCol
                        && t.length() == "authenticationProviders".length()
                        && "property".equals(t.type())),
                "Expected exact UTF-16 column for field access on double-tab line, got: " + tokens);
        assertTrue(tokens.stream().anyMatch(t -> t.line() == bodyLine
                        && t.col() == addCallCol
                        && t.length() == "add".length()
                        && "method".equals(t.type())),
                "Expected exact UTF-16 column for method call on double-tab line, got: " + tokens);
        assertTrue(tokens.stream().anyMatch(t -> t.line() == bodyLine
                        && t.col() == argCol
                        && t.length() == "authenticationProvider".length()
                        && "parameter".equals(t.type())),
                "Expected exact UTF-16 column for parameter ref on double-tab line, got: " + tokens);

        // Hover on double-tab line uses exact UTF-16 column
        Hover hover = engine.hover(uri, new Position(bodyLine, argCol + 2));
        assertNotNull(hover, "Expected hover on double-tab-indented parameter reference");
        assertNotNull(hover.getRange(), "Expected hover range");
        assertEquals(argCol, hover.getRange().getStart().getCharacter());
        assertEquals(argCol + "authenticationProvider".length(), hover.getRange().getEnd().getCharacter());

        // Go-to-Definition on double-tab line jumps to exact UTF-16 column on single-tab parameter declaration
        var links = engine.goToDefinitionLinks(uri, new Position(bodyLine, argCol + 2));
        assertFalse(links.isEmpty(), "Expected definition link on double-tab-indented parameter reference");
        assertEquals(sigLine, links.get(0).getTargetSelectionRange().getStart().getLine());
        assertEquals(paramNameCol, links.get(0).getTargetSelectionRange().getStart().getCharacter());

        server.shutdown();
    }
}
