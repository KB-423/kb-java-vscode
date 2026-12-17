package dev.kblang.semantic;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionContext;
import org.eclipse.lsp4j.CodeActionKind;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DocumentFormattingParams;
import org.eclipse.lsp4j.DocumentRangeFormattingParams;
import org.eclipse.lsp4j.FormattingOptions;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PrepareRenameDefaultBehavior;
import org.eclipse.lsp4j.PrepareRenameParams;
import org.eclipse.lsp4j.PrepareRenameResult;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.RenameParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Group G specification tests for {@code kb-java-server}:
 * CodeAction QuickFix (G1), source.organizeImports (G2),
 * PrepareRename + cross-module Rename (G3), and Formatting/RangeFormatting + config (G4).
 */
class GroupGRefactorSpecTest {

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
    @DisplayName("G1 & G2: QuickFix offers cross-module import & implement-methods; OrganizeImports strips unused imports")
    void g1_g2_quickFixImportImplementMethodsAndOrganizeImports(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);

        // G1a: Auto-import QuickFix for missing cross-module SysUser
        Path missingImp = f.appPkg.resolve("MissingImport.java");
        String missingSrc = """
                package app;
                import java.util.Set;
                import java.util.List;
                public class MissingImport {
                    List<String> used;
                    SysUser user;
                }
                """;
        Files.writeString(missingImp, missingSrc);
        String missingUri = missingImp.toUri().toString();
        openDoc(f, missingUri, missingSrc);

        List<Diagnostic> diags = f.server.getCompilerEngine().diagnose(missingImp.toUri())
                .getOrDefault(missingImp.toUri().normalize(), List.of());
        assertFalse(diags.isEmpty());

        List<Either<Command, CodeAction>> fixes = f.server.getTextDocumentService().codeAction(new CodeActionParams(
                new TextDocumentIdentifier(missingUri),
                diags.get(0).getRange(),
                new CodeActionContext(diags, List.of(CodeActionKind.QuickFix))
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(fixes.stream().filter(Either::isRight).map(Either::getRight)
                        .anyMatch(ca -> ca.getTitle().contains("system.SysUser")),
                "Expected QuickFix to import system.SysUser, got: " + fixes);

        // G1b: Implement unimplemented abstract/interface methods QuickFix
        Path unimpl = f.appPkg.resolve("PartialImpl.java");
        String unimplSrc = """
                package app;
                import system.Greeter;
                public class PartialImpl implements Greeter {
                }
                """;
        Files.writeString(unimpl, unimplSrc);
        String unimplUri = unimpl.toUri().toString();
        openDoc(f, unimplUri, unimplSrc);
        List<Diagnostic> unimplDiags = f.server.getCompilerEngine().diagnose(unimpl.toUri())
                .getOrDefault(unimpl.toUri().normalize(), List.of());
        assertFalse(unimplDiags.isEmpty());
        List<Either<Command, CodeAction>> implFixes = f.server.getTextDocumentService().codeAction(new CodeActionParams(
                new TextDocumentIdentifier(unimplUri),
                unimplDiags.get(0).getRange(),
                new CodeActionContext(unimplDiags, List.of(CodeActionKind.QuickFix))
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(implFixes.stream().filter(Either::isRight).map(Either::getRight)
                        .anyMatch(ca -> ca.getTitle().toLowerCase().contains("implement")),
                "Expected Implement unimplemented methods QuickFix, got: " + implFixes);

        // G2: source.organizeImports removes unused java.util.Set and keeps java.util.List
        List<Either<Command, CodeAction>> orgActions = f.server.getTextDocumentService().codeAction(new CodeActionParams(
                new TextDocumentIdentifier(missingUri),
                new Range(new Position(0, 0), new Position(6, 0)),
                new CodeActionContext(List.of(), List.of(CodeActionKind.SourceOrganizeImports))
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        CodeAction org = orgActions.stream()
                .filter(Either::isRight).map(Either::getRight)
                .findFirst().orElseThrow(() -> new AssertionError("Expected Organize Imports action"));
        List<TextEdit> orgEdits = org.getEdit().getChanges().get(missingUri);
        assertNotNull(orgEdits);
        String combinedNewText = orgEdits.stream().map(TextEdit::getNewText).reduce("", String::concat);
        assertFalse(combinedNewText.contains("java.util.Set"), "Unused import Set must be removed");
    }

    @Test
    @DisplayName("G3: PrepareRename rejects JDK symbols; Rename updates declaration and references across modules")
    void g3_prepareRenameRejectsExternalAndRenameUpdatesAcrossModules(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        String sysUri = f.sysUserFile.toUri().toString();
        String sysSrc = Files.readString(f.sysUserFile);
        String callerUri = f.callerFile.toUri().toString();
        String callerSrc = Files.readString(f.callerFile);
        openDoc(f, sysUri, sysSrc);
        openDoc(f, callerUri, callerSrc);

        // 1. PrepareRename on JDK String must return null (rejected)
        Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior> jdkPrep = f.server.getTextDocumentService()
                .prepareRename(new PrepareRenameParams(
                        new TextDocumentIdentifier(callerUri), findPos(callerSrc, "String name =", "String")
                )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNull(jdkPrep, "External JDK symbol must not be renameable");

        // 2. Rename cross-module method `SysUser.displayName` -> `fullName`
        Position declPos = findPos(sysSrc, "public String displayName()", "displayName");
        Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior> validPrep = f.server.getTextDocumentService()
                .prepareRename(new PrepareRenameParams(new TextDocumentIdentifier(sysUri), declPos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(validPrep, "Workspace method must be renameable");

        WorkspaceEdit edit = f.server.getTextDocumentService().rename(new RenameParams(
                new TextDocumentIdentifier(sysUri), declPos, "fullName"
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(edit);
        assertNotNull(edit.getChanges());
        assertTrue(edit.getChanges().size() >= 2,
                "Cross-module rename must update both SysUser.java and Caller.java, got URIs: " + edit.getChanges().keySet());
        assertTrue(edit.getChanges().values().stream().flatMap(List::stream)
                .allMatch(te -> "fullName".equals(te.getNewText())));
    }

    @Test
    @DisplayName("G4: Document formatting, range formatting, and didChangeConfiguration style switch")
    void g4_formattingRangeFormattingAndStyleConfig(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        Path messy = f.appPkg.resolve("Messy.java");
        String raw = "package app;\npublic class Messy{int add(int a,int b){return a+b;}}\n";
        Files.writeString(messy, raw);
        String uri = messy.toUri().toString();
        openDoc(f, uri, raw);

        // Switch style via workspace/didChangeConfiguration
        f.server.getWorkspaceService().didChangeConfiguration(new DidChangeConfigurationParams(
                Map.of("kb", Map.of("java", Map.of("format", Map.of("style", "PALANTIR"))))
        ));

        List<? extends TextEdit> fullEdits = f.server.getTextDocumentService().formatting(
                new DocumentFormattingParams(new TextDocumentIdentifier(uri), new FormattingOptions(4, true))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(fullEdits);
        assertFalse(fullEdits.isEmpty(), "Expected formatting edits");
        assertTrue(JavaCodeFormatter.applyEdits(raw, fullEdits).contains("int add(int a, int b)"));

        DocumentRangeFormattingParams rangeParams = new DocumentRangeFormattingParams();
        rangeParams.setTextDocument(new TextDocumentIdentifier(uri));
        rangeParams.setOptions(new FormattingOptions(4, true));
        rangeParams.setRange(new Range(new Position(1, 0), new Position(1, raw.split("\n")[1].length())));
        List<? extends TextEdit> rangeEdits = f.server.getTextDocumentService().rangeFormatting(rangeParams)
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(rangeEdits);
    }

    private Fixture createFixture(Path tempDir) throws Exception {
        Path sysRoot = tempDir.resolve("mod-system");
        Path appRoot = tempDir.resolve("mod-app");
        Path sysPkg = Files.createDirectories(sysRoot.resolve("src/main/java/system"));
        Path appPkg = Files.createDirectories(appRoot.resolve("src/main/java/app"));

        Files.writeString(sysPkg.resolve("Greeter.java"), """
                package system;
                public interface Greeter {
                    String hello(String who);
                }
                """);
        Path sysUserFile = sysPkg.resolve("SysUser.java");
        Files.writeString(sysUserFile, """
                package system;
                public class SysUser {
                    public String displayName() { return "Alice"; }
                }
                """);
        Path callerFile = appPkg.resolve("Caller.java");
        Files.writeString(callerFile, """
                package app;
                import system.SysUser;
                public class Caller {
                    void run(SysUser u) {
                        String name = u.displayName();
                    }
                }
                """);

        ModuleInfo sys = new ModuleInfo("mod-system", sysRoot.toString());
        sys.setGroupId("dev.kblang.groupg");
        sys.setSourceRoots(List.of(sysRoot.resolve("src/main/java").toString()));
        sys.setLanguages(List.of("java"));

        ModuleInfo app = new ModuleInfo("mod-app", appRoot.toString());
        app.setGroupId("dev.kblang.groupg");
        app.setSourceRoots(List.of(appRoot.resolve("src/main/java").toString()));
        app.setLanguages(List.of("java"));
        app.getDependencies().add(new DependencyInfo(
                app.getGroupId(), sys.getName(), "1.0.0-SNAPSHOT", "compile",
                sysRoot.resolve("pom.xml").toString(), null
        ));

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ctx.setModules(List.of(sys, app));

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        server.updateWorkspace(ctx);
        server.getGlobalClassIndex().reindexWorkspaceSync(server.getWorkspaceIndex());
        this.activeServer = server;
        return new Fixture(server, appPkg, sysUserFile, callerFile);
    }

    private static void openDoc(Fixture f, String uri, String text) {
        f.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, "java", 1, text)
        ));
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

    private record Fixture(KbJavaLanguageServer server, Path appPkg, Path sysUserFile, Path callerFile) {
    }
}
