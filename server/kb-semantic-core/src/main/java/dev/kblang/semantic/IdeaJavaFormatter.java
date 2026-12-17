package dev.kblang.semantic;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * IntelliJ IDEA default Java code style formatter.
 * <p>
 * Mirrors IntelliJ IDEA's out-of-the-box Java formatting behavior so that switching an existing
 * IDEA-formatted project to {@code kb-java} produces minimal or zero formatting diff:
 * <ul>
 *   <li>4-space indent (or user-configured indent / tabs), 8-space continuation indent (2x)</li>
 *   <li>Preserves manual line breaks ({@code KEEP_LINE_BREAKS = true}) and does not forcibly wrap long lines</li>
 *   <li>Preserves up to 2 consecutive blank lines ({@code KEEP_BLANK_LINES_IN_CODE/DECLARATIONS = 2})</li>
 *   <li>Expands single-line non-empty classes/methods/blocks and multiple statements per line (except {@code for} headers, empty {@code {}}, array initializers, and single-line lambdas)</li>
 *   <li>Applies IDEA default spacing around keywords, operators, generics, casts, annotations, and delimiters</li>
 *   <li>Aligns Javadoc / block comment {@code *} prefixes without reflowing prose; preserves text blocks verbatim</li>
 *   <li>Keeps column-0 {@code //} comments at column 0 ({@code KEEP_FIRST_COLUMN_COMMENT = true})</li>
 * </ul>
 */
final class IdeaJavaFormatter {

    private static final int MAX_CONSECUTIVE_BLANK_LINES = 2;

    private static final Set<String> KEYWORDS_SPACE_BEFORE_LPAREN = Set.of(
            "if", "for", "while", "switch", "catch", "synchronized", "try",
            "assert", "return", "throw", "yield", "case", "instanceof", "else", "do"
    );

    private static final Set<String> MODIFIER_KEYWORDS = Set.of(
            "public", "protected", "private", "static", "final", "abstract",
            "synchronized", "native", "strictfp", "transient", "volatile",
            "default", "sealed", "non-sealed"
    );

    private static final Set<String> TYPE_DECL_KEYWORDS = Set.of(
            "class", "interface", "enum", "record"
    );

    private static final Set<String> CONTROL_HEADER_KEYWORDS = Set.of(
            "if", "for", "while"
    );

    private static final Set<String> BINARY_SPACE_OPERATORS = Set.of(
            "=", "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<=", ">>=", ">>>=",
            "&&", "||", "==", "!=", "<=", ">=",
            "*", "/", "%", "^", "|", "&",
            "<<", ">>", ">>>",
            "->"
    );

    private static final Set<String> UNARY_PRECEDING_KEYWORDS = Set.of(
            "return", "throw", "case", "yield", "assert", "instanceof", "new", "else"
    );

    private static final Set<String> CONTROL_CONTINUATION_KEYWORDS = Set.of(
            "else", "catch", "finally"
    );

    private IdeaJavaFormatter() {
    }

    enum TokenType {
        WORD,          // identifier or keyword
        NUMBER,        // numeric literal
        STRING,        // "..."
        TEXT_BLOCK,    // """..."""
        CHAR,          // '...'
        OPERATOR,      // multi-char or single-char operator/punctuation
        LINE_COMMENT,  // // ...
        BLOCK_COMMENT, // /* ... */ or /** ... */
        NEWLINE,       // \n
        WHITESPACE     // spaces / tabs
    }

    record Token(TokenType type, String text, int startOffset, int endOffset) {
        boolean isTrivia() {
            return type == TokenType.WHITESPACE || type == TokenType.NEWLINE;
        }

        boolean isComment() {
            return type == TokenType.LINE_COMMENT || type == TokenType.BLOCK_COMMENT;
        }

        boolean isCode() {
            return !isTrivia() && !isComment();
        }
    }

    /**
     * Formats full Java source using IntelliJ IDEA's default rules.
     */
    static String format(
            String source,
            String indentUnit,
            boolean formatJavadoc,
            boolean insertFinalNewline,
            boolean trimTrailingWhitespace
    ) {
        if (source == null || source.isEmpty()) {
            return source;
        }
        String lineSep = source.contains("\r\n") ? "\r\n" : "\n";
        String normalized = source.replace("\r\n", "\n").replace("\r", "\n");
        List<Token> rawTokens = tokenize(normalized);
        List<Token> tokens = splitCompoundGenericClosers(rawTokens);

        // Identify which '<' and '>' tokens are generic angle brackets vs relational/shift operators
        Set<Integer> genericAngleIndices = classifyGenericAngles(tokens);
        // Identify which '{' and '}' belong to blocks vs array/annotation initializers, and single-line lambdas
        Set<Integer> initializerBraceIndices = classifyInitializerBraces(tokens);
        Set<Integer> switchBraceIndices = classifySwitchBraces(tokens);
        Set<Integer> singleLineLambdaBraces = classifySingleLineLambdaBraces(tokens, initializerBraceIndices);

        // Pre-pass: split into logical lines (preserving existing line breaks, plus expanding
        // single-line non-empty blocks and multi-statement lines per IDEA default)
        List<LogicalLine> lines = buildLogicalLines(
                tokens, genericAngleIndices, initializerBraceIndices, singleLineLambdaBraces
        );

        // Emit lines with IDEA indentation, spacing, blank line normalization
        String formatted = emitLines(
                lines,
                tokens,
                genericAngleIndices,
                initializerBraceIndices,
                switchBraceIndices,
                indentUnit,
                formatJavadoc,
                trimTrailingWhitespace
        );

        if (!insertFinalNewline && formatted.endsWith("\n")) {
            formatted = formatted.substring(0, formatted.length() - 1);
        } else if (insertFinalNewline && !formatted.isEmpty() && !formatted.endsWith("\n")) {
            formatted = formatted + "\n";
        }

        if ("\r\n".equals(lineSep)) {
            formatted = formatted.replace("\n", "\r\n");
        }
        return formatted;
    }

    /**
     * Formats only the lines overlapping {@code [startOffset, endOffset)} while preserving
     * everything outside those lines untouched.
     */
    static String formatRange(
            String source,
            int startOffset,
            int endOffset,
            String indentUnit,
            boolean formatJavadoc,
            boolean insertFinalNewline,
            boolean trimTrailingWhitespace
    ) {
        if (source == null || source.isEmpty()) {
            return source;
        }
        String lineSep = source.contains("\r\n") ? "\r\n" : "\n";
        String normalized = source.replace("\r\n", "\n").replace("\r", "\n");
        int normStart = adjustOffsetForCrLf(source, startOffset);
        int normEnd = adjustOffsetForCrLf(source, endOffset);

        int startLine = lineOfOffset(normalized, normStart);
        int endLine = lineOfOffset(normalized, Math.max(normStart, normEnd - 1));

        String[] origLines = normalized.split("\n", -1);
        String fullFormatted = format(normalized, indentUnit, formatJavadoc, insertFinalNewline, trimTrailingWhitespace);
        String[] fmtLines = fullFormatted.split("\n", -1);

        // If line counts match (common case when line breaks were preserved), splice only selected lines
        if (origLines.length == fmtLines.length && startLine >= 0 && endLine < origLines.length) {
            StringBuilder sb = new StringBuilder(normalized.length());
            for (int i = 0; i < origLines.length; i++) {
                if (i > 0) sb.append('\n');
                if (i >= startLine && i <= endLine) {
                    sb.append(fmtLines[i]);
                } else {
                    sb.append(origLines[i]);
                }
            }
            String result = sb.toString();
            return "\r\n".equals(lineSep) ? result.replace("\n", "\r\n") : result;
        }

        // If lines were expanded/collapsed inside the selection, splice using token start/end offsets
        // Map lines by finding first/last non-blank line outside selection
        int beforeEnd = lineStartOffset(normalized, startLine);
        int afterStart = lineEndOffsetWithNewline(normalized, endLine);
        String slice = normalized.substring(beforeEnd, afterStart);
        if (slice.isEmpty()) {
            return source;
        }
        // Compute base indent of the selection's first line from fullFormatted if available
        String formattedSlice = format(slice, indentUnit, formatJavadoc, slice.endsWith("\n"), trimTrailingWhitespace);
        // Re-indent slice to match the original leading indent of startLine if it's a fragment
        String baseIndent = leadingWhitespace(origLines[Math.min(startLine, origLines.length - 1)]);
        if (!baseIndent.isEmpty()) {
            formattedSlice = addPrefixToNonEmptyLines(formattedSlice, baseIndent);
        }
        String result = normalized.substring(0, beforeEnd) + formattedSlice + normalized.substring(afterStart);
        return "\r\n".equals(lineSep) ? result.replace("\n", "\r\n") : result;
    }

    // -------------------------------------------------------------------------
    // 1. Lexer
    // -------------------------------------------------------------------------

    static List<Token> tokenize(String src) {
        List<Token> out = new ArrayList<>();
        int len = src.length();
        int i = 0;
        while (i < len) {
            char c = src.charAt(i);
            if (c == '\n') {
                out.add(new Token(TokenType.NEWLINE, "\n", i, i + 1));
                i++;
                continue;
            }
            if (c == ' ' || c == '\t' || c == '\f') {
                int start = i;
                while (i < len && (src.charAt(i) == ' ' || src.charAt(i) == '\t' || src.charAt(i) == '\f')) {
                    i++;
                }
                out.add(new Token(TokenType.WHITESPACE, src.substring(start, i), start, i));
                continue;
            }
            // Comments
            if (c == '/' && i + 1 < len) {
                char next = src.charAt(i + 1);
                if (next == '/') {
                    int start = i;
                    i += 2;
                    while (i < len && src.charAt(i) != '\n') {
                        i++;
                    }
                    out.add(new Token(TokenType.LINE_COMMENT, src.substring(start, i), start, i));
                    continue;
                }
                if (next == '*') {
                    int start = i;
                    i += 2;
                    while (i + 1 < len && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                        i++;
                    }
                    i = (i + 1 < len) ? i + 2 : len;
                    out.add(new Token(TokenType.BLOCK_COMMENT, src.substring(start, i), start, i));
                    continue;
                }
            }
            // Text block """..."""
            if (c == '"' && i + 2 < len && src.charAt(i + 1) == '"' && src.charAt(i + 2) == '"') {
                int start = i;
                i += 3;
                while (i < len) {
                    if (src.charAt(i) == '\\') {
                        i += 2;
                        continue;
                    }
                    if (src.charAt(i) == '"' && i + 2 < len
                            && src.charAt(i + 1) == '"' && src.charAt(i + 2) == '"') {
                        i += 3;
                        break;
                    }
                    i++;
                }
                out.add(new Token(TokenType.TEXT_BLOCK, src.substring(start, Math.min(i, len)), start, Math.min(i, len)));
                continue;
            }
            // String literal
            if (c == '"') {
                int start = i;
                i++;
                while (i < len && src.charAt(i) != '\n') {
                    if (src.charAt(i) == '\\') {
                        i += 2;
                        continue;
                    }
                    if (src.charAt(i) == '"') {
                        i++;
                        break;
                    }
                    i++;
                }
                out.add(new Token(TokenType.STRING, src.substring(start, Math.min(i, len)), start, Math.min(i, len)));
                continue;
            }
            // Char literal
            if (c == '\'') {
                int start = i;
                i++;
                while (i < len && src.charAt(i) != '\n') {
                    if (src.charAt(i) == '\\') {
                        i += 2;
                        continue;
                    }
                    if (src.charAt(i) == '\'') {
                        i++;
                        break;
                    }
                    i++;
                }
                out.add(new Token(TokenType.CHAR, src.substring(start, Math.min(i, len)), start, Math.min(i, len)));
                continue;
            }
            // Identifier or keyword (including non-sealed)
            if (Character.isJavaIdentifierStart(c)) {
                int start = i;
                i++;
                while (i < len && Character.isJavaIdentifierPart(src.charAt(i))) {
                    i++;
                }
                String word = src.substring(start, i);
                if ("non".equals(word) && i + 7 <= len && src.startsWith("-sealed", i)
                        && (i + 7 == len || !Character.isJavaIdentifierPart(src.charAt(i + 7)))) {
                    i += 7;
                    word = "non-sealed";
                }
                out.add(new Token(TokenType.WORD, word, start, i));
                continue;
            }
            // Number literal
            if (Character.isDigit(c) || (c == '.' && i + 1 < len && Character.isDigit(src.charAt(i + 1)))) {
                int start = i;
                i++;
                while (i < len) {
                    char ch = src.charAt(i);
                    if (Character.isJavaIdentifierPart(ch) || ch == '.') {
                        i++;
                    } else if ((ch == '+' || ch == '-') && i > start
                            && (src.charAt(i - 1) == 'e' || src.charAt(i - 1) == 'E'
                            || src.charAt(i - 1) == 'p' || src.charAt(i - 1) == 'P')) {
                        i++;
                    } else {
                        break;
                    }
                }
                out.add(new Token(TokenType.NUMBER, src.substring(start, i), start, i));
                continue;
            }
            // Multi-char operators & delimiters
            String op = matchOperator(src, i);
            out.add(new Token(TokenType.OPERATOR, op, i, i + op.length()));
            i += op.length();
        }
        return out;
    }

    private static String matchOperator(String src, int i) {
        int rem = src.length() - i;
        if (rem >= 4 && src.startsWith(">>>=", i)) return ">>>=";
        if (rem >= 3) {
            String s3 = src.substring(i, i + 3);
            if (s3.equals("...") || s3.equals(">>>") || s3.equals("<<=") || s3.equals(">>=")) {
                return s3;
            }
        }
        if (rem >= 2) {
            String s2 = src.substring(i, i + 2);
            switch (s2) {
                case "==", "!=", "<=", ">=", "&&", "||", "++", "--", "->", "::",
                        "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<", ">>" -> {
                    return s2;
                }
                default -> {
                }
            }
        }
        return src.substring(i, i + 1);
    }

    /**
     * Keeps {@code >>} and {@code >>>} split when they close nested generics (e.g. {@code List<List<String>>}),
     * while preserving genuine shift operators.
     */
    private static List<Token> splitCompoundGenericClosers(List<Token> raw) {
        // Simple pass: only split >> or >>> when we are inside an active generic '<' context
        List<Token> result = new ArrayList<>(raw.size());
        Set<Integer> rawGenerics = classifyGenericAngles(raw);
        int genericDepth = 0;
        for (int i = 0; i < raw.size(); i++) {
            Token t = raw.get(i);
            if (rawGenerics.contains(i) && "<".equals(t.text())) {
                genericDepth++;
                result.add(t);
            } else if (genericDepth > 0 && (">>".equals(t.text()) || ">>>".equals(t.text()))) {
                int count = t.text().length();
                for (int k = 0; k < count; k++) {
                    result.add(new Token(TokenType.OPERATOR, ">", t.startOffset() + k, t.startOffset() + k + 1));
                    if (genericDepth > 0) genericDepth--;
                }
            } else if (genericDepth > 0 && ">".equals(t.text())) {
                genericDepth--;
                result.add(t);
            } else {
                result.add(t);
            }
        }
        return result;
    }

    // -------------------------------------------------------------------------
    // 2. Token Classification (Generics, Initializers, Switches, Lambdas)
    // -------------------------------------------------------------------------

    private static Set<Integer> classifyGenericAngles(List<Token> tokens) {
        Set<Integer> genericIndices = new HashSet<>();
        int n = tokens.size();
        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            if (t.type() != TokenType.OPERATOR || !"<".equals(t.text())) {
                continue;
            }
            if (!looksLikeGenericStart(tokens, i)) {
                continue;
            }
            int closeIdx = findMatchingGenericClose(tokens, i);
            if (closeIdx > i) {
                genericIndices.add(i);
                genericIndices.add(closeIdx);
            }
        }
        return genericIndices;
    }

    private static boolean looksLikeGenericStart(List<Token> tokens, int ltIdx) {
        int prevIdx = prevCodeToken(tokens, ltIdx);
        if (prevIdx < 0) return false;
        Token prev = tokens.get(prevIdx);
        // Diamond <> or wildcard <?
        int nextIdx = nextCodeToken(tokens, ltIdx);
        if (nextIdx >= 0) {
            String nextText = tokens.get(nextIdx).text();
            if (">".equals(nextText) || "?".equals(nextText)) {
                return true;
            }
        }
        if (prev.type() == TokenType.OPERATOR) {
            return ".".equals(prev.text()) || "::".equals(prev.text()) || ",".equals(prev.text())
                    || "<".equals(prev.text()) || "(".equals(prev.text());
        }
        if (prev.type() == TokenType.WORD) {
            String w = prev.text();
            if (MODIFIER_KEYWORDS.contains(w) || "new".equals(w) || "extends".equals(w)
                    || "implements".equals(w) || "super".equals(w)) {
                return true;
            }
            // Class / interface / enum / record declaration: class foo<T>
            int prevPrevIdx = prevCodeToken(tokens, prevIdx);
            if (prevPrevIdx >= 0 && TYPE_DECL_KEYWORDS.contains(tokens.get(prevPrevIdx).text())) {
                return true;
            }
            // Type name starting with uppercase (e.g. List<String>, Map<K, V>)
            if (!w.isEmpty() && Character.isUpperCase(w.charAt(0))) {
                return true;
            }
        }
        return false;
    }

    private static int findMatchingGenericClose(List<Token> tokens, int ltIdx) {
        int depth = 1;
        int n = tokens.size();
        for (int i = ltIdx + 1; i < n; i++) {
            Token t = tokens.get(i);
            if (!t.isCode()) continue;
            String txt = t.text();
            if ("<".equals(txt)) {
                depth++;
            } else if (">".equals(txt)) {
                depth--;
                if (depth == 0) {
                    return isValidPostGenericToken(tokens, i) ? i : -1;
                }
            } else if (">>".equals(txt)) {
                depth -= 2;
                if (depth <= 0) {
                    return isValidPostGenericToken(tokens, i) ? i : -1;
                }
            } else if (">>>".equals(txt)) {
                depth -= 3;
                if (depth <= 0) {
                    return isValidPostGenericToken(tokens, i) ? i : -1;
                }
            } else if (t.type() == TokenType.OPERATOR) {
                // Tokens allowed inside generic argument/parameter lists
                if (!txt.equals(",") && !txt.equals(".") && !txt.equals("?")
                        && !txt.equals("&") && !txt.equals("[") && !txt.equals("]")
                        && !txt.equals("@") && !txt.equals("...")) {
                    return -1;
                }
            } else if (t.type() == TokenType.WORD) {
                // Keywords like return/if/while/for cannot appear inside generics
                if (txt.equals("return") || txt.equals("if") || txt.equals("while")
                        || txt.equals("for") || txt.equals("class") || txt.equals("new")) {
                    return -1;
                }
            } else {
                // Literals don't appear in generic type arguments
                return -1;
            }
        }
        return -1;
    }

    private static boolean isValidPostGenericToken(List<Token> tokens, int gtIdx) {
        int nextIdx = nextCodeToken(tokens, gtIdx);
        if (nextIdx < 0) return true;
        Token next = tokens.get(nextIdx);
        if (next.type() == TokenType.WORD) return true;
        if (next.type() == TokenType.OPERATOR) {
            String s = next.text();
            return s.equals("(") || s.equals(".") || s.equals("::") || s.equals("[")
                    || s.equals(")") || s.equals(",") || s.equals(";") || s.equals("{")
                    || s.equals(">") || s.equals(">>") || s.equals(">>>") || s.equals("...")
                    || s.equals("&");
        }
        return false;
    }

    private static Set<Integer> classifyInitializerBraces(List<Token> tokens) {
        Set<Integer> result = new HashSet<>();
        Deque<Boolean> braceIsInit = new ArrayDeque<>();
        int n = tokens.size();
        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            if (!t.isCode()) continue;
            if ("{".equals(t.text())) {
                int prevIdx = prevCodeToken(tokens, i);
                boolean isInit = false;
                if (prevIdx >= 0) {
                    String p = tokens.get(prevIdx).text();
                    if ("=".equals(p) || "]".equals(p) || "(".equals(p) || ",".equals(p)
                            || ("{".equals(p) && !braceIsInit.isEmpty() && braceIsInit.peek())) {
                        isInit = true;
                    }
                }
                braceIsInit.push(isInit);
                if (isInit) {
                    result.add(i);
                }
            } else if ("}".equals(t.text())) {
                boolean wasInit = !braceIsInit.isEmpty() && braceIsInit.pop();
                if (wasInit) {
                    result.add(i);
                }
            }
        }
        return result;
    }

    private static Set<Integer> classifySwitchBraces(List<Token> tokens) {
        Set<Integer> result = new HashSet<>();
        int n = tokens.size();
        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            if (t.type() == TokenType.WORD && "switch".equals(t.text())) {
                int lp = nextCodeToken(tokens, i);
                if (lp >= 0 && "(".equals(tokens.get(lp).text())) {
                    int rp = findMatchingParen(tokens, lp);
                    if (rp > lp) {
                        int lb = nextCodeToken(tokens, rp);
                        if (lb >= 0 && "{".equals(tokens.get(lb).text())) {
                            result.add(lb);
                        }
                    }
                }
            }
        }
        return result;
    }

    private static Set<Integer> classifySingleLineLambdaBraces(
            List<Token> tokens,
            Set<Integer> initializerBraces
    ) {
        Set<Integer> result = new HashSet<>();
        int n = tokens.size();
        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            if (!t.isCode() || !"{".equals(t.text()) || initializerBraces.contains(i)) {
                continue;
            }
            int prevIdx = prevCodeToken(tokens, i);
            if (prevIdx < 0 || !"->".equals(tokens.get(prevIdx).text())) {
                continue;
            }
            // Check if matching '}' is on the same line
            int depth = 1;
            int closeIdx = -1;
            boolean hasNewline = false;
            for (int j = i + 1; j < n; j++) {
                Token tj = tokens.get(j);
                if (tj.type() == TokenType.NEWLINE) {
                    hasNewline = true;
                    break;
                }
                if (tj.isCode()) {
                    if ("{".equals(tj.text())) depth++;
                    else if ("}".equals(tj.text())) {
                        depth--;
                        if (depth == 0) {
                            closeIdx = j;
                            break;
                        }
                    }
                }
            }
            if (!hasNewline && closeIdx > i) {
                result.add(i);
                result.add(closeIdx);
            }
        }
        return result;
    }

    // -------------------------------------------------------------------------
    // 3. Logical Lines Construction (preserves line breaks, expands minified blocks)
    // -------------------------------------------------------------------------

    private static final class LogicalLine {
        final List<Integer> tokenIndices = new ArrayList<>();
        boolean startedAtColumnZero;
        boolean blank;
    }

    private static List<LogicalLine> buildLogicalLines(
            List<Token> tokens,
            Set<Integer> genericAngleIndices,
            Set<Integer> initializerBraces,
            Set<Integer> singleLineLambdaBraces
    ) {
        List<LogicalLine> lines = new ArrayList<>();
        LogicalLine current = new LogicalLine();
        boolean atLineStart = true;
        int parenDepth = 0;
        boolean inForHeader = false;
        int forParenDepth = -1;

        int n = tokens.size();
        for (int i = 0; i < n; i++) {
            Token t = tokens.get(i);
            if (t.type() == TokenType.NEWLINE) {
                if (current.tokenIndices.isEmpty()) {
                    current.blank = true;
                }
                lines.add(current);
                current = new LogicalLine();
                atLineStart = true;
                continue;
            }
            if (t.type() == TokenType.WHITESPACE) {
                atLineStart = false;
                continue;
            }

            if (current.tokenIndices.isEmpty()) {
                current.startedAtColumnZero = atLineStart;
            }
            atLineStart = false;

            if (t.type() == TokenType.WORD && "for".equals(t.text())) {
                inForHeader = true;
                forParenDepth = -1;
            } else if (t.isCode() && "(".equals(t.text())) {
                parenDepth++;
                if (inForHeader && forParenDepth < 0) {
                    forParenDepth = parenDepth;
                }
            } else if (t.isCode() && ")".equals(t.text())) {
                if (inForHeader && parenDepth == forParenDepth) {
                    inForHeader = false;
                    forParenDepth = -1;
                }
                parenDepth = Math.max(0, parenDepth - 1);
            }

            // Should we break BEFORE '}' if current line already has code and this isn't empty {} or init or single-line lambda?
            if (t.isCode() && "}".equals(t.text())
                    && !initializerBraces.contains(i)
                    && !singleLineLambdaBraces.contains(i)
                    && !current.tokenIndices.isEmpty()) {
                int lastIdx = current.tokenIndices.get(current.tokenIndices.size() - 1);
                Token lastTok = tokens.get(lastIdx);
                boolean isEmptyBraces = "{".equals(lastTok.text());
                if (!isEmptyBraces) {
                    lines.add(current);
                    current = new LogicalLine();
                }
            }

            current.tokenIndices.add(i);

            // Should we break AFTER '{' if it's a non-empty block (not init, not single-line lambda, not empty {})?
            if (t.isCode() && "{".equals(t.text())
                    && !initializerBraces.contains(i)
                    && !singleLineLambdaBraces.contains(i)) {
                int nextIdx = nextNonWhitespaceToken(tokens, i);
                if (nextIdx >= 0) {
                    Token next = tokens.get(nextIdx);
                    boolean nextIsNewline = next.type() == TokenType.NEWLINE;
                    boolean nextIsLineComment = next.type() == TokenType.LINE_COMMENT;
                    boolean nextIsCloseBrace = next.isCode() && "}".equals(next.text());
                    if (!nextIsNewline && !nextIsLineComment && !nextIsCloseBrace) {
                        lines.add(current);
                        current = new LogicalLine();
                        continue;
                    }
                }
            }

            // Should we break AFTER ';' if another code token follows on the same line (outside for header)?
            if (t.isCode() && ";".equals(t.text()) && !inForHeader && parenDepth == 0) {
                int nextIdx = nextNonWhitespaceToken(tokens, i);
                if (nextIdx >= 0) {
                    Token next = tokens.get(nextIdx);
                    if (next.isCode() && !"}".equals(next.text())) {
                        lines.add(current);
                        current = new LogicalLine();
                        continue;
                    }
                }
            }
        }

        if (!current.tokenIndices.isEmpty()) {
            lines.add(current);
        }
        return lines;
    }

    // -------------------------------------------------------------------------
    // 4. Indentation & Spacing Emission
    // -------------------------------------------------------------------------

    private enum DelimiterKind {
        BRACE,
        PAREN
    }

    private record DelimiterFrame(
            DelimiterKind kind,
            int openLineIndent,
            int openExtraSpaces,
            int bodyIndent,
            int alignExtraSpaces,
            boolean isSwitch,
            boolean inSwitchCaseBody,
            int outerStatementBaseIndent,
            int openLineIdx,
            boolean hasComma,
            boolean inArgContinuation
    ) {
        static DelimiterFrame brace(
                int openLineIndent,
                int openExtraSpaces,
                boolean isSwitch,
                int outerStatementBaseIndent,
                int openLineIdx
        ) {
            return new DelimiterFrame(
                    DelimiterKind.BRACE,
                    openLineIndent,
                    openExtraSpaces,
                    openLineIndent + 1,
                    -1,
                    isSwitch,
                    false,
                    outerStatementBaseIndent,
                    openLineIdx,
                    false,
                    false
            );
        }

        static DelimiterFrame paren(
                int openLineIndent,
                int openExtraSpaces,
                int bodyIndent,
                int alignExtraSpaces,
                int outerStatementBaseIndent,
                int openLineIdx,
                boolean hasComma
        ) {
            return new DelimiterFrame(
                    DelimiterKind.PAREN,
                    openLineIndent,
                    openExtraSpaces,
                    bodyIndent,
                    alignExtraSpaces,
                    false,
                    false,
                    outerStatementBaseIndent,
                    openLineIdx,
                    hasComma,
                    false
            );
        }

        DelimiterFrame withInSwitchCaseBody(boolean active) {
            return new DelimiterFrame(
                    kind, openLineIndent, openExtraSpaces, bodyIndent, alignExtraSpaces,
                    isSwitch, active, outerStatementBaseIndent, openLineIdx, hasComma, inArgContinuation
            );
        }

        DelimiterFrame withInArgContinuation(boolean active) {
            return new DelimiterFrame(
                    kind, openLineIndent, openExtraSpaces, bodyIndent, alignExtraSpaces,
                    isSwitch, inSwitchCaseBody, outerStatementBaseIndent, openLineIdx, hasComma, active
            );
        }
    }

    private static String emitLines(
            List<LogicalLine> lines,
            List<Token> tokens,
            Set<Integer> genericAngleIndices,
            Set<Integer> initializerBraces,
            Set<Integer> switchBraces,
            String indentUnit,
            boolean formatJavadoc,
            boolean trimTrailingWhitespace
    ) {
        StringBuilder out = new StringBuilder();
        Deque<DelimiterFrame> delimStack = new ArrayDeque<>();

        int consecutiveBlanks = 0;
        boolean inContinuation = false;
        boolean pendingSingleStmtIndent = false;
        int prevStatementBaseIndent = 0;
        boolean prevWasPackage = false;
        boolean prevWasImport = false;

        for (int lineIdx = 0; lineIdx < lines.size(); lineIdx++) {
            LogicalLine line = lines.get(lineIdx);

            if (line.blank || line.tokenIndices.isEmpty()) {
                if (out.length() > 0 && consecutiveBlanks < MAX_CONSECUTIVE_BLANK_LINES) {
                    out.append('\n');
                    consecutiveBlanks++;
                }
                continue;
            }

            int firstTokIdx = line.tokenIndices.get(0);
            Token firstTok = tokens.get(firstTokIdx);

            // Ensure at least 1 blank line after package / imports before next non-import declaration
            boolean lineIsPackage = firstTok.type() == TokenType.WORD && "package".equals(firstTok.text());
            boolean lineIsImport = firstTok.type() == TokenType.WORD && "import".equals(firstTok.text());
            if (prevWasPackage && !lineIsPackage && consecutiveBlanks == 0) {
                out.append('\n');
                consecutiveBlanks = 1;
            } else if (prevWasImport && !lineIsImport && consecutiveBlanks == 0) {
                out.append('\n');
                consecutiveBlanks = 1;
            }

            consecutiveBlanks = 0;

            // Special case: column-0 line comment (IDEA KEEP_FIRST_COLUMN_COMMENT = true)
            if (line.tokenIndices.size() == 1 && firstTok.type() == TokenType.LINE_COMMENT && line.startedAtColumnZero) {
                String text = trimTrailingWhitespace ? firstTok.text().stripTrailing() : firstTok.text();
                out.append(text).append('\n');
                continue;
            }

            // Compute indentation level for this line
            DelimiterFrame topDelim = delimStack.peek();
            DelimiterFrame topBrace = findTopOfKind(delimStack, DelimiterKind.BRACE);
            int baseIndent = currentBodyIndent(topBrace);
            int baseExtraSpaces = topBrace != null ? topBrace.openExtraSpaces() : 0;
            boolean directlyInsideParen = topDelim != null && topDelim.kind() == DelimiterKind.PAREN;
            int lineIndent;
            int lineExtraSpaces = 0;

            boolean startsWithCloseBrace = firstTok.isCode() && "}".equals(firstTok.text());
            boolean startsWithCloseParenOrBracket = firstTok.isCode()
                    && (")".equals(firstTok.text()) || "]".equals(firstTok.text()));
            boolean startsWithSwitchCase = isSwitchCaseLine(tokens, line.tokenIndices);

            if (startsWithCloseBrace) {
                lineIndent = topBrace != null ? topBrace.openLineIndent() : 0;
                lineExtraSpaces = baseExtraSpaces;
                inContinuation = false;
                pendingSingleStmtIndent = false;
            } else if (startsWithSwitchCase && topBrace != null && topBrace.isSwitch() && !directlyInsideParen) {
                replaceTopBrace(delimStack, topBrace.withInSwitchCaseBody(false));
                lineIndent = topBrace.bodyIndent();
                lineExtraSpaces = baseExtraSpaces;
                inContinuation = false;
                pendingSingleStmtIndent = false;
            } else if (startsWithCloseParenOrBracket && directlyInsideParen) {
                lineIndent = topDelim.openLineIndent();
                lineExtraSpaces = topDelim.openExtraSpaces();
                pendingSingleStmtIndent = false;
            } else if (directlyInsideParen) {
                // Directly inside multi-line (...) or [...]
                if (topDelim.alignExtraSpaces() >= 0) {
                    lineIndent = topDelim.openLineIndent();
                    lineExtraSpaces = topDelim.alignExtraSpaces();
                } else {
                    lineIndent = topDelim.bodyIndent();
                    lineExtraSpaces = topDelim.openExtraSpaces();
                }
                if (topDelim.inArgContinuation()) {
                    lineIndent += 2;
                }
            } else if (pendingSingleStmtIndent) {
                lineIndent = baseIndent + 1;
                lineExtraSpaces = baseExtraSpaces;
            } else if (inContinuation) {
                // Continuation of previous unfinished statement (+2 indent = 8 spaces)
                if (firstTok.type() == TokenType.WORD && CONTROL_CONTINUATION_KEYWORDS.contains(firstTok.text())) {
                    lineIndent = baseIndent;
                    lineExtraSpaces = baseExtraSpaces;
                    inContinuation = false;
                } else if (firstTok.isCode() && "{".equals(firstTok.text())) {
                    lineIndent = prevStatementBaseIndent;
                    lineExtraSpaces = baseExtraSpaces;
                } else {
                    lineIndent = prevStatementBaseIndent + 2;
                    lineExtraSpaces = baseExtraSpaces;
                }
            } else {
                lineIndent = baseIndent;
                lineExtraSpaces = baseExtraSpaces;
            }

            // Track base indent of a fresh statement
            if (!inContinuation && !directlyInsideParen && !startsWithCloseBrace && !startsWithCloseParenOrBracket) {
                prevStatementBaseIndent = lineIndent;
            }

            // Render tokens on this line
            String indentStr = indentUnit.repeat(Math.max(0, lineIndent))
                    + (lineExtraSpaces > 0 ? " ".repeat(lineExtraSpaces) : "");
            Map<Integer, Integer> lparenColAfterIndent = new HashMap<>();
            String formattedLine = formatSingleLine(
                    line, tokens, genericAngleIndices, initializerBraces, indentStr,
                    formatJavadoc, trimTrailingWhitespace, lparenColAfterIndent
            );
            out.append(formattedLine).append('\n');

            // Update structural stack from code tokens on this line
            Token lastCode = null;
            DelimiterFrame lastClosedEarlierParen = null;
            boolean sawNewBeforeBrace = false;
            for (int pos = 0; pos < line.tokenIndices.size(); pos++) {
                int idx = line.tokenIndices.get(pos);
                Token tk = tokens.get(idx);
                if (!tk.isCode()) continue;
                Token prevCodeOnLine = lastCode;
                lastCode = tk;
                String s = tk.text();
                if (tk.type() == TokenType.WORD && "new".equals(s)) {
                    sawNewBeforeBrace = true;
                }
                if ("{".equals(s)) {
                    boolean isSw = switchBraces.contains(idx);
                    int braceOpenIndent = lineIndent;
                    int braceOpenExtraSpaces = lineExtraSpaces;
                    boolean insideOpenParen = !delimStack.isEmpty() && delimStack.peek().kind() == DelimiterKind.PAREN;
                    boolean isLambdaBrace = prevCodeOnLine != null && "->".equals(prevCodeOnLine.text());
                    boolean isInitBrace = initializerBraces.contains(idx);
                    if (lastClosedEarlierParen != null) {
                        // '{' opens the block for a multi-line (...) header closed on this line
                        braceOpenIndent = lastClosedEarlierParen.openLineIndent();
                        braceOpenExtraSpaces = lastClosedEarlierParen.openExtraSpaces();
                        lastClosedEarlierParen = null;
                    } else if (inContinuation && !insideOpenParen && !isLambdaBrace && !isInitBrace && !sawNewBeforeBrace) {
                        // '{' opens the block for a multi-line extends/implements/throws/permits header
                        braceOpenIndent = prevStatementBaseIndent;
                        braceOpenExtraSpaces = baseExtraSpaces;
                    }
                    delimStack.push(DelimiterFrame.brace(
                            braceOpenIndent, braceOpenExtraSpaces, isSw, prevStatementBaseIndent, lineIdx
                    ));
                    sawNewBeforeBrace = false;
                } else if ("}".equals(s)) {
                    DelimiterFrame popped = popTopOfKind(delimStack, DelimiterKind.BRACE);
                    if (popped != null) {
                        prevStatementBaseIndent = popped.outerStatementBaseIndent();
                    }
                    lastClosedEarlierParen = null;
                } else if ("(".equals(s) || "[".equals(s)) {
                    int alignExtra = -1;
                    int parenBodyIndent = lineIndent + 2;
                    boolean hasComma = false;
                    if ("(".equals(s)) {
                        hasComma = parenHasTopLevelComma(tokens, idx);
                        if (hasCodeTokenAfterOnLine(tokens, line.tokenIndices, pos)
                                && shouldAlignMultilineParen(tokens, idx, genericAngleIndices)) {
                            Integer col = lparenColAfterIndent.get(idx);
                            if (col != null) {
                                alignExtra = lineExtraSpaces + col;
                            }
                        } else if (!inContinuation && !directlyInsideParen
                                && isMultilineChainedCallParen(tokens, idx)) {
                            parenBodyIndent = lineIndent + 4;
                        }
                    }
                    delimStack.push(DelimiterFrame.paren(
                            lineIndent, lineExtraSpaces, parenBodyIndent, alignExtra,
                            prevStatementBaseIndent, lineIdx, hasComma
                    ));
                    lastClosedEarlierParen = null;
                } else if (")".equals(s) || "]".equals(s)) {
                    DelimiterFrame popped = popTopOfKind(delimStack, DelimiterKind.PAREN);
                    if (popped != null) {
                        prevStatementBaseIndent = popped.outerStatementBaseIndent();
                        if (popped.openLineIdx() != lineIdx) {
                            lastClosedEarlierParen = popped;
                        }
                    }
                }
            }

            // If this line was a colon-style switch case (`case X:` or `default:`) with no `{`,
            // subsequent statements inside the switch get +1 extra indent until the next case or `}`.
            DelimiterFrame afterTopBrace = findTopOfKind(delimStack, DelimiterKind.BRACE);
            boolean afterInsideParen = !delimStack.isEmpty() && delimStack.peek().kind() == DelimiterKind.PAREN;
            if (startsWithSwitchCase && afterTopBrace != null && afterTopBrace.isSwitch()
                    && !afterInsideParen && lastCode != null && ":".equals(lastCode.text())) {
                replaceTopBrace(delimStack, afterTopBrace.withInSwitchCaseBody(true));
            }

            // Track multi-line expression continuation inside a comma-separated (...) argument list
            if (afterInsideParen && lastCode != null) {
                DelimiterFrame topParen = delimStack.peek();
                if (topParen.hasComma() && topParen.openLineIdx() < lineIdx) {
                    String lastText = lastCode.text();
                    boolean endsArgBoundary = ",".equals(lastText) || "(".equals(lastText) || "[".equals(lastText)
                            || "{".equals(lastText) || "}".equals(lastText) || ";".equals(lastText)
                            || "->".equals(lastText) || isStandaloneAnnotationLine(tokens, line.tokenIndices);
                    boolean nextArgCont = !endsArgBoundary;
                    if (topParen.inArgContinuation() != nextArgCont) {
                        delimStack.pop();
                        delimStack.push(topParen.withInArgContinuation(nextArgCont));
                    }
                }
            }

            // Update continuation & single-statement indent flags for the NEXT line
            if (lastCode != null) {
                String lastText = lastCode.text();
                boolean endsWithTerminator = ";".equals(lastText) || "{".equals(lastText) || "}".equals(lastText);
                boolean endsWithCaseColon = ":".equals(lastText) && startsWithSwitchCase;
                boolean endsWithCommaInInitOrEnum = ",".equals(lastText) && !afterInsideParen;
                boolean isAnnotationLine = isStandaloneAnnotationLine(tokens, line.tokenIndices) && !afterInsideParen;

                if (endsWithTerminator || endsWithCaseColon || endsWithCommaInInitOrEnum || isAnnotationLine) {
                    inContinuation = false;
                    pendingSingleStmtIndent = false;
                } else if (isBracelessControlHeader(tokens, line.tokenIndices)) {
                    inContinuation = false;
                    pendingSingleStmtIndent = true;
                } else {
                    inContinuation = true;
                    pendingSingleStmtIndent = false;
                }
            }

            prevWasPackage = lineIsPackage;
            prevWasImport = lineIsImport;
        }

        return out.toString();
    }

    private static int currentBodyIndent(DelimiterFrame topBrace) {
        if (topBrace == null) {
            return 0;
        }
        return topBrace.isSwitch() && topBrace.inSwitchCaseBody() ? topBrace.bodyIndent() + 1 : topBrace.bodyIndent();
    }

    private static DelimiterFrame findTopOfKind(Deque<DelimiterFrame> stack, DelimiterKind kind) {
        for (DelimiterFrame f : stack) {
            if (f.kind() == kind) {
                return f;
            }
        }
        return null;
    }

    private static DelimiterFrame popTopOfKind(Deque<DelimiterFrame> stack, DelimiterKind kind) {
        if (stack.isEmpty()) return null;
        if (stack.peek().kind() == kind) {
            return stack.pop();
        }
        Deque<DelimiterFrame> temp = new ArrayDeque<>();
        DelimiterFrame found = null;
        while (!stack.isEmpty()) {
            DelimiterFrame f = stack.pop();
            if (f.kind() == kind) {
                found = f;
                break;
            }
            temp.push(f);
        }
        while (!temp.isEmpty()) {
            stack.push(temp.pop());
        }
        return found;
    }

    private static void replaceTopBrace(Deque<DelimiterFrame> stack, DelimiterFrame replacement) {
        Deque<DelimiterFrame> temp = new ArrayDeque<>();
        while (!stack.isEmpty()) {
            DelimiterFrame f = stack.pop();
            if (f.kind() == DelimiterKind.BRACE) {
                stack.push(replacement);
                break;
            }
            temp.push(f);
        }
        while (!temp.isEmpty()) {
            stack.push(temp.pop());
        }
    }

    private static boolean isSwitchCaseLine(List<Token> tokens, List<Integer> lineIndices) {
        for (int idx : lineIndices) {
            Token t = tokens.get(idx);
            if (!t.isCode()) continue;
            return t.type() == TokenType.WORD && ("case".equals(t.text()) || "default".equals(t.text()));
        }
        return false;
    }

    private static boolean isStandaloneAnnotationLine(List<Token> tokens, List<Integer> lineIndices) {
        int firstCode = -1;
        int lastCode = -1;
        for (int idx : lineIndices) {
            if (tokens.get(idx).isCode()) {
                if (firstCode < 0) firstCode = idx;
                lastCode = idx;
            }
        }
        if (firstCode < 0 || !"@".equals(tokens.get(firstCode).text())) {
            return false;
        }
        // Walk from '@' past name and optional '(...)' — if nothing else follows, it's a standalone annotation line
        int p = 0;
        for (int i = 0; i < lineIndices.size(); i++) {
            int idx = lineIndices.get(i);
            Token t = tokens.get(idx);
            if (!t.isCode()) continue;
            if (idx == firstCode) continue;
            if ("(".equals(t.text())) p++;
            else if (")".equals(t.text())) {
                p--;
                if (p == 0 && idx < lastCode) {
                    // Check if another annotation follows on the same line
                    int next = nextCodeInLine(tokens, lineIndices, i);
                    if (next < 0 || !"@".equals(tokens.get(next).text())) {
                        return false;
                    }
                }
            } else if (p == 0 && !".".equals(t.text()) && !"@".equals(t.text()) && t.type() == TokenType.WORD) {
                int prev = prevCodeInLine(tokens, lineIndices, i);
                if (prev >= 0 && !"@".equals(tokens.get(prev).text()) && !".".equals(tokens.get(prev).text())) {
                    return false;
                }
            }
        }
        return p == 0;
    }

    private static boolean isBracelessControlHeader(List<Token> tokens, List<Integer> lineIndices) {
        int firstCode = -1;
        int lastCode = -1;
        for (int idx : lineIndices) {
            if (tokens.get(idx).isCode()) {
                if (firstCode < 0) firstCode = idx;
                lastCode = idx;
            }
        }
        if (firstCode < 0) return false;
        Token first = tokens.get(firstCode);
        Token last = tokens.get(lastCode);
        if (first.type() == TokenType.WORD && CONTROL_HEADER_KEYWORDS.contains(first.text())) {
            return ")".equals(last.text());
        }
        if (first.type() == TokenType.WORD && "else".equals(first.text())) {
            return firstCode == lastCode || ")".equals(last.text());
        }
        if ("}".equals(first.text()) && last.type() == TokenType.WORD && "else".equals(last.text())) {
            return true;
        }
        return false;
    }

    private static boolean hasCodeTokenAfterOnLine(List<Token> tokens, List<Integer> lineIndices, int pos) {
        return nextCodeInLine(tokens, lineIndices, pos) >= 0;
    }

    /**
     * Returns {@code true} if {@code (...)} starting at {@code lparenIdx} contains at least one
     * comma at its own delimiter depth (i.e. a multi-argument or parameter list).
     */
    private static boolean parenHasTopLevelComma(List<Token> tokens, int lparenIdx) {
        int parenDepth = 1;
        int braceDepth = 0;
        int bracketDepth = 0;
        for (int i = lparenIdx + 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (!t.isCode()) continue;
            String s = t.text();
            switch (s) {
                case "(" -> parenDepth++;
                case ")" -> {
                    parenDepth--;
                    if (parenDepth == 0) return false;
                }
                case "{" -> braceDepth++;
                case "}" -> braceDepth = Math.max(0, braceDepth - 1);
                case "[" -> bracketDepth++;
                case "]" -> bracketDepth = Math.max(0, bracketDepth - 1);
                case "," -> {
                    if (parenDepth == 1 && braceDepth == 0 && bracketDepth == 0) {
                        return true;
                    }
                }
                default -> {
                }
            }
        }
        return false;
    }

    /**
     * Returns {@code true} if {@code (...)} is a method/constructor call whose closing {@code )}
     * is followed on a subsequent line by a chained {@code .method()} call (e.g.
     * {@code Stream.of(\n ...)\n .flatMap(...)}). In IntelliJ IDEA's default style, the argument
     * list of the chain head receives both the chain continuation indent and the argument list
     * continuation indent (+16 spaces total).
     */
    private static boolean isMultilineChainedCallParen(List<Token> tokens, int lparenIdx) {
        int prevIdx = prevCodeToken(tokens, lparenIdx);
        if (prevIdx < 0) {
            return false;
        }
        Token prev = tokens.get(prevIdx);
        if (prev.type() != TokenType.WORD || KEYWORDS_SPACE_BEFORE_LPAREN.contains(prev.text())) {
            return false;
        }
        int rparenIdx = findMatchingParen(tokens, lparenIdx);
        if (rparenIdx < 0) {
            return false;
        }
        boolean sawNewline = false;
        for (int i = rparenIdx + 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.type() == TokenType.NEWLINE) {
                sawNewline = true;
                continue;
            }
            if (t.isTrivia() || t.isComment()) {
                continue;
            }
            return sawNewline && ".".equals(t.text());
        }
        return false;
    }

    /**
     * Returns {@code true} when a multiline {@code (...)} should align wrapped lines to the
     * column immediately after {@code (}, matching IntelliJ IDEA defaults
     * ({@code ALIGN_MULTILINE_PARAMETERS = true} for record/method/constructor declarations,
     * {@code ALIGN_MULTILINE_FOR = true} for {@code for} headers).
     */
    private static boolean shouldAlignMultilineParen(
            List<Token> tokens,
            int lparenIdx,
            Set<Integer> genericAngleIndices
    ) {
        int nameIdx = prevCodeToken(tokens, lparenIdx);
        if (nameIdx < 0) {
            return false;
        }
        Token nameTok = tokens.get(nameIdx);
        if (nameTok.type() == TokenType.WORD && "for".equals(nameTok.text())) {
            return true;
        }
        // Generic record declaration: record Foo<T>(...)
        if (">".equals(nameTok.text()) && genericAngleIndices.contains(nameIdx)) {
            int ltIdx = findMatchingGenericOpen(tokens, nameIdx, genericAngleIndices);
            if (ltIdx < 0) {
                return false;
            }
            int recNameIdx = prevCodeToken(tokens, ltIdx);
            if (recNameIdx < 0 || tokens.get(recNameIdx).type() != TokenType.WORD) {
                return false;
            }
            int recKwIdx = prevCodeToken(tokens, recNameIdx);
            return recKwIdx >= 0 && "record".equals(tokens.get(recKwIdx).text());
        }
        if (nameTok.type() != TokenType.WORD) {
            return false;
        }
        String name = nameTok.text();
        if (KEYWORDS_SPACE_BEFORE_LPAREN.contains(name)
                || "new".equals(name) || "super".equals(name) || "this".equals(name)) {
            return false;
        }

        int beforeNameIdx = prevCodeToken(tokens, nameIdx);
        if (beforeNameIdx < 0) {
            return false;
        }
        Token beforeName = tokens.get(beforeNameIdx);
        String beforeText = beforeName.text();
        if ("record".equals(beforeText)) {
            return true;
        }
        if (".".equals(beforeText) || "::".equals(beforeText)
                || "@".equals(beforeText) || "new".equals(beforeText)) {
            return false;
        }

        int rparenIdx = findMatchingParen(tokens, lparenIdx);
        if (rparenIdx < 0) {
            return false;
        }
        int afterRparenIdx = nextCodeToken(tokens, rparenIdx);
        if (afterRparenIdx < 0) {
            return false;
        }
        String afterText = tokens.get(afterRparenIdx).text();

        boolean hasTypeOrModifierBefore =
                (beforeName.type() == TokenType.WORD && !UNARY_PRECEDING_KEYWORDS.contains(beforeText))
                        || (">".equals(beforeText) && genericAngleIndices.contains(beforeNameIdx))
                        || "]".equals(beforeText);

        if ("{".equals(afterText) || "throws".equals(afterText) || "implements".equals(afterText)) {
            return hasTypeOrModifierBefore
                    || ";".equals(beforeText) || "{".equals(beforeText)
                    || "}".equals(beforeText) || ")".equals(beforeText);
        }
        if (";".equals(afterText)) {
            return hasTypeOrModifierBefore;
        }
        return false;
    }

    private static int findMatchingGenericOpen(
            List<Token> tokens,
            int gtIdx,
            Set<Integer> genericAngleIndices
    ) {
        int depth = 1;
        for (int i = gtIdx - 1; i >= 0; i--) {
            if (!genericAngleIndices.contains(i)) {
                continue;
            }
            String txt = tokens.get(i).text();
            if (">".equals(txt)) {
                depth++;
            } else if ("<".equals(txt)) {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String formatSingleLine(
            LogicalLine line,
            List<Token> tokens,
            Set<Integer> genericAngleIndices,
            Set<Integer> initializerBraces,
            String indentStr,
            boolean formatJavadoc,
            boolean trimTrailingWhitespace,
            Map<Integer, Integer> lparenColAfterIndent
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append(indentStr);

        List<Integer> indices = line.tokenIndices;
        for (int i = 0; i < indices.size(); i++) {
            int tokIdx = indices.get(i);
            Token curr = tokens.get(tokIdx);

            if (i > 0) {
                int prevTokIdx = indices.get(i - 1);
                Token prev = tokens.get(prevTokIdx);
                if (needsSpaceBetween(tokens, prevTokIdx, prev, tokIdx, curr, genericAngleIndices, initializerBraces)) {
                    sb.append(' ');
                }
            }

            if (curr.type() == TokenType.BLOCK_COMMENT && curr.text().contains("\n")) {
                sb.append(formatMultilineBlockComment(curr.text(), indentStr, formatJavadoc, trimTrailingWhitespace));
            } else if (curr.type() == TokenType.TEXT_BLOCK) {
                // Preserve text block content verbatim
                sb.append(curr.text());
            } else if (curr.type() == TokenType.LINE_COMMENT) {
                sb.append(trimTrailingWhitespace ? curr.text().stripTrailing() : curr.text());
            } else {
                sb.append(curr.text());
                if (lparenColAfterIndent != null && curr.isCode() && "(".equals(curr.text())) {
                    lparenColAfterIndent.put(tokIdx, sb.length() - indentStr.length());
                }
            }
        }

        String res = sb.toString();
        if (trimTrailingWhitespace && !res.contains("\"\"\"")) {
            res = res.stripTrailing();
        }
        return res;
    }

    private static String formatMultilineBlockComment(
            String commentText,
            String indentStr,
            boolean formatJavadoc,
            boolean trimTrailingWhitespace
    ) {
        String[] commentLines = commentText.split("\n", -1);
        StringBuilder sb = new StringBuilder(commentText.length());
        for (int i = 0; i < commentLines.length; i++) {
            if (i == 0) {
                String first = trimTrailingWhitespace ? commentLines[0].stripTrailing() : commentLines[0];
                sb.append(first);
            } else {
                sb.append('\n');
                String raw = commentLines[i];
                String trimmed = raw.strip();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (trimmed.startsWith("*")) {
                    sb.append(indentStr).append(' ').append(trimTrailingWhitespace ? trimmed.stripTrailing() : trimmed);
                } else if (formatJavadoc) {
                    sb.append(indentStr).append(' ').append(trimTrailingWhitespace ? trimmed.stripTrailing() : trimmed);
                } else {
                    sb.append(trimTrailingWhitespace ? raw.stripTrailing() : raw);
                }
            }
        }
        return sb.toString();
    }

    // -------------------------------------------------------------------------
    // 5. Token Spacing Rules (IntelliJ IDEA Default)
    // -------------------------------------------------------------------------

    private static boolean needsSpaceBetween(
            List<Token> tokens,
            int prevIdx,
            Token prev,
            int currIdx,
            Token curr,
            Set<Integer> genericAngleIndices,
            Set<Integer> initializerBraces
    ) {
        // Comments
        if (curr.type() == TokenType.LINE_COMMENT) return true;
        if (curr.type() == TokenType.BLOCK_COMMENT) {
            return !"(".equals(prev.text()) && !"[".equals(prev.text());
        }
        if (prev.type() == TokenType.BLOCK_COMMENT) {
            return !")".equals(curr.text()) && !"]".equals(curr.text())
                    && !",".equals(curr.text()) && !";".equals(curr.text());
        }

        String p = prev.text();
        String c = curr.text();

        // Never space around '.' or '::'
        if (".".equals(p) || ".".equals(c) || "::".equals(p) || "::".equals(c)) {
            return false;
        }
        // Never space after '@' (annotations and @interface)
        if ("@".equals(p)) {
            return false;
        }
        // Ellipsis '...' : no space before, space after
        if ("...".equals(c)) {
            return false;
        }
        if ("...".equals(p)) {
            return true;
        }
        // Never space before ',' or ';'
        if (",".equals(c) || ";".equals(c)) {
            return false;
        }
        // Always space after ',' or ';' (when another token follows on the same line)
        if (",".equals(p) || ";".equals(p)) {
            return true;
        }
        // Never space after '(' or '['; never space before ')' or ']'
        if ("(".equals(p) || "[".equals(p) || ")".equals(c) || "]".equals(c)) {
            return false;
        }
        // Never space before '[' (e.g. int[], arr[0]), except after keywords like return/new? Wait: new int[5], return a[0]
        if ("[".equals(c)) {
            return false;
        }
        // Space after ']' before words/literals/operators (e.g. String[] args, arr[0] = 1)
        if ("]".equals(p)) {
            if ("{".equals(c)) {
                return false; // IDEA default: new int[]{1, 2}
            }
            return curr.type() == TokenType.WORD || curr.type() == TokenType.NUMBER
                    || BINARY_SPACE_OPERATORS.contains(c) || "+".equals(c) || "-".equals(c)
                    || "<".equals(c) || ">".equals(c) || "?".equals(c) || ":".equals(c);
        }

        // Generic '<' and '>'
        if (genericAngleIndices.contains(currIdx) && "<".equals(c)) {
            // Space before '<' ONLY after modifiers/keywords (e.g. public <T> void foo()), NOT after type name (List<String>)
            return prev.type() == TokenType.WORD && MODIFIER_KEYWORDS.contains(p);
        }
        if (genericAngleIndices.contains(prevIdx) && "<".equals(p)) {
            return false;
        }
        if (genericAngleIndices.contains(currIdx) && ">".equals(c)) {
            return false;
        }
        if (genericAngleIndices.contains(prevIdx) && ">".equals(p)) {
            // Space after '>' before identifier/keyword/operator, NOT before '(', '.', '::', ',', ';', ')', ']', '>'
            return curr.type() == TokenType.WORD || "{".equals(c) || BINARY_SPACE_OPERATORS.contains(c);
        }

        // Braces '{' and '}'
        if ("{".equals(p) && "}".equals(c)) {
            return false; // Empty {}
        }
        if ("{".equals(c)) {
            return !"{".equals(p);
        }
        if ("{".equals(p)) {
            return !initializerBraces.contains(prevIdx);
        }
        if ("}".equals(c)) {
            return !initializerBraces.contains(currIdx);
        }
        if ("}".equals(p)) {
            return curr.type() == TokenType.WORD || "{".equals(c);
        }

        // '(' spacing
        if ("(".equals(c)) {
            if (prev.type() == TokenType.WORD) {
                return KEYWORDS_SPACE_BEFORE_LPAREN.contains(p);
            }
            if (BINARY_SPACE_OPERATORS.contains(p) || "+".equals(p) || "-".equals(p)
                    || "<".equals(p) || ">".equals(p) || "?".equals(p) || ":".equals(p)) {
                return !isUnaryOperator(tokens, prevIdx);
            }
            return ")".equals(p); // e.g. (String) (x)
        }

        // ')' spacing
        if (")".equals(p)) {
            if ("++".equals(c) || "--".equals(c)) {
                return false;
            }
            return true;
        }

        // Unary '!', '~', '++', '--'
        if ("!".equals(p) || "~".equals(p)) {
            return false;
        }
        if ("++".equals(p) || "--".equals(p)) {
            // Postfix followed by binary operator gets space; prefix before operand gets no space
            return BINARY_SPACE_OPERATORS.contains(c) || "+".equals(c) || "-".equals(c)
                    || "<".equals(c) || ">".equals(c) || "?".equals(c) || ":".equals(c);
        }
        if ("++".equals(c) || "--".equals(c)) {
            return BINARY_SPACE_OPERATORS.contains(p) || "+".equals(p) || "-".equals(p)
                    || "<".equals(p) || ">".equals(p) || "?".equals(p) || ":".equals(p)
                    || (prev.type() == TokenType.WORD && UNARY_PRECEDING_KEYWORDS.contains(p));
        }

        // Unary vs binary '+' and '-'
        if ("+".equals(p) || "-".equals(p)) {
            return !isUnaryOperator(tokens, prevIdx);
        }
        if ("+".equals(c) || "-".equals(c)) {
            return true;
        }

        // '?' (wildcard vs ternary)
        if ("?".equals(c)) {
            return true;
        }
        if ("?".equals(p)) {
            return true;
        }

        // ':' (case/default/label vs ternary/enhanced-for)
        if (":".equals(c)) {
            return !isCaseOrLabelColon(tokens, currIdx);
        }
        if (":".equals(p)) {
            return true;
        }

        // Binary operators & relational '<', '>'
        if (BINARY_SPACE_OPERATORS.contains(p) || BINARY_SPACE_OPERATORS.contains(c)) {
            return true;
        }
        if ("<".equals(p) || "<".equals(c) || ">".equals(p) || ">".equals(c)) {
            return true;
        }

        // Two words/literals/annotations adjacent (e.g., public class Foo, return 1, @A @B)
        return true;
    }

    private static boolean isUnaryOperator(List<Token> tokens, int opIdx) {
        String op = tokens.get(opIdx).text();
        if (!"+".equals(op) && !"-".equals(op)) {
            return false;
        }
        int prevIdx = prevCodeToken(tokens, opIdx);
        if (prevIdx < 0) return true;
        Token prev = tokens.get(prevIdx);
        if (prev.type() == TokenType.WORD) {
            return UNARY_PRECEDING_KEYWORDS.contains(prev.text());
        }
        if (prev.type() == TokenType.OPERATOR) {
            String p = prev.text();
            return !")".equals(p) && !"]".equals(p) && !"++".equals(p) && !"--".equals(p);
        }
        return false;
    }

    private static boolean isCaseOrLabelColon(List<Token> tokens, int colonIdx) {
        // Scan backward on the same line: if we see 'case' or 'default', or only a single identifier at line start,
        // it's a case/label colon (no space before ':'). If we see '?' or 'for', it's ternary/enhanced-for.
        int parenDepth = 0;
        int tokensBeforeOnLine = 0;
        for (int i = colonIdx - 1; i >= 0; i--) {
            Token t = tokens.get(i);
            if (t.type() == TokenType.NEWLINE) break;
            if (!t.isCode()) continue;
            String s = t.text();
            if (")".equals(s)) {
                parenDepth++;
            } else if ("(".equals(s)) {
                if (parenDepth == 0) {
                    // Inside for (Type x : collection)
                    return false;
                }
                parenDepth--;
            } else if (parenDepth == 0) {
                if ("?".equals(s)) return false;
                if (t.type() == TokenType.WORD && ("case".equals(s) || "default".equals(s))) {
                    return true;
                }
                if (";".equals(s) || "{".equals(s) || "}".equals(s)) {
                    break;
                }
                tokensBeforeOnLine++;
            }
        }
        return tokensBeforeOnLine == 1;
    }

    // -------------------------------------------------------------------------
    // 6. Helper Utilities
    // -------------------------------------------------------------------------

    private static int prevCodeToken(List<Token> tokens, int idx) {
        for (int i = idx - 1; i >= 0; i--) {
            if (tokens.get(i).isCode()) return i;
        }
        return -1;
    }

    private static int nextCodeToken(List<Token> tokens, int idx) {
        for (int i = idx + 1; i < tokens.size(); i++) {
            if (tokens.get(i).isCode()) return i;
        }
        return -1;
    }

    private static int nextNonWhitespaceToken(List<Token> tokens, int idx) {
        for (int i = idx + 1; i < tokens.size(); i++) {
            if (tokens.get(i).type() != TokenType.WHITESPACE) return i;
        }
        return -1;
    }

    private static int findMatchingParen(List<Token> tokens, int openIdx) {
        int depth = 1;
        for (int i = openIdx + 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (!t.isCode()) continue;
            if ("(".equals(t.text())) depth++;
            else if (")".equals(t.text())) {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static int prevCodeInLine(List<Token> tokens, List<Integer> lineIndices, int pos) {
        for (int i = pos - 1; i >= 0; i--) {
            if (tokens.get(lineIndices.get(i)).isCode()) return lineIndices.get(i);
        }
        return -1;
    }

    private static int nextCodeInLine(List<Token> tokens, List<Integer> lineIndices, int pos) {
        for (int i = pos + 1; i < lineIndices.size(); i++) {
            if (tokens.get(lineIndices.get(i)).isCode()) return lineIndices.get(i);
        }
        return -1;
    }

    private static int adjustOffsetForCrLf(String raw, int offset) {
        int clamped = Math.max(0, Math.min(offset, raw.length()));
        int crs = 0;
        for (int i = 0; i < clamped; i++) {
            if (raw.charAt(i) == '\r' && i + 1 < raw.length() && raw.charAt(i + 1) == '\n') {
                crs++;
            }
        }
        return clamped - crs;
    }

    private static int lineOfOffset(String text, int offset) {
        int line = 0;
        int limit = Math.min(offset, text.length());
        for (int i = 0; i < limit; i++) {
            if (text.charAt(i) == '\n') line++;
        }
        return line;
    }

    private static int lineStartOffset(String text, int targetLine) {
        int line = 0;
        for (int i = 0; i < text.length(); i++) {
            if (line == targetLine) return i;
            if (text.charAt(i) == '\n') line++;
        }
        return text.length();
    }

    private static int lineEndOffsetWithNewline(String text, int targetLine) {
        int line = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                if (line == targetLine) return i + 1;
                line++;
            }
        }
        return text.length();
    }

    private static String leadingWhitespace(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return line.substring(0, i);
    }

    private static String addPrefixToNonEmptyLines(String text, String prefix) {
        String[] lines = text.split("\n", -1);
        StringBuilder sb = new StringBuilder(text.length() + lines.length * prefix.length());
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) sb.append('\n');
            if (!lines[i].isEmpty()) {
                sb.append(prefix).append(lines[i]);
            }
        }
        return sb.toString();
    }
}
