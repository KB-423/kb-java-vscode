package dev.kblang.semantic;

import org.eclipse.lsp4j.FormattingOptions;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;

import java.util.ArrayList;
import java.util.List;

/**
 * Lightweight, dependency-free Java source formatter for {@code textDocument/formatting}.
 * Normalizes line indentation according to brace/paren depth and {@link FormattingOptions},
 * trims trailing whitespace, and preserves string literals, text blocks, and comments.
 */
public final class JavaCodeFormatter {

    private JavaCodeFormatter() {
    }

    public static List<TextEdit> format(String source, FormattingOptions options) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        int tabSize = options != null && options.getTabSize() > 0 ? options.getTabSize() : 4;
        boolean insertSpaces = options == null || options.isInsertSpaces();
        String indentUnit = insertSpaces ? " ".repeat(tabSize) : "\t";

        String formatted = formatText(source, indentUnit);
        if (formatted.equals(source)) {
            return List.of();
        }

        String[] oldLines = source.split("\n", -1);
        int lastLine = Math.max(0, oldLines.length - 1);
        int lastCol = oldLines[lastLine].length();
        Range fullRange = new Range(new Position(0, 0), new Position(lastLine, lastCol));
        return List.of(new TextEdit(fullRange, formatted));
    }

    static String formatText(String source, String indentUnit) {
        String normalized = source.replace("\r\n", "\n").replace("\r", "\n");
        String[] lines = normalized.split("\n", -1);

        // Preserve trailing newline behavior
        boolean hadTrailingNewline = normalized.endsWith("\n");
        int lineCount = hadTrailingNewline ? lines.length - 1 : lines.length;

        List<String> out = new ArrayList<>(lineCount);
        int braceDepth = 0;
        boolean inBlockComment = false;
        boolean inTextBlock = false;
        int consecutiveBlankLines = 0;

        for (int i = 0; i < lineCount; i++) {
            String raw = lines[i];
            String trimmed = raw.strip();

            if (inTextBlock) {
                out.add(raw.stripTrailing());
                if (containsUnescapedTextBlockEnd(raw)) {
                    inTextBlock = false;
                }
                consecutiveBlankLines = 0;
                continue;
            }

            if (trimmed.isEmpty()) {
                if (consecutiveBlankLines < 1 && !out.isEmpty()) {
                    out.add("");
                }
                consecutiveBlankLines++;
                continue;
            }
            consecutiveBlankLines = 0;

            if (inBlockComment) {
                String prefix = indentUnit.repeat(Math.max(0, braceDepth));
                if (trimmed.startsWith("*")) {
                    out.add(prefix + " " + trimmed);
                } else {
                    out.add(prefix + trimmed);
                }
                if (trimmed.contains("*/")) {
                    inBlockComment = false;
                }
                continue;
            }

            int leadingClosing = countLeadingClosingBraces(trimmed);
            int lineIndent = Math.max(0, braceDepth - leadingClosing);
            String indent = indentUnit.repeat(lineIndent);
            out.add(indent + trimmed);

            // Scan line for braces, block comments, and text blocks
            ScanState state = scanLine(trimmed);
            braceDepth = Math.max(0, braceDepth + state.netBraces);
            inBlockComment = state.startsBlockComment;
            inTextBlock = state.startsTextBlock;
        }

        String joined = String.join("\n", out);
        if (hadTrailingNewline || !joined.isEmpty()) {
            joined += "\n";
        }
        return joined;
    }

    private static int countLeadingClosingBraces(String trimmed) {
        int count = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '}') {
                count++;
            } else if (!Character.isWhitespace(c)) {
                break;
            }
        }
        return count;
    }

    private static boolean containsUnescapedTextBlockEnd(String line) {
        int idx = line.indexOf("\"\"\"");
        while (idx >= 0) {
            if (idx == 0 || line.charAt(idx - 1) != '\\') {
                return true;
            }
            idx = line.indexOf("\"\"\"", idx + 3);
        }
        return false;
    }

    private record ScanState(int netBraces, boolean startsBlockComment, boolean startsTextBlock) {
    }

    private static ScanState scanLine(String line) {
        int netBraces = 0;
        boolean inString = false;
        boolean inChar = false;
        boolean inBlockComment = false;
        boolean inTextBlock = false;

        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            char next = i + 1 < line.length() ? line.charAt(i + 1) : '\0';

            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (inTextBlock) {
                if (c == '\\') {
                    i++;
                    continue;
                }
                if (c == '"' && i + 2 < line.length() && line.charAt(i + 1) == '"' && line.charAt(i + 2) == '"') {
                    inTextBlock = false;
                    i += 2;
                }
                continue;
            }
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (inChar) {
                if (c == '\\') {
                    i++;
                } else if (c == '\'') {
                    inChar = false;
                }
                continue;
            }

            if (c == '/' && next == '/') {
                break;
            }
            if (c == '/' && next == '*') {
                inBlockComment = true;
                i++;
                continue;
            }
            if (c == '"' && i + 2 < line.length() && line.charAt(i + 1) == '"' && line.charAt(i + 2) == '"') {
                inTextBlock = true;
                i += 2;
                continue;
            }
            if (c == '"') {
                inString = true;
                continue;
            }
            if (c == '\'') {
                inChar = true;
                continue;
            }
            if (c == '{') {
                netBraces++;
            } else if (c == '}') {
                netBraces--;
            }
        }
        return new ScanState(netBraces, inBlockComment, inTextBlock);
    }
}
