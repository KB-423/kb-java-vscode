package dev.kblang.kotlin;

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
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiRecursiveElementWalkingVisitor;
import com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.kotlin.descriptors.CallableDescriptor;
import org.jetbrains.kotlin.descriptors.ClassDescriptor;
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor;
import org.jetbrains.kotlin.descriptors.FunctionDescriptor;
import org.jetbrains.kotlin.psi.KtBlockExpression;
import org.jetbrains.kotlin.psi.KtCallExpression;
import org.jetbrains.kotlin.psi.KtClass;
import org.jetbrains.kotlin.psi.KtClassOrObject;
import org.jetbrains.kotlin.psi.KtExpression;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtImportList;
import org.jetbrains.kotlin.psi.KtNamedDeclaration;
import org.jetbrains.kotlin.psi.KtNamedFunction;
import org.jetbrains.kotlin.psi.KtReferenceExpression;
import org.jetbrains.kotlin.resolve.BindingContext;
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils;
import org.jetbrains.kotlin.resolve.DescriptorUtils;
import org.jetbrains.kotlin.types.KotlinType;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Implements IDEA-parity Kotlin/KTS LSP features: {@code documentHighlight}, {@code selectionRange},
 * {@code foldingRange}, {@code typeDefinition}, {@code callHierarchy}, {@code typeHierarchy}, and {@code codeLens}.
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
        try {
            KotlinCompilerEngine.Session session = engine.analyzeSession(normalized);
            KtFile target = session.targetFile();
            if (target == null) return List.of();
            String wrappedText = target.getText();
            int offset = KotlinCompilerEngine.positionToOffsetPublic(wrappedText,
                    new Position(pos.getLine() + session.lineOffset(), pos.getCharacter()));
            if (offset < 0) return List.of();

            PsiElement leaf = target.findElementAt(offset);
            KtReferenceExpression ref = PsiTreeUtil.getParentOfType(leaf, KtReferenceExpression.class, false);
            KtNamedDeclaration decl = PsiTreeUtil.getParentOfType(leaf, KtNamedDeclaration.class, false);
            List<DeclarationDescriptor> targetDescs = ref != null
                    ? KotlinCompilerEngine.resolveReferenceDescriptorsPublic(session.bindingContext(), ref)
                    : List.of();
            if (targetDescs.isEmpty() && decl != null) {
                DeclarationDescriptor d = session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, decl);
                if (d != null) targetDescs = List.of(d);
            }
            if (targetDescs.isEmpty()) return List.of();

            java.util.Set<DeclarationDescriptor> targetOriginals = new java.util.LinkedHashSet<>();
            for (DeclarationDescriptor td : targetDescs) {
                targetOriginals.add(td.getOriginal());
            }
            int lineOffset = session.lineOffset();
            List<DocumentHighlight> highlights = new ArrayList<>();

            target.accept(new PsiRecursiveElementWalkingVisitor() {
                @Override
                public void visitElement(PsiElement element) {
                    if (element instanceof KtReferenceExpression r) {
                        for (DeclarationDescriptor d : KotlinCompilerEngine.resolveReferenceDescriptorsPublic(session.bindingContext(), r)) {
                            if (targetOriginals.contains(d.getOriginal())) {
                                Range rng = shiftRange(wrappedText, r.getTextRange(), lineOffset);
                                if (rng != null) highlights.add(new DocumentHighlight(rng, DocumentHighlightKind.Read));
                                break;
                            }
                        }
                    } else if (element instanceof KtNamedDeclaration nd && nd.getNameIdentifier() != null) {
                        DeclarationDescriptor d = session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, nd);
                        if (d != null && targetOriginals.contains(d.getOriginal())) {
                            Range rng = shiftRange(wrappedText, nd.getNameIdentifier().getTextRange(), lineOffset);
                            if (rng != null) highlights.add(new DocumentHighlight(rng, DocumentHighlightKind.Write));
                        }
                    }
                    super.visitElement(element);
                }
            });
            return highlights;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<SelectionRange> selectionRange(
            KotlinCompilerEngine engine,
            URI fileUri,
            List<Position> positions
    ) {
        if (positions == null || positions.isEmpty()) return List.of();
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        try {
            KotlinCompilerEngine.Session session = engine.analyzeSession(normalized);
            KtFile target = session.targetFile();
            if (target == null) return List.of();
            String wrappedText = target.getText();
            int lineOffset = session.lineOffset();
            List<SelectionRange> out = new ArrayList<>(positions.size());

            for (Position pos : positions) {
                int offset = KotlinCompilerEngine.positionToOffsetPublic(wrappedText,
                        new Position(pos.getLine() + lineOffset, pos.getCharacter()));
                PsiElement cur = offset >= 0 ? target.findElementAt(offset) : null;
                if (cur == null) {
                    out.add(new SelectionRange(new Range(pos, pos), null));
                    continue;
                }
                List<Range> chain = new ArrayList<>();
                while (cur != null && !(cur instanceof KtFile)) {
                    Range r = shiftRange(wrappedText, cur.getTextRange(), lineOffset);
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
        try {
            KotlinCompilerEngine.Session session = engine.analyzeSession(normalized);
            KtFile target = session.targetFile();
            if (target == null) return List.of();
            String wrappedText = target.getText();
            int lineOffset = session.lineOffset();
            List<FoldingRange> folds = new ArrayList<>();

            target.accept(new PsiRecursiveElementWalkingVisitor() {
                @Override
                public void visitElement(PsiElement element) {
                    if (element instanceof KtImportList impList && impList.getImports().size() > 1) {
                        addFold(wrappedText, impList.getTextRange(), lineOffset, FoldingRangeKind.Imports, folds);
                    } else if (element instanceof KtClassOrObject
                            || element instanceof KtNamedFunction
                            || element instanceof KtBlockExpression) {
                        addFold(wrappedText, element.getTextRange(), lineOffset, FoldingRangeKind.Region, folds);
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
        try {
            KotlinCompilerEngine.Session session = engine.analyzeSession(normalized);
            KtFile target = session.targetFile();
            if (target == null) return List.of();
            int offset = KotlinCompilerEngine.positionToOffsetPublic(target.getText(),
                    new Position(pos.getLine() + session.lineOffset(), pos.getCharacter()));
            if (offset < 0) return List.of();

            PsiElement leaf = target.findElementAt(offset);
            KtExpression expr = PsiTreeUtil.getParentOfType(leaf, KtExpression.class, false);
            KotlinType type = expr != null ? session.bindingContext().getType(expr) : null;
            if (type == null) {
                KtNamedDeclaration decl = PsiTreeUtil.getParentOfType(leaf, KtNamedDeclaration.class, false);
                if (decl != null) {
                    DeclarationDescriptor d = session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, decl);
                    if (d instanceof CallableDescriptor cd) type = cd.getReturnType();
                }
            }
            if (type == null || !(type.getConstructor().getDeclarationDescriptor() instanceof ClassDescriptor cd)) {
                return List.of();
            }

            PsiElement declPsi = DescriptorToSourceUtils.descriptorToDeclaration(cd);
            if (declPsi != null && declPsi.getContainingFile() != null && declPsi.getContainingFile().getVirtualFile() != null) {
                Path p = Path.of(declPsi.getContainingFile().getVirtualFile().getPath());
                if (Files.isRegularFile(p)) {
                    TextRange selection = declPsi instanceof KtNamedDeclaration named
                            && named.getNameIdentifier() != null
                            ? named.getNameIdentifier().getTextRange()
                            : declPsi.getTextRange();
                    Range r = shiftRange(declPsi.getContainingFile().getText(), selection, 0);
                    return List.of(new Location(p.toUri().toString(), r != null ? r : new Range(new Position(0, 0), new Position(0, 0))));
                }
            }
            return engine.resolveExternalDescriptorLocationPublic(cd, normalized).map(List::of).orElse(List.of());
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<CallHierarchyItem> prepareCallHierarchy(
            KotlinCompilerEngine engine,
            URI fileUri,
            Position pos
    ) {
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        try {
            KotlinCompilerEngine.Session session = engine.analyzeSession(normalized);
            KtFile target = session.targetFile();
            if (target == null) return List.of();
            int offset = KotlinCompilerEngine.positionToOffsetPublic(target.getText(),
                    new Position(pos.getLine() + session.lineOffset(), pos.getCharacter()));
            if (offset < 0) return List.of();
            PsiElement leaf = target.findElementAt(offset);
            KtNamedFunction fn = PsiTreeUtil.getParentOfType(leaf, KtNamedFunction.class, false);
            if (fn == null || fn.getNameIdentifier() == null) return List.of();
            Range full = shiftRange(target.getText(), fn.getTextRange(), session.lineOffset());
            Range sel = shiftRange(target.getText(), fn.getNameIdentifier().getTextRange(), session.lineOffset());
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
        if (item == null || item.getUri() == null) return List.of();
        URI normalized = Path.of(URI.create(item.getUri())).toAbsolutePath().normalize().toUri();
        try {
            KotlinCompilerEngine.Session session = engine.analyzeSession(normalized);
            KtFile target = session.targetFile();
            if (target == null) return List.of();
            int offset = KotlinCompilerEngine.positionToOffsetPublic(target.getText(),
                    new Position(item.getSelectionRange().getStart().getLine() + session.lineOffset(),
                            item.getSelectionRange().getStart().getCharacter()));
            PsiElement leaf = offset >= 0 ? target.findElementAt(offset) : null;
            KtNamedFunction fn = PsiTreeUtil.getParentOfType(leaf, KtNamedFunction.class, false);
            DeclarationDescriptor targetDesc = fn != null
                    ? session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, fn)
                    : null;
            if (!(targetDesc instanceof FunctionDescriptor targetFn)) return List.of();

            Map<CallHierarchyItem, List<Range>> grouped = new LinkedHashMap<>();
            for (KtFile file : session.ktFiles()) {
                String fUri = file.getVirtualFile() != null
                        ? Path.of(file.getVirtualFile().getPath()).toUri().toString()
                        : normalized.toString();
                int lOff = file.equals(target) ? session.lineOffset() : 0;
                String fText = file.getText();
                file.accept(new PsiRecursiveElementWalkingVisitor() {
                    @Override
                    public void visitElement(PsiElement element) {
                        if (element instanceof KtCallExpression call && call.getCalleeExpression() instanceof KtReferenceExpression ref) {
                            DeclarationDescriptor d = session.bindingContext().get(BindingContext.REFERENCE_TARGET, ref);
                            if (d != null && d.getOriginal().equals(targetFn.getOriginal())) {
                                KtNamedFunction enclosing = PsiTreeUtil.getParentOfType(call, KtNamedFunction.class);
                                if (enclosing != null && enclosing.getNameIdentifier() != null) {
                                    Range full = shiftRange(fText, enclosing.getTextRange(), lOff);
                                    Range sel = shiftRange(fText, enclosing.getNameIdentifier().getTextRange(), lOff);
                                    Range callR = shiftRange(fText, call.getTextRange(), lOff);
                                    if (full != null && sel != null && callR != null) {
                                        CallHierarchyItem caller = new CallHierarchyItem(
                                                enclosing.getName() + "()", SymbolKind.Function, fUri, full, sel);
                                        grouped.computeIfAbsent(caller, k -> new ArrayList<>()).add(callR);
                                    }
                                }
                            }
                        }
                        super.visitElement(element);
                    }
                });
            }
            List<CallHierarchyIncomingCall> res = new ArrayList<>();
            grouped.forEach((k, v) -> res.add(new CallHierarchyIncomingCall(k, v)));
            return res;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<CallHierarchyOutgoingCall> outgoingCalls(
            KotlinCompilerEngine engine,
            CallHierarchyItem item
    ) {
        if (item == null || item.getUri() == null) return List.of();
        URI normalized = Path.of(URI.create(item.getUri())).toAbsolutePath().normalize().toUri();
        try {
            KotlinCompilerEngine.Session session = engine.analyzeSession(normalized);
            KtFile target = session.targetFile();
            if (target == null) return List.of();
            int offset = KotlinCompilerEngine.positionToOffsetPublic(target.getText(),
                    new Position(item.getSelectionRange().getStart().getLine() + session.lineOffset(),
                            item.getSelectionRange().getStart().getCharacter()));
            PsiElement leaf = offset >= 0 ? target.findElementAt(offset) : null;
            KtNamedFunction fn = PsiTreeUtil.getParentOfType(leaf, KtNamedFunction.class, false);
            if (fn == null) return List.of();

            Map<CallHierarchyItem, List<Range>> grouped = new LinkedHashMap<>();
            String fText = target.getText();
            int lOff = session.lineOffset();
            fn.accept(new PsiRecursiveElementWalkingVisitor() {
                @Override
                public void visitElement(PsiElement element) {
                    if (element instanceof KtCallExpression call && call.getCalleeExpression() instanceof KtReferenceExpression ref) {
                        DeclarationDescriptor d = session.bindingContext().get(BindingContext.REFERENCE_TARGET, ref);
                        if (d instanceof FunctionDescriptor calleeFn) {
                            PsiElement declPsi = DescriptorToSourceUtils.descriptorToDeclaration(calleeFn);
                            if (declPsi instanceof KtNamedFunction targetFn && targetFn.getNameIdentifier() != null) {
                                Range full = shiftRange(fText, targetFn.getTextRange(), lOff);
                                Range sel = shiftRange(fText, targetFn.getNameIdentifier().getTextRange(), lOff);
                                Range callR = shiftRange(fText, call.getTextRange(), lOff);
                                if (full != null && sel != null && callR != null) {
                                    CallHierarchyItem callee = new CallHierarchyItem(
                                            targetFn.getName() + "()", SymbolKind.Function, normalized.toString(), full, sel);
                                    grouped.computeIfAbsent(callee, k -> new ArrayList<>()).add(callR);
                                }
                            }
                        }
                    }
                    super.visitElement(element);
                }
            });
            List<CallHierarchyOutgoingCall> res = new ArrayList<>();
            grouped.forEach((k, v) -> res.add(new CallHierarchyOutgoingCall(k, v)));
            return res;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<TypeHierarchyItem> prepareTypeHierarchy(
            KotlinCompilerEngine engine,
            URI fileUri,
            Position pos
    ) {
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        try {
            KotlinCompilerEngine.Session session = engine.analyzeSession(normalized);
            KtFile target = session.targetFile();
            if (target == null) return List.of();
            int offset = KotlinCompilerEngine.positionToOffsetPublic(target.getText(),
                    new Position(pos.getLine() + session.lineOffset(), pos.getCharacter()));
            PsiElement leaf = offset >= 0 ? target.findElementAt(offset) : null;
            KtClassOrObject co = PsiTreeUtil.getParentOfType(leaf, KtClassOrObject.class, false);
            if (co == null || co.getNameIdentifier() == null) return List.of();
            Range full = shiftRange(target.getText(), co.getTextRange(), session.lineOffset());
            Range sel = shiftRange(target.getText(), co.getNameIdentifier().getTextRange(), session.lineOffset());
            if (full == null || sel == null) return List.of();
            SymbolKind kind = co instanceof KtClass kc && kc.isInterface() ? SymbolKind.Interface : SymbolKind.Class;
            return List.of(new TypeHierarchyItem(co.getName(), kind, normalized.toString(), full, sel));
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<TypeHierarchyItem> supertypes(KotlinCompilerEngine engine, TypeHierarchyItem item) {
        if (item == null || item.getUri() == null) return List.of();
        URI normalized = Path.of(URI.create(item.getUri())).toAbsolutePath().normalize().toUri();
        try {
            KotlinCompilerEngine.Session session = engine.analyzeSession(normalized);
            KtFile target = session.targetFile();
            if (target == null) return List.of();
            int offset = KotlinCompilerEngine.positionToOffsetPublic(target.getText(),
                    new Position(item.getSelectionRange().getStart().getLine() + session.lineOffset(),
                            item.getSelectionRange().getStart().getCharacter()));
            PsiElement leaf = offset >= 0 ? target.findElementAt(offset) : null;
            KtClassOrObject co = PsiTreeUtil.getParentOfType(leaf, KtClassOrObject.class, false);
            DeclarationDescriptor d = co != null ? session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, co) : null;
            if (!(d instanceof ClassDescriptor cd)) return List.of();

            List<TypeHierarchyItem> parents = new ArrayList<>();
            for (KotlinType st : cd.getTypeConstructor().getSupertypes()) {
                if (st.getConstructor().getDeclarationDescriptor() instanceof ClassDescriptor parentCd) {
                    PsiElement pPsi = DescriptorToSourceUtils.descriptorToDeclaration(parentCd);
                    if (pPsi instanceof KtClassOrObject pCo && pCo.getNameIdentifier() != null) {
                        Range full = shiftRange(pCo.getContainingFile().getText(), pCo.getTextRange(), 0);
                        Range sel = shiftRange(pCo.getContainingFile().getText(), pCo.getNameIdentifier().getTextRange(), 0);
                        if (full != null && sel != null) {
                            parents.add(new TypeHierarchyItem(pCo.getName(), SymbolKind.Class, normalized.toString(), full, sel));
                        }
                    }
                }
            }
            return parents;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<TypeHierarchyItem> subtypes(KotlinCompilerEngine engine, TypeHierarchyItem item) {
        if (item == null || item.getUri() == null) return List.of();
        URI normalized = Path.of(URI.create(item.getUri())).toAbsolutePath().normalize().toUri();
        try {
            KotlinCompilerEngine.Session session = engine.analyzeSession(normalized);
            KtFile target = session.targetFile();
            if (target == null) return List.of();
            int offset = KotlinCompilerEngine.positionToOffsetPublic(target.getText(),
                    new Position(item.getSelectionRange().getStart().getLine() + session.lineOffset(),
                            item.getSelectionRange().getStart().getCharacter()));
            PsiElement leaf = offset >= 0 ? target.findElementAt(offset) : null;
            KtClassOrObject co = PsiTreeUtil.getParentOfType(leaf, KtClassOrObject.class, false);
            DeclarationDescriptor d = co != null ? session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, co) : null;
            if (!(d instanceof ClassDescriptor targetCd)) return List.of();

            List<TypeHierarchyItem> subs = new ArrayList<>();
            for (KtFile file : session.ktFiles()) {
                String fUri = file.getVirtualFile() != null
                        ? Path.of(file.getVirtualFile().getPath()).toUri().toString()
                        : normalized.toString();
                int lOff = file.equals(target) ? session.lineOffset() : 0;
                String fText = file.getText();
                file.accept(new PsiRecursiveElementWalkingVisitor() {
                    @Override
                    public void visitElement(PsiElement element) {
                        if (element instanceof KtClassOrObject cand && cand.getNameIdentifier() != null) {
                            DeclarationDescriptor cd = session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, cand);
                            if (cd instanceof ClassDescriptor candCd && !candCd.equals(targetCd)
                                    && DescriptorUtils.isSubclass(candCd, targetCd)) {
                                Range full = shiftRange(fText, cand.getTextRange(), lOff);
                                Range sel = shiftRange(fText, cand.getNameIdentifier().getTextRange(), lOff);
                                if (full != null && sel != null) {
                                    subs.add(new TypeHierarchyItem(cand.getName(), SymbolKind.Class, fUri, full, sel));
                                }
                            }
                        }
                        super.visitElement(element);
                    }
                });
            }
            return subs;
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<CodeLens> codeLens(KotlinCompilerEngine engine, URI fileUri) {
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        try {
            KotlinCompilerEngine.Session session = engine.analyzeSession(normalized);
            KtFile target = session.targetFile();
            if (target == null) return List.of();
            String wrappedText = target.getText();
            int lineOffset = session.lineOffset();
            List<CodeLens> lenses = new ArrayList<>();

            target.accept(new PsiRecursiveElementWalkingVisitor() {
                @Override
                public void visitElement(PsiElement element) {
                    if (element instanceof KtNamedFunction fn && "main".equals(fn.getName())) {
                        Range r = shiftRange(wrappedText, fn.getTextRange(), lineOffset);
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
