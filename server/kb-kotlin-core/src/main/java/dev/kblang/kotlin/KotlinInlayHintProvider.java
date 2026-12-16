package dev.kblang.kotlin;

import dev.kblang.api.cron.CronExpressionAnalyzer;
import dev.kblang.kotlin.k2.K2InlayHint;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.InlayHintKind;
import org.eclipse.lsp4j.MarkupContent;
import org.eclipse.lsp4j.MarkupKind;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Provides Kotlin/KTS {@code textDocument/inlayHint} parameter name hints, inferred variable type hints
 * via K2 Analysis API, and standalone Cron expression hints.
 */
public final class KotlinInlayHintProvider {

    private KotlinInlayHintProvider() {
    }

    public static List<InlayHint> provide(KotlinCompilerEngine engine, URI fileUri, Range requestedRange) {
        URI normalized = Path.of(fileUri).toAbsolutePath().normalize().toUri();
        String text = engine.getDocumentContent(normalized);
        if (text == null) {
            return List.of();
        }
        List<InlayHint> hints = new ArrayList<>();
        Optional<List<K2InlayHint>> k2HintsOpt = engine.collectK2InlayHints(normalized, requestedRange);
        if (k2HintsOpt.isPresent()) {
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
        }
        for (CronExpressionAnalyzer.StringLiteralSpan span : CronExpressionAnalyzer.scanStringLiterals(text)) {
            Position endPos = KotlinCompilerEngine.offsetToPositionPublic(text, span.endOffset());
            if (!inRange(endPos.getLine(), requestedRange)) {
                continue;
            }
            CronExpressionAnalyzer.analyzeStandalone(span.value()).ifPresent(analysis -> {
                String label = analysis.toInlayLabel();
                if (!label.isEmpty()) {
                    InlayHint hint = new InlayHint(endPos, Either.forLeft(label));
                    hint.setPaddingLeft(true);
                    hint.setTooltip(Either.forRight(new MarkupContent(MarkupKind.MARKDOWN, analysis.toHoverMarkdown())));
                    hints.add(hint);
                }
            });
        }
        return hints;
    }

    private static boolean inRange(int line, Range range) {
        if (line < 0) return false;
        if (range == null) return true;
        return line >= range.getStart().getLine() && line <= range.getEnd().getLine();
    }
}
