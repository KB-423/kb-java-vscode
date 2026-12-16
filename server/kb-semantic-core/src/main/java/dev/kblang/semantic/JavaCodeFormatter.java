package dev.kblang.semantic;

import com.palantir.javaformat.java.Formatter;
import com.palantir.javaformat.java.FormatterException;
import com.palantir.javaformat.java.JavaFormatterOptions;
import com.palantir.javaformat.java.RemoveUnusedImports;
import org.eclipse.lsp4j.FormattingOptions;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Java source formatter supporting IntelliJ IDEA's default code style ({@code idea}, default)
 * as well as {@code palantir-java-format} presets ({@code palantir}, {@code aosp}, {@code google})
 * and user-customizable variables ({@code formatJavadoc}, {@code fixImports}, {@code indentSize},
 * {@code useTabs}, {@code insertFinalNewline}, {@code trimTrailingWhitespace}).
 */
public final class JavaCodeFormatter {

    public record FormatSettings(
            String style,
            boolean formatJavadoc,
            boolean fixImports,
            int indentSize,
            boolean useTabs,
            boolean insertFinalNewline,
            boolean trimTrailingWhitespace
    ) {
        public static FormatSettings defaults() {
            return new FormatSettings("idea", true, true, 0, false, true, true);
        }
    }

    private static volatile FormatSettings activeSettings = FormatSettings.defaults();

    private JavaCodeFormatter() {
    }

    public static FormatSettings getSettings() {
        return activeSettings;
    }

    public static void updateSettings(FormatSettings settings) {
        activeSettings = settings != null ? settings : FormatSettings.defaults();
    }

    @SuppressWarnings("unchecked")
    public static void updateFromConfigurationMap(Map<String, Object> formatConfig) {
        if (formatConfig == null) {
            return;
        }
        FormatSettings cur = activeSettings;
        String style = asString(formatConfig.get("style"), cur.style());
        boolean formatJavadoc = asBoolean(formatConfig.get("formatJavadoc"), cur.formatJavadoc());
        boolean fixImports = asBoolean(formatConfig.get("fixImports"), cur.fixImports());
        int indentSize = asInt(formatConfig.get("indentSize"), cur.indentSize());
        boolean useTabs = asBoolean(formatConfig.get("useTabs"), cur.useTabs());
        boolean insertFinalNewline = asBoolean(formatConfig.get("insertFinalNewline"), cur.insertFinalNewline());
        boolean trimTrailingWhitespace = asBoolean(
                formatConfig.get("trimTrailingWhitespace"), cur.trimTrailingWhitespace());
        activeSettings = new FormatSettings(
                style, formatJavadoc, fixImports, indentSize, useTabs, insertFinalNewline, trimTrailingWhitespace
        );
    }

    public static List<TextEdit> format(String source, FormattingOptions options) {
        return format(source, options, activeSettings);
    }

    public static List<TextEdit> format(String source, FormattingOptions options, FormatSettings settings) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        FormatSettings cfg = settings != null ? settings : activeSettings;
        String formatted = formatWithPalantirOrFallback(source, null, options, cfg);
        if (formatted.equals(source)) {
            return List.of();
        }
        return List.of(new TextEdit(fullDocumentRange(source), formatted));
    }

    public static List<TextEdit> rangeFormat(String source, Range lspRange, FormattingOptions options) {
        return rangeFormat(source, lspRange, options, activeSettings);
    }

    public static List<TextEdit> rangeFormat(
            String source,
            Range lspRange,
            FormattingOptions options,
            FormatSettings settings
    ) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        if (lspRange == null) {
            return format(source, options, settings);
        }
        FormatSettings cfg = settings != null ? settings : activeSettings;
        int startOffset = positionToOffset(source, lspRange.getStart());
        int endOffset = positionToOffset(source, lspRange.getEnd());
        if (startOffset < 0 || endOffset <= startOffset || endOffset > source.length()) {
            return format(source, options, cfg);
        }

        com.google.common.collect.Range<Integer> charRange =
                com.google.common.collect.Range.closedOpen(startOffset, endOffset);
        String formatted = formatWithPalantirOrFallback(source, charRange, options, cfg);
        if (formatted.equals(source)) {
            return List.of();
        }
        return List.of(new TextEdit(fullDocumentRange(source), formatted));
    }

    private static String formatWithPalantirOrFallback(
            String source,
            com.google.common.collect.Range<Integer> charRange,
            FormattingOptions lspOptions,
            FormatSettings cfg
    ) {
        if (isIdeaStyle(cfg.style())) {
            int tabSize = cfg.indentSize() > 0
                    ? cfg.indentSize()
                    : (lspOptions != null && lspOptions.getTabSize() > 0 ? lspOptions.getTabSize() : 4);
            boolean useTabs = cfg.useTabs() || (lspOptions != null && !lspOptions.isInsertSpaces());
            String indentUnit = useTabs ? "\t" : " ".repeat(tabSize);
            if (charRange != null) {
                return IdeaJavaFormatter.formatRange(
                        source,
                        charRange.lowerEndpoint(),
                        charRange.upperEndpoint(),
                        indentUnit,
                        cfg.formatJavadoc(),
                        cfg.insertFinalNewline(),
                        cfg.trimTrailingWhitespace()
                );
            }
            String prepared = source;
            if (cfg.fixImports()) {
                try {
                    prepared = RemoveUnusedImports.removeUnusedImports(prepared);
                } catch (FormatterException | Error ignored) {
                    // Syntax errors in incomplete buffer: still sort imports & format code
                }
                prepared = JavaImportManager.sortImportBlockInSource(prepared);
            }
            return IdeaJavaFormatter.format(
                    prepared,
                    indentUnit,
                    cfg.formatJavadoc(),
                    cfg.insertFinalNewline(),
                    cfg.trimTrailingWhitespace()
            );
        }

        JavaFormatterOptions.Style palantirStyle = resolveStyle(cfg.style());
        JavaFormatterOptions palantirOpts = JavaFormatterOptions.builder()
                .style(palantirStyle)
                .formatJavadoc(cfg.formatJavadoc())
                .build();

        try {
            Formatter formatter = Formatter.createFormatter(palantirOpts);
            String formatted;
            if (charRange != null) {
                formatted = formatter.formatSource(source, List.of(charRange));
            } else if (cfg.fixImports()) {
                formatted = JavaImportManager.sortImportBlockInSource(
                        formatter.formatSourceAndFixImports(source)
                );
            } else {
                formatted = formatter.formatSource(source);
            }
            return applyCustomPostProcessing(formatted, palantirStyle, lspOptions, cfg);
        } catch (FormatterException | Error e) {
            // Syntax errors in incomplete buffer: fall back to lightweight indenter so formatting still helps
            int tabSize = cfg.indentSize() > 0
                    ? cfg.indentSize()
                    : (lspOptions != null && lspOptions.getTabSize() > 0 ? lspOptions.getTabSize() : 4);
            boolean useTabs = cfg.useTabs() || (lspOptions != null && !lspOptions.isInsertSpaces());
            String indentUnit = useTabs ? "\t" : " ".repeat(tabSize);
            return formatText(source, indentUnit);
        }
    }

    private static boolean isIdeaStyle(String rawStyle) {
        if (rawStyle == null || rawStyle.isBlank()) {
            return true;
        }
        return "idea".equals(rawStyle.trim().toLowerCase(Locale.ROOT));
    }

    private static JavaFormatterOptions.Style resolveStyle(String rawStyle) {
        if (rawStyle == null) {
            return JavaFormatterOptions.Style.PALANTIR;
        }
        return switch (rawStyle.trim().toLowerCase(Locale.ROOT)) {
            case "google" -> JavaFormatterOptions.Style.GOOGLE;
            case "aosp" -> JavaFormatterOptions.Style.AOSP;
            case "idea", "palantir" -> JavaFormatterOptions.Style.PALANTIR;
            default -> JavaFormatterOptions.Style.PALANTIR;
        };
    }

    private static String applyCustomPostProcessing(
            String formatted,
            JavaFormatterOptions.Style baseStyle,
            FormattingOptions lspOptions,
            FormatSettings cfg
    ) {
        int baseIndent = baseStyle == JavaFormatterOptions.Style.GOOGLE ? 2 : 4;
        int targetIndent = cfg.indentSize() > 0 ? cfg.indentSize() : baseIndent;
        boolean useTabs = cfg.useTabs() || (lspOptions != null && !lspOptions.isInsertSpaces());
        boolean needsIndentRewrite = useTabs || targetIndent != baseIndent;

        String result = formatted;
        if (needsIndentRewrite || cfg.trimTrailingWhitespace()) {
            String[] lines = result.split("\n", -1);
            StringBuilder sb = new StringBuilder(result.length());
            for (int i = 0; i < lines.length; i++) {
                if (i > 0) sb.append('\n');
                String line = lines[i];
                if (cfg.trimTrailingWhitespace()) {
                    line = line.stripTrailing();
                }
                if (needsIndentRewrite && !line.isEmpty()) {
                    int spaces = 0;
                    while (spaces < line.length() && line.charAt(spaces) == ' ') {
                        spaces++;
                    }
                    if (spaces > 0) {
                        int levels = spaces / baseIndent;
                        int rem = spaces % baseIndent;
                        String prefix = useTabs
                                ? "\t".repeat(levels) + " ".repeat(rem)
                                : " ".repeat(levels * targetIndent + rem);
                        line = prefix + line.substring(spaces);
                    }
                }
                sb.append(line);
            }
            result = sb.toString();
        }

        if (!cfg.insertFinalNewline() && result.endsWith("\n")) {
            result = result.substring(0, result.length() - 1);
        } else if (cfg.insertFinalNewline() && !result.isEmpty() && !result.endsWith("\n")) {
            result = result + "\n";
        }
        return result;
    }

    private static Range fullDocumentRange(String source) {
        String[] oldLines = source.split("\n", -1);
        int lastLine = Math.max(0, oldLines.length - 1);
        int lastCol = oldLines[lastLine].length();
        return new Range(new Position(0, 0), new Position(lastLine, lastCol));
    }

    private static int positionToOffset(String text, Position pos) {
        int line = 0;
        int idx = 0;
        while (line < pos.getLine() && idx < text.length()) {
            if (text.charAt(idx++) == '\n') {
                line++;
            }
        }
        if (line != pos.getLine()) {
            return -1;
        }
        return Math.min(text.length(), idx + pos.getCharacter());
    }

    private static String asString(Object val, String fallback) {
        return val instanceof String s && !s.isBlank() ? s.trim() : fallback;
    }

    private static boolean asBoolean(Object val, boolean fallback) {
        return val instanceof Boolean b ? b : fallback;
    }

    private static int asInt(Object val, int fallback) {
        if (val instanceof Number n) {
            return n.intValue();
        }
        return fallback;
    }

    static String formatText(String source, String indentUnit) {
        String normalized = source.replace("\r\n", "\n").replace("\r", "\n");
        String[] lines = normalized.split("\n", -1);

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

    private record ScanState(int netBraces, boolean startsBlockComment, boolean startsTextBlock) {
    }

    private static ScanState scanLine(String line) {
        int net = 0;
        boolean inStr = false;
        boolean inChar = false;
        boolean inBlock = false;
        boolean inTextBlock = false;
        int len = line.length();

        for (int i = 0; i < len; i++) {
            char c = line.charAt(i);
            char next = i + 1 < len ? line.charAt(i + 1) : '\0';

            if (inBlock) {
                if (c == '*' && next == '/') {
                    inBlock = false;
                    i++;
                }
                continue;
            }
            if (inTextBlock) {
                if (c == '"' && next == '"' && i + 2 < len && line.charAt(i + 2) == '"') {
                    inTextBlock = false;
                    i += 2;
                }
                continue;
            }
            if (inStr) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inStr = false;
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
                inBlock = true;
                i++;
                continue;
            }
            if (c == '"' && next == '"' && i + 2 < len && line.charAt(i + 2) == '"') {
                inTextBlock = true;
                i += 2;
                continue;
            }
            if (c == '"') {
                inStr = true;
                continue;
            }
            if (c == '\'') {
                inChar = true;
                continue;
            }
            if (c == '{') {
                net++;
            } else if (c == '}') {
                net--;
            }
        }
        return new ScanState(net, inBlock, inTextBlock);
    }

    private static boolean containsUnescapedTextBlockEnd(String line) {
        for (int i = 0; i + 2 < line.length(); i++) {
            if (line.charAt(i) == '\\') {
                i++;
                continue;
            }
            if (line.charAt(i) == '"' && line.charAt(i + 1) == '"' && line.charAt(i + 2) == '"') {
                return true;
            }
        }
        return false;
    }
}
