package dev.kblang.kotlin;

import dev.kblang.kotlin.k2.K2AbstractMembersResult;
import dev.kblang.kotlin.k2.K2AnalysisFacade;
import dev.kblang.kotlin.k2.K2OrganizeImportsResult;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionKind;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiRecursiveElementWalkingVisitor;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtImportDirective;
import org.jetbrains.kotlin.psi.KtNameReferenceExpression;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Provides Kotlin/KTS {@code textDocument/codeAction} quick fixes (auto-import, implement abstract members)
 * and {@code source.organizeImports}.
 */
public final class KotlinCodeActionProvider {

    private KotlinCodeActionProvider() {
    }

    public static List<Either<Command, CodeAction>> provide(
            KotlinCompilerEngine engine,
            CodeActionParams params
    ) {
        String rawUri = params.getTextDocument().getUri();
        if (!KbKotlinTextDocumentService.isEditableUri(rawUri)) {
            return List.of();
        }
        URI normalized = KbKotlinTextDocumentService.resolveAnalysisUri(rawUri);
        String sourceText = engine.getDocumentContent(normalized);
        if (sourceText == null) {
            return List.of();
        }

        List<Either<Command, CodeAction>> actions = new ArrayList<>();
        List<String> only = params.getContext() != null ? params.getContext().getOnly() : null;
        boolean wantsQuickFix = only == null || only.isEmpty() || only.contains(CodeActionKind.QuickFix);
        boolean wantsOrganize = only == null || only.isEmpty()
                || only.contains(CodeActionKind.SourceOrganizeImports)
                || only.contains(CodeActionKind.Source);

        if (wantsQuickFix && params.getContext() != null && params.getContext().getDiagnostics() != null) {
            for (Diagnostic diag : params.getContext().getDiagnostics()) {
                addQuickFixes(engine, rawUri, normalized, sourceText, diag, actions);
            }
        }

        if (wantsOrganize) {
            CodeAction organize = buildOrganizeImports(engine, rawUri, normalized, sourceText);
            if (organize != null) {
                actions.add(Either.forRight(organize));
            }
        }
        return actions;
    }

    private static void addQuickFixes(
            KotlinCompilerEngine engine,
            String rawUri,
            URI normalized,
            String sourceText,
            Diagnostic diag,
            List<Either<Command, CodeAction>> actions
    ) {
        String msg = diag.getMessage() != null ? diag.getMessage() : "";
        if (msg.contains("UNRESOLVED_REFERENCE") || msg.contains("Unresolved reference")) {
            String symbol = extractTokenAtRange(sourceText, diag.getRange());
            if (symbol != null && !symbol.isBlank()) {
                String currentPkg = KotlinCompilerEngine.extractPackageName(sourceText);
                Set<String> existing = KotlinCompilerEngine.extractExistingImports(sourceText);
                List<KotlinGlobalIndex.ClassEntry> candidates = new ArrayList<>();
                candidates.addAll(engine.getGlobalIndex().findExactBySimpleName(symbol));
                candidates.addAll(engine.getGlobalIndex().findTopLevelExact(symbol));
                Set<String> seenFqns = new HashSet<>();
                int count = 0;
                for (KotlinGlobalIndex.ClassEntry entry : candidates) {
                    if (!seenFqns.add(entry.fqn())) continue;
                    if (KotlinCompilerEngine.needsImport(entry.packageName(), entry.fqn(), currentPkg, existing)) {
                        TextEdit edit = KotlinCompilerEngine.createImportEdit(sourceText, entry.fqn());
                        if (edit != null) {
                            CodeAction ca = new CodeAction("Import '" + entry.simpleName() + "' (" + entry.fqn() + ")");
                            ca.setKind(CodeActionKind.QuickFix);
                            ca.setDiagnostics(List.of(diag));
                            ca.setEdit(new WorkspaceEdit(Map.of(rawUri, List.of(edit))));
                            if (count == 0) ca.setIsPreferred(true);
                            actions.add(Either.forRight(ca));
                            if (++count >= 8) break;
                        }
                    }
                }
            }
        }

        String codeStr = diag.getCode() != null && diag.getCode().isLeft() ? diag.getCode().getLeft() : "";
        if (msg.contains("ABSTRACT_MEMBER_NOT_IMPLEMENTED")
                || msg.contains("ABSTRACT_CLASS_MEMBER_NOT_IMPLEMENTED")
                || msg.contains("does not implement abstract")
                || codeStr.contains("ABSTRACT_MEMBER_NOT_IMPLEMENTED")
                || codeStr.contains("ABSTRACT_CLASS_MEMBER_NOT_IMPLEMENTED")) {
            CodeAction impl = buildImplementMembersAction(engine, rawUri, normalized, sourceText, diag);
            if (impl != null) {
                actions.add(Either.forRight(impl));
            }
        }
    }

    private static CodeAction buildImplementMembersAction(
            KotlinCompilerEngine engine,
            String rawUri,
            URI normalized,
            String sourceText,
            Diagnostic diag
    ) {
        Optional<K2AbstractMembersResult> resOpt = engine.findK2MissingAbstractMembers(
                normalized, diag.getRange().getStart()
        );
        if (resOpt.isEmpty() || resOpt.get().memberCount() == 0) {
            return null;
        }
        K2AbstractMembersResult res = resOpt.get();
        int endIdx = Math.max(0, Math.min(res.classEndOffset(), sourceText.length()));
        boolean hasBody = endIdx > 0 && sourceText.charAt(endIdx - 1) == '}';
        TextEdit edit;
        if (hasBody) {
            Position closePos = KotlinCompilerEngine.offsetToPositionPublic(sourceText, endIdx - 1);
            int openBrace = sourceText.lastIndexOf('{', endIdx - 1);
            Position openPos = openBrace >= 0
                    ? KotlinCompilerEngine.offsetToPositionPublic(sourceText, openBrace)
                    : null;
            Position insertPos = (openPos != null && openPos.getLine() == closePos.getLine())
                    ? closePos
                    : new Position(closePos.getLine(), 0);
            edit = new TextEdit(new Range(insertPos, insertPos), res.stubsText());
        } else {
            Position endPos = KotlinCompilerEngine.offsetToPositionPublic(sourceText, endIdx);
            edit = new TextEdit(new Range(endPos, endPos), " {" + res.stubsText() + "}");
        }
        CodeAction ca = new CodeAction("Implement abstract members (" + res.memberCount() + ")");
        ca.setKind(CodeActionKind.QuickFix);
        ca.setIsPreferred(true);
        ca.setDiagnostics(List.of(diag));
        ca.setEdit(new WorkspaceEdit(Map.of(rawUri, List.of(edit))));
        return ca;
    }

    private static CodeAction buildOrganizeImports(
            KotlinCompilerEngine engine,
            String rawUri,
            URI normalized,
            String sourceText
    ) {
        try {
            int firstOffset;
            int lastOffset;
            List<String> keptList;

            Optional<K2OrganizeImportsResult> k2Opt = engine.organizeK2Imports(normalized);
            if (k2Opt.isPresent()) {
                K2OrganizeImportsResult res = k2Opt.get();
                firstOffset = res.startOffset();
                lastOffset = res.endOffset();
                keptList = res.keptImports();
            } else {
                String fileName = Path.of(normalized).getFileName().toString();
                KtFile file = K2AnalysisFacade.parseFile(fileName, sourceText);
                if (file == null || file.getImportDirectives().isEmpty()) {
                    return null;
                }
                Set<String> usedNames = new HashSet<>();
                file.accept(new PsiRecursiveElementWalkingVisitor() {
                    @Override
                    public void visitElement(PsiElement element) {
                        if (element instanceof KtImportDirective) {
                            return;
                        }
                        if (element instanceof KtNameReferenceExpression ref) {
                            usedNames.add(ref.getReferencedName());
                        }
                        super.visitElement(element);
                    }
                });

                TreeSet<String> kept = new TreeSet<>();
                firstOffset = Integer.MAX_VALUE;
                lastOffset = -1;
                for (KtImportDirective imp : file.getImportDirectives()) {
                    firstOffset = Math.min(firstOffset, imp.getTextRange().getStartOffset());
                    lastOffset = Math.max(lastOffset, imp.getTextRange().getEndOffset());
                    if (imp.isAllUnder() || imp.getAliasName() != null) {
                        kept.add(imp.getText().strip());
                    } else if (imp.getImportedFqName() != null) {
                        String simple = imp.getImportedFqName().shortName().asString();
                        if (usedNames.contains(simple)) {
                            kept.add(imp.getText().strip());
                        }
                    }
                }
                keptList = new ArrayList<>(kept);
            }
            if (firstOffset == Integer.MAX_VALUE || lastOffset < firstOffset) {
                return null;
            }
            Position startPos = KotlinCompilerEngine.offsetToPositionPublic(sourceText, firstOffset);
            Position endPos = KotlinCompilerEngine.offsetToPositionPublic(sourceText, lastOffset);
            int sLine = Math.max(0, startPos.getLine());
            int eLine = Math.max(sLine, endPos.getLine());
            String[] origLines = sourceText.split("\n", -1);
            int nextLine = eLine + 1 < origLines.length ? eLine + 1 : eLine;
            int nextCol = eLine + 1 < origLines.length ? 0 : origLines[eLine].length();

            StringBuilder sb = new StringBuilder();
            for (String s : keptList) {
                sb.append(s).append("\n");
            }
            CodeAction ca = new CodeAction("Organize Imports");
            ca.setKind(CodeActionKind.SourceOrganizeImports);
            ca.setEdit(new WorkspaceEdit(Map.of(rawUri, List.of(
                    new TextEdit(new Range(new Position(sLine, 0), new Position(nextLine, nextCol)), sb.toString())
            ))));
            return ca;
        } catch (Exception e) {
            return null;
        }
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
