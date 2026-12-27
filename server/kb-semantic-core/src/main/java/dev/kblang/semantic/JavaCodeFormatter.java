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
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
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
        return computeMinimalEdits(source, formatted);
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
        return computeMinimalEdits(source, formatted);
    }

    private static String formatWithPalantirOrFallback(
            String source,
            com.google.common.collect.Range<Integer> charRange,
            FormattingOptions lspOptions,
            FormatSettings cfg
    ) {
        if (isIdeaStyle(cfg.style())) {
            int tabSize = cfg.indentSize() > 0 ? cfg.indentSize() : 4;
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
            boolean inTextBlock = false;
            for (int i = 0; i < lines.length; i++) {
                if (i > 0) sb.append('\n');
                String line = lines[i];
                boolean startedInTextBlock = inTextBlock;
                // Count unescaped triple-quote delimiters to track Java 15+ text blocks
                int pos = 0;
                while ((pos = line.indexOf("\"\"\"", pos)) >= 0) {
                    int backslashes = 0;
                    for (int b = pos - 1; b >= 0 && line.charAt(b) == '\\'; b--) {
                        backslashes++;
                    }
                    if ((backslashes & 1) == 0) {
                        inTextBlock = !inTextBlock;
                    }
                    pos += 3;
                }
                if (!startedInTextBlock) {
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

    /**
     * Computes minimal, non-overlapping LSP {@link TextEdit}s transforming {@code original} into {@code formatted}.
     * Emitting granular line/character diffs instead of a single full-document replacement preserves
     * editor cursor position, scroll viewport offset, folds, and breakpoints in VS Code.
     */
    public static List<TextEdit> computeMinimalEdits(String original, String formatted) {
        if (original == null || formatted == null || original.equals(formatted)) {
            return List.of();
        }
        List<String> oldLines = splitLinesWithTerminators(original);
        List<String> newLines = splitLinesWithTerminators(formatted);

        int oldSize = oldLines.size();
        int newSize = newLines.size();

        int prefix = 0;
        int minSize = Math.min(oldSize, newSize);
        while (prefix < minSize && oldLines.get(prefix).equals(newLines.get(prefix))) {
            prefix++;
        }

        int suffix = 0;
        while (suffix < (minSize - prefix)
                && oldLines.get(oldSize - 1 - suffix).equals(newLines.get(newSize - 1 - suffix))) {
            suffix++;
        }

        int oldMidEnd = oldSize - suffix;
        int newMidEnd = newSize - suffix;
        if (prefix == oldMidEnd && prefix == newMidEnd) {
            return List.of();
        }

        List<String> a = oldLines.subList(prefix, oldMidEnd);
        List<String> b = newLines.subList(prefix, newMidEnd);
        List<DiffHunk> hunks = diffHunks(a, b, prefix);

        List<TextEdit> edits = new ArrayList<>(hunks.size());
        for (DiffHunk h : hunks) {
            TextEdit edit = toTextEdit(oldLines, newLines, h.oldStart(), h.oldEnd(), h.newStart(), h.newEnd());
            if (edit != null) {
                edits.add(edit);
            }
        }
        return edits;
    }

    /**
     * Applies a list of non-overlapping LSP {@link TextEdit}s to {@code source} and returns the resulting text.
     */
    public static String applyEdits(String source, List<? extends TextEdit> edits) {
        if (source == null || edits == null || edits.isEmpty()) {
            return source;
        }
        record ResolvedEdit(int start, int end, String newText) {
        }
        List<ResolvedEdit> resolved = new ArrayList<>(edits.size());
        for (TextEdit edit : edits) {
            int s = positionToOffset(source, edit.getRange().getStart());
            int e = positionToOffset(source, edit.getRange().getEnd());
            if (s < 0 || e < s) {
                throw new IllegalArgumentException("Invalid TextEdit range: " + edit.getRange());
            }
            resolved.add(new ResolvedEdit(s, e, edit.getNewText()));
        }
        resolved.sort(Comparator.comparingInt(ResolvedEdit::start).reversed()
                .thenComparing(Comparator.comparingInt(ResolvedEdit::end).reversed()));
        StringBuilder sb = new StringBuilder(source);
        for (ResolvedEdit r : resolved) {
            sb.replace(r.start(), r.end(), r.newText());
        }
        return sb.toString();
    }

    private record DiffHunk(int oldStart, int oldEnd, int newStart, int newEnd) {
    }

    private static List<DiffHunk> diffHunks(List<String> a, List<String> b, int baseOffset) {
        int n = a.size();
        int m = b.size();
        if (n == 0 && m == 0) {
            return List.of();
        }
        if (n == 0 || m == 0) {
            return List.of(new DiffHunk(baseOffset, baseOffset + n, baseOffset, baseOffset + m));
        }

        int maxD = Math.min(n + m, 2000);
        int vOffset = maxD;
        int[] v = new int[2 * maxD + 1];
        List<int[]> trace = new ArrayList<>();

        for (int d = 0; d <= maxD; d++) {
            trace.add(Arrays.copyOf(v, v.length));
            for (int k = -d; k <= d; k += 2) {
                int x;
                if (k == -d || (k != d && v[k - 1 + vOffset] < v[k + 1 + vOffset])) {
                    x = v[k + 1 + vOffset];
                } else {
                    x = v[k - 1 + vOffset] + 1;
                }
                int y = x - k;
                while (x < n && y < m && a.get(x).equals(b.get(y))) {
                    x++;
                    y++;
                }
                v[k + vOffset] = x;
                if (x >= n && y >= m) {
                    return backtrackToHunks(trace, vOffset, n, m, baseOffset);
                }
            }
        }
        // Fallback for extremely large diffs (>2000 edited lines): single hunk over trimmed middle slice
        return List.of(new DiffHunk(baseOffset, baseOffset + n, baseOffset, baseOffset + m));
    }

    private static List<DiffHunk> backtrackToHunks(
            List<int[]> trace,
            int vOffset,
            int n,
            int m,
            int baseOffset
    ) {
        List<DiffHunk> rawSteps = new ArrayList<>();
        int x = n;
        int y = m;
        for (int d = trace.size() - 1; d > 0; d--) {
            int[] prevV = trace.get(d);
            int k = x - y;
            int prevK;
            if (k == -d || (k != d && prevV[k - 1 + vOffset] < prevV[k + 1 + vOffset])) {
                prevK = k + 1;
            } else {
                prevK = k - 1;
            }
            int prevX = prevV[prevK + vOffset];
            int prevY = prevX - prevK;

            while (x > prevX && y > prevY) {
                x--;
                y--;
            }

            if (x == prevX) {
                // Inserted b[prevY]
                rawSteps.add(new DiffHunk(
                        baseOffset + prevX, baseOffset + prevX,
                        baseOffset + prevY, baseOffset + y
                ));
            } else {
                // Deleted a[prevX]
                rawSteps.add(new DiffHunk(
                        baseOffset + prevX, baseOffset + x,
                        baseOffset + prevY, baseOffset + prevY
                ));
            }
            x = prevX;
            y = prevY;
        }
        Collections.reverse(rawSteps);

        // Coalesce adjacent edit steps into contiguous hunks
        List<DiffHunk> merged = new ArrayList<>();
        for (DiffHunk step : rawSteps) {
            if (!merged.isEmpty()) {
                DiffHunk prev = merged.get(merged.size() - 1);
                if (prev.oldEnd() == step.oldStart() && prev.newEnd() == step.newStart()) {
                    merged.set(merged.size() - 1, new DiffHunk(
                            prev.oldStart(), step.oldEnd(), prev.newStart(), step.newEnd()
                    ));
                    continue;
                }
            }
            merged.add(step);
        }
        return merged;
    }

    private static TextEdit toTextEdit(
            List<String> oldLines,
            List<String> newLines,
            int oldStart,
            int oldEnd,
            int newStart,
            int newEnd
    ) {
        // Refine 1-line -> 1-line replacements to character-level common prefix/suffix
        if (oldEnd - oldStart == 1 && newEnd - newStart == 1) {
            String oldLine = oldLines.get(oldStart);
            String newLine = newLines.get(newStart);
            if (oldLine.equals(newLine)) {
                return null;
            }
            String oldTerm = lineTerminator(oldLine);
            String newTerm = lineTerminator(newLine);
            String oldBody = oldLine.substring(0, oldLine.length() - oldTerm.length());
            String newBody = newLine.substring(0, newLine.length() - newTerm.length());

            int minBody = Math.min(oldBody.length(), newBody.length());
            int p = 0;
            while (p < minBody && oldBody.charAt(p) == newBody.charAt(p)) {
                p++;
            }
            if (oldTerm.equals(newTerm)) {
                int s = 0;
                while (s < (minBody - p)
                        && oldBody.charAt(oldBody.length() - 1 - s) == newBody.charAt(newBody.length() - 1 - s)) {
                    s++;
                }
                Range range = new Range(
                        new Position(oldStart, p),
                        new Position(oldStart, oldBody.length() - s)
                );
                return new TextEdit(range, newBody.substring(p, newBody.length() - s));
            }
            Position startPos = new Position(oldStart, p);
            Position endPos = positionBeforeLine(oldLines, oldEnd);
            return new TextEdit(new Range(startPos, endPos), newLine.substring(p));
        }

        Position startPos = positionBeforeLine(oldLines, oldStart);
        Position endPos = positionBeforeLine(oldLines, oldEnd);
        StringBuilder replacement = new StringBuilder();
        for (int i = newStart; i < newEnd; i++) {
            replacement.append(newLines.get(i));
        }
        return new TextEdit(new Range(startPos, endPos), replacement.toString());
    }

    private static List<String> splitLinesWithTerminators(String text) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            if (text.charAt(i) == '\n') {
                lines.add(text.substring(start, i + 1));
                start = i + 1;
            }
        }
        if (start < len) {
            lines.add(text.substring(start));
        }
        return lines;
    }

    private static String lineTerminator(String line) {
        if (line.endsWith("\r\n")) {
            return "\r\n";
        }
        if (line.endsWith("\n")) {
            return "\n";
        }
        return "";
    }

    private static Position positionBeforeLine(List<String> lines, int lineIndex) {
        if (lineIndex < lines.size()) {
            return new Position(lineIndex, 0);
        }
        if (lines.isEmpty()) {
            return new Position(0, 0);
        }
        String last = lines.get(lines.size() - 1);
        if (last.endsWith("\n")) {
            return new Position(lines.size(), 0);
        }
        return new Position(lines.size() - 1, last.length());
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
