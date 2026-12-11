package dev.kblang.kotlin;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiErrorElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiRecursiveElementWalkingVisitor;
import com.intellij.psi.util.PsiTreeUtil;
import dev.kblang.api.KotlinDslScriptInfo;
import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.SharedDocumentStore;
import dev.kblang.api.rpc.ResolveJarEntryResult;
import dev.kblang.kotlin.k2.K2AnalysisFacade;
import dev.kblang.kotlin.k2.K2DefinitionResult;
import dev.kblang.kotlin.k2.K2Diagnostic;
import dev.kblang.kotlin.k2.K2HoverInfo;
import dev.kblang.kotlin.k2.K2InlayHint;
import dev.kblang.kotlin.k2.K2ResolvedSymbol;
import dev.kblang.kotlin.k2.K2ScopeCandidate;
import dev.kblang.kotlin.k2.K2SemanticToken;
import dev.kblang.kotlin.k2.K2SignatureHelp;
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
import org.jetbrains.kotlin.analyzer.AnalysisResult;
import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys;
import org.jetbrains.kotlin.cli.common.CLIConfigurationKeysKt;
import org.jetbrains.kotlin.cli.common.config.ContentRootsKt;
import org.jetbrains.kotlin.diagnostics.impl.DiagnosticsCollectorImpl;
import org.jetbrains.kotlin.cli.common.messages.MessageCollector;
import org.jetbrains.kotlin.cli.FrontendConfigurationKeysKt;
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles;
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment;
import org.jetbrains.kotlin.cli.jvm.compiler.NoScopeRecordCliBindingTrace;
import org.jetbrains.kotlin.cli.jvm.compiler.TopDownAnalyzerFacadeForJVM;
import org.jetbrains.kotlin.cli.jvm.config.JvmContentRootsKt;
import org.jetbrains.kotlin.config.CommonConfigurationKeys;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.config.JVMConfigurationKeys;
import org.jetbrains.kotlin.config.JvmTarget;
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar;
import org.jetbrains.kotlin.descriptors.CallableDescriptor;
import org.jetbrains.kotlin.descriptors.ClassDescriptor;
import org.jetbrains.kotlin.descriptors.ClassKind;
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor;
import org.jetbrains.kotlin.descriptors.FindClassInModuleKt;
import org.jetbrains.kotlin.descriptors.FunctionDescriptor;
import org.jetbrains.kotlin.descriptors.ModuleDescriptor;
import org.jetbrains.kotlin.descriptors.PackageFragmentDescriptor;
import org.jetbrains.kotlin.descriptors.PackageViewDescriptor;
import org.jetbrains.kotlin.descriptors.PropertyDescriptor;
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor;
import org.jetbrains.kotlin.descriptors.VariableDescriptor;
import org.jetbrains.kotlin.diagnostics.rendering.DefaultErrorMessages;
import org.jetbrains.kotlin.load.kotlin.KotlinJvmBinaryClass;
import org.jetbrains.kotlin.load.kotlin.KotlinJvmBinarySourceElement;
import org.jetbrains.kotlin.name.ClassId;
import org.jetbrains.kotlin.name.FqName;
import org.jetbrains.kotlin.name.Name;
import org.jetbrains.kotlin.psi.KtAnnotationEntry;
import org.jetbrains.kotlin.psi.KtCallExpression;
import org.jetbrains.kotlin.psi.KtClass;
import org.jetbrains.kotlin.psi.KtClassOrObject;
import org.jetbrains.kotlin.psi.KtDeclaration;
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression;
import org.jetbrains.kotlin.psi.KtExpression;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtNameReferenceExpression;
import org.jetbrains.kotlin.psi.KtNamedDeclaration;
import org.jetbrains.kotlin.psi.KtNamedFunction;
import org.jetbrains.kotlin.psi.KtParameter;
import org.jetbrains.kotlin.psi.KtProperty;
import org.jetbrains.kotlin.psi.KtPsiFactory;
import org.jetbrains.kotlin.psi.KtReferenceExpression;
import org.jetbrains.kotlin.psi.KtScript;
import org.jetbrains.kotlin.psi.KtScriptInitializer;
import org.jetbrains.kotlin.psi.KtValueArgument;
import org.jetbrains.kotlin.psi.KtValueArgumentList;
import org.jetbrains.kotlin.renderer.DescriptorRenderer;
import org.jetbrains.kotlin.resolve.BindingContext;
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils;
import org.jetbrains.kotlin.resolve.descriptorUtil.DescriptorUtilsKt;
import org.jetbrains.kotlin.resolve.scopes.MemberScope;
import org.jetbrains.kotlin.scripting.definitions.ScriptDefinition;
import org.jetbrains.kotlin.types.KotlinType;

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

    private static final List<String> GRADLE_IMPLICIT_RECEIVERS = List.of(
            "org.gradle.api.Project",
            "org.gradle.api.artifacts.dsl.DependencyHandler",
            "org.gradle.api.artifacts.dsl.RepositoryHandler",
            "org.gradle.api.tasks.TaskContainer",
            "org.gradle.plugin.use.PluginDependenciesSpec",
            "org.gradle.api.initialization.Settings"
    );

    private static final Map<String, String> GRADLE_DSL_FQNS = Map.ofEntries(
            Map.entry("plugins", "org.gradle.plugin.use.PluginDependenciesSpec"),
            Map.entry("repositories", "org.gradle.api.artifacts.dsl.RepositoryHandler"),
            Map.entry("dependencies", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("tasks", "org.gradle.api.tasks.TaskContainer"),
            Map.entry("java", "org.gradle.api.plugins.JavaPluginExtension"),
            Map.entry("application", "org.gradle.api.plugins.JavaApplication"),
            Map.entry("mavenCentral", "org.gradle.api.artifacts.dsl.RepositoryHandler"),
            Map.entry("google", "org.gradle.api.artifacts.dsl.RepositoryHandler"),
            Map.entry("gradlePluginPortal", "org.gradle.api.artifacts.dsl.RepositoryHandler"),
            Map.entry("mavenLocal", "org.gradle.api.artifacts.dsl.RepositoryHandler"),
            Map.entry("implementation", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("api", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("compileOnly", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("runtimeOnly", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("testImplementation", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("testRuntimeOnly", "org.gradle.api.artifacts.dsl.DependencyHandler"),
            Map.entry("annotationProcessor", "org.gradle.api.artifacts.dsl.DependencyHandler")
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
    private final KotlinGlobalIndex globalIndex = new KotlinGlobalIndex();
    private final KotlinJarSourceResolver jarSourceResolver = new KotlinJarSourceResolver();
    private final GradleKtsScriptManager gradleKtsScriptManager = new GradleKtsScriptManager();
    private final AtomicLong stateRevision = new AtomicLong(1);
    private volatile boolean syncInProgress = false;
    private final Object compileLock = new Object();
    private final Object syntaxEnvironmentLock = new Object();
    private final Object k2FacadeLock = new Object();
    private final Map<String, K2AnalysisFacade> k2Facades = new ConcurrentHashMap<>();
    private final Map<URI, CachedKotlinSnapshot> snapshotCache = new ConcurrentHashMap<>();
    private final Map<String, String> gradleDslOwnerUriCache = new ConcurrentHashMap<>();
    private final Map<Integer, URLClassLoader> semanticClassLoaders = new ConcurrentHashMap<>();
    private final Map<String, Optional<PropertyAccessorNames>> propertyAccessorCache =
            new ConcurrentHashMap<>();
    private Disposable syntaxEnvironmentDisposable;
    private KotlinCoreEnvironment syntaxEnvironment;
    private KtPsiFactory syntaxPsiFactory;

    private record CachedKotlinSnapshot(long revision, URI targetUri, Session session) {
    }

    private record PropertyAccessorNames(String getter, String setter) {
    }

    public KotlinGlobalIndex getGlobalIndex() {
        return globalIndex;
    }

    public void setSharedDocumentStore(SharedDocumentStore sharedDocumentStore) {
        this.sharedDocumentStore = sharedDocumentStore;
    }

    public void trimMemory() {
        clearSnapshotCache();
        clearK2Facades();
        clearSemanticClasspathCaches();
    }

    static List<DeclarationDescriptor> resolveReferenceDescriptorsPublic(
            BindingContext bc,
            KtReferenceExpression ref
    ) {
        if (bc == null || ref == null) {
            return List.of();
        }
        DeclarationDescriptor single = bc.get(BindingContext.REFERENCE_TARGET, ref);
        if (single != null) {
            return List.of(single);
        }
        Collection<? extends DeclarationDescriptor> ambiguous =
                bc.get(BindingContext.AMBIGUOUS_REFERENCE_TARGET, ref);
        if (ambiguous != null && !ambiguous.isEmpty()) {
            return new ArrayList<>(ambiguous);
        }
        return List.of();
    }

    public String getDocumentContent(URI normalizedUri) {
        return readCurrentContent(normalizedUri);
    }

    public Session analyzeSession(URI normalizedUri) {
        return analyze(normalizedUri);
    }

    public void setSyncInProgress(boolean syncInProgress) {
        this.syncInProgress = syncInProgress;
    }

    public boolean isSyncInProgress() {
        return syncInProgress;
    }

    public void updateWorkspace(WorkspaceContext context) {
        if (context != null && context.getWorkspaceId() != null) {
            syncInProgress = false;
            workspaces.put(context.getWorkspaceId(), context);
            stateRevision.incrementAndGet();
            clearSnapshotCache();
            clearK2Facades();
            gradleDslOwnerUriCache.clear();
            clearSemanticClasspathCaches();
            globalIndex.reindexWorkspaceSourcesSync(workspaces.values());
            globalIndex.reindexAsync(workspaces.values());
        }
    }

    public void removeWorkspace(String workspaceId) {
        if (workspaceId != null) {
            workspaces.remove(workspaceId);
            stateRevision.incrementAndGet();
            clearSnapshotCache();
            clearK2Facades();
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
    }

    public void closeDocument(URI uri) {
        URI normalized = normalizeUri(uri);
        String previous = openDocuments.remove(normalized);
        if (previous != null && !previous.equals(readPersistedContent(normalized))) {
            stateRevision.incrementAndGet();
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
            KtPsiFactory psiFactory;
            synchronized (syntaxEnvironmentLock) {
                if (syntaxPsiFactory == null) {
                    syntaxEnvironmentDisposable = Disposer.newDisposable();
                    syntaxEnvironment = createEnvironment(
                            syntaxEnvironmentDisposable, List.of(), List.of(), null, null
                    );
                    syntaxPsiFactory = new KtPsiFactory(syntaxEnvironment.getProject(), false);
                }
                psiFactory = syntaxPsiFactory;
            }
            KtFile parsed = psiFactory.createFile(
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
        long rev = stateRevision.get();
        synchronized (compileLock) {
            CachedKotlinSnapshot exact = snapshotCache.get(normalized);
            if (exact != null && exact.revision() == rev) {
                return true;
            }
            for (CachedKotlinSnapshot snapshot : snapshotCache.values()) {
                if (snapshot.revision() == rev
                        && findTargetFile(snapshot.session(), normalized) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    public void warmAnalysis(URI fileUri) {
        try (Session ignored = analyze(normalizeUri(fileUri))) {
        }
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
        boolean isKts = normalized.toString().endsWith(".kts");
        boolean workspaceReady = !syncInProgress && !workspaces.isEmpty();

        // K2 Analysis API primary path for workspace .kt files
        if (!isKts && workspaceReady) {
            K2AnalysisFacade k2 = getOrCreateK2Facade(normalized);
            if (k2 != null) {
                try {
                    Path filePath = Path.of(normalized).toAbsolutePath().normalize();
                    List<Diagnostic> k2Result = new ArrayList<>(diagnoseSyntax(normalized));
                    String unsaved = unsavedContentIfOpen(normalized, text);
                    for (K2Diagnostic diag : k2.collectDiagnostics(filePath, unsaved)) {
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
                        k2Result.add(lspDiag);
                    }
                    return k2Result;
                } catch (Exception e) {
                    System.err.println("[kb-kotlin-server] K2 diagnose fallback: " + e.getMessage());
                }
            }
        }

        List<Diagnostic> result = new ArrayList<>();

        try (Session session = analyze(normalized)) {
            KtFile target = session.targetFile();
            if (target == null) {
                return List.of();
            }

            // 1. Collect PSI syntax errors (accurate for both .kt and .gradle.kts)
            target.accept(new PsiRecursiveElementWalkingVisitor() {
                @Override
                public void visitErrorElement(PsiErrorElement element) {
                    Range r = offsetRangeToLsp(text, element.getTextRange());
                    result.add(new Diagnostic(r, element.getErrorDescription(), DiagnosticSeverity.Error, "kotlin"));
                    super.visitErrorElement(element);
                }
            });

            // 2. Include compiler semantic diagnostics only when workspace sync is ready and (for .gradle.kts)
            //    a real Gradle ScriptDefinition template was loaded (not the ScriptTemplateWithArgs fallback).
            boolean enableSemantic = workspaceReady && (!isKts
                    || (GradleKtsScriptManager.isGradleKts(normalized)
                            && target.isScript()
                            && session.gradleTemplateBacked()));
            if (enableSemantic) {
                for (org.jetbrains.kotlin.diagnostics.Diagnostic diag : session.bindingContext().getDiagnostics()) {
                    if (!target.equals(diag.getPsiFile())) {
                        continue;
                    }
                    DiagnosticSeverity sev = switch (diag.getSeverity()) {
                        case ERROR -> DiagnosticSeverity.Error;
                        case WARNING -> DiagnosticSeverity.Warning;
                        default -> DiagnosticSeverity.Information;
                    };
                    List<TextRange> ranges = diag.getTextRanges();
                    Range r = ranges.isEmpty()
                            ? new Range(new Position(0, 0), new Position(0, 1))
                            : offsetRangeToLsp(text, ranges.get(0));
                    String renderedMsg = DefaultErrorMessages.render(diag);
                    if (renderedMsg == null || renderedMsg.isBlank()) {
                        renderedMsg = diag.getFactory().getName();
                    }
                    Diagnostic lspDiag = new Diagnostic(r, renderedMsg, sev, "kotlinc");
                    lspDiag.setCode(diag.getFactory().getName());
                    result.add(lspDiag);
                }
            }
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] diagnose failed: " + e.getMessage());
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
        if (normalized.toString().endsWith(".kts")) {
            Optional<DefinitionTarget> gradleDsl = resolveGradleDslDefinitionFast(
                    normalized, text, offset
            );
            if (gradleDsl.isPresent()) {
                return gradleDsl;
            }
        } else {
            Optional<DefinitionTarget> k2Def = resolveDefinitionWithK2(normalized, text, position, offset);
            if (k2Def.isPresent()) {
                return k2Def;
            }
        }

        try (Session session = analyze(normalized)) {
            KtFile target = session.targetFile();
            if (target == null) {
                return Optional.empty();
            }
            int targetOffset = positionToOffset(target.getText(),
                    new Position(position.getLine() + session.lineOffset(), position.getCharacter()));
            if (targetOffset < 0) {
                return Optional.empty();
            }
            PsiElement leaf = target.findElementAt(targetOffset);
            KtReferenceExpression ref = PsiTreeUtil.getParentOfType(leaf, KtReferenceExpression.class, false);
            String refName = ref != null ? ref.getText() : (leaf != null ? leaf.getText() : null);

            List<DeclarationDescriptor> descriptors = resolveReferenceDescriptorsPublic(
                    session.bindingContext(), ref
            );
            DeclarationDescriptor descriptor = descriptors.isEmpty() ? null : descriptors.get(0);

            if (descriptor == null && refName != null && normalized.toString().endsWith(".gradle.kts")) {
                descriptor = resolveGradleDslDescriptor(session.moduleDescriptor(), refName);
            }
            if (descriptor == null) {
                return Optional.empty();
            }
            TextRange originRange = ref != null
                    ? ref.getTextRange()
                    : identifierRangeAt(target.getText(), targetOffset);
            Range lspOriginRange = shiftRange(
                    offsetRangeToLsp(target.getText(), originRange),
                    session.lineOffset()
            );
            if (!isSingleLineRange(lspOriginRange) || !containsPosition(lspOriginRange, position)) {
                return Optional.empty();
            }

            // Case 1: Workspace source declaration
            PsiElement declPsi = DescriptorToSourceUtils.descriptorToDeclaration(descriptor);
            if (declPsi != null && declPsi.getContainingFile() != null) {
                PsiFile declFile = declPsi.getContainingFile();
                Path declPath = session.filePaths().get(declFile);
                if (declPath == null && declFile.getVirtualFile() != null) {
                    declPath = Path.of(declFile.getVirtualFile().getPath());
                }
                if (declPath != null && Files.isRegularFile(declPath)) {
                    String declText = declFile.getText();
                    int declLineOffset = declPath.toUri().equals(normalized)
                            ? session.lineOffset()
                            : 0;
                    Range fullRange = shiftRange(
                            offsetRangeToLsp(declText, declPsi.getTextRange()),
                            declLineOffset
                    );
                    Range selectionRange = shiftRange(
                            offsetRangeToLsp(declText, declarationNameRange(declPsi)),
                            declLineOffset
                    );
                    return Optional.of(new DefinitionTarget(
                            declPath.toUri().toString(),
                            fullRange,
                            selectionRange,
                            lspOriginRange
                    ));
                }
            }
            // Case 2: External JAR / Gradle API / Kotlin stdlib -> kb-jar://
            WorkspaceContext workspace = findWorkspaceForFile(Path.of(normalized)).orElse(null);
            Optional<Location> jarLoc = resolveExternalDescriptorLocation(
                    descriptor, collectClasspath(workspace, normalized)
            );
            return jarLoc.map(location -> new DefinitionTarget(
                    location.getUri(),
                    location.getRange(),
                    location.getRange(),
                    lspOriginRange
            ));
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] goToDefinition failed: " + e.getMessage());
            e.printStackTrace(System.err);
            return Optional.empty();
        }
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

    private static TextRange declarationNameRange(PsiElement declaration) {
        if (declaration instanceof KtNamedDeclaration named && named.getNameIdentifier() != null) {
            return named.getNameIdentifier().getTextRange();
        }
        KtClassOrObject owner = PsiTreeUtil.getParentOfType(declaration, KtClassOrObject.class, false);
        if (owner != null && owner.getNameIdentifier() != null) {
            return owner.getNameIdentifier().getTextRange();
        }
        return declaration.getTextRange();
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
        int classpathKey = classpath.stream()
                .map(file -> file.toPath().toAbsolutePath().normalize().toString())
                .toList()
                .hashCode();
        String cacheKey = classpathKey + "|" + ownerFqn + "|" + propertyName;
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
                    if (Modifier.isStatic(method.getModifiers()) || method.isSynthetic() || method.isBridge()) {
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

        if (!normalized.toString().endsWith(".kts")) {
            Hover k2Hover = hoverWithK2(normalized, text, position, offset);
            if (k2Hover != null) {
                return k2Hover;
            }
        }

        try (Session session = analyze(normalized)) {
            KtFile target = session.targetFile();
            if (target == null) {
                return null;
            }
            int targetOffset = positionToOffset(target.getText(),
                    new Position(position.getLine() + session.lineOffset(), position.getCharacter()));
            if (targetOffset < 0) {
                return null;
            }
            PsiElement leaf = target.findElementAt(targetOffset);
            KtReferenceExpression ref = PsiTreeUtil.getParentOfType(leaf, KtReferenceExpression.class, false);
            List<DeclarationDescriptor> descriptors = resolveReferenceDescriptorsPublic(
                    session.bindingContext(), ref
            );

            if (descriptors.isEmpty() && leaf != null && normalized.toString().endsWith(".gradle.kts")) {
                DeclarationDescriptor dsl = resolveGradleDslDescriptor(session.moduleDescriptor(), leaf.getText());
                if (dsl != null) descriptors = List.of(dsl);
            }
            KtNamedDeclaration decl = null;
            if (descriptors.isEmpty()) {
                KtNamedDeclaration candidate = PsiTreeUtil.getParentOfType(leaf, KtNamedDeclaration.class, false);
                if (candidate != null
                        && candidate.getNameIdentifier() != null
                        && candidate.getNameIdentifier().getTextRange().containsOffset(targetOffset)) {
                    decl = candidate;
                    DeclarationDescriptor d = session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, decl);
                    if (d != null) descriptors = List.of(d);
                }
            }
            if (descriptors.isEmpty()) {
                return null;
            }

            TextRange hoverTextRange = ref != null
                    ? ref.getTextRange()
                    : (decl != null && decl.getNameIdentifier() != null
                            ? decl.getNameIdentifier().getTextRange()
                            : identifierRangeAt(target.getText(), targetOffset));
            Range hoverRange = shiftRange(
                    offsetRangeToLsp(target.getText(), hoverTextRange),
                    session.lineOffset()
            );
            if (!isSingleLineRange(hoverRange) || !containsPosition(hoverRange, position)) {
                return null;
            }

            StringBuilder rendered = new StringBuilder();
            int limit = Math.min(descriptors.size(), 6);
            for (int i = 0; i < limit; i++) {
                if (i > 0) rendered.append("\n");
                rendered.append(DescriptorRenderer.SHORT_NAMES_IN_TYPES.render(descriptors.get(i)));
            }
            if (descriptors.size() > limit) {
                rendered.append("\n// ... and ").append(descriptors.size() - limit).append(" more overloads");
            }
            return new Hover(new MarkupContent(MarkupKind.MARKDOWN, "```kotlin\n" + rendered + "\n```"), hoverRange);
        } catch (Exception e) {
            return null;
        }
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

        // Context 1: `val ` or `var ` declaration name position (before `:` or `=`)
        if (isValVarNamePosition(before)) {
            return suggestKotlinVarNames(lowerPrefix);
        }

        // Context 2: `@` annotation completion
        int atIdx = findAnnotationAtIndex(before);
        if (atIdx >= 0) {
            String annoPrefix = before.substring(atIdx + 1);
            return completeAnnotations(annoPrefix, text, currentPkg, existingImports);
        }

        // Context 3: `import ` line (qualified package / class / top-level function / static member completion)
        if (before.stripLeading().startsWith("import ")) {
            return completeImportLine(normalized, before, prefix, lowerPrefix, text, currentPkg, existingImports);
        }

        // Context 4: Type position after `:` (e.g. `val x: `, `fun f(a: `, `class Foo : `)
        if (isTypeAnnotationPosition(before)) {
            return completeTypes(prefix, lowerPrefix, text, currentPkg, existingImports);
        }

        List<CompletionItem> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        // K2 Analysis API primary path for workspace .kt dot-member and scope completion
        if (!normalized.toString().endsWith(".kts")) {
            K2AnalysisFacade k2 = getOrCreateK2Facade(normalized);
            if (k2 != null) {
                try {
                    Path filePath = Path.of(normalized).toAbsolutePath().normalize();
                    int rawOffset = positionToOffset(text, position);
                    int dotIdx = before.lastIndexOf('.');
                    if (dotIdx > 0 && rawOffset >= 0) {
                        for (K2ScopeCandidate c : k2.collectMemberCandidates(filePath, text, rawOffset, prefix)) {
                            if (seen.add("K2M:" + c.name())) {
                                items.add(toCompletionItem(c));
                            }
                        }
                        items.addAll(KotlinPostfixProvider.provide(line, position.getLine(), dotIdx, prefix));
                        if (!items.isEmpty()) {
                            return items;
                        }
                    } else if (rawOffset >= 0) {
                        for (K2ScopeCandidate c : k2.collectScopeCandidates(filePath, text, rawOffset, prefix)) {
                            if (seen.add("L:" + c.name())) {
                                items.add(toCompletionItem(c));
                            }
                        }
                    }
                } catch (Exception e) {
                    System.err.println("[kb-kotlin-server] K2 complete fallback: " + e.getMessage());
                }
            }
        }

        try (Session session = analyze(normalized)) {
            KtFile target = session.targetFile();
            if (target != null) {
                int offset = positionToOffset(target.getText(),
                        new Position(position.getLine() + session.lineOffset(), position.getCharacter()));
                PsiElement leaf = offset > 0 ? target.findElementAt(Math.max(0, offset - 1)) : null;

                // Context 5: Dot-qualified member completion + IDEA postfix completion via BindingContext
                int dotIdx = before.lastIndexOf('.');
                if (dotIdx > 0) {
                    KtDotQualifiedExpression dotExpr = PsiTreeUtil.getParentOfType(leaf, KtDotQualifiedExpression.class, false);
                    if (dotExpr != null && dotExpr.getReceiverExpression() != null) {
                        KotlinType receiverType = session.bindingContext().getType(dotExpr.getReceiverExpression());
                        if (receiverType != null) {
                            addMemberScopeCompletions(receiverType.getMemberScope(), lowerPrefix, seen, items);
                        }
                    }
                    items.addAll(KotlinPostfixProvider.provide(line, position.getLine(), dotIdx, prefix));
                    if (!items.isEmpty()) {
                        return items;
                    }
                }

                // Local declarations in current file
                target.accept(new PsiRecursiveElementWalkingVisitor() {
                    @Override
                    public void visitElement(PsiElement element) {
                        if (element instanceof KtNamedDeclaration nd && nd.getName() != null) {
                            String n = nd.getName();
                            if (!n.startsWith("__kb") && !n.startsWith("<") && matches(n, lowerPrefix) && seen.add("L:" + n)) {
                                CompletionItem item = new CompletionItem(n);
                                item.setKind(nd instanceof KtClassOrObject
                                        ? CompletionItemKind.Class
                                        : (nd instanceof KtNamedFunction ? CompletionItemKind.Function : CompletionItemKind.Variable));
                                items.add(item);
                            }
                        }
                        super.visitElement(element);
                    }
                });
            }

            // Gradle KTS implicit receiver members from real gradle-api JAR
            if (normalized.toString().endsWith(".gradle.kts")) {
                boolean isSettings = normalized.getPath() != null
                        && normalized.getPath().endsWith("settings.gradle.kts");
                List<String> receivers = isSettings
                        ? List.of("org.gradle.api.initialization.Settings", "org.gradle.api.initialization.ProjectDescriptor")
                        : List.of("org.gradle.api.Project",
                                "org.gradle.api.artifacts.dsl.DependencyHandler",
                                "org.gradle.api.artifacts.dsl.RepositoryHandler",
                                "org.gradle.api.tasks.TaskContainer",
                                "org.gradle.plugin.use.PluginDependenciesSpec");
                for (String fqn : receivers) {
                    ClassDescriptor cd = FindClassInModuleKt.findClassAcrossModuleDependencies(
                            session.moduleDescriptor(), ClassId.topLevel(new FqName(fqn)));
                    if (cd != null) {
                        addMemberScopeCompletions(cd.getUnsubstitutedMemberScope(), lowerPrefix, seen, items);
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] complete failed: " + e.getMessage());
        }

        // Global classes & top-level functions with auto-import when typing an identifier prefix
        if (!prefix.isEmpty()) {
            for (CompletionItem ci : completeGlobalTypes(prefix, text, currentPkg, existingImports, true)) {
                if (seen.add("G:" + ci.getDetail())) {
                    items.add(ci);
                }
            }
            for (KotlinGlobalIndex.ClassEntry e : globalIndex.searchTopLevelByPrefix(prefix, currentPkg, 20)) {
                if (seen.add("TF:" + e.fqn())) {
                    CompletionItem ci = new CompletionItem(e.simpleName());
                    ci.setKind(CompletionItemKind.Function);
                    ci.setDetail(e.fqn());
                    ci.setFilterText(e.simpleName());
                    if (needsImport(e.packageName(), e.fqn(), currentPkg, existingImports)) {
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

        if (!normalized.toString().endsWith(".kts")) {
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
                    System.err.println("[kb-kotlin-server] K2 signatureHelp fallback: " + e.getMessage());
                }
            }
        }

        try (Session session = analyze(normalized)) {
            KtFile target = session.targetFile();
            if (target == null) {
                return new SignatureHelp(List.of(), 0, 0);
            }
            int targetOffset = positionToOffset(target.getText(),
                    new Position(position.getLine() + session.lineOffset(), position.getCharacter()));
            if (targetOffset < 0) {
                return new SignatureHelp(List.of(), 0, 0);
            }
            PsiElement leaf = target.findElementAt(Math.max(0, targetOffset - 1));
            KtCallExpression call = PsiTreeUtil.getParentOfType(leaf, KtCallExpression.class, false);
            if (call == null) {
                return new SignatureHelp(List.of(), 0, 0);
            }

            KtExpression callee = call.getCalleeExpression();
            DeclarationDescriptor desc = callee instanceof KtReferenceExpression ref
                    ? session.bindingContext().get(BindingContext.REFERENCE_TARGET, ref)
                    : null;
            if (!(desc instanceof FunctionDescriptor fn)) {
                return new SignatureHelp(List.of(), 0, 0);
            }

            int activeParam = 0;
            KtValueArgumentList argList = call.getValueArgumentList();
            if (argList != null) {
                for (KtValueArgument arg : argList.getArguments()) {
                    if (arg.getTextRange().getEndOffset() < targetOffset) {
                        activeParam++;
                    }
                }
            }

            List<ParameterInformation> pInfos = new ArrayList<>();
            StringBuilder sb = new StringBuilder(fn.getName().asString()).append("(");
            List<ValueParameterDescriptor> params = fn.getValueParameters();
            for (int i = 0; i < params.size(); i++) {
                if (i > 0) sb.append(", ");
                ValueParameterDescriptor p = params.get(i);
                String pText = p.getName().asString() + ": "
                        + DescriptorRenderer.SHORT_NAMES_IN_TYPES.renderType(p.getType());
                sb.append(pText);
                pInfos.add(new ParameterInformation(pText));
            }
            sb.append(")");

            SignatureInformation sig = new SignatureInformation(sb.toString());
            sig.setParameters(pInfos);
            return new SignatureHelp(List.of(sig), 0, Math.min(activeParam, Math.max(0, params.size() - 1)));
        } catch (Exception e) {
            return new SignatureHelp(List.of(), 0, 0);
        }
    }

    public List<Either<SymbolInformation, DocumentSymbol>> documentSymbols(URI fileUri) {
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        if (text == null) {
            return List.of();
        }
        Disposable disposable = Disposer.newDisposable();
        try {
            KotlinCoreEnvironment env = createEnvironment(disposable, List.of(), List.of(), null, null);
            KtFile ktFile = new KtPsiFactory(env.getProject(), false)
                    .createFile(Path.of(normalized).getFileName().toString(), text);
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
        } finally {
            Disposer.dispose(disposable);
        }
    }

    private record Tok(int line, int col, int len, int type, int mods) {
    }

    public SemanticTokens semanticTokensFull(URI fileUri) {
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        if (text == null) {
            return new SemanticTokens(List.of());
        }

        List<Tok> tokens = new ArrayList<>();
        boolean handledByK2 = false;

        if (!normalized.toString().endsWith(".kts")) {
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
                    handledByK2 = true;
                } catch (Exception e) {
                    System.err.println("[kb-kotlin-server] K2 semanticTokens fallback: " + e.getMessage());
                    tokens.clear();
                }
            }
        }

        if (!handledByK2) try (Session session = analyze(normalized)) {
            KtFile target = session.targetFile();
            if (target == null) {
                return new SemanticTokens(List.of());
            }
            BindingContext bc = session.bindingContext();
            String wrappedText = target.getText();
            int lineOffset = session.lineOffset();
            target.accept(new PsiRecursiveElementWalkingVisitor() {
                @Override
                public void visitElement(PsiElement element) {
                    if (element instanceof KtAnnotationEntry ae && ae.getCalleeExpression() != null) {
                        addTokShifted(tokens, wrappedText, lineOffset, ae.getCalleeExpression().getTextRange(), 10, 0);
                    } else if (element instanceof KtClassOrObject co && co.getNameIdentifier() != null) {
                        int kind = 1;
                        if (co instanceof KtClass kc) {
                            if (kc.isInterface()) kind = 2;
                            else if (kc.isEnum()) kind = 3;
                        }
                        addTokShifted(tokens, wrappedText, lineOffset, co.getNameIdentifier().getTextRange(), kind, 1);
                    } else if (element instanceof KtNamedFunction fn && fn.getNameIdentifier() != null) {
                        int mods = fn.isTopLevel() ? (1 | 2) : 1;
                        addTokShifted(tokens, wrappedText, lineOffset, fn.getNameIdentifier().getTextRange(), 5, mods);
                    } else if (element instanceof KtProperty prop && prop.getNameIdentifier() != null) {
                        int mods = 1 | (prop.isVar() ? 0 : 4) | (prop.isTopLevel() ? 2 : 0);
                        addTokShifted(tokens, wrappedText, lineOffset, prop.getNameIdentifier().getTextRange(), 6, mods);
                    } else if (element instanceof KtParameter param && param.getNameIdentifier() != null) {
                        addTokShifted(tokens, wrappedText, lineOffset, param.getNameIdentifier().getTextRange(), 8, 1);
                    } else if (element instanceof KtNameReferenceExpression ref) {
                        List<DeclarationDescriptor> descs = resolveReferenceDescriptorsPublic(bc, ref);
                        DeclarationDescriptor desc = descs.isEmpty() ? null : descs.get(0);
                        if (desc instanceof PackageViewDescriptor || desc instanceof PackageFragmentDescriptor) {
                            addTokShifted(tokens, wrappedText, lineOffset, ref.getTextRange(), 0, 0);
                        } else if (desc instanceof ClassDescriptor cd) {
                            int kind = switch (cd.getKind()) {
                                case INTERFACE -> 2;
                                case ENUM_CLASS -> 3;
                                case ENUM_ENTRY -> 9;
                                case ANNOTATION_CLASS -> 10;
                                default -> 1;
                            };
                            addTokShifted(tokens, wrappedText, lineOffset, ref.getTextRange(), kind, 0);
                        } else if (desc instanceof FunctionDescriptor fn) {
                            int mods = fn.getContainingDeclaration() instanceof PackageFragmentDescriptor ? 2 : 0;
                            addTokShifted(tokens, wrappedText, lineOffset, ref.getTextRange(), 5, mods);
                        } else if (desc instanceof PropertyDescriptor pd) {
                            int mods = (pd.isVar() ? 0 : 4)
                                    | (pd.getContainingDeclaration() instanceof PackageFragmentDescriptor ? 2 : 0);
                            addTokShifted(tokens, wrappedText, lineOffset, ref.getTextRange(), 6, mods);
                        } else if (desc instanceof ValueParameterDescriptor) {
                            addTokShifted(tokens, wrappedText, lineOffset, ref.getTextRange(), 8, 0);
                        } else if (desc instanceof VariableDescriptor vd) {
                            addTokShifted(tokens, wrappedText, lineOffset, ref.getTextRange(), 7, vd.isVar() ? 0 : 4);
                        }
                    }
                    super.visitElement(element);
                }
            });
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] semanticTokens failed: " + e.getMessage());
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
        return new SemanticTokens(data);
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
        String[] lines = text.split("\n", -1);
        int last = Math.max(0, lines.length - 1);
        return List.of(new TextEdit(new Range(new Position(0, 0), new Position(last, lines[last].length())), formatted));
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
        try (Session session = analyze(normalized)) {
            KtFile target = session.targetFile();
            if (target == null) {
                return List.of();
            }
            int targetOffset = positionToOffset(target.getText(),
                    new Position(position.getLine() + session.lineOffset(), position.getCharacter()));
            if (targetOffset < 0) {
                return List.of();
            }
            PsiElement leaf = target.findElementAt(targetOffset);
            KtReferenceExpression ref = PsiTreeUtil.getParentOfType(leaf, KtReferenceExpression.class, false);
            List<DeclarationDescriptor> targetDescs = resolveReferenceDescriptorsPublic(
                    session.bindingContext(), ref
            );
            if (targetDescs.isEmpty()) {
                KtNamedDeclaration decl = PsiTreeUtil.getParentOfType(leaf, KtNamedDeclaration.class, false);
                if (decl != null) {
                    DeclarationDescriptor d = session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, decl);
                    if (d != null) targetDescs = List.of(d);
                }
            }
            if (targetDescs.isEmpty()) {
                return List.of();
            }

            Set<DeclarationDescriptor> finalTargets = new LinkedHashSet<>();
            for (DeclarationDescriptor td : targetDescs) {
                finalTargets.add(td.getOriginal());
            }
            List<Location> locs = new ArrayList<>();
            for (KtFile file : session.ktFiles()) {
                String fText = file.getText();
                String fUri = uriForPsiFile(session, file, normalized);
                file.accept(new PsiRecursiveElementWalkingVisitor() {
                    @Override
                    public void visitElement(PsiElement element) {
                        if (element instanceof KtReferenceExpression r) {
                            for (DeclarationDescriptor d : resolveReferenceDescriptorsPublic(session.bindingContext(), r)) {
                                if (finalTargets.contains(d.getOriginal())) {
                                    locs.add(new Location(fUri, offsetRangeToLsp(fText, r.getTextRange())));
                                    break;
                                }
                            }
                        } else if (includeDeclaration && element instanceof KtNamedDeclaration nd && nd.getNameIdentifier() != null) {
                            DeclarationDescriptor d = session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, nd);
                            if (d != null && finalTargets.contains(d.getOriginal())) {
                                locs.add(new Location(fUri, offsetRangeToLsp(fText, nd.getNameIdentifier().getTextRange())));
                            }
                        }
                        super.visitElement(element);
                    }
                });
            }
            return locs;
        } catch (Exception e) {
            return List.of();
        }
    }

    public List<Location> implementation(URI fileUri, Position position) {
        URI normalized = normalizeUri(fileUri);
        try (Session session = analyze(normalized)) {
            KtFile target = session.targetFile();
            if (target == null) return List.of();
            int offset = positionToOffset(target.getText(),
                    new Position(position.getLine() + session.lineOffset(), position.getCharacter()));
            if (offset < 0) return List.of();
            PsiElement leaf = target.findElementAt(offset);
            KtNamedDeclaration decl = PsiTreeUtil.getParentOfType(leaf, KtNamedDeclaration.class, false);
            KtReferenceExpression ref = PsiTreeUtil.getParentOfType(leaf, KtReferenceExpression.class, false);
            List<DeclarationDescriptor> refDescs = resolveReferenceDescriptorsPublic(session.bindingContext(), ref);
            DeclarationDescriptor targetDesc = !refDescs.isEmpty()
                    ? refDescs.get(0)
                    : (decl != null ? session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, decl) : null);
            if (targetDesc instanceof ClassDescriptor targetClass) {
                List<Location> locs = new ArrayList<>();
                for (KtFile file : session.ktFiles()) {
                    String fText = file.getText();
                    String fUri = uriForPsiFile(session, file, normalized);
                    file.accept(new PsiRecursiveElementWalkingVisitor() {
                        @Override
                        public void visitElement(PsiElement element) {
                            if (element instanceof KtClassOrObject co && co.getNameIdentifier() != null) {
                                DeclarationDescriptor d = session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, co);
                                if (d instanceof ClassDescriptor cd && !cd.equals(targetClass)
                                        && org.jetbrains.kotlin.resolve.DescriptorUtils.isSubclass(cd, targetClass)) {
                                    locs.add(new Location(fUri, offsetRangeToLsp(fText, co.getNameIdentifier().getTextRange())));
                                }
                            }
                            super.visitElement(element);
                        }
                    });
                }
                return locs;
            }
            if (targetDesc instanceof FunctionDescriptor targetFn) {
                DeclarationDescriptor origTarget = targetFn.getOriginal();
                List<Location> locs = new ArrayList<>();
                for (KtFile file : session.ktFiles()) {
                    String fText = file.getText();
                    String fUri = uriForPsiFile(session, file, normalized);
                    file.accept(new PsiRecursiveElementWalkingVisitor() {
                        @Override
                        public void visitElement(PsiElement element) {
                            if (element instanceof KtNamedFunction fn && fn.getNameIdentifier() != null) {
                                DeclarationDescriptor d = session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, fn);
                                if (d instanceof FunctionDescriptor candFn && !candFn.getOriginal().equals(origTarget)) {
                                    boolean overrides = candFn.getOverriddenDescriptors().stream()
                                            .anyMatch(ov -> ov.getOriginal().equals(origTarget));
                                    if (overrides) {
                                        locs.add(new Location(fUri, offsetRangeToLsp(fText, fn.getNameIdentifier().getTextRange())));
                                    }
                                }
                            }
                            super.visitElement(element);
                        }
                    });
                }
                return locs;
            }
            return List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    public Range prepareRename(URI fileUri, Position position) {
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        if (text == null) return null;
        int offset = positionToOffset(text, position);
        if (offset < 0) return null;
        try (Session session = analyze(normalized)) {
            KtFile target = session.targetFile();
            if (target == null) return null;
            int tOff = positionToOffset(target.getText(),
                    new Position(position.getLine() + session.lineOffset(), position.getCharacter()));
            if (tOff < 0) return null;
            PsiElement leaf = target.findElementAt(tOff);
            KtReferenceExpression ref = PsiTreeUtil.getParentOfType(leaf, KtReferenceExpression.class, false);
            if (ref != null) {
                Range r = offsetRangeToLsp(target.getText(), ref.getTextRange());
                return new Range(
                        new Position(r.getStart().getLine() - session.lineOffset(), r.getStart().getCharacter()),
                        new Position(r.getEnd().getLine() - session.lineOffset(), r.getEnd().getCharacter()));
            }
            KtNamedDeclaration decl = PsiTreeUtil.getParentOfType(leaf, KtNamedDeclaration.class, false);
            if (decl != null && decl.getNameIdentifier() != null) {
                Range r = offsetRangeToLsp(target.getText(), decl.getNameIdentifier().getTextRange());
                return new Range(
                        new Position(r.getStart().getLine() - session.lineOffset(), r.getStart().getCharacter()),
                        new Position(r.getEnd().getLine() - session.lineOffset(), r.getEnd().getCharacter()));
            }
            return null;
        } catch (Exception e) {
            return null;
        }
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
        List<TextEdit> full = format(fileUri, options);
        if (full.isEmpty()) return full;
        String formatted = full.get(0).getNewText();
        String[] origLines = text.replace("\r\n", "\n").split("\n", -1);
        String[] fmtLines = formatted.split("\n", -1);
        int s = Math.max(0, range.getStart().getLine());
        int e = Math.min(Math.min(origLines.length - 1, fmtLines.length - 1), range.getEnd().getLine());
        if (s > e) return List.of();
        StringBuilder sb = new StringBuilder();
        for (int i = s; i <= e; i++) {
            if (i > s) sb.append("\n");
            sb.append(fmtLines[i]);
        }
        return List.of(new TextEdit(new Range(new Position(s, 0), new Position(e, origLines[e].length())), sb.toString()));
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

    // --- Internals ---

    private Session analyze(URI targetUri) {
        long rev = stateRevision.get();
        CachedKotlinSnapshot snap = snapshotCache.get(targetUri);
        if (snap != null && snap.revision() == rev) {
            return snap.session();
        }
        synchronized (compileLock) {
            rev = stateRevision.get();
            snap = snapshotCache.get(targetUri);
            if (snap != null && snap.revision() == rev) {
                return snap.session();
            }
            Session reusable = findReusableSession(targetUri, rev);
            if (reusable != null) {
                return reusable;
            }
            Session fresh = analyzeFresh(targetUri);
            CachedKotlinSnapshot prev = snapshotCache.put(
                    targetUri, new CachedKotlinSnapshot(rev, targetUri, fresh)
            );
            if (prev != null) {
                Disposer.dispose(prev.session().disposable());
            }
            if (snapshotCache.size() > 8) {
                for (Map.Entry<URI, CachedKotlinSnapshot> entry : snapshotCache.entrySet()) {
                    if (!entry.getKey().equals(targetUri)
                            && snapshotCache.remove(entry.getKey(), entry.getValue())) {
                        Disposer.dispose(entry.getValue().session().disposable());
                        break;
                    }
                }
            }
            return fresh;
        }
    }

    private void clearK2Facades() {
        synchronized (k2FacadeLock) {
            for (K2AnalysisFacade facade : k2Facades.values()) {
                try {
                    facade.close();
                } catch (Exception ignored) {
                }
            }
            k2Facades.clear();
        }
    }

    Optional<List<K2InlayHint>> collectK2InlayHints(URI normalizedUri) {
        if (normalizedUri == null || normalizedUri.toString().endsWith(".kts")) {
            return Optional.empty();
        }
        K2AnalysisFacade k2 = getOrCreateK2Facade(normalizedUri);
        if (k2 == null) {
            return Optional.empty();
        }
        String text = readCurrentContent(normalizedUri);
        if (text == null) {
            return Optional.empty();
        }
        try {
            Path filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
            return Optional.of(k2.collectInlayHints(filePath, unsavedContentIfOpen(normalizedUri, text)));
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] K2 inlayHints fallback: " + e.getMessage());
            return Optional.empty();
        }
    }

    private K2AnalysisFacade getOrCreateK2Facade(URI normalizedUri) {
        if (normalizedUri == null || !"file".equalsIgnoreCase(normalizedUri.getScheme())) {
            return null;
        }
        String raw = normalizedUri.toString();
        if (!raw.endsWith(".kt")) {
            return null;
        }
        Path filePath;
        try {
            filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
        WorkspaceContext ws = findWorkspaceForFile(filePath).orElse(null);
        if (ws == null || ws.getWorkspaceId() == null) {
            return null;
        }
        K2AnalysisFacade facade = k2Facades.get(ws.getWorkspaceId());
        if (facade == null) {
            synchronized (k2FacadeLock) {
                facade = k2Facades.get(ws.getWorkspaceId());
                if (facade == null) {
                    try {
                        Path jdkHome = Path.of(System.getProperty("java.home"));
                        File stdlib = locateBundledKotlinStdlib();
                        List<Path> extraStdlib = (stdlib != null && stdlib.exists())
                                ? List.of(stdlib.toPath())
                                : List.of();
                        K2WorkspaceSpec spec = K2WorkspaceSpecBuilder.fromWorkspaceContext(
                                ws, jdkHome, extraStdlib, false
                        );
                        if (spec.modules().isEmpty()) {
                            return null;
                        }
                        facade = K2AnalysisFacade.create(spec);
                        k2Facades.put(ws.getWorkspaceId(), facade);
                    } catch (Exception e) {
                        System.err.println("[kb-kotlin-server] K2AnalysisFacade init failed: " + e.getMessage());
                        return null;
                    }
                }
            }
        }
        return facade.getIndexedKotlinFiles().contains(filePath) ? facade : null;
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
                    .filter(s -> s.targetFile() != null && Files.isRegularFile(s.targetFile()))
                    .findFirst()
                    .orElse(def.symbols().get(0));

            if (chosen.targetFile() != null && Files.isRegularFile(chosen.targetFile())) {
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
                Range zero = new Range(new Position(0, 0), new Position(0, 0));
                return Optional.of(new DefinitionTarget(
                        chosen.jarEntryUri(),
                        zero,
                        zero,
                        lspOriginRange
                ));
            }
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] K2 definition fallback: " + e.getMessage());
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
            System.err.println("[kb-kotlin-server] K2 hover fallback: " + e.getMessage());
            return null;
        }
    }

    private static CompletionItem toCompletionItem(K2ScopeCandidate c) {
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
        return item;
    }

    private void clearSnapshotCache() {
        synchronized (compileLock) {
            for (CachedKotlinSnapshot snapshot : snapshotCache.values()) {
                Disposer.dispose(snapshot.session().disposable());
            }
            snapshotCache.clear();
        }
    }

    private Session findReusableSession(URI targetUri, long revision) {
        for (CachedKotlinSnapshot snapshot : snapshotCache.values()) {
            if (snapshot.revision() != revision) {
                continue;
            }
            KtFile target = findTargetFile(snapshot.session(), targetUri);
            if (target == null) {
                continue;
            }
            return new Session(
                    snapshot.session().disposable(),
                    snapshot.session().bindingContext(),
                    snapshot.session().moduleDescriptor(),
                    snapshot.session().ktFiles(),
                    target,
                    0,
                    snapshot.session().filePaths(),
                    snapshot.session().gradleTemplateBacked()
            );
        }
        return null;
    }

    private static KtFile findTargetFile(Session session, URI targetUri) {
        if (targetUri.toString().endsWith(".kts")) {
            return null;
        }
        for (Map.Entry<PsiFile, Path> entry : session.filePaths().entrySet()) {
            if (entry.getValue().toUri().normalize().equals(targetUri)
                    && entry.getKey() instanceof KtFile ktFile) {
                return ktFile;
            }
        }
        return null;
    }

    private Session analyzeFresh(URI targetUri) {
        Disposable disposable = Disposer.newDisposable();
        WorkspaceContext ws = findWorkspaceForFile(Path.of(targetUri)).orElse(null);

        boolean isGradleKts = GradleKtsScriptManager.isGradleKts(targetUri);
        KotlinDslScriptInfo scriptInfo = isGradleKts
                ? GradleKtsScriptManager.findScriptInfo(ws, targetUri)
                : null;
        List<File> classpath = collectClasspath(ws, targetUri);
        GradleKtsScriptManager.ResolvedScriptDef resolvedScript = isGradleKts
                ? gradleKtsScriptManager.resolveDefinition(
                        targetUri,
                        classpath,
                        scriptInfo != null ? scriptInfo.getImplicitImports() : List.of()
                )
                : null;
        ScriptDefinition scriptDef = resolvedScript != null ? resolvedScript.definition() : null;
        boolean gradleTemplateBacked = resolvedScript != null && resolvedScript.gradleBacked();

        List<Path> sourceFiles = isGradleKts
                ? List.of(Path.of(targetUri).toAbsolutePath().normalize())
                : collectSourceFiles(ws, targetUri);
        List<File> javaSourceRoots = isGradleKts
                ? List.of()
                : collectJavaSourceRoots(ws, targetUri);

        KotlinCoreEnvironment env = createEnvironment(
                disposable,
                classpath,
                sourceFiles.stream().map(Path::toString).toList(),
                javaSourceRoots,
                ws != null ? ws.getTargetJavaVersion() : null,
                scriptDef
        );

        KtPsiFactory psiFactory = new KtPsiFactory(env.getProject(), false);
        List<KtFile> ktFiles = new ArrayList<>();
        Map<PsiFile, Path> filePaths = new LinkedHashMap<>();
        KtFile targetKtFile = null;

        for (Path p : sourceFiles) {
            URI u = normalizeUri(p.toUri());
            String content = readCurrentContent(u);
            if (content == null) {
                continue;
            }
            boolean isTarget = u.equals(targetUri);
            KtFile f = psiFactory.createPhysicalFile(p.getFileName().toString(), content);
            if (isTarget) {
                targetKtFile = f;
            }
            ktFiles.add(f);
            filePaths.put(f, p);
        }

        if (targetKtFile == null) {
            String content = readCurrentContent(targetUri);
            if (content != null) {
                Path targetPath = Path.of(targetUri).toAbsolutePath().normalize();
                targetKtFile = psiFactory.createPhysicalFile(targetPath.getFileName().toString(), content);
                ktFiles.add(targetKtFile);
                filePaths.put(targetKtFile, targetPath);
            }
        }

        AnalysisResult result = TopDownAnalyzerFacadeForJVM.analyzeFilesWithJavaIntegration(
                env.getProject(),
                ktFiles,
                new NoScopeRecordCliBindingTrace(env.getProject()),
                env.getConfiguration(),
                env::createPackagePartProvider
        );

        return new Session(disposable, result.getBindingContext(), result.getModuleDescriptor(),
                ktFiles, targetKtFile, 0, filePaths, gradleTemplateBacked);
    }

    private static String uriForPsiFile(Session session, PsiFile file, URI fallbackUri) {
        Path path = session.filePaths().get(file);
        if (path == null && file.getVirtualFile() != null) {
            path = Path.of(file.getVirtualFile().getPath());
        }
        return path != null ? path.toUri().toString() : fallbackUri.toString();
    }

    private static KotlinCoreEnvironment createEnvironment(
            Disposable disposable,
            List<File> classpath,
            List<String> sourceRoots,
            String targetJavaVersion,
            ScriptDefinition scriptDef
    ) {
        return createEnvironment(disposable, classpath, sourceRoots, List.of(), targetJavaVersion, scriptDef);
    }

    private static KotlinCoreEnvironment createEnvironment(
            Disposable disposable,
            List<File> classpath,
            List<String> sourceRoots,
            List<File> javaSourceRoots,
            String targetJavaVersion,
            ScriptDefinition scriptDef
    ) {
        CompilerConfiguration config = new CompilerConfiguration();
        config.put(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.Companion.getNONE());
        CLIConfigurationKeysKt.setDiagnosticsCollector(config, new DiagnosticsCollectorImpl());
        FrontendConfigurationKeysKt.setExtensionsStorage(
                config, new CompilerPluginRegistrar.ExtensionStorage()
        );
        config.put(CommonConfigurationKeys.MODULE_NAME, "kb-kotlin-module");
        JvmTarget jvmTarget = targetJavaVersion != null && !targetJavaVersion.isBlank()
                ? JvmTarget.fromString(targetJavaVersion)
                : JvmTarget.JVM_17;
        config.put(
                JVMConfigurationKeys.JVM_TARGET,
                jvmTarget != null ? jvmTarget : JvmTarget.JVM_17
        );
        config.put(JVMConfigurationKeys.JDK_HOME, new File(System.getProperty("java.home")));
        if (!classpath.isEmpty()) {
            JvmContentRootsKt.addJvmClasspathRoots(config, classpath);
        }
        if (!sourceRoots.isEmpty()) {
            ContentRootsKt.addKotlinSourceRoots(config, sourceRoots);
        }
        if (javaSourceRoots != null && !javaSourceRoots.isEmpty()) {
            JvmContentRootsKt.addJavaSourceRoots(config, javaSourceRoots);
        }
        GradleKtsScriptManager.configureEnvironment(config, scriptDef);
        KotlinCoreEnvironment env = KotlinCoreEnvironment.createForProduction(
                disposable, config, EnvironmentConfigFiles.JVM_CONFIG_FILES
        );
        GradleKtsScriptManager.registerProjectExtensions(env, scriptDef);
        return env;
    }

    private DeclarationDescriptor resolveGradleDslDescriptor(ModuleDescriptor module, String name) {
        String fqn = GRADLE_DSL_FQNS.get(name);
        if (fqn != null) {
            ClassDescriptor cd = FindClassInModuleKt.findClassAcrossModuleDependencies(
                    module, ClassId.topLevel(new FqName(fqn)));
            if (cd != null) {
                // Find matching member inside the handler if name is a method/property
                for (DeclarationDescriptor d : cd.getUnsubstitutedMemberScope()
                        .getContributedDescriptors(org.jetbrains.kotlin.resolve.scopes.DescriptorKindFilter.ALL, n -> true)) {
                    if (d.getName().asString().equals(name)) {
                        return d;
                    }
                }
                return cd;
            }
        }
        // Search all Gradle implicit receivers for matching member
        for (String rFqn : GRADLE_IMPLICIT_RECEIVERS) {
            ClassDescriptor cd = FindClassInModuleKt.findClassAcrossModuleDependencies(
                    module, ClassId.topLevel(new FqName(rFqn)));
            if (cd != null) {
                for (DeclarationDescriptor d : cd.getUnsubstitutedMemberScope()
                        .getContributedDescriptors(org.jetbrains.kotlin.resolve.scopes.DescriptorKindFilter.ALL, n -> true)) {
                    if (d.getName().asString().equals(name)) {
                        return d;
                    }
                }
            }
        }
        return null;
    }

    private Optional<Location> resolveExternalDescriptorLocation(
            DeclarationDescriptor descriptor,
            List<File> classpath
    ) {
        // Handle top-level & extension functions/properties in JARs (Kotlin FileFacade / JvmPackagePartSource)
        if (descriptor instanceof org.jetbrains.kotlin.serialization.deserialization.descriptors.DeserializedMemberDescriptor deserialized) {
            org.jetbrains.kotlin.serialization.deserialization.descriptors.DeserializedContainerSource container =
                    deserialized.getContainerSource();
            if (container instanceof org.jetbrains.kotlin.load.kotlin.JvmPackagePartSource pkgPart) {
                KotlinJvmBinaryClass known = pkgPart.getKnownJvmBinaryClass();
                if (known != null && known.getLocation() != null && known.getLocation().contains("!/")) {
                    int bang = known.getLocation().indexOf("!/");
                    String kbUri = "kb-jar://" + known.getLocation().substring(0, bang)
                            + "!/" + known.getLocation().substring(bang + 2);
                    return Optional.of(resolveExternalLocation(descriptor, kbUri));
                }
                org.jetbrains.kotlin.resolve.jvm.JvmClassName facade = pkgPart.getFacadeClassName() != null
                        ? pkgPart.getFacadeClassName()
                        : pkgPart.getClassName();
                if (facade != null) {
                    String internalPath = facade.getInternalName() + ".class";
                    Optional<Location> located = locateClassInClasspath(descriptor, internalPath, classpath);
                    if (located.isPresent()) {
                        return located;
                    }
                }
            }
        }

        DeclarationDescriptor current = descriptor;
        while (current != null && !(current instanceof ClassDescriptor)) {
            current = current.getContainingDeclaration();
        }
        if (!(current instanceof ClassDescriptor cd)) {
            return Optional.empty();
        }
        if (cd.getSource() instanceof KotlinJvmBinarySourceElement binEl) {
            KotlinJvmBinaryClass binClass = binEl.getBinaryClass();
            String location = binClass.getLocation();
            if (location != null && location.contains("!/")) {
                int bang = location.indexOf("!/");
                String jarPart = location.substring(0, bang);
                String entryPart = location.substring(bang + 2);
                String kbUri = "kb-jar://" + jarPart + "!/" + entryPart;
                return Optional.of(resolveExternalLocation(descriptor, kbUri));
            }
        }
        FqName fqName = DescriptorUtilsKt.getFqNameSafe(cd);
        String internalPath = fqName.asString().replace('.', '/') + ".class";
        Optional<Location> located = locateClassInClasspath(descriptor, internalPath, classpath);
        if (located.isPresent()) {
            return located;
        }
        if (fqName.asString().startsWith("java.") || fqName.asString().startsWith("javax.")) {
            return Optional.of(resolveExternalLocation(
                    descriptor, "kb-jar://jrt/java.base/" + internalPath
            ));
        }
        return Optional.empty();
    }

    private Optional<Location> locateClassInClasspath(
            DeclarationDescriptor descriptor,
            String internalPath,
            List<File> classpath
    ) {
        for (File cpFile : classpath) {
            if (cpFile.isFile() && cpFile.getName().endsWith(".jar")) {
                try (java.util.jar.JarFile jar = new java.util.jar.JarFile(cpFile)) {
                    if (jar.getJarEntry(internalPath) != null) {
                        String kbUri = "kb-jar://" + cpFile.toPath().toAbsolutePath().normalize() + "!/" + internalPath;
                        return Optional.of(resolveExternalLocation(descriptor, kbUri));
                    }
                } catch (IOException ignored) {
                }
            } else if (cpFile.isDirectory()) {
                Path classFile = cpFile.toPath().resolve(internalPath);
                if (Files.isRegularFile(classFile)) {
                    return Optional.of(resolveExternalLocation(descriptor, classFile.toUri().toString()));
                }
            }
        }
        return Optional.empty();
    }

    private Location resolveExternalLocation(
            DeclarationDescriptor descriptor,
            String rawUri
    ) {
        String uri = KotlinJarSourceResolver.toKotlinJarUri(rawUri);
        boolean constructor = descriptor instanceof org.jetbrains.kotlin.descriptors.ConstructorDescriptor
                || "<init>".equals(descriptor.getName().asString());
        String symbolName = constructor && descriptor.getContainingDeclaration() != null
                ? descriptor.getContainingDeclaration().getName().asString()
                : descriptor.getName().asString();
        Range range = jarSourceResolver.locateSymbol(uri, symbolName, constructor);
        return new Location(uri, range);
    }

    ResolveJarEntryResult resolveJarEntry(String uri) throws IOException {
        return jarSourceResolver.resolve(uri);
    }

    private static void addMemberScopeCompletions(
            MemberScope scope,
            String lowerPrefix,
            Set<String> seen,
            List<CompletionItem> items
    ) {
        Collection<DeclarationDescriptor> descriptors = scope.getContributedDescriptors(
                org.jetbrains.kotlin.resolve.scopes.DescriptorKindFilter.ALL, n -> true);
        for (DeclarationDescriptor d : descriptors) {
            String name = d.getName().asString();
            if (name.startsWith("<") || !matches(name, lowerPrefix)) {
                continue;
            }
            if (d instanceof FunctionDescriptor fn) {
                String params = fn.getValueParameters().stream()
                        .map(p -> p.getName().asString() + ": "
                                + DescriptorRenderer.SHORT_NAMES_IN_TYPES.renderType(p.getType()))
                        .reduce((a, b) -> a + ", " + b).orElse("");
                String key = "F:" + name + "(" + params + ")";
                if (!seen.add(key)) continue;
                CompletionItem item = new CompletionItem(name + "(" + params + ")");
                item.setKind(CompletionItemKind.Method);
                item.setFilterText(name);
                if (fn.getValueParameters().isEmpty()) {
                    item.setInsertText(name + "()");
                } else {
                    item.setInsertText(name + "($1)");
                    item.setInsertTextFormat(InsertTextFormat.Snippet);
                }
                if (fn.getReturnType() != null) {
                    item.setDetail(DescriptorRenderer.SHORT_NAMES_IN_TYPES.renderType(fn.getReturnType()));
                }
                items.add(item);
            } else if (d instanceof PropertyDescriptor pd) {
                if (!seen.add("P:" + name)) continue;
                CompletionItem item = new CompletionItem(name);
                item.setKind(CompletionItemKind.Property);
                item.setDetail(DescriptorRenderer.SHORT_NAMES_IN_TYPES.renderType(pd.getType()));
                items.add(item);
            }
        }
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
        List<String> out = new ArrayList<>(count);
        int depth = 0;
        for (int i = 0; i < count; i++) {
            String trimmed = lines[i].strip();
            if (trimmed.isEmpty()) {
                if (!out.isEmpty() && !out.get(out.size() - 1).isEmpty()) {
                    out.add("");
                }
                continue;
            }
            int leadClose = 0;
            for (int j = 0; j < trimmed.length() && trimmed.charAt(j) == '}'; j++) {
                leadClose++;
            }
            out.add(indentUnit.repeat(Math.max(0, depth - leadClose)) + trimmed);
            for (int j = 0; j < trimmed.length(); j++) {
                char c = trimmed.charAt(j);
                if (c == '{') depth++;
                else if (c == '}') depth = Math.max(0, depth - 1);
            }
        }
        String joined = String.join("\n", out);
        return (trailing || !joined.isEmpty()) ? joined + "\n" : joined;
    }

    private static boolean isValVarNamePosition(String before) {
        String trimmed = before.stripLeading();
        if (trimmed.startsWith("val ") || trimmed.startsWith("var ")
                || trimmed.contains(" val ") || trimmed.contains(" var ")) {
            int lastVal = Math.max(before.lastIndexOf("val "), before.lastIndexOf("var "));
            if (lastVal >= 0) {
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
            String lowerMember = memberPrefix.toLowerCase(Locale.ROOT);
            try (Session session = analyze(normalized)) {
                ModuleDescriptor module = session.moduleDescriptor();
                if (module != null) {
                    FqName qualFq = new FqName(qualifier);
                    // 1. Subpackages of qualifier
                    for (FqName subPkg : module.getSubPackagesOf(qualFq, n -> true)) {
                        String shortName = subPkg.shortName().asString();
                        if (!shortName.startsWith("<") && matches(shortName, lowerMember) && seen.add("PKG:" + shortName)) {
                            CompletionItem ci = new CompletionItem(shortName);
                            ci.setKind(CompletionItemKind.Module);
                            ci.setDetail(subPkg.asString());
                            items.add(ci);
                        }
                    }
                    // 2. Package-level classes, top-level functions (e.g. kotlin.math.min/max), and properties
                    PackageViewDescriptor pkgView = module.getPackage(qualFq);
                    if (!pkgView.isEmpty()) {
                        addImportScopeDescriptors(pkgView.getMemberScope(), qualifier, lowerMember, seen, items);
                    }
                    // 3. Class / Object / Companion static & nested members (e.g. java.lang.Math.min)
                    ClassDescriptor cd = FindClassInModuleKt.findClassAcrossModuleDependencies(
                            module, ClassId.topLevel(qualFq)
                    );
                    if (cd != null) {
                        addImportScopeDescriptors(cd.getStaticScope(), qualifier, lowerMember, seen, items);
                        addImportScopeDescriptors(cd.getUnsubstitutedInnerClassesScope(), qualifier, lowerMember, seen, items);
                        if (cd.getKind() == ClassKind.OBJECT || cd.getKind() == ClassKind.ENUM_CLASS) {
                            addImportScopeDescriptors(cd.getUnsubstitutedMemberScope(), qualifier, lowerMember, seen, items);
                        }
                        ClassDescriptor companion = cd.getCompanionObjectDescriptor();
                        if (companion != null) {
                            addImportScopeDescriptors(companion.getUnsubstitutedMemberScope(), qualifier, lowerMember, seen, items);
                        }
                    }
                }
            } catch (Exception e) {
                System.err.println("[kb-kotlin-server] import completion failed: " + e.getMessage());
            }
            // Supplement from global top-level index if needed
            for (KotlinGlobalIndex.ClassEntry e : globalIndex.searchTopLevelByPrefix(memberPrefix, currentPkg, 40)) {
                if (qualifier.equals(e.packageName()) && seen.add("SYM:" + e.simpleName())) {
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

    private static void addImportScopeDescriptors(
            MemberScope scope,
            String qualifier,
            String lowerPrefix,
            Set<String> seen,
            List<CompletionItem> items
    ) {
        if (scope == null) return;
        Collection<DeclarationDescriptor> descriptors = scope.getContributedDescriptors(
                org.jetbrains.kotlin.resolve.scopes.DescriptorKindFilter.ALL, n -> true
        );
        for (DeclarationDescriptor d : descriptors) {
            String name = d.getName().asString();
            if (name.startsWith("<") || !matches(name, lowerPrefix)) {
                continue;
            }
            if (d instanceof ClassDescriptor cd) {
                if (!seen.add("SYM:" + name)) continue;
                CompletionItem ci = new CompletionItem(name);
                ci.setKind(cd.getKind() == ClassKind.INTERFACE
                        ? CompletionItemKind.Interface
                        : (cd.getKind() == ClassKind.ENUM_CLASS ? CompletionItemKind.Enum
                        : (cd.getKind() == ClassKind.ENUM_ENTRY ? CompletionItemKind.EnumMember : CompletionItemKind.Class)));
                ci.setDetail(qualifier + "." + name);
                items.add(ci);
            } else if (d instanceof FunctionDescriptor) {
                if (!seen.add("SYM:" + name)) continue;
                CompletionItem ci = new CompletionItem(name);
                ci.setKind(CompletionItemKind.Function);
                ci.setDetail(qualifier + "." + name);
                items.add(ci);
            } else if (d instanceof PropertyDescriptor) {
                if (!seen.add("SYM:" + name)) continue;
                CompletionItem ci = new CompletionItem(name);
                ci.setKind(CompletionItemKind.Property);
                ci.setDetail(qualifier + "." + name);
                items.add(ci);
            }
        }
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

    Optional<Location> resolveExternalDescriptorLocationPublic(DeclarationDescriptor descriptor, URI normalized) {
        return resolveExternalDescriptorLocation(
                descriptor,
                collectClasspath(
                        findWorkspaceForFile(Path.of(normalized)).orElse(null),
                        normalized
                ));
    }

    static Position offsetToPositionPublic(String text, int offset) {
        return offsetToPosition(text, offset);
    }

    static int positionToOffsetPublic(String text, Position pos) {
        return positionToOffset(text, pos);
    }

    private static final List<String> KOTLIN_KEYWORDS = List.of(
            "package", "import", "class", "interface", "object", "fun", "val", "var",
            "if", "else", "when", "for", "while", "do", "return", "true", "false", "null",
            "plugins", "repositories", "dependencies", "implementation", "api", "testImplementation",
            "mavenCentral", "tasks", "subprojects", "allprojects", "application", "java"
    );

    record Session(
            Disposable disposable,
            BindingContext bindingContext,
            ModuleDescriptor moduleDescriptor,
            List<KtFile> ktFiles,
            KtFile targetFile,
            int lineOffset,
            Map<PsiFile, Path> filePaths,
            boolean gradleTemplateBacked
    ) implements AutoCloseable {
        @Override
        public void close() {
            // Disposable lifecycle is managed by CachedKotlinSnapshot for millisecond response
        }
    }
}
