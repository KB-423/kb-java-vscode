package dev.kblang.semantic;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.UnaryTree;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import dev.kblang.api.cron.CronExpressionAnalyzer;
import dev.kblang.api.inlay.ParameterHintPolicy;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.InlayHintKind;
import org.eclipse.lsp4j.MarkupContent;
import org.eclipse.lsp4j.MarkupKind;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import java.net.URI;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Provides parameter name {@link InlayHint}s for method and constructor calls (literals mode by default).
 */
public final class InlayHintProvider {

    private InlayHintProvider() {
    }

    public static List<InlayHint> provide(JavaCompilerEngine engine, URI fileUri, Range requestedRange) {
        String paramMode = ParameterHintPolicy.normalizeMode(engine.getInlayHintsParameterNames());
        boolean parameterHintsEnabled = !ParameterHintPolicy.MODE_NONE.equals(paramMode);
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        try (JavaCompilerEngine.AnalysisSession session = engine.openSession(normalized)) {
            if (session == null) {
                return List.of();
            }
            CompilationUnitTree targetUnit = null;
            for (CompilationUnitTree u : session.units()) {
                URI uUri = u.getSourceFile().toUri();
                if ("file".equalsIgnoreCase(uUri.getScheme())
                        && Path.of(uUri).toAbsolutePath().normalize().toUri().equals(normalized)) {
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
                    if (parameterHintsEnabled && !isInsideAnnotation(getCurrentPath())) {
                        Element el = session.trees().getElement(getCurrentPath());
                        if (el instanceof ExecutableElement exec) {
                            addHintsForCall(engine, session, unit, sourceText, lm, positions, node, exec,
                                    node.getArguments(), paramMode, requestedRange, emittedPositions, hints);
                        }
                    }
                    return super.visitMethodInvocation(node, unused);
                }

                @Override
                public Void visitNewClass(NewClassTree node, Void unused) {
                    if (parameterHintsEnabled && !isInsideAnnotation(getCurrentPath())) {
                        Element el = session.trees().getElement(getCurrentPath());
                        if (el instanceof ExecutableElement exec) {
                            addHintsForCall(engine, session, unit, sourceText, lm, positions, node, exec,
                                    node.getArguments(), paramMode, requestedRange, emittedPositions, hints);
                        }
                    }
                    return super.visitNewClass(node, unused);
                }

                @Override
                public Void visitLiteral(LiteralTree node, Void unused) {
                    if (node.getKind() == Tree.Kind.STRING_LITERAL && node.getValue() instanceof String strVal) {
                        addCronHintIfApplicable(unit, sourceText, lm, positions, getCurrentPath(), node, strVal,
                                requestedRange, emittedPositions, hints);
                    }
                    return super.visitLiteral(node, unused);
                }
            }.scan(unit, null);

            return hints;
        } catch (Exception | AssertionError e) {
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
            String paramMode,
            Range requestedRange,
            Set<String> emittedPositions,
            List<InlayHint> out
    ) {
        long callStart = positions.getStartPosition(unit, callNode);
        if (callStart < 0 || callStart >= sourceText.length()) {
            return;
        }
        List<String> paramNames = engine.resolveParameterNames(session, exec);
        boolean isConstructor = exec.getKind() == ElementKind.CONSTRUCTOR;
        String methodName = isConstructor ? "" : exec.getSimpleName().toString();
        boolean literalsOnly = ParameterHintPolicy.MODE_LITERALS.equals(paramMode);
        int count = Math.min(paramNames.size(), args.size());
        for (int i = 0; i < count; i++) {
            ExpressionTree arg = args.get(i);
            if (literalsOnly && !isLiteralArgument(arg)) {
                continue;
            }
            String paramName = paramNames.get(i);
            if (ParameterHintPolicy.shouldSuppressForCall(paramMode, methodName, paramNames.size(), paramName, isConstructor)) {
                continue;
            }
            if (ParameterHintPolicy.isSameNameArgument(extractArgumentIdentifier(arg), paramName)) {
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
            Position argPos = JavaCompilerEngine.offsetToPosition(lm, start);
            int line = argPos.getLine();
            int col = argPos.getCharacter();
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
        ExpressionTree unwrapped = unwrapParens(arg);
        if (unwrapped instanceof LiteralTree) {
            return true;
        }
        if (unwrapped instanceof UnaryTree unary && unwrapParens(unary.getExpression()) instanceof LiteralTree) {
            return true;
        }
        // Class literal (e.g., SgitConsoleApplication.class)
        if (unwrapped instanceof MemberSelectTree ms && ms.getIdentifier().contentEquals("class")) {
            return true;
        }
        return false;
    }

    private static String extractArgumentIdentifier(ExpressionTree arg) {
        ExpressionTree unwrapped = unwrapParens(arg);
        if (unwrapped instanceof IdentifierTree id) {
            return id.getName().toString();
        }
        if (unwrapped instanceof MemberSelectTree ms && !ms.getIdentifier().contentEquals("class")) {
            return ms.getIdentifier().toString();
        }
        return null;
    }

    private static ExpressionTree unwrapParens(ExpressionTree expr) {
        ExpressionTree cur = expr;
        while (cur instanceof ParenthesizedTree paren) {
            cur = paren.getExpression();
        }
        return cur;
    }

    private static void addCronHintIfApplicable(
            CompilationUnitTree unit,
            String sourceText,
            LineMap lm,
            SourcePositions positions,
            TreePath literalPath,
            LiteralTree node,
            String strVal,
            Range requestedRange,
            Set<String> emittedPositions,
            List<InlayHint> out
    ) {
        long start = positions.getStartPosition(unit, node);
        long end = positions.getEndPosition(unit, node);
        if (start < 0 || end <= start || end > sourceText.length()) {
            return;
        }
        Position endPos = JavaCompilerEngine.offsetToPosition(lm, end);
        int line = endPos.getLine();
        if (requestedRange != null
                && (line < requestedRange.getStart().getLine() || line > requestedRange.getEnd().getLine())) {
            return;
        }
        ZoneId zone = extractScheduledZone(literalPath);
        CronExpressionAnalyzer.Dialect dialect = detectCronDialect(literalPath);
        Optional<CronExpressionAnalyzer.CronAnalysis> analysisOpt =
                CronExpressionAnalyzer.analyzeStandalone(strVal, dialect, zone, null, 5);
        if (analysisOpt.isEmpty()) {
            return;
        }
        CronExpressionAnalyzer.CronAnalysis analysis = analysisOpt.get();
        String label = analysis.toInlayLabel();
        if (label.isEmpty() || !emittedPositions.add("cron:" + line + ":" + endPos.getCharacter())) {
            return;
        }
        InlayHint hint = new InlayHint(endPos, Either.forLeft(label));
        hint.setPaddingLeft(true);
        hint.setTooltip(Either.forRight(new MarkupContent(MarkupKind.MARKDOWN, analysis.toHoverMarkdown())));
        out.add(hint);
    }

    static ZoneId extractScheduledZone(TreePath path) {
        TreePath cur = path;
        while (cur != null) {
            if (cur.getLeaf() instanceof AnnotationTree ann) {
                String annType = ann.getAnnotationType().toString();
                if (annType.equals("Scheduled") || annType.endsWith(".Scheduled")) {
                    for (ExpressionTree arg : ann.getArguments()) {
                        if (arg instanceof AssignmentTree assign
                                && assign.getVariable().toString().equals("zone")
                                && assign.getExpression() instanceof LiteralTree lit
                                && lit.getValue() instanceof String z && !z.isBlank()) {
                            try {
                                return ZoneId.of(z.trim());
                            } catch (Exception ignored) {
                                return ZoneId.systemDefault();
                            }
                        }
                    }
                }
            }
            cur = cur.getParentPath();
        }
        return ZoneId.systemDefault();
    }

    static CronExpressionAnalyzer.Dialect detectCronDialect(TreePath path) {
        TreePath cur = path;
        while (cur != null) {
            Tree leaf = cur.getLeaf();
            if (leaf instanceof MethodInvocationTree call) {
                String sel = call.getMethodSelect().toString();
                if (sel.contains("CronScheduleBuilder") || sel.contains("org.quartz")) {
                    return CronExpressionAnalyzer.Dialect.QUARTZ;
                }
            } else if (leaf instanceof NewClassTree nc) {
                String id = nc.getIdentifier().toString();
                if (id.contains("org.quartz") || id.equals("CronExpression")) {
                    // Spring's CronExpression uses parse(), Quartz uses new CronExpression(...)
                    return CronExpressionAnalyzer.Dialect.QUARTZ;
                }
            }
            cur = cur.getParentPath();
        }
        return CronExpressionAnalyzer.Dialect.SPRING;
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
