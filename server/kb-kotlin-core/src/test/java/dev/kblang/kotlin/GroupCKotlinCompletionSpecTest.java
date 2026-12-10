package dev.kblang.kotlin;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Group C specification tests for {@code kb-kotlin-server}:
 * cross-module member completion (C5/C6), type-position `:` completion, and postfix completion (C9).
 */
class GroupCKotlinCompletionSpecTest {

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
    @DisplayName("C5, C6 & C9 (Kotlin): Cross-module dot completion, unsaved sibling edit, type `:` position, and postfix")
    void c5_c6_c9_kotlinCrossModuleTypeAndPostfixCompletion(@TempDir Path tempDir) throws Exception {
        Path sysRoot = tempDir.resolve("mod-system");
        Path appRoot = tempDir.resolve("mod-app");
        Path sysPkg = Files.createDirectories(sysRoot.resolve("src/main/kotlin/demo"));
        Path appPkg = Files.createDirectories(appRoot.resolve("src/main/kotlin/demo"));

        Path sysUser = sysPkg.resolve("SysUser.kt");
        String sysUserSrc = """
                package demo
                class SysUser {
                    fun displayName(): String = "Alice"
                }
                """;
        Files.writeString(sysUser, sysUserSrc);

        Path caller = appPkg.resolve("Caller.kt");
        String dotSrc = """
                package demo
                fun run(u: SysUser): String {
                    return u.dis
                }
                """;
        Files.writeString(caller, dotSrc);

        ModuleInfo sys = new ModuleInfo("mod-system", sysRoot.toString());
        sys.setGroupId("dev.kblang.groupc");
        sys.setSourceRoots(List.of(sysRoot.resolve("src/main/kotlin").toString()));
        sys.setLanguages(List.of("kotlin"));

        ModuleInfo app = new ModuleInfo("mod-app", appRoot.toString());
        app.setGroupId("dev.kblang.groupc");
        app.setSourceRoots(List.of(appRoot.resolve("src/main/kotlin").toString()));
        app.setLanguages(List.of("kotlin"));
        app.getDependencies().add(new DependencyInfo(
                app.getGroupId(), sys.getName(), "1.0.0-SNAPSHOT", "compile",
                sysRoot.resolve("pom.xml").toString(), null
        ));

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("17");
        ctx.setModules(List.of(sys, app));

        KbKotlinLanguageServer server = new KbKotlinLanguageServer();
        server.updateWorkspace(ctx);
        this.activeServer = server;

        String callerUri = caller.toUri().toString();
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(callerUri, "kotlin", 1, dotSrc)
        ));

        // C5: Cross-module member completion
        List<String> dotLabels = completeLabels(server, callerUri, new Position(2, 16));
        assertTrue(dotLabels.stream().anyMatch(l -> l.startsWith("displayName")),
                "Expected cross-module Kotlin member displayName, got: " + dotLabels);

        // C6: Unsaved edit in sibling Kotlin file
        String updatedSysUser = sysUserSrc.replace("fun displayName()", "fun unsavedPing(): String = \"p\"\n    fun displayName()");
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(sysUser.toUri().toString(), "kotlin", 1, updatedSysUser)
        ));
        String unsavedQuery = """
                package demo
                fun run(u: SysUser): String {
                    return u.unsaved
                }
                """;
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(callerUri, "kotlin", 2, unsavedQuery)
        ));
        List<String> unsavedLabels = completeLabels(server, callerUri, new Position(2, 20));
        assertTrue(unsavedLabels.stream().anyMatch(l -> l.startsWith("unsavedPing")),
                "Expected unsaved sibling Kotlin method unsavedPing, got: " + unsavedLabels);

        // C9: Type position after `:` and postfix `.sout`
        String typeSrc = """
                package demo
                fun run() {
                    val x: SysUs
                }
                """;
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(callerUri, "kotlin", 3, typeSrc)
        ));
        List<String> typeLabels = completeLabels(server, callerUri, new Position(2, 16));
        assertTrue(typeLabels.contains("SysUser"), "Expected SysUser after ':', got: " + typeLabels);

        String postfixSrc = """
                package demo
                fun run(msg: String) {
                    msg.sou
                }
                """;
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(callerUri, "kotlin", 4, postfixSrc)
        ));
        List<String> postfixLabels = completeLabels(server, callerUri, new Position(2, 11));
        assertTrue(postfixLabels.contains("sout"), "Expected Kotlin postfix 'sout', got: " + postfixLabels);
    }

    private static List<String> completeLabels(KbKotlinLanguageServer server, String uri, Position pos) throws Exception {
        Either<List<CompletionItem>, CompletionList> res = server.getTextDocumentService().completion(
                new CompletionParams(new TextDocumentIdentifier(uri), pos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        List<CompletionItem> items = res.isRight() ? res.getRight().getItems() : res.getLeft();
        return items.stream().map(CompletionItem::getLabel).toList();
    }
}
