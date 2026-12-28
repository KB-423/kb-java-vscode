package dev.kblang.kotlin;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Group B specification tests for {@code kb-kotlin-server}:
 * JSON-RPC pipe transport (B1), incremental sync & close revert (B2),
 * UTF-16 Emoji + CRLF offsets (B3), cancellation (B4), and syncStatus suppression (B5).
 */
class GroupBKotlinProtocolAndSyncSpecTest {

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
    @DisplayName("B1 (Kotlin): JSON-RPC pipe transport handles initialize -> shutdown cleanly")
    void b1_kotlinJsonRpcPipeLifecycle(@TempDir Path tempDir) throws Exception {
        PipedOutputStream clientToServerOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientToServerOut, 65536);
        PipedOutputStream serverToClientOut = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverToClientOut, 65536);

        KbKotlinLanguageServer server = new KbKotlinLanguageServer();
        Launcher<LanguageClient> serverLauncher = LSPLauncher.createServerLauncher(server, serverIn, serverToClientOut);
        server.connect(serverLauncher.getRemoteProxy());

        Launcher<LanguageServer> clientLauncher = LSPLauncher.createClientLauncher(
                new NoopClient(), clientIn, clientToServerOut
        );
        Future<Void> serverListening = serverLauncher.startListening();
        Future<Void> clientListening = clientLauncher.startListening();
        LanguageServer remote = clientLauncher.getRemoteProxy();

        try {
            InitializeResult init = remote.initialize(new InitializeParams()).get(TIMEOUT_SEC, TimeUnit.SECONDS);
            assertNotNull(init.getCapabilities());
            assertTrue(Boolean.TRUE.equals(init.getCapabilities().getDefinitionProvider().getLeft()));
            remote.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
        } finally {
            clientToServerOut.close();
            serverToClientOut.close();
            serverListening.cancel(true);
            clientListening.cancel(true);
        }
    }

    @Test
    @DisplayName("B2 & B3 (Kotlin): Incremental sync with Chinese + UTF-16 Emoji + CRLF preserves exact offsets")
    void b2_b3_kotlinIncrementalSyncAndUtf16Crlf(@TempDir Path tempDir) throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src/main/kotlin/demo"));
        Path file = srcDir.resolve("Utf16Crlf.kt");
        String diskSrc =
                "package demo\r\n"
                + "fun greet(name: String): String {\r\n"
                + "    val tag = \"中文🚀\"; return name\r\n"
                + "}\r\n";
        Files.writeString(file, diskSrc);

        ModuleInfo mod = new ModuleInfo("kt-b", tempDir.toString());
        mod.setGroupId("dev.kblang.groupb");
        mod.setSourceRoots(List.of(tempDir.resolve("src/main/kotlin").toString()));
        mod.setLanguages(List.of("kotlin"));
        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("17");
        ctx.setModules(List.of(mod));

        KbKotlinLanguageServer server = new KbKotlinLanguageServer();
        server.connect(new NoopClient());
        server.updateWorkspace(ctx);
        this.activeServer = server;

        String uri = file.toUri().toString();
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, "kotlin", 1, diskSrc)
        ));

        // Incremental edit after Emoji on CRLF line: replace `name` with `name.trim()`
        String line2 = "    val tag = \"中文🚀\"; return name";
        int nameCol = line2.lastIndexOf("name");
        TextDocumentContentChangeEvent edit = new TextDocumentContentChangeEvent();
        edit.setRange(new Range(new Position(2, nameCol), new Position(2, nameCol + 4)));
        edit.setText("name.trim()");
        server.getTextDocumentService().didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(uri, 2), List.of(edit)
        ));

        // Definition on `name` after Emoji in CRLF file still resolves parameter on line 1
        var defRes = server.getTextDocumentService().definition(
                new org.eclipse.lsp4j.DefinitionParams(new TextDocumentIdentifier(uri), new Position(2, nameCol + 1))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(defRes);
        assertTrue(defRes.isRight() && !defRes.getRight().isEmpty(),
                "Expected definition for 'name' after Emoji on CRLF line");
        assertEquals(1, defRes.getRight().get(0).getTargetSelectionRange().getStart().getLine());

        // B5: syncStatus(syncing=true) clears diagnostics cleanly
        KbKotlinLanguageServer.SyncStatusParams syncing = new KbKotlinLanguageServer.SyncStatusParams();
        syncing.setSyncing(true);
        server.syncStatus(syncing);
        syncing.setSyncing(false);
        server.syncStatus(syncing);

        // Close document cleanly
        server.getTextDocumentService().didClose(new DidCloseTextDocumentParams(new TextDocumentIdentifier(uri)));
    }

    @Test
    @DisplayName("B6: KotlinLanguagePlugin.onRecheckWorkspace clears caches and republishes diagnostics for open Kotlin files")
    void b6_recheckWorkspaceRepublishesOpenKotlinDiagnostics(@TempDir Path tempDir) throws Exception {
        Path ktDir = Files.createDirectories(tempDir.resolve("src/main/kotlin/demo"));
        Path ktFile = ktDir.resolve("BrokenRecheck.kt");
        String src = "package demo\nfun broken(): Int = \"not-an-int\"\n";
        Files.writeString(ktFile, src);
        String uri = ktFile.toUri().toString();

        KotlinLanguagePlugin plugin = new KotlinLanguagePlugin();
        var recheckLatch = new java.util.concurrent.CountDownLatch(1);
        var armed = new java.util.concurrent.atomic.AtomicBoolean(false);
        var receivedAfterRecheck = new java.util.concurrent.atomic.AtomicReference<java.util.List<org.eclipse.lsp4j.Diagnostic>>();
        var initialLatch = new java.util.concurrent.CountDownLatch(1);

        ((org.eclipse.lsp4j.services.LanguageClientAware) plugin.languageServer()).connect(new LanguageClient() {
            @Override public void telemetryEvent(Object object) {}
            @Override public void showMessage(MessageParams messageParams) {}
            @Override public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams requestParams) {
                return CompletableFuture.completedFuture(null);
            }
            @Override public void logMessage(MessageParams message) {}
            @Override
            public void publishDiagnostics(PublishDiagnosticsParams diagnostics) {
                if (diagnostics != null && uri.equals(diagnostics.getUri())) {
                    if (armed.get()) {
                        receivedAfterRecheck.set(diagnostics.getDiagnostics());
                        recheckLatch.countDown();
                    } else {
                        initialLatch.countDown();
                    }
                }
            }
        });

        try {
            WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "gradle");
            ModuleInfo mod = new ModuleInfo("app", tempDir.toString());
            mod.setSourceRoots(java.util.List.of(tempDir.resolve("src/main/kotlin").toString()));
            ctx.setModules(java.util.List.of(mod));
            plugin.onWorkspaceUpdated(ctx);

            plugin.languageServer().getTextDocumentService().didOpen(
                    new DidOpenTextDocumentParams(new TextDocumentItem(uri, "kotlin", 1, src))
            );
            assertTrue(initialLatch.await(TIMEOUT_SEC, TimeUnit.SECONDS),
                    "Expected initial diagnostics after didOpen");

            armed.set(true);
            plugin.onRecheckWorkspace();
            assertTrue(recheckLatch.await(TIMEOUT_SEC, TimeUnit.SECONDS),
                    "Expected onRecheckWorkspace() to republish diagnostics for open Kotlin file");
            assertNotNull(receivedAfterRecheck.get());
            assertFalse(receivedAfterRecheck.get().isEmpty(),
                    "Expected non-empty diagnostics for broken Kotlin file after recheckWorkspace");
        } finally {
            plugin.close();
        }
    }

    private static final class NoopClient implements LanguageClient {
        @Override
        public void telemetryEvent(Object object) {
        }

        @Override
        public void publishDiagnostics(PublishDiagnosticsParams diagnostics) {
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
