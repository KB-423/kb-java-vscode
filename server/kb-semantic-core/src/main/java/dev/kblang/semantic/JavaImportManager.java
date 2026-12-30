package dev.kblang.semantic;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.PackageTree;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePathScanner;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DiagnosticTag;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified Java import management following IntelliJ IDEA's default import layout:
 * <ol>
 *   <li>All other non-static imports (lexicographical)</li>
 *   <li>Blank line</li>
 *   <li>{@code javax.*} non-static imports, immediately followed by {@code java.*} non-static imports</li>
 *   <li>Blank line</li>
 *   <li>All {@code static} imports (lexicographical)</li>
 * </ol>
 * Also detects unused, duplicate, and redundant ({@code java.lang} / same-package) imports for LSP diagnostics.
 */
final class JavaImportManager {

    static final String UNUSED_IMPORT_CODE = "unused_import";
    static final String PACKAGE_MISMATCH_CODE = "package_mismatch";
    static final String DIAGNOSTIC_SOURCE = "kb-java";

    private static final Pattern JAVADOC_COMMENT = Pattern.compile("/\\*\\*([\\s\\S]*?)\\*/");
    private static final Pattern JAVADOC_REF = Pattern.compile(
            "(?:\\{@(?:link|linkplain|value)\\s+|@(?:see|throws|exception)\\s+)([A-Za-z_][A-Za-z0-9_$.]*)"
    );

    private JavaImportManager() {
    }

    record ImportEntry(boolean isStatic, boolean isModule, String qualifiedName) {
        ImportEntry(boolean isStatic, String qualifiedName) {
            this(isStatic, false, qualifiedName);
        }

        String statement() {
            if (isModule) {
                return "import module " + qualifiedName + ";";
            }
            return (isStatic ? "import static " : "import ") + qualifiedName + ";";
        }

        int ideaGroup() {
            if (isModule) {
                return 4;
            }
            if (isStatic) {
                return 3;
            }
            if (qualifiedName.startsWith("javax.")) {
                return 1;
            }
            if (qualifiedName.startsWith("java.")) {
                return 2;
            }
            return 0;
        }

        /**
         * IDEA default layout places {@code javax.*} and {@code java.*} in the same blank-line-delimited block
         * (with {@code javax.*} before {@code java.*}), separated by a blank line from other imports, static imports,
         * and Java 25 module imports.
         */
        int blankLineBlock() {
            return switch (ideaGroup()) {
                case 0 -> 0;
                case 1, 2 -> 1;
                case 3 -> 2;
                default -> 3;
            };
        }
    }

    static final Comparator<ImportEntry> IDEA_COMPARATOR = Comparator
            .comparingInt(ImportEntry::ideaGroup)
            .thenComparing(ImportEntry::qualifiedName);

    /**
     * Formats a collection of imports according to IntelliJ IDEA's default import layout.
     * Always ends with a single newline if non-empty, or returns {@code ""} if empty.
     */
    static String formatImports(CollectionLike entries, String lineSep) {
        return formatImports(entries.entries(), lineSep);
    }

    record CollectionLike(List<ImportEntry> entries) {
    }

    static String formatImports(List<ImportEntry> entries, String lineSep) {
        if (entries == null || entries.isEmpty()) {
            return "";
        }
        TreeSet<ImportEntry> sorted = new TreeSet<>(IDEA_COMPARATOR);
        sorted.addAll(entries);

        StringBuilder sb = new StringBuilder();
        int prevBlock = -1;
        for (ImportEntry entry : sorted) {
            int block = entry.blankLineBlock();
            if (prevBlock >= 0 && block != prevBlock) {
                sb.append(lineSep);
            }
            sb.append(entry.statement()).append(lineSep);
            prevBlock = block;
        }
        return sb.toString();
    }

    /**
     * Reorders the contiguous top-level import block in {@code source} using IntelliJ IDEA's default
     * import layout (other non-static, blank line, {@code javax.*} + {@code java.*}, blank line,
     * {@code static}). Leaves {@code source} unchanged if there are no imports or if comments are
     * interleaved inside the import block.
     */
    static String sortImportBlockInSource(String source) {
        if (source == null || source.isEmpty()) {
            return source;
        }
        String lineSep = source.contains("\r\n") ? "\r\n" : "\n";
        String[] rawLines = source.split("\n", -1);
        String[] lines = new String[rawLines.length];
        for (int i = 0; i < rawLines.length; i++) {
            lines[i] = rawLines[i].endsWith("\r")
                    ? rawLines[i].substring(0, rawLines[i].length() - 1)
                    : rawLines[i];
        }

        int firstImportLine = -1;
        int lastImportLine = -1;
        List<ImportEntry> existing = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].strip();
            if (t.startsWith("import ") && t.endsWith(";")) {
                ImportEntry parsed = parseImportLine(t);
                if (parsed != null) {
                    if (firstImportLine < 0) {
                        firstImportLine = i;
                    }
                    lastImportLine = i;
                    existing.add(parsed);
                }
            } else if (t.startsWith("public ") || t.startsWith("protected ") || t.startsWith("private ")
                    || t.startsWith("abstract ") || t.startsWith("final ") || t.startsWith("sealed ")
                    || t.startsWith("non-sealed ") || t.startsWith("class ") || t.startsWith("interface ")
                    || t.startsWith("enum ") || t.startsWith("record ") || t.startsWith("@")) {
                break;
            } else if (firstImportLine >= 0 && !t.isEmpty()) {
                return source;
            }
        }

        if (firstImportLine < 0 || existing.isEmpty()) {
            return source;
        }

        String formattedBlock = formatImports(existing, lineSep);
        StringBuilder out = new StringBuilder(source.length() + 16);
        for (int i = 0; i < firstImportLine; i++) {
            out.append(lines[i]).append(lineSep);
        }
        out.append(formattedBlock);
        for (int i = lastImportLine + 1; i < lines.length; i++) {
            out.append(lines[i]);
            if (i + 1 < lines.length) {
                out.append(lineSep);
            }
        }
        return out.toString();
    }

    /**
     * Creates a single {@link TextEdit} that inserts {@code fqn} into {@code sourceText}
     * following IntelliJ IDEA's default import ordering and blank-line grouping.
     */
    static TextEdit createImportEdit(String sourceText, String fqn) {
        return createImportEdit(sourceText, fqn, false);
    }

    static TextEdit createImportEdit(String sourceText, String fqn, boolean isStatic) {
        if (sourceText == null || fqn == null || fqn.isBlank()) {
            return null;
        }
        String lineSep = sourceText.contains("\r\n") ? "\r\n" : "\n";
        String[] rawLines = sourceText.split("\n", -1);
        String[] lines = new String[rawLines.length];
        for (int i = 0; i < rawLines.length; i++) {
            lines[i] = rawLines[i].endsWith("\r")
                    ? rawLines[i].substring(0, rawLines[i].length() - 1)
                    : rawLines[i];
        }

        int packageLine = -1;
        int firstImportLine = -1;
        int lastImportLine = -1;
        boolean hasNonImportInsideBlock = false;
        List<ImportEntry> existing = new ArrayList<>();
        List<Integer> existingLines = new ArrayList<>();

        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].strip();
            if (t.startsWith("package ") && t.endsWith(";")) {
                packageLine = i;
            } else if (t.startsWith("import ") && t.endsWith(";")) {
                ImportEntry parsed = parseImportLine(t);
                if (parsed != null) {
                    if (firstImportLine < 0) {
                        firstImportLine = i;
                    }
                    lastImportLine = i;
                    existing.add(parsed);
                    existingLines.add(i);
                }
            } else if (t.startsWith("public ") || t.startsWith("protected ") || t.startsWith("private ")
                    || t.startsWith("abstract ") || t.startsWith("final ") || t.startsWith("sealed ")
                    || t.startsWith("non-sealed ") || t.startsWith("class ") || t.startsWith("interface ")
                    || t.startsWith("enum ") || t.startsWith("record ") || t.startsWith("@")) {
                break;
            } else if (firstImportLine >= 0 && !t.isEmpty()) {
                // Comment or other non-blank line inside the import section
                hasNonImportInsideBlock = true;
            }
        }

        ImportEntry target = new ImportEntry(isStatic, fqn.strip());
        for (ImportEntry e : existing) {
            if (e.equals(target)) {
                return null;
            }
        }

        // Case 1: Existing imports with no comments interleaved -> rewrite the whole import block in IDEA order
        if (firstImportLine >= 0 && !hasNonImportInsideBlock) {
            List<ImportEntry> combined = new ArrayList<>(existing.size() + 1);
            combined.addAll(existing);
            combined.add(target);
            String formatted = formatImports(combined, lineSep);

            Position start = new Position(firstImportLine, 0);
            Position end;
            if (lastImportLine + 1 < lines.length) {
                end = new Position(lastImportLine + 1, 0);
            } else {
                end = new Position(lastImportLine, lines[lastImportLine].length());
            }
            return new TextEdit(new Range(start, end), formatted);
        }

        // Case 2: Existing imports with interleaved comments -> insert at the sorted slot without deleting comments
        if (firstImportLine >= 0) {
            int insertIdx = -1;
            int targetBlock = target.blankLineBlock();
            int prevBlock = -1;
            int nextBlock = -1;
            for (int i = 0; i < existing.size(); i++) {
                ImportEntry e = existing.get(i);
                if (IDEA_COMPARATOR.compare(target, e) < 0) {
                    insertIdx = existingLines.get(i);
                    nextBlock = e.blankLineBlock();
                    if (i > 0) {
                        prevBlock = existing.get(i - 1).blankLineBlock();
                    }
                    break;
                }
            }
            if (insertIdx >= 0) {
                String prefix = (prevBlock >= 0 && prevBlock != targetBlock
                        && insertIdx > 0 && !lines[insertIdx - 1].isBlank()) ? lineSep : "";
                String suffix = (nextBlock >= 0 && nextBlock != targetBlock) ? lineSep : "";
                Position pos = new Position(insertIdx, 0);
                return new TextEdit(new Range(pos, pos), prefix + target.statement() + lineSep + suffix);
            } else {
                int lastBlock = existing.get(existing.size() - 1).blankLineBlock();
                String prefix = lastBlock != targetBlock ? lineSep : "";
                int insertLine = lastImportLine + 1;
                Position pos = insertLine < lines.length
                        ? new Position(insertLine, 0)
                        : new Position(lastImportLine, lines[lastImportLine].length());
                String leading = insertLine < lines.length ? "" : lineSep;
                return new TextEdit(new Range(pos, pos), leading + prefix + target.statement() + lineSep);
            }
        }

        // Case 3: No existing imports in file
        if (packageLine >= 0) {
            int afterPkg = packageLine + 1;
            if (afterPkg < lines.length && lines[afterPkg].isBlank()) {
                int insertLine = afterPkg + 1;
                Position pos = insertLine < lines.length
                        ? new Position(insertLine, 0)
                        : new Position(afterPkg, lines[afterPkg].length());
                String trailing = (insertLine < lines.length && !lines[insertLine].isBlank()) ? lineSep : "";
                String leading = insertLine < lines.length ? "" : lineSep;
                return new TextEdit(new Range(pos, pos), leading + target.statement() + lineSep + trailing);
            }
            Position pos = afterPkg < lines.length
                    ? new Position(afterPkg, 0)
                    : new Position(packageLine, lines[packageLine].length());
            String leading = afterPkg < lines.length ? "" : lineSep;
            String trailing = (afterPkg < lines.length && !lines[afterPkg].isBlank()) ? lineSep : "";
            return new TextEdit(new Range(pos, pos), leading + lineSep + target.statement() + lineSep + trailing);
        }

        Position pos = new Position(0, 0);
        String trailing = (lines.length > 0 && !lines[0].isBlank()) ? lineSep : "";
        return new TextEdit(new Range(pos, pos), target.statement() + lineSep + trailing);
    }

    static ImportEntry parseImportLine(String trimmedLine) {
        if (!trimmedLine.startsWith("import ") || !trimmedLine.endsWith(";")) {
            return null;
        }
        String body = trimmedLine.substring("import ".length(), trimmedLine.length() - 1).strip();
        boolean isStatic = false;
        boolean isModule = false;
        if (body.startsWith("static ")) {
            isStatic = true;
            body = body.substring("static ".length()).strip();
        } else if (body.startsWith("module ")) {
            isModule = true;
            body = body.substring("module ".length()).strip();
        }
        if (body.isEmpty()) {
            return null;
        }
        return new ImportEntry(isStatic, isModule, body);
    }

    /**
     * Detects Java 25 {@code import module <name>;} declarations without requiring JDK 25 compile-time APIs.
     */
    static boolean isModuleImport(ImportTree imp, String sourceText, long startPos, long endPos) {
        if (sourceText != null && startPos >= 0 && endPos > startPos && endPos <= sourceText.length()) {
            String slice = sourceText.substring((int) startPos, (int) endPos).strip();
            if (slice.startsWith("import")) {
                String rest = slice.substring("import".length()).stripLeading();
                if (rest.startsWith("module") && rest.length() > "module".length()
                        && Character.isWhitespace(rest.charAt("module".length()))) {
                    return true;
                }
            }
        }
        if (imp != null) {
            String rendered = imp.toString().strip();
            if (rendered.startsWith("import")) {
                String rest = rendered.substring("import".length()).stripLeading();
                return rest.startsWith("module") && rest.length() > "module".length()
                        && Character.isWhitespace(rest.charAt("module".length()));
            }
        }
        return false;
    }

    /**
     * Collects all identifier names referenced in the compilation unit outside of {@code package}
     * and {@code import} statements, including Javadoc {@code @link}/{@code @see}/{@code @throws} references.
     */
    static Set<String> collectUsedIdentifiers(CompilationUnitTree unit, String sourceText) {
        Set<String> used = new HashSet<>();
        if (unit != null) {
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitImport(ImportTree node, Void unused) {
                    return null;
                }

                @Override
                public Void visitPackage(PackageTree node, Void unused) {
                    return null;
                }

                @Override
                public Void visitIdentifier(IdentifierTree node, Void unused) {
                    if (node.getName() != null) {
                        used.add(node.getName().toString());
                    }
                    return super.visitIdentifier(node, unused);
                }
            }.scan(unit, null);
        }
        if (sourceText != null && sourceText.contains("/**")) {
            Matcher commentMatcher = JAVADOC_COMMENT.matcher(sourceText);
            while (commentMatcher.find()) {
                String body = commentMatcher.group(1);
                Matcher refMatcher = JAVADOC_REF.matcher(body);
                while (refMatcher.find()) {
                    String ref = refMatcher.group(1);
                    if (ref != null && !ref.isEmpty()) {
                        used.add(ref);
                        int dot = ref.lastIndexOf('.');
                        if (dot >= 0 && dot + 1 < ref.length()) {
                            used.add(ref.substring(dot + 1));
                        }
                        int firstDot = ref.indexOf('.');
                        if (firstDot > 0) {
                            used.add(ref.substring(0, firstDot));
                        }
                    }
                }
            }
        }
        return used;
    }

    /**
     * Detects unused, duplicate, and redundant imports in {@code unit}, returning LSP Warning diagnostics
     * tagged with {@link DiagnosticTag#Unnecessary}.
     */
    static List<Diagnostic> diagnoseUnusedImports(
            CompilationUnitTree unit,
            SourcePositions positions,
            String sourceText,
            Set<Integer> errorLines
    ) {
        if (unit == null || positions == null || unit.getImports().isEmpty()) {
            return List.of();
        }
        LineMap lm = unit.getLineMap();
        if (lm == null) {
            return List.of();
        }

        String currentPkg = unit.getPackageName() != null ? unit.getPackageName().toString() : "";
        Set<String> usedIdentifiers = collectUsedIdentifiers(unit, sourceText);
        boolean hasWildcardImport = false;
        for (ImportTree imp : unit.getImports()) {
            if (!imp.isStatic() && imp.getQualifiedIdentifier().toString().endsWith(".*")) {
                hasWildcardImport = true;
                break;
            }
        }

        List<Diagnostic> result = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();

        for (ImportTree imp : unit.getImports()) {
            long startPos = positions.getStartPosition(unit, imp);
            long endPos = positions.getEndPosition(unit, imp);
            if (startPos < 0 || endPos <= startPos) {
                continue;
            }
            Position startPosObj = JavaCompilerEngine.offsetToPosition(lm, startPos);
            Position endPosObj = JavaCompilerEngine.offsetToPosition(lm, endPos);
            int startLine = startPosObj.getLine();
            int startCol = startPosObj.getCharacter();
            int endLine = Math.max(startLine, endPosObj.getLine());
            int endCol = endPosObj.getCharacter();

            // Skip import lines that already have a javac error (e.g. missing package/class)
            if (errorLines != null && errorLines.contains(startLine)) {
                continue;
            }

            String qid = imp.getQualifiedIdentifier().toString();
            boolean isStatic = imp.isStatic();
            boolean isModule = isModuleImport(imp, sourceText, startPos, endPos);
            String key = (isModule ? "module " : (isStatic ? "static " : "")) + qid;

            String reason = null;
            if (!seenKeys.add(key)) {
                reason = "Duplicate import '" + qid + "'";
            } else if (!isModule && !qid.endsWith(".*")) {
                int lastDot = qid.lastIndexOf('.');
                String ownerPrefix = lastDot > 0 ? qid.substring(0, lastDot) : "";
                String simpleName = lastDot >= 0 ? qid.substring(lastDot + 1) : qid;

                if (!isStatic && !currentPkg.isEmpty() && ownerPrefix.equals(currentPkg)) {
                    reason = "Redundant import from same package '" + qid + "'";
                } else if (!isStatic && !hasWildcardImport && "java.lang".equals(ownerPrefix)) {
                    reason = "Redundant import from java.lang '" + qid + "'";
                } else if (!usedIdentifiers.contains(simpleName)) {
                    reason = "The import '" + qid + "' is never used";
                }
            }

            if (reason != null) {
                Diagnostic diag = new Diagnostic(
                        new Range(new Position(startLine, startCol), new Position(endLine, endCol)),
                        reason,
                        DiagnosticSeverity.Warning,
                        DIAGNOSTIC_SOURCE
                );
                diag.setCode(Either.forLeft(UNUSED_IMPORT_CODE));
                diag.setTags(List.of(DiagnosticTag.Unnecessary));
                result.add(diag);
            }
        }
        return result;
    }

    /**
     * Builds a {@link TextEdit} that removes a single import line at {@code targetLine} (0-based),
     * cleaning up an adjacent duplicate blank line if removing the import leaves two consecutive blank lines.
     */
    static TextEdit createRemoveImportLineEdit(String sourceText, int targetLine) {
        if (sourceText == null || targetLine < 0) {
            return null;
        }
        String[] rawLines = sourceText.split("\n", -1);
        if (targetLine >= rawLines.length) {
            return null;
        }
        int startLine = targetLine;
        int endLine = targetLine + 1;
        if (endLine < rawLines.length) {
            // If removing this line creates two consecutive blank lines, remove one blank line too
            boolean prevBlank = startLine > 0 && rawLines[startLine - 1].isBlank();
            boolean nextBlank = rawLines[endLine].isBlank();
            if (prevBlank && nextBlank) {
                endLine++;
            }
            return new TextEdit(new Range(new Position(startLine, 0), new Position(endLine, 0)), "");
        }
        int len = rawLines[targetLine].endsWith("\r")
                ? rawLines[targetLine].length() - 1
                : rawLines[targetLine].length();
        return new TextEdit(new Range(new Position(targetLine, 0), new Position(targetLine, len)), "");
    }

    /**
     * Checks whether the file's declared {@code package} matches the expected package inferred from its
     * source root directory. Returns an LSP Error diagnostic ({@code code = "package_mismatch"}) on mismatch.
     */
    static Diagnostic diagnosePackageMismatch(
            CompilationUnitTree unit,
            SourcePositions positions,
            String sourceText,
            String expectedPkg,
            Set<Integer> errorLines
    ) {
        if (unit == null || positions == null || sourceText == null || sourceText.isBlank() || expectedPkg == null) {
            return null;
        }
        LineMap lm = unit.getLineMap();
        if (lm == null) {
            return null;
        }
        String actualPkg = unit.getPackageName() != null ? unit.getPackageName().toString() : "";
        if (actualPkg.equals(expectedPkg)) {
            return null;
        }

        Range range;
        String message;
        if (unit.getPackage() != null) {
            long startPos = positions.getStartPosition(unit, unit.getPackage());
            long endPos = positions.getEndPosition(unit, unit.getPackage());
            if (startPos < 0 || endPos <= startPos) {
                return null;
            }
            Position startPosObj = JavaCompilerEngine.offsetToPosition(lm, startPos);
            Position endPosObj = JavaCompilerEngine.offsetToPosition(lm, endPos);
            int startLine = startPosObj.getLine();
            int startCol = startPosObj.getCharacter();
            int endLine = Math.max(startLine, endPosObj.getLine());
            int endCol = endPosObj.getCharacter();
            if (errorLines != null && errorLines.contains(startLine)) {
                return null;
            }
            range = new Range(new Position(startLine, startCol), new Position(endLine, endCol));
            message = expectedPkg.isEmpty()
                    ? "The declared package \"" + actualPkg + "\" does not match the expected default package"
                    : "The declared package \"" + actualPkg + "\" does not match the expected package \"" + expectedPkg + "\"";
        } else {
            if (unit.getTypeDecls().isEmpty()) {
                return null;
            }
            String[] lines = sourceText.split("\n", -1);
            int targetLine = 0;
            for (int i = 0; i < lines.length; i++) {
                if (!lines[i].isBlank()) {
                    targetLine = i;
                    break;
                }
            }
            String lineText = lines[targetLine].endsWith("\r")
                    ? lines[targetLine].substring(0, lines[targetLine].length() - 1)
                    : lines[targetLine];
            int startCol = lineText.length() - lineText.stripLeading().length();
            range = new Range(new Position(targetLine, startCol), new Position(targetLine, Math.max(startCol + 1, lineText.length())));
            message = "Missing package declaration: expected \"package " + expectedPkg + ";\"";
        }

        Diagnostic diag = new Diagnostic(range, message, DiagnosticSeverity.Error, DIAGNOSTIC_SOURCE);
        diag.setCode(Either.forLeft(PACKAGE_MISMATCH_CODE));
        return diag;
    }

    /**
     * Creates a {@link TextEdit} to update, add, or remove the {@code package} declaration so it matches
     * {@code expectedPkg}.
     */
    static TextEdit createFixPackageEdit(String sourceText, String expectedPkg) {
        if (sourceText == null || expectedPkg == null) {
            return null;
        }
        String lineSep = sourceText.contains("\r\n") ? "\r\n" : "\n";
        String[] rawLines = sourceText.split("\n", -1);
        int packageLine = -1;
        for (int i = 0; i < rawLines.length; i++) {
            String t = rawLines[i].strip();
            if (t.startsWith("package ") && t.endsWith(";")) {
                packageLine = i;
                break;
            }
            if (t.startsWith("import ") || t.startsWith("public ") || t.startsWith("class ")
                    || t.startsWith("interface ") || t.startsWith("enum ") || t.startsWith("record ")) {
                break;
            }
        }

        if (packageLine >= 0) {
            int lineLen = rawLines[packageLine].endsWith("\r")
                    ? rawLines[packageLine].length() - 1
                    : rawLines[packageLine].length();
            if (!expectedPkg.isEmpty()) {
                return new TextEdit(
                        new Range(new Position(packageLine, 0), new Position(packageLine, lineLen)),
                        "package " + expectedPkg + ";"
                );
            }
            int endLine = packageLine + 1 < rawLines.length ? packageLine + 1 : packageLine;
            int endCol = packageLine + 1 < rawLines.length ? 0 : lineLen;
            return new TextEdit(new Range(new Position(packageLine, 0), new Position(endLine, endCol)), "");
        }

        if (expectedPkg.isEmpty()) {
            return null;
        }
        String trailing = (rawLines.length > 0 && !rawLines[0].isBlank()) ? lineSep + lineSep : lineSep;
        return new TextEdit(new Range(new Position(0, 0), new Position(0, 0)), "package " + expectedPkg + ";" + trailing);
    }
}
