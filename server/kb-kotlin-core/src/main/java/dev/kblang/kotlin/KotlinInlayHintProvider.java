package dev.kblang.kotlin;

import dev.kblang.kotlin.k2.K2InlayHint;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.InlayHintKind;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiRecursiveElementWalkingVisitor;
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor;
import org.jetbrains.kotlin.descriptors.FunctionDescriptor;
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor;
import org.jetbrains.kotlin.descriptors.VariableDescriptor;
import org.jetbrains.kotlin.psi.KtCallExpression;
import org.jetbrains.kotlin.psi.KtExpression;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtNameReferenceExpression;
import org.jetbrains.kotlin.psi.KtProperty;
import org.jetbrains.kotlin.psi.KtReferenceExpression;
import org.jetbrains.kotlin.psi.KtValueArgument;
import org.jetbrains.kotlin.renderer.DescriptorRenderer;
import org.jetbrains.kotlin.resolve.BindingContext;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Provides Kotlin/KTS {@code textDocument/inlayHint} parameter name hints and inferred variable type hints.
 */
public final class KotlinInlayHintProvider {

    private KotlinInlayHintProvider() {
    }

    public static List<InlayHint> provide(KotlinCompilerEngine engine, URI fileUri, Range requestedRange) {
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        Optional<List<K2InlayHint>> k2HintsOpt = engine.collectK2InlayHints(normalized);
        if (k2HintsOpt.isPresent()) {
            String text = engine.getDocumentContent(normalized);
            if (text == null) {
                return List.of();
            }
            List<InlayHint> hints = new ArrayList<>();
            for (K2InlayHint kh : k2HintsOpt.get()) {
                int off = Math.max(0, Math.min(kh.offset(), text.length()));
                Position p = KotlinCompilerEngine.offsetToPositionPublic(text, off);
                if (inRange(p.getLine(), requestedRange)) {
                    InlayHint hint = new InlayHint(p, Either.forLeft(kh.label()));
                    if ("PARAMETER".equals(kh.kind())) {
                        hint.setKind(InlayHintKind.Parameter);
                        hint.setPaddingRight(true);
                    } else {
                        hint.setKind(InlayHintKind.Type);
                        hint.setPaddingLeft(false);
                    }
                    hints.add(hint);
                }
            }
            return hints;
        }
        try (KotlinCompilerEngine.Session session = engine.analyzeSession(normalized)) {
            KtFile file = session.targetFile();
            if (file == null) {
                return List.of();
            }
            String wrappedText = file.getText();
            int lineOffset = session.lineOffset();
            BindingContext bc = session.bindingContext();
            List<InlayHint> hints = new ArrayList<>();

            file.accept(new PsiRecursiveElementWalkingVisitor() {
                @Override
                public void visitElement(PsiElement element) {
                    if (element instanceof KtCallExpression call) {
                        KtExpression callee = call.getCalleeExpression();
                        DeclarationDescriptor desc = callee instanceof KtReferenceExpression ref
                                ? bc.get(BindingContext.REFERENCE_TARGET, ref)
                                : null;
                        if (desc instanceof FunctionDescriptor fn && call.getValueArgumentList() != null) {
                            List<ValueParameterDescriptor> params = fn.getValueParameters();
                            List<KtValueArgument> args = call.getValueArgumentList().getArguments();
                            int count = Math.min(params.size(), args.size());
                            for (int i = 0; i < count; i++) {
                                KtValueArgument arg = args.get(i);
                                if (arg.isNamed()) continue;
                                String pName = params.get(i).getName().asString();
                                if (pName.isEmpty() || pName.startsWith("p") && pName.length() <= 3) continue;
                                KtExpression argExpr = arg.getArgumentExpression();
                                if (argExpr instanceof KtNameReferenceExpression nr
                                        && nr.getReferencedName().equals(pName)) {
                                    continue;
                                }
                                Position p = KotlinCompilerEngine.offsetToPositionPublic(
                                        wrappedText, arg.getTextRange().getStartOffset());
                                int realLine = p.getLine() - lineOffset;
                                if (inRange(realLine, requestedRange)) {
                                    InlayHint hint = new InlayHint(
                                            new Position(realLine, p.getCharacter()),
                                            Either.forLeft(pName + " ="));
                                    hint.setKind(InlayHintKind.Parameter);
                                    hint.setPaddingRight(true);
                                    hints.add(hint);
                                }
                            }
                        }
                    } else if (element instanceof KtProperty prop
                            && prop.hasInitializer()
                            && prop.getTypeReference() == null
                            && prop.getNameIdentifier() != null) {
                        VariableDescriptor vd = bc.get(BindingContext.VARIABLE, prop);
                        if (vd == null) {
                            DeclarationDescriptor d = bc.get(BindingContext.DECLARATION_TO_DESCRIPTOR, prop);
                            if (d instanceof VariableDescriptor v) vd = v;
                        }
                        if (vd != null) {
                            String typeStr = DescriptorRenderer.SHORT_NAMES_IN_TYPES.renderType(vd.getType());
                            if (!typeStr.contains("ERROR")) {
                                Position p = KotlinCompilerEngine.offsetToPositionPublic(
                                        wrappedText, prop.getNameIdentifier().getTextRange().getEndOffset());
                                int realLine = p.getLine() - lineOffset;
                                if (inRange(realLine, requestedRange)) {
                                    InlayHint hint = new InlayHint(
                                            new Position(realLine, p.getCharacter()),
                                            Either.forLeft(": " + typeStr));
                                    hint.setKind(InlayHintKind.Type);
                                    hint.setPaddingLeft(false);
                                    hints.add(hint);
                                }
                            }
                        }
                    }
                    super.visitElement(element);
                }
            });

            return hints;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static boolean inRange(int line, Range range) {
        if (line < 0) return false;
        if (range == null) return true;
        return line >= range.getStart().getLine() && line <= range.getEnd().getLine();
    }
}
