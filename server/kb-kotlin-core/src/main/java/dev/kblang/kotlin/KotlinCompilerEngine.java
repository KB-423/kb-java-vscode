package dev.kblang.kotlin;

import org.jetbrains.kotlin.com.intellij.openapi.Disposable;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.com.intellij.openapi.util.TextRange;
import org.jetbrains.kotlin.com.intellij.psi.PsiElement;
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement;
import org.jetbrains.kotlin.com.intellij.psi.PsiFile;
import org.jetbrains.kotlin.com.intellij.psi.PsiRecursiveElementWalkingVisitor;
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.FormattingOptions;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.Location;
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
import org.jetbrains.kotlin.cli.common.config.ContentRootsKt;
import org.jetbrains.kotlin.cli.common.messages.MessageCollector;
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles;
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment;
import org.jetbrains.kotlin.cli.jvm.compiler.NoScopeRecordCliBindingTrace;
import org.jetbrains.kotlin.cli.jvm.compiler.TopDownAnalyzerFacadeForJVM;
import org.jetbrains.kotlin.cli.jvm.config.JvmContentRootsKt;
import org.jetbrains.kotlin.config.CommonConfigurationKeys;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.config.JVMConfigurationKeys;
import org.jetbrains.kotlin.config.JvmTarget;
import org.jetbrains.kotlin.descriptors.CallableDescriptor;
import org.jetbrains.kotlin.descriptors.ClassDescriptor;
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor;
import org.jetbrains.kotlin.descriptors.FindClassInModuleKt;
import org.jetbrains.kotlin.descriptors.FunctionDescriptor;
import org.jetbrains.kotlin.descriptors.ModuleDescriptor;
import org.jetbrains.kotlin.descriptors.PropertyDescriptor;
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor;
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
import org.jetbrains.kotlin.types.KotlinType;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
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
                    SemanticTokenTypes.Namespace,
                    SemanticTokenTypes.Class,
                    SemanticTokenTypes.Interface,
                    SemanticTokenTypes.Enum,
                    SemanticTokenTypes.Function,
                    SemanticTokenTypes.Property,
                    SemanticTokenTypes.Variable,
                    SemanticTokenTypes.Parameter,
                    SemanticTokenTypes.Decorator
            ),
            List.of(
                    SemanticTokenModifiers.Declaration,
                    SemanticTokenModifiers.Readonly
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

    private final Map<String, WorkspaceContext> workspaces = new ConcurrentHashMap<>();
    private final Map<URI, String> openDocuments = new ConcurrentHashMap<>();
    private final KotlinGlobalIndex globalIndex = new KotlinGlobalIndex();
    private final AtomicLong stateRevision = new AtomicLong(1);
    private final Object compileLock = new Object();
    private volatile CachedKotlinSnapshot cachedSnapshot;

    private record CachedKotlinSnapshot(long revision, URI targetUri, Session session) {
    }

    public KotlinGlobalIndex getGlobalIndex() {
        return globalIndex;
    }

    public String getDocumentContent(URI normalizedUri) {
        return readCurrentContent(normalizedUri);
    }

    public Session analyzeSession(URI normalizedUri) {
        return analyze(normalizedUri);
    }

    public void updateWorkspace(WorkspaceContext context) {
        if (context != null && context.getWorkspaceId() != null) {
            workspaces.put(context.getWorkspaceId(), context);
            stateRevision.incrementAndGet();
            cachedSnapshot = null;
            globalIndex.reindexAsync(workspaces.values());
            CompletableFuture.runAsync(() -> {
                Path kts = Path.of(context.getProjectRoot(), "build.gradle.kts");
                if (Files.isRegularFile(kts)) {
                    try {
                        analyze(normalizeUri(kts.toUri()));
                    } catch (Exception ignored) {
                    }
                }
            });
        }
    }

    public void removeWorkspace(String workspaceId) {
        if (workspaceId != null) {
            workspaces.remove(workspaceId);
            stateRevision.incrementAndGet();
            cachedSnapshot = null;
            globalIndex.reindexAsync(workspaces.values());
        }
    }

    public void openDocument(URI uri, String content) {
        openDocuments.put(normalizeUri(uri), content);
        stateRevision.incrementAndGet();
    }

    public void applyIncrementalChanges(URI uri, List<TextDocumentContentChangeEvent> changes) {
        URI normalized = normalizeUri(uri);
        String text = readCurrentContent(normalized);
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
        openDocuments.put(normalized, text);
        stateRevision.incrementAndGet();
    }

    public void closeDocument(URI uri) {
        openDocuments.remove(normalizeUri(uri));
        stateRevision.incrementAndGet();
    }

    public List<Diagnostic> diagnose(URI fileUri) {
        URI normalized = normalizeUri(fileUri);
        String text = readCurrentContent(normalized);
        if (text == null) {
            return List.of();
        }
        boolean isKts = normalized.toString().endsWith(".kts");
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

            // 2. For .kt files, also include compiler semantic diagnostics
            if (!isKts) {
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
                    result.add(new Diagnostic(r, diag.getFactory().getName(), sev, "kotlinc"));
                }
            }
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] diagnose failed: " + e.getMessage());
        }
        return result;
    }

    public List<Location> goToDefinition(URI fileUri, Position position) {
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
            String refName = ref != null ? ref.getText() : (leaf != null ? leaf.getText() : null);

            DeclarationDescriptor descriptor = ref != null
                    ? session.bindingContext().get(BindingContext.REFERENCE_TARGET, ref)
                    : null;

            if (descriptor == null && refName != null && normalized.toString().endsWith(".gradle.kts")) {
                descriptor = resolveGradleDslDescriptor(session.moduleDescriptor(), refName);
            }
            if (descriptor == null) {
                return List.of();
            }

            // Case 1: Workspace source declaration
            PsiElement declPsi = DescriptorToSourceUtils.descriptorToDeclaration(descriptor);
            if (declPsi != null && declPsi.getContainingFile() != null) {
                PsiFile declFile = declPsi.getContainingFile();
                String declPath = declFile.getVirtualFile() != null ? declFile.getVirtualFile().getPath() : null;
                if (declPath != null && Files.isRegularFile(Path.of(declPath))) {
                    String declText = declFile.getText();
                    Range r = offsetRangeToLsp(declText, declPsi.getTextRange());
                    return List.of(new Location(Path.of(declPath).toUri().toString(), r));
                }
            }

            // Case 2: External JAR / Gradle API / Kotlin stdlib -> kb-jar://
            Optional<Location> jarLoc = resolveExternalDescriptorLocation(descriptor, collectClasspath(findWorkspaceForFile(Path.of(normalized)).orElse(null)));
            return jarLoc.map(List::of).orElse(List.of());
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] goToDefinition failed: " + e.getMessage());
            return List.of();
        }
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
            DeclarationDescriptor descriptor = ref != null
                    ? session.bindingContext().get(BindingContext.REFERENCE_TARGET, ref)
                    : null;

            if (descriptor == null && leaf != null && normalized.toString().endsWith(".gradle.kts")) {
                descriptor = resolveGradleDslDescriptor(session.moduleDescriptor(), leaf.getText());
            }
            if (descriptor == null) {
                KtNamedDeclaration decl = PsiTreeUtil.getParentOfType(leaf, KtNamedDeclaration.class, false);
                if (decl != null) {
                    descriptor = session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, decl);
                }
            }
            if (descriptor == null) {
                return null;
            }

            String rendered = DescriptorRenderer.SHORT_NAMES_IN_TYPES.render(descriptor);
            return new Hover(new MarkupContent(MarkupKind.MARKDOWN, "```kotlin\n" + rendered + "\n```"));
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
        String line = lines[position.getLine()];
        int col = Math.min(position.getCharacter(), line.length());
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

        // Context 3: `import ` line
        if (before.stripLeading().startsWith("import ")) {
            return completeGlobalTypes(prefix, text, currentPkg, existingImports, false);
        }

        // Context 4: Type position after `:` (e.g. `val x: `, `fun f(a: `, `class Foo : `)
        if (isTypeAnnotationPosition(before)) {
            return completeTypes(prefix, lowerPrefix, text, currentPkg, existingImports);
        }

        List<CompletionItem> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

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
                List<String> receivers = isSettingsKts(normalized)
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

        // Global classes with auto-import when typing an identifier prefix
        if (!prefix.isEmpty()) {
            for (CompletionItem ci : completeGlobalTypes(prefix, text, currentPkg, existingImports, true)) {
                if (seen.add("G:" + ci.getDetail())) {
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
            KotlinCoreEnvironment env = createEnvironment(disposable, List.of(), List.of());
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

        try (Session session = analyze(normalized)) {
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
                        addTokShifted(tokens, wrappedText, lineOffset, ae.getCalleeExpression().getTextRange(), 8, 0);
                    } else if (element instanceof KtClassOrObject co && co.getNameIdentifier() != null) {
                        boolean isIface = co instanceof KtClass kc && kc.isInterface();
                        addTokShifted(tokens, wrappedText, lineOffset, co.getNameIdentifier().getTextRange(), isIface ? 2 : 1, 1);
                    } else if (element instanceof KtNamedFunction fn && fn.getNameIdentifier() != null
                            && !"__kb_kts_entry__".equals(fn.getName()) && !"plugins".equals(fn.getName())) {
                        addTokShifted(tokens, wrappedText, lineOffset, fn.getNameIdentifier().getTextRange(), 4, 1);
                    } else if (element instanceof KtProperty prop && prop.getNameIdentifier() != null) {
                        addTokShifted(tokens, wrappedText, lineOffset, prop.getNameIdentifier().getTextRange(), 5, prop.isVar() ? 1 : 3);
                    } else if (element instanceof KtParameter param && param.getNameIdentifier() != null) {
                        addTokShifted(tokens, wrappedText, lineOffset, param.getNameIdentifier().getTextRange(), 7, 1);
                    } else if (element instanceof KtNameReferenceExpression ref) {
                        DeclarationDescriptor desc = bc.get(BindingContext.REFERENCE_TARGET, ref);
                        if (desc instanceof ClassDescriptor cd) {
                            addTokShifted(tokens, wrappedText, lineOffset, ref.getTextRange(), cd.getKind().name().equals("INTERFACE") ? 2 : 1, 0);
                        } else if (desc instanceof FunctionDescriptor) {
                            addTokShifted(tokens, wrappedText, lineOffset, ref.getTextRange(), 4, 0);
                        } else if (desc instanceof PropertyDescriptor pd) {
                            addTokShifted(tokens, wrappedText, lineOffset, ref.getTextRange(), 5, pd.isVar() ? 0 : 2);
                        } else if (desc instanceof ValueParameterDescriptor) {
                            addTokShifted(tokens, wrappedText, lineOffset, ref.getTextRange(), 7, 0);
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
            DeclarationDescriptor targetDesc = ref != null
                    ? session.bindingContext().get(BindingContext.REFERENCE_TARGET, ref)
                    : null;
            if (targetDesc == null) {
                KtNamedDeclaration decl = PsiTreeUtil.getParentOfType(leaf, KtNamedDeclaration.class, false);
                if (decl != null) {
                    targetDesc = session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, decl);
                }
            }
            if (targetDesc == null) {
                return List.of();
            }

            DeclarationDescriptor finalTarget = targetDesc.getOriginal();
            List<Location> locs = new ArrayList<>();
            for (KtFile file : session.ktFiles()) {
                String fText = file.getText();
                String fUri = file.getVirtualFile() != null
                        ? Path.of(file.getVirtualFile().getPath()).toUri().toString()
                        : normalized.toString();
                file.accept(new PsiRecursiveElementWalkingVisitor() {
                    @Override
                    public void visitElement(PsiElement element) {
                        if (element instanceof KtReferenceExpression r) {
                            DeclarationDescriptor d = session.bindingContext().get(BindingContext.REFERENCE_TARGET, r);
                            if (d != null && d.getOriginal().equals(finalTarget)) {
                                locs.add(new Location(fUri, offsetRangeToLsp(fText, r.getTextRange())));
                            }
                        } else if (includeDeclaration && element instanceof KtNamedDeclaration nd && nd.getNameIdentifier() != null) {
                            DeclarationDescriptor d = session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, nd);
                            if (d != null && d.getOriginal().equals(finalTarget)) {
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
            DeclarationDescriptor targetDesc = ref != null
                    ? session.bindingContext().get(BindingContext.REFERENCE_TARGET, ref)
                    : (decl != null ? session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, decl) : null);
            if (!(targetDesc instanceof ClassDescriptor targetClass)) {
                return List.of();
            }

            List<Location> locs = new ArrayList<>();
            for (KtFile file : session.ktFiles()) {
                String fText = file.getText();
                String fUri = file.getVirtualFile() != null
                        ? Path.of(file.getVirtualFile().getPath()).toUri().toString()
                        : normalized.toString();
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

    private static final String SETTINGS_KTS_HEADER = """
            @file:Suppress("UNUSED_PARAMETER", "UNUSED_VARIABLE")
            import org.gradle.api.*
            import org.gradle.api.initialization.*
            import org.gradle.api.initialization.resolve.*
            import org.gradle.kotlin.dsl.*
            import org.gradle.plugin.management.*
            private fun org.gradle.api.initialization.Settings.__kb_kts_entry__() {
            """;
    private static final int SETTINGS_KTS_HEADER_LINES = 7;

    private static final String PROJECT_KTS_HEADER = """
            @file:Suppress("UNUSED_PARAMETER", "UNUSED_VARIABLE")
            import org.gradle.api.*
            import org.gradle.api.artifacts.dsl.*
            import org.gradle.api.plugins.*
            import org.gradle.api.tasks.*
            import org.gradle.api.tasks.compile.*
            import org.gradle.jvm.toolchain.*
            import org.gradle.kotlin.dsl.*
            import org.gradle.plugin.use.*
            private fun org.gradle.api.Project.plugins(block: org.gradle.plugin.use.PluginDependenciesSpec.() -> Unit) {}
            private fun org.gradle.api.Project.__kb_kts_entry__() {
            """;
    private static final int PROJECT_KTS_HEADER_LINES = 11;

    private static boolean isSettingsKts(URI uri) {
        return uri != null && uri.getPath() != null && uri.getPath().endsWith("settings.gradle.kts");
    }

    private record WrappedKts(String text, int headerLines) {
    }

    private static WrappedKts wrapKtsContent(URI uri, String raw) {
        String baseHeader = isSettingsKts(uri) ? SETTINGS_KTS_HEADER : PROJECT_KTS_HEADER;
        int baseLines = isSettingsKts(uri) ? SETTINGS_KTS_HEADER_LINES : PROJECT_KTS_HEADER_LINES;

        String[] lines = raw.replace("\r\n", "\n").split("\n", -1);
        StringBuilder hoistedImports = new StringBuilder();
        StringBuilder body = new StringBuilder();
        int hoistedCount = 0;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].strip();
            if (trimmed.startsWith("import ")) {
                hoistedImports.append(trimmed).append("\n");
                hoistedCount++;
                body.append("// hoisted\n");
            } else {
                body.append(lines[i]);
                if (i < lines.length - 1) {
                    body.append("\n");
                }
            }
        }
        // Insert hoisted imports right before the `private fun ... __kb_kts_entry__()` line
        int entryIdx = baseHeader.lastIndexOf("private fun ");
        String fullHeader = baseHeader.substring(0, entryIdx)
                + hoistedImports
                + baseHeader.substring(entryIdx);
        return new WrappedKts(fullHeader + body + "\n}\n", baseLines + hoistedCount);
    }

    private Session analyze(URI targetUri) {
        long rev = stateRevision.get();
        CachedKotlinSnapshot snap = this.cachedSnapshot;
        if (snap != null && snap.revision() == rev && snap.targetUri().equals(targetUri)) {
            return snap.session();
        }
        synchronized (compileLock) {
            rev = stateRevision.get();
            snap = this.cachedSnapshot;
            if (snap != null && snap.revision() == rev && snap.targetUri().equals(targetUri)) {
                return snap.session();
            }
            Session fresh = analyzeFresh(targetUri);
            CachedKotlinSnapshot prev = this.cachedSnapshot;
            this.cachedSnapshot = new CachedKotlinSnapshot(rev, targetUri, fresh);
            if (prev != null) {
                Disposer.dispose(prev.session().disposable());
            }
            return fresh;
        }
    }

    private Session analyzeFresh(URI targetUri) {
        Disposable disposable = Disposer.newDisposable();
        WorkspaceContext ws = findWorkspaceForFile(Path.of(targetUri)).orElse(null);

        List<File> classpath = collectClasspath(ws);
        List<Path> sourceFiles = collectSourceFiles(ws, targetUri);

        KotlinCoreEnvironment env = createEnvironment(
                disposable,
                classpath,
                sourceFiles.stream().map(Path::toString).toList()
        );

        KtPsiFactory psiFactory = new KtPsiFactory(env.getProject(), false);
        List<KtFile> ktFiles = new ArrayList<>();
        KtFile targetKtFile = null;
        int targetLineOffset = 0;

        for (Path p : sourceFiles) {
            URI u = normalizeUri(p.toUri());
            String content = readCurrentContent(u);
            if (content == null) {
                continue;
            }
            boolean isTarget = u.equals(targetUri);
            KtFile f;
            if (p.toString().endsWith(".kts")) {
                WrappedKts wrapped = wrapKtsContent(u, content);
                f = psiFactory.createFile(p.getFileName().toString().replace(".kts", ".kt"), wrapped.text());
                if (isTarget) {
                    targetLineOffset = wrapped.headerLines();
                }
            } else {
                f = psiFactory.createFile(p.getFileName().toString(), content);
            }
            if (isTarget) {
                targetKtFile = f;
            }
            ktFiles.add(f);
        }

        if (targetKtFile == null) {
            String content = readCurrentContent(targetUri);
            if (content != null) {
                if (targetUri.toString().endsWith(".kts")) {
                    WrappedKts wrapped = wrapKtsContent(targetUri, content);
                    targetKtFile = psiFactory.createFile(
                            Path.of(targetUri).getFileName().toString().replace(".kts", ".kt"),
                            wrapped.text());
                    targetLineOffset = wrapped.headerLines();
                } else {
                    targetKtFile = psiFactory.createFile(Path.of(targetUri).getFileName().toString(), content);
                }
                ktFiles.add(targetKtFile);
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
                ktFiles, targetKtFile, targetLineOffset);
    }

    private static KotlinCoreEnvironment createEnvironment(
            Disposable disposable,
            List<File> classpath,
            List<String> sourceRoots
    ) {
        CompilerConfiguration config = new CompilerConfiguration();
        config.put(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.Companion.getNONE());
        config.put(CLIConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.Companion.getNONE());
        config.put(CommonConfigurationKeys.MODULE_NAME, "kb-kotlin-module");
        config.put(JVMConfigurationKeys.JVM_TARGET, JvmTarget.JVM_21);
        config.put(JVMConfigurationKeys.JDK_HOME, new File(System.getProperty("java.home")));
        if (!classpath.isEmpty()) {
            JvmContentRootsKt.addJvmClasspathRoots(config, classpath);
        }
        if (!sourceRoots.isEmpty()) {
            ContentRootsKt.addKotlinSourceRoots(config, sourceRoots);
        }
        return KotlinCoreEnvironment.createForProduction(disposable, config, EnvironmentConfigFiles.JVM_CONFIG_FILES);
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

    private static Optional<Location> resolveExternalDescriptorLocation(
            DeclarationDescriptor descriptor,
            List<File> classpath
    ) {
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
                return Optional.of(new Location(kbUri, new Range(new Position(0, 0), new Position(0, 0))));
            }
        }
        FqName fqName = DescriptorUtilsKt.getFqNameSafe(cd);
        String internalPath = fqName.asString().replace('.', '/') + ".class";
        for (File cpFile : classpath) {
            if (cpFile.isFile() && cpFile.getName().endsWith(".jar")) {
                try (java.util.jar.JarFile jar = new java.util.jar.JarFile(cpFile)) {
                    if (jar.getJarEntry(internalPath) != null) {
                        String kbUri = "kb-jar://" + cpFile.toPath().toAbsolutePath().normalize() + "!/" + internalPath;
                        return Optional.of(new Location(kbUri, new Range(new Position(0, 0), new Position(0, 0))));
                    }
                } catch (IOException ignored) {
                }
            }
        }
        if (fqName.asString().startsWith("java.") || fqName.asString().startsWith("javax.")) {
            return Optional.of(new Location(
                    "kb-jar://jrt/java.base/" + internalPath,
                    new Range(new Position(0, 0), new Position(0, 0))));
        }
        return Optional.empty();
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
            if (ctx.getProjectRoot() == null) continue;
            Path root = Path.of(ctx.getProjectRoot()).toAbsolutePath().normalize();
            if (normalized.startsWith(root) && root.toString().length() > bestLen) {
                best = ctx;
                bestLen = root.toString().length();
            }
        }
        return Optional.ofNullable(best);
    }

    private List<File> collectClasspath(WorkspaceContext ws) {
        Set<File> files = new LinkedHashSet<>();
        if (ws != null) {
            if (ws.getScriptClasspath() != null) {
                for (String s : ws.getScriptClasspath()) {
                    File f = new File(s);
                    if (f.exists()) files.add(f);
                }
            }
            for (ModuleInfo m : ws.getModules()) {
                for (String s : m.getClasspath()) {
                    File f = new File(s);
                    if (f.exists()) files.add(f);
                }
            }
        }
        return new ArrayList<>(files);
    }

    private List<Path> collectSourceFiles(WorkspaceContext ws, URI targetUri) {
        Set<Path> paths = new LinkedHashSet<>();
        if (ws != null) {
            for (ModuleInfo m : ws.getModules()) {
                for (String rootStr : m.getSourceRoots()) {
                    Path root = Path.of(rootStr);
                    if (Files.isDirectory(root)) {
                        try (Stream<Path> s = Files.walk(root)) {
                            s.filter(Files::isRegularFile)
                                    .filter(p -> p.toString().endsWith(".kt"))
                                    .forEach(p -> paths.add(p.toAbsolutePath().normalize()));
                        } catch (IOException ignored) {
                        }
                    }
                }
            }
        }
        paths.add(Path.of(targetUri).toAbsolutePath().normalize());
        return new ArrayList<>(paths);
    }

    private String readCurrentContent(URI normalized) {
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
            if (text.charAt(i) == '\n') {
                line++;
                col = 0;
            } else {
                col++;
            }
        }
        return new Position(line, col);
    }

    private static int positionToOffset(String text, Position pos) {
        int line = 0;
        int i = 0;
        while (line < pos.getLine() && i < text.length()) {
            if (text.charAt(i++) == '\n') {
                line++;
            }
        }
        if (line != pos.getLine()) {
            return -1;
        }
        return Math.min(text.length(), i + pos.getCharacter());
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
                collectClasspath(findWorkspaceForFile(Path.of(normalized)).orElse(null)));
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
            int lineOffset
    ) implements AutoCloseable {
        @Override
        public void close() {
            // Disposable lifecycle is managed by CachedKotlinSnapshot for millisecond response
        }
    }
}
