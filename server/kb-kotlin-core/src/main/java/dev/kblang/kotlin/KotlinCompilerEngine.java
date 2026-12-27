package dev.kblang.kotlin;

import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiErrorElement;
import com.intellij.psi.PsiRecursiveElementWalkingVisitor;
import dev.kblang.api.KotlinDslScriptInfo;
import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.cron.CronExpressionAnalyzer;
import dev.kblang.api.plugin.CrossLanguageBridge;
import dev.kblang.api.plugin.SharedDocumentStore;
import dev.kblang.api.plugin.VirtualJavaStub;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import dev.kblang.kotlin.k2.K2AbstractMembersResult;
import dev.kblang.kotlin.k2.K2AnalysisFacade;
import dev.kblang.kotlin.k2.K2CallHierarchyEdge;
import dev.kblang.kotlin.k2.K2DefinitionResult;
import dev.kblang.kotlin.k2.K2Diagnostic;
import dev.kblang.kotlin.k2.K2HoverInfo;
import dev.kblang.kotlin.k2.K2InlayHint;
import dev.kblang.kotlin.k2.K2JavaStub;
import dev.kblang.kotlin.k2.K2ModuleSpec;
import dev.kblang.kotlin.k2.K2OrganizeImportsResult;
import dev.kblang.kotlin.k2.K2ResolvedSymbol;
import dev.kblang.kotlin.k2.K2ScopeCandidate;
import dev.kblang.kotlin.k2.K2ScriptSpec;
import dev.kblang.kotlin.k2.K2SemanticToken;
import dev.kblang.kotlin.k2.K2SignatureHelp;
import dev.kblang.kotlin.k2.K2TextSpan;
import dev.kblang.kotlin.k2.K2TypeHierarchyNode;
import dev.kblang.kotlin.k2.K2WorkspaceSpec;
import dev.kblang.kotlin.k2.K2WorkspaceSpecBuilder;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.FormattingOptions;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.MarkupContent;
import org.eclipse.lsp4j.MarkupKind;
import org.eclipse.lsp4j.ParameterInformation;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SemanticTokenModifiers;
import org.eclipse.lsp4j.SemanticTokenTypes;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensLegend;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureInformation;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.jetbrains.kotlin.psi.KtCallExpression;
import org.jetbrains.kotlin.psi.KtClass;
import org.jetbrains.kotlin.psi.KtClassOrObject;
import org.jetbrains.kotlin.psi.KtDeclaration;
import org.jetbrains.kotlin.psi.KtExpression;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtNamedDeclaration;
import org.jetbrains.kotlin.psi.KtNamedFunction;
import org.jetbrains.kotlin.psi.KtScript;
import org.jetbrains.kotlin.psi.KtScriptInitializer;
import org.jetbrains.kotlin.scripting.definitions.ScriptDefinition;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Full-featured Kotlin &amp; Gradle Kotlin DSL ({@code .kt} / {@code .gradle.kts}) semantic engine
 * powered by {@code kotlin-compiler-embeddable}.
 */
public class KotlinCompilerEngine {

    public static final SemanticTokensLegend SEMANTIC_LEGEND = new SemanticTokensLegend(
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

    private static final Map<String, String> GRADLE_DSL_OWNER_FQNS = Map.ofEntries(
            Map.entry("allprojects", "org.gradle.api.Project"),
            Map.entry("subprojects", "org.gradle.api.Project"),
            Map.entry("repositories", "org.gradle.api.Project"),
            Map.entry("dependencies", "org.gradle.api.Project"),
            Map.entry("tasks", "org.gradle.api.Project"),
            Map.entry("rootProject", "org.gradle.api.Project"),
            Map.entry("layout", "org.gradle.api.Project"),
            Map.entry("project", "org.gradle.api.Project"),
            Map.entry("evaluationDependsOn", "org.gradle.api.Project"),
            Map.entry("buildDirectory", "org.gradle.api.file.ProjectLayout"),
            Map.entry("plugins", "org.gradle.plugin.use.PluginDependenciesSpec"),
            Map.entry("mavenCentral", "org.gradle.api.artifacts.dsl.RepositoryHandler"),
            Map.entry("google", "org.gradle.api.artifacts.dsl.RepositoryHandler"),
            Map.entry("gradlePluginPortal", "org.gradle.api.artifacts.dsl.RepositoryHandler"),
            Map.entry("mavenLocal", "org.gradle.api.artifacts.dsl.RepositoryHandler"),
            Map.entry("maven", "org.gradle.api.artifacts.dsl.RepositoryHandler"),
            Map.entry("implementation", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("api", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("compileOnly", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("runtimeOnly", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("testImplementation", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("testRuntimeOnly", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("annotationProcessor", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("android", "com.android.build.api.dsl.ApplicationExtension"),
            Map.entry("namespace", "com.android.build.api.dsl.CommonExtension"),
            Map.entry("compileSdk", "com.android.build.api.dsl.CommonExtension"),
            Map.entry("ndkVersion", "com.android.build.api.dsl.CommonExtension"),
            Map.entry("defaultConfig", "com.android.build.api.dsl.ApplicationExtension"),
            Map.entry("buildTypes", "com.android.build.api.dsl.ApplicationExtension"),
            Map.entry("signingConfigs", "com.android.build.api.dsl.ApplicationExtension"),
            Map.entry("buildFeatures", "com.android.build.api.dsl.ApplicationExtension"),
            Map.entry("compileOptions", "com.android.build.api.dsl.ApplicationExtension"),
            Map.entry("sourceCompatibility", "com.android.build.api.dsl.CompileOptions"),
            Map.entry("targetCompatibility", "com.android.build.api.dsl.CompileOptions"),
            Map.entry("encoding", "com.android.build.api.dsl.CompileOptions"),
            Map.entry("coreLibraryDesugaringEnabled", "com.android.build.api.dsl.CompileOptions"),
            Map.entry("applicationId", "com.android.build.api.dsl.ApplicationDefaultConfig"),
            Map.entry("minSdk", "com.android.build.api.dsl.ApplicationDefaultConfig"),
            Map.entry("targetSdk", "com.android.build.api.dsl.ApplicationDefaultConfig"),
            Map.entry("versionCode", "com.android.build.api.dsl.ApplicationDefaultConfig"),
            Map.entry("versionName", "com.android.build.api.dsl.ApplicationDefaultConfig"),
            Map.entry("kotlin", "org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension"),
            Map.entry("compilerOptions", "org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension"),
            Map.entry("jvmTarget", "org.jetbrains.kotlin.gradle.dsl.JvmTarget"),
            Map.entry("flutter", "com.flutter.gradle.FlutterExtension"),
            Map.entry("source", "com.flutter.gradle.FlutterExtension")
    );

    private final Map<String, WorkspaceContext> workspaces = new ConcurrentHashMap<>();
    private final Map<URI, String> openDocuments = new ConcurrentHashMap<>();
    private volatile SharedDocumentStore sharedDocumentStore;
    private volatile CrossLanguageBridge crossLanguageBridge;
    private final KotlinGlobalIndex globalIndex = new KotlinGlobalIndex();
    private final KotlinJarSourceResolver jarSourceResolver = new KotlinJarSourceResolver();
    private final KotlinJavaStubGenerator javaStubGenerator = new KotlinJavaStubGenerator();
    private final GradleKtsScriptManager gradleKtsScriptManager = new GradleKtsScriptManager();
    private final Map<URI, CachedSemanticTokens> semanticTokensCache = new ConcurrentHashMap<>();
    private final Map<String, CachedInlayHints> inlayHintsCache = new ConcurrentHashMap<>();

    private record CachedSemanticTokens(long revision, SemanticTokens tokens) {
    }

    private record CachedInlayHints(long revision, List<K2InlayHint> hints) {
    }

    private final AtomicLong stateRevision = new AtomicLong(1);
    private volatile boolean syncInProgress = false;
    private final Object k2FacadeLock = new Object();
    private final Map<String, K2SessionEntry> k2Facades = new ConcurrentHashMap<>();
    private final Map<String, String> gradleDslOwnerUriCache = new ConcurrentHashMap<>();
    private final Map<List<String>, URLClassLoader> semanticClassLoaders = new ConcurrentHashMap<>();
    private final Map<String, Optional<PropertyAccessorNames>> propertyAccessorCache =
            new ConcurrentHashMap<>();

    private record K2SessionEntry(
            K2AnalysisFacade facade,
            boolean gradleTemplateBacked,
            Map<Path, String> unsavedOverrides
    ) {
    }

    private record PropertyAccessorNames(String getter, String setter) {
    }

    public KotlinGlobalIndex getGlobalIndex() {
        return globalIndex;
    }

    KotlinJarSourceResolver getJarSourceResolver() {
        return jarSourceResolver;
    }

    public void setSharedDocumentStore(SharedDocumentStore sharedDocumentStore) {
        this.sharedDocumentStore = sharedDocumentStore;
    }

    public void setCrossLanguageBridge(CrossLanguageBridge crossLanguageBridge) {
        this.crossLanguageBridge = crossLanguageBridge;
    }

    List<VirtualJavaStub> generateJavaStubsForModule(ModuleInfo module) {
        return javaStubGenerator.generateForModule(module, sharedDocumentStore, this);
    }

    List<K2JavaStub> exportK2JavaStubs(URI normalizedUri, String content) {
        if (normalizedUri == null || !normalizedUri.toString().endsWith(".kt")) {
            return List.of();
        }
        K2AnalysisFacade k2 = getOrCreateK2Facade(normalizedUri);
        if (k2 == null) {
            return List.of();
        }
        try {
            Path filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
            return k2.exportJavaStubs(filePath, content);
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] K2 exportJavaStubs failed: " + e.getMessage());
            return List.of();
        }
    }

    public void trimMemory() {
        clearK2Facades();
        javaStubGenerator.clearCache();
        clearSemanticClasspathCaches();
    }

    public void shutdown() {
        clearK2Facades();
        javaStubGenerator.clearCache();
        clearSemanticClasspathCaches();
        gradleDslOwnerUriCache.clear();
        openDocuments.clear();
    }

    public String getDocumentContent(URI normalizedUri) {
        return readCurrentContent(normalizedUri);
    }

    public void setSyncInProgress(boolean syncInProgress) {
        this.syncInProgress = syncInProgress;
    }

    public boolean isSyncInProgress() {
        return syncInProgress;
    }

    public void updateWorkspace(WorkspaceContext context) {
        if (context != null && context.getWorkspaceId() != null) {
            workspaces.put(context.getWorkspaceId(), context);
            stateRevision.incrementAndGet();
            invalidateWorkspaceK2Facades(context.getWorkspaceId(), context);
            gradleDslOwnerUriCache.clear();
            clearSemanticClasspathCaches();
            globalIndex.reindexWorkspaceSourcesSync(workspaces.values());
            globalIndex.reindexAsync(workspaces.values());
        }
    }

    public void removeWorkspace(String workspaceId) {
        if (workspaceId != null) {
            WorkspaceContext removed = workspaces.remove(workspaceId);
            stateRevision.incrementAndGet();
            invalidateWorkspaceK2Facades(workspaceId, removed);
            gradleDslOwnerUriCache.clear();
            clearSemanticClasspathCaches();
            globalIndex.reindexWorkspaceSourcesSync(workspaces.values());
            globalIndex.reindexAsync(workspaces.values());
        }
    }

    public void openDocument(URI uri, String content) {
        URI normalized = normalizeUri(uri);
        String previous = openDocuments.put(normalized, content);
        String persisted = readPersistedContent(normalized);
        if (!Objects.equals(content, persisted)
                && !Objects.equals(content, previous)) {
            stateRevision.incrementAndGet();
        }
    }

    public void applyIncrementalChanges(URI uri, List<TextDocumentContentChangeEvent> changes) {
        URI normalized = normalizeUri(uri);
        openDocuments.compute(normalized, (key, existing) -> {
            String text = existing != null ? existing : readPersistedContent(normalized);
            if (text == null) {
                text = "";
            }
            for (TextDocumentContentChangeEvent change : changes) {
                Range range = change.getRange();
                if (range == null) {
                    text = change.getText();
                } else {
                    int start = positionToOffset(text, range.getStart());
                    int end = positionToOffset(text, range.getEnd());
                    if (start >= 0 && end >= start && end <= text.length()) {
                        text = text.substring(0, start) + change.getText() + text.substring(end);
                    } else {
                        text = change.getText();
                    }
                }
            }
            return text;
        });
        stateRevision.incrementAndGet();
        notifyJavaStubsIfApiChanged(normalized, openDocuments.get(normalized));
    }

    public void closeDocument(URI uri) {
        URI normalized = normalizeUri(uri);
        String previous = openDocuments.remove(normalized);
        semanticTokensCache.remove(normalized);
        if (normalized != null && "file".equalsIgnoreCase(normalized.getScheme())) {
            try {
                Path filePath = Path.of(normalized).toAbsolutePath().normalize();
                if (normalized.toString().endsWith(".kts")) {
                    invalidateK2Key("script:" + filePath);
                } else if (normalized.toString().endsWith(".kt") && previous != null) {
                    WorkspaceContext ws = findWorkspaceForFile(filePath).orElse(null);
                    if (ws != null && ws.getWorkspaceId() != null) {
                        invalidateK2Key("ws:" + ws.getWorkspaceId());
                    }
                    invalidateK2Key("standalone:" + filePath);
                }
            } catch (Exception ignored) {
            }
        }
        String persisted = readPersistedContent(normalized);
        if (previous != null && !previous.equals(persisted)) {
            stateRevision.incrementAndGet();
            notifyJavaStubsIfApiChanged(normalized, persisted);
        }
    }

    private void invalidateK2Key(String key) {
        synchronized (k2FacadeLock) {
            K2SessionEntry removed = k2Facades.remove(key);
            if (removed != null) {
                try {
                    removed.facade().close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    public void handleWatchedFilesChanged(List<org.eclipse.lsp4j.FileEvent> changes) {
        if (changes == null || changes.isEmpty()) {
            return;
        }
        boolean anyRelevant = false;
        Set<String> keysToInvalidate = new java.util.LinkedHashSet<>();
        for (org.eclipse.lsp4j.FileEvent change : changes) {
            if (change == null || change.getUri() == null) {
                continue;
            }
            String raw = change.getUri();
            if (!raw.startsWith("file:")) {
                continue;
            }
            String lower = raw.toLowerCase(Locale.ROOT);
            if (!lower.endsWith(".kt") && !lower.endsWith(".kts") && !lower.endsWith(".java")) {
                continue;
            }
            anyRelevant = true;
            try {
                Path filePath = Path.of(URI.create(raw)).toAbsolutePath().normalize();
                if (lower.endsWith(".kts")) {
                    keysToInvalidate.add("script:" + filePath);
                } else {
                    keysToInvalidate.add("standalone:" + filePath);
                    WorkspaceContext ws = findWorkspaceForFile(filePath).orElse(null);
                    if (ws != null && ws.getWorkspaceId() != null) {
                        keysToInvalidate.add("ws:" + ws.getWorkspaceId());
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (anyRelevant) {
            for (String key : keysToInvalidate) {
                invalidateK2Key(key);
            }
            stateRevision.incrementAndGet();
            globalIndex.reindexWorkspaceSourcesSync(workspaces.values());
        }
    }

    private void notifyJavaStubsIfApiChanged(URI normalizedUri, String content) {
        CrossLanguageBridge bridge = this.crossLanguageBridge;
        if (bridge == null || normalizedUri == null || !"file".equalsIgnoreCase(normalizedUri.getScheme())) {
            return;
        }
        if (!normalizedUri.toString().endsWith(".kt")) {
            return;
        }
        Path filePath;
        try {
            filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
        } catch (Exception e) {
            return;
        }
        WorkspaceContext ws = findWorkspaceForFile(filePath).orElse(null);
        if (ws == null || ws.getWorkspaceId() == null) {
            return;
        }
        ModuleInfo mod = findModuleForFile(ws, filePath).orElse(null);
        if (mod == null || mod.getName() == null) {
            return;
        }
        KotlinJavaStubGenerator.InvalidationResult res =
                javaStubGenerator.refreshFileAndDetectApiChange(filePath, content, this);
        if (res.apiChanged() && !res.affectedFqns().isEmpty()) {
            bridge.notifyStubsInvalidated(ws.getWorkspaceId(), mod.getName(), res.affectedFqns());
        }
    }

    public List<Diagnostic> diagnoseSyntax(URI fileUri) {
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        if (text == null) {
            return List.of();
        }
        List<Diagnostic> result = new ArrayList<>();
        try {
            boolean isGradleKts = GradleKtsScriptManager.isGradleKts(normalized);
            KtFile parsed = K2AnalysisFacade.parseFile(
                    Path.of(normalized).getFileName().toString(),
                    text
            );
            parsed.accept(new PsiRecursiveElementWalkingVisitor() {
                @Override
                public void visitErrorElement(PsiErrorElement element) {
                    Range range = offsetRangeToLsp(parsed.getText(), element.getTextRange());
                    result.add(new Diagnostic(
                            range,
                            element.getErrorDescription(),
                            DiagnosticSeverity.Error,
                            isGradleKts ? "kotlin-script-syntax" : "kotlin-syntax"
                    ));
                    super.visitErrorElement(element);
                }
            });
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] syntax diagnose failed: " + e.getMessage());
        }
        return result;
    }

    public boolean hasCachedAnalysis(URI fileUri) {
        URI normalized = normalizeUri(fileUri);
        if (!"file".equalsIgnoreCase(normalized.getScheme())) {
            return false;
        }
        Path filePath;
        try {
            filePath = Path.of(normalized).toAbsolutePath().normalize();
        } catch (Exception e) {
            return false;
        }
        for (K2SessionEntry entry : k2Facades.values()) {
            if (entry.facade().getIndexedKotlinFiles().contains(filePath)) {
                return true;
            }
        }
        return false;
    }

    public void warmAnalysis(URI fileUri) {
        getOrCreateK2Session(normalizeUri(fileUri));
    }

    public List<Diagnostic> diagnose(URI fileUri) {
        if (syncInProgress) {
            return List.of();
        }
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        if (text == null) {
            return List.of();
        }
        Path filePath;
        try {
            filePath = Path.of(normalized).toAbsolutePath().normalize();
        } catch (Exception e) {
            return List.of();
        }
        boolean isKts = normalized.toString().endsWith(".kts");
        WorkspaceContext matchedWorkspace = findWorkspaceForFile(filePath).orElse(null);
        boolean awaitingOwnWorkspace = matchedWorkspace == null && isAwaitingWorkspaceImport(filePath);
        boolean workspaceReady = !syncInProgress && !awaitingOwnWorkspace;

        List<Diagnostic> result = new ArrayList<>(diagnoseSyntax(normalized));
        if (!workspaceReady) {
            return result;
        }

        K2SessionEntry entry = getOrCreateK2Session(normalized);
        if (entry == null) {
            return result;
        }
        boolean enableSemantic = !isKts
                || (GradleKtsScriptManager.isGradleKts(normalized) && entry.gradleTemplateBacked());
        if (!enableSemantic) {
            return result;
        }

        try {
            String unsaved = unsavedContentIfOpen(normalized, text);
            for (K2Diagnostic diag : entry.facade().collectDiagnostics(filePath, unsaved)) {
                DiagnosticSeverity sev = switch (diag.severity()) {
                    case "ERROR" -> DiagnosticSeverity.Error;
                    case "WARNING" -> DiagnosticSeverity.Warning;
                    default -> DiagnosticSeverity.Information;
                };
                int start = Math.max(0, Math.min(diag.startOffset(), text.length()));
                int end = Math.max(start, Math.min(diag.endOffset(), text.length()));
                Range r = offsetRangeToLsp(text, new TextRange(start, end));
                String msg = (diag.message() != null && !diag.message().isBlank())
                        ? diag.message()
                        : diag.factoryName();
                Diagnostic lspDiag = new Diagnostic(r, msg, sev, "kotlinc");
                lspDiag.setCode(diag.factoryName());
                result.add(lspDiag);
            }
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] K2 diagnose failed: " + e.getMessage());
        }
        return result;
    }

    public List<Location> goToDefinition(URI fileUri, Position position) {
        return resolveDefinition(fileUri, position)
                .map(target -> new Location(target.targetUri(), target.targetSelectionRange()))
                .map(List::of)
                .orElseGet(List::of);
    }

    /**
     * Returns definition links with an exact source token range and an exact declaration-name
     * selection range. VS Code uses {@code originSelectionRange} for Ctrl/Cmd hover underlining
     * and {@code targetSelectionRange} when revealing the declaration.
     */
    public List<LocationLink> goToDefinitionLinks(URI fileUri, Position position) {
        return resolveDefinition(fileUri, position)
                .map(target -> new LocationLink(
                        target.targetUri(),
                        target.targetRange(),
                        target.targetSelectionRange(),
                        target.originSelectionRange()
                ))
                .map(List::of)
                .orElseGet(List::of);
    }

    private Optional<DefinitionTarget> resolveDefinition(URI fileUri, Position position) {
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        if (text == null) {
            return Optional.empty();
        }
        int offset = positionToOffset(text, position);
        if (offset < 0) {
            return Optional.empty();
        }
        Optional<DefinitionTarget> k2Def = resolveDefinitionWithK2(normalized, text, position, offset);
        if (k2Def.isPresent()) {
            if (GradleKtsScriptManager.isGradleKts(normalized)
                    && k2Def.get().targetUri() != null
                    && k2Def.get().targetUri().contains("org/gradle/accessors/dm/LibrariesFor")) {
                // Let kb-gradle's version catalog provider jump directly to gradle/libs.versions.toml
                // without VS Code showing a 2-target picker against generated LibrariesForLibs.
                return Optional.empty();
            }
            return k2Def;
        }
        if (GradleKtsScriptManager.isGradleKts(normalized)) {
            return resolveGradleDslDefinitionFast(normalized, text, offset);
        }
        return Optional.empty();
    }

    private static boolean isSingleLineRange(Range r) {
        return r != null && r.getStart() != null && r.getEnd() != null
                && r.getStart().getLine() == r.getEnd().getLine()
                && r.getEnd().getCharacter() > r.getStart().getCharacter();
    }

    private static boolean containsPosition(Range r, Position p) {
        if (r == null || p == null || r.getStart() == null || r.getEnd() == null) {
            return false;
        }
        if (p.getLine() < r.getStart().getLine() || p.getLine() > r.getEnd().getLine()) {
            return false;
        }
        if (p.getLine() == r.getStart().getLine() && p.getCharacter() < r.getStart().getCharacter()) {
            return false;
        }
        if (p.getLine() == r.getEnd().getLine() && p.getCharacter() > r.getEnd().getCharacter()) {
            return false;
        }
        return true;
    }

    private static TextRange identifierRangeAt(String text, int offset) {
        int start = Math.max(0, Math.min(offset, text.length()));
        int end = start;
        while (start > 0 && Character.isJavaIdentifierPart(text.charAt(start - 1))) {
            start--;
        }
        while (end < text.length() && Character.isJavaIdentifierPart(text.charAt(end))) {
            end++;
        }
        return start < end ? new TextRange(start, end) : new TextRange(offset, offset);
    }

    private Optional<DefinitionTarget> resolveGradleDslDefinitionFast(
            URI normalized,
            String text,
            int offset
    ) {
        TextRange symbolRange = identifierRangeAt(text, offset);
        if (symbolRange.getLength() <= 0) {
            return Optional.empty();
        }
        String symbolName = text.substring(symbolRange.getStartOffset(), symbolRange.getEndOffset());
        String ownerFqn = GRADLE_DSL_OWNER_FQNS.get(symbolName);
        if (ownerFqn == null) {
            return Optional.empty();
        }
        WorkspaceContext workspace = findWorkspaceForFile(Path.of(normalized)).orElse(null);
        String ownerUri = findGradleDslOwnerUri(
                workspace, normalized, ownerFqn
        ).orElse(null);
        if (ownerUri == null) {
            return Optional.empty();
        }
        String targetUri = KotlinJarSourceResolver.toKotlinJarUri(ownerUri);
        List<File> classpath = collectClasspath(workspace, normalized);
        boolean write = isAssignmentLeft(text, symbolRange);
        Optional<PropertyAccessorNames> accessors = resolvePropertyAccessors(
                classpath, ownerFqn, symbolName
        );
        String targetSymbol = accessors
                .map(names -> write && names.setter() != null
                        ? names.setter()
                        : names.getter() != null ? names.getter() : symbolName)
                .orElse(symbolName);
        Range targetRange = jarSourceResolver.locateSymbol(targetUri, targetSymbol, false);
        if (targetRange.getStart().getLine() == 0
                && targetRange.getEnd().getCharacter() == 0) {
            String classSimpleName = ownerFqn.substring(ownerFqn.lastIndexOf('.') + 1);
            targetRange = jarSourceResolver.locateSymbol(targetUri, classSimpleName, false);
        }
        return Optional.of(new DefinitionTarget(
                targetUri,
                targetRange,
                targetRange,
                offsetRangeToLsp(text, symbolRange)
        ));
    }

    private Optional<String> findGradleDslOwnerUri(
            WorkspaceContext workspace,
            URI targetUri,
            String ownerFqn
    ) {
        String workspaceId = workspace != null ? workspace.getWorkspaceId() : "";
        String cacheKey = workspaceId + "|" + ownerFqn;
        String cached = gradleDslOwnerUriCache.get(cacheKey);
        if (cached != null) {
            return Optional.of(cached);
        }
        String internalPath = ownerFqn.replace('.', '/') + ".class";
        for (File classpathEntry : collectClasspath(workspace, targetUri)) {
            if (classpathEntry.isFile() && classpathEntry.getName().endsWith(".jar")) {
                try (java.util.jar.JarFile jar = new java.util.jar.JarFile(classpathEntry)) {
                    if (jar.getJarEntry(internalPath) != null) {
                        String uri = "kb-jar://"
                                + classpathEntry.toPath().toAbsolutePath().normalize()
                                + "!/" + internalPath;
                        gradleDslOwnerUriCache.put(cacheKey, uri);
                        return Optional.of(uri);
                    }
                } catch (IOException ignored) {
                }
            } else if (classpathEntry.isDirectory()) {
                Path classFile = classpathEntry.toPath().resolve(internalPath);
                if (Files.isRegularFile(classFile)) {
                    String uri = classFile.toUri().toString();
                    gradleDslOwnerUriCache.put(cacheKey, uri);
                    return Optional.of(uri);
                }
            }
        }
        return Optional.empty();
    }

    private Optional<PropertyAccessorNames> resolvePropertyAccessors(
            List<File> classpath,
            String ownerFqn,
            String propertyName
    ) {
        List<String> classpathKey = classpath.stream()
                .map(file -> file.toPath().toAbsolutePath().normalize().toString())
                .toList();
        String cacheKey = String.join(File.pathSeparator, classpathKey) + "|" + ownerFqn + "|" + propertyName;
        Optional<PropertyAccessorNames> cached = propertyAccessorCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        Optional<PropertyAccessorNames> resolved = Optional.empty();
        try {
            URLClassLoader loader = semanticClassLoaders.computeIfAbsent(classpathKey, key -> {
                URL[] urls = classpath.stream()
                        .map(file -> {
                            try {
                                return file.toPath().toAbsolutePath().normalize().toUri().toURL();
                            } catch (IOException e) {
                                throw new IllegalArgumentException(e);
                            }
                        })
                        .toArray(URL[]::new);
                return new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
            });
            Class<?> owner = Class.forName(ownerFqn, false, loader);
            String getter = null;
            String setter = null;
            java.util.ArrayDeque<Class<?>> hierarchy = new java.util.ArrayDeque<>();
            Set<Class<?>> visitedTypes = new java.util.LinkedHashSet<>();
            hierarchy.add(owner);
            while (!hierarchy.isEmpty()) {
                Class<?> type = hierarchy.removeFirst();
                if (!visitedTypes.add(type)) {
                    continue;
                }
                for (Method method : type.getDeclaredMethods()) {
                    if (!Modifier.isPublic(method.getModifiers())
                            || Modifier.isStatic(method.getModifiers())
                            || method.isSynthetic()
                            || method.isBridge()) {
                        continue;
                    }
                    String candidate = propertyNameForMethod(method);
                    if (!propertyName.equals(candidate)) {
                        continue;
                    }
                    if (getter == null
                            && method.getParameterCount() == 0
                            && method.getReturnType() != Void.TYPE) {
                        getter = method.getName();
                    } else if (setter == null
                            && method.getParameterCount() == 1
                            && method.getName().startsWith("set")) {
                        setter = method.getName();
                    }
                }
                if (type.getSuperclass() != null && type.getSuperclass() != Object.class) {
                    hierarchy.addLast(type.getSuperclass());
                }
                for (Class<?> iface : type.getInterfaces()) {
                    hierarchy.addLast(iface);
                }
            }
            if (getter != null || setter != null) {
                resolved = Optional.of(new PropertyAccessorNames(getter, setter));
            }
        } catch (LinkageError | ClassNotFoundException | IllegalArgumentException ignored) {
        }
        propertyAccessorCache.put(cacheKey, resolved);
        return resolved;
    }

    private static String propertyNameForMethod(Method method) {
        String name = method.getName();
        if (method.getParameterCount() == 0 && name.startsWith("get") && name.length() > 3) {
            return decapitalizeProperty(name.substring(3));
        }
        if (method.getParameterCount() == 0 && name.startsWith("is") && name.length() > 2) {
            Class<?> type = method.getReturnType();
            if (type == boolean.class || type == Boolean.class) {
                return decapitalizeProperty(name.substring(2));
            }
        }
        if (method.getParameterCount() == 1 && name.startsWith("set") && name.length() > 3) {
            return decapitalizeProperty(name.substring(3));
        }
        return null;
    }

    private static String decapitalizeProperty(String value) {
        if (value.length() > 1
                && Character.isUpperCase(value.charAt(0))
                && Character.isUpperCase(value.charAt(1))) {
            return value;
        }
        return Character.toLowerCase(value.charAt(0)) + value.substring(1);
    }

    private static boolean isAssignmentLeft(String text, TextRange symbolRange) {
        int offset = symbolRange.getEndOffset();
        while (offset < text.length() && Character.isWhitespace(text.charAt(offset))) {
            offset++;
        }
        return offset < text.length()
                && text.charAt(offset) == '='
                && (offset + 1 >= text.length() || text.charAt(offset + 1) != '=');
    }

    private void clearSemanticClasspathCaches() {
        for (URLClassLoader loader : semanticClassLoaders.values()) {
            try {
                loader.close();
            } catch (IOException ignored) {
            }
        }
        semanticClassLoaders.clear();
        propertyAccessorCache.clear();
    }

    private record DefinitionTarget(
            String targetUri,
            Range targetRange,
            Range targetSelectionRange,
            Range originSelectionRange
    ) {
    }

    public Hover hover(URI fileUri, Position position) {
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        if (text == null) {
            return null;
        }
        int offset = positionToOffset(text, position);
        if (offset < 0) {
            return null;
        }
        for (CronExpressionAnalyzer.StringLiteralSpan span : CronExpressionAnalyzer.scanStringLiterals(text)) {
            if (offset >= span.startOffset() && offset <= span.endOffset()) {
                Optional<CronExpressionAnalyzer.CronAnalysis> analysisOpt =
                        CronExpressionAnalyzer.analyzeStandalone(span.value());
                if (analysisOpt.isPresent()) {
                    Range range = new Range(
                            offsetToPositionPublic(text, span.startOffset()),
                            offsetToPositionPublic(text, span.endOffset())
                    );
                    return new Hover(new MarkupContent(MarkupKind.MARKDOWN, analysisOpt.get().toHoverMarkdown()), range);
                }
                break;
            }
        }
        return hoverWithK2(normalized, text, position, offset);
    }

    public List<CompletionItem> complete(URI fileUri, Position position) {
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        if (text == null) {
            return List.of();
        }
        String[] lines = text.split("\n", -1);
        if (position.getLine() < 0 || position.getLine() >= lines.length) {
            return List.of();
        }
        String rawLine = lines[position.getLine()];
        String line = rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
        int col = Math.min(Math.max(0, position.getCharacter()), line.length());
        String before = line.substring(0, col);
        String prefix = extractTrailingIdentifier(before);
        String lowerPrefix = prefix.toLowerCase(Locale.ROOT);
        String currentPkg = extractPackageName(text);
        Set<String> existingImports = extractExistingImports(text);
        Path currentFilePath = null;
        try {
            if ("file".equalsIgnoreCase(normalized.getScheme())) {
                currentFilePath = Path.of(normalized).toAbsolutePath().normalize();
            }
        } catch (Exception ignored) {
        }
        Set<String> effectiveImports = buildEffectiveImports(normalized, currentFilePath, existingImports);
        String afterCursor = line.substring(col).stripLeading();
        String beforePrefix = line.substring(0, Math.max(0, col - prefix.length())).stripTrailing();
        boolean allowCallParens = !afterCursor.startsWith("(")
                && !afterCursor.startsWith("{")
                && !beforePrefix.endsWith("::");

        // Context 1: `val ` or `var ` declaration name position (before `:` or `=`)
        if (isValVarNamePosition(before)) {
            return suggestKotlinVarNames(lowerPrefix);
        }

        // Context 2: `@` annotation completion
        int atIdx = findAnnotationAtIndex(before);
        if (atIdx >= 0) {
            String annoPrefix = before.substring(atIdx + 1);
            return completeAnnotations(annoPrefix, text, currentPkg, effectiveImports);
        }

        // Context 3: `import ` line (qualified package / class / top-level function / static member completion)
        if (before.stripLeading().startsWith("import ")) {
            return completeImportLine(normalized, before, prefix, lowerPrefix, text, currentPkg, existingImports);
        }

        // Context 4: Type position after `:` (e.g. `val x: `, `fun f(a: `, `class Foo : `)
        if (isTypeAnnotationPosition(before)) {
            return completeTypes(prefix, lowerPrefix, text, currentPkg, effectiveImports);
        }

        List<CompletionItem> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Set<String> inScopeNames = new LinkedHashSet<>();

        // K2 Analysis API dot-member and lexical scope completion
        K2AnalysisFacade k2 = getOrCreateK2Facade(normalized);
        int rawOffset = positionToOffset(text, position);
        int dotIdx = before.lastIndexOf('.');
        if (k2 != null && rawOffset >= 0) {
            try {
                Path filePath = currentFilePath != null ? currentFilePath : Path.of(normalized).toAbsolutePath().normalize();
                if (dotIdx > 0) {
                    for (K2ScopeCandidate c : k2.collectMemberCandidates(filePath, text, rawOffset, prefix)) {
                        if (seen.add("K2M:" + c.name())) {
                            items.add(toCompletionItem(c, allowCallParens));
                        }
                    }
                    // Auto-import extension functions/properties matching receiver type + supertypes
                    Set<String> receiverTypes = k2.resolveDotReceiverTypes(filePath, text, rawOffset);
                    if (!receiverTypes.isEmpty()) {
                        for (KotlinGlobalIndex.ExtensionEntry ext : globalIndex.searchExtensionsForReceivers(receiverTypes, prefix, 25)) {
                            if (seen.add("K2M:" + ext.name())) {
                                CompletionItem ci = new CompletionItem(ext.name());
                                ci.setKind(ext.isProperty() ? CompletionItemKind.Property : CompletionItemKind.Function);
                                ci.setDetail("extension " + ext.fqn());
                                ci.setFilterText(ext.name());
                                if (!ext.isProperty()) {
                                    applyFunctionCallInsertText(ci, ext.name(), ext.fqn() + "(arg)", allowCallParens);
                                }
                                if (needsImport(ext.packageName(), ext.fqn(), currentPkg, effectiveImports)) {
                                    TextEdit edit = createImportEdit(text, ext.fqn());
                                    if (edit != null) {
                                        ci.setAdditionalTextEdits(List.of(edit));
                                    }
                                }
                                items.add(ci);
                            }
                        }
                    }
                    items.addAll(KotlinPostfixProvider.provide(line, position.getLine(), dotIdx, prefix));
                    if (!items.isEmpty()) {
                        return items;
                    }
                } else {
                    for (K2ScopeCandidate c : k2.collectScopeCandidates(filePath, text, rawOffset, prefix)) {
                        inScopeNames.add(c.name());
                        if (seen.add("L:" + c.name())) {
                            items.add(toCompletionItem(c, allowCallParens));
                        }
                    }
                }
            } catch (Exception e) {
                System.err.println("[kb-kotlin-server] K2 complete failed: " + e.getMessage());
            }
        } else if (dotIdx > 0) {
            items.addAll(KotlinPostfixProvider.provide(line, position.getLine(), dotIdx, prefix));
            if (!items.isEmpty()) {
                return items;
            }
        }

        // Lightweight PSI local declarations supplement
        try {
            KtFile parsed = K2AnalysisFacade.parseFile(Path.of(normalized).getFileName().toString(), text);
            parsed.accept(new PsiRecursiveElementWalkingVisitor() {
                @Override
                public void visitElement(PsiElement element) {
                    if (element instanceof KtNamedDeclaration nd && nd.getName() != null) {
                        String n = nd.getName();
                        if (!n.startsWith("__kb") && !n.startsWith("<") && matches(n, lowerPrefix)) {
                            inScopeNames.add(n);
                            if (seen.add("L:" + n)) {
                                CompletionItem item = new CompletionItem(n);
                                item.setKind(nd instanceof KtClassOrObject
                                        ? CompletionItemKind.Class
                                        : (nd instanceof KtNamedFunction ? CompletionItemKind.Function : CompletionItemKind.Variable));
                                if (nd instanceof KtNamedFunction nf) {
                                    String sigHint = nf.getValueParameters().isEmpty() ? "()" : "(arg)";
                                    applyFunctionCallInsertText(item, n, sigHint, allowCallParens);
                                }
                                items.add(item);
                            }
                        }
                    }
                    super.visitElement(element);
                }
            });
        } catch (Exception ignored) {
        }

        // Global classes & top-level functions with auto-import when typing an identifier prefix
        if (!prefix.isEmpty()) {
            for (CompletionItem ci : completeGlobalTypes(prefix, text, currentPkg, effectiveImports, true)) {
                if (seen.add("G:" + ci.getDetail())) {
                    items.add(ci);
                }
            }
            for (KotlinGlobalIndex.ClassEntry e : globalIndex.searchTopLevelByPrefix(prefix, currentPkg, 20)) {
                if (inScopeNames.contains(e.simpleName())) {
                    continue;
                }
                if (seen.add("TF:" + e.fqn())) {
                    CompletionItem ci = new CompletionItem(e.simpleName());
                    ci.setKind(CompletionItemKind.Function);
                    ci.setDetail(e.fqn());
                    ci.setFilterText(e.simpleName());
                    applyFunctionCallInsertText(ci, e.simpleName(), e.fqn() + "(arg)", allowCallParens);
                    if (needsImport(e.packageName(), e.fqn(), currentPkg, effectiveImports)) {
                        TextEdit edit = createImportEdit(text, e.fqn());
                        if (edit != null) ci.setAdditionalTextEdits(List.of(edit));
                    }
                    items.add(ci);
                }
            }
        }

        for (String kw : KOTLIN_KEYWORDS) {
            if (matches(kw, lowerPrefix) && seen.add("K:" + kw)) {
                CompletionItem item = new CompletionItem(kw);
                item.setKind(CompletionItemKind.Keyword);
                items.add(item);
            }
        }
        return items;
    }

    public SignatureHelp signatureHelp(URI fileUri, Position position) {
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        if (text == null) {
            return new SignatureHelp(List.of(), 0, 0);
        }
        int offset = positionToOffset(text, position);
        if (offset < 0) {
            return new SignatureHelp(List.of(), 0, 0);
        }

        K2AnalysisFacade k2 = getOrCreateK2Facade(normalized);
        if (k2 != null) {
            try {
                Path filePath = Path.of(normalized).toAbsolutePath().normalize();
                Optional<K2SignatureHelp> k2Sig = k2.signatureHelpAt(
                        filePath, unsavedContentIfOpen(normalized, text), offset
                );
                if (k2Sig.isPresent() && !k2Sig.get().signatures().isEmpty()) {
                    List<SignatureInformation> sigs = new ArrayList<>();
                    for (K2SignatureHelp.Signature s : k2Sig.get().signatures()) {
                        SignatureInformation info = new SignatureInformation(s.label());
                        List<ParameterInformation> pInfos = new ArrayList<>();
                        for (String p : s.parameters()) {
                            pInfos.add(new ParameterInformation(p));
                        }
                        info.setParameters(pInfos);
                        sigs.add(info);
                    }
                    return new SignatureHelp(sigs, 0, k2Sig.get().activeParameter());
                }
            } catch (Exception e) {
                System.err.println("[kb-kotlin-server] K2 signatureHelp failed: " + e.getMessage());
            }
        }
        return new SignatureHelp(List.of(), 0, 0);
    }

    public List<Either<SymbolInformation, DocumentSymbol>> documentSymbols(URI fileUri) {
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        if (text == null) {
            return List.of();
        }
        try {
            KtFile ktFile = K2AnalysisFacade.parseFile(Path.of(normalized).getFileName().toString(), text);
            List<Either<SymbolInformation, DocumentSymbol>> result = new ArrayList<>();
            for (KtDeclaration decl : ktFile.getDeclarations()) {
                if (decl instanceof KtScript script) {
                    for (KtDeclaration scriptDecl : script.getDeclarations()) {
                        DocumentSymbol ds = toDocumentSymbol(text, scriptDecl);
                        if (ds != null) {
                            result.add(Either.forRight(ds));
                        }
                    }
                } else {
                    DocumentSymbol ds = toDocumentSymbol(text, decl);
                    if (ds != null) {
                        result.add(Either.forRight(ds));
                    }
                }
            }
            return result;
        } catch (Exception e) {
            return List.of();
        }
    }

    private record Tok(int line, int col, int len, int type, int mods) {
    }

    public SemanticTokens semanticTokensFull(URI fileUri) {
        URI normalized = normalizeUri(fileUri);
        long rev = stateRevision.get();
        CachedSemanticTokens cached = semanticTokensCache.get(normalized);
        if (cached != null && cached.revision() == rev) {
            return cached.tokens();
        }
        String text = readCurrentContent(normalized);
        if (text == null) {
            return new SemanticTokens(List.of());
        }

        List<Tok> tokens = new ArrayList<>();
        K2AnalysisFacade k2 = getOrCreateK2Facade(normalized);
        if (k2 != null) {
            try {
                Path filePath = Path.of(normalized).toAbsolutePath().normalize();
                List<K2SemanticToken> k2Tokens = k2.collectSemanticTokens(
                        filePath, unsavedContentIfOpen(normalized, text)
                );
                for (K2SemanticToken t : k2Tokens) {
                    int s = Math.max(0, Math.min(t.startOffset(), text.length()));
                    int e = Math.max(s, Math.min(t.endOffset(), text.length()));
                    if (e > s) {
                        addTokShifted(tokens, text, 0, new TextRange(s, e), t.tokenType(), t.tokenModifiers());
                    }
                }
            } catch (Exception e) {
                System.err.println("[kb-kotlin-server] K2 semanticTokens failed: " + e.getMessage());
            }
        }

        tokens.sort(Comparator.comparingInt(Tok::line).thenComparingInt(Tok::col));
        List<Integer> data = new ArrayList<>(tokens.size() * 5);
        int prevLine = 0;
        int prevCol = 0;
        for (Tok t : tokens) {
            if (t.line == prevLine && t.col < prevCol) {
                continue;
            }
            int dLine = t.line - prevLine;
            int dCol = dLine == 0 ? (t.col - prevCol) : t.col;
            data.add(dLine);
            data.add(dCol);
            data.add(t.len);
            data.add(t.type);
            data.add(t.mods);
            prevLine = t.line;
            prevCol = t.col;
        }
        SemanticTokens result = new SemanticTokens(data);
        if (stateRevision.get() == rev && !data.isEmpty()) {
            semanticTokensCache.put(normalized, new CachedSemanticTokens(rev, result));
        }
        return result;
    }

    public List<TextEdit> format(URI fileUri, FormattingOptions options) {
        String text = readCurrentContent(normalizeUri(fileUri));
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        int tabSize = options != null && options.getTabSize() > 0 ? options.getTabSize() : 4;
        boolean insertSpaces = options == null || options.isInsertSpaces();
        String indentUnit = insertSpaces ? " ".repeat(tabSize) : "\t";
        String formatted = formatKotlinText(text, indentUnit);
        if (formatted.equals(text)) {
            return List.of();
        }
        return computeMinimalLineEdits(text, formatted);
    }

    public List<Location> references(URI fileUri, Position position, boolean includeDeclaration) {
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        if (text == null) {
            return List.of();
        }
        int offset = positionToOffset(text, position);
        if (offset < 0) {
            return List.of();
        }
        K2AnalysisFacade k2 = getOrCreateK2Facade(normalized);
        if (k2 == null) {
            return List.of();
        }
        try {
            Path filePath = Path.of(normalized).toAbsolutePath().normalize();
            List<K2TextSpan> spans = k2.findReferencesAt(
                    filePath, unsavedContentIfOpen(normalized, text), offset, includeDeclaration
            );
            return toLocations(spans);
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] K2 references failed: " + e.getMessage());
            return List.of();
        }
    }

    public List<Location> implementation(URI fileUri, Position position) {
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        int offset = text != null ? positionToOffset(text, position) : -1;
        K2AnalysisFacade k2 = offset >= 0 ? getOrCreateK2Facade(normalized) : null;
        if (k2 == null) {
            return List.of();
        }
        try {
            Path filePath = Path.of(normalized).toAbsolutePath().normalize();
            List<K2TextSpan> spans = k2.findImplementationsAt(
                    filePath, unsavedContentIfOpen(normalized, text), offset
            );
            return toLocations(spans);
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] K2 implementation failed: " + e.getMessage());
            return List.of();
        }
    }

    public Range prepareRename(URI fileUri, Position position) {
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        if (text == null) return null;
        int offset = positionToOffset(text, position);
        if (offset < 0) return null;
        K2AnalysisFacade k2 = getOrCreateK2Facade(normalized);
        if (k2 == null) return null;
        try {
            Path filePath = Path.of(normalized).toAbsolutePath().normalize();
            Optional<K2TextSpan> spanOpt = k2.prepareRenameAt(
                    filePath, unsavedContentIfOpen(normalized, text), offset
            );
            if (spanOpt.isPresent()) {
                K2TextSpan s = spanOpt.get();
                int start = Math.max(0, Math.min(s.startOffset(), text.length()));
                int end = Math.max(start, Math.min(s.endOffset(), text.length()));
                return offsetRangeToLsp(text, new TextRange(start, end));
            }
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] K2 prepareRename failed: " + e.getMessage());
        }
        return null;
    }

    public List<SymbolInformation> workspaceSymbols(String query) {
        List<KotlinGlobalIndex.ClassEntry> entries = globalIndex.searchWorkspaceSymbols(query, 50);
        List<SymbolInformation> result = new ArrayList<>(entries.size());
        for (KotlinGlobalIndex.ClassEntry e : entries) {
            Location loc = new Location(e.locationUri(), new Range(new Position(0, 0), new Position(0, 0)));
            result.add(new SymbolInformation(e.simpleName(), SymbolKind.Class, loc, e.packageName()));
        }
        return result;
    }

    public List<TextEdit> rangeFormat(URI fileUri, Range range, FormattingOptions options) {
        String text = readCurrentContent(normalizeUri(fileUri));
        if (text == null || range == null) return List.of();
        int tabSize = options != null && options.getTabSize() > 0 ? options.getTabSize() : 4;
        boolean insertSpaces = options == null || options.isInsertSpaces();
        String indentUnit = insertSpaces ? " ".repeat(tabSize) : "\t";
        String normalized = text.replace("\r\n", "\n").replace("\r", "\n");
        String[] origLines = normalized.split("\n", -1);
        int s = Math.max(0, range.getStart().getLine());
        int e = Math.min(origLines.length - 1, range.getEnd().getLine());
        if (s > e) return List.of();
        List<String> formattedLines = formatKotlinLinesPreservingCount(origLines, indentUnit);
        List<TextEdit> edits = new ArrayList<>();
        for (int i = s; i <= e && i < formattedLines.size(); i++) {
            String fmtLine = formattedLines.get(i);
            if (!origLines[i].equals(fmtLine)) {
                edits.add(new TextEdit(
                        new Range(new Position(i, 0), new Position(i, origLines[i].length())),
                        fmtLine
                ));
            }
        }
        return edits;
    }

    private static List<TextEdit> computeMinimalLineEdits(String original, String formatted) {
        List<String> oldLines = new ArrayList<>();
        List<String> newLines = new ArrayList<>();
        splitLinesWithNewlines(original, oldLines);
        splitLinesWithNewlines(formatted, newLines);

        if (oldLines.size() == newLines.size()) {
            List<TextEdit> edits = new ArrayList<>();
            for (int i = 0; i < oldLines.size(); i++) {
                String o = oldLines.get(i);
                String n = newLines.get(i);
                if (!o.equals(n)) {
                    String oBody = stripLineEnd(o);
                    String nBody = stripLineEnd(n);
                    if (o.substring(oBody.length()).equals(n.substring(nBody.length()))) {
                        int minLen = Math.min(oBody.length(), nBody.length());
                        int p = 0;
                        while (p < minLen && oBody.charAt(p) == nBody.charAt(p)) p++;
                        int s = 0;
                        while (s < (minLen - p)
                                && oBody.charAt(oBody.length() - 1 - s) == nBody.charAt(nBody.length() - 1 - s)) s++;
                        edits.add(new TextEdit(
                                new Range(new Position(i, p), new Position(i, oBody.length() - s)),
                                nBody.substring(p, nBody.length() - s)
                        ));
                    } else {
                        Position endPos = o.endsWith("\n")
                                ? new Position(i + 1, 0)
                                : new Position(i, oBody.length());
                        edits.add(new TextEdit(new Range(new Position(i, 0), endPos), n));
                    }
                }
            }
            return edits;
        }

        int prefix = 0;
        int minSize = Math.min(oldLines.size(), newLines.size());
        while (prefix < minSize && oldLines.get(prefix).equals(newLines.get(prefix))) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < (minSize - prefix)
                && oldLines.get(oldLines.size() - 1 - suffix).equals(newLines.get(newLines.size() - 1 - suffix))) {
            suffix++;
        }
        int oldEnd = oldLines.size() - suffix;
        int newEnd = newLines.size() - suffix;
        Position startPos = prefix < oldLines.size()
                ? new Position(prefix, 0)
                : endOfLinesPos(oldLines);
        Position endPos = oldEnd < oldLines.size()
                ? new Position(oldEnd, 0)
                : endOfLinesPos(oldLines);
        StringBuilder sb = new StringBuilder();
        for (int i = prefix; i < newEnd; i++) {
            sb.append(newLines.get(i));
        }
        return List.of(new TextEdit(new Range(startPos, endPos), sb.toString()));
    }

    private static void splitLinesWithNewlines(String text, List<String> out) {
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                out.add(text.substring(start, i + 1));
                start = i + 1;
            }
        }
        if (start < text.length()) {
            out.add(text.substring(start));
        }
    }

    private static String stripLineEnd(String line) {
        if (line.endsWith("\r\n")) return line.substring(0, line.length() - 2);
        if (line.endsWith("\n")) return line.substring(0, line.length() - 1);
        return line;
    }

    private static Position endOfLinesPos(List<String> lines) {
        if (lines.isEmpty()) return new Position(0, 0);
        String last = lines.get(lines.size() - 1);
        return last.endsWith("\n")
                ? new Position(lines.size(), 0)
                : new Position(lines.size() - 1, last.length());
    }

    public WorkspaceEdit rename(URI fileUri, Position position, String newName) {
        if (newName == null || newName.isBlank()) {
            return new WorkspaceEdit();
        }
        Map<String, List<TextEdit>> changes = new LinkedHashMap<>();
        for (Location loc : references(fileUri, position, true)) {
            changes.computeIfAbsent(loc.getUri(), k -> new ArrayList<>())
                    .add(new TextEdit(loc.getRange(), newName));
        }
        return new WorkspaceEdit(changes);
    }

    // --- Internals (K2 Analysis API) ---

    private void invalidateWorkspaceK2Facades(String workspaceId, WorkspaceContext context) {
        Set<Path> rootPaths = new LinkedHashSet<>();
        if (context != null) {
            if (context.getProjectRoot() != null && !context.getProjectRoot().isBlank()) {
                try {
                    rootPaths.add(Path.of(context.getProjectRoot()).toAbsolutePath().normalize());
                } catch (Exception ignored) {
                }
            }
            for (ModuleInfo module : context.getModules()) {
                if (module != null && module.getRootDir() != null && !module.getRootDir().isBlank()) {
                    try {
                        rootPaths.add(Path.of(module.getRootDir()).toAbsolutePath().normalize());
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        synchronized (k2FacadeLock) {
            K2SessionEntry wsRemoved = k2Facades.remove("ws:" + workspaceId);
            if (wsRemoved != null) {
                try {
                    wsRemoved.facade().close();
                } catch (Exception ignored) {
                }
            }
            var it = k2Facades.entrySet().iterator();
            while (it.hasNext()) {
                var entry = it.next();
                String key = entry.getKey();
                String pathStr = null;
                if (key.startsWith("script:")) {
                    pathStr = key.substring("script:".length());
                } else if (key.startsWith("standalone:")) {
                    pathStr = key.substring("standalone:".length());
                }
                if (pathStr == null) {
                    continue;
                }
                boolean matches = rootPaths.isEmpty();
                if (!matches) {
                    try {
                        Path candidate = Path.of(pathStr).toAbsolutePath().normalize();
                        for (Path root : rootPaths) {
                            if (candidate.startsWith(root)) {
                                matches = true;
                                break;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
                if (matches) {
                    try {
                        entry.getValue().facade().close();
                    } catch (Exception ignored) {
                    }
                    it.remove();
                }
            }
        }
        semanticTokensCache.entrySet().removeIf(entry -> isUriInRoots(entry.getKey(), rootPaths));
        inlayHintsCache.entrySet().removeIf(entry -> {
            if (rootPaths.isEmpty()) {
                return true;
            }
            String key = entry.getKey();
            int sep = key.indexOf('|');
            String uriStr = sep >= 0 ? key.substring(0, sep) : key;
            try {
                return isUriInRoots(URI.create(uriStr), rootPaths);
            } catch (Exception ignored) {
                return false;
            }
        });
    }

    private static boolean isUriInRoots(URI uri, Set<Path> rootPaths) {
        if (rootPaths.isEmpty()) {
            return true;
        }
        if (uri == null || !"file".equalsIgnoreCase(uri.getScheme())) {
            return false;
        }
        try {
            Path p = Path.of(uri).toAbsolutePath().normalize();
            for (Path root : rootPaths) {
                if (p.startsWith(root)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private void clearK2Facades() {
        synchronized (k2FacadeLock) {
            for (K2SessionEntry entry : k2Facades.values()) {
                try {
                    entry.facade().close();
                } catch (Exception ignored) {
                }
            }
            k2Facades.clear();
            gradleKtsScriptManager.clear();
        }
        semanticTokensCache.clear();
        inlayHintsCache.clear();
        jarSourceResolver.clearCache();
    }

    Optional<List<K2TextSpan>> collectK2DocumentHighlights(URI normalizedUri, Position pos) {
        if (normalizedUri == null) {
            return Optional.empty();
        }
        String text = readCurrentContent(normalizedUri);
        int offset = text != null ? positionToOffset(text, pos) : -1;
        K2AnalysisFacade k2 = offset >= 0 ? getOrCreateK2Facade(normalizedUri) : null;
        if (k2 == null) {
            return Optional.empty();
        }
        try {
            Path filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
            return Optional.of(k2.documentHighlightsAt(filePath, unsavedContentIfOpen(normalizedUri, text), offset));
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] K2 documentHighlight failed: " + e.getMessage());
            return Optional.empty();
        }
    }

    Optional<List<Location>> resolveK2TypeDefinition(URI normalizedUri, Position pos) {
        if (normalizedUri == null) {
            return Optional.empty();
        }
        String text = readCurrentContent(normalizedUri);
        int offset = text != null ? positionToOffset(text, pos) : -1;
        K2AnalysisFacade k2 = offset >= 0 ? getOrCreateK2Facade(normalizedUri) : null;
        if (k2 == null) {
            return Optional.empty();
        }
        try {
            Path filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
            Optional<K2ResolvedSymbol> symOpt = k2.typeDefinitionAt(
                    filePath, unsavedContentIfOpen(normalizedUri, text), offset
            );
            if (symOpt.isEmpty()) {
                return Optional.empty();
            }
            K2ResolvedSymbol sym = symOpt.get();
            if (sym.targetFile() != null) {
                URI targetUri = normalizeUri(sym.targetFile().toUri());
                String targetText = readCurrentContent(targetUri);
                if (targetText != null) {
                    int s = Math.max(0, Math.min(sym.targetOffset(), targetText.length()));
                    int e = Math.max(s, Math.min(sym.targetEndOffset(), targetText.length()));
                    return Optional.of(List.of(new Location(
                            sym.targetFile().toUri().toString(),
                            offsetRangeToLsp(targetText, new TextRange(s, e))
                    )));
                }
            }
            if (sym.jarEntryUri() != null && !sym.jarEntryUri().isBlank()) {
                String jarUri = KotlinJarSourceResolver.toKotlinJarUri(sym.jarEntryUri());
                Range locRange = jarSourceResolver.locateSymbol(jarUri, sym.name(), false);
                return Optional.of(List.of(new Location(jarUri, locRange)));
            }
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] K2 typeDefinition failed: " + e.getMessage());
        }
        return Optional.empty();
    }

    Optional<K2OrganizeImportsResult> organizeK2Imports(URI normalizedUri) {
        if (normalizedUri == null) return Optional.empty();
        String text = readCurrentContent(normalizedUri);
        if (text == null) return Optional.empty();
        K2AnalysisFacade k2 = getOrCreateK2Facade(normalizedUri);
        if (k2 == null) return Optional.empty();
        try {
            Path filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
            return k2.organizeImports(filePath, unsavedContentIfOpen(normalizedUri, text));
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] K2 organizeImports failed: " + e.getMessage());
            return Optional.empty();
        }
    }

    Optional<K2AbstractMembersResult> findK2MissingAbstractMembers(URI normalizedUri, Position pos) {
        if (normalizedUri == null) return Optional.empty();
        String text = readCurrentContent(normalizedUri);
        int offset = text != null ? positionToOffset(text, pos) : -1;
        K2AnalysisFacade k2 = offset >= 0 ? getOrCreateK2Facade(normalizedUri) : null;
        if (k2 == null) return Optional.empty();
        try {
            Path filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
            return k2.findMissingAbstractMembers(filePath, unsavedContentIfOpen(normalizedUri, text), offset);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    List<K2CallHierarchyEdge> findK2IncomingCalls(URI normalizedUri, Position pos) {
        if (normalizedUri == null) return List.of();
        String text = readCurrentContent(normalizedUri);
        int offset = text != null ? positionToOffset(text, pos) : -1;
        K2AnalysisFacade k2 = offset >= 0 ? getOrCreateK2Facade(normalizedUri) : null;
        if (k2 == null) return List.of();
        try {
            Path filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
            return k2.findIncomingCallsAt(filePath, unsavedContentIfOpen(normalizedUri, text), offset);
        } catch (Exception e) {
            return List.of();
        }
    }

    List<K2CallHierarchyEdge> findK2OutgoingCalls(URI normalizedUri, Position pos) {
        if (normalizedUri == null) return List.of();
        String text = readCurrentContent(normalizedUri);
        int offset = text != null ? positionToOffset(text, pos) : -1;
        K2AnalysisFacade k2 = offset >= 0 ? getOrCreateK2Facade(normalizedUri) : null;
        if (k2 == null) return List.of();
        try {
            Path filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
            return k2.findOutgoingCallsAt(filePath, unsavedContentIfOpen(normalizedUri, text), offset);
        } catch (Exception e) {
            return List.of();
        }
    }

    List<K2TypeHierarchyNode> findK2Supertypes(URI normalizedUri, Position pos) {
        if (normalizedUri == null) return List.of();
        String text = readCurrentContent(normalizedUri);
        int offset = text != null ? positionToOffset(text, pos) : -1;
        K2AnalysisFacade k2 = offset >= 0 ? getOrCreateK2Facade(normalizedUri) : null;
        if (k2 == null) return List.of();
        try {
            Path filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
            return k2.findSupertypesAt(filePath, unsavedContentIfOpen(normalizedUri, text), offset);
        } catch (Exception e) {
            return List.of();
        }
    }

    List<K2TypeHierarchyNode> findK2Subtypes(URI normalizedUri, Position pos) {
        if (normalizedUri == null) return List.of();
        String text = readCurrentContent(normalizedUri);
        int offset = text != null ? positionToOffset(text, pos) : -1;
        K2AnalysisFacade k2 = offset >= 0 ? getOrCreateK2Facade(normalizedUri) : null;
        if (k2 == null) return List.of();
        try {
            Path filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
            return k2.findSubtypesAt(filePath, unsavedContentIfOpen(normalizedUri, text), offset);
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<Location> toLocations(List<K2TextSpan> spans) {
        List<Location> locs = new ArrayList<>(spans.size());
        for (K2TextSpan span : spans) {
            if (span.file() == null) continue;
            URI uri = normalizeUri(span.file().toUri());
            String content = readCurrentContent(uri);
            if (content == null) continue;
            int s = Math.max(0, Math.min(span.startOffset(), content.length()));
            int e = Math.max(s, Math.min(span.endOffset(), content.length()));
            locs.add(new Location(span.file().toUri().toString(), offsetRangeToLsp(content, new TextRange(s, e))));
        }
        return locs;
    }

    Optional<List<K2InlayHint>> collectK2InlayHints(URI normalizedUri) {
        return collectK2InlayHints(normalizedUri, null);
    }

    Optional<List<K2InlayHint>> collectK2InlayHints(URI normalizedUri, Range requestedRange) {
        if (normalizedUri == null) {
            return Optional.empty();
        }
        long rev = stateRevision.get();
        int startLine = requestedRange != null ? Math.max(0, requestedRange.getStart().getLine()) : 0;
        int endLine = requestedRange != null ? Math.max(startLine, requestedRange.getEnd().getLine()) : Integer.MAX_VALUE;
        String cacheKey = normalizedUri + "|" + startLine + ":" + endLine;
        CachedInlayHints cached = inlayHintsCache.get(cacheKey);
        if (cached != null && cached.revision() == rev) {
            return Optional.of(cached.hints());
        }

        K2AnalysisFacade k2 = getOrCreateK2Facade(normalizedUri);
        if (k2 == null) {
            return Optional.empty();
        }
        String text = readCurrentContent(normalizedUri);
        if (text == null) {
            return Optional.empty();
        }
        int startOffset = requestedRange != null ? positionToOffset(text, new Position(startLine, 0)) : 0;
        int endOffset = requestedRange != null
                ? positionToOffset(text, new Position(endLine + 1, 0))
                : text.length();
        try {
            Path filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
            List<K2InlayHint> hints = k2.collectInlayHints(
                    filePath,
                    unsavedContentIfOpen(normalizedUri, text),
                    startOffset,
                    Math.max(startOffset, endOffset)
            );
            if (stateRevision.get() == rev) {
                if (inlayHintsCache.size() > 128) {
                    inlayHintsCache.clear();
                }
                inlayHintsCache.put(cacheKey, new CachedInlayHints(rev, hints));
            }
            return Optional.of(hints);
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] K2 inlayHints failed: " + e.getMessage());
            return Optional.empty();
        }
    }

    private K2AnalysisFacade getOrCreateK2Facade(URI normalizedUri) {
        K2SessionEntry entry = getOrCreateK2Session(normalizedUri);
        return entry != null ? entry.facade() : null;
    }

    private K2SessionEntry getOrCreateK2Session(URI normalizedUri) {
        if (normalizedUri == null || !"file".equalsIgnoreCase(normalizedUri.getScheme())) {
            return null;
        }
        Path filePath;
        try {
            filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
        String raw = normalizedUri.toString();
        Path jdkHome = Path.of(System.getProperty("java.home"));
        File stdlib = locateBundledKotlinStdlib();
        List<Path> extraStdlib = (stdlib != null && stdlib.exists())
                ? List.of(stdlib.toPath())
                : List.of();

        // 1. Kotlin Script (.kts / .gradle.kts)
        if (raw.endsWith(".kts")) {
            String key = "script:" + filePath;
            K2SessionEntry cached = k2Facades.get(key);
            if (cached != null) {
                return cached;
            }
            synchronized (k2FacadeLock) {
                cached = k2Facades.get(key);
                if (cached != null) {
                    return cached;
                }
                if (!Files.isRegularFile(filePath)) {
                    return null;
                }
                try {
                    WorkspaceContext ws = findWorkspaceForFile(filePath).orElse(null);
                    boolean isGradleKts = GradleKtsScriptManager.isGradleKts(normalizedUri);
                    KotlinDslScriptInfo scriptInfo = isGradleKts
                            ? GradleKtsScriptManager.findScriptInfo(ws, normalizedUri)
                            : null;
                    List<File> cpFiles = collectClasspath(ws, normalizedUri);
                    GradleKtsScriptManager.ResolvedScriptDef resolvedScript = isGradleKts
                            ? gradleKtsScriptManager.resolveDefinition(
                                    normalizedUri,
                                    cpFiles,
                                    scriptInfo != null ? scriptInfo.getImplicitImports() : List.of()
                            )
                            : null;
                    ScriptDefinition scriptDef = resolvedScript != null ? resolvedScript.definition() : null;
                    boolean gradleBacked = resolvedScript != null && resolvedScript.gradleBacked();
                    List<Path> cpPaths = cpFiles.stream().map(File::toPath).toList();
                    K2WorkspaceSpec spec = new K2WorkspaceSpec(
                            jdkHome,
                            List.of(),
                            List.of(new K2ScriptSpec(filePath, cpPaths, scriptDef))
                    );
                    K2SessionEntry created = new K2SessionEntry(K2AnalysisFacade.create(spec), gradleBacked, Map.of());
                    k2Facades.put(key, created);
                    return created;
                } catch (Exception e) {
                    System.err.println("[kb-kotlin-server] K2 script session init failed: " + e.getMessage());
                    return null;
                }
            }
        }

        if (!raw.endsWith(".kt")) {
            return null;
        }

        // 2. Workspace .kt file (uses full dirty workspace snapshot so switching between dirty files
        //    never thrashes/rebuilds the K2 session)
        WorkspaceContext ws = findWorkspaceForFile(filePath).orElse(null);
        if (ws != null && ws.getWorkspaceId() != null) {
            Map<Path, String> dirtyOverrides = collectUnsavedSiblingOverrides(ws, null);
            String wsKey = "ws:" + ws.getWorkspaceId();
            K2SessionEntry cached = k2Facades.get(wsKey);
            if (cached != null
                    && cached.unsavedOverrides().equals(dirtyOverrides)
                    && cached.facade().getIndexedKotlinFiles().contains(filePath)) {
                return cached;
            }
            synchronized (k2FacadeLock) {
                cached = k2Facades.get(wsKey);
                if (cached != null
                        && cached.unsavedOverrides().equals(dirtyOverrides)
                        && cached.facade().getIndexedKotlinFiles().contains(filePath)) {
                    return cached;
                }
                try {
                    K2WorkspaceSpec spec = K2WorkspaceSpecBuilder.fromWorkspaceContext(
                            ws, jdkHome, extraStdlib, false, dirtyOverrides
                    );
                    if (!spec.modules().isEmpty()) {
                        K2AnalysisFacade facade = K2AnalysisFacade.create(spec);
                        if (facade.getIndexedKotlinFiles().contains(filePath)) {
                            K2SessionEntry prev = k2Facades.put(
                                    wsKey, new K2SessionEntry(facade, false, Map.copyOf(dirtyOverrides))
                            );
                            if (prev != null) {
                                try {
                                    prev.facade().close();
                                } catch (Exception ignored) {
                                }
                            }
                            return k2Facades.get(wsKey);
                        } else {
                            facade.close();
                        }
                    }
                } catch (Exception e) {
                    System.err.println("[kb-kotlin-server] K2 workspace session init failed: " + e.getMessage());
                }
            }
        } else if (raw.endsWith(".kt") && isAwaitingWorkspaceImport(filePath)) {
            // File belongs to an unimported build project (even if another workspace is already loaded):
            // do not fall back to a bare standalone session before the owning project's model arrives.
            return null;
        }

        // 3. Standalone .kt file (outside workspace source roots or without WorkspaceContext)
        String standaloneKey = "standalone:" + filePath;
        K2SessionEntry standalone = k2Facades.get(standaloneKey);
        if (standalone != null) {
            return standalone;
        }
        synchronized (k2FacadeLock) {
            standalone = k2Facades.get(standaloneKey);
            if (standalone != null) {
                return standalone;
            }
            Map<Path, String> standaloneOverrides = Map.of();
            if (!Files.isRegularFile(filePath)) {
                String unsaved = openDocuments.get(normalizeUri(filePath.toUri()));
                if (unsaved == null) {
                    return null;
                }
                standaloneOverrides = Map.of(filePath, unsaved);
            }
            try {
                K2WorkspaceSpec spec = new K2WorkspaceSpec(
                        jdkHome,
                        List.of(new K2ModuleSpec("standalone", List.of(filePath), extraStdlib, List.of())),
                        List.of(),
                        standaloneOverrides
                );
                K2SessionEntry created = new K2SessionEntry(K2AnalysisFacade.create(spec), false, standaloneOverrides);
                k2Facades.put(standaloneKey, created);
                return created;
            } catch (Exception e) {
                System.err.println("[kb-kotlin-server] K2 standalone session init failed: " + e.getMessage());
                return null;
            }
        }
    }

    private static boolean isAwaitingWorkspaceImport(Path filePath) {
        if (filePath == null) {
            return false;
        }
        Path dir = Files.isDirectory(filePath) ? filePath : filePath.getParent();
        int depth = 0;
        while (dir != null && depth < 12) {
            if (Files.exists(dir.resolve("pom.xml"))
                    || Files.exists(dir.resolve("build.gradle"))
                    || Files.exists(dir.resolve("build.gradle.kts"))
                    || Files.exists(dir.resolve("settings.gradle"))
                    || Files.exists(dir.resolve("settings.gradle.kts"))) {
                return true;
            }
            dir = dir.getParent();
            depth++;
        }
        return false;
    }

    private Map<Path, String> collectUnsavedSiblingOverrides(WorkspaceContext ws, Path excludePath) {
        Map<URI, String> combined = new LinkedHashMap<>();
        if (sharedDocumentStore != null) {
            combined.putAll(sharedDocumentStore.snapshotOpenDocuments());
        }
        for (Map.Entry<URI, String> entry : openDocuments.entrySet()) {
            combined.putIfAbsent(entry.getKey(), entry.getValue());
        }
        if (combined.isEmpty()) {
            return Map.of();
        }
        Path wsRoot = ws != null && ws.getProjectRoot() != null
                ? Path.of(ws.getProjectRoot()).toAbsolutePath().normalize()
                : null;
        Map<Path, String> dirty = new LinkedHashMap<>();
        for (Map.Entry<URI, String> entry : combined.entrySet()) {
            URI uri = entry.getKey();
            if (uri == null || !"file".equalsIgnoreCase(uri.getScheme())) continue;
            Path p;
            try {
                p = Path.of(uri).toAbsolutePath().normalize();
            } catch (Exception e) {
                continue;
            }
            if (p.equals(excludePath)) continue;
            String name = p.getFileName() != null ? p.getFileName().toString() : "";
            if (!name.endsWith(".kt") && !name.endsWith(".java")) continue;
            if (wsRoot != null && !p.startsWith(wsRoot) && !belongsToWorkspace(ws, p)) continue;
            String content = entry.getValue();
            String persisted = readPersistedContent(uri);
            if (content != null && !content.equals(persisted)) {
                dirty.put(p, content);
            }
        }
        return dirty;
    }

    private static boolean belongsToWorkspace(WorkspaceContext ws, Path path) {
        if (ws == null || ws.getModules() == null) return false;
        for (ModuleInfo mod : ws.getModules()) {
            if (isUnderAnyRoot(path, mod.getSourceRoots())
                    || isUnderAnyRoot(path, mod.getGeneratedSourceRoots())
                    || isUnderAnyRoot(path, mod.getTestSourceRoots())
                    || isUnderAnyRoot(path, mod.getTestGeneratedSourceRoots())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUnderAnyRoot(Path path, List<String> roots) {
        if (roots == null) return false;
        for (String r : roots) {
            if (r != null && !r.isBlank() && path.startsWith(Path.of(r).toAbsolutePath().normalize())) {
                return true;
            }
        }
        return false;
    }

    private String unsavedContentIfOpen(URI normalized, String currentText) {
        if (sharedDocumentStore != null && sharedDocumentStore.getOpenContent(normalized).isPresent()) {
            return currentText;
        }
        return openDocuments.containsKey(normalized) ? currentText : null;
    }

    private Optional<DefinitionTarget> resolveDefinitionWithK2(
            URI normalized,
            String text,
            Position position,
            int offset
    ) {
        K2AnalysisFacade k2 = getOrCreateK2Facade(normalized);
        if (k2 == null) {
            return Optional.empty();
        }
        try {
            Path filePath = Path.of(normalized).toAbsolutePath().normalize();
            Optional<K2DefinitionResult> defOpt = k2.resolveDefinitionAt(
                    filePath, unsavedContentIfOpen(normalized, text), offset
            );
            if (defOpt.isEmpty() || defOpt.get().symbols().isEmpty()) {
                return Optional.empty();
            }
            K2DefinitionResult def = defOpt.get();
            int originStart = Math.max(0, Math.min(def.originStartOffset(), text.length()));
            int originEnd = Math.max(originStart, Math.min(def.originEndOffset(), text.length()));
            Range lspOriginRange = offsetRangeToLsp(text, new TextRange(originStart, originEnd));
            if (!isSingleLineRange(lspOriginRange) || !containsPosition(lspOriginRange, position)) {
                return Optional.empty();
            }

            K2ResolvedSymbol chosen = def.symbols().stream()
                    .filter(s -> s.targetFile() != null)
                    .findFirst()
                    .orElse(def.symbols().get(0));

            if (chosen.targetFile() != null) {
                URI targetUri = normalizeUri(chosen.targetFile().toUri());
                String targetText = readCurrentContent(targetUri);
                if (targetText != null) {
                    int tStart = Math.max(0, Math.min(chosen.targetOffset(), targetText.length()));
                    int tEnd = Math.max(tStart, Math.min(chosen.targetEndOffset(), targetText.length()));
                    Range selRange = offsetRangeToLsp(targetText, new TextRange(tStart, tEnd));
                    return Optional.of(new DefinitionTarget(
                            chosen.targetFile().toUri().toString(),
                            selRange,
                            selRange,
                            lspOriginRange
                    ));
                }
            }
            if (chosen.jarEntryUri() != null && !chosen.jarEntryUri().isBlank()) {
                String jarUri = KotlinJarSourceResolver.toKotlinJarUri(chosen.jarEntryUri());
                Range locRange = jarSourceResolver.locateSymbol(
                        jarUri, chosen.name(), "CONSTRUCTOR".equals(chosen.kind())
                );
                return Optional.of(new DefinitionTarget(
                        jarUri,
                        locRange,
                        locRange,
                        lspOriginRange
                ));
            }
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] K2 definition failed: " + e.getMessage());
        }
        return Optional.empty();
    }

    private Hover hoverWithK2(URI normalized, String text, Position position, int offset) {
        K2AnalysisFacade k2 = getOrCreateK2Facade(normalized);
        if (k2 == null) {
            return null;
        }
        try {
            Path filePath = Path.of(normalized).toAbsolutePath().normalize();
            Optional<K2HoverInfo> infoOpt = k2.hoverAt(
                    filePath, unsavedContentIfOpen(normalized, text), offset
            );
            if (infoOpt.isEmpty() || infoOpt.get().signatures().isEmpty()) {
                return null;
            }
            K2HoverInfo info = infoOpt.get();
            int start = Math.max(0, Math.min(info.startOffset(), text.length()));
            int end = Math.max(start, Math.min(info.endOffset(), text.length()));
            Range hoverRange = offsetRangeToLsp(text, new TextRange(start, end));
            if (!isSingleLineRange(hoverRange) || !containsPosition(hoverRange, position)) {
                return null;
            }
            List<String> sigs = info.signatures();
            StringBuilder rendered = new StringBuilder();
            int limit = Math.min(sigs.size(), 6);
            for (int i = 0; i < limit; i++) {
                if (i > 0) rendered.append("\n");
                rendered.append(sigs.get(i));
            }
            if (sigs.size() > limit) {
                rendered.append("\n// ... and ").append(sigs.size() - limit).append(" more overloads");
            }
            return new Hover(new MarkupContent(MarkupKind.MARKDOWN, "```kotlin\n" + rendered + "\n```"), hoverRange);
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] K2 hover failed: " + e.getMessage());
            return null;
        }
    }

    private Set<String> buildEffectiveImports(URI normalized, Path filePath, Set<String> existingImports) {
        Set<String> effective = new LinkedHashSet<>(existingImports);
        effective.addAll(DEFAULT_IMPLICIT_IMPORTS);
        if (GradleKtsScriptManager.isGradleKts(normalized)) {
            effective.add("org.gradle.kotlin.dsl.*");
            if (filePath != null) {
                WorkspaceContext ws = findWorkspaceForFile(filePath).orElse(null);
                KotlinDslScriptInfo scriptInfo = GradleKtsScriptManager.findScriptInfo(ws, normalized);
                if (scriptInfo != null && scriptInfo.getImplicitImports() != null) {
                    for (String imp : scriptInfo.getImplicitImports()) {
                        if (imp != null && !imp.isBlank()) {
                            effective.add(imp.trim());
                        }
                    }
                }
            }
        }
        return effective;
    }

    private static CompletionItem toCompletionItem(K2ScopeCandidate c, boolean allowCallParens) {
        CompletionItem item = new CompletionItem(c.name());
        item.setKind(switch (c.kind()) {
            case "FUNCTION" -> CompletionItemKind.Function;
            case "CONSTRUCTOR" -> CompletionItemKind.Constructor;
            case "PROPERTY" -> CompletionItemKind.Property;
            case "VARIABLE" -> CompletionItemKind.Variable;
            case "CLASS", "TYPEALIAS" -> CompletionItemKind.Class;
            case "PACKAGE" -> CompletionItemKind.Module;
            default -> CompletionItemKind.Text;
        });
        if (c.detail() != null && !c.detail().isBlank()) {
            item.setDetail(c.detail());
        }
        if ("FUNCTION".equals(c.kind()) || "CONSTRUCTOR".equals(c.kind())) {
            applyFunctionCallInsertText(item, c.name(), c.detail(), allowCallParens);
        }
        return item;
    }

    private static void applyFunctionCallInsertText(
            CompletionItem item,
            String name,
            String signatureDetail,
            boolean allowCallParens
    ) {
        if (!allowCallParens) {
            item.setInsertText(name);
            return;
        }
        if (hasEmptyParameterList(signatureDetail)) {
            item.setInsertText(name + "()");
        } else {
            item.setInsertText(name + "($1)");
            item.setInsertTextFormat(InsertTextFormat.Snippet);
            item.setCommand(new org.eclipse.lsp4j.Command(
                    "Trigger Parameter Hints", "editor.action.triggerParameterHints"));
        }
    }

    private static boolean hasEmptyParameterList(String detail) {
        if (detail == null || detail.isBlank()) {
            return false;
        }
        int angleDepth = 0;
        int openIdx = -1;
        for (int i = 0; i < detail.length(); i++) {
            char ch = detail.charAt(i);
            if (ch == '<') {
                angleDepth++;
            } else if (ch == '>' && angleDepth > 0) {
                angleDepth--;
            } else if (ch == '(' && angleDepth == 0) {
                openIdx = i;
                break;
            }
        }
        if (openIdx < 0) {
            return false;
        }
        int parenDepth = 0;
        for (int i = openIdx; i < detail.length(); i++) {
            char ch = detail.charAt(i);
            if (ch == '(') {
                parenDepth++;
            } else if (ch == ')') {
                parenDepth--;
                if (parenDepth == 0) {
                    return detail.substring(openIdx + 1, i).isBlank();
                }
            }
        }
        return false;
    }

    ResolveJarEntryResult resolveJarEntry(String uri) throws IOException {
        return jarSourceResolver.resolve(uri);
    }

    private static DocumentSymbol toDocumentSymbol(String text, KtDeclaration decl) {
        if (decl instanceof KtScriptInitializer si) {
            KtExpression body = si.getBody();
            if (body instanceof KtCallExpression call && call.getCalleeExpression() != null) {
                Range r = offsetRangeToLsp(text, call.getTextRange());
                return new DocumentSymbol(call.getCalleeExpression().getText(), SymbolKind.Namespace, r, r);
            }
            return null;
        }
        if (!(decl instanceof KtNamedDeclaration nd) || nd.getName() == null) {
            return null;
        }
        SymbolKind kind = decl instanceof KtClassOrObject co
                ? ((co instanceof KtClass kc && kc.isInterface()) ? SymbolKind.Interface : SymbolKind.Class)
                : (decl instanceof KtNamedFunction ? SymbolKind.Function : SymbolKind.Property);
        Range r = offsetRangeToLsp(text, decl.getTextRange());
        Range sel = nd.getNameIdentifier() != null
                ? offsetRangeToLsp(text, nd.getNameIdentifier().getTextRange())
                : r;
        DocumentSymbol sym = new DocumentSymbol(nd.getName(), kind, r, sel);
        if (decl instanceof KtClassOrObject co) {
            List<DocumentSymbol> children = new ArrayList<>();
            for (KtDeclaration child : co.getDeclarations()) {
                DocumentSymbol c = toDocumentSymbol(text, child);
                if (c != null) children.add(c);
            }
            sym.setChildren(children);
        }
        return sym;
    }

    private Optional<WorkspaceContext> findWorkspaceForFile(Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        WorkspaceContext best = null;
        int bestLen = -1;
        for (WorkspaceContext ctx : workspaces.values()) {
            List<String> roots = new ArrayList<>();
            if (ctx.getProjectRoot() != null) {
                roots.add(ctx.getProjectRoot());
            }
            for (ModuleInfo module : ctx.getModules()) {
                if (module.getRootDir() != null) {
                    roots.add(module.getRootDir());
                }
            }
            for (String rawRoot : roots) {
                Path root = Path.of(rawRoot).toAbsolutePath().normalize();
                if (normalized.startsWith(root) && root.toString().length() > bestLen) {
                    best = ctx;
                    bestLen = root.toString().length();
                }
            }
        }
        return Optional.ofNullable(best);
    }

    private Optional<ModuleInfo> findModuleForFile(WorkspaceContext ws, Path file) {
        if (ws == null || file == null) {
            return Optional.empty();
        }
        Path normalized = file.toAbsolutePath().normalize();
        ModuleInfo best = null;
        int bestLen = -1;
        for (ModuleInfo module : ws.getModules()) {
            List<String> roots = new ArrayList<>();
            roots.addAll(module.getSourceRoots());
            roots.addAll(module.getGeneratedSourceRoots());
            roots.addAll(module.getTestSourceRoots());
            roots.addAll(module.getTestGeneratedSourceRoots());
            for (String rawRoot : roots) {
                Path root = Path.of(rawRoot).toAbsolutePath().normalize();
                if (normalized.startsWith(root) && root.toString().length() > bestLen) {
                    best = module;
                    bestLen = root.toString().length();
                }
            }
            if (module.getRootDir() != null) {
                Path root = Path.of(module.getRootDir()).toAbsolutePath().normalize();
                if (normalized.startsWith(root) && root.toString().length() > bestLen) {
                    best = module;
                    bestLen = root.toString().length();
                }
            }
        }
        return Optional.ofNullable(best);
    }

    private boolean isTestFile(ModuleInfo module, Path file) {
        if (module == null || file == null) {
            return false;
        }
        Path normalized = file.toAbsolutePath().normalize();
        for (String root : module.getTestSourceRoots()) {
            if (normalized.startsWith(Path.of(root).toAbsolutePath().normalize())) {
                return true;
            }
        }
        for (String root : module.getTestGeneratedSourceRoots()) {
            if (normalized.startsWith(Path.of(root).toAbsolutePath().normalize())) {
                return true;
            }
        }
        return false;
    }

    private List<File> collectClasspath(WorkspaceContext ws, URI targetUri) {
        Set<File> files = new LinkedHashSet<>();
        if (ws != null) {
            boolean scriptDocument = targetUri != null
                    && targetUri.toString().endsWith(".kts");
            if (scriptDocument) {
                KotlinDslScriptInfo scriptInfo = GradleKtsScriptManager.findScriptInfo(ws, targetUri);
                if (scriptInfo != null && !scriptInfo.getClassPath().isEmpty()) {
                    for (String s : scriptInfo.getClassPath()) {
                        File f = new File(s);
                        if (f.exists()) files.add(f);
                    }
                    return new ArrayList<>(files);
                }
                if (ws.getScriptClasspath() != null) {
                    for (String s : ws.getScriptClasspath()) {
                        File f = new File(s);
                        if (f.exists()) files.add(f);
                    }
                }
                boolean hasStdlibForScript = files.stream().anyMatch(f -> f.getName().startsWith("kotlin-stdlib"));
                if (!hasStdlibForScript) {
                    File bundledStdlib = locateBundledKotlinStdlib();
                    if (bundledStdlib != null && bundledStdlib.exists()) {
                        files.add(bundledStdlib);
                    }
                }
                return new ArrayList<>(files);
            }
            ModuleInfo module = findModuleForFile(ws, Path.of(targetUri)).orElse(null);
            if (module != null) {
                for (String s : module.getClasspath()) {
                    File f = new File(s);
                    if (f.exists()) files.add(f);
                }
                for (String s : module.getClassesDirs()) {
                    File f = new File(s);
                    if (f.exists()) files.add(f);
                }
                if (isTestFile(module, Path.of(targetUri))) {
                    for (String s : module.getTestClasspath()) {
                        File f = new File(s);
                        if (f.exists()) files.add(f);
                    }
                    for (String s : module.getTestClassesDirs()) {
                        File f = new File(s);
                        if (f.exists()) files.add(f);
                    }
                }
            }
        }
        boolean hasStdlib = files.stream().anyMatch(f -> f.getName().startsWith("kotlin-stdlib"));
        if (!hasStdlib) {
            File bundledStdlib = locateBundledKotlinStdlib();
            if (bundledStdlib != null && bundledStdlib.exists()) {
                files.add(bundledStdlib);
            }
        }
        return new ArrayList<>(files);
    }

    private static File locateBundledKotlinStdlib() {
        try {
            var codeSource = kotlin.Unit.class.getProtectionDomain().getCodeSource();
            if (codeSource != null && codeSource.getLocation() != null) {
                return Path.of(codeSource.getLocation().toURI()).toFile();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private List<Path> collectSourceFiles(WorkspaceContext ws, URI targetUri) {
        Set<Path> paths = new LinkedHashSet<>();
        if (ws != null) {
            ModuleInfo module = findModuleForFile(ws, Path.of(targetUri)).orElse(null);
            if (module != null) {
                addKotlinSourceFiles(module, isTestFile(module, Path.of(targetUri)), paths);
                for (ModuleInfo dependency : projectDependencies(ws, module)) {
                    addKotlinSourceFiles(dependency, false, paths);
                }
            }
        }
        paths.add(Path.of(targetUri).toAbsolutePath().normalize());
        return new ArrayList<>(paths);
    }

    private void addKotlinSourceFiles(
            ModuleInfo module,
            boolean test,
            Set<Path> paths
    ) {
        List<String> roots = new ArrayList<>(module.getSourceRoots());
        roots.addAll(module.getGeneratedSourceRoots());
        if (test) {
            roots.addAll(module.getTestSourceRoots());
            roots.addAll(module.getTestGeneratedSourceRoots());
        }
        for (String rootStr : roots) {
            Path root = Path.of(rootStr);
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> stream = Files.walk(root)) {
                stream.filter(Files::isRegularFile)
                        .filter(path -> path.toString().endsWith(".kt"))
                        .forEach(path -> paths.add(path.toAbsolutePath().normalize()));
            } catch (IOException ignored) {
            }
        }
    }

    private List<ModuleInfo> projectDependencies(WorkspaceContext ws, ModuleInfo module) {
        if (ws == null || module == null) {
            return List.of();
        }
        Map<String, ModuleInfo> byName = new LinkedHashMap<>();
        Map<String, ModuleInfo> byCoordinates = new LinkedHashMap<>();
        for (ModuleInfo candidate : ws.getModules()) {
            byName.put(candidate.getName(), candidate);
            if (candidate.getGroupId() != null && !candidate.getGroupId().isBlank()
                    && candidate.getName() != null) {
                byCoordinates.putIfAbsent(candidate.getGroupId() + ":" + candidate.getName(), candidate);
            }
        }
        List<ModuleInfo> result = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();
        ArrayDeque<ModuleInfo> queue = new ArrayDeque<>();
        queue.add(module);
        visited.add(module.getName());
        while (!queue.isEmpty()) {
            ModuleInfo current = queue.removeFirst();
            collectProjectTargetsFromDeps(current.getDependencies(), byName, byCoordinates, visited, result, queue);
        }
        return result;
    }

    private static void collectProjectTargetsFromDeps(
            List<DependencyInfo> dependencies,
            Map<String, ModuleInfo> byName,
            Map<String, ModuleInfo> byCoordinates,
            Set<String> visited,
            List<ModuleInfo> result,
            ArrayDeque<ModuleInfo> queue
    ) {
        if (dependencies == null) {
            return;
        }
        for (DependencyInfo dependency : dependencies) {
            if (dependency == null) {
                continue;
            }
            ModuleInfo target = workspaceModule(byName, byCoordinates, dependency);
            if (target != null && visited.add(target.getName())) {
                result.add(target);
                queue.addLast(target);
            }
            if (dependency.getChildren() != null && !dependency.getChildren().isEmpty()) {
                collectProjectTargetsFromDeps(dependency.getChildren(), byName, byCoordinates, visited, result, queue);
            }
        }
    }

    private static ModuleInfo workspaceModule(
            Map<String, ModuleInfo> byName,
            Map<String, ModuleInfo> byCoordinates,
            DependencyInfo dependency
    ) {
        if (dependency == null) {
            return null;
        }
        if ("project".equals(dependency.getGroupId())) {
            return byName.get(dependency.getArtifactId());
        }
        if (dependency.getGroupId() == null || dependency.getGroupId().isBlank()
                || dependency.getArtifactId() == null || dependency.getArtifactId().isBlank()) {
            return null;
        }
        return byCoordinates.get(dependency.getGroupId() + ":" + dependency.getArtifactId());
    }

    private List<File> collectJavaSourceRoots(WorkspaceContext ws, URI targetUri) {
        Set<File> roots = new LinkedHashSet<>();
        if (ws != null) {
            ModuleInfo module = findModuleForFile(ws, Path.of(targetUri)).orElse(null);
            if (module != null) {
                addJavaRootsForModule(module, isTestFile(module, Path.of(targetUri)), roots);
                for (ModuleInfo dependency : projectDependencies(ws, module)) {
                    addJavaRootsForModule(dependency, false, roots);
                }
            }
        }
        return new ArrayList<>(roots);
    }

    private static void addJavaRootsForModule(ModuleInfo module, boolean test, Set<File> out) {
        List<String> raw = new ArrayList<>(module.getSourceRoots());
        raw.addAll(module.getGeneratedSourceRoots());
        if (test) {
            raw.addAll(module.getTestSourceRoots());
            raw.addAll(module.getTestGeneratedSourceRoots());
        }
        for (String r : raw) {
            File f = new File(r);
            if (f.isDirectory()) {
                out.add(f);
            }
        }
    }

    private String readCurrentContent(URI normalized) {
        if (sharedDocumentStore != null) {
            var shared = sharedDocumentStore.getOpenContent(normalized);
            if (shared.isPresent()) {
                return shared.get();
            }
        }
        String inMem = openDocuments.get(normalized);
        if (inMem != null) {
            return inMem;
        }
        try {
            return Files.readString(Path.of(normalized), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static String readPersistedContent(URI normalized) {
        try {
            return Files.readString(Path.of(normalized), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static Range shiftRange(Range range, int lineOffset) {
        if (lineOffset <= 0 || range == null) {
            return range;
        }
        return new Range(
                new Position(
                        Math.max(0, range.getStart().getLine() - lineOffset),
                        range.getStart().getCharacter()
                ),
                new Position(
                        Math.max(0, range.getEnd().getLine() - lineOffset),
                        range.getEnd().getCharacter()
                )
        );
    }

    private static void addTokShifted(
            List<Tok> out,
            String wrappedText,
            int lineOffset,
            TextRange tr,
            int type,
            int mods
    ) {
        if (tr == null || tr.getLength() <= 0) {
            return;
        }
        Position p = offsetToPosition(wrappedText, tr.getStartOffset());
        int realLine = p.getLine() - lineOffset;
        if (realLine >= 0) {
            out.add(new Tok(realLine, p.getCharacter(), tr.getLength(), type, mods));
        }
    }

    private static Range offsetRangeToLsp(String text, TextRange tr) {
        return new Range(offsetToPosition(text, tr.getStartOffset()), offsetToPosition(text, tr.getEndOffset()));
    }

    private static Position offsetToPosition(String text, int offset) {
        int clamped = Math.max(0, Math.min(offset, text.length()));
        int line = 0;
        int col = 0;
        for (int i = 0; i < clamped; i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                line++;
                col = 0;
            } else if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                // Do not count CR in CRLF towards UTF-16 column width
            } else {
                col++;
            }
        }
        return new Position(line, col);
    }

    private static int positionToOffset(String text, Position pos) {
        if (pos == null || pos.getLine() < 0 || pos.getCharacter() < 0) {
            return -1;
        }
        int line = 0;
        int i = 0;
        int len = text.length();
        while (line < pos.getLine() && i < len) {
            if (text.charAt(i++) == '\n') {
                line++;
            }
        }
        if (line != pos.getLine()) {
            return -1;
        }
        int lineEnd = i;
        while (lineEnd < len) {
            char c = text.charAt(lineEnd);
            if (c == '\n' || c == '\r') {
                break;
            }
            lineEnd++;
        }
        return Math.min(lineEnd, i + pos.getCharacter());
    }

    private static String extractTrailingIdentifier(String before) {
        int i = before.length() - 1;
        while (i >= 0 && Character.isJavaIdentifierPart(before.charAt(i))) {
            i--;
        }
        return before.substring(i + 1);
    }

    private static boolean matches(String candidate, String lowerPrefix) {
        return lowerPrefix.isEmpty() || candidate.toLowerCase(Locale.ROOT).startsWith(lowerPrefix);
    }

    private static URI normalizeUri(URI uri) {
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return Path.of(uri).toAbsolutePath().normalize().toUri();
        }
        return uri;
    }

    private static String formatKotlinText(String source, String indentUnit) {
        String normalized = source.replace("\r\n", "\n").replace("\r", "\n");
        String[] lines = normalized.split("\n", -1);
        boolean trailing = normalized.endsWith("\n");
        int count = trailing ? lines.length - 1 : lines.length;
        String[] slice = new String[count];
        System.arraycopy(lines, 0, slice, 0, count);
        List<String> indented = formatKotlinLinesPreservingCount(slice, indentUnit);
        List<String> out = new ArrayList<>(count);
        for (String line : indented) {
            if (line.isEmpty()) {
                if (!out.isEmpty() && !out.get(out.size() - 1).isEmpty()) {
                    out.add("");
                }
            } else {
                out.add(line);
            }
        }
        String joined = String.join("\n", out);
        return (trailing || !joined.isEmpty()) ? joined + "\n" : joined;
    }

    private static List<String> formatKotlinLinesPreservingCount(String[] lines, String indentUnit) {
        List<String> out = new ArrayList<>(lines.length);
        int depth = 0;
        int blockCommentDepth = 0;
        boolean inTripleQuote = false;
        for (String rawLine : lines) {
            if (inTripleQuote) {
                out.add(rawLine);
                inTripleQuote = updateTripleQuoteState(rawLine, true);
                continue;
            }
            String trimmed = rawLine.strip();
            if (trimmed.isEmpty()) {
                out.add("");
                continue;
            }
            int leadClose = 0;
            if (blockCommentDepth == 0) {
                for (int j = 0; j < trimmed.length() && trimmed.charAt(j) == '}'; j++) {
                    leadClose++;
                }
            }
            out.add(indentUnit.repeat(Math.max(0, depth - leadClose)) + trimmed);

            boolean inString = false;
            boolean inChar = false;
            for (int j = 0; j < trimmed.length(); j++) {
                char c = trimmed.charAt(j);
                char next = j + 1 < trimmed.length() ? trimmed.charAt(j + 1) : '\0';
                if (blockCommentDepth > 0) {
                    if (c == '/' && next == '*') {
                        blockCommentDepth++;
                        j++;
                    } else if (c == '*' && next == '/') {
                        blockCommentDepth--;
                        j++;
                    }
                    continue;
                }
                if (inTripleQuote) {
                    if (c == '"' && j + 2 < trimmed.length()
                            && trimmed.charAt(j + 1) == '"' && trimmed.charAt(j + 2) == '"') {
                        inTripleQuote = false;
                        j += 2;
                    }
                    continue;
                }
                if (inString) {
                    if (c == '\\') {
                        j++;
                    } else if (c == '"') {
                        inString = false;
                    }
                    continue;
                }
                if (inChar) {
                    if (c == '\\') {
                        j++;
                    } else if (c == '\'') {
                        inChar = false;
                    }
                    continue;
                }
                if (c == '/' && next == '/') {
                    break;
                }
                if (c == '/' && next == '*') {
                    blockCommentDepth++;
                    j++;
                    continue;
                }
                if (c == '"' && j + 2 < trimmed.length()
                        && trimmed.charAt(j + 1) == '"' && trimmed.charAt(j + 2) == '"') {
                    inTripleQuote = true;
                    j += 2;
                    continue;
                }
                if (c == '"') {
                    inString = true;
                    continue;
                }
                if (c == '\'') {
                    inChar = true;
                    continue;
                }
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth = Math.max(0, depth - 1);
                }
            }
        }
        return out;
    }

    private static boolean updateTripleQuoteState(String line, boolean currentlyInside) {
        boolean inside = currentlyInside;
        for (int j = 0; j + 2 < line.length(); j++) {
            if (line.charAt(j) == '"' && line.charAt(j + 1) == '"' && line.charAt(j + 2) == '"') {
                inside = !inside;
                j += 2;
            }
        }
        return inside;
    }

    private static boolean isValVarNamePosition(String before) {
        String trimmed = before.stripLeading();
        if (trimmed.startsWith("val ") || trimmed.startsWith("var ")
                || trimmed.contains(" val ") || trimmed.contains(" var ")) {
            int lastVal = Math.max(before.lastIndexOf("val "), before.lastIndexOf("var "));
            if (lastVal >= 0) {
                boolean inString = false;
                for (int i = 0; i < lastVal; i++) {
                    char ch = before.charAt(i);
                    if (ch == '\\' && inString) {
                        i++;
                        continue;
                    }
                    if (ch == '"') {
                        inString = !inString;
                    }
                }
                if (inString) {
                    return false;
                }
                String afterKw = before.substring(lastVal + 4);
                return !afterKw.contains(":") && !afterKw.contains("=") && !afterKw.contains("(") && !afterKw.contains(".");
            }
        }
        return false;
    }

    private static List<CompletionItem> suggestKotlinVarNames(String lowerPrefix) {
        List<String> defaults = List.of("value", "result", "item", "name", "config", "list", "map", "count", "index", "enabled");
        List<CompletionItem> items = new ArrayList<>();
        int rank = 0;
        for (String name : defaults) {
            if (lowerPrefix.isEmpty() || name.startsWith(lowerPrefix)) {
                CompletionItem ci = new CompletionItem(name);
                ci.setKind(CompletionItemKind.Variable);
                ci.setDetail("Variable name");
                ci.setSortText(String.format("00_%02d_%s", rank++, name));
                items.add(ci);
            }
        }
        return items;
    }

    private static boolean isTypeAnnotationPosition(String before) {
        int colon = before.lastIndexOf(':');
        if (colon < 0) return false;
        // Ignore callable references (`::`) and colons inside string literals (e.g. `"http:`)
        if (colon > 0 && before.charAt(colon - 1) == ':') return false;
        boolean inString = false;
        for (int i = 0; i < colon; i++) {
            char ch = before.charAt(i);
            if (ch == '\\' && inString) {
                i++;
                continue;
            }
            if (ch == '"') {
                inString = !inString;
            }
        }
        if (inString) return false;
        String afterColon = before.substring(colon + 1);
        return !afterColon.contains("=") && !afterColon.contains("(") && !afterColon.contains("{") && !afterColon.contains(".");
    }

    private static int findAnnotationAtIndex(String before) {
        int i = before.length() - 1;
        while (i >= 0 && Character.isJavaIdentifierPart(before.charAt(i))) {
            i--;
        }
        if (i >= 0 && before.charAt(i) == '@') {
            if (i == 0 || !Character.isJavaIdentifierPart(before.charAt(i - 1))) {
                return i;
            }
        }
        return -1;
    }

    private List<CompletionItem> completeAnnotations(
            String prefix,
            String sourceText,
            String currentPkg,
            Set<String> existingImports
    ) {
        List<CompletionItem> items = new ArrayList<>();
        int rank = 0;
        for (KotlinGlobalIndex.ClassEntry e : globalIndex.searchAnnotationsByPrefix(prefix, currentPkg, 50)) {
            CompletionItem ci = new CompletionItem(e.simpleName());
            ci.setKind(CompletionItemKind.Interface);
            ci.setDetail("@" + e.fqn());
            ci.setFilterText(e.simpleName());
            ci.setSortText(String.format("00_%02d_%s", rank++, e.simpleName()));
            if (needsImport(e.packageName(), e.fqn(), currentPkg, existingImports)) {
                TextEdit edit = createImportEdit(sourceText, e.fqn());
                if (edit != null) ci.setAdditionalTextEdits(List.of(edit));
            }
            items.add(ci);
        }
        return items;
    }

    private List<CompletionItem> completeTypes(
            String prefix,
            String lowerPrefix,
            String sourceText,
            String currentPkg,
            Set<String> existingImports
    ) {
        List<CompletionItem> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String kt : List.of("String", "Int", "Long", "Boolean", "Double", "Float", "Any", "Unit", "List", "MutableList", "Map", "MutableMap", "Set")) {
            if (matches(kt, lowerPrefix) && seen.add(kt)) {
                CompletionItem ci = new CompletionItem(kt);
                ci.setKind(CompletionItemKind.Class);
                ci.setDetail("kotlin." + kt);
                items.add(ci);
            }
        }
        for (CompletionItem ci : completeGlobalTypes(prefix, sourceText, currentPkg, existingImports, true)) {
            if (seen.add(ci.getDetail())) {
                items.add(ci);
            }
        }
        return items;
    }

    private List<CompletionItem> completeImportLine(
            URI normalized,
            String before,
            String prefix,
            String lowerPrefix,
            String sourceText,
            String currentPkg,
            Set<String> existingImports
    ) {
        String trimmed = before.stripLeading();
        String afterImport = trimmed.length() > "import ".length()
                ? trimmed.substring("import ".length()).stripLeading()
                : "";
        int lastDot = afterImport.lastIndexOf('.');
        List<CompletionItem> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        if (lastDot > 0) {
            String qualifier = afterImport.substring(0, lastDot);
            String memberPrefix = afterImport.substring(lastDot + 1);
            K2AnalysisFacade k2 = getOrCreateK2Facade(normalized);
            if (k2 != null) {
                try {
                    Path filePath = Path.of(normalized).toAbsolutePath().normalize();
                    for (K2ScopeCandidate c : k2.completeImportQualifier(
                            filePath, unsavedContentIfOpen(normalized, sourceText), qualifier, memberPrefix
                    )) {
                        if (seen.add(c.kind() + ":" + c.name())) {
                            items.add(toCompletionItem(c, false));
                        }
                    }
                } catch (Exception e) {
                    System.err.println("[kb-kotlin-server] K2 import completion failed: " + e.getMessage());
                }
            }
            // Supplement from global top-level index if needed
            for (KotlinGlobalIndex.ClassEntry e : globalIndex.searchTopLevelByPrefix(memberPrefix, currentPkg, 40)) {
                if (qualifier.equals(e.packageName()) && seen.add("FUNCTION:" + e.simpleName())) {
                    CompletionItem ci = new CompletionItem(e.simpleName());
                    ci.setKind(CompletionItemKind.Function);
                    ci.setDetail(e.fqn());
                    items.add(ci);
                }
            }
            if (!items.isEmpty()) {
                return items;
            }
        }

        // Fallback / unqualified import completion
        for (CompletionItem ci : completeGlobalTypes(prefix, sourceText, currentPkg, existingImports, false)) {
            if (seen.add("G:" + ci.getDetail())) {
                if (ci.getDetail() != null && !ci.getDetail().isEmpty()) {
                    ci.setInsertText(ci.getDetail());
                }
                items.add(ci);
            }
        }
        for (KotlinGlobalIndex.ClassEntry e : globalIndex.searchTopLevelByPrefix(prefix, currentPkg, 20)) {
            if (seen.add("TF:" + e.fqn())) {
                CompletionItem ci = new CompletionItem(e.simpleName());
                ci.setKind(CompletionItemKind.Function);
                ci.setDetail(e.fqn());
                ci.setInsertText(e.fqn());
                items.add(ci);
            }
        }
        return items;
    }

    private List<CompletionItem> completeGlobalTypes(
            String prefix,
            String sourceText,
            String currentPkg,
            Set<String> existingImports,
            boolean withAutoImport
    ) {
        List<CompletionItem> items = new ArrayList<>();
        for (KotlinGlobalIndex.ClassEntry e : globalIndex.searchByPrefix(prefix, currentPkg, 30)) {
            CompletionItem ci = new CompletionItem(e.simpleName());
            ci.setKind(CompletionItemKind.Class);
            ci.setDetail(e.fqn());
            ci.setFilterText(e.simpleName());
            if (withAutoImport && needsImport(e.packageName(), e.fqn(), currentPkg, existingImports)) {
                TextEdit edit = createImportEdit(sourceText, e.fqn());
                if (edit != null) ci.setAdditionalTextEdits(List.of(edit));
            }
            items.add(ci);
        }
        return items;
    }

    static String extractPackageName(String sourceText) {
        if (sourceText == null) return "";
        for (String line : sourceText.split("\n")) {
            String t = line.strip();
            if (t.startsWith("package ")) {
                return t.substring("package ".length()).replace(";", "").strip();
            }
            if (t.startsWith("class ") || t.startsWith("fun ") || t.startsWith("interface ")) break;
        }
        return "";
    }

    static Set<String> extractExistingImports(String sourceText) {
        Set<String> set = new java.util.HashSet<>();
        if (sourceText == null) return set;
        for (String line : sourceText.split("\n")) {
            String t = line.strip();
            if (t.startsWith("import ")) {
                set.add(t.substring("import ".length()).replace(";", "").strip());
            }
        }
        return set;
    }

    static boolean needsImport(String pkg, String fqn, String currentPkg, Set<String> existingImports) {
        if (pkg == null || pkg.isEmpty() || "kotlin".equals(pkg) || "java.lang".equals(pkg) || pkg.equals(currentPkg)) {
            return false;
        }
        return !existingImports.contains(fqn) && !existingImports.contains(pkg + ".*");
    }

    static TextEdit createImportEdit(String sourceText, String fqn) {
        if (sourceText == null) return null;
        String[] lines = sourceText.split("\n", -1);
        int insertLine = 0;
        int lastImport = -1;
        int pkgLine = -1;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].strip();
            if (t.startsWith("package ")) pkgLine = i;
            else if (t.startsWith("import ")) lastImport = i;
            else if (t.startsWith("class ") || t.startsWith("fun ") || t.startsWith("interface ") || t.startsWith("plugins")) break;
        }
        String prefix = "";
        if (lastImport >= 0) insertLine = lastImport + 1;
        else if (pkgLine >= 0) {
            insertLine = pkgLine + 1;
            prefix = "\n";
        }
        Position pos = new Position(insertLine, 0);
        return new TextEdit(new Range(pos, pos), prefix + "import " + fqn + "\n");
    }

    static Position offsetToPositionPublic(String text, int offset) {
        return offsetToPosition(text, offset);
    }

    static int positionToOffsetPublic(String text, Position pos) {
        return positionToOffset(text, pos);
    }

    private static final List<String> DEFAULT_IMPLICIT_IMPORTS = List.of(
            "kotlin.*",
            "kotlin.annotation.*",
            "kotlin.collections.*",
            "kotlin.comparisons.*",
            "kotlin.io.*",
            "kotlin.ranges.*",
            "kotlin.sequences.*",
            "kotlin.text.*",
            "kotlin.jvm.*",
            "java.lang.*"
    );

    private static final List<String> KOTLIN_KEYWORDS = List.of(
            "package", "import", "class", "interface", "object", "fun", "val", "var",
            "if", "else", "when", "for", "while", "do", "return", "true", "false", "null"
    );
}
