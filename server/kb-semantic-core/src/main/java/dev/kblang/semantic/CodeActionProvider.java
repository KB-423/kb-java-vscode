package dev.kblang.semantic;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.Tree;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePathScanner;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionKind;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.TypeMirror;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Provides {@code textDocument/codeAction} quick fixes (auto-import, implement unimplemented methods,
 * create local variable) and {@code source.organizeImports}.
 */
public final class CodeActionProvider {

    private static final Pattern EN_SYMBOL = Pattern.compile("symbol:\\s+(?:class|variable|interface)\\s+([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern ZH_SYMBOL = Pattern.compile("符号:\\s*(?:类|变量|接口)\\s+([A-Za-z_][A-Za-z0-9_]*)");

    private CodeActionProvider() {
    }

    public static List<Either<org.eclipse.lsp4j.Command, CodeAction>> provide(
            JavaCompilerEngine engine,
            CodeActionParams params
    ) {
        String rawUri = params.getTextDocument().getUri();
        if (!rawUri.startsWith("file:")) {
            return List.of();
        }
        URI uri = Path.of(URI.create(rawUri)).toAbsolutePath().normalize().toUri();
        String sourceText = engine.getDocumentContent(uri);
        if (sourceText == null) {
            return List.of();
        }

        List<Either<org.eclipse.lsp4j.Command, CodeAction>> actions = new ArrayList<>();
        List<String> only = params.getContext() != null ? params.getContext().getOnly() : null;
        boolean wantsOrganize = only == null || only.isEmpty()
                || only.contains(CodeActionKind.SourceOrganizeImports)
                || only.contains(CodeActionKind.Source);
        boolean wantsQuickFix = only == null || only.isEmpty()
                || only.contains(CodeActionKind.QuickFix);

        if (wantsQuickFix && params.getContext() != null && params.getContext().getDiagnostics() != null) {
            for (Diagnostic diag : params.getContext().getDiagnostics()) {
                addQuickFixesForDiagnostic(engine, rawUri, uri, sourceText, diag, actions);
            }
        }

        if (wantsOrganize) {
            CodeAction organize = buildOrganizeImportsAction(engine, rawUri, uri, sourceText);
            if (organize != null) {
                actions.add(Either.forRight(organize));
            }
        }

        return actions;
    }

    private static void addQuickFixesForDiagnostic(
            JavaCompilerEngine engine,
            String rawUri,
            URI normalizedUri,
            String sourceText,
            Diagnostic diag,
            List<Either<org.eclipse.lsp4j.Command, CodeAction>> actions
    ) {
        String msg = diag.getMessage() != null ? diag.getMessage() : "";

        // 1. Auto-import & Create local variable for unresolved symbols
        String symbol = extractSymbolName(msg);
        if (symbol == null) {
            symbol = extractTokenAtRange(sourceText, diag.getRange());
        }
        if (symbol != null && !symbol.isBlank()
                && (msg.contains("cannot find symbol") || msg.contains("找不到符号"))) {
            String currentPkg = JavaCompilerEngine.extractPackageName(sourceText);
            Set<String> existing = JavaCompilerEngine.extractExistingImports(sourceText);
            List<GlobalClassIndex.ClassEntry> candidates = engine.getGlobalClassIndex().findExactBySimpleName(
                    symbol,
                    engine.visibleSourceRootsForFile(normalizedUri),
                    engine.visibleJarsForFile(normalizedUri)
            );
            int limit = 0;
            for (GlobalClassIndex.ClassEntry entry : candidates) {
                if (JavaCompilerEngine.needsImport(entry.packageName(), entry.fqn(), currentPkg, existing)) {
                    TextEdit edit = JavaCompilerEngine.createImportEdit(sourceText, entry.fqn());
                    if (edit != null) {
                        CodeAction ca = new CodeAction("Import '" + entry.simpleName() + "' (" + entry.fqn() + ")");
                        ca.setKind(CodeActionKind.QuickFix);
                        ca.setDiagnostics(List.of(diag));
                        ca.setEdit(new WorkspaceEdit(Map.of(rawUri, List.of(edit))));
                        if (limit == 0) {
                            ca.setIsPreferred(true);
                        }
                        actions.add(Either.forRight(ca));
                        if (++limit >= 8) {
                            break;
                        }
                    }
                }
            }

            // Also offer "Create local variable" when lowercase identifier is unresolved
            if (Character.isLowerCase(symbol.charAt(0))) {
                int line = diag.getRange().getStart().getLine();
                String[] lines = sourceText.split("\n", -1);
                if (line >= 0 && line < lines.length) {
                    String lineText = lines[line];
                    String indent = lineText.substring(0, lineText.length() - lineText.stripLeading().length());
                    Position insertPos = new Position(line, 0);
                    TextEdit edit = new TextEdit(new Range(insertPos, insertPos),
                            indent + "Object " + symbol + " = null;\n");
                    CodeAction ca = new CodeAction("Create local variable '" + symbol + "'");
                    ca.setKind(CodeActionKind.QuickFix);
                    ca.setDiagnostics(List.of(diag));
                    ca.setEdit(new WorkspaceEdit(Map.of(rawUri, List.of(edit))));
                    actions.add(Either.forRight(ca));
                }
            }
        }

        // 2. Implement unimplemented abstract/interface methods
        // Note: zh_CN javac prints "未覆盖<Type>中的抽象方法..." with the type name in between.
        if (msg.contains("does not override abstract method")
                || (msg.contains("未覆盖") && msg.contains("抽象方法"))) {
            CodeAction implAction = buildImplementMethodsAction(engine, rawUri, normalizedUri, sourceText, diag);
            if (implAction != null) {
                actions.add(Either.forRight(implAction));
            }
        }
    }

    private static CodeAction buildImplementMethodsAction(
            JavaCompilerEngine engine,
            String rawUri,
            URI normalizedUri,
            String sourceText,
            Diagnostic diag
    ) {
        try (JavaCompilerEngine.AnalysisSession session = engine.openSession(normalizedUri)) {
            if (session == null) {
                return null;
            }
            CompilationUnitTree unit = null;
            for (CompilationUnitTree u : session.units()) {
                if (Path.of(u.getSourceFile().toUri()).toAbsolutePath().normalize().toUri().equals(normalizedUri)) {
                    unit = u;
                    break;
                }
            }
            if (unit == null) {
                return null;
            }
            CompilationUnitTree targetUnit = unit;
            int diagLine = diag.getRange().getStart().getLine();
            LineMap lm = targetUnit.getLineMap();
            SourcePositions positions = session.positions();

            final ClassTree[] targetClass = new ClassTree[1];
            final TypeElement[] targetType = new TypeElement[1];
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitClass(ClassTree node, Void unused) {
                    long start = positions.getStartPosition(targetUnit, node);
                    if (start >= 0) {
                        int line = (int) (lm.getLineNumber(start) - 1);
                        if (Math.abs(line - diagLine) <= 2) {
                            Element el = session.trees().getElement(getCurrentPath());
                            if (el instanceof TypeElement te) {
                                targetClass[0] = node;
                                targetType[0] = te;
                            }
                        }
                    }
                    return super.visitClass(node, unused);
                }
            }.scan(targetUnit, null);

            if (targetClass[0] == null || targetType[0] == null) {
                return null;
            }

            Set<String> implementedSigs = new HashSet<>();
            for (Element member : targetType[0].getEnclosedElements()) {
                if (member instanceof ExecutableElement exec && !exec.getModifiers().contains(Modifier.ABSTRACT)) {
                    implementedSigs.add(methodKey(exec));
                }
            }

            List<ExecutableElement> missing = new ArrayList<>();
            for (Element member : session.elements().getAllMembers(targetType[0])) {
                if (member instanceof ExecutableElement exec
                        && exec.getModifiers().contains(Modifier.ABSTRACT)) {
                    if (implementedSigs.add(methodKey(exec))) {
                        missing.add(exec);
                    }
                }
            }
            if (missing.isEmpty()) {
                return null;
            }

            long classEnd = positions.getEndPosition(unit, targetClass[0]);
            if (classEnd <= 0) {
                return null;
            }
            int insertLine = (int) Math.max(0, lm.getLineNumber(classEnd) - 1);
            StringBuilder stubs = new StringBuilder();
            for (ExecutableElement exec : missing) {
                stubs.append("\n    @Override\n    public ")
                        .append(simplify(exec.getReturnType()))
                        .append(" ")
                        .append(exec.getSimpleName())
                        .append("(");
                List<? extends VariableElement> params = exec.getParameters();
                for (int i = 0; i < params.size(); i++) {
                    if (i > 0) stubs.append(", ");
                    stubs.append(simplify(params.get(i).asType()))
                            .append(" ")
                            .append(params.get(i).getSimpleName());
                }
                stubs.append(") {\n");
                String retType = exec.getReturnType().toString();
                if (!"void".equals(retType)) {
                    stubs.append("        return ").append(defaultReturnValue(retType)).append(";\n");
                }
                stubs.append("    }\n");
            }

            Position insertPos = new Position(insertLine, 0);
            TextEdit edit = new TextEdit(new Range(insertPos, insertPos), stubs.toString());
            CodeAction action = new CodeAction("Implement unimplemented methods (" + missing.size() + ")");
            action.setKind(CodeActionKind.QuickFix);
            action.setIsPreferred(true);
            action.setDiagnostics(List.of(diag));
            action.setEdit(new WorkspaceEdit(Map.of(rawUri, List.of(edit))));
            return action;
        } catch (Exception e) {
            return null;
        }
    }

    private static CodeAction buildOrganizeImportsAction(
            JavaCompilerEngine engine,
            String rawUri,
            URI normalizedUri,
            String sourceText
    ) {
        try (JavaCompilerEngine.AnalysisSession session = engine.openSession(normalizedUri)) {
            if (session == null) {
                return null;
            }
            CompilationUnitTree unit = null;
            for (CompilationUnitTree u : session.units()) {
                if (Path.of(u.getSourceFile().toUri()).toAbsolutePath().normalize().toUri().equals(normalizedUri)) {
                    unit = u;
                    break;
                }
            }
            if (unit == null || unit.getImports().isEmpty()) {
                return null;
            }

            Set<String> usedIdentifiers = new HashSet<>();
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitImport(ImportTree node, Void unused) {
                    return null; // Do not count identifiers inside import statements themselves
                }

                @Override
                public Void visitIdentifier(IdentifierTree node, Void unused) {
                    usedIdentifiers.add(node.getName().toString());
                    return super.visitIdentifier(node, unused);
                }
            }.scan(unit, null);

            TreeSet<String> keptStatic = new TreeSet<>();
            TreeSet<String> keptNormal = new TreeSet<>();
            LineMap lm = unit.getLineMap();
            SourcePositions positions = session.positions();

            long firstImportStart = Long.MAX_VALUE;
            long lastImportEnd = -1;
            for (ImportTree imp : unit.getImports()) {
                long s = positions.getStartPosition(unit, imp);
                long e = positions.getEndPosition(unit, imp);
                if (s >= 0) firstImportStart = Math.min(firstImportStart, s);
                if (e >= 0) lastImportEnd = Math.max(lastImportEnd, e);

                String qid = imp.getQualifiedIdentifier().toString();
                boolean keep = qid.endsWith(".*");
                if (!keep) {
                    int lastDot = qid.lastIndexOf('.');
                    String simple = lastDot >= 0 ? qid.substring(lastDot + 1) : qid;
                    keep = usedIdentifiers.contains(simple);
                }
                if (keep) {
                    if (imp.isStatic()) {
                        keptStatic.add("import static " + qid + ";");
                    } else {
                        keptNormal.add("import " + qid + ";");
                    }
                }
            }

            if (firstImportStart == Long.MAX_VALUE || lastImportEnd < firstImportStart) {
                return null;
            }

            StringBuilder organized = new StringBuilder();
            for (String s : keptNormal) {
                organized.append(s).append("\n");
            }
            if (!keptNormal.isEmpty() && !keptStatic.isEmpty()) {
                organized.append("\n");
            }
            for (String s : keptStatic) {
                organized.append(s).append("\n");
            }

            int startLine = (int) Math.max(0, lm.getLineNumber(firstImportStart) - 1);
            int endLine = (int) Math.max(startLine, lm.getLineNumber(lastImportEnd) - 1);
            String[] lines = sourceText.split("\n", -1);
            int endCol = endLine < lines.length ? lines[endLine].length() : 0;
            // Include trailing newline if replacing whole import block
            Range range = new Range(new Position(startLine, 0), new Position(endLine + 1 < lines.length ? endLine + 1 : endLine, endLine + 1 < lines.length ? 0 : endCol));

            String newText = organized.toString();
            CodeAction action = new CodeAction("Organize Imports");
            action.setKind(CodeActionKind.SourceOrganizeImports);
            action.setEdit(new WorkspaceEdit(Map.of(rawUri, List.of(new TextEdit(range, newText)))));
            return action;
        } catch (Exception e) {
            return null;
        }
    }

    private static String methodKey(ExecutableElement exec) {
        StringBuilder sb = new StringBuilder(exec.getSimpleName().toString()).append("(");
        List<? extends VariableElement> params = exec.getParameters();
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(params.get(i).asType().toString());
        }
        return sb.append(")").toString();
    }

    private static String simplify(TypeMirror tm) {
        return tm.toString().replace("java.lang.", "");
    }

    private static String defaultReturnValue(String typeName) {
        return switch (typeName) {
            case "boolean" -> "false";
            case "byte", "short", "int", "long", "float", "double", "char" -> "0";
            default -> "null";
        };
    }

    private static String extractSymbolName(String msg) {
        Matcher m1 = EN_SYMBOL.matcher(msg);
        if (m1.find()) return m1.group(1);
        Matcher m2 = ZH_SYMBOL.matcher(msg);
        if (m2.find()) return m2.group(1);
        return null;
    }

    private static String extractTokenAtRange(String sourceText, Range range) {
        if (range == null) return null;
        String[] lines = sourceText.split("\n", -1);
        int line = range.getStart().getLine();
        if (line < 0 || line >= lines.length) return null;
        String text = lines[line];
        int start = Math.max(0, Math.min(range.getStart().getCharacter(), text.length()));
        int end = start;
        while (end < text.length() && Character.isJavaIdentifierPart(text.charAt(end))) {
            end++;
        }
        return end > start ? text.substring(start, end) : null;
    }
}
