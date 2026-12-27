package dev.kblang.semantic;

import com.sun.source.tree.BlockTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.DocumentHighlight;
import org.eclipse.lsp4j.DocumentHighlightKind;
import org.eclipse.lsp4j.FoldingRange;
import org.eclipse.lsp4j.FoldingRangeKind;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SelectionRange;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TypeHierarchyItem;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Implements IDEA-parity Java LSP features: {@code documentHighlight}, {@code selectionRange},
 * {@code foldingRange}, {@code typeDefinition}, {@code callHierarchy}, {@code typeHierarchy}, and {@code codeLens}.
 */
public final class JavaIdeaFeatures {

    private JavaIdeaFeatures() {
    }

    public static List<DocumentHighlight> documentHighlight(JavaCompilerEngine engine, URI fileUri, Position pos) {
        URI normalized = JavaCompilerEngine.normalizeUriPublic(fileUri);
        try (JavaCompilerEngine.AnalysisSession session = engine.openSession(normalized)) {
            if (session == null) return List.of();
            CompilationUnitTree unit = JavaCompilerEngine.findUnitPublic(session.units(), normalized);
            if (unit == null) return List.of();
            long offset = JavaCompilerEngine.toOffsetPublic(unit, pos);
            if (offset < 0) return List.of();
            TreePath path = JavaCompilerEngine.findDeepestNodeAtOffsetPublic(unit, session.positions(), offset);
            if (path == null) return List.of();
            Element target = JavaCompilerEngine.resolveElementPublic(session.trees(), path);
            if (target == null) return List.of();

            String targetName = target.getKind() == ElementKind.CONSTRUCTOR
                    ? target.getEnclosingElement().getSimpleName().toString()
                    : target.getSimpleName().toString();
            String unitText = engine.getDocumentContent(normalized);
            LineMap lm = unit.getLineMap();
            List<DocumentHighlight> highlights = new ArrayList<>();

            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitIdentifier(IdentifierTree node, Void unused) {
                    if (node.getName().toString().equals(targetName)
                            && target.equals(session.trees().getElement(getCurrentPath()))) {
                        highlights.add(new DocumentHighlight(
                                JavaCompilerEngine.toRangePublic(unit, node, session.positions(), lm),
                                DocumentHighlightKind.Read));
                    }
                    return super.visitIdentifier(node, unused);
                }

                @Override
                public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                    if (node.getIdentifier().toString().equals(targetName)
                            && target.equals(session.trees().getElement(getCurrentPath()))) {
                        highlights.add(new DocumentHighlight(
                                JavaCompilerEngine.findMemberIdentifierRangePublic(
                                        unit, node, session.positions(), lm, unitText, targetName),
                                DocumentHighlightKind.Read));
                    }
                    return super.visitMemberSelect(node, unused);
                }

                @Override
                public Void visitMemberReference(MemberReferenceTree node, Void unused) {
                    boolean matchesName = node.getMode() == MemberReferenceTree.ReferenceMode.INVOKE
                            ? node.getName().toString().equals(targetName)
                            : target.getKind() == ElementKind.CONSTRUCTOR;
                    if (matchesName && target.equals(session.trees().getElement(getCurrentPath()))) {
                        Range r = JavaCompilerEngine.findMemberReferenceNameRangePublic(
                                unit, node, session.positions(), lm, unitText);
                        if (r != null) {
                            highlights.add(new DocumentHighlight(r, DocumentHighlightKind.Read));
                        }
                    }
                    return super.visitMemberReference(node, unused);
                }

                @Override
                public Void visitVariable(VariableTree node, Void unused) {
                    if (node.getName().toString().equals(targetName)
                            && target.equals(session.trees().getElement(getCurrentPath()))) {
                        highlights.add(new DocumentHighlight(
                                JavaCompilerEngine.findDeclNameRangePublic(
                                        unit, node, session.positions(), lm, unitText, targetName),
                                DocumentHighlightKind.Write));
                    }
                    return super.visitVariable(node, unused);
                }

                @Override
                public Void visitMethod(MethodTree node, Void unused) {
                    if (node.getName().toString().equals(targetName)
                            && target.equals(session.trees().getElement(getCurrentPath()))) {
                        highlights.add(new DocumentHighlight(
                                JavaCompilerEngine.findDeclNameRangePublic(
                                        unit, node, session.positions(), lm, unitText, targetName),
                                DocumentHighlightKind.Text));
                    }
                    return super.visitMethod(node, unused);
                }

                @Override
                public Void visitClass(ClassTree node, Void unused) {
                    if (node.getSimpleName().toString().equals(targetName)
                            && target.equals(session.trees().getElement(getCurrentPath()))) {
                        highlights.add(new DocumentHighlight(
                                JavaCompilerEngine.findDeclNameRangePublic(
                                        unit, node, session.positions(), lm, unitText, targetName),
                                DocumentHighlightKind.Text));
                    }
                    return super.visitClass(node, unused);
                }
            }.scan(unit, null);
            return highlights;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<SelectionRange> selectionRange(
            JavaCompilerEngine engine,
            URI fileUri,
            List<Position> positionsList
    ) {
        if (positionsList == null || positionsList.isEmpty()) return List.of();
        URI normalized = JavaCompilerEngine.normalizeUriPublic(fileUri);
        try (JavaCompilerEngine.AnalysisSession session = engine.openSession(normalized)) {
            if (session == null) return List.of();
            CompilationUnitTree unit = JavaCompilerEngine.findUnitPublic(session.units(), normalized);
            if (unit == null) return List.of();
            LineMap lm = unit.getLineMap();
            List<SelectionRange> results = new ArrayList<>(positionsList.size());

            for (Position pos : positionsList) {
                long offset = JavaCompilerEngine.toOffsetPublic(unit, pos);
                TreePath path = offset >= 0
                        ? JavaCompilerEngine.findDeepestNodeAtOffsetPublic(unit, session.positions(), offset)
                        : null;
                if (path == null) {
                    results.add(new SelectionRange(new Range(pos, pos), null));
                    continue;
                }
                List<Range> chain = new ArrayList<>();
                TreePath cur = path;
                while (cur != null) {
                    Range r = JavaCompilerEngine.toRangePublic(unit, cur.getLeaf(), session.positions(), lm);
                    if (chain.isEmpty() || !chain.get(chain.size() - 1).equals(r)) {
                        chain.add(r);
                    }
                    cur = cur.getParentPath();
                }
                SelectionRange parent = null;
                for (int i = chain.size() - 1; i >= 0; i--) {
                    parent = new SelectionRange(chain.get(i), parent);
                }
                results.add(parent);
            }
            return results;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<FoldingRange> foldingRange(JavaCompilerEngine engine, URI fileUri) {
        URI normalized = JavaCompilerEngine.normalizeUriPublic(fileUri);
        String source = engine.getDocumentContent(normalized);
        if (source == null) return List.of();
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) return List.of();

        JavaFileObject fo = new SimpleJavaFileObject(normalized, JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        try {
            JavacTask task = (JavacTask) compiler.getTask(null, null, d -> {}, List.of(), null, List.of(fo));
            Iterable<? extends CompilationUnitTree> units = task.parse();
            SourcePositions sp = Trees.instance(task).getSourcePositions();
            List<FoldingRange> ranges = new ArrayList<>();

            for (CompilationUnitTree unit : units) {
                LineMap lm = unit.getLineMap();
                // Fold imports block
                List<? extends ImportTree> imports = unit.getImports();
                if (imports.size() > 1) {
                    long s = sp.getStartPosition(unit, imports.get(0));
                    long e = sp.getEndPosition(unit, imports.get(imports.size() - 1));
                    if (s >= 0 && e > s) {
                        FoldingRange fr = new FoldingRange((int) (lm.getLineNumber(s) - 1),
                                (int) (lm.getLineNumber(e) - 1));
                        fr.setKind(FoldingRangeKind.Imports);
                        ranges.add(fr);
                    }
                }
                new TreePathScanner<Void, Void>() {
                    @Override
                    public Void visitClass(ClassTree node, Void unused) {
                        addFold(unit, node, sp, lm, FoldingRangeKind.Region, ranges);
                        return super.visitClass(node, unused);
                    }

                    @Override
                    public Void visitMethod(MethodTree node, Void unused) {
                        addFold(unit, node, sp, lm, FoldingRangeKind.Region, ranges);
                        return super.visitMethod(node, unused);
                    }

                    @Override
                    public Void visitBlock(BlockTree node, Void unused) {
                        if (!(getCurrentPath().getParentPath() != null
                                && getCurrentPath().getParentPath().getLeaf() instanceof MethodTree)) {
                            addFold(unit, node, sp, lm, FoldingRangeKind.Region, ranges);
                        }
                        return super.visitBlock(node, unused);
                    }
                }.scan(unit, null);
            }
            return ranges;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<Location> typeDefinition(JavaCompilerEngine engine, URI fileUri, Position pos) {
        URI normalized = JavaCompilerEngine.normalizeUriPublic(fileUri);
        try (JavaCompilerEngine.AnalysisSession session = engine.openSession(normalized)) {
            if (session == null) return List.of();
            CompilationUnitTree unit = JavaCompilerEngine.findUnitPublic(session.units(), normalized);
            if (unit == null) return List.of();
            long offset = JavaCompilerEngine.toOffsetPublic(unit, pos);
            if (offset < 0) return List.of();
            TreePath path = JavaCompilerEngine.findDeepestNodeAtOffsetPublic(unit, session.positions(), offset);
            if (path == null) return List.of();

            TypeMirror tm = session.trees().getTypeMirror(path);
            if (!(tm instanceof DeclaredType dt) || !(dt.asElement() instanceof TypeElement te)) {
                return List.of();
            }
            TreePath declPath = session.trees().getPath(te);
            if (declPath != null) {
                CompilationUnitTree declUnit = declPath.getCompilationUnit();
                String declText = engine.getDocumentContent(
                        JavaCompilerEngine.normalizeUriPublic(declUnit.getSourceFile().toUri()));
                Range r = JavaCompilerEngine.findDeclNameRangePublic(
                        declUnit, declPath.getLeaf(), session.positions(),
                        declUnit.getLineMap(), declText, te.getSimpleName().toString());
                return List.of(new Location(declUnit.getSourceFile().toUri().toString(), r));
            }
            Optional<Location> wsLoc = engine.resolveWorkspaceLocationPublic(session, te);
            if (wsLoc.isPresent()) {
                return List.of(wsLoc.get());
            }
            Optional<Location> ext = engine.resolveExternalLocationPublic(session, te);
            return ext.map(List::of).orElse(List.of());
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<CallHierarchyItem> prepareCallHierarchy(
            JavaCompilerEngine engine,
            URI fileUri,
            Position pos
    ) {
        URI normalized = JavaCompilerEngine.normalizeUriPublic(fileUri);
        try (JavaCompilerEngine.AnalysisSession session = engine.openSession(normalized)) {
            if (session == null) return List.of();
            Element el = JavaCompilerEngine.findElementAtPublic(session, normalized, pos);
            if (!(el instanceof ExecutableElement exec)) return List.of();
            TreePath declPath = session.trees().getPath(exec);
            if (declPath != null) {
                return List.of(toCallHierarchyItem(engine, session, exec, declPath));
            }
            Optional<Location> wsLoc = engine.resolveWorkspaceLocationPublic(session, exec);
            if (wsLoc.isPresent()) {
                CallHierarchyItem item = new CallHierarchyItem(
                        exec.getSimpleName().toString(),
                        exec.getKind() == ElementKind.CONSTRUCTOR ? SymbolKind.Constructor : SymbolKind.Method,
                        wsLoc.get().getUri(),
                        wsLoc.get().getRange(),
                        wsLoc.get().getRange()
                );
                item.setDetail(exec.getEnclosingElement() != null ? exec.getEnclosingElement().getSimpleName().toString() : null);
                return List.of(item);
            }
            return List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<CallHierarchyIncomingCall> incomingCalls(
            JavaCompilerEngine engine,
            CallHierarchyItem item
    ) {
        if (item == null || item.getUri() == null) return List.of();
        URI normalized = JavaCompilerEngine.normalizeUriPublic(URI.create(item.getUri()));
        String searchToken = item.getName();
        if (searchToken != null && searchToken.contains("(")) {
            searchToken = searchToken.substring(0, searchToken.indexOf('('));
        }
        try (JavaCompilerEngine.AnalysisSession session = engine.openMultiFileSession(normalized, searchToken)) {
            if (session == null) return List.of();
            Element target = JavaCompilerEngine.findElementAtPublic(session, normalized, item.getSelectionRange().getStart());
            if (!(target instanceof ExecutableElement targetExec)) return List.of();

            String targetName = targetExec.getSimpleName().toString();
            Map<CallHierarchyItem, List<Range>> grouped = new LinkedHashMap<>();

            for (CompilationUnitTree unit : session.units()) {
                LineMap lm = unit.getLineMap();
                new TreePathScanner<Void, Void>() {
                    @Override
                    public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
                        Element invoked = session.trees().getElement(getCurrentPath());
                        if (targetExec.equals(invoked)) {
                            TreePath enclosingMethodPath = findEnclosingMethod(getCurrentPath());
                            if (enclosingMethodPath != null) {
                                Element callerEl = session.trees().getElement(enclosingMethodPath);
                                if (callerEl instanceof ExecutableElement callerExec) {
                                    CallHierarchyItem callerItem = toCallHierarchyItem(
                                            engine, session, callerExec, enclosingMethodPath);
                                    Range callRange = JavaCompilerEngine.toRangePublic(unit, node, session.positions(), lm);
                                    grouped.computeIfAbsent(callerItem, k -> new ArrayList<>()).add(callRange);
                                }
                            }
                        }
                        return super.visitMethodInvocation(node, unused);
                    }
                }.scan(unit, null);
            }
            List<CallHierarchyIncomingCall> calls = new ArrayList<>();
            for (var entry : grouped.entrySet()) {
                calls.add(new CallHierarchyIncomingCall(entry.getKey(), entry.getValue()));
            }
            return calls;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<CallHierarchyOutgoingCall> outgoingCalls(
            JavaCompilerEngine engine,
            CallHierarchyItem item
    ) {
        if (item == null || item.getUri() == null) return List.of();
        URI normalized = JavaCompilerEngine.normalizeUriPublic(URI.create(item.getUri()));
        try (JavaCompilerEngine.AnalysisSession session = engine.openSession(normalized)) {
            if (session == null) return List.of();
            Element target = JavaCompilerEngine.findElementAtPublic(session, normalized, item.getSelectionRange().getStart());
            if (!(target instanceof ExecutableElement exec)) return List.of();
            TreePath methodPath = session.trees().getPath(exec);
            if (methodPath == null) return List.of();

            CompilationUnitTree unit = methodPath.getCompilationUnit();
            LineMap lm = unit.getLineMap();
            Map<CallHierarchyItem, List<Range>> grouped = new LinkedHashMap<>();

            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
                    Element invoked = session.trees().getElement(getCurrentPath());
                    if (invoked instanceof ExecutableElement calleeExec) {
                        TreePath calleeDecl = session.trees().getPath(calleeExec);
                        CallHierarchyItem calleeItem = null;
                        if (calleeDecl != null) {
                            calleeItem = toCallHierarchyItem(engine, session, calleeExec, calleeDecl);
                        } else {
                            Optional<Location> wsLoc = engine.resolveWorkspaceLocationPublic(session, calleeExec);
                            if (wsLoc.isPresent()) {
                                calleeItem = new CallHierarchyItem(
                                        calleeExec.getSimpleName().toString(),
                                        calleeExec.getKind() == ElementKind.CONSTRUCTOR ? SymbolKind.Constructor : SymbolKind.Method,
                                        wsLoc.get().getUri(),
                                        wsLoc.get().getRange(),
                                        wsLoc.get().getRange()
                                );
                                calleeItem.setDetail(calleeExec.getEnclosingElement() != null
                                        ? calleeExec.getEnclosingElement().getSimpleName().toString() : null);
                            }
                        }
                        if (calleeItem != null) {
                            Range r = JavaCompilerEngine.toRangePublic(unit, node, session.positions(), lm);
                            grouped.computeIfAbsent(calleeItem, k -> new ArrayList<>()).add(r);
                        }
                    }
                    return super.visitMethodInvocation(node, unused);
                }
            }.scan(methodPath, null);

            List<CallHierarchyOutgoingCall> calls = new ArrayList<>();
            for (var entry : grouped.entrySet()) {
                calls.add(new CallHierarchyOutgoingCall(entry.getKey(), entry.getValue()));
            }
            return calls;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<TypeHierarchyItem> prepareTypeHierarchy(
            JavaCompilerEngine engine,
            URI fileUri,
            Position pos
    ) {
        URI normalized = JavaCompilerEngine.normalizeUriPublic(fileUri);
        try (JavaCompilerEngine.AnalysisSession session = engine.openSession(normalized)) {
            if (session == null) return List.of();
            Element el = JavaCompilerEngine.findElementAtPublic(session, normalized, pos);
            if (!(el instanceof TypeElement te)) return List.of();
            TreePath declPath = session.trees().getPath(te);
            if (declPath != null) {
                return List.of(toTypeHierarchyItem(engine, session, te, declPath));
            }
            Optional<Location> wsLoc = engine.resolveWorkspaceLocationPublic(session, te);
            if (wsLoc.isPresent()) {
                return List.of(new TypeHierarchyItem(
                        te.getSimpleName().toString(),
                        te.getKind() == ElementKind.INTERFACE ? SymbolKind.Interface : SymbolKind.Class,
                        wsLoc.get().getUri(),
                        wsLoc.get().getRange(),
                        wsLoc.get().getRange()
                ));
            }
            return List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<TypeHierarchyItem> supertypes(JavaCompilerEngine engine, TypeHierarchyItem item) {
        if (item == null || item.getUri() == null) return List.of();
        URI normalized = JavaCompilerEngine.normalizeUriPublic(URI.create(item.getUri()));
        try (JavaCompilerEngine.AnalysisSession session = engine.openSession(normalized)) {
            if (session == null) return List.of();
            Element el = JavaCompilerEngine.findElementAtPublic(session, normalized, item.getSelectionRange().getStart());
            if (!(el instanceof TypeElement te)) return List.of();

            List<TypeHierarchyItem> parents = new ArrayList<>();
            if (te.getSuperclass() instanceof DeclaredType st && st.asElement() instanceof TypeElement superTe) {
                addTypeHierarchyTarget(engine, session, superTe, parents);
            }
            for (TypeMirror iface : te.getInterfaces()) {
                if (iface instanceof DeclaredType it && it.asElement() instanceof TypeElement ifaceTe) {
                    addTypeHierarchyTarget(engine, session, ifaceTe, parents);
                }
            }
            return parents;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static void addTypeHierarchyTarget(
            JavaCompilerEngine engine,
            JavaCompilerEngine.AnalysisSession session,
            TypeElement te,
            List<TypeHierarchyItem> out
    ) {
        TreePath p = session.trees().getPath(te);
        if (p != null) {
            out.add(toTypeHierarchyItem(engine, session, te, p));
            return;
        }
        Optional<Location> wsLoc = engine.resolveWorkspaceLocationPublic(session, te);
        if (wsLoc.isPresent()) {
            out.add(new TypeHierarchyItem(
                    te.getSimpleName().toString(),
                    te.getKind() == ElementKind.INTERFACE ? SymbolKind.Interface : SymbolKind.Class,
                    wsLoc.get().getUri(),
                    wsLoc.get().getRange(),
                    wsLoc.get().getRange()
            ));
        }
    }

    public static List<TypeHierarchyItem> subtypes(JavaCompilerEngine engine, TypeHierarchyItem item) {
        if (item == null || item.getUri() == null) return List.of();
        URI normalized = JavaCompilerEngine.normalizeUriPublic(URI.create(item.getUri()));
        try (JavaCompilerEngine.AnalysisSession session = engine.openMultiFileSession(normalized, item.getName())) {
            if (session == null) return List.of();
            Element el = JavaCompilerEngine.findElementAtPublic(session, normalized, item.getSelectionRange().getStart());
            if (!(el instanceof TypeElement targetType)) return List.of();

            List<TypeHierarchyItem> subs = new ArrayList<>();
            for (CompilationUnitTree unit : session.units()) {
                new TreePathScanner<Void, Void>() {
                    @Override
                    public Void visitClass(ClassTree node, Void unused) {
                        Element cand = session.trees().getElement(getCurrentPath());
                        if (cand instanceof TypeElement candTe && !candTe.equals(targetType)) {
                            if (session.types().isSubtype(
                                    session.types().erasure(candTe.asType()),
                                    session.types().erasure(targetType.asType()))) {
                                subs.add(toTypeHierarchyItem(engine, session, candTe, getCurrentPath()));
                            }
                        }
                        return super.visitClass(node, unused);
                    }
                }.scan(unit, null);
            }
            return subs;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<CodeLens> codeLens(JavaCompilerEngine engine, URI fileUri) {
        URI normalized = JavaCompilerEngine.normalizeUriPublic(fileUri);
        try (JavaCompilerEngine.AnalysisSession session = engine.openSession(normalized)) {
            if (session == null) return List.of();
            CompilationUnitTree unit = JavaCompilerEngine.findUnitPublic(session.units(), normalized);
            if (unit == null) return List.of();
            LineMap lm = unit.getLineMap();
            List<CodeLens> lenses = new ArrayList<>();

            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitMethod(MethodTree node, Void unused) {
                    Element el = session.trees().getElement(getCurrentPath());
                    if (el instanceof ExecutableElement exec
                            && "main".equals(exec.getSimpleName().toString())
                            && exec.getModifiers().contains(Modifier.PUBLIC)
                            && exec.getModifiers().contains(Modifier.STATIC)
                            && exec.getEnclosingElement() instanceof TypeElement owner) {
                        Range r = JavaCompilerEngine.toRangePublic(unit, node, session.positions(), lm);
                        Command runCmd = new Command("$(play) Run", "kb.java.runMain",
                                List.of(normalized.toString(), owner.getQualifiedName().toString()));
                        Command debugCmd = new Command("$(debug-alt) Debug", "kb.java.debugMain",
                                List.of(normalized.toString(), owner.getQualifiedName().toString()));
                        lenses.add(new CodeLens(new Range(r.getStart(), r.getStart()), runCmd, null));
                        lenses.add(new CodeLens(new Range(r.getStart(), r.getStart()), debugCmd, null));
                    }
                    return super.visitMethod(node, unused);
                }
            }.scan(unit, null);

            return lenses;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static void addFold(
            CompilationUnitTree unit,
            Tree node,
            SourcePositions sp,
            LineMap lm,
            String kind,
            List<FoldingRange> out
    ) {
        long s = sp.getStartPosition(unit, node);
        long e = sp.getEndPosition(unit, node);
        if (s >= 0 && e > s) {
            int sLine = (int) (lm.getLineNumber(s) - 1);
            int eLine = (int) (lm.getLineNumber(e) - 1);
            if (eLine > sLine) {
                FoldingRange fr = new FoldingRange(sLine, eLine);
                fr.setKind(kind);
                out.add(fr);
            }
        }
    }

    private static TreePath findEnclosingMethod(TreePath path) {
        TreePath cur = path.getParentPath();
        while (cur != null) {
            if (cur.getLeaf() instanceof MethodTree) return cur;
            cur = cur.getParentPath();
        }
        return null;
    }

    private static CallHierarchyItem toCallHierarchyItem(
            JavaCompilerEngine engine,
            JavaCompilerEngine.AnalysisSession session,
            ExecutableElement exec,
            TreePath declPath
    ) {
        CompilationUnitTree unit = declPath.getCompilationUnit();
        String uri = unit.getSourceFile().toUri().toString();
        String text = engine.getDocumentContent(JavaCompilerEngine.normalizeUriPublic(unit.getSourceFile().toUri()));
        Range full = JavaCompilerEngine.toRangePublic(unit, declPath.getLeaf(), session.positions(), unit.getLineMap());
        String name = exec.getKind() == ElementKind.CONSTRUCTOR
                ? exec.getEnclosingElement().getSimpleName().toString()
                : exec.getSimpleName().toString();
        Range sel = JavaCompilerEngine.findDeclNameRangePublic(
                unit, declPath.getLeaf(), session.positions(), unit.getLineMap(), text, name);
        CallHierarchyItem item = new CallHierarchyItem(
                name + "()", SymbolKind.Method, uri, full, sel);
        if (exec.getEnclosingElement() instanceof TypeElement te) {
            item.setDetail(te.getQualifiedName().toString());
        }
        return item;
    }

    private static TypeHierarchyItem toTypeHierarchyItem(
            JavaCompilerEngine engine,
            JavaCompilerEngine.AnalysisSession session,
            TypeElement te,
            TreePath declPath
    ) {
        CompilationUnitTree unit = declPath.getCompilationUnit();
        String uri = unit.getSourceFile().toUri().toString();
        String text = engine.getDocumentContent(JavaCompilerEngine.normalizeUriPublic(unit.getSourceFile().toUri()));
        Range full = JavaCompilerEngine.toRangePublic(unit, declPath.getLeaf(), session.positions(), unit.getLineMap());
        Range sel = JavaCompilerEngine.findDeclNameRangePublic(
                unit, declPath.getLeaf(), session.positions(), unit.getLineMap(), text, te.getSimpleName().toString());
        SymbolKind kind = te.getKind() == ElementKind.INTERFACE ? SymbolKind.Interface : SymbolKind.Class;
        TypeHierarchyItem item = new TypeHierarchyItem(te.getSimpleName().toString(), kind, uri, full, sel);
        item.setDetail(te.getQualifiedName().toString());
        return item;
    }
}
