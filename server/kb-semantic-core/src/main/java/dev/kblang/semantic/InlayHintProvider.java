package dev.kblang.semantic;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.util.SourcePositions;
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
import java.util.List;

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
            LineMap lm = unit.getLineMap();
            SourcePositions positions = session.positions();
            List<InlayHint> hints = new ArrayList<>();

            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
                    Element el = session.trees().getElement(getCurrentPath());
                    if (el instanceof ExecutableElement exec) {
                        addHintsForCall(unit, lm, positions, exec, node.getArguments(), requestedRange, hints);
                    }
                    return super.visitMethodInvocation(node, unused);
                }

                @Override
                public Void visitNewClass(NewClassTree node, Void unused) {
                    Element el = session.trees().getElement(getCurrentPath());
                    if (el instanceof ExecutableElement exec) {
                        addHintsForCall(unit, lm, positions, exec, node.getArguments(), requestedRange, hints);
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
            CompilationUnitTree unit,
            LineMap lm,
            SourcePositions positions,
            ExecutableElement exec,
            List<? extends ExpressionTree> args,
            Range requestedRange,
            List<InlayHint> out
    ) {
        List<? extends VariableElement> params = exec.getParameters();
        int count = Math.min(params.size(), args.size());
        for (int i = 0; i < count; i++) {
            ExpressionTree arg = args.get(i);
            String paramName = params.get(i).getSimpleName().toString();
            if (paramName.isEmpty() || paramName.startsWith("arg")) {
                continue;
            }
            // Skip redundant hint when argument is an identifier with the exact same name
            if (arg instanceof IdentifierTree id && id.getName().toString().equals(paramName)) {
                continue;
            }
            long start = positions.getStartPosition(unit, arg);
            if (start < 0) {
                continue;
            }
            int line = (int) Math.max(0, lm.getLineNumber(start) - 1);
            int col = (int) Math.max(0, lm.getColumnNumber(start) - 1);
            if (requestedRange != null) {
                if (line < requestedRange.getStart().getLine() || line > requestedRange.getEnd().getLine()) {
                    continue;
                }
            }
            InlayHint hint = new InlayHint(new Position(line, col), Either.forLeft(paramName + ":"));
            hint.setKind(InlayHintKind.Parameter);
            hint.setPaddingRight(true);
            out.add(hint);
        }
    }
}
