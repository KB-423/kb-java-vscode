package dev.kblang.semantic;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.UnaryTree;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.InlayHintKind;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.VariableElement;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Provides parameter name {@link InlayHint}s for method and constructor calls (literals mode by default).
 */
public final class InlayHintProvider {

    private InlayHintProvider() {
    }

    public static List<InlayHint> provide(JavaCompilerEngine engine, URI fileUri, Range requestedRange) {
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        try (JavaCompilerEngine.AnalysisSession session = engine.openSession(normalized)) {
            if (session == null) {
                return List.of();
            }
            CompilationUnitTree targetUnit = null;
            for (CompilationUnitTree u : session.units()) {
                if (Path.of(u.getSourceFile().toUri()).toAbsolutePath().normalize().toUri().equals(normalized)) {
                    targetUnit = u;
                    break;
                }
            }
            if (targetUnit == null) {
                return List.of();
            }

            CompilationUnitTree unit = targetUnit;
            String sourceText = engine.getDocumentContent(normalized);
            if (sourceText == null) {
                return List.of();
            }
            LineMap lm = unit.getLineMap();
            SourcePositions positions = session.positions();
            List<InlayHint> hints = new ArrayList<>();
            Set<String> emittedPositions = new HashSet<>();

            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
                    if (!isInsideAnnotation(getCurrentPath())) {
                        Element el = session.trees().getElement(getCurrentPath());
                        if (el instanceof ExecutableElement exec) {
                            addHintsForCall(engine, session, unit, sourceText, lm, positions, node, exec,
                                    node.getArguments(), requestedRange, emittedPositions, hints);
                        }
                    }
                    return super.visitMethodInvocation(node, unused);
                }

                @Override
                public Void visitNewClass(NewClassTree node, Void unused) {
                    if (!isInsideAnnotation(getCurrentPath())) {
                        Element el = session.trees().getElement(getCurrentPath());
                        if (el instanceof ExecutableElement exec) {
                            addHintsForCall(engine, session, unit, sourceText, lm, positions, node, exec,
                                    node.getArguments(), requestedRange, emittedPositions, hints);
                        }
                    }
                    return super.visitNewClass(node, unused);
                }
            }.scan(unit, null);

            return hints;
        } catch (Exception e) {
            System.err.println("[kb-java-server] inlayHint failed: " + e.getMessage());
            return List.of();
        }
    }

    private static void addHintsForCall(
            JavaCompilerEngine engine,
            JavaCompilerEngine.AnalysisSession session,
            CompilationUnitTree unit,
            String sourceText,
            LineMap lm,
            SourcePositions positions,
            Tree callNode,
            ExecutableElement exec,
            List<? extends ExpressionTree> args,
            Range requestedRange,
            Set<String> emittedPositions,
            List<InlayHint> out
    ) {
        long callStart = positions.getStartPosition(unit, callNode);
        if (callStart < 0 || callStart >= sourceText.length()) {
            return;
        }
        List<String> paramNames = engine.resolveParameterNames(session, exec);
        int count = Math.min(paramNames.size(), args.size());
        for (int i = 0; i < count; i++) {
            ExpressionTree arg = args.get(i);
            if (!isLiteralArgument(arg)) {
                continue;
            }
            String paramName = paramNames.get(i);
            if (paramName.isEmpty() || ClassParameterNameReader.isSyntheticArgName(paramName)) {
                continue;
            }
            if (arg instanceof IdentifierTree id && id.getName().toString().equals(paramName)) {
                continue;
            }
            long start = positions.getStartPosition(unit, arg);
            long end = positions.getEndPosition(unit, arg);
            if (start <= callStart || end <= start || end > sourceText.length()) {
                continue;
            }
            // Filter out Lombok / APT synthetic calls whose AST positions anchor to an annotation or class header
            if (sourceText.substring((int) callStart, (int) start).indexOf('(') < 0) {
                continue;
            }
            int line = (int) Math.max(0, lm.getLineNumber(start) - 1);
            int col = (int) Math.max(0, lm.getColumnNumber(start) - 1);
            if (requestedRange != null) {
                if (line < requestedRange.getStart().getLine() || line > requestedRange.getEnd().getLine()) {
                    continue;
                }
            }
            if (!emittedPositions.add(line + ":" + col)) {
                continue;
            }
            InlayHint hint = new InlayHint(new Position(line, col), Either.forLeft(paramName + ":"));
            hint.setKind(InlayHintKind.Parameter);
            hint.setPaddingRight(true);
            out.add(hint);
        }
    }

    private static boolean isLiteralArgument(ExpressionTree arg) {
        if (arg instanceof LiteralTree) {
            return true;
        }
        if (arg instanceof UnaryTree unary && unary.getExpression() instanceof LiteralTree) {
            return true;
        }
        return false;
    }

    private static boolean isInsideAnnotation(TreePath path) {
        TreePath cur = path;
        while (cur != null) {
            if (cur.getLeaf() instanceof AnnotationTree) {
                return true;
            }
            cur = cur.getParentPath();
        }
        return false;
    }
}
