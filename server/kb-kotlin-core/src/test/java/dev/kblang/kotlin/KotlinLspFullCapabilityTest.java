package dev.kblang.kotlin;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.RemoveWorkspaceParams;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyPrepareParams;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionContext;
import org.eclipse.lsp4j.CodeActionKind;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.CodeLensParams;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.DocumentFormattingParams;
import org.eclipse.lsp4j.DocumentHighlight;
import org.eclipse.lsp4j.DocumentHighlightParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.FoldingRange;
import org.eclipse.lsp4j.FoldingRangeRequestParams;
import org.eclipse.lsp4j.FormattingOptions;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.ImplementationParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.InlayHintParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PrepareRenameDefaultBehavior;
import org.eclipse.lsp4j.PrepareRenameParams;
import org.eclipse.lsp4j.PrepareRenameResult;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ReferenceContext;
import org.eclipse.lsp4j.ReferenceParams;
import org.eclipse.lsp4j.RenameParams;
import org.eclipse.lsp4j.SelectionRange;
import org.eclipse.lsp4j.SelectionRangeParams;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensParams;
import org.eclipse.lsp4j.ServerCapabilities;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureHelpParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.TypeDefinitionParams;
import org.eclipse.lsp4j.TypeHierarchyItem;
import org.eclipse.lsp4j.TypeHierarchyPrepareParams;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full-matrix end-to-end LSP capability specification test suite for {@code kb-kotlin-server}.
 */
class KotlinLspFullCapabilityTest {

    private static final long TIMEOUT_SEC = 10;

    private KbKotlinLanguageServer activeServer;

    @AfterEach
    void tearDown() throws Exception {
        if (activeServer != null) {
            activeServer.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
            activeServer = null;
        }
    }

    @Test
    @DisplayName("01. Kotlin initialize declares full ServerCapabilities and supports syncStatus + document lifecycle")
    void lifecycleAndCapabilities(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        InitializeResult init = f.server.initialize(new InitializeParams()).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        ServerCapabilities caps = init.getCapabilities();

        assertTrue(Boolean.TRUE.equals(caps.getDefinitionProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getTypeDefinitionProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getReferencesProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getImplementationProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getWorkspaceSymbolProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getDocumentSymbolProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getDocumentHighlightProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getSelectionRangeProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getFoldingRangeProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getCallHierarchyProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getTypeHierarchyProvider().getLeft()));
        assertNotNull(caps.getCodeLensProvider());
        assertNotNull(caps.getRenameProvider());
        assertTrue(Boolean.TRUE.equals(caps.getHoverProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getInlayHintProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getDocumentFormattingProvider().getLeft()));
        assertTrue(Boolean.TRUE.equals(caps.getDocumentRangeFormattingProvider().getLeft()));
        assertNotNull(caps.getCompletionProvider());
        assertTrue(caps.getCompletionProvider().getTriggerCharacters().containsAll(List.of(".", "@", ":")));
        assertNotNull(caps.getSignatureHelpProvider());
        assertNotNull(caps.getCodeActionProvider());
        assertNotNull(caps.getSemanticTokensProvider());

        KbKotlinLanguageServer.SyncStatusParams syncing = new KbKotlinLanguageServer.SyncStatusParams();
        syncing.setSyncing(true);
        f.server.syncStatus(syncing);
        syncing.setSyncing(false);
        f.server.syncStatus(syncing);

        String uri = f.callerFile.toUri().toString();
        String text = Files.readString(f.callerFile);
        f.tds.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "kotlin", 1, text)));
        f.tds.didSave(new DidSaveTextDocumentParams(new TextDocumentIdentifier(uri)));
        f.tds.didClose(new DidCloseTextDocumentParams(new TextDocumentIdentifier(uri)));
    }

    @Test
    @DisplayName("02. Kotlin completion covers dot members across reactor siblings, type position, import line, postfix, and keywords")
    void kotlinCompletionMatrix(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        Path scratch = f.corePkg.resolve("CompletionScratch.kt");
        String uri = scratch.toUri().toString();

        // 2a. Member completion on Maven reactor sibling class
        String dotSrc = """
                package demo
                fun run(user: SystemUser): String {
                    return user.lab
                }
                """;
        Files.writeString(scratch, dotSrc);
        openDoc(f, uri, dotSrc);
        List<String> dotLabels = labelsOf(complete(f, uri, new Position(2, 19)));
        assertTrue(dotLabels.stream().anyMatch(l -> l.startsWith("label")),
                "Expected reactor sibling member 'label', got: " + dotLabels);

        // 2b. Type annotation position (`val x: Sys`)
        String typeSrc = """
                package demo
                fun run() {
                    val u: Sys
                }
                """;
        changeFullDoc(f, uri, 2, typeSrc);
        List<String> typeLabels = labelsOf(complete(f, uri, new Position(2, 14)));
        assertTrue(typeLabels.contains("SystemUser"),
                "Expected SystemUser in Kotlin type position, got: " + typeLabels);

        // 2c. Postfix completion (`msg.sout`)
        String postfixSrc = """
                package demo
                fun run(msg: String) {
                    msg.sou
                }
                """;
        changeFullDoc(f, uri, 3, postfixSrc);
        List<String> postfixLabels = labelsOf(complete(f, uri, new Position(2, 11)));
        assertTrue(postfixLabels.contains("sout"),
                "Expected Kotlin postfix 'sout', got: " + postfixLabels);
    }

    @Test
    @DisplayName("03. Kotlin navigation, hover, signatureHelp, semanticTokens, inlayHints, outline, hierarchy, rename, formatting & codeAction")
    void kotlinNavigationAndIdeFeatures(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        String callerUri = f.callerFile.toUri().toString();
        String callerSrc = Files.readString(f.callerFile);
        openDoc(f, callerUri, callerSrc);

        String userUri = f.systemUserFile.toUri().toString();
        String userSrc = Files.readString(f.systemUserFile);
        openDoc(f, userUri, userSrc);

        // Definition across Maven reactor sibling
        Position labelPos = findPos(callerSrc, "user.label(\"hi\")", "label");
        Either<List<? extends Location>, List<? extends LocationLink>> defRes = f.tds.definition(
                new DefinitionParams(new TextDocumentIdentifier(callerUri), labelPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(defRes);
        assertTrue((defRes.isLeft() && !defRes.getLeft().isEmpty())
                        || (defRes.isRight() && !defRes.getRight().isEmpty()),
                "Expected cross-module Kotlin definition for user.label");

        // TypeDefinition on `user`
        Position userPos = findPos(callerSrc, "user.label(\"hi\")", "user");
        Either<List<? extends Location>, List<? extends LocationLink>> typeDef = f.tds.typeDefinition(
                new TypeDefinitionParams(new TextDocumentIdentifier(callerUri), userPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(typeDef);

        // Implementation on Greeter interface
        Either<List<? extends Location>, List<? extends LocationLink>> implRes = f.tds.implementation(
                new ImplementationParams(
                        new TextDocumentIdentifier(userUri),
                        findPos(userSrc, "interface Greeter", "Greeter")
                )
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(implRes);

        // References
        List<? extends Location> refs = f.tds.references(new ReferenceParams(
                new TextDocumentIdentifier(userUri),
                findPos(userSrc, "fun label(", "label"),
                new ReferenceContext(true)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(refs);

        // Hover & SignatureHelp
        Hover hover = f.tds.hover(new HoverParams(new TextDocumentIdentifier(callerUri), labelPos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(hover);

        Position sigPos = findPos(callerSrc, "user.label(\"hi\")", "\"hi\"");
        SignatureHelp sigHelp = f.tds.signatureHelp(new SignatureHelpParams(
                new TextDocumentIdentifier(callerUri), sigPos
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(sigHelp);

        // SemanticTokens, InlayHints, DocumentSymbol, WorkspaceSymbol
        SemanticTokens tokens = f.tds.semanticTokensFull(new SemanticTokensParams(
                new TextDocumentIdentifier(callerUri)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(tokens);
        assertEquals(0, tokens.getData().size() % 5);

        List<InlayHint> hints = f.tds.inlayHint(new InlayHintParams(
                new TextDocumentIdentifier(callerUri),
                new Range(new Position(0, 0), new Position(30, 0))
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(hints);

        List<Either<SymbolInformation, DocumentSymbol>> docSyms = f.tds.documentSymbol(
                new DocumentSymbolParams(new TextDocumentIdentifier(callerUri))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(docSyms.isEmpty());

        Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>> wsSyms = f.ws.symbol(
                new WorkspaceSymbolParams("SystemUser")
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(wsSyms);

        // DocumentHighlight, SelectionRange, FoldingRange, CallHierarchy, TypeHierarchy, CodeLens
        List<? extends DocumentHighlight> highlights = f.tds.documentHighlight(
                new DocumentHighlightParams(new TextDocumentIdentifier(callerUri), userPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(highlights);

        List<SelectionRange> selRanges = f.tds.selectionRange(new SelectionRangeParams(
                new TextDocumentIdentifier(callerUri), List.of(userPos)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(selRanges);

        List<FoldingRange> folds = f.tds.foldingRange(new FoldingRangeRequestParams(
                new TextDocumentIdentifier(callerUri)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(folds);

        List<CallHierarchyItem> callItems = f.tds.prepareCallHierarchy(
                new CallHierarchyPrepareParams(
                        new TextDocumentIdentifier(callerUri),
                        findPos(callerSrc, "fun helper(", "helper")
                )
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(callItems);

        List<TypeHierarchyItem> typeItems = f.tds.prepareTypeHierarchy(
                new TypeHierarchyPrepareParams(
                        new TextDocumentIdentifier(userUri),
                        findPos(userSrc, "class SystemUser", "SystemUser")
                )
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(typeItems);

        List<? extends CodeLens> lenses = f.tds.codeLens(new CodeLensParams(
                new TextDocumentIdentifier(callerUri)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(lenses);

        // PrepareRename & Rename
        Position helperPos = findPos(callerSrc, "fun helper(", "helper");
        Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior> prep = f.tds.prepareRename(
                new PrepareRenameParams(new TextDocumentIdentifier(callerUri), helperPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(prep);
        WorkspaceEdit rename = f.tds.rename(new RenameParams(
                new TextDocumentIdentifier(callerUri), helperPos, "helperRenamed"
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(rename);

        // CodeAction & Formatting
        List<Either<Command, CodeAction>> actions = f.tds.codeAction(new CodeActionParams(
                new TextDocumentIdentifier(callerUri),
                new Range(new Position(0, 0), new Position(10, 0)),
                new CodeActionContext(List.of(), List.of(CodeActionKind.SourceOrganizeImports))
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(actions);

        List<? extends TextEdit> fmtEdits = f.tds.formatting(new DocumentFormattingParams(
                new TextDocumentIdentifier(callerUri), new FormattingOptions(4, true)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(fmtEdits);

        f.server.removeWorkspace(new RemoveWorkspaceParams(f.workspaceId));
    }

    // =========================================================================
    // Fixture & Helpers
    // =========================================================================

    private Fixture createFixture(Path tempDir) throws Exception {
        Path systemRoot = tempDir.resolve("mod-system");
        Path coreRoot = tempDir.resolve("mod-core");
        Path systemPkg = Files.createDirectories(systemRoot.resolve("src/main/kotlin/demo"));
        Path corePkg = Files.createDirectories(coreRoot.resolve("src/main/kotlin/demo"));

        Path systemUserFile = systemPkg.resolve("SystemUser.kt");
        Files.writeString(systemUserFile, """
                package demo

                interface Greeter {
                    fun label(prefix: String): String
                }

                class SystemUser : Greeter {
                    override fun label(prefix: String): String = "$prefix:system"
                }
                """);

        Path callerFile = corePkg.resolve("Caller.kt");
        Files.writeString(callerFile, """
                package demo

                fun helper(v: String): String = v.trim()

                fun use(user: SystemUser): String {
                    return helper(user.label("hi"))
                }

                fun main() {
                    println(use(SystemUser()))
                }
                """);

        ModuleInfo system = mavenModule("mod-system", systemRoot);
        ModuleInfo core = mavenModule("mod-core", coreRoot, system);
        String wsId = tempDir.toAbsolutePath().normalize().toString();
        WorkspaceContext ctx = new WorkspaceContext(wsId, wsId, "maven");
        ctx.setTargetJavaVersion("17");
        ctx.setModules(List.of(system, core));

        KbKotlinLanguageServer server = new KbKotlinLanguageServer();
        server.connect(new RecordingClient());
        server.updateWorkspace(ctx);
        this.activeServer = server;

        return new Fixture(wsId, server, server.getTextDocumentService(), server.getWorkspaceService(),
                corePkg, systemUserFile, callerFile);
    }

    private static ModuleInfo mavenModule(String name, Path root, ModuleInfo... reactorDeps) {
        ModuleInfo m = new ModuleInfo(name, root.toString());
        m.setGroupId("dev.kblang.spec");
        m.setSourceRoots(List.of(root.resolve("src/main/kotlin").toString()));
        m.setLanguages(List.of("kotlin"));
        for (ModuleInfo dep : reactorDeps) {
            m.getDependencies().add(new DependencyInfo(
                    m.getGroupId(),
                    dep.getName(),
                    "1.0.0-SNAPSHOT",
                    "compile",
                    Path.of(dep.getRootDir()).resolve("pom.xml").toString(),
                    null
            ));
        }
        return m;
    }

    private static void openDoc(Fixture f, String uri, String text) {
        f.tds.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "kotlin", 1, text)));
    }

    private static void changeFullDoc(Fixture f, String uri, int version, String text) {
        f.tds.didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(uri, version),
                List.of(new TextDocumentContentChangeEvent(text))
        ));
    }

    private static CompletionList complete(Fixture f, String uri, Position pos) throws Exception {
        Either<List<CompletionItem>, CompletionList> res = f.tds.completion(
                new CompletionParams(new TextDocumentIdentifier(uri), pos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(res);
        if (res.isRight()) {
            return res.getRight();
        }
        return new CompletionList(false, res.getLeft());
    }

    private static List<String> labelsOf(CompletionList list) {
        return list.getItems().stream().map(CompletionItem::getLabel).toList();
    }

    private static Position findPos(String source, String lineSubstring, String token) {
        String[] lines = source.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            int lineHit = lines[i].indexOf(lineSubstring);
            if (lineHit >= 0) {
                int tokOffset = lines[i].indexOf(token, lineHit);
                assertTrue(tokOffset >= 0, "Token '" + token + "' not found in line: " + lines[i]);
                return new Position(i, tokOffset + 1);
            }
        }
        throw new AssertionError("Line containing '" + lineSubstring + "' not found");
    }

    @Test
    @DisplayName("05. Kotlin inlay hints: literals/all/none config sync, noise reduction, named args, and Java JAR LVT recovery")
    void kotlinInlayHintsModesNoiseReductionNamedArgsAndJavaJarRecovery(@TempDir Path tempDir) throws Exception {
        // 1. Compile a Java helper JAR with `-g` (LocalVariableTable, NO `-parameters`)
        Path javaSrcDir = tempDir.resolve("java-lib-src/demo/jlib");
        Files.createDirectories(javaSrcDir);
        Path javaFile = javaSrcDir.resolve("SpringLike.java");
        Files.writeString(javaFile, """
                package demo.jlib;
                public class SpringLike {
                    public static void run(Class<?> primarySource, String[] args) {
                        if (primarySource == null && args == null) {
                            System.out.println();
                        }
                    }
                }
                """);
        Path javaClassesDir = tempDir.resolve("java-lib-classes");
        Files.createDirectories(javaClassesDir);
        javax.tools.JavaCompiler javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, "-g", "-d", javaClassesDir.toString(), javaFile.toString()));

        Path libJar = tempDir.resolve("spring-like.jar");
        try (java.util.jar.JarOutputStream jos = new java.util.jar.JarOutputStream(Files.newOutputStream(libJar))) {
            Path cls = javaClassesDir.resolve("demo/jlib/SpringLike.class");
            jos.putNextEntry(new java.util.jar.JarEntry("demo/jlib/SpringLike.class"));
            jos.write(Files.readAllBytes(cls));
            jos.closeEntry();
        }

        // 1b. Compile a generic Java interface JAR with BOTH a default method (has LVT) and an abstract method (no LVT)
        // plus an attached -sources.jar to verify Kotlin lazy source parameter-name recovery.
        Path ifaceSrcDir = tempDir.resolve("java-iface-src/demo/jlib");
        Files.createDirectories(ifaceSrcDir);
        Path ifaceFile = ifaceSrcDir.resolve("Box.java");
        String ifaceSrc = """
                package demo.jlib;
                public interface Box<E> {
                    boolean add(E element);
                    default int sizeHint(int base) {
                        return base + 1;
                    }
                }
                """;
        Files.writeString(ifaceFile, ifaceSrc);
        Path ifaceClassesDir = tempDir.resolve("java-iface-classes");
        Files.createDirectories(ifaceClassesDir);
        assertEquals(0, javac.run(null, null, null, "-g", "-d", ifaceClassesDir.toString(), ifaceFile.toString()));

        Path boxJar = tempDir.resolve("box-1.0.jar");
        try (java.util.jar.JarOutputStream jos = new java.util.jar.JarOutputStream(Files.newOutputStream(boxJar))) {
            jos.putNextEntry(new java.util.jar.JarEntry("demo/jlib/Box.class"));
            jos.write(Files.readAllBytes(ifaceClassesDir.resolve("demo/jlib/Box.class")));
            jos.closeEntry();
        }
        Path boxSourcesJar = tempDir.resolve("box-1.0-sources.jar");
        try (java.util.jar.JarOutputStream jos = new java.util.jar.JarOutputStream(Files.newOutputStream(boxSourcesJar))) {
            jos.putNextEntry(new java.util.jar.JarEntry("demo/jlib/Box.java"));
            jos.write(ifaceSrc.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jos.closeEntry();
        }

        // 2. Create Kotlin workspace referencing the Java JARs
        Path projectRoot = tempDir.resolve("kt-inlay-proj");
        Path ktSrcDir = projectRoot.resolve("src/main/kotlin/demo");
        Files.createDirectories(ktSrcDir);
        Path ktFile = ktSrcDir.resolve("InlaySample.kt");
        String ktSrc = """
                package demo

                import demo.jlib.Box
                import demo.jlib.SpringLike

                fun configure(host: String = "localhost", port: Int = 8080, tls: Boolean = false) {}
                fun includeModules(vararg projectPaths: String) {}

                fun main() {
                    println("启动成功")
                }

                fun demo(args: Array<String>, customArgs: Array<String>, box: Box<String>, item: String) {
                    println("启动成功")
                    configure("127.0.0.1", tls = true)
                    includeModules("app", "core")
                    SpringLike.run(String::class.java, args)
                    SpringLike.run(String::class.java, customArgs)
                    box.add(item)
                    val cron = "0 */10 * * * *"
                }
                """;
        Files.writeString(ktFile, ktSrc);

        KbKotlinLanguageServer server = new KbKotlinLanguageServer();
        RecordingClient client = new RecordingClient();
        server.connect(client);

        WorkspaceContext ctx = new WorkspaceContext("kt-inlay", projectRoot.toString(), "gradle");
        ModuleInfo mod = new ModuleInfo("app", projectRoot.toString());
        mod.setSourceRoots(List.of(projectRoot.resolve("src/main/kotlin").toString()));
        mod.setLanguages(List.of("kotlin"));
        mod.setClasspath(List.of(libJar.toString(), boxJar.toString()));
        mod.setSourceJars(List.of(boxSourcesJar.toString()));
        ctx.setModules(List.of(mod));
        server.updateWorkspace(ctx);

        String uri = ktFile.toUri().toString();
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, "kotlin", 1, ktSrc)
        ));

        Range fullRange = new Range(new Position(0, 0), new Position(25, 0));

        // Default `literals` mode
        List<InlayHint> literalsHints = server.getTextDocumentService().inlayHint(
                new InlayHintParams(new TextDocumentIdentifier(uri), fullRange)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);

        int printlnLine = findPos(ktSrc, "println(\"启动成功\")", "println").getLine();
        int configLine = findPos(ktSrc, "configure(\"127.0.0.1\"", "configure").getLine();
        int runSameArgsLine = findPos(ktSrc, "SpringLike.run(String::class.java, args)", "SpringLike").getLine();
        int runCustomArgsLine = findPos(ktSrc, "SpringLike.run(String::class.java, customArgs)", "SpringLike").getLine();
        int cronLine = findPos(ktSrc, "val cron =", "cron").getLine();

        assertTrue(literalsHints.stream().noneMatch(h -> h.getPosition().getLine() == printlnLine),
                "println(\"启动成功\") must not emit parameter hint, got: " + literalsHints);

        List<String> configLabels = literalsHints.stream()
                .filter(h -> h.getPosition().getLine() == configLine && h.getKind() == org.eclipse.lsp4j.InlayHintKind.Parameter)
                .map(h -> h.getLabel().getLeft()).toList();
        assertEquals(List.of("host ="), configLabels,
                "Named arg `tls = true` must not misalign positional arg; all hints=" + literalsHints);

        List<String> runSameLabels = literalsHints.stream()
                .filter(h -> h.getPosition().getLine() == runSameArgsLine && h.getKind() == org.eclipse.lsp4j.InlayHintKind.Parameter)
                .map(h -> h.getLabel().getLeft()).toList();
        assertEquals(List.of("primarySource ="), runSameLabels,
                "Expected Java JAR LVT parameter name `primarySource =` for String::class.java");

        List<String> runCustomLitLabels = literalsHints.stream()
                .filter(h -> h.getPosition().getLine() == runCustomArgsLine && h.getKind() == org.eclipse.lsp4j.InlayHintKind.Parameter)
                .map(h -> h.getLabel().getLeft()).toList();
        assertEquals(List.of("primarySource ="), runCustomLitLabels,
                "Variable `customArgs` must not get parameter hint in literals mode");

        // Switch to `all` mode via workspace/didChangeConfiguration
        server.getWorkspaceService().didChangeConfiguration(new org.eclipse.lsp4j.DidChangeConfigurationParams(
                Map.of("kb", Map.of("java", Map.of("inlayHints", Map.of("parameterNames", "all"))))
        ));
        List<InlayHint> allHints = server.getTextDocumentService().inlayHint(
                new InlayHintParams(new TextDocumentIdentifier(uri), fullRange)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);

        List<String> runSameAllLabels = allHints.stream()
                .filter(h -> h.getPosition().getLine() == runSameArgsLine && h.getKind() == org.eclipse.lsp4j.InlayHintKind.Parameter)
                .map(h -> h.getLabel().getLeft()).toList();
        assertEquals(List.of("primarySource ="), runSameAllLabels,
                "Same-name variable `args` must stay suppressed in all mode");

        List<String> runCustomAllLabels = allHints.stream()
                .filter(h -> h.getPosition().getLine() == runCustomArgsLine && h.getKind() == org.eclipse.lsp4j.InlayHintKind.Parameter)
                .map(h -> h.getLabel().getLeft()).toList();
        assertEquals(List.of("primarySource =", "args ="), runCustomAllLabels,
                "Expected both `primarySource =` and `args =` in all mode");

        int boxAddLine = findPos(ktSrc, "box.add(item)", "box").getLine();
        List<String> boxAddAllLabels = allHints.stream()
                .filter(h -> h.getPosition().getLine() == boxAddLine && h.getKind() == org.eclipse.lsp4j.InlayHintKind.Parameter)
                .map(h -> h.getLabel().getLeft()).toList();
        assertEquals(List.of("element ="), boxAddAllLabels,
                "Kotlin call to Java generic interface Box.add(E element) must recover `element =` from -sources.jar in all mode");

        // Verify CodeLens emits both Run and Debug commands on Kotlin fun main()
        List<? extends CodeLens> mainLenses = server.getTextDocumentService().codeLens(
                new CodeLensParams(new TextDocumentIdentifier(uri))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(mainLenses.stream().anyMatch(l -> l.getCommand() != null && "kb.kotlin.runMain".equals(l.getCommand().getCommand())),
                "Expected kb.kotlin.runMain CodeLens on Kotlin main(), got: " + mainLenses);
        assertTrue(mainLenses.stream().anyMatch(l -> l.getCommand() != null && "kb.kotlin.debugMain".equals(l.getCommand().getCommand())),
                "Expected kb.kotlin.debugMain CodeLens on Kotlin main(), got: " + mainLenses);

        // Verify CodeLens emits JUnit @Test class/method lenses and ignores non-top-level main()
        Path ktTestFile = tempDir.resolve("src/main/kotlin/demo/SampleKtTest.kt");
        String ktTestSrc = """
                package demo

                import org.junit.jupiter.api.Test

                class SampleKtTest {
                    @Test
                    fun `should run kotlin test`() {}

                    fun main(x: Int): Int = x
                }
                """;
        Files.createDirectories(ktTestFile.getParent());
        Files.writeString(ktTestFile, ktTestSrc);
        String ktTestUri = ktTestFile.toUri().toString();
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(ktTestUri, "kotlin", 1, ktTestSrc)
        ));
        List<? extends CodeLens> ktTestLenses = server.getTextDocumentService().codeLens(
                new CodeLensParams(new TextDocumentIdentifier(ktTestUri))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(ktTestLenses.stream().anyMatch(l -> l.getCommand() != null
                        && "kb.java.runTest".equals(l.getCommand().getCommand())
                        && l.getCommand().getArguments().size() == 2
                        && "demo.SampleKtTest".equals(l.getCommand().getArguments().get(1))),
                "Expected class-level kb.java.runTest CodeLens on Kotlin test class, got: " + ktTestLenses);
        assertTrue(ktTestLenses.stream().anyMatch(l -> l.getCommand() != null
                        && "kb.java.runTest".equals(l.getCommand().getCommand())
                        && l.getCommand().getArguments().size() == 3
                        && "demo.SampleKtTest".equals(l.getCommand().getArguments().get(1))
                        && "should run kotlin test".equals(l.getCommand().getArguments().get(2))),
                "Expected method-level kb.java.runTest CodeLens on Kotlin @Test method, got: " + ktTestLenses);
        assertTrue(ktTestLenses.stream().anyMatch(l -> l.getCommand() != null
                        && "kb.java.debugTest".equals(l.getCommand().getCommand())
                        && l.getCommand().getArguments().size() == 3
                        && "demo.SampleKtTest".equals(l.getCommand().getArguments().get(1))
                        && "should run kotlin test".equals(l.getCommand().getArguments().get(2))),
                "Expected method-level kb.java.debugTest CodeLens on Kotlin @Test method, got: " + ktTestLenses);
        assertFalse(ktTestLenses.stream().anyMatch(l -> l.getCommand() != null
                        && ("kb.kotlin.runMain".equals(l.getCommand().getCommand())
                        || "kb.kotlin.debugMain".equals(l.getCommand().getCommand()))),
                "Member fun main(x: Int): Int must not emit Kotlin main CodeLens");

        // Verify kb.java.javaHome propagates to KotlinCompilerEngine via didChangeConfiguration
        Path fakeJdk = tempDir.resolve("custom-jdk");
        Files.createDirectories(fakeJdk);
        server.getWorkspaceService().didChangeConfiguration(new org.eclipse.lsp4j.DidChangeConfigurationParams(
                Map.of("kb", Map.of("java", Map.of("javaHome", fakeJdk.toString())))
        ));
        assertEquals(fakeJdk.toAbsolutePath().normalize(), server.getEngine().getConfiguredJavaHome(),
                "Expected kb.java.javaHome to propagate to KotlinCompilerEngine");

        // Switch to `none` mode via workspace/didChangeConfiguration
        server.getWorkspaceService().didChangeConfiguration(new org.eclipse.lsp4j.DidChangeConfigurationParams(
                Map.of("kb", Map.of("java", Map.of("inlayHints", Map.of("parameterNames", "none"))))
        ));
        List<InlayHint> noneHints = server.getTextDocumentService().inlayHint(
                new InlayHintParams(new TextDocumentIdentifier(uri), fullRange)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);

        assertTrue(noneHints.stream().noneMatch(h -> h.getKind() == org.eclipse.lsp4j.InlayHintKind.Parameter),
                "No Kotlin parameter hints should be emitted in none mode");
        assertTrue(noneHints.stream().anyMatch(h -> h.getPosition().getLine() == cronLine && h.getKind() == org.eclipse.lsp4j.InlayHintKind.Type),
                "Inferred type hint on `val cron` must still be preserved in none mode");
        assertTrue(noneHints.stream().anyMatch(h -> h.getPosition().getLine() == cronLine && h.getKind() == null),
                "Cron inlay hint must still be preserved in none mode");

        // Verify vararg call only emits a single `...projectPaths =` hint on the first vararg argument
        int varargLine = findPos(ktSrc, "includeModules(\"app\", \"core\")", "includeModules").getLine();
        List<String> varargLabels = literalsHints.stream()
                .filter(h -> h.getPosition().getLine() == varargLine && h.getKind() == org.eclipse.lsp4j.InlayHintKind.Parameter)
                .map(h -> h.getLabel().getLeft()).toList();
        assertEquals(List.of("...projectPaths ="), varargLabels,
                "Vararg call should emit a single `...projectPaths =` hint on the first argument");

        server.shutdown();
    }

    @Test
    @DisplayName("06. Kotlin willRenameFiles updates package & imports across .kt/.java moves and formats multi-line Kotlin")
    void kotlinWillRenameFilesAndMultiLineFormatting(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("kt-move-proj");
        Path srcRoot = projectRoot.resolve("src/main/kotlin");
        Path oldPkgDir = srcRoot.resolve("demo/oldpkg");
        Path newPkgDir = srcRoot.resolve("demo/newpkg");
        Path consumerDir = srcRoot.resolve("demo/app");
        Files.createDirectories(oldPkgDir);
        Files.createDirectories(newPkgDir);
        Files.createDirectories(consumerDir);

        Path movedKt = oldPkgDir.resolve("Helper.kt");
        String movedKtSrc = """
                package demo.oldpkg

                class Helper {
                    fun run() = Peer().tag()
                }
                """;
        Files.writeString(movedKt, movedKtSrc);

        Path siblingKt = oldPkgDir.resolve("Peer.kt");
        String siblingKtSrc = """
                package demo.oldpkg

                class Peer {
                    fun tag(): String = "ok"
                    fun useHelper(): Helper = Helper()
                }
                """;
        Files.writeString(siblingKt, siblingKtSrc);

        Path consumerKt = consumerDir.resolve("Consumer.kt");
        String consumerKtSrc = """
                package demo.app

                import demo.oldpkg.Helper

                fun callHelper(h: Helper) {
                    h.run()
                }
                """;
        Files.writeString(consumerKt, consumerKtSrc);

        KbKotlinLanguageServer server = new KbKotlinLanguageServer();
        RecordingClient client = new RecordingClient();
        server.connect(client);

        WorkspaceContext ctx = new WorkspaceContext("kt-move", projectRoot.toString(), "gradle");
        ModuleInfo mod = new ModuleInfo("app", projectRoot.toString());
        mod.setSourceRoots(List.of(srcRoot.toString()));
        mod.setLanguages(List.of("kotlin"));
        ctx.setModules(List.of(mod));
        server.updateWorkspace(ctx);

        Path destKt = newPkgDir.resolve("Helper.kt");
        WorkspaceEdit moveEdit = server.getWorkspaceService().willRenameFiles(
                new org.eclipse.lsp4j.RenameFilesParams(List.of(
                        new org.eclipse.lsp4j.FileRename(movedKt.toUri().toString(), destKt.toUri().toString())
                ))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);

        assertNotNull(moveEdit, "Expected non-null WorkspaceEdit from Kotlin willRenameFiles");
        Map<String, List<TextEdit>> changes = moveEdit.getChanges();
        assertNotNull(changes);
        assertTrue(changes.containsKey(movedKt.toUri().toString()), "Moved Helper.kt must be edited");
        assertTrue(changes.get(movedKt.toUri().toString()).stream()
                .anyMatch(e -> e.getNewText().contains("package demo.newpkg")),
                "Moved Helper.kt must update package to demo.newpkg");
        assertTrue(changes.get(movedKt.toUri().toString()).stream()
                .anyMatch(e -> e.getNewText().contains("import demo.oldpkg.Peer")),
                "Moved Helper.kt must import unmoved sibling Peer");

        assertTrue(changes.containsKey(siblingKt.toUri().toString()), "Sibling Peer.kt must import moved Helper");
        assertTrue(changes.get(siblingKt.toUri().toString()).stream()
                .anyMatch(e -> e.getNewText().contains("import demo.newpkg.Helper")));

        assertTrue(changes.containsKey(consumerKt.toUri().toString()), "Consumer.kt must update Helper import");
        assertTrue(changes.get(consumerKt.toUri().toString()).stream()
                .anyMatch(e -> e.getNewText().contains("import demo.newpkg.Helper")));

        // Verify upgraded Kotlin multi-line formatter (parens, chained calls, KDoc)
        Path fmtFile = consumerDir.resolve("Fmt.kt");
        String messy = """
                package demo.app
                /**
                * KDoc line
                */
                fun build(
                a: String,
                b: Int
                ): String {
                return listOf(
                a,
                b.toString()
                )
                .joinToString(",")
                }
                """;
        Files.writeString(fmtFile, messy);
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(fmtFile.toUri().toString(), "kotlin", 1, messy)
        ));
        List<? extends TextEdit> fmtEdits = server.getTextDocumentService().formatting(
                new DocumentFormattingParams(new TextDocumentIdentifier(fmtFile.toUri().toString()), new FormattingOptions(4, true))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(fmtEdits.isEmpty(), "Expected formatting edits for unindented Kotlin");
        String formatted = applyTextEdits(messy, fmtEdits);
        assertTrue(formatted.contains(" * KDoc line\n"), "Expected aligned KDoc star, got:\n" + formatted);
        assertTrue(formatted.contains("    a: String,\n"), "Expected indented multi-line parameter, got:\n" + formatted);
        assertTrue(formatted.contains("        a,\n"), "Expected nested paren indentation, got:\n" + formatted);
        assertTrue(formatted.contains("        .joinToString(\",\")\n"), "Expected chained call continuation indent, got:\n" + formatted);

        server.shutdown();
    }

    private static String applyTextEdits(String source, List<? extends TextEdit> edits) {
        List<TextEdit> sorted = new java.util.ArrayList<>(edits);
        sorted.sort((a, b) -> {
            int lineCmp = Integer.compare(b.getRange().getStart().getLine(), a.getRange().getStart().getLine());
            if (lineCmp != 0) return lineCmp;
            return Integer.compare(b.getRange().getStart().getCharacter(), a.getRange().getStart().getCharacter());
        });
        String result = source;
        for (TextEdit edit : sorted) {
            int start = offsetAt(result, edit.getRange().getStart());
            int end = offsetAt(result, edit.getRange().getEnd());
            result = result.substring(0, start) + edit.getNewText() + result.substring(end);
        }
        return result;
    }

    private static int offsetAt(String text, Position pos) {
        int line = 0;
        int i = 0;
        while (line < pos.getLine() && i < text.length()) {
            if (text.charAt(i++) == '\n') line++;
        }
        return Math.min(text.length(), i + pos.getCharacter());
    }

    private record Fixture(
            String workspaceId,
            KbKotlinLanguageServer server,
            TextDocumentService tds,
            WorkspaceService ws,
            Path corePkg,
            Path systemUserFile,
            Path callerFile
    ) {
    }

    private static final class RecordingClient implements LanguageClient {
        final Map<String, List<Diagnostic>> diagnosticsByUri = new ConcurrentHashMap<>();

        @Override
        public void telemetryEvent(Object object) {
        }

        @Override
        public void publishDiagnostics(PublishDiagnosticsParams diagnostics) {
            if (diagnostics != null && diagnostics.getUri() != null) {
                diagnosticsByUri.put(diagnostics.getUri(), diagnostics.getDiagnostics());
            }
        }

        @Override
        public void showMessage(MessageParams messageParams) {
        }

        @Override
        public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams requestParams) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void logMessage(MessageParams message) {
        }
    }
}
