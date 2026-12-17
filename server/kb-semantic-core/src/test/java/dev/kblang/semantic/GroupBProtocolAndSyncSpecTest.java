package dev.kblang.semantic;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.Location;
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
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Group B specification tests for {@code kb-java-server}:
 * JSON-RPC stdio transport purity (B1), incremental/full document sync (B2),
 * UTF-16 surrogate pairs / Chinese / CRLF offsets (B3),
 * concurrency & cancellation (B4), and sync-window diagnostic suppression (B5).
 */
class GroupBProtocolAndSyncSpecTest {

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
    @DisplayName("B1: Real JSON-RPC pipe transport handles initialize -> didOpen -> completion -> shutdown cleanly")
    void b1_stdioJsonRpcTransportAndLifecycleIsPure(@TempDir Path tempDir) throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src/main/java/demo"));
        Path file = srcDir.resolve("PipeDemo.java");
        String code = """
                package demo;
                public class PipeDemo {
                    void run() {
                        System.out.pr
                    }
                }
                """;
        Files.writeString(file, code);

        PipedOutputStream clientToServerOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientToServerOut, 65536);
        PipedOutputStream serverToClientOut = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverToClientOut, 65536);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        server.updateWorkspace(singleModuleWorkspace(tempDir));
        Launcher<LanguageClient> serverLauncher = LSPLauncher.createServerLauncher(server, serverIn, serverToClientOut);
        server.connect(serverLauncher.getRemoteProxy());

        RecordingClient client = new RecordingClient();
        Launcher<LanguageServer> clientLauncher = LSPLauncher.createClientLauncher(client, clientIn, clientToServerOut);

        Future<Void> serverListening = serverLauncher.startListening();
        Future<Void> clientListening = clientLauncher.startListening();
        LanguageServer remote = clientLauncher.getRemoteProxy();

        try {
            InitializeResult init = remote.initialize(new InitializeParams()).get(TIMEOUT_SEC, TimeUnit.SECONDS);
            assertNotNull(init.getCapabilities());
            assertTrue(Boolean.TRUE.equals(init.getCapabilities().getDefinitionProvider().getLeft()));

            String uri = file.toUri().toString();
            remote.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                    new TextDocumentItem(uri, "java", 1, code)
            ));

            Either<List<CompletionItem>, CompletionList> comp = remote.getTextDocumentService()
                    .completion(new CompletionParams(new TextDocumentIdentifier(uri), new Position(3, 21)))
                    .get(TIMEOUT_SEC, TimeUnit.SECONDS);
            List<CompletionItem> items = comp.isRight() ? comp.getRight().getItems() : comp.getLeft();
            assertTrue(items.stream().anyMatch(i -> i.getLabel().startsWith("println(")),
                    "Expected println over JSON-RPC pipe, got: " + items.stream().map(CompletionItem::getLabel).toList());

            remote.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
        } finally {
            clientToServerOut.close();
            serverToClientOut.close();
            serverListening.cancel(true);
            clientListening.cancel(true);
        }
    }

    @Test
    @DisplayName("B2: Incremental range edits, full replacement, didSave, and didClose reverting to disk")
    void b2_incrementalAndFullDocumentSyncAndCloseRevertsToDisk(@TempDir Path tempDir) throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src/main/java/demo"));
        Path file = srcDir.resolve("SyncDoc.java");
        String diskContent = "package demo;\npublic class SyncDoc {\n    int x = 1;\n}\n";
        Files.writeString(file, diskContent);

        KbJavaLanguageServer server = startServer(singleModuleWorkspace(tempDir));
        String uri = file.toUri().toString();

        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, "java", 1, diskContent)
        ));

        // Incremental edit: replace "1" with "42" on line 2, cols 12..13
        TextDocumentContentChangeEvent edit = new TextDocumentContentChangeEvent();
        edit.setRange(new Range(new Position(2, 12), new Position(2, 13)));
        edit.setText("42");
        server.getTextDocumentService().didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(uri, 2), List.of(edit)
        ));
        assertTrue(server.getCompilerEngine().getDocumentContent(file.toUri()).contains("int x = 42;"),
                "Incremental edit must update in-memory buffer");

        // Full replacement
        String fullReplaced = "package demo;\npublic class SyncDoc {\n    int y = 99;\n}\n";
        server.getTextDocumentService().didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(uri, 3),
                List.of(new TextDocumentContentChangeEvent(fullReplaced))
        ));
        assertEquals(fullReplaced, server.getCompilerEngine().getDocumentContent(file.toUri()));

        server.getTextDocumentService().didSave(new DidSaveTextDocumentParams(new TextDocumentIdentifier(uri)));
        server.getTextDocumentService().didClose(new DidCloseTextDocumentParams(new TextDocumentIdentifier(uri)));

        // After didClose, buffer reverts to persisted disk content
        assertEquals(diskContent, server.getCompilerEngine().getDocumentContent(file.toUri()));
    }

    @Test
    @DisplayName("B3: Chinese characters, UTF-16 Emoji surrogate pairs, and Windows CRLF line endings keep offsets exact")
    void b3_utf16SurrogatePairsChineseAndCrlfOffsetsStayExact(@TempDir Path tempDir) throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src/main/java/demo"));
        Path file = srcDir.resolve("Utf16Crlf.java");

        // Line 3 contains Chinese + 🚀 (UTF-16 surrogate pair = 2 chars) before `label.len`
        String crlfSource =
                "package demo;\r\n"
                + "public class Utf16Crlf {\r\n"
                + "    void test(String label) {\r\n"
                + "        String msg = \"中文🚀\"; int n = label.len;\r\n"
                + "    }\r\n"
                + "}\r\n";
        Files.writeString(file, crlfSource);

        KbJavaLanguageServer server = startServer(singleModuleWorkspace(tempDir));
        String uri = file.toUri().toString();
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, "java", 1, crlfSource)
        ));

        // 1. Completion after UTF-16 surrogate pair on CRLF line
        String line3 = "        String msg = \"中文🚀\"; int n = label.len;";
        int colAfterLen = line3.indexOf("label.len") + "label.len".length();
        Either<List<CompletionItem>, CompletionList> comp = server.getTextDocumentService()
                .completion(new CompletionParams(new TextDocumentIdentifier(uri), new Position(3, colAfterLen)))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        List<CompletionItem> items = comp.isRight() ? comp.getRight().getItems() : comp.getLeft();
        assertTrue(items.stream().anyMatch(i -> i.getLabel().startsWith("length(")),
                "Expected length() after Chinese + Emoji on CRLF line, got: "
                        + items.stream().map(CompletionItem::getLabel).toList());

        // 2. Incremental range edit on CRLF line after Emoji must replace exact slice and preserve \r\n
        int lenStart = line3.indexOf("len;");
        TextDocumentContentChangeEvent replaceLen = new TextDocumentContentChangeEvent();
        replaceLen.setRange(new Range(new Position(3, lenStart), new Position(3, lenStart + 3)));
        replaceLen.setText("length()");
        server.getTextDocumentService().didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(uri, 2), List.of(replaceLen)
        ));
        String updated = server.getCompilerEngine().getDocumentContent(file.toUri());
        assertTrue(updated.contains("\"中文🚀\"; int n = label.length();\r\n"),
                "Incremental edit on CRLF line after Emoji must preserve exact UTF-16 offsets and CRLF, got: " + updated);

        // 3. Go-to-definition on `label` after Emoji in CRLF file resolves parameter declaration cleanly
        int labelCol = updated.split("\n")[3].indexOf("label.length()") + 1;
        List<Location> defs = server.getCompilerEngine().goToDefinition(file.toUri(), new Position(3, labelCol));
        assertFalse(defs.isEmpty(), "Expected definition for 'label' after Emoji in CRLF file");
        assertEquals(2, defs.get(0).getRange().getStart().getLine());
    }

    @Test
    @DisplayName("B4: Concurrent rapid didChange + completion stay thread-safe and requests support cancellation")
    void b4_rapidConcurrentEditsAndRequestCancellationStayStable(@TempDir Path tempDir) throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src/main/java/demo"));
        Path file = srcDir.resolve("ConcurrentDoc.java");
        String base = """
                package demo;
                public class ConcurrentDoc {
                    void run() {
                        System.out.pr
                    }
                }
                """;
        Files.writeString(file, base);

        KbJavaLanguageServer server = startServer(singleModuleWorkspace(tempDir));
        String uri = file.toUri().toString();
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, "java", 1, base)
        ));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<?>> tasks = new ArrayList<>();
        try {
            for (int i = 0; i < 12; i++) {
                final int ver = i + 2;
                tasks.add(pool.submit(() -> {
                    String next = base.replace("System.out.pr", "System.out.pri");
                    server.getTextDocumentService().didChange(new DidChangeTextDocumentParams(
                            new VersionedTextDocumentIdentifier(uri, ver),
                            List.of(new TextDocumentContentChangeEvent(next))
                    ));
                }));
                tasks.add(pool.submit(() -> {
                    CompletableFuture<?> f = server.getTextDocumentService().completion(
                            new CompletionParams(new TextDocumentIdentifier(uri), new Position(3, 21))
                    );
                    if (ver % 3 == 0) {
                        f.cancel(true);
                    } else {
                        try {
                            f.get(TIMEOUT_SEC, TimeUnit.SECONDS);
                        } catch (Exception ignored) {
                        }
                    }
                }));
            }
            for (Future<?> t : tasks) {
                t.get(TIMEOUT_SEC, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        // Server remains healthy after concurrent churn & cancellations
        Either<List<CompletionItem>, CompletionList> after = server.getTextDocumentService()
                .completion(new CompletionParams(new TextDocumentIdentifier(uri), new Position(3, 22)))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(after);
    }

    @Test
    @DisplayName("B5: kb/syncStatus suppresses diagnostics while syncing and rechecks open documents after sync")
    void b5_syncStatusSuppressesDiagnosticsDuringSyncAndRechecksAfter(@TempDir Path tempDir) throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src/main/java/demo"));
        Path broken = srcDir.resolve("BrokenDuringSync.java");
        String brokenSrc = """
                package demo;
                public class BrokenDuringSync {
                    UnknownType field;
                }
                """;
        Files.writeString(broken, brokenSrc);

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        RecordingClient client = new RecordingClient();
        server.connect(client);
        server.updateWorkspace(singleModuleWorkspace(tempDir));
        this.activeServer = server;

        String uri = broken.toUri().toString();
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, "java", 1, brokenSrc)
        ));

        // 1. Before syncing, broken file reports Error diagnostic
        assertFalse(errorsFor(server, broken).isEmpty(), "Expected Error diagnostic before sync starts");

        // 2. kb/syncStatus(syncing=true) clears published diagnostics and suppresses diagnose()
        KbJavaLanguageServer.SyncStatusParams syncing = new KbJavaLanguageServer.SyncStatusParams();
        syncing.setSyncing(true);
        server.syncStatus(syncing);
        assertTrue(server.getCompilerEngine().isSyncInProgress());
        assertTrue(errorsFor(server, broken).isEmpty(), "Diagnostics must be suppressed while syncing=true");
        assertTrue(client.diagnosticsByUri.getOrDefault(uri, List.of()).isEmpty(),
                "clearOpenDiagnostics must publish empty diagnostics for open files");

        // 3. kb/syncStatus(syncing=false) restores diagnostics and rechecks open documents
        CountDownLatch rechecked = new CountDownLatch(1);
        client.onDiagnostics = (dUri, diags) -> {
            if (!diags.isEmpty()) {
                rechecked.countDown();
            }
        };
        syncing.setSyncing(false);
        server.syncStatus(syncing);
        assertFalse(server.getCompilerEngine().isSyncInProgress());
        assertFalse(errorsFor(server, broken).isEmpty(), "Diagnostics must return after syncing=false");
        assertTrue(rechecked.await(TIMEOUT_SEC, TimeUnit.SECONDS),
                "recheckOpenDocuments must republish diagnostics after sync completes");
    }

    @Test
    void b6_concurrentInvalidateWorkspaceCacheDoesNotThrowClosedFileSystemException(@TempDir Path tempDir)
            throws Exception {
        Path pkg = tempDir.resolve("src/main/java/demo");
        Files.createDirectories(pkg);
        Path recordFile = pkg.resolve("SummaryVO.java");
        String src = """
                package demo;
                import java.time.LocalDateTime;
                import java.util.List;
                public record SummaryVO(List<String> items, LocalDateTime createdAt) {
                    public int count() {
                        return items == null ? 0 : items.size();
                    }
                }
                """;
        Files.writeString(recordFile, src);

        KbJavaLanguageServer server = startServer(singleModuleWorkspace(tempDir));
        JavaCompilerEngine engine = server.getCompilerEngine();
        engine.openDocument(recordFile.toUri(), src);

        java.io.ByteArrayOutputStream errBuf = new java.io.ByteArrayOutputStream();
        java.io.PrintStream origErr = System.err;
        System.setErr(new java.io.PrintStream(errBuf, true, java.nio.charset.StandardCharsets.UTF_8));
        try {
            CountDownLatch start = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(true);
            java.util.concurrent.atomic.AtomicReference<Throwable> workerFailure = new java.util.concurrent.atomic.AtomicReference<>();

            CompletableFuture<Void> invalidator = CompletableFuture.runAsync(() -> {
                try {
                    start.await();
                    for (int i = 0; i < 40 && running.get(); i++) {
                        engine.invalidateWorkspaceCache();
                        Thread.sleep(2);
                    }
                } catch (Throwable t) {
                    workerFailure.compareAndSet(null, t);
                }
            });

            CompletableFuture<Void> diagnoser = CompletableFuture.runAsync(() -> {
                try {
                    start.await();
                    for (int i = 0; i < 20; i++) {
                        Map<URI, List<Diagnostic>> res = engine.diagnose(recordFile.toUri());
                        URI norm = recordFile.toAbsolutePath().normalize().toUri();
                        List<Diagnostic> errs = res.getOrDefault(norm, List.of()).stream()
                                .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                                .toList();
                        if (!errs.isEmpty()) {
                            throw new AssertionError("Unexpected error diagnostics: " + errs);
                        }
                    }
                } catch (Throwable t) {
                    workerFailure.compareAndSet(null, t);
                } finally {
                    running.set(false);
                }
            });

            start.countDown();
            CompletableFuture.allOf(invalidator, diagnoser).get(30, TimeUnit.SECONDS);
            assertNull(workerFailure.get(), "Concurrent worker failed: " + workerFailure.get());
        } finally {
            System.setErr(origErr);
        }

        String stderr = errBuf.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(stderr.contains("ClosedFileSystemException"),
                "Must not hit ClosedFileSystemException during concurrent invalidation:\n" + stderr);
        assertFalse(stderr.contains("Diagnostics failed"),
                "Diagnostics must not fail during concurrent invalidation:\n" + stderr);
    }

    @Test
    void b7_concurrentSemanticTokensAndInlayHintsOnSameCachedSessionDoNotCorruptJavac(@TempDir Path tempDir)
            throws Exception {
        Path pkg = tempDir.resolve("src/main/java/demo");
        Files.createDirectories(pkg);
        Path testFile = pkg.resolve("ConcurrentReadTest.java");
        String src = """
                package demo;

                import java.time.LocalDateTime;
                import java.util.List;
                import static java.util.Collections.emptyList;
                import static java.util.Objects.requireNonNull;

                public class ConcurrentReadTest {
                    public List<String> run(String input, LocalDateTime now) {
                        String checked = requireNonNull(input, "input");
                        Runnable r = new Runnable() {
                            @Override
                            public void run() {
                                System.out.println(checked + ":" + now.toString());
                            }
                        };
                        r.run();
                        return emptyList();
                    }
                }
                """;
        Files.writeString(testFile, src);

        KbJavaLanguageServer server = startServer(singleModuleWorkspace(tempDir));
        JavaCompilerEngine engine = server.getCompilerEngine();
        engine.openDocument(testFile.toUri(), src);
        URI uri = testFile.toUri();

        java.io.ByteArrayOutputStream errBuf = new java.io.ByteArrayOutputStream();
        java.io.PrintStream origErr = System.err;
        System.setErr(new java.io.PrintStream(errBuf, true, java.nio.charset.StandardCharsets.UTF_8));
        try {
            int threads = 6;
            CountDownLatch start = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
            List<CompletableFuture<Void>> futures = new java.util.ArrayList<>();
            Range fullRange = new Range(new Position(0, 0), new Position(30, 0));

            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(CompletableFuture.runAsync(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 15; i++) {
                            if (i % 5 == 0 && tid == 0) {
                                // Periodically force a fresh cached session so lazy ClassFinder/Attr runs under contention
                                engine.updateDocument(uri, src + "\n");
                                engine.updateDocument(uri, src);
                            }
                            switch (tid % 3) {
                                case 0 -> {
                                    var tokens = engine.semanticTokensFull(uri);
                                    if (tokens == null || tokens.getData() == null) {
                                        throw new AssertionError("Expected non-null semantic tokens");
                                    }
                                }
                                case 1 -> {
                                    var hints = InlayHintProvider.provide(engine, uri, fullRange);
                                    if (hints == null) {
                                        throw new AssertionError("Expected non-null inlay hints");
                                    }
                                }
                                default -> JavaIdeaFeatures.documentHighlight(engine, uri, new Position(9, 16));
                            }
                        }
                    } catch (Throwable ex) {
                        failure.compareAndSet(null, ex);
                    }
                }));
            }

            start.countDown();
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(30, TimeUnit.SECONDS);
            assertNull(failure.get(), "Concurrent session readers failed: " + failure.get());
        } finally {
            System.setErr(origErr);
        }

        String stderr = errBuf.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(stderr.contains("semanticTokensFull failed"),
                "semanticTokensFull must not fail under concurrency:\n" + stderr);
        assertFalse(stderr.contains("inlayHint failed"),
                "inlayHint must not fail under concurrency:\n" + stderr);
        assertFalse(stderr.contains("AssertionError"),
                "javac must not throw AssertionError under concurrency:\n" + stderr);
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private KbJavaLanguageServer startServer(WorkspaceContext ctx) {
        KbJavaLanguageServer server = new KbJavaLanguageServer();
        server.updateWorkspace(ctx);
        this.activeServer = server;
        return server;
    }

    private static WorkspaceContext singleModuleWorkspace(Path root) {
        ModuleInfo mod = new ModuleInfo("demo", root.toString());
        mod.setGroupId("dev.kblang.groupb");
        mod.setSourceRoots(List.of(root.resolve("src/main/java").toString()));
        mod.setLanguages(List.of("java"));
        WorkspaceContext ctx = new WorkspaceContext(root.toString(), root.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ctx.setModules(List.of(mod));
        return ctx;
    }

    private static List<Diagnostic> errorsFor(KbJavaLanguageServer server, Path file) {
        URI normalized = file.toAbsolutePath().normalize().toUri();
        Map<URI, List<Diagnostic>> map = server.getCompilerEngine().diagnose(file.toUri());
        return map.getOrDefault(normalized, List.of()).stream()
                .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                .toList();
    }

    private static final class RecordingClient implements LanguageClient {
        final Map<String, List<Diagnostic>> diagnosticsByUri = new ConcurrentHashMap<>();
        volatile java.util.function.BiConsumer<String, List<Diagnostic>> onDiagnostics;

        @Override
        public void telemetryEvent(Object object) {
        }

        @Override
        public void publishDiagnostics(PublishDiagnosticsParams diagnostics) {
            if (diagnostics != null && diagnostics.getUri() != null) {
                diagnosticsByUri.put(diagnostics.getUri(), diagnostics.getDiagnostics());
                var cb = onDiagnostics;
                if (cb != null) {
                    cb.accept(diagnostics.getUri(), diagnostics.getDiagnostics());
                }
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
