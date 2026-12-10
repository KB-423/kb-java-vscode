package dev.kblang.semantic;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.RemoveWorkspaceParams;
import dev.kblang.api.rpc.ResolveJarEntryParams;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams;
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
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.DocumentFormattingParams;
import org.eclipse.lsp4j.DocumentHighlight;
import org.eclipse.lsp4j.DocumentHighlightParams;
import org.eclipse.lsp4j.DocumentRangeFormattingParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.FileChangeType;
import org.eclipse.lsp4j.FileEvent;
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
import org.eclipse.lsp4j.TypeHierarchySubtypesParams;
import org.eclipse.lsp4j.TypeHierarchySupertypesParams;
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

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full-matrix end-to-end LSP capability specification test suite for {@code kb-java-server}.
 *
 * <p>Exercises every advertised standard LSP capability and {@code kb/*} extension against a
 * realistic multi-module workspace containing:
 * <ul>
 *   <li>{@code mod-common}: transitive Maven reactor dependency (base class + interface)</li>
 *   <li>{@code mod-system}: direct Maven reactor dependency (sibling class + custom annotation)</li>
 *   <li>{@code mod-core}: active module with generated sources, third-party binary JAR (no sources),
 *       third-party JAR with {@code -sources.jar}, and JDK standard library usage</li>
 *   <li>{@code mod-unrelated}: sibling module NOT in {@code mod-core}'s dependency graph</li>
 * </ul>
 */
class JavaLspFullCapabilityTest {

    private static final long TIMEOUT_SEC = 10;

    private KbJavaLanguageServer activeServer;

    @AfterEach
    void tearDown() throws Exception {
        if (activeServer != null) {
            activeServer.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
            activeServer = null;
        }
    }

    // -------------------------------------------------------------------------
    // 1. Lifecycle, Capabilities & Document Sync
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("01. initialize declares full ServerCapabilities and document sync handles open/incremental-change/save/close")
    void lifecycleCapabilitiesAndDocumentSync(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        InitializeResult init = f.server.initialize(new InitializeParams()).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        ServerCapabilities caps = init.getCapabilities();

        assertNotNull(caps.getTextDocumentSync());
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
        assertTrue(caps.getCompletionProvider().getTriggerCharacters().containsAll(List.of(".", "@")));
        assertNotNull(caps.getSignatureHelpProvider());
        assertTrue(caps.getSignatureHelpProvider().getTriggerCharacters().containsAll(List.of("(", ",")));
        assertNotNull(caps.getCodeActionProvider());
        assertNotNull(caps.getSemanticTokensProvider());

        // Document sync: open -> incremental edit -> save -> close
        String uri = f.appServiceFile.toUri().toString();
        String original = Files.readString(f.appServiceFile);
        f.tds.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "java", 1, original)));

        // Incremental edit: inject a comment on line 0
        TextDocumentContentChangeEvent incEdit = new TextDocumentContentChangeEvent();
        incEdit.setRange(new Range(new Position(0, 0), new Position(0, 0)));
        incEdit.setText("// incremental edit\n");
        f.tds.didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(uri, 2),
                List.of(incEdit)
        ));
        String inMem = f.server.getCompilerEngine().getDocumentContent(f.appServiceFile.toUri());
        assertNotNull(inMem);
        assertTrue(inMem.startsWith("// incremental edit\n"), "Incremental didChange must update in-memory buffer");

        f.tds.didSave(new DidSaveTextDocumentParams(new TextDocumentIdentifier(uri)));
        f.tds.didClose(new DidCloseTextDocumentParams(new TextDocumentIdentifier(uri)));

        // Workspace notifications: watched files & configuration change should not throw
        f.ws.didChangeWatchedFiles(new DidChangeWatchedFilesParams(
                List.of(new FileEvent(uri, FileChangeType.Changed))
        ));
        f.ws.didChangeConfiguration(new DidChangeConfigurationParams(
                Map.of("kb", Map.of("java", Map.of("format", Map.of("style", "AOSP"))))
        ));
    }

    // -------------------------------------------------------------------------
    // 2. Completion Matrix (Core Regression Guard)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("02. Completion covers same-module, reactor sibling, transitive sibling, third-party JAR, JDK, annotations, new, postfix, fuzzy & unsaved edits")
    void completionFullMatrix(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        f.server.getGlobalClassIndex().reindexWorkspaceSync(f.server.getWorkspaceIndex());

        Path scratch = f.corePkg.resolve("CompletionScratch.java");
        String scratchUri = scratch.toUri().toString();

        // 2a. Prefix matching BOTH workspace class (SysUser in mod-system) AND JDK class (System)
        // Regression guard: workspace match must NEVER suppress JDK or dependency JAR classes!
        String srcBothWsAndJdk = """
                package core;
                public class CompletionScratch {
                    void test() {
                        Sys
                    }
                }
                """;
        Files.writeString(scratch, srcBothWsAndJdk);
        openDoc(f, scratchUri, srcBothWsAndJdk);

        CompletionList sysList = complete(f, scratchUri, new Position(3, 11));
        assertTrue(sysList.isIncomplete(), "CompletionList must be marked incomplete for incremental requery");
        List<String> sysLabels = labelsOf(sysList);
        assertTrue(sysLabels.contains("SysUser"),
                "Expected cross-module reactor class SysUser for prefix 'Sys', got: " + sysLabels);
        assertTrue(sysLabels.contains("System"),
                "Expected JDK class System alongside workspace SysUser for prefix 'Sys', got: " + sysLabels);

        // Verify cross-module class completion attaches auto-import edit
        CompletionItem sysUserItem = findItem(sysList, "SysUser");
        assertEquals("system.SysUser", sysUserItem.getDetail());
        assertNotNull(sysUserItem.getAdditionalTextEdits(), "Auto-import edit required for cross-module class");
        assertTrue(sysUserItem.getAdditionalTextEdits().stream()
                .anyMatch(e -> e.getNewText().contains("import system.SysUser;")));

        // 2b. Prefix matching workspace class (ExtLocalHelper) AND third-party JAR class (ExtBinaryUtil)
        String srcBothWsAndJar = """
                package core;
                public class CompletionScratch {
                    void test() {
                        Ext
                    }
                }
                """;
        changeFullDoc(f, scratchUri, 2, srcBothWsAndJar);
        List<String> extLabels = labelsOf(complete(f, scratchUri, new Position(3, 11)));
        assertTrue(extLabels.contains("ExtLocalHelper"),
                "Expected workspace class ExtLocalHelper for 'Ext', got: " + extLabels);
        assertTrue(extLabels.contains("ExtBinaryUtil"),
                "Expected third-party JAR class ExtBinaryUtil alongside workspace class for 'Ext', got: " + extLabels);

        // 2c. Transitive reactor module class (BaseEntity in mod-common)
        String srcTransitive = """
                package core;
                public class CompletionScratch {
                    void test() {
                        BaseEn
                    }
                }
                """;
        changeFullDoc(f, scratchUri, 3, srcTransitive);
        List<String> baseLabels = labelsOf(complete(f, scratchUri, new Position(3, 14)));
        assertTrue(baseLabels.contains("BaseEntity"),
                "Expected transitive reactor class BaseEntity for 'BaseEn', got: " + baseLabels);

        // 2d. Generated source root class (GeneratedTableDef)
        String srcGenerated = """
                package core;
                public class CompletionScratch {
                    void test() {
                        GeneratedTab
                    }
                }
                """;
        changeFullDoc(f, scratchUri, 4, srcGenerated);
        List<String> genLabels = labelsOf(complete(f, scratchUri, new Position(3, 20)));
        assertTrue(genLabels.contains("GeneratedTableDef"),
                "Expected generated source class GeneratedTableDef, got: " + genLabels);

        // 2e. Member completion on cross-module reactor class (static + inherited + instance)
        String srcCrossModuleMember = """
                package core;
                import system.SysUser;
                public class CompletionScratch {
                    void test(SysUser user) {
                        user.
                    }
                }
                """;
        changeFullDoc(f, scratchUri, 5, srcCrossModuleMember);
        List<String> userMembers = labelsOf(complete(f, scratchUri, new Position(4, 13)));
        assertTrue(userMembers.stream().anyMatch(l -> l.startsWith("displayName(")),
                "Expected direct method displayName() from mod-system SysUser, got: " + userMembers);
        assertTrue(userMembers.stream().anyMatch(l -> l.startsWith("entityId(")),
                "Expected inherited method entityId() from transitive mod-common BaseEntity, got: " + userMembers);

        // 2f. Unsaved in-memory edit in sibling reactor module is immediately visible in member completion
        String updatedSysUser = Files.readString(f.sysUserFile)
                .replace("public String displayName()", "public String liveUnsavedMethod() { return \"live\"; }\n    public String displayName()");
        openDoc(f, f.sysUserFile.toUri().toString(), updatedSysUser);
        List<String> liveMembers = labelsOf(complete(f, scratchUri, new Position(4, 13)));
        assertTrue(liveMembers.stream().anyMatch(l -> l.startsWith("liveUnsavedMethod(")),
                "Expected unsaved method from sibling reactor module, got: " + liveMembers);
        // Restore sibling document
        openDoc(f, f.sysUserFile.toUri().toString(), Files.readString(f.sysUserFile));

        // 2g. Member completion on third-party JAR class + fuzzy typo tolerance (pringln -> println)
        String srcJarAndFuzzy = """
                package core;
                import com.extbin.ExtBinaryUtil;
                public class CompletionScratch {
                    void test() {
                        ExtBinaryUtil.for
                    }
                }
                """;
        changeFullDoc(f, scratchUri, 6, srcJarAndFuzzy);
        List<String> jarMembers = labelsOf(complete(f, scratchUri, new Position(4, 25)));
        assertTrue(jarMembers.stream().anyMatch(l -> l.startsWith("formatLabel(")),
                "Expected static method formatLabel from external JAR, got: " + jarMembers);

        String srcFuzzy = """
                package core;
                public class CompletionScratch {
                    void test() {
                        System.out.pringln
                    }
                }
                """;
        changeFullDoc(f, scratchUri, 7, srcFuzzy);
        List<String> fuzzyMembers = labelsOf(complete(f, scratchUri, new Position(3, 26)));
        assertTrue(fuzzyMembers.stream().anyMatch(l -> l.startsWith("println(")),
                "Expected fuzzy match println for pringln, got: " + fuzzyMembers);

        // 2h. Annotation completion (@Audit -> @AuditMark from mod-system + @Override from JDK)
        String srcAnno = """
                package core;
                @Aud
                public class CompletionScratch {
                }
                """;
        changeFullDoc(f, scratchUri, 8, srcAnno);
        List<String> annoLabels = labelsOf(complete(f, scratchUri, new Position(1, 4)));
        assertTrue(annoLabels.contains("AuditMark"),
                "Expected cross-module annotation @AuditMark, got: " + annoLabels);

        // 2i. `new ` constructor completion & Postfix completion (.var / .sout)
        String srcNew = """
                package core;
                public class CompletionScratch {
                    void test() {
                        new SysUs
                    }
                }
                """;
        changeFullDoc(f, scratchUri, 9, srcNew);
        CompletionItem newSysUser = findItem(complete(f, scratchUri, new Position(3, 17)), "SysUser");
        assertTrue(newSysUser.getInsertText().contains("SysUser("),
                "Expected constructor snippet after 'new', got: " + newSysUser.getInsertText());

        String srcPostfix = """
                package core;
                public class CompletionScratch {
                    void test(String msg) {
                        msg.sou
                    }
                }
                """;
        changeFullDoc(f, scratchUri, 10, srcPostfix);
        List<String> postfixLabels = labelsOf(complete(f, scratchUri, new Position(3, 15)));
        assertTrue(postfixLabels.contains("sout"),
                "Expected postfix completion 'sout', got: " + postfixLabels);

        // 2j. Unrelated module isolation: mod-unrelated's SecretLeak must not be suggested in mod-core
        String srcUnrelated = """
                package core;
                public class CompletionScratch {
                    void test() {
                        SecretLe
                    }
                }
                """;
        changeFullDoc(f, scratchUri, 11, srcUnrelated);
        List<String> leakedLabels = labelsOf(complete(f, scratchUri, new Position(3, 16)));
        assertFalse(leakedLabels.contains("SecretLeak"),
                "Unrelated module class SecretLeak must not leak into mod-core completion");
    }

    // -------------------------------------------------------------------------
    // 3. Diagnostics & Module Isolation
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("03. Diagnostics validate cross-module resolution, syntax/type errors, and unrelated module isolation")
    void diagnosticsAndModuleIsolation(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);

        // Valid multi-module file should produce zero Error diagnostics
        Map<URI, List<Diagnostic>> okDiags = f.server.getCompilerEngine().diagnose(f.appServiceFile.toUri());
        List<Diagnostic> appErrors = okDiags.getOrDefault(f.appServiceFile.toUri().normalize(), List.of()).stream()
                .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                .toList();
        assertTrue(appErrors.isEmpty(), "Valid multi-module AppService should have 0 errors, got: " + appErrors);

        // File importing class from unrelated module must report compile error
        Path leaky = f.corePkg.resolve("LeakyImport.java");
        Files.writeString(leaky, """
                package core;
                import unrelated.SecretLeak;
                public class LeakyImport {
                    SecretLeak bad;
                }
                """);
        Map<URI, List<Diagnostic>> leakyDiags = f.server.getCompilerEngine().diagnose(leaky.toUri());
        List<Diagnostic> leakyErrors = leakyDiags.getOrDefault(leaky.toUri().normalize(), List.of()).stream()
                .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                .toList();
        assertFalse(leakyErrors.isEmpty(), "Importing from unrelated module must produce Error diagnostic");
    }

    // -------------------------------------------------------------------------
    // 4. Navigation: Definition, TypeDefinition, Implementation, References
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("04. Navigation covers definition (same/sibling/transitive/generated/JAR-decompile/JAR-sources/JDK), typeDefinition, implementation, references")
    void navigationFullMatrix(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        String appUri = f.appServiceFile.toUri().toString();
        String appSrc = Files.readString(f.appServiceFile);
        openDoc(f, appUri, appSrc);

        // 4a. Definition -> direct reactor sibling (SysUser.displayName)
        Position displayNamePos = findPos(appSrc, "user.displayName()", "displayName");
        List<Location> siblingDef = definition(f, appUri, displayNamePos);
        assertFalse(siblingDef.isEmpty());
        assertTrue(siblingDef.get(0).getUri().endsWith("/mod-system/src/main/java/system/SysUser.java"),
                "Expected mod-system SysUser.java, got: " + siblingDef.get(0).getUri());

        // 4b. Definition -> transitive reactor sibling (BaseEntity.entityId)
        Position entityIdPos = findPos(appSrc, "user.entityId()", "entityId");
        List<Location> transitiveDef = definition(f, appUri, entityIdPos);
        assertFalse(transitiveDef.isEmpty());
        assertTrue(transitiveDef.get(0).getUri().endsWith("/mod-common/src/main/java/common/BaseEntity.java"),
                "Expected mod-common BaseEntity.java, got: " + transitiveDef.get(0).getUri());

        // 4c. Definition -> generated source root (GeneratedTableDef.TABLE)
        Position genPos = findPos(appSrc, "GeneratedTableDef.TABLE", "GeneratedTableDef");
        List<Location> genDef = definition(f, appUri, genPos);
        assertFalse(genDef.isEmpty());
        assertTrue(genDef.get(0).getUri().contains("generated-sources"),
                "Expected generated-sources file, got: " + genDef.get(0).getUri());

        // 4d. Definition -> binary JAR without sources (kb-jar:// + Vineflower decompilation)
        Position binJarPos = findPos(appSrc, "ExtBinaryUtil.formatLabel", "formatLabel");
        List<Location> binDef = definition(f, appUri, binJarPos);
        assertFalse(binDef.isEmpty());
        String binJarUri = binDef.get(0).getUri();
        assertTrue(binJarUri.startsWith("kb-jar://"), "Expected kb-jar:// URI, got: " + binJarUri);
        ResolveJarEntryResult decompiled = f.server
                .resolveJarEntry(new ResolveJarEntryParams(binJarUri))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(decompiled.isDecompiled());
        assertTrue(decompiled.getContent().contains("formatLabel"));

        // 4e. Definition -> JAR with attached -sources.jar
        Position srcJarPos = findPos(appSrc, "ExtSourceUtil.describe", "describe");
        List<Location> srcJarDef = definition(f, appUri, srcJarPos);
        assertFalse(srcJarDef.isEmpty());
        ResolveJarEntryResult attachedSource = f.server
                .resolveJarEntry(new ResolveJarEntryParams(srcJarDef.get(0).getUri()))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(attachedSource.isDecompiled(), "JAR with -sources.jar should resolve real source, not decompile");
        assertTrue(attachedSource.getContent().contains("describe"));

        // 4f. Definition -> JDK class (String)
        Position jdkPos = findPos(appSrc, "String label =", "String");
        List<Location> jdkDef = definition(f, appUri, jdkPos);
        assertFalse(jdkDef.isEmpty(), "Expected JDK definition for String");

        // 4g. TypeDefinition -> variable `user` jumps to SysUser
        Position userVarPos = findPos(appSrc, "user.displayName()", "user");
        List<Location> typeDef = typeDefinition(f, appUri, userVarPos);
        assertFalse(typeDef.isEmpty(), "Expected typeDefinition for local/param variable 'user'");
        assertTrue(typeDef.get(0).getUri().endsWith("SysUser.java"),
                "Expected SysUser.java for typeDefinition, got: " + typeDef.get(0).getUri());

        // 4h. Implementation -> GreeterContract interface jumps to AppService
        String contractUri = f.contractFile.toUri().toString();
        String contractSrc = Files.readString(f.contractFile);
        openDoc(f, contractUri, contractSrc);
        Position ifacePos = findPos(contractSrc, "interface GreeterContract", "GreeterContract");
        List<Location> impls = implementation(f, contractUri, ifacePos);
        assertTrue(impls.stream().anyMatch(l -> l.getUri().endsWith("AppService.java")),
                "Expected AppService.java as implementation of GreeterContract, got: " + impls);

        // 4i. References -> GreeterContract.greet referenced in AppService & AppRunner
        Position greetDeclPos = findPos(contractSrc, "String greet(", "greet");
        List<? extends Location> refs = f.tds.references(new ReferenceParams(
                new TextDocumentIdentifier(contractUri),
                greetDeclPos,
                new ReferenceContext(true)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(refs);
        assertTrue(refs.size() >= 2, "Expected cross-module references to greet(), got: " + refs);
    }

    // -------------------------------------------------------------------------
    // 5. Hover, SignatureHelp, SemanticTokens & InlayHints
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("05. Hover, SignatureHelp (with JAR LocalVariableTable params), SemanticTokens, and InlayHints")
    void hoverSignatureTokensAndInlayHints(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        String appUri = f.appServiceFile.toUri().toString();
        String appSrc = Files.readString(f.appServiceFile);
        openDoc(f, appUri, appSrc);

        // 5a. Hover on cross-module method
        Position displayPos = findPos(appSrc, "user.displayName()", "displayName");
        Hover hover = f.tds.hover(new HoverParams(new TextDocumentIdentifier(appUri), displayPos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(hover);
        assertNotNull(hover.getContents());

        // 5b. SignatureHelp on binary JAR method (compiled with -g, no -parameters, recover real param name)
        Position sigPos = findPos(appSrc, "ExtBinaryUtil.formatLabel(\"hi\", 42)", "42");
        SignatureHelp sigHelp = f.tds.signatureHelp(new SignatureHelpParams(
                new TextDocumentIdentifier(appUri), sigPos
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(sigHelp);
        assertFalse(sigHelp.getSignatures().isEmpty(), "Expected SignatureHelp for ExtBinaryUtil.formatLabel");
        assertEquals(1, sigHelp.getActiveParameter(), "Second argument should have activeParameter=1");
        assertTrue(sigHelp.getSignatures().get(0).getLabel().contains("prefix"),
                "Expected recovered param name 'prefix' from LocalVariableTable, got: "
                        + sigHelp.getSignatures().get(0).getLabel());

        // 5c. SemanticTokens full
        SemanticTokens tokens = f.tds.semanticTokensFull(new SemanticTokensParams(
                new TextDocumentIdentifier(appUri)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(tokens);
        assertFalse(tokens.getData().isEmpty(), "Expected non-empty semantic tokens");
        assertEquals(0, tokens.getData().size() % 5, "LSP semantic token data must be multiples of 5");

        // 5d. InlayHints for literal arguments
        List<InlayHint> hints = f.tds.inlayHint(new InlayHintParams(
                new TextDocumentIdentifier(appUri),
                new Range(new Position(0, 0), new Position(50, 0))
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(hints);
        assertFalse(hints.isEmpty(), "Expected inlay hints for literal arguments in AppService");
    }

    // -------------------------------------------------------------------------
    // 6. CodeAction (QuickFix + OrganizeImports) & Rename
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("06. CodeAction (QuickFix auto-import + source.organizeImports) and PrepareRename/Rename")
    void codeActionAndRename(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        f.server.getGlobalClassIndex().reindexWorkspaceSync(f.server.getWorkspaceIndex());

        // 6a. QuickFix auto-import + OrganizeImports
        Path actionFile = f.corePkg.resolve("ActionDemo.java");
        String actionSrc = """
                package core;
                import java.util.Set;
                import java.util.List;
                public class ActionDemo {
                    List<String> items;
                    SysUser missingImport;
                }
                """;
        Files.writeString(actionFile, actionSrc);
        String actionUri = actionFile.toUri().toString();
        openDoc(f, actionUri, actionSrc);

        List<Diagnostic> diags = f.server.getCompilerEngine().diagnose(actionFile.toUri())
                .getOrDefault(actionFile.toUri().normalize(), List.of());
        assertFalse(diags.isEmpty(), "Expected unresolved symbol diagnostic for SysUser");

        List<Either<Command, CodeAction>> quickFixes = f.tds.codeAction(new CodeActionParams(
                new TextDocumentIdentifier(actionUri),
                diags.get(0).getRange(),
                new CodeActionContext(diags, List.of(CodeActionKind.QuickFix))
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(quickFixes.stream()
                        .filter(Either::isRight)
                        .map(Either::getRight)
                        .anyMatch(ca -> ca.getTitle().contains("SysUser") && ca.getTitle().contains("system.SysUser")),
                "Expected QuickFix to import system.SysUser, got: " + quickFixes);

        List<Either<Command, CodeAction>> orgActions = f.tds.codeAction(new CodeActionParams(
                new TextDocumentIdentifier(actionUri),
                new Range(new Position(0, 0), new Position(6, 0)),
                new CodeActionContext(List.of(), List.of(CodeActionKind.SourceOrganizeImports))
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(orgActions.stream().anyMatch(Either::isRight),
                "Expected source.organizeImports CodeAction");

        // 6b. PrepareRename & Rename on a local helper method in AppService
        String appUri = f.appServiceFile.toUri().toString();
        String appSrc = Files.readString(f.appServiceFile);
        openDoc(f, appUri, appSrc);
        Position helperPos = findPos(appSrc, "private String formatInternal(", "formatInternal");

        Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior> prep = f.tds.prepareRename(
                new PrepareRenameParams(new TextDocumentIdentifier(appUri), helperPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(prep, "Expected valid prepareRename on private method");

        WorkspaceEdit renameEdit = f.tds.rename(new RenameParams(
                new TextDocumentIdentifier(appUri), helperPos, "formatNormalized"
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(renameEdit);
        assertNotNull(renameEdit.getChanges());
        List<TextEdit> edits = renameEdit.getChanges().values().stream().flatMap(List::stream).toList();
        assertTrue(edits.size() >= 2, "Rename should update both declaration and call sites, got: " + edits.size());
        assertTrue(edits.stream().allMatch(e -> "formatNormalized".equals(e.getNewText())));
    }

    // -------------------------------------------------------------------------
    // 7. Outline, Workspace Symbols, Highlights, Selection, Folding, Hierarchy, CodeLens, Formatting
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("07. DocumentSymbol, WorkspaceSymbol, DocumentHighlight, SelectionRange, FoldingRange, Call/TypeHierarchy, CodeLens, Formatting")
    void structuralHierarchyCodeLensAndFormatting(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        f.server.getGlobalClassIndex().reindexWorkspaceSync(f.server.getWorkspaceIndex());

        String appUri = f.appServiceFile.toUri().toString();
        String appSrc = Files.readString(f.appServiceFile);
        openDoc(f, appUri, appSrc);

        // 7a. DocumentSymbol
        List<Either<SymbolInformation, DocumentSymbol>> docSymbols = f.tds.documentSymbol(
                new DocumentSymbolParams(new TextDocumentIdentifier(appUri))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(docSymbols.isEmpty(), "Expected DocumentSymbol outline");

        // 7b. WorkspaceSymbol
        Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>> wsSymbols = f.ws.symbol(
                new WorkspaceSymbolParams("SysUser")
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(wsSymbols);
        assertTrue(wsSymbols.isLeft() && wsSymbols.getLeft().stream().anyMatch(s -> "SysUser".equals(s.getName())),
                "Expected WorkspaceSymbol to find SysUser");

        // 7c. DocumentHighlight
        Position userPos = findPos(appSrc, "user.displayName()", "user");
        List<? extends DocumentHighlight> highlights = f.tds.documentHighlight(
                new DocumentHighlightParams(new TextDocumentIdentifier(appUri), userPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(highlights);
        assertTrue(highlights.size() >= 2, "Expected multiple DocumentHighlights for 'user', got: " + highlights.size());

        // 7d. SelectionRange
        List<SelectionRange> selRanges = f.tds.selectionRange(new SelectionRangeParams(
                new TextDocumentIdentifier(appUri), List.of(userPos)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(selRanges);
        assertFalse(selRanges.isEmpty());
        assertNotNull(selRanges.get(0).getParent(), "Expected nested parent SelectionRange");

        // 7e. FoldingRange
        List<FoldingRange> folds = f.tds.foldingRange(new FoldingRangeRequestParams(
                new TextDocumentIdentifier(appUri)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(folds);
        assertFalse(folds.isEmpty(), "Expected FoldingRanges for imports/class/methods");

        // 7f. CallHierarchy (prepare + incoming + outgoing)
        Position helperPos = findPos(appSrc, "private String formatInternal(", "formatInternal");
        List<CallHierarchyItem> callItems = f.tds.prepareCallHierarchy(
                new CallHierarchyPrepareParams(new TextDocumentIdentifier(appUri), helperPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(callItems.isEmpty(), "Expected CallHierarchyItem for formatInternal");
        List<CallHierarchyIncomingCall> incoming = f.tds.callHierarchyIncomingCalls(
                new CallHierarchyIncomingCallsParams(callItems.get(0))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(incoming.isEmpty(), "Expected incoming call from greet()");
        List<CallHierarchyOutgoingCall> outgoing = f.tds.callHierarchyOutgoingCalls(
                new CallHierarchyOutgoingCallsParams(callItems.get(0))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(outgoing);

        // 7g. TypeHierarchy (prepare + supertypes + subtypes)
        Position appClassPos = findPos(appSrc, "public class AppService", "AppService");
        List<TypeHierarchyItem> typeItems = f.tds.prepareTypeHierarchy(
                new TypeHierarchyPrepareParams(new TextDocumentIdentifier(appUri), appClassPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(typeItems.isEmpty(), "Expected TypeHierarchyItem for AppService");
        List<TypeHierarchyItem> supertypes = f.tds.typeHierarchySupertypes(
                new TypeHierarchySupertypesParams(typeItems.get(0))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(supertypes.stream().anyMatch(t -> t.getName().contains("GreeterContract")),
                "Expected GreeterContract in AppService supertypes, got: " + supertypes);

        String contractUri = f.contractFile.toUri().toString();
        String contractSrc = Files.readString(f.contractFile);
        openDoc(f, contractUri, contractSrc);
        List<TypeHierarchyItem> contractItems = f.tds.prepareTypeHierarchy(
                new TypeHierarchyPrepareParams(
                        new TextDocumentIdentifier(contractUri),
                        findPos(contractSrc, "interface GreeterContract", "GreeterContract")
                )
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(contractItems.isEmpty());
        List<TypeHierarchyItem> subtypes = f.tds.typeHierarchySubtypes(
                new TypeHierarchySubtypesParams(contractItems.get(0))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(subtypes.stream().anyMatch(t -> t.getName().contains("AppService")),
                "Expected AppService in GreeterContract subtypes, got: " + subtypes);

        // 7h. CodeLens on main() in AppRunner
        String runnerUri = f.appRunnerFile.toUri().toString();
        openDoc(f, runnerUri, Files.readString(f.appRunnerFile));
        List<? extends CodeLens> lenses = f.tds.codeLens(new CodeLensParams(
                new TextDocumentIdentifier(runnerUri)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(lenses);
        assertTrue(lenses.stream().anyMatch(l -> l.getCommand() != null
                        && l.getCommand().getTitle().toLowerCase().contains("run")),
                "Expected Run CodeLens on main(), got: " + lenses);

        // 7i. Formatting & RangeFormatting
        Path messyFile = f.corePkg.resolve("Messy.java");
        String messy = "package core;\npublic class Messy{int add(int a,int b){return a+b;}}\n";
        Files.writeString(messyFile, messy);
        String messyUri = messyFile.toUri().toString();
        openDoc(f, messyUri, messy);

        List<? extends TextEdit> fmtEdits = f.tds.formatting(new DocumentFormattingParams(
                new TextDocumentIdentifier(messyUri), new FormattingOptions(4, true)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(fmtEdits);
        assertFalse(fmtEdits.isEmpty(), "Expected formatting TextEdits for unformatted file");

        DocumentRangeFormattingParams rangeFmtParams = new DocumentRangeFormattingParams();
        rangeFmtParams.setTextDocument(new TextDocumentIdentifier(messyUri));
        rangeFmtParams.setOptions(new FormattingOptions(4, true));
        rangeFmtParams.setRange(new Range(new Position(1, 0), new Position(1, messy.split("\n")[1].length())));
        List<? extends TextEdit> rangeFmtEdits = f.tds.rangeFormatting(rangeFmtParams)
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(rangeFmtEdits);
    }

    // -------------------------------------------------------------------------
    // 8. Custom kb/* Endpoints & Workspace Lifecycle
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("08. Custom kb/* endpoints: compileWorkspace, recheckWorkspace, removeWorkspace")
    void customKbProtocolEndpoints(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);

        JavaCompilerEngine.CompileWorkspaceResult compiled = f.server
                .compileWorkspace(Map.of("workspaceId", f.workspaceId))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(compiled);

        f.server.recheckWorkspace();
        f.server.removeWorkspace(new RemoveWorkspaceParams(f.workspaceId));
        assertTrue(f.server.getWorkspaceIndex().getWorkspaces().isEmpty(),
                "kb/removeWorkspace must evict workspace from WorkspaceIndex");
    }

    // =========================================================================
    // Test Fixture & Helpers
    // =========================================================================

    private Fixture createFixture(Path tempDir) throws Exception {
        // 1. Build external binary JAR (compiled with -g only, NO -parameters, NO -sources.jar)
        Path extBinJar = buildJar(
                tempDir.resolve("ext-bin"),
                "ext-binary-1.0.0.jar",
                "com/extbin/ExtBinaryUtil.java",
                """
                package com.extbin;
                public class ExtBinaryUtil {
                    public static String formatLabel(String prefix, int count) {
                        return prefix + ":" + count;
                    }
                }
                """,
                false
        );

        // 2. Build external JAR WITH attached -sources.jar
        Path extSrcDir = tempDir.resolve("ext-src");
        Path extSrcJar = buildJar(
                extSrcDir,
                "ext-sourced-1.0.0.jar",
                "com/extsrc/ExtSourceUtil.java",
                """
                package com.extsrc;
                public class ExtSourceUtil {
                    /** Describes a value with source jar attached. */
                    public static String describe(String value) {
                        return "[" + value + "]";
                    }
                }
                """,
                true
        );
        Path extSourceArchive = extSrcDir.resolve("ext-sourced-1.0.0-sources.jar");

        // 3. Multi-module Maven reactor layout
        Path commonRoot = tempDir.resolve("mod-common");
        Path systemRoot = tempDir.resolve("mod-system");
        Path coreRoot = tempDir.resolve("mod-core");
        Path unrelatedRoot = tempDir.resolve("mod-unrelated");

        Path commonPkg = Files.createDirectories(commonRoot.resolve("src/main/java/common"));
        Path systemPkg = Files.createDirectories(systemRoot.resolve("src/main/java/system"));
        Path corePkg = Files.createDirectories(coreRoot.resolve("src/main/java/core"));
        Path coreGenPkg = Files.createDirectories(coreRoot.resolve("target/generated-sources/annotations/gen"));
        Path unrelatedPkg = Files.createDirectories(unrelatedRoot.resolve("src/main/java/unrelated"));

        Files.writeString(commonPkg.resolve("BaseEntity.java"), """
                package common;
                public class BaseEntity {
                    public String entityId() {
                        return "id-1";
                    }
                }
                """);
        Path contractFile = commonPkg.resolve("GreeterContract.java");
        Files.writeString(contractFile, """
                package common;
                public interface GreeterContract {
                    String greet(String target);
                }
                """);

        Files.writeString(systemPkg.resolve("AuditMark.java"), """
                package system;
                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface AuditMark {
                }
                """);
        Path sysUserFile = systemPkg.resolve("SysUser.java");
        Files.writeString(sysUserFile, """
                package system;
                import common.BaseEntity;
                public class SysUser extends BaseEntity {
                    public String displayName() {
                        return "Alice";
                    }
                }
                """);

        Files.writeString(coreGenPkg.resolve("GeneratedTableDef.java"), """
                package gen;
                public final class GeneratedTableDef {
                    public static final String TABLE = "t_user";
                }
                """);
        Files.writeString(corePkg.resolve("ExtLocalHelper.java"), """
                package core;
                public class ExtLocalHelper {
                    public static String localTag() {
                        return "local";
                    }
                }
                """);

        Path appServiceFile = corePkg.resolve("AppService.java");
        Files.writeString(appServiceFile, """
                package core;
                import com.extbin.ExtBinaryUtil;
                import com.extsrc.ExtSourceUtil;
                import common.GreeterContract;
                import gen.GeneratedTableDef;
                import system.AuditMark;
                import system.SysUser;

                @AuditMark
                public class AppService implements GreeterContract {
                    @Override
                    public String greet(String target) {
                        SysUser user = new SysUser();
                        String label = ExtBinaryUtil.formatLabel("hi", 42);
                        String desc = ExtSourceUtil.describe(GeneratedTableDef.TABLE);
                        return formatInternal(user.displayName() + ":" + user.entityId() + ":" + label + ":" + desc + ":" + target);
                    }

                    private String formatInternal(String raw) {
                        return raw.trim();
                    }
                }
                """);

        Path appRunnerFile = corePkg.resolve("AppRunner.java");
        Files.writeString(appRunnerFile, """
                package core;
                import common.GreeterContract;
                public class AppRunner {
                    public static void main(String[] args) {
                        GreeterContract service = new AppService();
                        System.out.println(service.greet("world"));
                    }
                }
                """);

        Files.writeString(unrelatedPkg.resolve("SecretLeak.java"), """
                package unrelated;
                public class SecretLeak {
                    public static String secret() {
                        return "hidden";
                    }
                }
                """);

        ModuleInfo common = mavenModule("mod-common", commonRoot);
        ModuleInfo system = mavenModule("mod-system", systemRoot, common);
        ModuleInfo core = mavenModule("mod-core", coreRoot, system);
        core.setGeneratedSourceRoots(List.of(coreRoot.resolve("target/generated-sources/annotations").toString()));
        core.setClasspath(List.of(extBinJar.toString(), extSrcJar.toString()));
        core.setSourceJars(List.of(extSourceArchive.toString()));
        core.setOutputDir(coreRoot.resolve("target/classes").toString());
        ModuleInfo unrelated = mavenModule("mod-unrelated", unrelatedRoot);

        String wsId = tempDir.toAbsolutePath().normalize().toString();
        WorkspaceContext ctx = new WorkspaceContext(wsId, wsId, "maven");
        ctx.setTargetJavaVersion("21");
        ctx.setModules(List.of(common, system, core, unrelated));

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        RecordingClient client = new RecordingClient();
        server.connect(client);
        server.updateWorkspace(ctx);
        this.activeServer = server;

        return new Fixture(
                wsId, server, server.getTextDocumentService(), server.getWorkspaceService(),
                client, corePkg, contractFile, sysUserFile, appServiceFile, appRunnerFile
        );
    }

    private static Path buildJar(
            Path workDir,
            String jarName,
            String relJavaPath,
            String source,
            boolean alsoCreateSourcesJar
    ) throws Exception {
        Path srcRoot = workDir.resolve("src");
        Path javaFile = srcRoot.resolve(relJavaPath);
        Files.createDirectories(javaFile.getParent());
        Files.writeString(javaFile, source);

        Path classesDir = Files.createDirectories(workDir.resolve("classes"));
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac, "JDK compiler is required for tests");
        int rc = javac.run(null, null, null, "-g", "-d", classesDir.toString(), javaFile.toString());
        assertEquals(0, rc, "Failed to compile fixture JAR source: " + relJavaPath);

        String classEntry = relJavaPath.replace(".java", ".class");
        Path jarPath = workDir.resolve(jarName);
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            jos.putNextEntry(new JarEntry(classEntry));
            jos.write(Files.readAllBytes(classesDir.resolve(classEntry)));
            jos.closeEntry();
        }
        if (alsoCreateSourcesJar) {
            Path sourcesJar = workDir.resolve(jarName.replace(".jar", "-sources.jar"));
            try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(sourcesJar))) {
                jos.putNextEntry(new JarEntry(relJavaPath));
                jos.write(Files.readAllBytes(javaFile));
                jos.closeEntry();
            }
        }
        return jarPath;
    }

    private static ModuleInfo mavenModule(String name, Path root, ModuleInfo... reactorDeps) {
        ModuleInfo m = new ModuleInfo(name, root.toString());
        m.setGroupId("dev.kblang.spec");
        m.setSourceRoots(List.of(root.resolve("src/main/java").toString()));
        m.setLanguages(List.of("java"));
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
        f.tds.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "java", 1, text)));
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

    private static CompletionItem findItem(CompletionList list, String label) {
        return list.getItems().stream()
                .filter(i -> label.equals(i.getLabel()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing completion item '" + label + "' in " + labelsOf(list)));
    }

    private static List<Location> definition(Fixture f, String uri, Position pos) throws Exception {
        Either<List<? extends Location>, List<? extends LocationLink>> res = f.tds.definition(
                new DefinitionParams(new TextDocumentIdentifier(uri), pos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        return unwrapLocations(res);
    }

    private static List<Location> typeDefinition(Fixture f, String uri, Position pos) throws Exception {
        Either<List<? extends Location>, List<? extends LocationLink>> res = f.tds.typeDefinition(
                new TypeDefinitionParams(new TextDocumentIdentifier(uri), pos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        return unwrapLocations(res);
    }

    private static List<Location> implementation(Fixture f, String uri, Position pos) throws Exception {
        Either<List<? extends Location>, List<? extends LocationLink>> res = f.tds.implementation(
                new ImplementationParams(new TextDocumentIdentifier(uri), pos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        return unwrapLocations(res);
    }

    private static List<Location> unwrapLocations(Either<List<? extends Location>, List<? extends LocationLink>> res) {
        if (res == null) {
            return List.of();
        }
        if (res.isLeft()) {
            return res.getLeft().stream().map(Location.class::cast).toList();
        }
        return res.getRight().stream()
                .map(link -> new Location(link.getTargetUri(), link.getTargetSelectionRange()))
                .toList();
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

    private record Fixture(
            String workspaceId,
            KbJavaLanguageServer server,
            TextDocumentService tds,
            WorkspaceService ws,
            RecordingClient client,
            Path corePkg,
            Path contractFile,
            Path sysUserFile,
            Path appServiceFile,
            Path appRunnerFile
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
