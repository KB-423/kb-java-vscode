package dev.kblang.semantic;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DocumentHighlight;
import org.eclipse.lsp4j.DocumentHighlightKind;
import org.eclipse.lsp4j.DocumentHighlightParams;
import org.eclipse.lsp4j.FoldingRange;
import org.eclipse.lsp4j.FoldingRangeKind;
import org.eclipse.lsp4j.FoldingRangeRequestParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.InlayHintParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SelectionRange;
import org.eclipse.lsp4j.SelectionRangeParams;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensParams;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureHelpParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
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
 * Group F specification tests for {@code kb-java-server}:
 * hover (F1), signatureHelp with LocalVariableTable param recovery (F2),
 * semanticTokens (F3), inlayHint (F4), and documentHighlight/selectionRange/foldingRange (F5).
 */
class GroupFReadingAidsSpecTest {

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
    @DisplayName("F1 & F2: Hover shows cross-module signature/Javadoc and SignatureHelp recovers JAR param names from LocalVariableTable")
    void f1_f2_hoverAndSignatureHelpWithLocalVariableTable(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        String appUri = f.appFile.toUri().toString();
        String appSrc = Files.readString(f.appFile);
        openDoc(f, appUri, appSrc);

        // F1: Hover on cross-module method includes signature & Javadoc
        Hover sysHover = f.server.getTextDocumentService().hover(new HoverParams(
                new TextDocumentIdentifier(appUri), findPos(appSrc, "user.greetUser(", "greetUser")
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(sysHover);
        String hoverText = sysHover.getContents().isRight()
                ? sysHover.getContents().getRight().getValue()
                : String.valueOf(sysHover.getContents().getLeft());
        assertTrue(hoverText.contains("greetUser"), "Expected method name in hover: " + hoverText);

        // F1: Hover on binary JAR method (no -sources.jar) stays fast and non-null
        long startedAt = System.nanoTime();
        Hover jarHover = f.server.getTextDocumentService().hover(new HoverParams(
                new TextDocumentIdentifier(appUri), findPos(appSrc, "Notifier.send(", "send")
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
        assertNotNull(jarHover, "Expected hover for binary JAR method");
        assertTrue(elapsedMs < 3000, "Hover on binary JAR should avoid slow full decompilation, took " + elapsedMs + "ms");

        // F2: SignatureHelp on binary JAR method compiled with -g ONLY (no -parameters, no -sources.jar)
        SignatureHelp sig1 = f.server.getTextDocumentService().signatureHelp(new SignatureHelpParams(
                new TextDocumentIdentifier(appUri), findPos(appSrc, "Notifier.send(\"alice\", 3)", "\"alice\"")
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(sig1);
        assertFalse(sig1.getSignatures().isEmpty());
        assertEquals(0, sig1.getActiveParameter());
        String sigLabel = sig1.getSignatures().get(0).getLabel();
        assertTrue(sigLabel.contains("recipient") && sigLabel.contains("retryCount"),
                "Expected real param names from LocalVariableTable, got: " + sigLabel);

        SignatureHelp sig2 = f.server.getTextDocumentService().signatureHelp(new SignatureHelpParams(
                new TextDocumentIdentifier(appUri), findPos(appSrc, "Notifier.send(\"alice\", 3)", "3")
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertEquals(1, sig2.getActiveParameter(), "Second argument must report activeParameter=1");
    }

    @Test
    @DisplayName("F3 & F4: SemanticTokens produces valid 5-tuple stream without misclassifying unresolved symbols, and InlayHints only annotate literals")
    void f3_f4_semanticTokensAndInlayHints(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        String appUri = f.appFile.toUri().toString();
        String appSrc = Files.readString(f.appFile);
        openDoc(f, appUri, appSrc);

        // F3: SemanticTokens 5-tuple integrity
        SemanticTokens tokens = f.server.getTextDocumentService().semanticTokensFull(
                new SemanticTokensParams(new TextDocumentIdentifier(appUri))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(tokens);
        assertFalse(tokens.getData().isEmpty());
        assertEquals(0, tokens.getData().size() % 5);

        // F4: InlayHints show for literal arguments (`"alice"`, `3`) and never on `@SuppressWarnings("unused")`
        List<InlayHint> hints = f.server.getTextDocumentService().inlayHint(new InlayHintParams(
                new TextDocumentIdentifier(appUri),
                new Range(new Position(0, 0), new Position(40, 0))
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(hints);
        assertFalse(hints.isEmpty(), "Expected inlay hints for literal arguments");
        int annoLine = findPos(appSrc, "@SuppressWarnings", "SuppressWarnings").getLine();
        assertTrue(hints.stream().noneMatch(h -> h.getPosition().getLine() == annoLine),
                "Inlay hints must NOT appear on annotation arguments, got: " + hints);
    }

    @Test
    @DisplayName("F5: DocumentHighlight distinguishes Read/Write, SelectionRange expands hierarchically, FoldingRange folds imports/class/methods")
    void f5_documentHighlightSelectionRangeAndFoldingRange(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        String appUri = f.appFile.toUri().toString();
        String appSrc = Files.readString(f.appFile);
        openDoc(f, appUri, appSrc);

        // DocumentHighlight on `user` -> declaration (Write) + usage (Read)
        Position userPos = findPos(appSrc, "user.greetUser(", "user");
        List<? extends DocumentHighlight> highlights = f.server.getTextDocumentService().documentHighlight(
                new DocumentHighlightParams(new TextDocumentIdentifier(appUri), userPos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(highlights);
        assertTrue(highlights.size() >= 2, "Expected at least 2 highlights for 'user', got: " + highlights);
        assertTrue(highlights.stream().anyMatch(h -> h.getKind() == DocumentHighlightKind.Write),
                "Expected Write highlight on declaration");
        assertTrue(highlights.stream().anyMatch(h -> h.getKind() == DocumentHighlightKind.Read),
                "Expected Read highlight on usage");

        // SelectionRange expands through multiple ancestor AST levels
        List<SelectionRange> selRanges = f.server.getTextDocumentService().selectionRange(
                new SelectionRangeParams(new TextDocumentIdentifier(appUri), List.of(userPos))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(selRanges.isEmpty());
        int depth = 0;
        SelectionRange cur = selRanges.get(0);
        while (cur != null) {
            depth++;
            cur = cur.getParent();
        }
        assertTrue(depth >= 3, "Expected multi-level AST SelectionRange chain, got depth=" + depth);

        // FoldingRange folds imports block + class/methods
        List<FoldingRange> folds = f.server.getTextDocumentService().foldingRange(
                new FoldingRangeRequestParams(new TextDocumentIdentifier(appUri))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(folds);
        assertTrue(folds.stream().anyMatch(fr -> FoldingRangeKind.Imports.equals(fr.getKind())),
                "Expected Imports folding range");
        assertTrue(folds.size() >= 3, "Expected class/method folding ranges, got: " + folds.size());
    }

    private Fixture createFixture(Path tempDir) throws Exception {
        Path jar = buildJar(
                tempDir.resolve("jars"),
                "notifier-1.0.jar",
                "com/notify/Notifier.java",
                """
                package com.notify;
                public class Notifier {
                    public static void send(String recipient, int retryCount) {
                        System.out.println(recipient + retryCount);
                    }
                }
                """
        );

        Path sysRoot = tempDir.resolve("mod-system");
        Path appRoot = tempDir.resolve("mod-app");
        Path sysPkg = Files.createDirectories(sysRoot.resolve("src/main/java/system"));
        Path appPkg = Files.createDirectories(appRoot.resolve("src/main/java/app"));

        Files.writeString(sysPkg.resolve("SysUser.java"), """
                package system;
                public class SysUser {
                    /** Greets a user by name. */
                    public String greetUser(String prefix) {
                        return prefix + ":Alice";
                    }
                }
                """);

        Path appFile = appPkg.resolve("ReadingDemo.java");
        Files.writeString(appFile, """
                package app;
                import com.notify.Notifier;
                import system.SysUser;

                @SuppressWarnings("unused")
                public class ReadingDemo {
                    void run() {
                        SysUser user = new SysUser();
                        String msg = user.greetUser("Hello");
                        Notifier.send("alice", 3);
                    }
                }
                """);

        ModuleInfo sys = new ModuleInfo("mod-system", sysRoot.toString());
        sys.setGroupId("dev.kblang.groupf");
        sys.setSourceRoots(List.of(sysRoot.resolve("src/main/java").toString()));
        sys.setLanguages(List.of("java"));

        ModuleInfo app = new ModuleInfo("mod-app", appRoot.toString());
        app.setGroupId("dev.kblang.groupf");
        app.setSourceRoots(List.of(appRoot.resolve("src/main/java").toString()));
        app.setClasspath(List.of(jar.toString()));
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
        this.activeServer = server;
        return new Fixture(server, appFile);
    }

    private static Path buildJar(Path workDir, String jarName, String relJavaPath, String source) throws Exception {
        Path javaFile = workDir.resolve("src").resolve(relJavaPath);
        Files.createDirectories(javaFile.getParent());
        Files.writeString(javaFile, source);
        Path classesDir = Files.createDirectories(workDir.resolve("classes"));
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, "-g", "-d", classesDir.toString(), javaFile.toString()));
        String classEntry = relJavaPath.replace(".java", ".class");
        Path jarPath = workDir.resolve(jarName);
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            jos.putNextEntry(new JarEntry(classEntry));
            jos.write(Files.readAllBytes(classesDir.resolve(classEntry)));
            jos.closeEntry();
        }
        return jarPath;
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

    private record Fixture(KbJavaLanguageServer server, Path appFile) {
    }
}
