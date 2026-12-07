package dev.kblang.kotlin;

import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * IDEA-style Kotlin/KTS postfix completion templates ({@code .var}, {@code .val}, {@code .sout},
 * {@code .if}, {@code .null}, {@code .notnull}, {@code .for}, {@code .return}).
 */
public final class KotlinPostfixProvider {

    private record PostfixTemplate(String key, String detail, String expansion) {
    }

    private static final List<PostfixTemplate> TEMPLATES = List.of(
            new PostfixTemplate("val", "Introduce val (val x = expr)", "val ${1:value} = %s$0"),
            new PostfixTemplate("var", "Introduce var (var x = expr)", "var ${1:value} = %s$0"),
            new PostfixTemplate("sout", "Print with println(expr)", "println(%s)$0"),
            new PostfixTemplate("if", "Wrap in if (...)", "if (%s) {\n    $0\n}"),
            new PostfixTemplate("null", "Check if == null", "if (%s == null) {\n    $0\n}"),
            new PostfixTemplate("notnull", "Check if != null", "if (%s != null) {\n    $0\n}"),
            new PostfixTemplate("for", "Iterate with for-in", "for (${1:item} in %s) {\n    $0\n}"),
            new PostfixTemplate("return", "Return expression", "return %s$0")
    );

    private KotlinPostfixProvider() {
    }

    public static List<CompletionItem> provide(
            String lineText,
            int lineIdx,
            int dotIdx,
            String prefix
    ) {
        if (lineText == null || dotIdx <= 0) {
            return List.of();
        }
        String beforeDot = lineText.substring(0, dotIdx);
        int exprStart = findExpressionStart(beforeDot);
        String expr = beforeDot.substring(exprStart).trim();
        if (expr.isEmpty()) {
            return List.of();
        }

        String lowerPrefix = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        int replaceEnd = Math.min(lineText.length(), dotIdx + 1 + (prefix != null ? prefix.length() : 0));
        Range replaceRange = new Range(new Position(lineIdx, exprStart), new Position(lineIdx, replaceEnd));

        List<CompletionItem> items = new ArrayList<>();
        int rank = 0;
        for (PostfixTemplate tpl : TEMPLATES) {
            if (!lowerPrefix.isEmpty() && !tpl.key().startsWith(lowerPrefix)) {
                continue;
            }
            CompletionItem item = new CompletionItem(tpl.key());
            item.setKind(CompletionItemKind.Snippet);
            item.setDetail(tpl.detail());
            item.setFilterText(tpl.key());
            item.setInsertTextFormat(InsertTextFormat.Snippet);
            item.setTextEdit(Either.forLeft(new TextEdit(replaceRange, String.format(tpl.expansion(), expr))));
            item.setSortText(String.format("90_%02d_%s", rank++, tpl.key()));
            items.add(item);
        }
        return items;
    }

    private static int findExpressionStart(String beforeDot) {
        int i = beforeDot.length() - 1;
        int parenDepth = 0;
        int bracketDepth = 0;
        while (i >= 0) {
            char c = beforeDot.charAt(i);
            if (c == ')') parenDepth++;
            else if (c == '(') {
                if (parenDepth == 0) break;
                parenDepth--;
            } else if (c == ']') bracketDepth++;
            else if (c == '[') {
                if (bracketDepth == 0) break;
                bracketDepth--;
            } else if (parenDepth == 0 && bracketDepth == 0) {
                if (Character.isWhitespace(c) || c == '=' || c == ';' || c == '{' || c == ',' || c == '!') {
                    break;
                }
            }
            i--;
        }
        return i + 1;
    }
}
