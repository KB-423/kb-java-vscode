package dev.kblang.semantic;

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
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Core Java LSP server ({@code kb-java-server}) exposing full IDE capabilities
 * plus custom {@code kb/*} workspace and virtual JAR entry endpoints.
 */
public class KbJavaLanguageServer implements LanguageServer, LanguageClientAware {
    private final WorkspaceIndex workspaceIndex;
    private final JarSourceResolver jarSourceResolver;
    private final GlobalClassIndex globalClassIndex;
    private final JavaCompilerEngine compilerEngine;
    private final KbJavaTextDocumentService textDocumentService;
    private final KbJavaWorkspaceService workspaceService;
    private final KbJavaDebugServer debugServer;
    private final ExecutorService jarResolverExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "kb-java-jar-resolver");
        t.setDaemon(true);
        return t;
    });
    private int exitCode = 0;

    public KbJavaLanguageServer() {
        this.workspaceIndex = new WorkspaceIndex();
        this.jarSourceResolver = new JarSourceResolver(workspaceIndex);
        this.globalClassIndex = new GlobalClassIndex();
        this.compilerEngine = new JavaCompilerEngine(workspaceIndex, jarSourceResolver, globalClassIndex);
        this.textDocumentService = new KbJavaTextDocumentService(compilerEngine);
        this.workspaceService = new KbJavaWorkspaceService(compilerEngine, textDocumentService);
        this.debugServer = new KbJavaDebugServer(workspaceIndex, globalClassIndex, jarSourceResolver, compilerEngine);
    }

    public WorkspaceIndex getWorkspaceIndex() {
        return workspaceIndex;
    }

    public JavaCompilerEngine getCompilerEngine() {
        return compilerEngine;
    }

    public JarSourceResolver getJarSourceResolver() {
        return jarSourceResolver;
    }

    public GlobalClassIndex getGlobalClassIndex() {
        return globalClassIndex;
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
        capabilities.setDocumentSymbolProvider(true);
        capabilities.setDocumentHighlightProvider(true);
        capabilities.setSelectionRangeProvider(true);
        capabilities.setFoldingRangeProvider(true);
        capabilities.setCallHierarchyProvider(true);
        capabilities.setTypeHierarchyProvider(true);
        capabilities.setCodeLensProvider(new CodeLensOptions(false));
        capabilities.setRenameProvider(new RenameOptions(true));
        capabilities.setHoverProvider(true);
        capabilities.setInlayHintProvider(true);
        capabilities.setDocumentFormattingProvider(true);
        capabilities.setDocumentRangeFormattingProvider(true);
        capabilities.setCompletionProvider(new CompletionOptions(false, List.of(".", "@", ":", "(")));
        capabilities.setSignatureHelpProvider(new SignatureHelpOptions(List.of("(", ",")));
        capabilities.setCodeActionProvider(new CodeActionOptions(
                List.of(CodeActionKind.QuickFix, CodeActionKind.SourceOrganizeImports)));
        capabilities.setSemanticTokensProvider(
                new SemanticTokensWithRegistrationOptions(SemanticTokensCollector.legend(), true));
        FileOperationPattern javaFilePattern = new FileOperationPattern("**/*.java");
        javaFilePattern.setMatches(FileOperationPatternKind.File);
        FileOperationPattern folderPattern = new FileOperationPattern("**");
        folderPattern.setMatches(FileOperationPatternKind.Folder);
        FileOperationsServerCapabilities fileOps = new FileOperationsServerCapabilities();
        fileOps.setWillRename(new FileOperationOptions(List.of(
                new FileOperationFilter(javaFilePattern, "file"),
                new FileOperationFilter(folderPattern, "file")
        )));
        WorkspaceServerCapabilities wsCaps = new WorkspaceServerCapabilities();
        wsCaps.setFileOperations(fileOps);
        capabilities.setWorkspace(wsCaps);
        globalClassIndex.reindexWorkspaceAsync(workspaceIndex);
        return CompletableFuture.completedFuture(new InitializeResult(capabilities));
    }

    @Override
    public CompletableFuture<Object> shutdown() {
        this.exitCode = 0;
        textDocumentService.shutdown();
        compilerEngine.invalidateWorkspaceCache();
        jarResolverExecutor.shutdownNow();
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
        System.err.println("[kb-java-server] Received kb/syncStatus: syncing=" + syncing);
        compilerEngine.setSyncInProgress(syncing);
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
        System.err.println("[kb-java-server] Received kb/updateWorkspace: "
                + context.getWorkspaceId() + " (" + context.getBuildTool()
                + ", modules=" + context.getModules().size() + ")");
        workspaceIndex.updateWorkspace(context);
        compilerEngine.invalidateWorkspaceCache();
        globalClassIndex.reindexWorkspaceAsync(workspaceIndex);
        compilerEngine.prewarmWorkspaceAsync(context);
        textDocumentService.recheckOpenDocuments();
    }

    @JsonNotification("kb/removeWorkspace")
    public void removeWorkspace(RemoveWorkspaceParams params) {
        if (params != null && params.getWorkspaceId() != null) {
            System.err.println("[kb-java-server] Received kb/removeWorkspace: " + params.getWorkspaceId());
            workspaceIndex.removeWorkspace(params.getWorkspaceId());
            compilerEngine.invalidateWorkspaceCache();
            globalClassIndex.reindexWorkspaceAsync(workspaceIndex);
            textDocumentService.recheckOpenDocuments();
        }
    }

    @JsonNotification("kb/recheckWorkspace")
    public void recheckWorkspace() {
        compilerEngine.invalidateSessionCache();
        globalClassIndex.reindexWorkspaceAsync(workspaceIndex);
        textDocumentService.recheckOpenDocuments();
    }

    @JsonRequest("kb/compileWorkspace")
    public CompletableFuture<JavaCompilerEngine.CompileWorkspaceResult> compileWorkspace(
            java.util.Map<String, Object> params
    ) {
        return CompletableFuture.supplyAsync(() -> {
            String wsId = params != null && params.get("workspaceId") != null
                    ? String.valueOf(params.get("workspaceId"))
                    : null;
            boolean includeTests = params != null && Boolean.TRUE.equals(params.get("includeTests"));
            return compilerEngine.compileWorkspaceIncremental(wsId, includeTests);
        }, jarResolverExecutor);
    }

    @JsonRequest("kb/startDebugSession")
    public CompletableFuture<Integer> startDebugSession() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return debugServer.startDebugSession();
            } catch (Exception e) {
                throw new CompletionException(new ResponseErrorException(new ResponseError(
                        ResponseErrorCode.InternalError,
                        "Failed to start Java debug session: " + e.getMessage(), null)));
            }
        }, jarResolverExecutor);
    }

    public String resolveTypeSourceUri(String fqn, String fileName) {
        return debugServer.resolveTypeSourceUri(fqn, fileName);
    }

    public String resolveTypeSourceUri(String fqn, String fileName, String jarFileName) {
        return debugServer.resolveTypeSourceUri(fqn, fileName, jarFileName);
    }

    @JsonRequest("kb/resolveJarEntry")
    public CompletableFuture<ResolveJarEntryResult> resolveJarEntry(ResolveJarEntryParams params) {
        return CompletableFuture.supplyAsync(() -> {
            if (params == null || params.getUri() == null || params.getUri().isBlank()) {
                throw new ResponseErrorException(new ResponseError(
                        ResponseErrorCode.InvalidParams, "uri is required", null));
            }
            try {
                return jarSourceResolver.resolve(params.getUri());
            } catch (Exception e) {
                throw new CompletionException(new ResponseErrorException(new ResponseError(
                        ResponseErrorCode.InternalError,
                        "Failed to resolve JAR entry: " + e.getMessage(), null)));
            }
        }, jarResolverExecutor);
    }
}
