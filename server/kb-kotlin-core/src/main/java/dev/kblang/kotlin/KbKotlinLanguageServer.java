package dev.kblang.kotlin;

import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.rpc.RemoveWorkspaceParams;
import dev.kblang.api.rpc.ResolveJarEntryParams;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import org.eclipse.lsp4j.CodeActionKind;
import org.eclipse.lsp4j.CodeActionOptions;
import org.eclipse.lsp4j.CodeLensOptions;
import org.eclipse.lsp4j.CompletionOptions;
import org.eclipse.lsp4j.FileOperationFilter;
import org.eclipse.lsp4j.FileOperationOptions;
import org.eclipse.lsp4j.FileOperationPattern;
import org.eclipse.lsp4j.FileOperationPatternKind;
import org.eclipse.lsp4j.FileOperationsServerCapabilities;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.RenameOptions;
import org.eclipse.lsp4j.SemanticTokensWithRegistrationOptions;
import org.eclipse.lsp4j.ServerCapabilities;
import org.eclipse.lsp4j.SignatureHelpOptions;
import org.eclipse.lsp4j.TextDocumentSyncKind;
import org.eclipse.lsp4j.WorkspaceServerCapabilities;
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification;
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageClientAware;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Standalone Kotlin &amp; Gradle KTS LSP server ({@code kb-kotlin-server}).
 */
public class KbKotlinLanguageServer implements LanguageServer, LanguageClientAware {
    private final KotlinCompilerEngine engine;
    private final KbKotlinTextDocumentService textDocumentService;
    private final KbKotlinWorkspaceService workspaceService;
    private int exitCode = 0;

    public KbKotlinLanguageServer() {
        this.engine = new KotlinCompilerEngine();
        this.textDocumentService = new KbKotlinTextDocumentService(engine);
        this.workspaceService = new KbKotlinWorkspaceService(engine, textDocumentService);
    }

    public KotlinCompilerEngine getEngine() {
        return engine;
    }

    @Override
    public CompletableFuture<InitializeResult> initialize(InitializeParams params) {
        ServerCapabilities capabilities = new ServerCapabilities();
        capabilities.setTextDocumentSync(TextDocumentSyncKind.Incremental);
        capabilities.setDefinitionProvider(true);
        capabilities.setTypeDefinitionProvider(true);
        capabilities.setReferencesProvider(true);
        capabilities.setImplementationProvider(true);
        capabilities.setWorkspaceSymbolProvider(true);
        capabilities.setDocumentHighlightProvider(true);
        capabilities.setSelectionRangeProvider(true);
        capabilities.setFoldingRangeProvider(true);
        capabilities.setCallHierarchyProvider(true);
        capabilities.setTypeHierarchyProvider(true);
        capabilities.setCodeLensProvider(new CodeLensOptions(false));
        capabilities.setRenameProvider(new RenameOptions(true));
        capabilities.setHoverProvider(true);
        capabilities.setInlayHintProvider(true);
        capabilities.setDocumentSymbolProvider(true);
        capabilities.setDocumentFormattingProvider(true);
        capabilities.setDocumentRangeFormattingProvider(true);
        capabilities.setCompletionProvider(new CompletionOptions(false, List.of(".", "@", ":", "(")));
        capabilities.setSignatureHelpProvider(new SignatureHelpOptions(List.of("(", ",")));
        capabilities.setCodeActionProvider(new CodeActionOptions(
                List.of(CodeActionKind.QuickFix, CodeActionKind.SourceOrganizeImports)));
        capabilities.setSemanticTokensProvider(
                new SemanticTokensWithRegistrationOptions(KotlinCompilerEngine.SEMANTIC_LEGEND, true));
        FileOperationPattern ktFilePattern = new FileOperationPattern("**/*.kt");
        ktFilePattern.setMatches(FileOperationPatternKind.File);
        FileOperationPattern folderPattern = new FileOperationPattern("**");
        folderPattern.setMatches(FileOperationPatternKind.Folder);
        FileOperationsServerCapabilities fileOps = new FileOperationsServerCapabilities();
        fileOps.setWillRename(new FileOperationOptions(List.of(
                new FileOperationFilter(ktFilePattern, "file"),
                new FileOperationFilter(folderPattern, "file")
        )));
        WorkspaceServerCapabilities wsCaps = new WorkspaceServerCapabilities();
        wsCaps.setFileOperations(fileOps);
        capabilities.setWorkspace(wsCaps);
        return CompletableFuture.completedFuture(new InitializeResult(capabilities));
    }

    @Override
    public CompletableFuture<Object> shutdown() {
        this.exitCode = 0;
        textDocumentService.shutdown();
        engine.shutdown();
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void exit() {
        System.exit(exitCode);
    }

    @Override
    public TextDocumentService getTextDocumentService() {
        return textDocumentService;
    }

    @Override
    public WorkspaceService getWorkspaceService() {
        return workspaceService;
    }

    @Override
    public void connect(LanguageClient client) {
        textDocumentService.setClient(client);
    }

    public static final class SyncStatusParams {
        private boolean syncing;

        public boolean isSyncing() {
            return syncing;
        }

        public void setSyncing(boolean syncing) {
            this.syncing = syncing;
        }
    }

    @JsonNotification("kb/syncStatus")
    public void syncStatus(SyncStatusParams params) {
        boolean syncing = params != null && params.isSyncing();
        System.err.println("[kb-kotlin-server] Received kb/syncStatus: syncing=" + syncing);
        engine.setSyncInProgress(syncing);
        if (syncing) {
            textDocumentService.clearOpenDiagnostics();
        } else {
            textDocumentService.recheckOpenDocuments();
        }
    }

    @JsonNotification("kb/updateWorkspace")
    public void updateWorkspace(WorkspaceContext context) {
        if (context == null || context.getWorkspaceId() == null) {
            return;
        }
        System.err.println("[kb-kotlin-server] Received kb/updateWorkspace: " + context.getWorkspaceId()
                + " (scriptClasspath=" + (context.getScriptClasspath() != null ? context.getScriptClasspath().size() : 0) + ")");
        engine.updateWorkspace(context);
        textDocumentService.recheckOpenDocuments();
    }

    @JsonNotification("kb/removeWorkspace")
    public void removeWorkspace(RemoveWorkspaceParams params) {
        if (params != null && params.getWorkspaceId() != null) {
            engine.removeWorkspace(params.getWorkspaceId());
            textDocumentService.recheckOpenDocuments();
        }
    }

    @JsonNotification("kb/recheckWorkspace")
    public void recheckWorkspace() {
        engine.trimMemory();
        textDocumentService.recheckOpenDocuments();
    }

    @JsonRequest("kb/resolveJarEntry")
    public CompletableFuture<ResolveJarEntryResult> resolveJarEntry(ResolveJarEntryParams params) {
        return CompletableFuture.supplyAsync(() -> {
            if (params == null || params.getUri() == null || params.getUri().isBlank()) {
                throw new CompletionException(new IllegalArgumentException("uri is required"));
            }
            try {
                return engine.resolveJarEntry(params.getUri());
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });
    }
}
