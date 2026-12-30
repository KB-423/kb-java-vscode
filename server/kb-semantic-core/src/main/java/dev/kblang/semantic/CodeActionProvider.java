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
import org.eclipse.lsp4j.RenameFile;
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
    private static final Pattern EN_PUBLIC_CLASS_FILE = Pattern.compile(
            "(?:class|interface|enum|record)\\s+([A-Za-z_$][A-Za-z0-9_$]*)\\s+is public,\\s+should be declared in a file named\\s+([A-Za-z_$][A-Za-z0-9_$]*\\.java)"
    );
    private static final Pattern ZH_PUBLIC_CLASS_FILE = Pattern.compile(
            "(?:类|接口|枚举|记录)\\s*([A-Za-z_$][A-Za-z0-9_$]*)\\s*是公共的[,，]\\s*应在名为\\s*([A-Za-z_$][A-Za-z0-9_$]*\\.java)\\s*的文件中声明"
    );

    private CodeActionProvider() {
    }

    public static List<Either<org.eclipse.lsp4j.Command, CodeAction>> provide(
            JavaCompilerEngine engine,
            CodeActionParams params
    ) {
        String rawUri = params.getTextDocument().getUri();
        if (!JavaCompilerEngine.isEditableUri(rawUri)) {
            return List.of();
        }
        URI uri = JavaCompilerEngine.resolveAnalysisUri(rawUri);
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

        // 0a. Package path mismatch quick fix
        if (isPackageMismatchDiagnostic(diag)) {
            engine.resolveExpectedPackageName(normalizedUri).ifPresent(expectedPkg -> {
                TextEdit fixEdit = JavaImportManager.createFixPackageEdit(sourceText, expectedPkg);
                if (fixEdit != null) {
                    String currentPkg = JavaCompilerEngine.extractPackageName(sourceText);
                    String title;
                    if (expectedPkg.isEmpty()) {
                        title = "Remove package declaration";
                    } else if (currentPkg.isEmpty()) {
                        title = "Add package declaration '" + expectedPkg + "'";
                    } else {
                        title = "Change package declaration to '" + expectedPkg + "'";
                    }
                    CodeAction fixAction = new CodeAction(title);
                    fixAction.setKind(CodeActionKind.QuickFix);
                    fixAction.setIsPreferred(true);
                    fixAction.setDiagnostics(List.of(diag));
                    fixAction.setEdit(new WorkspaceEdit(Map.of(rawUri, List.of(fixEdit))));
                    actions.add(Either.forRight(fixAction));
                }
            });
            return;
        }

        // 0b. Unused / redundant import quick fix
        if (isUnusedImportDiagnostic(diag) && diag.getRange() != null) {
            int importLine = diag.getRange().getStart().getLine();
            TextEdit removeEdit = JavaImportManager.createRemoveImportLineEdit(sourceText, importLine);
            if (removeEdit != null) {
                CodeAction removeAction = new CodeAction("Remove unused import");
                removeAction.setKind(CodeActionKind.QuickFix);
                removeAction.setIsPreferred(true);
                removeAction.setDiagnostics(List.of(diag));
                removeAction.setEdit(new WorkspaceEdit(Map.of(rawUri, List.of(removeEdit))));
                actions.add(Either.forRight(removeAction));
            }
            return;
        }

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

        // 3. Public class name does not match file name -> Rename file to '<DeclaredName>.java' / Rename type to '<FileName>'
        addPublicClassFileMismatchQuickFixes(rawUri, normalizedUri, sourceText, diag, msg, actions);
    }

    private static void addPublicClassFileMismatchQuickFixes(
            String rawUri,
            URI normalizedUri,
            String sourceText,
            Diagnostic diag,
            String msg,
            List<Either<org.eclipse.lsp4j.Command, CodeAction>> actions
    ) {
        String declaredName = null;
        String expectedFileName = null;
        Matcher en = EN_PUBLIC_CLASS_FILE.matcher(msg);
        if (en.find()) {
            declaredName = en.group(1);
            expectedFileName = en.group(2);
        } else {
            Matcher zh = ZH_PUBLIC_CLASS_FILE.matcher(msg);
            if (zh.find()) {
                declaredName = zh.group(1);
                expectedFileName = zh.group(2);
            }
        }
        if (declaredName == null || expectedFileName == null || JavaCompilerEngine.isUntitledUri(rawUri)) {
            return;
        }
        try {
            Path currentPath = Path.of(normalizedUri).toAbsolutePath().normalize();
            Path targetPath = currentPath.resolveSibling(expectedFileName);
            if (!java.nio.file.Files.exists(targetPath)) {
                WorkspaceEdit renameFileEdit = new WorkspaceEdit();
                renameFileEdit.setDocumentChanges(List.of(
                        Either.forRight(new RenameFile(rawUri, targetPath.toUri().toString()))
                ));
                CodeAction renameFileAction = new CodeAction("Rename file to '" + expectedFileName + "'");
                renameFileAction.setKind(CodeActionKind.QuickFix);
                renameFileAction.setIsPreferred(true);
                renameFileAction.setDiagnostics(List.of(diag));
                renameFileAction.setEdit(renameFileEdit);
                actions.add(Either.forRight(renameFileAction));
            }

            // Also offer renaming the declared type back to match the existing file name
            Path fileNamePath = currentPath.getFileName();
            if (fileNamePath != null && fileNamePath.toString().endsWith(".java") && diag.getRange() != null) {
                String currentSimple = fileNamePath.toString().substring(0, fileNamePath.toString().length() - ".java".length());
                int line = diag.getRange().getStart().getLine();
                String[] lines = sourceText.split("\n", -1);
                if (line >= 0 && line < lines.length && !currentSimple.isEmpty() && !currentSimple.equals(declaredName)) {
                    int col = lines[line].indexOf(declaredName);
                    if (col >= 0) {
                        Range nameRange = new Range(new Position(line, col), new Position(line, col + declaredName.length()));
                        CodeAction renameTypeAction = new CodeAction("Rename type to '" + currentSimple + "'");
                        renameTypeAction.setKind(CodeActionKind.QuickFix);
                        renameTypeAction.setDiagnostics(List.of(diag));
                        renameTypeAction.setEdit(new WorkspaceEdit(Map.of(rawUri, List.of(new TextEdit(nameRange, currentSimple)))));
                        actions.add(Either.forRight(renameTypeAction));
                    }
                }
            }
        } catch (Exception ignored) {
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
                URI uUri = u.getSourceFile().toUri();
                if ("file".equalsIgnoreCase(uUri.getScheme())
                        && Path.of(uUri).toAbsolutePath().normalize().toUri().equals(normalizedUri)) {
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
            TypeElement walk = targetType[0];
            while (walk != null && !"java.lang.Object".equals(walk.getQualifiedName().toString())) {
                for (Element member : walk.getEnclosedElements()) {
                    if (member instanceof ExecutableElement exec && !exec.getModifiers().contains(Modifier.ABSTRACT)) {
                        implementedSigs.add(methodKey(exec));
                    }
                }
                TypeMirror sup = walk.getSuperclass();
                if (sup instanceof javax.lang.model.type.DeclaredType dt && dt.asElement() instanceof TypeElement supTe) {
                    walk = supTe;
                } else {
                    break;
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

            long classStart = positions.getStartPosition(unit, targetClass[0]);
            long classEnd = positions.getEndPosition(unit, targetClass[0]);
            if (classEnd <= 0) {
                return null;
            }
            int startLine = classStart >= 0 ? (int) Math.max(0, lm.getLineNumber(classStart) - 1) : -1;
            int insertLine = (int) Math.max(0, lm.getLineNumber(classEnd) - 1);
            Position insertPos;
            if (insertLine == startLine && classEnd > 1) {
                int closeCol = (int) Math.max(0, lm.getColumnNumber(classEnd - 1) - 1);
                insertPos = new Position(insertLine, closeCol);
            } else {
                insertPos = new Position(insertLine, 0);
            }
            javax.lang.model.type.DeclaredType targetDeclared =
                    (targetType[0].asType() instanceof javax.lang.model.type.DeclaredType dt) ? dt : null;
            StringBuilder stubs = new StringBuilder();
            for (ExecutableElement exec : missing) {
                TypeMirror returnType = exec.getReturnType();
                List<? extends TypeMirror> paramTypes = exec.getParameters().stream().map(VariableElement::asType).toList();
                if (targetDeclared != null) {
                    try {
                        TypeMirror asMem = session.types().asMemberOf(targetDeclared, exec);
                        if (asMem instanceof javax.lang.model.type.ExecutableType execType) {
                            returnType = execType.getReturnType();
                            paramTypes = execType.getParameterTypes();
                        }
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                List<String> paramNames = engine.resolveParameterNamesPublic(session, exec);
                stubs.append("\n    @Override\n    public ")
                        .append(simplify(returnType))
                        .append(" ")
                        .append(exec.getSimpleName())
                        .append("(");
                for (int i = 0; i < paramTypes.size(); i++) {
                    if (i > 0) stubs.append(", ");
                    String pName = i < paramNames.size() ? paramNames.get(i) : exec.getParameters().get(i).getSimpleName().toString();
                    stubs.append(simplify(paramTypes.get(i)))
                            .append(" ")
                            .append(pName);
                }
                stubs.append(") {\n");
                String retType = returnType.toString();
                if (!"void".equals(retType)) {
                    stubs.append("        return ").append(defaultReturnValue(retType)).append(";\n");
                }
                stubs.append("    }\n");
            }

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
                URI uUri = u.getSourceFile().toUri();
                if ("file".equalsIgnoreCase(uUri.getScheme())
                        && Path.of(uUri).toAbsolutePath().normalize().toUri().equals(normalizedUri)) {
                    unit = u;
                    break;
                }
            }
            if (unit == null || unit.getImports().isEmpty()) {
                return null;
            }

            String currentPkg = unit.getPackageName() != null ? unit.getPackageName().toString() : "";
            Set<String> usedIdentifiers = JavaImportManager.collectUsedIdentifiers(unit, sourceText);
            boolean hasWildcardImport = false;
            for (ImportTree imp : unit.getImports()) {
                if (!imp.isStatic() && imp.getQualifiedIdentifier().toString().endsWith(".*")) {
                    hasWildcardImport = true;
                    break;
                }
            }

            List<JavaImportManager.ImportEntry> kept = new ArrayList<>();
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
                boolean isStatic = imp.isStatic();
                boolean isModule = JavaImportManager.isModuleImport(imp, sourceText, s, e);
                boolean keep = isModule || qid.endsWith(".*");
                if (!keep) {
                    int lastDot = qid.lastIndexOf('.');
                    String ownerPrefix = lastDot > 0 ? qid.substring(0, lastDot) : "";
                    String simple = lastDot >= 0 ? qid.substring(lastDot + 1) : qid;
                    boolean redundantSamePkg = !isStatic && !currentPkg.isEmpty() && ownerPrefix.equals(currentPkg);
                    boolean redundantJavaLang = !isStatic && !hasWildcardImport && "java.lang".equals(ownerPrefix);
                    keep = !redundantSamePkg && !redundantJavaLang && usedIdentifiers.contains(simple);
                }
                if (keep) {
                    kept.add(new JavaImportManager.ImportEntry(isStatic, isModule, qid));
                }
            }

            if (firstImportStart == Long.MAX_VALUE || lastImportEnd < firstImportStart) {
                return null;
            }

            String lineSep = sourceText.contains("\r\n") ? "\r\n" : "\n";
            String newText = JavaImportManager.formatImports(kept, lineSep);

            int startLine = (int) Math.max(0, lm.getLineNumber(firstImportStart) - 1);
            int endLine = (int) Math.max(startLine, lm.getLineNumber(lastImportEnd) - 1);
            String[] lines = sourceText.split("\n", -1);
            int endCol = endLine < lines.length ? lines[endLine].length() : 0;
            // Include trailing newline if replacing whole import block
            Range range = new Range(new Position(startLine, 0), new Position(endLine + 1 < lines.length ? endLine + 1 : endLine, endLine + 1 < lines.length ? 0 : endCol));

            CodeAction action = new CodeAction("Organize Imports");
            action.setKind(CodeActionKind.SourceOrganizeImports);
            action.setEdit(new WorkspaceEdit(Map.of(rawUri, List.of(new TextEdit(range, newText)))));
            return action;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isPackageMismatchDiagnostic(Diagnostic diag) {
        return diag != null
                && diag.getCode() != null
                && diag.getCode().isLeft()
                && JavaImportManager.PACKAGE_MISMATCH_CODE.equals(diag.getCode().getLeft());
    }

    private static boolean isUnusedImportDiagnostic(Diagnostic diag) {
        if (diag == null) {
            return false;
        }
        if (diag.getCode() != null && diag.getCode().isLeft()
                && JavaImportManager.UNUSED_IMPORT_CODE.equals(diag.getCode().getLeft())) {
            return true;
        }
        return diag.getTags() != null
                && diag.getTags().contains(org.eclipse.lsp4j.DiagnosticTag.Unnecessary)
                && JavaImportManager.DIAGNOSTIC_SOURCE.equals(diag.getSource());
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
