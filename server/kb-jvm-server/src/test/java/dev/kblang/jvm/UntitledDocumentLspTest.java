package dev.kblang.jvm;

import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionContext;
import org.eclipse.lsp4j.CodeActionKind;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DocumentFormattingParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.FormattingOptions;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UntitledDocumentLspTest {

    private static final long TIMEOUT_SEC = 15;

    private static final class CapturingClient implements LanguageClient {
        final Map<String, List<Diagnostic>> diagnostics = new ConcurrentHashMap<>();

        @Override
        public void telemetryEvent(Object object) {
        }

        @Override
        public void publishDiagnostics(PublishDiagnosticsParams params) {
            diagnostics.put(params.getUri(), params.getDiagnostics());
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

    @Test
    void untitledJavaDocumentSupportsFormattingCompletionHoverSymbolsCodeActionAndDiagnostics() throws Exception {
        KbJvmLanguageServer server = new KbJvmLanguageServer();
        CapturingClient client = new CapturingClient();
        server.connect(client);
        server.initialize(new InitializeParams()).get(TIMEOUT_SEC, TimeUnit.SECONDS);

        String untitledUri = "untitled:Untitled-1";
        String javaSrc = """
                import java.util.Map;
                import java.util.List;
                public class Scratch{
                public static void main(String[] args){
                String s="hello";
                List<String> list=List.of(s);
                s.len
                }
                }
                """;
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(untitledUri, "java", 1, javaSrc)
        ));

        // 1. Formatting works on untitled buffer (and organizes imports in IDEA style)
        List<? extends TextEdit> fmtEdits = server.getTextDocumentService().formatting(
                new DocumentFormattingParams(new TextDocumentIdentifier(untitledUri), new FormattingOptions(4, true))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(fmtEdits.isEmpty(), "Expected formatting edits for untitled Java buffer");
        String formatted = dev.kblang.semantic.JavaCodeFormatter.applyEdits(javaSrc, fmtEdits);
        assertTrue(formatted.contains("public class Scratch {"), "Expected IDEA formatted class:\n" + formatted);
        assertTrue(formatted.contains("String s = \"hello\";"), "Expected spaced assignment:\n" + formatted);

        // 2. Completion works on JDK String member `s.len`
        Either<List<CompletionItem>, CompletionList> comp = server.getTextDocumentService().completion(
                new CompletionParams(new TextDocumentIdentifier(untitledUri), new Position(6, 5))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        List<CompletionItem> items = comp.isRight() ? comp.getRight().getItems() : comp.getLeft();
        assertTrue(items.stream().anyMatch(i -> i.getLabel() != null && i.getLabel().startsWith("length(")),
                "Expected String.length() completion in untitled Java buffer, got: "
                        + items.stream().map(CompletionItem::getLabel).toList());

        // 3. Hover works on `s`
        Hover hover = server.getTextDocumentService().hover(
                new HoverParams(new TextDocumentIdentifier(untitledUri), new Position(5, 26))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(hover, "Expected hover in untitled Java buffer");

        // 4. Document symbols work
        List<Either<SymbolInformation, DocumentSymbol>> symbols = server.getTextDocumentService().documentSymbol(
                new DocumentSymbolParams(new TextDocumentIdentifier(untitledUri))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(symbols.isEmpty(), "Expected document symbols for untitled Java buffer");

        // 5. CodeAction (Organize Imports) targets the original untitled: URI
        List<Either<Command, CodeAction>> actions = server.getTextDocumentService().codeAction(new CodeActionParams(
                new TextDocumentIdentifier(untitledUri),
                new Range(new Position(0, 0), new Position(2, 0)),
                new CodeActionContext(List.of(), List.of(CodeActionKind.SourceOrganizeImports))
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        CodeAction org = actions.stream()
                .filter(Either::isRight)
                .map(Either::getRight)
                .filter(ca -> CodeActionKind.SourceOrganizeImports.equals(ca.getKind()))
                .findFirst()
                .orElse(null);
        assertNotNull(org, "Expected Organize Imports action for untitled Java buffer");
        assertTrue(org.getEdit().getChanges().containsKey(untitledUri),
                "WorkspaceEdit must target original untitled URI");

        // 6. Diagnostics published to original untitled: URI and do NOT complain about public class file name
        long deadline = System.currentTimeMillis() + 5000;
        while (!client.diagnostics.containsKey(untitledUri) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        List<Diagnostic> diags = client.diagnostics.get(untitledUri);
        assertNotNull(diags, "Expected diagnostics published for " + untitledUri);
        assertTrue(diags.stream().noneMatch(d -> d.getMessage() != null && d.getMessage().contains("Scratch.java")),
                "Should not emit public-class-filename error on untitled buffer: " + diags);

        server.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
    }

    @Test
    void untitledKotlinDocumentSupportsFormattingAndSymbols() throws Exception {
        KbJvmLanguageServer server = new KbJvmLanguageServer();
        CapturingClient client = new CapturingClient();
        server.connect(client);
        server.initialize(new InitializeParams()).get(TIMEOUT_SEC, TimeUnit.SECONDS);

        String untitledUri = "untitled:Untitled-2";
        String ktSrc = "fun greet(name: String): String {\nreturn \"hi $name\"\n}\n";
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(untitledUri, "kotlin", 1, ktSrc)
        ));

        List<? extends TextEdit> fmtEdits = server.getTextDocumentService().formatting(
                new DocumentFormattingParams(new TextDocumentIdentifier(untitledUri), new FormattingOptions(4, true))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(fmtEdits.isEmpty(), "Expected formatting edits for untitled Kotlin buffer");
        String formattedKt = dev.kblang.semantic.JavaCodeFormatter.applyEdits(ktSrc, fmtEdits);
        assertTrue(formattedKt.contains("    return \"hi $name\""));

        List<Either<SymbolInformation, DocumentSymbol>> symbols = server.getTextDocumentService().documentSymbol(
                new DocumentSymbolParams(new TextDocumentIdentifier(untitledUri))
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(symbols.isEmpty(), "Expected document symbols for untitled Kotlin buffer");

        server.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
    }
}
