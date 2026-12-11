package dev.kblang.kotlin;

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
import org.jetbrains.kotlin.descriptors.CallableMemberDescriptor;
import org.jetbrains.kotlin.descriptors.ClassDescriptor;
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor;
import org.jetbrains.kotlin.descriptors.FunctionDescriptor;
import org.jetbrains.kotlin.descriptors.Modality;
import org.jetbrains.kotlin.descriptors.PropertyDescriptor;
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor;
import org.jetbrains.kotlin.psi.KtClassOrObject;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtImportDirective;
import org.jetbrains.kotlin.psi.KtNameReferenceExpression;
import org.jetbrains.kotlin.psi.KtNamedDeclaration;
import org.jetbrains.kotlin.renderer.DescriptorRenderer;
import org.jetbrains.kotlin.resolve.BindingContext;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
        if (!rawUri.startsWith("file:")) {
            return List.of();
        }
        URI normalized = Path.of(URI.create(rawUri)).toAbsolutePath().normalize().toUri();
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

        if (msg.contains("ABSTRACT_MEMBER_NOT_IMPLEMENTED")
                || msg.contains("ABSTRACT_CLASS_MEMBER_NOT_IMPLEMENTED")) {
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
        try (KotlinCompilerEngine.Session session = engine.analyzeSession(normalized)) {
            if (session.targetFile() == null) return null;
            int offset = KotlinCompilerEngine.positionToOffsetPublic(session.targetFile().getText(),
                    new Position(diag.getRange().getStart().getLine() + session.lineOffset(),
                            diag.getRange().getStart().getCharacter()));
            if (offset < 0) return null;

            PsiElement leaf = session.targetFile().findElementAt(offset);
            KtClassOrObject targetClass = null;
            PsiElement cur = leaf;
            while (cur != null) {
                if (cur instanceof KtClassOrObject co) {
                    targetClass = co;
                    break;
                }
                cur = cur.getParent();
            }
            if (targetClass == null) return null;

            DeclarationDescriptor desc = session.bindingContext().get(BindingContext.DECLARATION_TO_DESCRIPTOR, targetClass);
            if (!(desc instanceof ClassDescriptor cd)) return null;

            Set<String> implemented = new HashSet<>();
            for (var decl : targetClass.getDeclarations()) {
                if (decl instanceof KtNamedDeclaration nd && nd.getName() != null) {
                    implemented.add(nd.getName());
                }
            }

            StringBuilder stubs = new StringBuilder();
            int count = 0;
            for (DeclarationDescriptor member : cd.getUnsubstitutedMemberScope()
                    .getContributedDescriptors(org.jetbrains.kotlin.resolve.scopes.DescriptorKindFilter.ALL, n -> true)) {
                if (member instanceof CallableMemberDescriptor cmd && cmd.getModality() == Modality.ABSTRACT) {
                    String name = cmd.getName().asString();
                    if (implemented.contains(name)) continue;
                    if (cmd instanceof FunctionDescriptor fn) {
                        stubs.append("\n    override fun ").append(name).append("(");
                        List<ValueParameterDescriptor> params = fn.getValueParameters();
                        for (int i = 0; i < params.size(); i++) {
                            if (i > 0) stubs.append(", ");
                            ValueParameterDescriptor p = params.get(i);
                            stubs.append(p.getName().asString()).append(": ")
                                    .append(DescriptorRenderer.SHORT_NAMES_IN_TYPES.renderType(p.getType()));
                        }
                        stubs.append(")");
                        if (fn.getReturnType() != null) {
                            String ret = DescriptorRenderer.SHORT_NAMES_IN_TYPES.renderType(fn.getReturnType());
                            if (!"Unit".equals(ret)) {
                                stubs.append(": ").append(ret);
                            }
                        }
                        stubs.append(" {\n        TODO(\"Not yet implemented\")\n    }\n");
                        count++;
                    } else if (cmd instanceof PropertyDescriptor pd) {
                        String type = DescriptorRenderer.SHORT_NAMES_IN_TYPES.renderType(pd.getType());
                        stubs.append("\n    override ")
                                .append(pd.isVar() ? "var " : "val ")
                                .append(name).append(": ").append(type)
                                .append("\n        get() = TODO(\"Not yet implemented\")\n");
                        count++;
                    }
                }
            }
            if (count == 0) return null;

            int endOffset = targetClass.getTextRange().getEndOffset();
            Position closePos = KotlinCompilerEngine.offsetToPositionPublic(sourceText,
                    Math.max(0, endOffset - 1));
            Position insertPos = new Position(closePos.getLine(), 0);
            TextEdit edit = new TextEdit(new Range(insertPos, insertPos), stubs.toString());
            CodeAction ca = new CodeAction("Implement abstract members (" + count + ")");
            ca.setKind(CodeActionKind.QuickFix);
            ca.setIsPreferred(true);
            ca.setDiagnostics(List.of(diag));
            ca.setEdit(new WorkspaceEdit(Map.of(rawUri, List.of(edit))));
            return ca;
        } catch (Exception e) {
            return null;
        }
    }

    private static CodeAction buildOrganizeImports(
            KotlinCompilerEngine engine,
            String rawUri,
            URI normalized,
            String sourceText
    ) {
        try (KotlinCompilerEngine.Session session = engine.analyzeSession(normalized)) {
            KtFile file = session.targetFile();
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

            String wrapped = file.getText();
            TreeSet<String> kept = new TreeSet<>();
            int firstOffset = Integer.MAX_VALUE;
            int lastOffset = -1;
            for (KtImportDirective imp : file.getImportDirectives()) {
                Position p = KotlinCompilerEngine.offsetToPositionPublic(wrapped, imp.getTextRange().getStartOffset());
                if (p.getLine() < session.lineOffset()) {
                    continue; // Skip synthetic KTS header imports
                }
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
            if (firstOffset == Integer.MAX_VALUE || lastOffset < firstOffset) {
                return null;
            }
            Position startPos = KotlinCompilerEngine.offsetToPositionPublic(wrapped, firstOffset);
            Position endPos = KotlinCompilerEngine.offsetToPositionPublic(wrapped, lastOffset);
            int sLine = Math.max(0, startPos.getLine() - session.lineOffset());
            int eLine = Math.max(sLine, endPos.getLine() - session.lineOffset());
            String[] origLines = sourceText.split("\n", -1);
            int nextLine = eLine + 1 < origLines.length ? eLine + 1 : eLine;
            int nextCol = eLine + 1 < origLines.length ? 0 : origLines[eLine].length();

            StringBuilder sb = new StringBuilder();
            for (String s : kept) {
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
