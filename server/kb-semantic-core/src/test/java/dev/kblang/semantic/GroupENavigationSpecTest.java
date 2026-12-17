package dev.kblang.semantic;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.ResolveJarEntryParams;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams;
import org.eclipse.lsp4j.CallHierarchyPrepareParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.ImplementationParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ReferenceContext;
import org.eclipse.lsp4j.ReferenceParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TypeDefinitionParams;
import org.eclipse.lsp4j.TypeHierarchyItem;
import org.eclipse.lsp4j.TypeHierarchyPrepareParams;
import org.eclipse.lsp4j.TypeHierarchySubtypesParams;
import org.eclipse.lsp4j.TypeHierarchySupertypesParams;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Group E specification tests for {@code kb-java-server}:
 * complete coverage of E1–E7 in {@code docs/lsp-capability-spec.md}.
 */
class GroupENavigationSpecTest {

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
    @DisplayName("E1 & E2: Definition covers sibling/transitive/generated/JAR-sources/JAR-decompile/JDK/constructor/overloads + virtual secondary nav")
    void e1_e2_definitionAllTargetsOverloadsConstructorsAndVirtualSecondaryNav(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        String appUri = f.appServiceFile.toUri().toString();
        String appSrc = Files.readString(f.appServiceFile);
        openDoc(f, appUri, appSrc);

        // 1. Direct sibling & transitive sibling
        List<Location> sysDef = def(f, appUri, findPos(appSrc, "user.displayName()", "displayName"));
        assertTrue(sysDef.get(0).getUri().endsWith("/mod-system/src/main/java/system/SysUser.java"));

        List<Location> baseDef = def(f, appUri, findPos(appSrc, "user.entityId()", "entityId"));
        assertTrue(baseDef.get(0).getUri().endsWith("/mod-common/src/main/java/common/BaseEntity.java"));

        // 2. Constructor jump (`new SysUser("Bob")`)
        List<Location> ctorDef = def(f, appUri, findPos(appSrc, "new SysUser(\"Bob\")", "SysUser"));
        assertFalse(ctorDef.isEmpty());
        assertTrue(ctorDef.get(0).getUri().endsWith("SysUser.java"));

        // 3. Overload disambiguation: format(String) vs format(String, int) jump to distinct lines
        List<Location> ov1 = def(f, appUri, findPos(appSrc, "user.format(\"a\")", "format"));
        List<Location> ov2 = def(f, appUri, findPos(appSrc, "user.format(\"a\", 2)", "format"));
        assertFalse(ov1.isEmpty());
        assertFalse(ov2.isEmpty());
        assertNotEquals(ov1.get(0).getRange().getStart().getLine(), ov2.get(0).getRange().getStart().getLine(),
                "Overloaded methods must disambiguate to their respective declarations");

        // 4. Generated source root
        List<Location> genDef = def(f, appUri, findPos(appSrc, "GenMeta.NAME", "GenMeta"));
        assertTrue(genDef.get(0).getUri().contains("generated-sources"));

        // 5. JAR with -sources.jar -> real source (not decompiled)
        List<Location> srcJarDef = def(f, appUri, findPos(appSrc, "SourcedUtil.wrap", "wrap"));
        ResolveJarEntryResult srcJarRes = f.server.resolveJarEntry(
                new ResolveJarEntryParams(srcJarDef.get(0).getUri())
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(srcJarRes.isDecompiled());
        assertTrue(srcJarRes.getContent().contains("wrap"));

        // 6. Binary JAR without sources -> kb-jar:// decompiled + E2 secondary navigation/hover/outline inside virtual doc
        List<Location> binJarDef = def(f, appUri, findPos(appSrc, "BinUtil.compute", "compute"));
        String virtualUri = binJarDef.get(0).getUri();
        assertTrue(virtualUri.startsWith("kb-jar://"));
        ResolveJarEntryResult decompiled = f.server.resolveJarEntry(
                new ResolveJarEntryParams(virtualUri)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(decompiled.isDecompiled());
        assertTrue(decompiled.getContent().contains("BinHelper"));

        // E2: Open virtual document and run documentSymbol + hover + secondary definition inside it
        openDoc(f, virtualUri, decompiled.getContent());
        List<Either<SymbolInformation, DocumentSymbol>> vSymbols = f.server.getTextDocumentService()
                .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(virtualUri)))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(vSymbols.isEmpty(), "Virtual kb-jar:// document must provide DocumentSymbol outline");

        Position helperInVirtual = findPos(decompiled.getContent(), "BinHelper", "BinHelper");
        Hover vHover = f.server.getTextDocumentService()
                .hover(new HoverParams(new TextDocumentIdentifier(virtualUri), helperInVirtual))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(vHover, "Virtual kb-jar:// document must support Hover");

        List<Location> secondaryDef = def(f, virtualUri, helperInVirtual);
        assertFalse(secondaryDef.isEmpty(), "Virtual kb-jar:// document must support secondary Go-to-Definition");
        assertTrue(secondaryDef.get(0).getUri().contains("BinHelper.class"),
                "Expected secondary jump to BinHelper.class, got: " + secondaryDef.get(0).getUri());

        // 7. JDK definition
        List<Location> jdkDef = def(f, appUri, findPos(appSrc, "String s =", "String"));
        assertFalse(jdkDef.isEmpty());
    }

    @Test
    @DisplayName("E8: Definition and hover inside annotation single-element and named arguments (e.g. @Order(Ordered.HIGHEST_PRECEDENCE))")
    void e8_definitionInsideAnnotationArguments(@TempDir Path tempDir) throws Exception {
        Path libJar = buildMultiClassJar(
                tempDir.resolve("jars/order-lib"),
                "order-lib-1.0.jar",
                List.of(
                        new SourceEntry("org/example/Order.java", """
                                package org.example;
                                import java.lang.annotation.Retention;
                                import java.lang.annotation.RetentionPolicy;
                                @Retention(RetentionPolicy.RUNTIME)
                                public @interface Order {
                                    int value() default Ordered.LOWEST_PRECEDENCE;
                                }
                                """),
                        new SourceEntry("org/example/Ordered.java", """
                                package org.example;
                                public interface Ordered {
                                    int HIGHEST_PRECEDENCE = Integer.MIN_VALUE;
                                    int LOWEST_PRECEDENCE = Integer.MAX_VALUE;
                                }
                                """)
                ),
                true
        );

        Path modRoot = tempDir.resolve("mod-ann");
        Path pkg = modRoot.resolve("src/main/java/demo");
        Files.createDirectories(pkg);

        Path localConst = pkg.resolve("LocalConst.java");
        Files.writeString(localConst, """
                package demo;
                public interface LocalConst {
                    int PRIORITY = 10;
                }
                """);

        Path demoFile = pkg.resolve("DemoFilter.java");
        String demoSrc = """
                package demo;

                import org.example.Order;
                import org.example.Ordered;
                import static org.example.Ordered.LOWEST_PRECEDENCE;

                @Order(Ordered.HIGHEST_PRECEDENCE)
                public class DemoFilter {

                    @Order(value = LocalConst.PRIORITY)
                    public void named() {
                    }

                    @Order(LOWEST_PRECEDENCE)
                    public void staticImported() {
                    }
                }
                """;
        Files.writeString(demoFile, demoSrc);

        ModuleInfo mod = mavenModule("mod-ann", modRoot);
        mod.setClasspath(List.of(libJar.toString()));
        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ctx.setModules(List.of(mod));

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        server.updateWorkspace(ctx);
        this.activeServer = server;
        Fixture f = new Fixture(server, localConst, demoFile);

        String demoUri = demoFile.toUri().toString();
        openDoc(f, demoUri, demoSrc);

        // 1. @Order(Ordered.HIGHEST_PRECEDENCE): jump to HIGHEST_PRECEDENCE constant in Ordered
        List<Location> constDef = def(f, demoUri, findPos(demoSrc, "@Order(Ordered.HIGHEST_PRECEDENCE)", "HIGHEST_PRECEDENCE"));
        assertFalse(constDef.isEmpty(), "Expected definition for Ordered.HIGHEST_PRECEDENCE inside @Order(...)");
        assertTrue(constDef.get(0).getUri().contains("Ordered"), "Expected Ordered.java, got: " + constDef);
        assertEquals(2, constDef.get(0).getRange().getStart().getLine(),
                "Expected line of HIGHEST_PRECEDENCE field in Ordered.java, got: " + constDef);

        // 2. @Order(Ordered.HIGHEST_PRECEDENCE): jump to Ordered type itself
        List<Location> typeDef = def(f, demoUri, findPos(demoSrc, "@Order(Ordered.HIGHEST_PRECEDENCE)", "Ordered"));
        assertFalse(typeDef.isEmpty(), "Expected definition for Ordered inside @Order(...)");
        assertTrue(typeDef.get(0).getUri().contains("Ordered"), "Expected Ordered.java, got: " + typeDef);
        assertEquals(1, typeDef.get(0).getRange().getStart().getLine(),
                "Expected line of Ordered interface declaration, got: " + typeDef);

        // 3. @Order(value = LocalConst.PRIORITY): jump to local workspace constant
        List<Location> localDef = def(f, demoUri, findPos(demoSrc, "@Order(value = LocalConst.PRIORITY)", "PRIORITY"));
        assertFalse(localDef.isEmpty(), "Expected definition for LocalConst.PRIORITY inside @Order(value = ...)");
        assertTrue(localDef.get(0).getUri().endsWith("LocalConst.java"), "Expected LocalConst.java, got: " + localDef);
        assertEquals(2, localDef.get(0).getRange().getStart().getLine(),
                "Expected line of PRIORITY constant, got: " + localDef);

        // 4. @Order(LOWEST_PRECEDENCE): static-imported constant in single-element annotation
        List<Location> staticConstDef = def(f, demoUri, findPos(demoSrc, "@Order(LOWEST_PRECEDENCE)", "LOWEST_PRECEDENCE"));
        assertFalse(staticConstDef.isEmpty(), "Expected definition for static-imported LOWEST_PRECEDENCE inside @Order(...)");
        assertTrue(staticConstDef.get(0).getUri().contains("Ordered"), "Expected Ordered.java, got: " + staticConstDef);
        assertEquals(3, staticConstDef.get(0).getRange().getStart().getLine(),
                "Expected line of LOWEST_PRECEDENCE field, got: " + staticConstDef);

        // 5. Hover on Ordered.HIGHEST_PRECEDENCE inside @Order(...)
        Hover hover = server.getTextDocumentService().hover(
                new HoverParams(new TextDocumentIdentifier(demoUri),
                        findPos(demoSrc, "@Order(Ordered.HIGHEST_PRECEDENCE)", "HIGHEST_PRECEDENCE"))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(hover, "Expected hover for Ordered.HIGHEST_PRECEDENCE inside @Order(...)");
        assertTrue(hover.getContents().getRight().getValue().contains("HIGHEST_PRECEDENCE"),
                "Hover should describe HIGHEST_PRECEDENCE, got: " + hover.getContents());
    }

    @Test
    @DisplayName("E3, E4 & E5: TypeDefinition, cross-module Implementation (class & method), and polymorphic References with includeDeclaration")
    void e3_e4_e5_typeDefinitionImplementationAndPolymorphicReferences(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        String appUri = f.appServiceFile.toUri().toString();
        String appSrc = Files.readString(f.appServiceFile);
        String contractUri = f.contractFile.toUri().toString();
        String contractSrc = Files.readString(f.contractFile);
        openDoc(f, appUri, appSrc);
        openDoc(f, contractUri, contractSrc);

        // E3: typeDefinition on variable `user` jumps to mod-system SysUser
        List<Location> typeDef = unwrap(f.server.getTextDocumentService().typeDefinition(
                new TypeDefinitionParams(new TextDocumentIdentifier(appUri), findPos(appSrc, "user.displayName()", "user"))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS));
        assertFalse(typeDef.isEmpty());
        assertTrue(typeDef.get(0).getUri().endsWith("SysUser.java"));

        // E4: implementation on interface GreeterContract -> AppService
        List<Location> classImpls = unwrap(f.server.getTextDocumentService().implementation(
                new ImplementationParams(new TextDocumentIdentifier(contractUri),
                        findPos(contractSrc, "interface GreeterContract", "GreeterContract"))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS));
        assertTrue(classImpls.stream().anyMatch(l -> l.getUri().endsWith("AppService.java")),
                "Expected AppService as implementation of GreeterContract, got: " + classImpls);

        // E4: implementation on interface method greet() -> AppService.greet()
        Position greetDecl = findPos(contractSrc, "String greet(", "greet");
        List<Location> methodImpls = unwrap(f.server.getTextDocumentService().implementation(
                new ImplementationParams(new TextDocumentIdentifier(contractUri), greetDecl)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS));
        assertTrue(methodImpls.stream().anyMatch(l -> l.getUri().endsWith("AppService.java")),
                "Expected AppService.greet as method implementation, got: " + methodImpls);

        // E5: references with includeDeclaration=true vs false, including polymorphic call on AppService
        List<? extends Location> refsWithDecl = f.server.getTextDocumentService().references(new ReferenceParams(
                new TextDocumentIdentifier(contractUri), greetDecl, new ReferenceContext(true)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        List<? extends Location> refsNoDecl = f.server.getTextDocumentService().references(new ReferenceParams(
                new TextDocumentIdentifier(contractUri), greetDecl, new ReferenceContext(false)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);

        assertTrue(refsWithDecl.size() > refsNoDecl.size(),
                "includeDeclaration=true must include declaration (" + refsWithDecl.size() + " vs " + refsNoDecl.size() + ")");
        assertTrue(refsNoDecl.stream().anyMatch(l -> l.getUri().endsWith("AppRunner.java")),
                "Expected reference in AppRunner.java, got: " + refsNoDecl);
    }

    @Test
    @DisplayName("E6 & E7: DocumentSymbol, WorkspaceSymbol, cross-module CallHierarchy, and cross-module TypeHierarchy")
    void e6_e7_symbolsCallHierarchyAndCrossModuleTypeHierarchy(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        f.server.getGlobalClassIndex().reindexWorkspaceSync(f.server.getWorkspaceIndex());

        String appUri = f.appServiceFile.toUri().toString();
        String appSrc = Files.readString(f.appServiceFile);
        String contractUri = f.contractFile.toUri().toString();
        String contractSrc = Files.readString(f.contractFile);
        openDoc(f, appUri, appSrc);
        openDoc(f, contractUri, contractSrc);

        // E6: DocumentSymbol & WorkspaceSymbol
        List<Either<SymbolInformation, DocumentSymbol>> outline = f.server.getTextDocumentService()
                .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(appUri)))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(outline.isEmpty());

        Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>> wsSyms = f.server
                .getWorkspaceService().symbol(new WorkspaceSymbolParams("SysUs"))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(wsSyms.isLeft() && wsSyms.getLeft().stream().anyMatch(s -> "SysUser".equals(s.getName())));

        // E7: CallHierarchy incoming (from AppRunner across file!) and outgoing
        Position greetImplPos = findPos(appSrc, "public String greet(", "greet");
        List<CallHierarchyItem> callItems = f.server.getTextDocumentService().prepareCallHierarchy(
                new CallHierarchyPrepareParams(new TextDocumentIdentifier(appUri), greetImplPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(callItems.isEmpty());

        List<CallHierarchyOutgoingCall> outgoing = f.server.getTextDocumentService().callHierarchyOutgoingCalls(
                new CallHierarchyOutgoingCallsParams(callItems.get(0))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(outgoing.isEmpty(), "Expected outgoing calls from AppService.greet");

        Position helperPos = findPos(appSrc, "private String normalize(", "normalize");
        List<CallHierarchyItem> helperItems = f.server.getTextDocumentService().prepareCallHierarchy(
                new CallHierarchyPrepareParams(new TextDocumentIdentifier(appUri), helperPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        List<CallHierarchyIncomingCall> incoming = f.server.getTextDocumentService().callHierarchyIncomingCalls(
                new CallHierarchyIncomingCallsParams(helperItems.get(0))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(incoming.isEmpty(), "Expected incoming call from greet() to normalize()");

        // E7: Cross-module TypeHierarchy supertypes & subtypes
        List<TypeHierarchyItem> appTypeItems = f.server.getTextDocumentService().prepareTypeHierarchy(
                new TypeHierarchyPrepareParams(new TextDocumentIdentifier(appUri),
                        findPos(appSrc, "public class AppService", "AppService"))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        List<TypeHierarchyItem> supers = f.server.getTextDocumentService().typeHierarchySupertypes(
                new TypeHierarchySupertypesParams(appTypeItems.get(0))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(supers.stream().anyMatch(t -> t.getName().contains("GreeterContract")),
                "Expected GreeterContract in supertypes, got: " + supers);

        List<TypeHierarchyItem> contractTypeItems = f.server.getTextDocumentService().prepareTypeHierarchy(
                new TypeHierarchyPrepareParams(new TextDocumentIdentifier(contractUri),
                        findPos(contractSrc, "interface GreeterContract", "GreeterContract"))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        List<TypeHierarchyItem> subs = f.server.getTextDocumentService().typeHierarchySubtypes(
                new TypeHierarchySubtypesParams(contractTypeItems.get(0))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(subs.stream().anyMatch(t -> t.getName().contains("AppService")),
                "Expected cross-module AppService in GreeterContract subtypes, got: " + subs);
    }

    @Test
    @DisplayName("Ctrl+Hover: consecutive String/variable declarations have distinct ranges and annotated class/constructor never underline whole body")
    void ctrlHoverConsecutiveSymbolsAndAnnotatedClassDeclarationBounds(@TempDir Path tempDir) throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src/main/java/demo"));
        Path file = srcDir.resolve("AnnotatedOrderService.java");
        String src = """
                package demo;

                @SuppressWarnings({
                    "AnnotatedOrderService",
                    "unused-long-padding-annotation-value-0123456789012345678901234567890123456789",
                    "unused-long-padding-annotation-value-abcdefabcdefabcdefabcdefabcdefabcdefabcdef",
                    "unused-long-padding-annotation-value-9876543210987654321098765432109876543210"
                })
                public class AnnotatedOrderService {
                    public AnnotatedOrderService() {
                    }

                    void sample() {
                        String a = "A";
                        String b = "B";
                        String c = "C";
                    }
                }
                """;
        Files.writeString(file, src);

        ModuleInfo mod = new ModuleInfo("demo", tempDir.toString());
        mod.setSourceRoots(List.of(tempDir.resolve("src/main/java").toString()));
        mod.setLanguages(List.of("java"));
        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ctx.setModules(List.of(mod));

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        this.activeServer = server;
        server.updateWorkspace(ctx);
        String uri = file.toUri().toString();
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, "java", 1, src)
        ));

        // 1. Consecutive String declarations must each return their own exact 6-char originSelectionRange
        Position strA = findPos(src, "String a = \"A\";", "String");
        Position strB = findPos(src, "String b = \"B\";", "String");
        Position strC = findPos(src, "String c = \"C\";", "String");

        List<? extends LocationLink> linksA = server.getTextDocumentService()
                .definition(new DefinitionParams(new TextDocumentIdentifier(uri), strA))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS).getRight();
        List<? extends LocationLink> linksB = server.getTextDocumentService()
                .definition(new DefinitionParams(new TextDocumentIdentifier(uri), strB))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS).getRight();
        List<? extends LocationLink> linksC = server.getTextDocumentService()
                .definition(new DefinitionParams(new TextDocumentIdentifier(uri), strC))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS).getRight();

        assertEquals(1, linksA.size());
        assertEquals(1, linksB.size());
        assertEquals(1, linksC.size());
        assertEquals(strA.getLine(), linksA.get(0).getOriginSelectionRange().getStart().getLine());
        assertEquals(strB.getLine(), linksB.get(0).getOriginSelectionRange().getStart().getLine());
        assertEquals(strC.getLine(), linksC.get(0).getOriginSelectionRange().getStart().getLine());
        assertEquals(6, linksB.get(0).getOriginSelectionRange().getEnd().getCharacter()
                - linksB.get(0).getOriginSelectionRange().getStart().getCharacter());

        // Variable names a/b/c each return exact 1-char originSelectionRange
        Position varB = findPos(src, "String b = \"B\";", " b ");
        Position varBExact = new Position(varB.getLine(), varB.getCharacter() + 1);
        List<? extends LocationLink> linksVarB = server.getTextDocumentService()
                .definition(new DefinitionParams(new TextDocumentIdentifier(uri), varBExact))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS).getRight();
        assertEquals(1, linksVarB.size());
        Range varBRange = linksVarB.get(0).getOriginSelectionRange();
        assertEquals(varBExact.getLine(), varBRange.getStart().getLine());
        assertEquals(varBExact.getLine(), varBRange.getEnd().getLine());
        assertEquals(1, varBRange.getEnd().getCharacter() - varBRange.getStart().getCharacter());

        // 2. Heavily annotated (>200 chars) class declaration: hovering class name underlines ONLY class name
        Position clsNamePos = findPos(src, "public class AnnotatedOrderService", "AnnotatedOrderService");
        List<? extends LocationLink> clsLinks = server.getTextDocumentService()
                .definition(new DefinitionParams(new TextDocumentIdentifier(uri), clsNamePos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS).getRight();
        assertEquals(1, clsLinks.size());
        Range clsOrigin = clsLinks.get(0).getOriginSelectionRange();
        assertEquals(clsNamePos.getLine(), clsOrigin.getStart().getLine());
        assertEquals(clsNamePos.getLine(), clsOrigin.getEnd().getLine(),
                "Class declaration Ctrl+Hover underline must NOT span multiple lines: " + clsOrigin);
        assertEquals("AnnotatedOrderService".length(),
                clsOrigin.getEnd().getCharacter() - clsOrigin.getStart().getCharacter());

        // 3. Constructor declaration (<init>) underlines ONLY constructor name
        Position ctorNamePos = findPos(src, "public AnnotatedOrderService()", "AnnotatedOrderService");
        List<? extends LocationLink> ctorLinks = server.getTextDocumentService()
                .definition(new DefinitionParams(new TextDocumentIdentifier(uri), ctorNamePos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS).getRight();
        assertEquals(1, ctorLinks.size());
        Range ctorOrigin = ctorLinks.get(0).getOriginSelectionRange();
        assertEquals(ctorNamePos.getLine(), ctorOrigin.getStart().getLine());
        assertEquals(ctorNamePos.getLine(), ctorOrigin.getEnd().getLine(),
                "Constructor Ctrl+Hover underline must NOT span multiple lines: " + ctorOrigin);
        assertEquals("AnnotatedOrderService".length(),
                ctorOrigin.getEnd().getCharacter() - ctorOrigin.getStart().getCharacter());

        // 4. Hovering `class` keyword or blank line inside class body returns NO definition link and NO hover
        Position classKeywordPos = findPos(src, "public class AnnotatedOrderService", "class");
        List<? extends LocationLink> kwLinks = server.getTextDocumentService()
                .definition(new DefinitionParams(new TextDocumentIdentifier(uri), classKeywordPos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS).getRight();
        assertTrue(kwLinks.isEmpty(), "Hovering 'class' keyword must not underline class declaration: " + kwLinks);

        Position blankLinePos = new Position(ctorNamePos.getLine() + 2, 0);
        List<? extends LocationLink> blankLinks = server.getTextDocumentService()
                .definition(new DefinitionParams(new TextDocumentIdentifier(uri), blankLinePos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS).getRight();
        assertTrue(blankLinks.isEmpty(), "Hovering blank line in class body must not produce sticky link: " + blankLinks);
        Hover blankHover = server.getTextDocumentService()
                .hover(new HoverParams(new TextDocumentIdentifier(uri), blankLinePos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNull(blankHover, "Hovering blank line in class body must return null hover");
    }

    // =========================================================================
    // Fixture & Helpers
    // =========================================================================

    private Fixture createFixture(Path tempDir) throws Exception {
        // Binary JAR with 2 classes (BinUtil -> BinHelper) for E2 secondary virtual navigation
        Path binJar = buildMultiClassJar(tempDir.resolve("jars/bin"), "bin-util-1.0.jar", List.of(
                new SourceEntry("com/bin/BinHelper.java",
                        "package com.bin; public class BinHelper { public static String tag() { return \"h\"; } }"),
                new SourceEntry("com/bin/BinUtil.java",
                        "package com.bin; public class BinUtil { public static String compute() { return BinHelper.tag(); } }")
        ), false);

        // Sourced JAR with -sources.jar
        Path srcJarDir = tempDir.resolve("jars/src");
        Path srcJar = buildMultiClassJar(srcJarDir, "sourced-util-1.0.jar", List.of(
                new SourceEntry("com/srcjar/SourcedUtil.java",
                        "package com.srcjar; public class SourcedUtil { public static String wrap(String v) { return \"[\" + v + \"]\"; } }")
        ), true);
        Path sourcesArchive = srcJarDir.resolve("sourced-util-1.0-sources.jar");

        Path commonRoot = tempDir.resolve("mod-common");
        Path sysRoot = tempDir.resolve("mod-system");
        Path coreRoot = tempDir.resolve("mod-core");

        Path commonPkg = Files.createDirectories(commonRoot.resolve("src/main/java/common"));
        Path sysPkg = Files.createDirectories(sysRoot.resolve("src/main/java/system"));
        Path corePkg = Files.createDirectories(coreRoot.resolve("src/main/java/core"));
        Path coreGenPkg = Files.createDirectories(coreRoot.resolve("target/generated-sources/annotations/gen"));

        Files.writeString(commonPkg.resolve("BaseEntity.java"), """
                package common;
                public class BaseEntity {
                    public String entityId() { return "id-1"; }
                }
                """);
        Path contractFile = commonPkg.resolve("GreeterContract.java");
        Files.writeString(contractFile, """
                package common;
                public interface GreeterContract {
                    String greet(String name);
                }
                """);
        Files.writeString(sysPkg.resolve("SysUser.java"), """
                package system;
                import common.BaseEntity;
                public class SysUser extends BaseEntity {
                    private final String name;
                    public SysUser(String name) { this.name = name; }
                    public String displayName() { return name; }
                    public String format(String a) { return a; }
                    public String format(String a, int n) { return a + n; }
                }
                """);
        Files.writeString(coreGenPkg.resolve("GenMeta.java"), """
                package gen;
                public class GenMeta { public static final String NAME = "meta"; }
                """);

        Path appServiceFile = corePkg.resolve("AppService.java");
        Files.writeString(appServiceFile, """
                package core;
                import com.bin.BinUtil;
                import com.srcjar.SourcedUtil;
                import common.GreeterContract;
                import gen.GenMeta;
                import system.SysUser;
                public class AppService implements GreeterContract {
                    @Override
                    public String greet(String name) {
                        SysUser user = new SysUser("Bob");
                        String s = user.displayName() + user.entityId();
                        String f1 = user.format("a");
                        String f2 = user.format("a", 2);
                        return normalize(s + f1 + f2 + GenMeta.NAME + BinUtil.compute() + SourcedUtil.wrap(name));
                    }
                    private String normalize(String raw) {
                        return raw.trim();
                    }
                }
                """);
        Files.writeString(corePkg.resolve("AppRunner.java"), """
                package core;
                import common.GreeterContract;
                public class AppRunner {
                    void run() {
                        GreeterContract c = new AppService();
                        c.greet("world");
                        new AppService().greet("direct");
                    }
                }
                """);

        ModuleInfo common = mavenModule("mod-common", commonRoot);
        ModuleInfo sys = mavenModule("mod-system", sysRoot, common);
        ModuleInfo core = mavenModule("mod-core", coreRoot, sys);
        core.setClasspath(List.of(binJar.toString(), srcJar.toString()));
        core.setSourceJars(List.of(sourcesArchive.toString()));

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ctx.setModules(List.of(common, sys, core));

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        server.updateWorkspace(ctx);
        this.activeServer = server;
        return new Fixture(server, contractFile, appServiceFile);
    }

    private record SourceEntry(String relPath, String content) {
    }

    private static Path buildMultiClassJar(
            Path workDir,
            String jarName,
            List<SourceEntry> entries,
            boolean createSourcesJar
    ) throws Exception {
        Path srcRoot = Files.createDirectories(workDir.resolve("src"));
        Path classesDir = Files.createDirectories(workDir.resolve("classes"));
        List<String> args = new java.util.ArrayList<>(List.of("-g", "-d", classesDir.toString()));
        for (SourceEntry e : entries) {
            Path f = srcRoot.resolve(e.relPath());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.content());
            args.add(f.toString());
        }
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, args.toArray(String[]::new)));

        Path jarPath = workDir.resolve(jarName);
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            for (SourceEntry e : entries) {
                String cls = e.relPath().replace(".java", ".class");
                jos.putNextEntry(new JarEntry(cls));
                jos.write(Files.readAllBytes(classesDir.resolve(cls)));
                jos.closeEntry();
            }
        }
        if (createSourcesJar) {
            Path srcJar = workDir.resolve(jarName.replace(".jar", "-sources.jar"));
            try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(srcJar))) {
                for (SourceEntry e : entries) {
                    jos.putNextEntry(new JarEntry(e.relPath()));
                    jos.write(Files.readAllBytes(srcRoot.resolve(e.relPath())));
                    jos.closeEntry();
                }
            }
        }
        return jarPath;
    }

    private static ModuleInfo mavenModule(String name, Path root, ModuleInfo... deps) {
        ModuleInfo m = new ModuleInfo(name, root.toString());
        m.setGroupId("dev.kblang.groupe");
        m.setSourceRoots(List.of(root.resolve("src/main/java").toString()));
        m.setLanguages(List.of("java"));
        for (ModuleInfo d : deps) {
            m.getDependencies().add(new DependencyInfo(
                    m.getGroupId(), d.getName(), "1.0.0-SNAPSHOT", "compile",
                    Path.of(d.getRootDir()).resolve("pom.xml").toString(), null
            ));
        }
        return m;
    }

    private static void openDoc(Fixture f, String uri, String text) {
        f.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, "java", 1, text)
        ));
    }

    private static List<Location> def(Fixture f, String uri, Position pos) throws Exception {
        return unwrap(f.server.getTextDocumentService().definition(
                new DefinitionParams(new TextDocumentIdentifier(uri), pos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS));
    }

    private static List<Location> unwrap(Either<List<? extends Location>, List<? extends LocationLink>> res) {
        if (res == null) return List.of();
        if (res.isLeft()) return res.getLeft().stream().map(Location.class::cast).toList();
        return res.getRight().stream()
                .map(l -> new Location(l.getTargetUri(), l.getTargetSelectionRange()))
                .toList();
    }

    private static Position findPos(String src, String lineSub, String tok) {
        String[] lines = src.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            int hit = lines[i].indexOf(lineSub);
            if (hit >= 0) {
                int col = lines[i].indexOf(tok, hit);
                assertTrue(col >= 0);
                return new Position(i, col + 1);
            }
        }
        throw new AssertionError("Missing line substring: " + lineSub);
    }

    private record Fixture(KbJavaLanguageServer server, Path contractFile, Path appServiceFile) {
    }
}
