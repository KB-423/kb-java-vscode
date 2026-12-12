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
        String palantirOut = palantirEdits.get(0).getNewText();
        assertTrue(palantirOut.contains("    void f(int a, int b) {"), "Expected 4-space Palantir format:\n" + palantirOut);
        assertTrue(palantirOut.contains("int c = a + b;"));

        // 2. Google preset (2 spaces)
        var googleEdits = JavaCodeFormatter.format(messy, lspOpts,
                new JavaCodeFormatter.FormatSettings("google", true, false, 0, false, true, true));
        String googleOut = googleEdits.get(0).getNewText();
        assertTrue(googleOut.contains("  void f(int a, int b) {"), "Expected 2-space Google format:\n" + googleOut);

        // 3. Custom variables: fixImports removes unused Map import + useTabs indents with \t
        var customEdits = JavaCodeFormatter.format(messy, lspOpts,
                new JavaCodeFormatter.FormatSettings("palantir", true, true, 0, true, true, true));
        String customOut = customEdits.get(0).getNewText();
        assertFalse(customOut.contains("java.util.Map"), "Expected unused import removed:\n" + customOut);
        assertTrue(customOut.contains("\tvoid f(int a, int b) {"), "Expected tab indentation:\n" + customOut);
    }
}
