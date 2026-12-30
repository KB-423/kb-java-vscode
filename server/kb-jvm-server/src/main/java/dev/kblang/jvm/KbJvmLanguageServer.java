package dev.kblang.jvm;

import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.LanguagePlugin;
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

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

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
    private volatile Path configuredJavaHome;
    private final Object jrtFsLock = new Object();
    private FileSystem customJrtFs;
    private Path customJrtFsHome;
    private volatile List<String> cachedJdkModules;
    private final Map<String, List<String>> cachedJdkModuleEntries = new ConcurrentHashMap<>();
    private final Map<String, String> cachedJdkClassKinds = new ConcurrentHashMap<>();
    private volatile int exitCode = 1;

    public KbJvmLanguageServer() {
        this(true);
    }

    public KbJvmLanguageServer(boolean registerBuiltins) {
        this.documentStore = new InMemoryDocumentStore();
        this.registry = new PluginRegistry(documentStore);
        this.textDocumentService = new UnifiedTextDocumentService(documentStore, registry);
        this.workspaceService = new UnifiedWorkspaceService(registry, this::applyHostConfiguration);
        if (registerBuiltins) {
            registerBuiltinLanguageModules();
        }
    }

    private void applyHostConfiguration(Object settings) {
        String javaHome = extractJavaHomeConfig(settings);
        if (javaHome != null) {
            setConfiguredJavaHome(javaHome);
        }
    }

    public boolean setConfiguredJavaHome(String rawJavaHome) {
        Path next = null;
        if (rawJavaHome != null && !rawJavaHome.isBlank()) {
            try {
                Path candidate = Path.of(rawJavaHome.trim()).toAbsolutePath().normalize();
                if (Files.isDirectory(candidate)) {
                    next = candidate;
                }
            } catch (Exception e) {
                System.err.println("[kb-jvm-server] Invalid kb.java.javaHome '" + rawJavaHome + "': " + e.getMessage());
            }
        }
        if (java.util.Objects.equals(this.configuredJavaHome, next)) {
            return false;
        }
        this.configuredJavaHome = next;
        synchronized (jrtFsLock) {
            if (customJrtFs != null) {
                try {
                    customJrtFs.close();
                } catch (IOException ignored) {
                }
                customJrtFs = null;
                customJrtFsHome = null;
            }
            cachedJdkModules = null;
            cachedJdkModuleEntries.clear();
            cachedJdkClassKinds.clear();
        }
        return true;
    }

    private static String extractJavaHomeConfig(Object settings) {
        if (settings instanceof com.google.gson.JsonObject root) {
            com.google.gson.JsonObject cur = root;
            if (cur.has("kb") && cur.get("kb").isJsonObject()) cur = cur.getAsJsonObject("kb");
            if (cur.has("java") && cur.get("java").isJsonObject()) cur = cur.getAsJsonObject("java");
            if (cur.has("javaHome") && cur.get("javaHome").isJsonPrimitive()) {
                return cur.get("javaHome").getAsString();
            }
        } else if (settings instanceof Map<?, ?> map) {
            Object cur = map;
            if (cur instanceof Map<?, ?> m && m.get("kb") instanceof Map<?, ?> kb) cur = kb;
            if (cur instanceof Map<?, ?> m && m.get("java") instanceof Map<?, ?> java) cur = java;
            if (cur instanceof Map<?, ?> m && m.get("javaHome") instanceof String s) {
                return s;
            }
        }
        return null;
    }

    private Path resolveEffectiveJavaHome() {
        Path custom = this.configuredJavaHome;
        if (custom != null && Files.isDirectory(custom)) {
            return custom;
        }
        String sysHome = System.getProperty("java.home", "");
        return sysHome.isBlank() ? null : Path.of(sysHome).toAbsolutePath().normalize();
    }

    private FileSystem resolveJdkJrtFileSystem(Path effectiveHome) throws IOException {
        Path sysHome = Path.of(System.getProperty("java.home", "")).toAbsolutePath().normalize();
        if (effectiveHome == null || effectiveHome.equals(sysHome)) {
            return FileSystems.getFileSystem(URI.create("jrt:/"));
        }
        synchronized (jrtFsLock) {
            if (customJrtFs != null && effectiveHome.equals(customJrtFsHome) && customJrtFs.isOpen()) {
                return customJrtFs;
            }
            if (customJrtFs != null) {
                try {
                    customJrtFs.close();
                } catch (IOException ignored) {
                }
                customJrtFs = null;
                customJrtFsHome = null;
            }
            if (!Files.isRegularFile(effectiveHome.resolve("lib/modules"))) {
                return null;
            }
            customJrtFs = FileSystems.newFileSystem(
                    URI.create("jrt:/"),
                    Map.of("java.home", effectiveHome.toString())
            );
            customJrtFsHome = effectiveHome;
            return customJrtFs;
        }
    }

    private static String detectJdkVersion(Path effectiveHome) {
        if (effectiveHome != null) {
            Path releaseFile = effectiveHome.resolve("release");
            if (Files.isRegularFile(releaseFile)) {
                try {
                    for (String line : Files.readAllLines(releaseFile, java.nio.charset.StandardCharsets.UTF_8)) {
                        String trimmed = line.trim();
                        if (trimmed.startsWith("JAVA_VERSION=")) {
                            String val = trimmed.substring("JAVA_VERSION=".length()).trim();
                            if (val.startsWith("\"") && val.endsWith("\"") && val.length() >= 2) {
                                val = val.substring(1, val.length() - 1);
                            }
                            if (!val.isBlank()) {
                                return val;
                            }
                        }
                    }
                } catch (IOException e) {
                    System.err.println("[kb-jvm-server] Failed to read JDK release file " + releaseFile + ": " + e.getMessage());
                }
            }
        }
        return System.getProperty("java.specification.version", Runtime.version().toString());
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
        FileOperationPattern ktFilePattern = new FileOperationPattern("**/*.kt");
        ktFilePattern.setMatches(FileOperationPatternKind.File);
        FileOperationPattern folderPattern = new FileOperationPattern("**");
        folderPattern.setMatches(FileOperationPatternKind.Folder);
        FileOperationsServerCapabilities fileOps = new FileOperationsServerCapabilities();
        fileOps.setWillRename(new FileOperationOptions(List.of(
                new FileOperationFilter(javaFilePattern, "file"),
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

    @JsonRequest("kb/resolveTypeLocation")
    public CompletableFuture<Map<String, Object>> resolveTypeLocation(Map<String, Object> params) {
        return CompletableFuture.supplyAsync(() -> {
            String fqn = params != null && params.get("fqn") instanceof String s ? s.trim() : null;
            String fileName = params != null && params.get("fileName") instanceof String s ? s.trim() : null;
            String jarFileName = params != null && params.get("jarFileName") instanceof String s ? s.trim() : null;
            if (fqn == null || fqn.isBlank()) {
                return Map.of();
            }
            Optional<LanguagePlugin> javaPlugin = registry.resolveById("java");
            if (javaPlugin.isEmpty()) {
                return Map.of();
            }
            Optional<String> resolved = (jarFileName != null && !jarFileName.isBlank())
                    ? javaPlugin.get().resolveTypeLocation(fqn, fileName, jarFileName)
                    : javaPlugin.get().resolveTypeLocation(fqn, fileName);
            if (resolved.isEmpty() || resolved.get().isBlank()) {
                return Map.of();
            }
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("uri", resolved.get());
            if (fileName != null && !fileName.isBlank()) {
                res.put("name", fileName);
            }
            return res;
        });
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

    @JsonRequest("kb/listJdkEntries")
    public CompletableFuture<Map<String, Object>> listJdkEntries(Map<String, Object> params) {
        return CompletableFuture.supplyAsync(() -> {
            Map<String, Object> result = new LinkedHashMap<>();
            Path effectiveHome = resolveEffectiveJavaHome();
            result.put("jdkVersion", detectJdkVersion(effectiveHome));
            result.put("javaHome", effectiveHome != null ? effectiveHome.toString() : "");
            String moduleName = null;
            if (params != null && params.get("module") instanceof String s && !s.isBlank()) {
                moduleName = s.trim();
            }
            FileSystem jrtFs;
            try {
                jrtFs = resolveJdkJrtFileSystem(effectiveHome);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
            if (jrtFs == null) {
                if (moduleName == null) {
                    result.put("modules", Collections.emptyList());
                } else {
                    result.put("module", moduleName);
                    result.put("entries", Collections.emptyList());
                }
                return result;
            }
            if (moduleName == null) {
                List<String> modules = cachedJdkModules;
                if (modules == null) {
                    try (Stream<Path> stream = Files.list(jrtFs.getPath("modules"))) {
                        modules = stream
                                .filter(Files::isDirectory)
                                .map(p -> p.getFileName().toString())
                                .sorted()
                                .toList();
                    } catch (IOException e) {
                        throw new CompletionException(e);
                    }
                    cachedJdkModules = modules;
                }
                result.put("modules", modules);
            } else {
                String finalModule = moduleName;
                if (finalModule.contains("/") || finalModule.contains("\\") || finalModule.contains("..")) {
                    result.put("module", finalModule);
                    result.put("entries", Collections.emptyList());
                    return result;
                }
                Path moduleRoot = jrtFs.getPath("modules", finalModule);
                if (!Files.isDirectory(moduleRoot)) {
                    result.put("module", finalModule);
                    result.put("entries", Collections.emptyList());
                    return result;
                }
                if (params != null && params.get("classify") instanceof List<?> rawClassify) {
                    Map<String, String> kinds = new LinkedHashMap<>();
                    for (Object item : rawClassify) {
                        if (!(item instanceof String entryPath) || entryPath.isBlank()) {
                            continue;
                        }
                        String normalized = entryPath.replace('\\', '/');
                        String clean = normalized.startsWith("/") ? normalized.substring(1) : normalized;
                        if (clean.contains("..") || clean.startsWith("/")) {
                            kinds.put(clean, "unknown");
                            continue;
                        }
                        String base = clean.contains("/") ? clean.substring(clean.lastIndexOf('/') + 1) : clean;
                        if (!base.endsWith(".class") || "module-info.class".equals(base) || "package-info.class".equals(base)) {
                            kinds.put(clean, "unknown");
                            continue;
                        }
                        String cacheKey = finalModule + "/" + clean;
                        String cachedKind = cachedJdkClassKinds.get(cacheKey);
                        if (cachedKind != null) {
                            kinds.put(clean, cachedKind);
                            continue;
                        }
                        Path file = moduleRoot.resolve(clean).normalize();
                        if (!file.startsWith(moduleRoot) || !Files.isRegularFile(file)) {
                            kinds.put(clean, "unknown");
                            continue;
                        }
                        try {
                            String kind = classifyClassBytes(Files.readAllBytes(file));
                            if (!"unknown".equals(kind)) {
                                cachedJdkClassKinds.put(cacheKey, kind);
                            }
                            kinds.put(clean, kind);
                        } catch (IOException e) {
                            kinds.put(clean, "unknown");
                        }
                    }
                    result.put("module", finalModule);
                    result.put("classKinds", kinds);
                    return result;
                }
                List<String> entries = cachedJdkModuleEntries.computeIfAbsent(finalModule, mod -> {
                    List<String> list = new ArrayList<>();
                    try (Stream<Path> walk = Files.walk(moduleRoot)) {
                        walk.filter(Files::isRegularFile).forEach(file -> {
                            String rel = moduleRoot.relativize(file).toString().replace('\\', '/');
                            if (!rel.isEmpty()) {
                                list.add(rel);
                            }
                        });
                    } catch (IOException e) {
                        throw new CompletionException(e);
                    }
                    Collections.sort(list);
                    return Collections.unmodifiableList(list);
                });
                result.put("module", finalModule);
                result.put("entries", entries);
            }
            return result;
        });
    }

    static String classifyClassBytes(byte[] bytes) {
        if (bytes == null || bytes.length < 16) {
            return "unknown";
        }
        int magic = ((bytes[0] & 0xFF) << 24)
                | ((bytes[1] & 0xFF) << 16)
                | ((bytes[2] & 0xFF) << 8)
                | (bytes[3] & 0xFF);
        if (magic != 0xCAFEBABE) {
            return "unknown";
        }
        int cpCount = readU2(bytes, 8);
        int pos = 10;
        String[] utf8 = new String[cpCount];
        int[] classNameIndex = new int[cpCount];
        for (int i = 1; i < cpCount; i++) {
            if (pos >= bytes.length) {
                return "unknown";
            }
            int tag = bytes[pos++] & 0xFF;
            switch (tag) {
                case 1 -> { // CONSTANT_Utf8
                    if (pos + 2 > bytes.length) return "unknown";
                    int len = readU2(bytes, pos);
                    pos += 2;
                    if (pos + len > bytes.length) return "unknown";
                    utf8[i] = new String(bytes, pos, len, java.nio.charset.StandardCharsets.UTF_8);
                    pos += len;
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> pos += 4;
                case 5, 6 -> {
                    pos += 8;
                    i++; // Long & Double take two constant pool slots
                }
                case 7 -> { // CONSTANT_Class
                    if (pos + 2 > bytes.length) return "unknown";
                    classNameIndex[i] = readU2(bytes, pos);
                    pos += 2;
                }
                case 8, 16, 19, 20 -> pos += 2;
                case 15 -> pos += 3;
                default -> {
                    return "unknown";
                }
            }
        }
        if (pos + 6 > bytes.length) {
            return "unknown";
        }
        int accessFlags = readU2(bytes, pos);
        int superClass = readU2(bytes, pos + 4);
        if ((accessFlags & 0x2000) != 0) {
            return "annotation";
        }
        if ((accessFlags & 0x0200) != 0) {
            return "interface";
        }
        if ((accessFlags & 0x4000) != 0) {
            return "enum";
        }
        if (superClass > 0 && superClass < cpCount) {
            int nameIdx = classNameIndex[superClass];
            if (nameIdx > 0 && nameIdx < cpCount && "java/lang/Record".equals(utf8[nameIdx])) {
                return "record";
            }
        }
        if ((accessFlags & 0x0400) != 0) {
            return "abstractClass";
        }
        return "class";
    }

    private static int readU2(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
    }
}
