package dev.kblang.semantic;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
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
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureInformation;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Compiler-backed semantic engine powered by the JDK Compiler Tree API ({@code javac}).
 * Supports in-memory editor buffers, diagnostics, and F12 Go to Definition across workspace
 * sources, third-party JARs, and JDK modules.
 */
public class JavaCompilerEngine {
    private final WorkspaceIndex workspaceIndex;
    private final JarSourceResolver jarSourceResolver;
    private final GlobalClassIndex globalClassIndex;
    private final Map<URI, String> openDocuments = new ConcurrentHashMap<>();
    private final Map<Path, Boolean> jarHasProcessorCache = new ConcurrentHashMap<>();
    private final Map<String, StandardJavaFileManager> workspaceFileManagers = new ConcurrentHashMap<>();
    private final AtomicLong stateRevision = new AtomicLong(1);
    private final Object compileLock = new Object();
    private volatile CachedSnapshot cachedSnapshot;

    private record CachedSnapshot(long revision, String workspaceKey, URI targetUri, AnalysisSession session) {
    }

    public JavaCompilerEngine(
            WorkspaceIndex workspaceIndex,
            JarSourceResolver jarSourceResolver,
            GlobalClassIndex globalClassIndex
    ) {
        this.workspaceIndex = workspaceIndex;
        this.jarSourceResolver = jarSourceResolver;
        this.globalClassIndex = globalClassIndex;
    }

    public GlobalClassIndex getGlobalClassIndex() {
        return globalClassIndex;
    }

    public WorkspaceIndex getWorkspaceIndex() {
        return workspaceIndex;
    }

    public JarSourceResolver getJarSourceResolver() {
        return jarSourceResolver;
    }

    public void invalidateWorkspaceCache() {
        stateRevision.incrementAndGet();
        cachedSnapshot = null;
        for (StandardJavaFileManager fm : workspaceFileManagers.values()) {
            try {
                fm.close();
            } catch (IOException ignored) {
            }
        }
        workspaceFileManagers.clear();
    }

    public void prewarmWorkspaceAsync(WorkspaceContext context) {
        if (context == null) return;
        CompletableFuture.runAsync(() -> {
            List<Path> files = workspaceIndex.collectAllJavaSourceFiles(context);
            if (!files.isEmpty()) {
                try {
                    getOrCreateSession(normalizeUri(files.get(0).toUri()), context);
                } catch (Exception ignored) {
                }
            }
        });
    }

    public void openDocument(URI uri, String content) {
        openDocuments.put(normalizeUri(uri), content);
        stateRevision.incrementAndGet();
    }

    public void updateDocument(URI uri, String content) {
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
                int startOffset = positionToStringOffset(text, range.getStart());
                int endOffset = positionToStringOffset(text, range.getEnd());
                if (startOffset >= 0 && endOffset >= startOffset && endOffset <= text.length()) {
                    text = text.substring(0, startOffset) + change.getText() + text.substring(endOffset);
                } else {
                    text = change.getText();
                }
            }
        }
        openDocuments.put(normalized, text);
        stateRevision.incrementAndGet();
    }

    private static int positionToStringOffset(String text, Position pos) {
        int line = 0;
        int idx = 0;
        while (line < pos.getLine() && idx < text.length()) {
            char c = text.charAt(idx++);
            if (c == '\n') {
                line++;
            }
        }
        if (line != pos.getLine()) {
            return -1;
        }
        return Math.min(text.length(), idx + pos.getCharacter());
    }

    public String getDocumentContent(URI uri) {
        return readCurrentContent(normalizeUri(uri));
    }

    public void closeDocument(URI uri) {
        openDocuments.remove(normalizeUri(uri));
        stateRevision.incrementAndGet();
    }

    public Map<URI, List<org.eclipse.lsp4j.Diagnostic>> diagnose(URI fileUri) {
        URI normalizedUri = normalizeUri(fileUri);
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);

        Map<URI, List<org.eclipse.lsp4j.Diagnostic>> result = new HashMap<>();
        result.put(normalizedUri, new ArrayList<>());

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return result;
            }
            for (Diagnostic<? extends JavaFileObject> diag : session.diagnostics.getDiagnostics()) {
                if (diag.getSource() == null || diag.getLineNumber() <= 0) {
                    continue;
                }
                URI diagUri = normalizeUri(diag.getSource().toUri());
                int line = (int) Math.max(0, diag.getLineNumber() - 1);
                int col = (int) Math.max(0, diag.getColumnNumber() - 1);
                Position start = new Position(line, col);
                Position end = new Position(line, col + 1);

                org.eclipse.lsp4j.Diagnostic lspDiag = new org.eclipse.lsp4j.Diagnostic(
                        new Range(start, end),
                        diag.getMessage(Locale.getDefault()),
                        mapSeverity(diag.getKind()),
                        "javac"
                );
                result.computeIfAbsent(diagUri, k -> new ArrayList<>()).add(lspDiag);
            }
        } catch (Exception e) {
            System.err.println("[kb-java-server] Diagnostics failed for " + fileUri + ": " + e.getMessage());
        }
        return result;
    }

    public List<Location> goToDefinition(URI fileUri, Position position) {
        URI normalizedUri = normalizeUri(fileUri);
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return List.of();
            }

            CompilationUnitTree targetUnit = null;
            for (CompilationUnitTree unit : session.units) {
                if (normalizeUri(unit.getSourceFile().toUri()).equals(normalizedUri)) {
                    targetUnit = unit;
                    break;
                }
            }
            if (targetUnit == null) {
                return List.of();
            }

            long offset = toOffset(targetUnit, position);
            if (offset < 0) {
                return List.of();
            }

            TreePath nodePath = findDeepestNodeAtOffset(targetUnit, session.positions(), offset);
            if (nodePath == null) {
                return List.of();
            }

            Element resolvedElement = resolveElement(session.trees, nodePath);
            if (resolvedElement == null) {
                return List.of();
            }

            // Case 1: Symbol is defined in a workspace .java source file
            TreePath declPath = session.trees.getPath(resolvedElement);
            if (declPath != null) {
                // If Lombok/APT generated a synthetic getter/setter (e.g. setVar -> var), jump to the field declaration
                Optional<Location> lombokFieldLoc = resolveLombokGeneratedFieldLocation(session, resolvedElement, declPath);
                if (lombokFieldLoc.isPresent()) {
                    return List.of(lombokFieldLoc.get());
                }

                CompilationUnitTree declUnit = declPath.getCompilationUnit();
                String declText = readCurrentContent(normalizeUri(declUnit.getSourceFile().toUri()));
                LineMap lm = declUnit.getLineMap();
                String declName = resolvedElement.getKind() == ElementKind.CONSTRUCTOR
                        ? resolvedElement.getEnclosingElement().getSimpleName().toString()
                        : resolvedElement.getSimpleName().toString();
                if (declPath.getLeaf() instanceof ClassTree
                        || declPath.getLeaf() instanceof MethodTree
                        || declPath.getLeaf() instanceof VariableTree) {
                    Range nameRange = findDeclNameRange(
                            declUnit, declPath.getLeaf(), session.positions(), lm, declText, declName);
                    return List.of(new Location(declUnit.getSourceFile().toUri().toString(), nameRange));
                }
                long startPos = session.positions().getStartPosition(declUnit, declPath.getLeaf());
                long endPos = session.positions().getEndPosition(declUnit, declPath.getLeaf());
                if (startPos >= 0) {
                    Position start = new Position(
                            (int) Math.max(0, lm.getLineNumber(startPos) - 1),
                            (int) Math.max(0, lm.getColumnNumber(startPos) - 1)
                    );
                    Position end = endPos >= startPos
                            ? new Position(
                                    (int) Math.max(0, lm.getLineNumber(endPos) - 1),
                                    (int) Math.max(0, lm.getColumnNumber(endPos) - 1))
                            : start;
                    return List.of(new Location(declUnit.getSourceFile().toUri().toString(), new Range(start, end)));
                }
            } else if (resolvedElement instanceof ExecutableElement exec) {
                Optional<Location> lombokFallback = resolveLombokFieldByEnclosingClass(session, exec);
                if (lombokFallback.isPresent()) {
                    return List.of(lombokFallback.get());
                }
            }

            // Case 2: Symbol is in a third-party JAR or JDK module
            Optional<Location> externalLoc = resolveExternalLocation(session, resolvedElement);
            return externalLoc.map(List::of).orElse(List.of());

        } catch (Exception e) {
            System.err.println("[kb-java-server] goToDefinition failed: " + e.getMessage());
            return List.of();
        }
    }

    public Hover hover(URI fileUri, Position position) {
        URI normalizedUri = normalizeUri(fileUri);
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return null;
            }
            CompilationUnitTree targetUnit = findUnit(session.units, normalizedUri);
            if (targetUnit == null) {
                return null;
            }
            long offset = toOffset(targetUnit, position);
            if (offset < 0) {
                return null;
            }
            TreePath nodePath = findDeepestNodeAtOffset(targetUnit, session.positions(), offset);
            if (nodePath == null) {
                return null;
            }
            Element element = resolveElement(session.trees, nodePath);
            if (element == null) {
                return null;
            }

            String signature = formatElementSignature(element);
            StringBuilder md = new StringBuilder();
            md.append("```java\n").append(signature).append("\n```");

            TreePath declPath = session.trees.getPath(element);
            if (declPath != null) {
                String doc = session.trees.getDocComment(declPath);
                if (doc != null && !doc.isBlank()) {
                    md.append("\n\n---\n\n").append(doc.strip());
                }
            } else {
                // Try extracting Javadoc from external -sources.jar / src.zip
                resolveExternalLocation(session, element).ifPresent(loc -> {
                    try {
                        String extSrc = jarSourceResolver.resolve(loc.getUri()).getContent();
                        String extDoc = extractJavadocBeforeLine(extSrc, loc.getRange().getStart().getLine());
                        if (extDoc != null && !extDoc.isBlank()) {
                            md.append("\n\n---\n\n").append(extDoc);
                        }
                    } catch (Exception ignored) {
                    }
                });
            }

            return new Hover(new MarkupContent(MarkupKind.MARKDOWN, md.toString()));
        } catch (Exception e) {
            System.err.println("[kb-java-server] hover failed: " + e.getMessage());
            return null;
        }
    }

    public List<Location> references(URI fileUri, Position position, boolean includeDeclaration) {
        URI normalizedUri = normalizeUri(fileUri);
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return List.of();
            }
            Element target = findElementAt(session, normalizedUri, position);
            if (target == null) {
                return List.of();
            }

            List<Location> locations = new ArrayList<>();
            String targetName = target.getKind() == ElementKind.CONSTRUCTOR
                    ? target.getEnclosingElement().getSimpleName().toString()
                    : target.getSimpleName().toString();

            for (CompilationUnitTree unit : session.units) {
                String unitUri = unit.getSourceFile().toUri().toString();
                String unitText = readCurrentContent(normalizeUri(unit.getSourceFile().toUri()));
                LineMap lm = unit.getLineMap();

                new TreePathScanner<Void, Void>() {
                    @Override
                    public Void visitIdentifier(IdentifierTree node, Void unused) {
                        if (node.getName().toString().equals(targetName)) {
                            Element el = session.trees.getElement(getCurrentPath());
                            if (target.equals(el)) {
                                Range r = toRange(unit, node, session.positions(), lm);
                                locations.add(new Location(unitUri, r));
                            }
                        }
                        return super.visitIdentifier(node, unused);
                    }

                    @Override
                    public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                        if (node.getIdentifier().toString().equals(targetName)) {
                            Element el = session.trees.getElement(getCurrentPath());
                            if (target.equals(el)) {
                                Range r = findMemberIdentifierRange(unit, node, session.positions(), lm, unitText, targetName);
                                locations.add(new Location(unitUri, r));
                            }
                        }
                        return super.visitMemberSelect(node, unused);
                    }

                    @Override
                    public Void visitClass(ClassTree node, Void unused) {
                        if (includeDeclaration && node.getSimpleName().toString().equals(targetName)) {
                            Element el = session.trees.getElement(getCurrentPath());
                            if (target.equals(el)) {
                                locations.add(new Location(unitUri,
                                        findDeclNameRange(unit, node, session.positions(), lm, unitText, targetName)));
                            }
                        }
                        return super.visitClass(node, unused);
                    }

                    @Override
                    public Void visitMethod(MethodTree node, Void unused) {
                        String mName = "<init>".equals(node.getName().toString())
                                ? findEnclosingClassName(getCurrentPath())
                                : node.getName().toString();
                        if (includeDeclaration && targetName.equals(mName)) {
                            Element el = session.trees.getElement(getCurrentPath());
                            if (target.equals(el)) {
                                locations.add(new Location(unitUri,
                                        findDeclNameRange(unit, node, session.positions(), lm, unitText, targetName)));
                            }
                        }
                        return super.visitMethod(node, unused);
                    }

                    @Override
                    public Void visitVariable(VariableTree node, Void unused) {
                        if (includeDeclaration && node.getName().toString().equals(targetName)) {
                            Element el = session.trees.getElement(getCurrentPath());
                            if (target.equals(el)) {
                                locations.add(new Location(unitUri,
                                        findDeclNameRange(unit, node, session.positions(), lm, unitText, targetName)));
                            }
                        }
                        return super.visitVariable(node, unused);
                    }
                }.scan(unit, null);
            }
            return deduplicateLocations(locations);
        } catch (Exception e) {
            System.err.println("[kb-java-server] references failed: " + e.getMessage());
            return List.of();
        }
    }

    public List<Location> implementation(URI fileUri, Position position) {
        URI normalizedUri = normalizeUri(fileUri);
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return List.of();
            }
            Element target = findElementAt(session, normalizedUri, position);
            if (target == null) {
                return List.of();
            }

            List<Location> locations = new ArrayList<>();
            Types types = session.types();

            for (CompilationUnitTree unit : session.units) {
                String unitUri = unit.getSourceFile().toUri().toString();
                String unitText = readCurrentContent(normalizeUri(unit.getSourceFile().toUri()));
                LineMap lm = unit.getLineMap();

                new TreePathScanner<Void, Void>() {
                    @Override
                    public Void visitClass(ClassTree node, Void unused) {
                        if (target instanceof TypeElement targetType) {
                            Element el = session.trees.getElement(getCurrentPath());
                            if (el instanceof TypeElement candidate && !candidate.equals(targetType)) {
                                if (types.isSubtype(types.erasure(candidate.asType()), types.erasure(targetType.asType()))) {
                                    locations.add(new Location(unitUri,
                                            findDeclNameRange(unit, node, session.positions(), lm, unitText,
                                                    node.getSimpleName().toString())));
                                }
                            }
                        }
                        return super.visitClass(node, unused);
                    }

                    @Override
                    public Void visitMethod(MethodTree node, Void unused) {
                        if (target instanceof ExecutableElement targetMethod
                                && targetMethod.getEnclosingElement() instanceof TypeElement ownerType) {
                            Element el = session.trees.getElement(getCurrentPath());
                            if (el instanceof ExecutableElement candidate
                                    && !candidate.equals(targetMethod)
                                    && candidate.getEnclosingElement() instanceof TypeElement candidateOwner) {
                                if (session.elements.overrides(candidate, targetMethod, candidateOwner)
                                        && types.isSubtype(types.erasure(candidateOwner.asType()),
                                                types.erasure(ownerType.asType()))) {
                                    locations.add(new Location(unitUri,
                                            findDeclNameRange(unit, node, session.positions(), lm, unitText,
                                                    node.getName().toString())));
                                }
                            }
                        }
                        return super.visitMethod(node, unused);
                    }
                }.scan(unit, null);
            }
            return deduplicateLocations(locations);
        } catch (Exception e) {
            System.err.println("[kb-java-server] implementation failed: " + e.getMessage());
            return List.of();
        }
    }

    public Range prepareRename(URI fileUri, Position position) {
        URI normalizedUri = normalizeUri(fileUri);
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return null;
            }
            CompilationUnitTree unit = findUnit(session.units, normalizedUri);
            if (unit == null) {
                return null;
            }
            long offset = toOffset(unit, position);
            if (offset < 0) {
                return null;
            }
            TreePath path = findDeepestNodeAtOffset(unit, session.positions(), offset);
            if (path == null) {
                return null;
            }
            Element el = resolveElement(session.trees, path);
            if (el == null || session.trees.getPath(el) == null) {
                return null; // Cannot rename external library symbols
            }
            String unitText = readCurrentContent(normalizedUri);
            LineMap lm = unit.getLineMap();
            Tree leaf = path.getLeaf();
            if (leaf instanceof IdentifierTree) {
                return toRange(unit, leaf, session.positions(), lm);
            }
            if (leaf instanceof MemberSelectTree ms) {
                return findMemberIdentifierRange(unit, ms, session.positions(), lm, unitText,
                        ms.getIdentifier().toString());
            }
            String name = el.getSimpleName().toString();
            return findDeclNameRange(unit, leaf, session.positions(), lm, unitText, name);
        } catch (Exception e) {
            return null;
        }
    }

    public WorkspaceEdit rename(URI fileUri, Position position, String newName) {
        if (newName == null || newName.isBlank()) {
            return new WorkspaceEdit();
        }
        List<Location> refs = references(fileUri, position, true);
        Map<String, List<TextEdit>> changes = new java.util.LinkedHashMap<>();
        for (Location loc : refs) {
            changes.computeIfAbsent(loc.getUri(), k -> new ArrayList<>())
                    .add(new TextEdit(loc.getRange(), newName));
        }
        return new WorkspaceEdit(changes);
    }

    public List<SymbolInformation> workspaceSymbols(String query) {
        List<GlobalClassIndex.ClassEntry> entries = globalClassIndex.searchWorkspaceSymbols(query, 50);
        List<SymbolInformation> result = new ArrayList<>(entries.size());
        for (GlobalClassIndex.ClassEntry entry : entries) {
            Location loc = new Location(entry.locationUri(), new Range(new Position(0, 0), new Position(0, 0)));
            SymbolInformation si = new SymbolInformation(entry.simpleName(), SymbolKind.Class, loc, entry.packageName());
            result.add(si);
        }
        return result;
    }

    public SignatureHelp signatureHelp(URI fileUri, Position position) {
        URI normalizedUri = normalizeUri(fileUri);
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return new SignatureHelp(List.of(), 0, 0);
            }
            CompilationUnitTree targetUnit = findUnit(session.units, normalizedUri);
            if (targetUnit == null) {
                return new SignatureHelp(List.of(), 0, 0);
            }
            long offset = toOffset(targetUnit, position);
            if (offset < 0) {
                return new SignatureHelp(List.of(), 0, 0);
            }

            TreePath nodePath = findDeepestNodeAtOffset(targetUnit, session.positions(), offset);
            TreePath callPath = findEnclosingCall(nodePath);
            if (callPath == null) {
                return new SignatureHelp(List.of(), 0, 0);
            }

            Element callElement = session.trees.getElement(callPath);
            if (!(callElement instanceof ExecutableElement exec)) {
                return new SignatureHelp(List.of(), 0, 0);
            }

            int activeParam = countActiveParameter(targetUnit, session.positions(), callPath.getLeaf(), offset);
            List<ExecutableElement> overloads = collectOverloads(exec);
            List<SignatureInformation> signatures = new ArrayList<>();
            int activeSig = 0;

            for (int i = 0; i < overloads.size(); i++) {
                ExecutableElement candidate = overloads.get(i);
                if (candidate.equals(exec)) {
                    activeSig = i;
                }
                signatures.add(toSignatureInformation(candidate));
            }

            return new SignatureHelp(signatures, activeSig, activeParam);
        } catch (Exception e) {
            System.err.println("[kb-java-server] signatureHelp failed: " + e.getMessage());
            return new SignatureHelp(List.of(), 0, 0);
        }
    }

    public List<CompletionItem> complete(URI fileUri, Position position) {
        URI normalizedUri = normalizeUri(fileUri);
        String source = readCurrentContent(normalizedUri);
        if (source == null) {
            return List.of();
        }

        String[] lines = source.split("\n", -1);
        int lineIdx = position.getLine();
        if (lineIdx < 0 || lineIdx >= lines.length) {
            return List.of();
        }
        String lineText = lines[lineIdx];
        int col = Math.min(position.getCharacter(), lineText.length());
        String beforeCursor = lineText.substring(0, col);

        // Check for @ annotation completion: @<prefix>
        int atIdx = findAnnotationAtIndex(beforeCursor);
        if (atIdx >= 0) {
            String prefix = beforeCursor.substring(atIdx + 1);
            return completeAnnotations(normalizedUri, source, prefix);
        }

        // Check for member completion & IDEA postfix completion: <expr>.<prefix>
        int dotIdx = findMemberDotIndex(beforeCursor);
        if (dotIdx > 0) {
            String prefix = beforeCursor.substring(dotIdx + 1);
            List<CompletionItem> members = completeMembers(normalizedUri, source, lineIdx, dotIdx, prefix);
            List<CompletionItem> postfix = PostfixCompletionProvider.provide(lineText, lineIdx, dotIdx, prefix);
            if (postfix.isEmpty()) {
                return members;
            }
            List<CompletionItem> combined = new ArrayList<>(members.size() + postfix.size());
            combined.addAll(members);
            combined.addAll(postfix);
            return combined;
        }

        // IDEA-style type-driven variable name suggestions + scope/class/keyword completion
        String prefix = extractTrailingIdentifier(beforeCursor);
        List<CompletionItem> suggestedVars = VariableNameSuggester.suggest(beforeCursor);
        List<CompletionItem> scopeItems = completeInScope(normalizedUri, position, prefix);
        if (suggestedVars.isEmpty()) {
            return scopeItems;
        }
        List<CompletionItem> merged = new ArrayList<>(suggestedVars.size() + scopeItems.size());
        merged.addAll(suggestedVars);
        merged.addAll(scopeItems);
        return merged;
    }

    public List<Either<SymbolInformation, DocumentSymbol>> documentSymbols(URI fileUri) {
        URI normalizedUri = normalizeUri(fileUri);
        String source = readCurrentContent(normalizedUri);
        if (source == null) {
            return List.of();
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return List.of();
        }

        JavaFileObject fileObj = new SimpleJavaFileObject(normalizedUri, JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };

        try {
            JavacTask task = (JavacTask) compiler.getTask(null, null, d -> {}, List.of(), null, List.of(fileObj));
            Iterable<? extends CompilationUnitTree> units = task.parse();
            Trees trees = Trees.instance(task);
            SourcePositions positions = trees.getSourcePositions();

            List<Either<SymbolInformation, DocumentSymbol>> result = new ArrayList<>();
            for (CompilationUnitTree unit : units) {
                LineMap lm = unit.getLineMap();
                for (Tree typeDecl : unit.getTypeDecls()) {
                    if (typeDecl instanceof ClassTree ct) {
                        result.add(Either.forRight(buildClassSymbol(unit, ct, positions, lm)));
                    }
                }
            }
            return result;
        } catch (Exception e) {
            System.err.println("[kb-java-server] documentSymbols failed: " + e.getMessage());
            return List.of();
        }
    }

    public List<TextEdit> format(URI fileUri, FormattingOptions options) {
        URI normalizedUri = normalizeUri(fileUri);
        String source = readCurrentContent(normalizedUri);
        if (source == null) {
            return List.of();
        }
        return JavaCodeFormatter.format(source, options);
    }

    public SemanticTokens semanticTokensFull(URI fileUri) {
        URI normalizedUri = normalizeUri(fileUri);
        String source = readCurrentContent(normalizedUri);
        if (source == null) {
            return new SemanticTokens(List.of());
        }
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return new SemanticTokens(List.of());
            }
            CompilationUnitTree targetUnit = findUnit(session.units, normalizedUri);
            if (targetUnit == null) {
                return new SemanticTokens(List.of());
            }
            return SemanticTokensCollector.collect(targetUnit, session.trees, source);
        } catch (Exception e) {
            System.err.println("[kb-java-server] semanticTokensFull failed: " + e.getMessage());
            return new SemanticTokens(List.of());
        }
    }

    private Optional<Location> resolveExternalLocation(AnalysisSession session, Element element) throws IOException {
        TypeElement topLevelType = topLevelType(element);
        if (topLevelType == null) {
            return Optional.empty();
        }
        String binaryName = session.elements.getBinaryName(topLevelType).toString();
        String symbolName = element.getKind() == ElementKind.CONSTRUCTOR
                ? element.getEnclosingElement().getSimpleName().toString()
                : element.getSimpleName().toString();

        // 1. Check workspace classpath JARs
        JavaFileObject classFile = session.fileManager.getJavaFileForInput(
                StandardLocation.CLASS_PATH, binaryName, JavaFileObject.Kind.CLASS);
        if (classFile != null) {
            Optional<String> kbJarUri = convertClassFileUriToKbJar(classFile.toUri());
            if (kbJarUri.isPresent()) {
                Range range = jarSourceResolver.resolveAndLocateSymbol(kbJarUri.get(), symbolName);
                return Optional.of(new Location(kbJarUri.get(), range));
            }
        }

        // 2. Check JDK system modules (handles both direct jrt:/ and --release ct.sym)
        javax.lang.model.element.ModuleElement moduleEl = session.elements.getModuleOf(topLevelType);
        if (moduleEl != null && !moduleEl.isUnnamed()) {
            String moduleName = moduleEl.getQualifiedName().toString();
            String internalClassPath = binaryName.replace('.', '/') + ".class";
            java.nio.file.FileSystem jrtFs = java.nio.file.FileSystems.getFileSystem(URI.create("jrt:/"));
            if (Files.exists(jrtFs.getPath("modules", moduleName, internalClassPath))) {
                String jrtUri = JarSourceResolver.toJrtUri(moduleName, internalClassPath);
                Range range = jarSourceResolver.resolveAndLocateSymbol(jrtUri, symbolName);
                return Optional.of(new Location(jrtUri, range));
            }
        }

        for (Set<JavaFileManager.Location> modSet :
                session.fileManager.listLocationsForModules(StandardLocation.SYSTEM_MODULES)) {
            for (JavaFileManager.Location modLoc : modSet) {
                JavaFileObject jdkClass = session.fileManager.getJavaFileForInput(
                        modLoc, binaryName, JavaFileObject.Kind.CLASS);
                if (jdkClass != null) {
                    String moduleName = session.fileManager.inferModuleName(modLoc);
                    String internalClassPath = binaryName.replace('.', '/') + ".class";
                    String jrtUri = JarSourceResolver.toJrtUri(moduleName, internalClassPath);
                    Range range = jarSourceResolver.resolveAndLocateSymbol(jrtUri, symbolName);
                    return Optional.of(new Location(jrtUri, range));
                }
            }
        }

        return Optional.empty();
    }

    private static Optional<String> convertClassFileUriToKbJar(URI rawUri) {
        String s = rawUri.toString();
        if (s.startsWith("jar:file:")) {
            int bangIdx = s.indexOf("!/");
            if (bangIdx > 0) {
                String jarFileUri = s.substring("jar:".length(), bangIdx);
                Path jarPath = Path.of(URI.create(jarFileUri));
                String entryPath = s.substring(bangIdx + 2);
                return Optional.of(JarSourceResolver.toJarUri(jarPath, entryPath));
            }
        }
        return Optional.empty();
    }

    private static TypeElement topLevelType(Element element) {
        Element current = element;
        TypeElement lastType = null;
        while (current != null && current.getKind() != ElementKind.PACKAGE && current.getKind() != ElementKind.MODULE) {
            if (current instanceof TypeElement te) {
                lastType = te;
            }
            current = current.getEnclosingElement();
        }
        return lastType;
    }

    private static Element resolveElement(Trees trees, TreePath path) {
        Element direct = trees.getElement(path);
        if (direct != null) {
            return direct;
        }
        Tree leaf = path.getLeaf();
        if (leaf instanceof IdentifierTree || leaf instanceof MemberSelectTree) {
            TreePath parent = path.getParentPath();
            if (parent != null) {
                Tree parentLeaf = parent.getLeaf();
                if (parentLeaf instanceof MethodInvocationTree || parentLeaf instanceof NewClassTree) {
                    Element parentEl = trees.getElement(parent);
                    if (parentEl != null) {
                        return parentEl;
                    }
                }
                if (parentLeaf instanceof ImportTree importTree) {
                    return trees.getElement(new TreePath(parent, importTree.getQualifiedIdentifier()));
                }
            }
        }
        return null;
    }

    private static TreePath findDeepestNodeAtOffset(
            CompilationUnitTree unit,
            SourcePositions positions,
            long offset
    ) {
        final TreePath[] best = new TreePath[1];
        final long[] bestSpan = {Long.MAX_VALUE};

        new TreePathScanner<Void, Void>() {
            @Override
            public Void scan(Tree tree, Void unused) {
                if (tree == null) {
                    return null;
                }
                long start = positions.getStartPosition(unit, tree);
                long end = positions.getEndPosition(unit, tree);
                if (start >= 0 && end < start && tree instanceof IdentifierTree id) {
                    end = start + id.getName().length();
                }
                if (start >= 0 && end >= start && offset >= start && offset <= end) {
                    long span = end - start;
                    if (span <= bestSpan[0]) {
                        bestSpan[0] = span;
                        TreePath parent = getCurrentPath();
                        best[0] = parent != null ? new TreePath(parent, tree) : new TreePath(unit);
                    }
                    return super.scan(tree, unused);
                }
                return null;
            }
        }.scan(unit, null);

        return best[0];
    }

    private static long toOffset(CompilationUnitTree unit, Position position) {
        LineMap lineMap = unit.getLineMap();
        if (lineMap == null) {
            return -1;
        }
        long targetLine = position.getLine() + 1L;
        long targetCol = position.getCharacter() + 1L;
        try {
            return lineMap.getPosition(targetLine, targetCol);
        } catch (Exception e) {
            return -1;
        }
    }

    private AnalysisSession createSession(URI targetUri, WorkspaceContext workspace) throws IOException {
        return getOrCreateSession(targetUri, workspace);
    }

    private AnalysisSession getOrCreateSession(URI targetUri, WorkspaceContext workspace) throws IOException {
        long rev = stateRevision.get();
        String wsKey = workspace != null && workspace.getWorkspaceId() != null
                ? workspace.getWorkspaceId()
                : targetUri.toString();

        CachedSnapshot snap = this.cachedSnapshot;
        if (snap != null && snap.revision() == rev && snap.workspaceKey().equals(wsKey)) {
            if (workspace != null || snap.targetUri().equals(targetUri)) {
                return snap.session();
            }
        }

        synchronized (compileLock) {
            rev = stateRevision.get();
            snap = this.cachedSnapshot;
            if (snap != null && snap.revision() == rev && snap.workspaceKey().equals(wsKey)) {
                if (workspace != null || snap.targetUri().equals(targetUri)) {
                    return snap.session();
                }
            }
            AnalysisSession fresh = createSessionFresh(targetUri, workspace, wsKey);
            this.cachedSnapshot = new CachedSnapshot(rev, wsKey, targetUri, fresh);
            return fresh;
        }
    }

    private AnalysisSession createSessionFresh(URI targetUri, WorkspaceContext workspace, String wsKey) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("System JavaCompiler not available (requires JDK, not JRE)");
        }

        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        StandardJavaFileManager fileManager = workspaceFileManagers.get(wsKey);
        if (fileManager == null) {
            fileManager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8);
            List<Path> classpath = workspace != null ? workspaceIndex.collectClasspath(workspace) : List.of();
            if (!classpath.isEmpty()) {
                List<File> cpFiles = classpath.stream().map(Path::toFile).toList();
                fileManager.setLocation(StandardLocation.CLASS_PATH, cpFiles);
            }
            List<Path> processorPath = workspace != null ? workspaceIndex.collectAnnotationProcessorPath(workspace) : List.of();
            if (hasAnnotationProcessors(processorPath)) {
                fileManager.setLocation(StandardLocation.ANNOTATION_PROCESSOR_PATH,
                        processorPath.stream().map(Path::toFile).toList());
            }
            workspaceFileManagers.put(wsKey, fileManager);
        }

        List<JavaFileObject> compilationUnits = new ArrayList<>();
        List<Path> sourceFiles = workspace != null
                ? workspaceIndex.collectAllJavaSourceFiles(workspace)
                : List.of(Path.of(targetUri));

        boolean targetIncluded = false;
        for (Path srcPath : sourceFiles) {
            URI srcUri = normalizeUri(srcPath.toUri());
            if (srcUri.equals(targetUri)) {
                targetIncluded = true;
            }
            compilationUnits.add(toJavaFileObject(srcUri, srcPath));
        }
        if (!targetIncluded) {
            compilationUnits.add(toJavaFileObject(targetUri, Path.of(targetUri)));
        }

        List<Path> processorPath = workspace != null ? workspaceIndex.collectAnnotationProcessorPath(workspace) : List.of();
        boolean hasProcessors = hasAnnotationProcessors(processorPath);
        Path aptTempDir = null;
        if (hasProcessors) {
            fileManager.setLocation(StandardLocation.ANNOTATION_PROCESSOR_PATH,
                    processorPath.stream().map(Path::toFile).toList());
            aptTempDir = Files.createTempDirectory("kb-apt-out-");
            fileManager.setLocation(StandardLocation.CLASS_OUTPUT, List.of(aptTempDir.toFile()));
            fileManager.setLocation(StandardLocation.SOURCE_OUTPUT, List.of(aptTempDir.toFile()));
        }

        List<String> baseOptions = new ArrayList<>();
        baseOptions.add("-Xlint:none");
        if (workspace != null && workspace.getTargetJavaVersion() != null) {
            String ver = normalizeReleaseVersion(workspace.getTargetJavaVersion());
            if (ver != null) {
                baseOptions.add("--release");
                baseOptions.add(ver);
            }
        }

        List<String> options = new ArrayList<>(baseOptions);
        options.add(hasProcessors ? "-proc:full" : "-proc:none");

        JavacTask task = (JavacTask) compiler.getTask(
                null, fileManager, diagnostics, options, null, compilationUnits
        );
        Iterable<? extends CompilationUnitTree> parsedUnits;
        try {
            parsedUnits = task.parse();
            task.analyze();
        } catch (Throwable aptFailure) {
            if (!hasProcessors) {
                deleteAptTempDir(aptTempDir);
                throw aptFailure;
            }
            // Graceful fallback if a legacy annotation processor is incompatible with runtime JDK
            System.err.println("[kb-java-server] Annotation processing failed, falling back to -proc:none: "
                    + aptFailure.getMessage());
            diagnostics = new DiagnosticCollector<>();
            List<String> fallbackOpts = new ArrayList<>(baseOptions);
            fallbackOpts.add("-proc:none");
            task = (JavacTask) compiler.getTask(
                    null, fileManager, diagnostics, fallbackOpts, null, compilationUnits
            );
            parsedUnits = task.parse();
            task.analyze();
        } finally {
            deleteAptTempDir(aptTempDir);
        }

        return new AnalysisSession(
                fileManager,
                diagnostics,
                parsedUnits,
                Trees.instance(task),
                task.getElements(),
                task.getTypes()
        );
    }

    private Optional<Location> resolveLombokGeneratedFieldLocation(
            AnalysisSession session,
            Element resolvedElement,
            TreePath declPath
    ) {
        if (!(resolvedElement instanceof ExecutableElement exec) || !(declPath.getLeaf() instanceof MethodTree mt)) {
            return Optional.empty();
        }
        String methodName = mt.getName().toString();
        String fieldName = extractAccessorFieldName(methodName);
        if (fieldName == null) {
            return Optional.empty();
        }
        CompilationUnitTree declUnit = declPath.getCompilationUnit();
        String sourceText = readCurrentContent(normalizeUri(declUnit.getSourceFile().toUri()));
        if (sourceText != null) {
            long startPos = session.positions().getStartPosition(declUnit, mt);
            if (startPos >= 0 && startPos < sourceText.length()) {
                int endCheck = (int) Math.min(sourceText.length(), startPos + 120);
                String snippet = sourceText.substring((int) startPos, endCheck);
                if (snippet.contains(methodName + "(") || snippet.contains(methodName + " (")) {
                    return Optional.empty(); // Real source method exists
                }
            }
        }
        return findFieldLocationInEnclosingClass(session, exec.getEnclosingElement(), fieldName);
    }

    private Optional<Location> resolveLombokFieldByEnclosingClass(
            AnalysisSession session,
            ExecutableElement exec
    ) {
        String fieldName = extractAccessorFieldName(exec.getSimpleName().toString());
        if (fieldName == null) {
            return Optional.empty();
        }
        return findFieldLocationInEnclosingClass(session, exec.getEnclosingElement(), fieldName);
    }

    private Optional<Location> findFieldLocationInEnclosingClass(
            AnalysisSession session,
            Element enclosingClass,
            String fieldName
    ) {
        if (enclosingClass == null) {
            return Optional.empty();
        }
        TreePath classPath = session.trees.getPath(enclosingClass);
        if (classPath == null || !(classPath.getLeaf() instanceof ClassTree ct)) {
            return Optional.empty();
        }
        CompilationUnitTree declUnit = classPath.getCompilationUnit();
        String unitText = readCurrentContent(normalizeUri(declUnit.getSourceFile().toUri()));
        LineMap lm = declUnit.getLineMap();
        for (Tree member : ct.getMembers()) {
            if (member instanceof VariableTree vt && vt.getName().toString().equals(fieldName)) {
                Range r = findDeclNameRange(declUnit, vt, session.positions(), lm, unitText, fieldName);
                return Optional.of(new Location(declUnit.getSourceFile().toUri().toString(), r));
            }
        }
        return Optional.empty();
    }

    private static String extractAccessorFieldName(String methodName) {
        if (methodName.startsWith("set") && methodName.length() > 3 && Character.isUpperCase(methodName.charAt(3))) {
            return Character.toLowerCase(methodName.charAt(3)) + methodName.substring(4);
        }
        if (methodName.startsWith("get") && methodName.length() > 3 && Character.isUpperCase(methodName.charAt(3))) {
            return Character.toLowerCase(methodName.charAt(3)) + methodName.substring(4);
        }
        if (methodName.startsWith("is") && methodName.length() > 2 && Character.isUpperCase(methodName.charAt(2))) {
            return Character.toLowerCase(methodName.charAt(2)) + methodName.substring(3);
        }
        return null;
    }

    private boolean hasAnnotationProcessors(List<Path> processorPath) {
        for (Path p : processorPath) {
            if (!Files.isRegularFile(p) || !p.toString().endsWith(".jar")) {
                continue;
            }
            boolean has = jarHasProcessorCache.computeIfAbsent(p, jarPath -> {
                try (java.util.jar.JarFile jar = new java.util.jar.JarFile(jarPath.toFile())) {
                    return jar.getJarEntry("META-INF/services/javax.annotation.processing.Processor") != null;
                } catch (IOException e) {
                    return false;
                }
            });
            if (has) {
                return true;
            }
        }
        return false;
    }

    private static void deleteAptTempDir(Path dir) {
        if (dir == null) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    AnalysisSession openSession(URI fileUri) throws IOException {
        URI normalizedUri = normalizeUri(fileUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(Path.of(normalizedUri)).orElse(null);
        return createSession(normalizedUri, workspace);
    }

    private JavaFileObject toJavaFileObject(URI uri, Path path) {
        String inMemory = openDocuments.get(uri);
        if (inMemory != null) {
            return new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return inMemory;
                }
            };
        }
        return new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) throws IOException {
                return Files.readString(path, StandardCharsets.UTF_8);
            }
        };
    }

    private static String normalizeReleaseVersion(String raw) {
        String trimmed = raw.trim();
        if (trimmed.startsWith("1.")) {
            trimmed = trimmed.substring(2);
        }
        try {
            int v = Integer.parseInt(trimmed);
            if (v >= 8 && v <= Runtime.version().feature()) {
                return String.valueOf(v);
            }
        } catch (NumberFormatException ignored) {
        }
        return null;
    }

    private static CompilationUnitTree findUnit(Iterable<? extends CompilationUnitTree> units, URI normalizedUri) {
        for (CompilationUnitTree unit : units) {
            if (normalizeUri(unit.getSourceFile().toUri()).equals(normalizedUri)) {
                return unit;
            }
        }
        return null;
    }

    private String readCurrentContent(URI normalizedUri) {
        String inMem = openDocuments.get(normalizedUri);
        if (inMem != null) {
            return inMem;
        }
        try {
            return Files.readString(Path.of(normalizedUri), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static String formatElementSignature(Element element) {
        if (element instanceof ExecutableElement exec) {
            String params = exec.getParameters().stream()
                    .map(p -> simplifyTypeName(p.asType().toString()) + " " + p.getSimpleName())
                    .reduce((a, b) -> a + ", " + b)
                    .orElse("");
            String name = exec.getKind() == ElementKind.CONSTRUCTOR
                    ? exec.getEnclosingElement().getSimpleName().toString()
                    : exec.getSimpleName().toString();
            String ret = exec.getKind() == ElementKind.CONSTRUCTOR
                    ? ""
                    : simplifyTypeName(exec.getReturnType().toString()) + " ";
            String owner = exec.getEnclosingElement() instanceof TypeElement te
                    ? te.getQualifiedName().toString() + "."
                    : "";
            return ret + owner + name + "(" + params + ")";
        }
        if (element instanceof VariableElement varEl) {
            return simplifyTypeName(varEl.asType().toString()) + " " + varEl.getSimpleName();
        }
        if (element instanceof TypeElement typeEl) {
            String kind = switch (typeEl.getKind()) {
                case INTERFACE -> "interface";
                case ENUM -> "enum";
                case ANNOTATION_TYPE -> "@interface";
                case RECORD -> "record";
                default -> "class";
            };
            return kind + " " + typeEl.getQualifiedName();
        }
        return element.toString();
    }

    private static String simplifyTypeName(String fqn) {
        return fqn.replace("java.lang.", "");
    }

    private static TreePath findEnclosingCall(TreePath path) {
        TreePath current = path;
        while (current != null) {
            Tree leaf = current.getLeaf();
            if (leaf instanceof MethodInvocationTree || leaf instanceof NewClassTree) {
                return current;
            }
            current = current.getParentPath();
        }
        return null;
    }

    private static int countActiveParameter(
            CompilationUnitTree unit,
            SourcePositions positions,
            Tree callTree,
            long offset
    ) {
        List<? extends ExpressionTree> args = callTree instanceof MethodInvocationTree mi
                ? mi.getArguments()
                : (callTree instanceof NewClassTree nc ? nc.getArguments() : List.of());
        int index = 0;
        for (ExpressionTree arg : args) {
            long argEnd = positions.getEndPosition(unit, arg);
            if (argEnd >= 0 && offset > argEnd) {
                index++;
            }
        }
        return index;
    }

    private static List<ExecutableElement> collectOverloads(ExecutableElement target) {
        if (!(target.getEnclosingElement() instanceof TypeElement owner)) {
            return List.of(target);
        }
        List<ExecutableElement> result = new ArrayList<>();
        for (Element enclosed : owner.getEnclosedElements()) {
            if (enclosed instanceof ExecutableElement exec
                    && exec.getSimpleName().equals(target.getSimpleName())) {
                result.add(exec);
            }
        }
        return result.isEmpty() ? List.of(target) : result;
    }

    private static SignatureInformation toSignatureInformation(ExecutableElement exec) {
        List<ParameterInformation> paramInfos = new ArrayList<>();
        StringBuilder paramsLabel = new StringBuilder();
        List<? extends VariableElement> params = exec.getParameters();
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) {
                paramsLabel.append(", ");
            }
            VariableElement p = params.get(i);
            String pLabel = simplifyTypeName(p.asType().toString()) + " " + p.getSimpleName();
            paramsLabel.append(pLabel);
            paramInfos.add(new ParameterInformation(pLabel));
        }
        String name = exec.getKind() == ElementKind.CONSTRUCTOR
                ? exec.getEnclosingElement().getSimpleName().toString()
                : exec.getSimpleName().toString();
        String label = name + "(" + paramsLabel + ")";
        SignatureInformation sig = new SignatureInformation(label);
        sig.setParameters(paramInfos);
        return sig;
    }

    private static int findAnnotationAtIndex(String beforeCursor) {
        int i = beforeCursor.length() - 1;
        while (i >= 0 && Character.isJavaIdentifierPart(beforeCursor.charAt(i))) {
            i--;
        }
        if (i >= 0 && beforeCursor.charAt(i) == '@') {
            if (i == 0 || !Character.isJavaIdentifierPart(beforeCursor.charAt(i - 1))) {
                return i;
            }
        }
        return -1;
    }

    private List<CompletionItem> completeAnnotations(URI normalizedUri, String sourceText, String prefix) {
        if (globalClassIndex == null) {
            return List.of();
        }
        String currentPkg = extractPackageName(sourceText);
        Set<String> existingImports = extractExistingImports(sourceText);
        List<GlobalClassIndex.ClassEntry> entries =
                globalClassIndex.searchAnnotationsByPrefix(prefix, currentPkg, 50);

        List<CompletionItem> items = new ArrayList<>(entries.size());
        int rank = 0;
        for (GlobalClassIndex.ClassEntry entry : entries) {
            CompletionItem item = new CompletionItem(entry.simpleName());
            item.setKind(CompletionItemKind.Interface);
            item.setDetail("@" + entry.fqn());
            item.setFilterText(entry.simpleName());
            item.setSortText(String.format("00_%02d_%s", rank++, entry.simpleName()));

            if ("java.lang.SuppressWarnings".equals(entry.fqn())) {
                item.setInsertText("SuppressWarnings(\"$1\")");
                item.setInsertTextFormat(InsertTextFormat.Snippet);
            } else {
                item.setInsertText(entry.simpleName());
            }

            if (needsImport(entry.packageName(), entry.fqn(), currentPkg, existingImports)) {
                TextEdit importEdit = createImportEdit(sourceText, entry.fqn());
                if (importEdit != null) {
                    item.setAdditionalTextEdits(List.of(importEdit));
                }
            }
            items.add(item);
        }
        return items;
    }

    private static int findMemberDotIndex(String beforeCursor) {
        int i = beforeCursor.length() - 1;
        while (i >= 0 && Character.isJavaIdentifierPart(beforeCursor.charAt(i))) {
            i--;
        }
        if (i >= 0 && beforeCursor.charAt(i) == '.') {
            return i;
        }
        return -1;
    }

    private static String extractTrailingIdentifier(String beforeCursor) {
        int i = beforeCursor.length() - 1;
        while (i >= 0 && Character.isJavaIdentifierPart(beforeCursor.charAt(i))) {
            i--;
        }
        return beforeCursor.substring(i + 1);
    }

    private List<CompletionItem> completeMembers(
            URI normalizedUri,
            String source,
            int lineIdx,
            int dotIdx,
            String prefix
    ) {
        // Patch `.prefix` into `.__kb()` (plus `;` if end of line) so javac attributes the receiver cleanly.
        String[] lines = source.split("\n", -1);
        String originalLine = lines[lineIdx];
        String receiverPart = originalLine.substring(0, dotIdx);
        String restPart = originalLine.substring(Math.min(originalLine.length(), dotIdx + 1 + prefix.length()));
        String suffix = restPart.isBlank() ? ".__kb();" : (restPart.stripLeading().startsWith("(") ? ".__kb" + restPart : ".__kb()" + restPart);
        lines[lineIdx] = receiverPart + suffix;
        String patchedSource = String.join("\n", lines);

        String previous = openDocuments.get(normalizedUri);
        openDocuments.put(normalizedUri, patchedSource);
        try {
            Path targetPath = Path.of(normalizedUri);
            WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);
            try (AnalysisSession session = createSession(normalizedUri, workspace)) {
                if (session == null) {
                    return List.of();
                }
                CompilationUnitTree targetUnit = findUnit(session.units, normalizedUri);
                if (targetUnit == null) {
                    return List.of();
                }

                final TreePath[] foundReceiver = new TreePath[1];
                new TreePathScanner<Void, Void>() {
                    @Override
                    public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                        if ("__kb".equals(node.getIdentifier().toString())) {
                            foundReceiver[0] = new TreePath(getCurrentPath(), node.getExpression());
                        }
                        return super.visitMemberSelect(node, unused);
                    }
                }.scan(targetUnit, null);

                TreePath receiverPath = foundReceiver[0];
                if (receiverPath == null) {
                    return List.of();
                }

                Element receiverEl = session.trees.getElement(receiverPath);
                boolean staticOnly = receiverEl instanceof TypeElement;
                TypeMirror type = session.trees.getTypeMirror(receiverPath);
                if (!(type instanceof DeclaredType declaredType)
                        || !(declaredType.asElement() instanceof TypeElement typeElement)) {
                    return List.of();
                }

                return buildMemberCompletions(session.elements, typeElement, staticOnly, prefix);
            }
        } catch (Exception e) {
            System.err.println("[kb-java-server] completeMembers failed: " + e.getMessage());
            return List.of();
        } finally {
            if (previous != null) {
                openDocuments.put(normalizedUri, previous);
            } else {
                openDocuments.remove(normalizedUri);
            }
        }
    }

    private static List<CompletionItem> buildMemberCompletions(
            Elements elements,
            TypeElement owner,
            boolean staticOnly,
            String prefix
    ) {
        String lowerPrefix = prefix.toLowerCase(Locale.ROOT);
        List<CompletionItem> items = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();

        for (Element member : elements.getAllMembers(owner)) {
            if (member.getModifiers().contains(Modifier.PRIVATE)) {
                continue;
            }
            if (staticOnly && !member.getModifiers().contains(Modifier.STATIC)) {
                continue;
            }
            String name = member.getSimpleName().toString();
            if (name.equals("<init>") || name.equals("<clinit>")) {
                continue;
            }
            if (!lowerPrefix.isEmpty() && !name.toLowerCase(Locale.ROOT).startsWith(lowerPrefix)) {
                continue;
            }

            if (member instanceof ExecutableElement exec) {
                String params = exec.getParameters().stream()
                        .map(p -> simplifyTypeName(p.asType().toString()) + " " + p.getSimpleName())
                        .reduce((a, b) -> a + ", " + b)
                        .orElse("");
                String key = name + "(" + params + ")";
                if (!seen.add(key)) {
                    continue;
                }
                CompletionItem item = new CompletionItem(name + "(" + params + ")");
                item.setKind(CompletionItemKind.Method);
                item.setDetail(simplifyTypeName(exec.getReturnType().toString()));
                item.setFilterText(name);
                if (exec.getParameters().isEmpty()) {
                    item.setInsertText(name + "()");
                } else {
                    item.setInsertText(name + "($1)");
                    item.setInsertTextFormat(InsertTextFormat.Snippet);
                }
                items.add(item);
            } else if (member instanceof VariableElement field) {
                if (!seen.add("F:" + name)) {
                    continue;
                }
                CompletionItem item = new CompletionItem(name);
                item.setKind(member.getModifiers().contains(Modifier.FINAL)
                        && member.getModifiers().contains(Modifier.STATIC)
                        ? CompletionItemKind.Constant
                        : CompletionItemKind.Field);
                item.setDetail(simplifyTypeName(field.asType().toString()));
                items.add(item);
            }
        }
        return items;
    }

    private List<CompletionItem> completeInScope(URI normalizedUri, Position position, String prefix) {
        String lowerPrefix = prefix.toLowerCase(Locale.ROOT);
        List<CompletionItem> items = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();

        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);
        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session != null) {
                CompilationUnitTree targetUnit = findUnit(session.units, normalizedUri);
                if (targetUnit != null) {
                    new TreePathScanner<Void, Void>() {
                        @Override
                        public Void visitVariable(VariableTree node, Void unused) {
                            String n = node.getName().toString();
                            if (!n.contains("<") && matchesPrefix(n, lowerPrefix) && seen.add("V:" + n)) {
                                CompletionItem item = new CompletionItem(n);
                                item.setKind(CompletionItemKind.Variable);
                                items.add(item);
                            }
                            return super.visitVariable(node, unused);
                        }

                        @Override
                        public Void visitMethod(MethodTree node, Void unused) {
                            String n = node.getName().toString();
                            if (!"<init>".equals(n) && matchesPrefix(n, lowerPrefix) && seen.add("M:" + n)) {
                                CompletionItem item = new CompletionItem(n);
                                item.setKind(CompletionItemKind.Method);
                                item.setInsertText(node.getParameters().isEmpty() ? n + "()" : n + "($1)");
                                item.setInsertTextFormat(InsertTextFormat.Snippet);
                                items.add(item);
                            }
                            return super.visitMethod(node, unused);
                        }

                        @Override
                        public Void visitClass(ClassTree node, Void unused) {
                            String n = node.getSimpleName().toString();
                            if (!n.isEmpty() && !n.contains("<") && matchesPrefix(n, lowerPrefix) && seen.add("C:" + n)) {
                                CompletionItem item = new CompletionItem(n);
                                item.setKind(CompletionItemKind.Class);
                                items.add(item);
                            }
                            return super.visitClass(node, unused);
                        }
                    }.scan(targetUnit, null);
                }
            }
        } catch (Exception ignored) {
        }

        for (String kw : JAVA_KEYWORDS) {
            if (matchesPrefix(kw, lowerPrefix) && seen.add("K:" + kw)) {
                CompletionItem item = new CompletionItem(kw);
                item.setKind(CompletionItemKind.Keyword);
                items.add(item);
            }
        }

        // Global class completion with auto-import additionalTextEdits (Top 50)
        if (!prefix.isEmpty() && globalClassIndex != null) {
            String sourceText = readCurrentContent(normalizedUri);
            String currentPkg = extractPackageName(sourceText);
            Set<String> existingImports = extractExistingImports(sourceText);
            for (GlobalClassIndex.ClassEntry entry : globalClassIndex.searchByPrefix(prefix, currentPkg, 50)) {
                if (!seen.add("G:" + entry.fqn())) {
                    continue;
                }
                CompletionItem item = new CompletionItem(entry.simpleName());
                item.setKind(CompletionItemKind.Class);
                item.setDetail(entry.fqn());
                item.setInsertText(entry.simpleName());
                item.setFilterText(entry.simpleName());
                if (needsImport(entry.packageName(), entry.fqn(), currentPkg, existingImports)) {
                    TextEdit importEdit = createImportEdit(sourceText, entry.fqn());
                    if (importEdit != null) {
                        item.setAdditionalTextEdits(List.of(importEdit));
                    }
                }
                items.add(item);
            }
        }
        return items;
    }

    public List<TextEdit> rangeFormat(URI fileUri, Range range, FormattingOptions options) {
        URI normalizedUri = normalizeUri(fileUri);
        String source = readCurrentContent(normalizedUri);
        if (source == null) {
            return List.of();
        }
        List<TextEdit> fullEdits = JavaCodeFormatter.format(source, options);
        if (fullEdits.isEmpty() || range == null) {
            return fullEdits;
        }
        String formatted = fullEdits.get(0).getNewText();
        String[] origLines = source.replace("\r\n", "\n").split("\n", -1);
        String[] fmtLines = formatted.split("\n", -1);
        int startLine = Math.max(0, range.getStart().getLine());
        int endLine = Math.min(Math.min(origLines.length - 1, fmtLines.length - 1), range.getEnd().getLine());
        if (startLine > endLine) {
            return List.of();
        }
        StringBuilder replacement = new StringBuilder();
        for (int i = startLine; i <= endLine; i++) {
            if (i > startLine) {
                replacement.append("\n");
            }
            replacement.append(fmtLines[i]);
        }
        Range editRange = new Range(
                new Position(startLine, 0),
                new Position(endLine, origLines[endLine].length())
        );
        return List.of(new TextEdit(editRange, replacement.toString()));
    }

    private static boolean matchesPrefix(String candidate, String lowerPrefix) {
        return lowerPrefix.isEmpty() || candidate.toLowerCase(Locale.ROOT).startsWith(lowerPrefix);
    }

    private static final List<String> JAVA_KEYWORDS = List.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
            "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
            "finally", "float", "for", "if", "implements", "import", "instanceof", "int",
            "interface", "long", "new", "package", "private", "protected", "public", "record",
            "return", "sealed", "short", "static", "super", "switch", "synchronized", "this",
            "throw", "throws", "try", "var", "void", "while", "yield"
    );

    private static DocumentSymbol buildClassSymbol(
            CompilationUnitTree unit,
            ClassTree ct,
            SourcePositions positions,
            LineMap lm
    ) {
        String name = ct.getSimpleName().isEmpty() ? "<anonymous>" : ct.getSimpleName().toString();
        SymbolKind kind = switch (ct.getKind()) {
            case INTERFACE -> SymbolKind.Interface;
            case ENUM -> SymbolKind.Enum;
            case ANNOTATION_TYPE -> SymbolKind.Interface;
            default -> SymbolKind.Class;
        };
        Range range = toRange(unit, ct, positions, lm);
        DocumentSymbol sym = new DocumentSymbol(name, kind, range, range);
        List<DocumentSymbol> children = new ArrayList<>();
        for (Tree member : ct.getMembers()) {
            if (member instanceof ClassTree nested) {
                children.add(buildClassSymbol(unit, nested, positions, lm));
            } else if (member instanceof MethodTree mt) {
                String mName = mt.getName().toString();
                if ("<init>".equals(mName)) {
                    mName = name;
                }
                Range mRange = toRange(unit, mt, positions, lm);
                SymbolKind mKind = mt.getReturnType() == null ? SymbolKind.Constructor : SymbolKind.Method;
                children.add(new DocumentSymbol(mName, mKind, mRange, mRange));
            } else if (member instanceof VariableTree vt) {
                Range vRange = toRange(unit, vt, positions, lm);
                children.add(new DocumentSymbol(vt.getName().toString(), SymbolKind.Field, vRange, vRange));
            }
        }
        sym.setChildren(children);
        return sym;
    }

    private static Range toRange(CompilationUnitTree unit, Tree tree, SourcePositions positions, LineMap lm) {
        long start = positions.getStartPosition(unit, tree);
        long end = positions.getEndPosition(unit, tree);
        if (start < 0) {
            return new Range(new Position(0, 0), new Position(0, 0));
        }
        Position s = new Position(
                (int) Math.max(0, lm.getLineNumber(start) - 1),
                (int) Math.max(0, lm.getColumnNumber(start) - 1)
        );
        Position e = end >= start
                ? new Position(
                        (int) Math.max(0, lm.getLineNumber(end) - 1),
                        (int) Math.max(0, lm.getColumnNumber(end) - 1))
                : s;
        return new Range(s, e);
    }

    private static Element findElementAt(AnalysisSession session, URI normalizedUri, Position position) {
        CompilationUnitTree unit = findUnit(session.units, normalizedUri);
        if (unit == null) {
            return null;
        }
        long offset = toOffset(unit, position);
        if (offset < 0) {
            return null;
        }
        TreePath path = findDeepestNodeAtOffset(unit, session.positions(), offset);
        if (path == null) {
            return null;
        }
        return resolveElement(session.trees, path);
    }

    private static Range findMemberIdentifierRange(
            CompilationUnitTree unit,
            MemberSelectTree node,
            SourcePositions positions,
            LineMap lm,
            String sourceText,
            String name
    ) {
        if (sourceText != null) {
            long exprEnd = positions.getEndPosition(unit, node.getExpression());
            long nodeEnd = positions.getEndPosition(unit, node);
            if (exprEnd >= 0 && nodeEnd >= exprEnd) {
                int from = (int) Math.min(exprEnd, sourceText.length());
                int idx = sourceText.indexOf(name, from);
                if (idx >= from && idx + name.length() <= nodeEnd) {
                    Position s = new Position((int) Math.max(0, lm.getLineNumber(idx) - 1),
                            (int) Math.max(0, lm.getColumnNumber(idx) - 1));
                    Position e = new Position(s.getLine(), s.getCharacter() + name.length());
                    return new Range(s, e);
                }
            }
        }
        return toRange(unit, node, positions, lm);
    }

    private static Range findDeclNameRange(
            CompilationUnitTree unit,
            Tree node,
            SourcePositions positions,
            LineMap lm,
            String sourceText,
            String name
    ) {
        if (sourceText != null && name != null && !name.isEmpty()) {
            long declStart = positions.getStartPosition(unit, node);
            if (declStart >= 0 && declStart < sourceText.length()) {
                int from = (int) declStart;
                int limit = Math.min(sourceText.length(), from + 200);
                String window = sourceText.substring(from, limit);
                int idx = 0;
                while ((idx = window.indexOf(name, idx)) >= 0) {
                    boolean leftOk = idx == 0 || !Character.isJavaIdentifierPart(window.charAt(idx - 1));
                    int after = idx + name.length();
                    boolean rightOk = after >= window.length() || !Character.isJavaIdentifierPart(window.charAt(after));
                    if (leftOk && rightOk) {
                        int absStart = from + idx;
                        Position s = new Position((int) Math.max(0, lm.getLineNumber(absStart) - 1),
                                (int) Math.max(0, lm.getColumnNumber(absStart) - 1));
                        Position e = new Position(s.getLine(), s.getCharacter() + name.length());
                        return new Range(s, e);
                    }
                    idx += name.length();
                }
            }
        }
        return toRange(unit, node, positions, lm);
    }

    private static String findEnclosingClassName(TreePath path) {
        TreePath cur = path.getParentPath();
        while (cur != null) {
            if (cur.getLeaf() instanceof ClassTree ct) {
                return ct.getSimpleName().toString();
            }
            cur = cur.getParentPath();
        }
        return "";
    }

    private static List<Location> deduplicateLocations(List<Location> locations) {
        Map<String, Location> map = new java.util.LinkedHashMap<>();
        for (Location l : locations) {
            String key = l.getUri() + "#" + l.getRange().getStart().getLine() + ":" + l.getRange().getStart().getCharacter();
            map.putIfAbsent(key, l);
        }
        return new ArrayList<>(map.values());
    }

    private static String extractJavadocBeforeLine(String source, int line) {
        if (source == null || line <= 0) {
            return null;
        }
        String[] lines = source.split("\n", -1);
        int idx = Math.min(line - 1, lines.length - 1);
        while (idx >= 0 && (lines[idx].isBlank() || lines[idx].strip().startsWith("@"))) {
            idx--;
        }
        if (idx < 0 || !lines[idx].strip().endsWith("*/")) {
            return null;
        }
        int endLine = idx;
        while (idx >= 0 && !lines[idx].strip().startsWith("/**")) {
            if (lines[idx].strip().startsWith("/*")) {
                return null;
            }
            idx--;
        }
        if (idx < 0) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = idx; i <= endLine; i++) {
            String cleaned = lines[i].strip()
                    .replaceAll("^/\\*\\*", "")
                    .replaceAll("\\*/$", "")
                    .replaceAll("^\\*", "")
                    .strip();
            if (!cleaned.isEmpty()) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(cleaned);
            }
        }
        return sb.toString();
    }

    static String extractPackageName(String sourceText) {
        if (sourceText == null) return "";
        for (String line : sourceText.split("\n")) {
            String t = line.strip();
            if (t.startsWith("package ") && t.endsWith(";")) {
                return t.substring("package ".length(), t.length() - 1).strip();
            }
            if (t.startsWith("public ") || t.startsWith("class ") || t.startsWith("interface ")) {
                break;
            }
        }
        return "";
    }

    static Set<String> extractExistingImports(String sourceText) {
        Set<String> set = new java.util.HashSet<>();
        if (sourceText == null) return set;
        for (String line : sourceText.split("\n")) {
            String t = line.strip();
            if (t.startsWith("import ") && t.endsWith(";")) {
                set.add(t.substring("import ".length(), t.length() - 1).strip());
            }
        }
        return set;
    }

    static boolean needsImport(String pkg, String fqn, String currentPkg, Set<String> existingImports) {
        if (pkg == null || pkg.isEmpty() || "java.lang".equals(pkg) || pkg.equals(currentPkg)) {
            return false;
        }
        if (existingImports.contains(fqn) || existingImports.contains(pkg + ".*")) {
            return false;
        }
        return true;
    }

    static TextEdit createImportEdit(String sourceText, String fqn) {
        if (sourceText == null) return null;
        String[] lines = sourceText.split("\n", -1);
        int insertLine = 0;
        int lastImportLine = -1;
        int packageLine = -1;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].strip();
            if (t.startsWith("package ")) {
                packageLine = i;
            } else if (t.startsWith("import ")) {
                lastImportLine = i;
            } else if (t.startsWith("public ") || t.startsWith("class ")
                    || t.startsWith("interface ") || t.startsWith("enum ") || t.startsWith("@")) {
                break;
            }
        }
        String prefix = "";
        if (lastImportLine >= 0) {
            insertLine = lastImportLine + 1;
        } else if (packageLine >= 0) {
            insertLine = packageLine + 1;
            prefix = "\n";
        }
        Position pos = new Position(insertLine, 0);
        return new TextEdit(new Range(pos, pos), prefix + "import " + fqn + ";\n");
    }

    private static DiagnosticSeverity mapSeverity(Diagnostic.Kind kind) {
        return switch (kind) {
            case ERROR -> DiagnosticSeverity.Error;
            case WARNING, MANDATORY_WARNING -> DiagnosticSeverity.Warning;
            case NOTE -> DiagnosticSeverity.Information;
            default -> DiagnosticSeverity.Hint;
        };
    }

    private static URI normalizeUri(URI uri) {
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return Path.of(uri).toAbsolutePath().normalize().toUri();
        }
        return uri;
    }

    Optional<Location> resolveExternalLocationPublic(AnalysisSession session, Element element) throws IOException {
        return resolveExternalLocation(session, element);
    }

    static URI normalizeUriPublic(URI uri) {
        return normalizeUri(uri);
    }

    static CompilationUnitTree findUnitPublic(Iterable<? extends CompilationUnitTree> units, URI normalizedUri) {
        return findUnit(units, normalizedUri);
    }

    static long toOffsetPublic(CompilationUnitTree unit, Position position) {
        return toOffset(unit, position);
    }

    static TreePath findDeepestNodeAtOffsetPublic(CompilationUnitTree unit, SourcePositions positions, long offset) {
        return findDeepestNodeAtOffset(unit, positions, offset);
    }

    static Element resolveElementPublic(Trees trees, TreePath path) {
        return resolveElement(trees, path);
    }

    static Element findElementAtPublic(AnalysisSession session, URI normalizedUri, Position position) {
        return findElementAt(session, normalizedUri, position);
    }

    static Range toRangePublic(CompilationUnitTree unit, Tree tree, SourcePositions positions, LineMap lm) {
        return toRange(unit, tree, positions, lm);
    }

    static Range findMemberIdentifierRangePublic(
            CompilationUnitTree unit,
            MemberSelectTree node,
            SourcePositions positions,
            LineMap lm,
            String sourceText,
            String name
    ) {
        return findMemberIdentifierRange(unit, node, positions, lm, sourceText, name);
    }

    static Range findDeclNameRangePublic(
            CompilationUnitTree unit,
            Tree node,
            SourcePositions positions,
            LineMap lm,
            String sourceText,
            String name
    ) {
        return findDeclNameRange(unit, node, positions, lm, sourceText, name);
    }

    record AnalysisSession(
            StandardJavaFileManager fileManager,
            DiagnosticCollector<JavaFileObject> diagnostics,
            Iterable<? extends CompilationUnitTree> units,
            Trees trees,
            Elements elements,
            Types types
    ) implements AutoCloseable {
        SourcePositions positions() {
            return trees.getSourcePositions();
        }

        @Override
        public void close() {
            // FileManager is cached per workspace for millisecond response
        }
    }
}
