package dev.kblang.jvm;

import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.LanguagePlugin;
import dev.kblang.api.rpc.RegisterLanguagePluginParams;
import dev.kblang.api.rpc.RemoveWorkspaceParams;
import dev.kblang.api.rpc.ResolveJarEntryParams;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import dev.kblang.kotlin.KotlinLanguagePlugin;
import dev.kblang.semantic.JavaLanguagePlugin;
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
import org.eclipse.lsp4j.SemanticTokenModifiers;
import org.eclipse.lsp4j.SemanticTokenTypes;
import org.eclipse.lsp4j.SemanticTokensLegend;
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
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Unified single-JVM language server ({@code kb-jvm-server}) powering the full Java &amp; Kotlin
 * ecosystem via pluggable, ClassLoader-isolated {@link LanguagePlugin}s and shared memory stores.
 */
public class KbJvmLanguageServer implements LanguageServer, LanguageClientAware {

    public static final SemanticTokensLegend UNIFIED_LEGEND = new SemanticTokensLegend(
            List.of(
                    SemanticTokenTypes.Namespace,     // 0
                    SemanticTokenTypes.Class,         // 1
                    SemanticTokenTypes.Interface,     // 2
                    SemanticTokenTypes.Enum,          // 3
                    SemanticTokenTypes.TypeParameter, // 4
                    SemanticTokenTypes.Method,        // 5
                    SemanticTokenTypes.Property,      // 6
                    SemanticTokenTypes.Variable,      // 7
                    SemanticTokenTypes.Parameter,     // 8
                    SemanticTokenTypes.EnumMember,    // 9
                    "annotation"                      // 10
            ),
            List.of(
                    SemanticTokenModifiers.Declaration, // bit 0
                    SemanticTokenModifiers.Static,      // bit 1
                    SemanticTokenModifiers.Readonly,    // bit 2
                    SemanticTokenModifiers.Deprecated   // bit 3
            )
    );

    private final InMemoryDocumentStore documentStore;
    private final PluginRegistry registry;
    private final UnifiedTextDocumentService textDocumentService;
    private final UnifiedWorkspaceService workspaceService;
    private int exitCode = 0;

    public KbJvmLanguageServer() {
        this(true);
    }

    public KbJvmLanguageServer(boolean registerBuiltins) {
        this.documentStore = new InMemoryDocumentStore();
        this.registry = new PluginRegistry(documentStore);
        this.textDocumentService = new UnifiedTextDocumentService(documentStore, registry);
        this.workspaceService = new UnifiedWorkspaceService(registry);
        if (registerBuiltins) {
            registerBuiltinLanguageModules();
        }
    }

    private void registerBuiltinLanguageModules() {
        registry.registerBuiltin(
                "java",
                java.util.Set.of("java"),
                java.util.Set.of(".java"),
                java.util.Set.of("kb-jar", "kb-class"),
                JavaLanguagePlugin::new,
                true
        );
        registry.registerBuiltin(
                "kotlin",
                java.util.Set.of("kotlin"),
                java.util.Set.of(".kt", ".kts"),
                java.util.Set.of("kb-kt-jar"),
                KotlinLanguagePlugin::new,
                true
        );
    }

    public PluginRegistry getRegistry() {
        return registry;
    }

    public InMemoryDocumentStore getDocumentStore() {
        return documentStore;
    }

    @Override
    public CompletableFuture<InitializeResult> initialize(InitializeParams params) {
        registry.setInitializeParams(params);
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
                new SemanticTokensWithRegistrationOptions(UNIFIED_LEGEND, true));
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
        return CompletableFuture.completedFuture(new InitializeResult(capabilities));
    }

    @Override
    public CompletableFuture<Object> shutdown() {
        this.exitCode = 0;
        registry.shutdownAll();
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
        registry.setClient(client);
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

    @JsonRequest("kb/registerLanguagePlugin")
    public CompletableFuture<Boolean> registerLanguagePlugin(RegisterLanguagePluginParams params) {
        return CompletableFuture.supplyAsync(() -> {
            registry.register(params);
            return Boolean.TRUE;
        });
    }

    @JsonNotification("kb/updateWorkspace")
    public void updateWorkspace(WorkspaceContext context) {
        registry.updateWorkspace(context);
    }

    @JsonNotification("kb/removeWorkspace")
    public void removeWorkspace(RemoveWorkspaceParams params) {
        if (params != null && params.getWorkspaceId() != null) {
            registry.removeWorkspace(params.getWorkspaceId());
        }
    }

    @JsonNotification("kb/syncStatus")
    public void syncStatus(SyncStatusParams params) {
        registry.setSyncStatus(params != null && params.isSyncing());
    }

    @JsonNotification("kb/recheckWorkspace")
    public void recheckWorkspace() {
        registry.recheckWorkspace();
    }

    @JsonRequest("kb/compileWorkspace")
    public CompletableFuture<Object> compileWorkspace(java.util.Map<String, Object> params) {
        Optional<LanguagePlugin> javaPlugin = registry.resolveById("java");
        if (javaPlugin.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Java plugin is not registered"));
        }
        return javaPlugin.get().compileWorkspace(params);
    }

    @JsonRequest("kb/startDebugSession")
    public CompletableFuture<Integer> startDebugSession() {
        Optional<LanguagePlugin> javaPlugin = registry.resolveById("java");
        if (javaPlugin.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Java plugin is not registered"));
        }
        return javaPlugin.get().startDebugSession();
    }

    @JsonRequest("kb/resolveJarEntry")
    public CompletableFuture<ResolveJarEntryResult> resolveJarEntry(ResolveJarEntryParams params) {
        return CompletableFuture.supplyAsync(() -> {
            if (params == null || params.getUri() == null || params.getUri().isBlank()) {
                throw new CompletionException(new IllegalArgumentException("uri is required"));
            }
            Optional<LanguagePlugin> plugin = registry.resolveForUri(params.getUri());
            if (plugin.isEmpty()) {
                throw new CompletionException(new IllegalArgumentException("No plugin registered for URI: " + params.getUri()));
            }
            try {
                return plugin.get().resolveJarEntry(params.getUri());
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });
    }
}
