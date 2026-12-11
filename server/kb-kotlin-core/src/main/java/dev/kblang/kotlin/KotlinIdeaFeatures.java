package dev.kblang.kotlin;

import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiRecursiveElementWalkingVisitor;
import com.intellij.psi.util.PsiTreeUtil;
import dev.kblang.kotlin.k2.K2AnalysisFacade;
import dev.kblang.kotlin.k2.K2CallHierarchyEdge;
import dev.kblang.kotlin.k2.K2TextSpan;
import dev.kblang.kotlin.k2.K2TypeHierarchyNode;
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
import org.jetbrains.kotlin.psi.KtBlockExpression;
import org.jetbrains.kotlin.psi.KtClass;
import org.jetbrains.kotlin.psi.KtClassOrObject;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtImportList;
import org.jetbrains.kotlin.psi.KtNamedFunction;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Implements IDEA-parity Kotlin/KTS LSP features: {@code documentHighlight}, {@code selectionRange},
 * {@code foldingRange}, {@code typeDefinition}, {@code callHierarchy}, {@code typeHierarchy}, and {@code codeLens},
 * backed exclusively by K2 Analysis API and lightweight PSI.
 */
public final class KotlinIdeaFeatures {

    private KotlinIdeaFeatures() {
    }

    public static List<DocumentHighlight> documentHighlight(
            KotlinCompilerEngine engine,
            URI fileUri,
            Position pos
    ) {
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        Optional<List<K2TextSpan>> k2Spans = engine.collectK2DocumentHighlights(normalized, pos);
        if (k2Spans.isEmpty()) {
            return List.of();
        }
        String text = engine.getDocumentContent(normalized);
        if (text == null) return List.of();
        List<DocumentHighlight> highlights = new ArrayList<>();
        for (K2TextSpan s : k2Spans.get()) {
            int start = Math.max(0, Math.min(s.startOffset(), text.length()));
            int end = Math.max(start, Math.min(s.endOffset(), text.length()));
            Range rng = shiftRange(text, new TextRange(start, end), 0);
            if (rng != null) {
                highlights.add(new DocumentHighlight(
                        rng, s.writeAccess() ? DocumentHighlightKind.Write : DocumentHighlightKind.Read
                ));
            }
        }
        return highlights;
    }

    public static List<SelectionRange> selectionRange(
            KotlinCompilerEngine engine,
            URI fileUri,
            List<Position> positions
    ) {
        if (positions == null || positions.isEmpty()) return List.of();
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        String text = engine.getDocumentContent(normalized);
        if (text == null) return List.of();
        try {
            KtFile target = K2AnalysisFacade.parseFile(Path.of(normalized).getFileName().toString(), text);
            List<SelectionRange> out = new ArrayList<>(positions.size());

            for (Position pos : positions) {
                int offset = KotlinCompilerEngine.positionToOffsetPublic(text, pos);
                PsiElement cur = offset >= 0 ? target.findElementAt(offset) : null;
                if (cur == null) {
                    out.add(new SelectionRange(new Range(pos, pos), null));
                    continue;
                }
                List<Range> chain = new ArrayList<>();
                while (cur != null && !(cur instanceof KtFile)) {
                    Range r = shiftRange(text, cur.getTextRange(), 0);
                    if (r != null && (chain.isEmpty() || !chain.get(chain.size() - 1).equals(r))) {
                        chain.add(r);
                    }
                    cur = cur.getParent();
                }
                SelectionRange parent = null;
                for (int i = chain.size() - 1; i >= 0; i--) {
                    parent = new SelectionRange(chain.get(i), parent);
                }
                out.add(parent != null ? parent : new SelectionRange(new Range(pos, pos), null));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<FoldingRange> foldingRange(KotlinCompilerEngine engine, URI fileUri) {
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        String text = engine.getDocumentContent(normalized);
        if (text == null) return List.of();
        try {
            KtFile target = K2AnalysisFacade.parseFile(Path.of(normalized).getFileName().toString(), text);
            List<FoldingRange> folds = new ArrayList<>();

            target.accept(new PsiRecursiveElementWalkingVisitor() {
                @Override
                public void visitElement(PsiElement element) {
                    if (element instanceof KtImportList impList && impList.getImports().size() > 1) {
                        addFold(text, impList.getTextRange(), 0, FoldingRangeKind.Imports, folds);
                    } else if (element instanceof KtClassOrObject
                            || element instanceof KtNamedFunction
                            || element instanceof KtBlockExpression) {
                        addFold(text, element.getTextRange(), 0, FoldingRangeKind.Region, folds);
                    }
                    super.visitElement(element);
                }
            });
            return folds;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<Location> typeDefinition(KotlinCompilerEngine engine, URI fileUri, Position pos) {
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        return engine.resolveK2TypeDefinition(normalized, pos).orElse(List.of());
    }

    public static List<CallHierarchyItem> prepareCallHierarchy(
            KotlinCompilerEngine engine,
            URI fileUri,
            Position pos
    ) {
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        String text = engine.getDocumentContent(normalized);
        if (text == null) return List.of();
        try {
            KtFile target = K2AnalysisFacade.parseFile(Path.of(normalized).getFileName().toString(), text);
            int offset = KotlinCompilerEngine.positionToOffsetPublic(text, pos);
            if (offset < 0) return List.of();
            PsiElement leaf = target.findElementAt(offset);
            KtNamedFunction fn = PsiTreeUtil.getParentOfType(leaf, KtNamedFunction.class, false);
            if (fn == null || fn.getNameIdentifier() == null) return List.of();
            Range full = shiftRange(text, fn.getTextRange(), 0);
            Range sel = shiftRange(text, fn.getNameIdentifier().getTextRange(), 0);
            if (full == null || sel == null) return List.of();
            return List.of(new CallHierarchyItem(
                    fn.getName() + "()", SymbolKind.Function, normalized.toString(), full, sel));
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<CallHierarchyIncomingCall> incomingCalls(
            KotlinCompilerEngine engine,
            CallHierarchyItem item
    ) {
        if (item == null || item.getUri() == null || item.getSelectionRange() == null) return List.of();
        URI normalized = Path.of(URI.create(item.getUri())).toAbsolutePath().normalize().toUri();
        List<K2CallHierarchyEdge> edges = engine.findK2IncomingCalls(normalized, item.getSelectionRange().getStart());
        if (edges.isEmpty()) return List.of();

        Map<CallHierarchyItem, List<Range>> grouped = new LinkedHashMap<>();
        for (K2CallHierarchyEdge edge : edges) {
            URI callerUri = edge.targetFile().toUri();
            String callerText = engine.getDocumentContent(callerUri);
            if (callerText == null) continue;
            Range full = clampRange(callerText, edge.targetStartOffset(), edge.targetEndOffset());
            Range sel = clampRange(callerText, edge.targetNameStartOffset(), edge.targetNameEndOffset());
            Range callR = clampRange(callerText, edge.callStartOffset(), edge.callEndOffset());
            if (full != null && sel != null && callR != null) {
                CallHierarchyItem caller = new CallHierarchyItem(
                        edge.targetName(), SymbolKind.Function, callerUri.toString(), full, sel);
                grouped.computeIfAbsent(caller, k -> new ArrayList<>()).add(callR);
            }
        }
        List<CallHierarchyIncomingCall> res = new ArrayList<>();
        grouped.forEach((k, v) -> res.add(new CallHierarchyIncomingCall(k, v)));
        return res;
    }

    public static List<CallHierarchyOutgoingCall> outgoingCalls(
            KotlinCompilerEngine engine,
            CallHierarchyItem item
    ) {
        if (item == null || item.getUri() == null || item.getSelectionRange() == null) return List.of();
        URI normalized = Path.of(URI.create(item.getUri())).toAbsolutePath().normalize().toUri();
        String callerText = engine.getDocumentContent(normalized);
        if (callerText == null) return List.of();
        List<K2CallHierarchyEdge> edges = engine.findK2OutgoingCalls(normalized, item.getSelectionRange().getStart());
        if (edges.isEmpty()) return List.of();

        Map<CallHierarchyItem, List<Range>> grouped = new LinkedHashMap<>();
        for (K2CallHierarchyEdge edge : edges) {
            URI calleeUri = edge.targetFile().toUri();
            String calleeText = engine.getDocumentContent(calleeUri);
            if (calleeText == null) continue;
            Range full = clampRange(calleeText, edge.targetStartOffset(), edge.targetEndOffset());
            Range sel = clampRange(calleeText, edge.targetNameStartOffset(), edge.targetNameEndOffset());
            Range callR = clampRange(callerText, edge.callStartOffset(), edge.callEndOffset());
            if (full != null && sel != null && callR != null) {
                CallHierarchyItem callee = new CallHierarchyItem(
                        edge.targetName(), SymbolKind.Function, calleeUri.toString(), full, sel);
                grouped.computeIfAbsent(callee, k -> new ArrayList<>()).add(callR);
            }
        }
        List<CallHierarchyOutgoingCall> res = new ArrayList<>();
        grouped.forEach((k, v) -> res.add(new CallHierarchyOutgoingCall(k, v)));
        return res;
    }

    public static List<TypeHierarchyItem> prepareTypeHierarchy(
            KotlinCompilerEngine engine,
            URI fileUri,
            Position pos
    ) {
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        String text = engine.getDocumentContent(normalized);
        if (text == null) return List.of();
        try {
            KtFile target = K2AnalysisFacade.parseFile(Path.of(normalized).getFileName().toString(), text);
            int offset = KotlinCompilerEngine.positionToOffsetPublic(text, pos);
            PsiElement leaf = offset >= 0 ? target.findElementAt(offset) : null;
            KtClassOrObject co = PsiTreeUtil.getParentOfType(leaf, KtClassOrObject.class, false);
            if (co == null || co.getNameIdentifier() == null) return List.of();
            Range full = shiftRange(text, co.getTextRange(), 0);
            Range sel = shiftRange(text, co.getNameIdentifier().getTextRange(), 0);
            if (full == null || sel == null) return List.of();
            SymbolKind kind = co instanceof KtClass kc && kc.isInterface() ? SymbolKind.Interface : SymbolKind.Class;
            return List.of(new TypeHierarchyItem(co.getName(), kind, normalized.toString(), full, sel));
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<TypeHierarchyItem> supertypes(KotlinCompilerEngine engine, TypeHierarchyItem item) {
        if (item == null || item.getUri() == null || item.getSelectionRange() == null) return List.of();
        URI normalized = Path.of(URI.create(item.getUri())).toAbsolutePath().normalize().toUri();
        return toTypeHierarchyItems(engine, engine.findK2Supertypes(normalized, item.getSelectionRange().getStart()));
    }

    public static List<TypeHierarchyItem> subtypes(KotlinCompilerEngine engine, TypeHierarchyItem item) {
        if (item == null || item.getUri() == null || item.getSelectionRange() == null) return List.of();
        URI normalized = Path.of(URI.create(item.getUri())).toAbsolutePath().normalize().toUri();
        return toTypeHierarchyItems(engine, engine.findK2Subtypes(normalized, item.getSelectionRange().getStart()));
    }

    private static List<TypeHierarchyItem> toTypeHierarchyItems(
            KotlinCompilerEngine engine,
            List<K2TypeHierarchyNode> nodes
    ) {
        if (nodes == null || nodes.isEmpty()) return List.of();
        List<TypeHierarchyItem> out = new ArrayList<>(nodes.size());
        for (K2TypeHierarchyNode n : nodes) {
            URI uri = n.file().toUri();
            String text = engine.getDocumentContent(uri);
            if (text == null) continue;
            Range full = clampRange(text, n.startOffset(), n.endOffset());
            Range sel = clampRange(text, n.nameStartOffset(), n.nameEndOffset());
            if (full != null && sel != null) {
                out.add(new TypeHierarchyItem(
                        n.name(),
                        n.isInterface() ? SymbolKind.Interface : SymbolKind.Class,
                        uri.toString(),
                        full,
                        sel
                ));
            }
        }
        return out;
    }

    public static List<CodeLens> codeLens(KotlinCompilerEngine engine, URI fileUri) {
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        String text = engine.getDocumentContent(normalized);
        if (text == null) return List.of();
        try {
            KtFile target = K2AnalysisFacade.parseFile(Path.of(normalized).getFileName().toString(), text);
            List<CodeLens> lenses = new ArrayList<>();

            target.accept(new PsiRecursiveElementWalkingVisitor() {
                @Override
                public void visitElement(PsiElement element) {
                    if (element instanceof KtNamedFunction fn && "main".equals(fn.getName())) {
                        Range r = shiftRange(text, fn.getTextRange(), 0);
                        if (r != null) {
                            Command cmd = new Command("$(play) Run", "kb.kotlin.runMain", List.of(normalized.toString()));
                            lenses.add(new CodeLens(new Range(r.getStart(), r.getStart()), cmd, null));
                        }
                    }
                    super.visitElement(element);
                }
            });
            return lenses;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static Range clampRange(String text, int startOffset, int endOffset) {
        int s = Math.max(0, Math.min(startOffset, text.length()));
        int e = Math.max(s, Math.min(endOffset, text.length()));
        return shiftRange(text, new TextRange(s, e), 0);
    }

    private static Range shiftRange(String text, TextRange tr, int lineOffset) {
        if (tr == null) return null;
        Position s = KotlinCompilerEngine.offsetToPositionPublic(text, tr.getStartOffset());
        Position e = KotlinCompilerEngine.offsetToPositionPublic(text, tr.getEndOffset());
        int sl = s.getLine() - lineOffset;
        int el = e.getLine() - lineOffset;
        if (sl < 0 || el < sl) return null;
        return new Range(new Position(sl, s.getCharacter()), new Position(el, e.getCharacter()));
    }

    private static void addFold(
            String text,
            TextRange tr,
            int lineOffset,
            String kind,
            List<FoldingRange> out
    ) {
        Range r = shiftRange(text, tr, lineOffset);
        if (r != null && r.getEnd().getLine() > r.getStart().getLine()) {
            FoldingRange fr = new FoldingRange(r.getStart().getLine(), r.getEnd().getLine());
            fr.setKind(kind);
            out.add(fr);
        }
    }
}
