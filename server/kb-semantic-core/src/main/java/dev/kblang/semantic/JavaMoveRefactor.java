package dev.kblang.semantic;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.FileRename;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.RenameFilesParams;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Computes {@link WorkspaceEdit} for {@code workspace/willRenameFiles} when Java files or package
 * directories are moved across packages:
 * <ul>
 *   <li>Updates each moved file's {@code package} declaration to match its destination directory.</li>
 *   <li>Updates imports (normal, static, inner-class), adds imports for previously same-package
 *       references, removes newly redundant same-package imports, and updates FQN references across
 *       all workspace Java files, maintaining IntelliJ IDEA's default import layout.</li>
 * </ul>
 */
final class JavaMoveRefactor {

    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", ".gradle", ".idea", ".vscode", "target", "build", "out", "node_modules"
    );

    private static final Pattern JAVADOC_COMMENT = Pattern.compile("/\\*\\*([\\s\\S]*?)\\*/");
    private static final Pattern JAVADOC_REF = Pattern.compile(
            "(?:\\{@(?:link|linkplain|value)\\s+|@(?:see|throws|exception)\\s+)([A-Za-z_][A-Za-z0-9_$.]*)"
    );
    private static final Pattern IDENTIFIER_TOKEN = Pattern.compile("\\b([A-Za-z_$][A-Za-z0-9_$]*)\\b");

    private JavaMoveRefactor() {
    }

    private record FileMovePair(Path oldPath, Path newPath, String rawOldUri) {
    }

    private record MovedFileInfo(
            Path oldPath,
            Path newPath,
            String rawOldUri,
            String oldPkg,
            String newPkg,
            List<String> topLevelTypes
    ) {
    }

    private record MovedType(
            Path oldPath,
            String oldPkg,
            String newPkg,
            String simpleName,
            String oldFqn,
            String newFqn
    ) {
    }

    static WorkspaceEdit computeWillRenameEdits(JavaCompilerEngine engine, RenameFilesParams params) {
        if (engine == null || params == null || params.getFiles() == null || params.getFiles().isEmpty()) {
            return null;
        }

        // 1. Expand file and directory renames into concrete .java file moves
        List<FileMovePair> pairs = expandJavaMoves(params.getFiles());
        if (pairs.isEmpty()) {
            return null;
        }

        // 2. Determine package changes and top-level types for each moved .java file
        Map<Path, MovedFileInfo> movedFilesByOldPath = new LinkedHashMap<>();
        List<MovedType> movedTypes = new ArrayList<>();
        Map<String, MovedType> movedByOldFqn = new LinkedHashMap<>();
        Map<String, List<MovedType>> movedByOldPkg = new LinkedHashMap<>();

        for (FileMovePair pair : pairs) {
            URI oldUri = pair.oldPath().toUri();
            URI newUri = pair.newPath().toUri();
            String source = engine.getDocumentContent(oldUri);
            if (source == null) {
                continue;
            }
            String declaredPkg = JavaCompilerEngine.extractPackageName(source);
            String inferredOldPkg = engine.inferPackageNameForFile(oldUri);
            String oldPkg = !declaredPkg.isEmpty() ? declaredPkg : inferredOldPkg;
            String newPkg = engine.inferPackageNameForFile(newUri);
            if (oldPkg.equals(newPkg)) {
                continue;
            }

            List<String> topLevelTypes = extractTopLevelTypeNames(oldUri, pair.oldPath(), source);
            MovedFileInfo info = new MovedFileInfo(
                    pair.oldPath(), pair.newPath(), pair.rawOldUri(), oldPkg, newPkg, topLevelTypes
            );
            movedFilesByOldPath.put(pair.oldPath(), info);

            for (String simpleName : topLevelTypes) {
                String oldFqn = oldPkg.isEmpty() ? simpleName : (oldPkg + "." + simpleName);
                String newFqn = newPkg.isEmpty() ? simpleName : (newPkg + "." + simpleName);
                MovedType mt = new MovedType(pair.oldPath(), oldPkg, newPkg, simpleName, oldFqn, newFqn);
                movedTypes.add(mt);
                movedByOldFqn.put(oldFqn, mt);
                movedByOldPkg.computeIfAbsent(oldPkg, k -> new ArrayList<>()).add(mt);
            }
        }

        if (movedFilesByOldPath.isEmpty()) {
            return null;
        }

        // 3. Collect all candidate workspace Java files to inspect for reference/import updates
        Set<Path> candidateFiles = new LinkedHashSet<>(movedFilesByOldPath.keySet());
        WorkspaceIndex workspaceIndex = engine.getWorkspaceIndex();
        if (workspaceIndex != null) {
            for (WorkspaceContext ws : workspaceIndex.getWorkspaces()) {
                for (Path p : workspaceIndex.collectAllJavaSourceFiles(ws)) {
                    candidateFiles.add(p.toAbsolutePath().normalize());
                }
            }
        }
        // Also scan sibling files in the same source root even if WorkspaceIndex has no workspace yet
        for (MovedFileInfo info : movedFilesByOldPath.values()) {
            Path parent = info.oldPath().getParent();
            if (parent != null && Files.isDirectory(parent)) {
                try (var stream = Files.list(parent)) {
                    stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".java"))
                            .map(p -> p.toAbsolutePath().normalize())
                            .forEach(candidateFiles::add);
                } catch (IOException ignored) {
                }
            }
        }

        // 4. Identify types that remain in affected old packages (not moved with this file)
        Map<String, Set<String>> unmovedTypesByPkg = new HashMap<>();
        Set<String> affectedOldPkgs = movedByOldPkg.keySet();
        for (Path p : candidateFiles) {
            if (movedFilesByOldPath.containsKey(p)) {
                continue;
            }
            String src = engine.getDocumentContent(p.toUri());
            if (src == null) {
                continue;
            }
            String pkg = JavaCompilerEngine.extractPackageName(src);
            if (pkg.isEmpty()) {
                pkg = engine.inferPackageNameForFile(p.toUri());
            }
            if (!pkg.isEmpty() && affectedOldPkgs.contains(pkg)) {
                List<String> names = extractTopLevelTypeNames(p.toUri(), p, src);
                unmovedTypesByPkg.computeIfAbsent(pkg, k -> new LinkedHashSet<>()).addAll(names);
            }
        }

        // 5. Compute non-overlapping TextEdits for every affected file
        Map<String, List<TextEdit>> changes = new LinkedHashMap<>();
        for (Path file : candidateFiles) {
            MovedFileInfo selfMove = movedFilesByOldPath.get(file);
            URI fileUri = file.toUri();
            String source = engine.getDocumentContent(fileUri);
            if (source == null) {
                continue;
            }
            List<TextEdit> edits = computeEditsForFile(
                    file,
                    source,
                    selfMove,
                    engine.inferPackageNameForFile(fileUri),
                    movedTypes,
                    movedByOldFqn,
                    movedByOldPkg,
                    unmovedTypesByPkg
            );
            if (!edits.isEmpty()) {
                String uriKey = selfMove != null && selfMove.rawOldUri() != null
                        ? selfMove.rawOldUri()
                        : fileUri.toString();
                changes.put(uriKey, edits);
            }
        }

        return changes.isEmpty() ? null : new WorkspaceEdit(changes);
    }

    private static List<FileMovePair> expandJavaMoves(List<FileRename> renames) {
        List<FileMovePair> pairs = new ArrayList<>();
        Set<Path> seenOld = new HashSet<>();
        for (FileRename rename : renames) {
            if (rename == null || rename.getOldUri() == null || rename.getNewUri() == null) {
                continue;
            }
            if (!rename.getOldUri().startsWith("file:") || !rename.getNewUri().startsWith("file:")) {
                continue;
            }
            Path oldPath;
            Path newPath;
            try {
                oldPath = Path.of(URI.create(rename.getOldUri())).toAbsolutePath().normalize();
                newPath = Path.of(URI.create(rename.getNewUri())).toAbsolutePath().normalize();
            } catch (Exception ignored) {
                continue;
            }
            if (oldPath.equals(newPath)) {
                continue;
            }

            if (Files.isDirectory(oldPath)) {
                try {
                    Files.walkFileTree(oldPath, new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            if (!dir.equals(oldPath)) {
                                Path name = dir.getFileName();
                                if (name != null) {
                                    String s = name.toString();
                                    if (s.startsWith(".") || IGNORED_DIRS.contains(s)) {
                                        return FileVisitResult.SKIP_SUBTREE;
                                    }
                                }
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            Path fileName = file.getFileName();
                            if (fileName != null && fileName.toString().endsWith(".java")) {
                                Path normOld = file.toAbsolutePath().normalize();
                                if (seenOld.add(normOld)) {
                                    Path rel = oldPath.relativize(normOld);
                                    Path normNew = newPath.resolve(rel).toAbsolutePath().normalize();
                                    pairs.add(new FileMovePair(normOld, normNew, normOld.toUri().toString()));
                                }
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    });
                } catch (IOException ignored) {
                }
            } else if (oldPath.getFileName() != null && oldPath.getFileName().toString().endsWith(".java")
                    && newPath.getFileName() != null && newPath.getFileName().toString().endsWith(".java")) {
                if (seenOld.add(oldPath)) {
                    pairs.add(new FileMovePair(oldPath, newPath, rename.getOldUri()));
                }
            }
        }
        return pairs;
    }

    private static List<TextEdit> computeEditsForFile(
            Path file,
            String source,
            MovedFileInfo selfMove,
            String inferredCurrentPkg,
            List<MovedType> allMovedTypes,
            Map<String, MovedType> movedByOldFqn,
            Map<String, List<MovedType>> movedByOldPkg,
            Map<String, Set<String>> unmovedTypesByPkg
    ) {
        String lineSep = source.contains("\r\n") ? "\r\n" : "\n";
        String[] rawLines = source.split("\n", -1);
        String[] lines = new String[rawLines.length];
        for (int i = 0; i < rawLines.length; i++) {
            lines[i] = rawLines[i].endsWith("\r")
                    ? rawLines[i].substring(0, rawLines[i].length() - 1)
                    : rawLines[i];
        }

        int packageLine = -1;
        int firstImportLine = -1;
        int lastImportLine = -1;
        int headerEndLine = 0;
        List<JavaImportManager.ImportEntry> existingImports = new ArrayList<>();
        Set<String> wildcardPkgs = new HashSet<>();

        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].strip();
            if (packageLine < 0 && t.startsWith("package ") && t.endsWith(";")) {
                packageLine = i;
                headerEndLine = Math.max(headerEndLine, i + 1);
            } else if (t.startsWith("import ") && t.endsWith(";")) {
                JavaImportManager.ImportEntry entry = JavaImportManager.parseImportLine(t);
                if (entry != null) {
                    if (firstImportLine < 0) {
                        firstImportLine = i;
                    }
                    lastImportLine = i;
                    headerEndLine = Math.max(headerEndLine, i + 1);
                    existingImports.add(entry);
                    if (!entry.isStatic() && entry.qualifiedName().endsWith(".*")) {
                        wildcardPkgs.add(entry.qualifiedName().substring(0, entry.qualifiedName().length() - 2));
                    }
                }
            } else if (t.startsWith("public ") || t.startsWith("protected ") || t.startsWith("private ")
                    || t.startsWith("abstract ") || t.startsWith("final ") || t.startsWith("sealed ")
                    || t.startsWith("non-sealed ") || t.startsWith("class ") || t.startsWith("interface ")
                    || t.startsWith("enum ") || t.startsWith("record ") || t.startsWith("@")) {
                break;
            }
        }

        String declaredPkg = JavaCompilerEngine.extractPackageName(source);
        String currentPkg = !declaredPkg.isEmpty() ? declaredPkg : inferredCurrentPkg;
        String targetPkg = selfMove != null ? selfMove.newPkg() : currentPkg;
        boolean packageChanged = selfMove != null && !currentPkg.equals(targetPkg);

        // Extract body text (everything after headerEndLine) for identifier & FQN analysis
        StringBuilder bodyBuilder = new StringBuilder();
        for (int i = headerEndLine; i < lines.length; i++) {
            if (i > headerEndLine) {
                bodyBuilder.append('\n');
            }
            bodyBuilder.append(lines[i]);
        }
        String bodyText = bodyBuilder.toString();
        Set<String> usedBodyIdentifiers = collectBodyIdentifiers(bodyText);

        // Compute updated imports list
        List<JavaImportManager.ImportEntry> updatedImports = new ArrayList<>();
        Set<String> importedSimpleNames = new HashSet<>();
        boolean importsChanged = false;

        for (JavaImportManager.ImportEntry entry : existingImports) {
            if (entry.isModule()) {
                updatedImports.add(entry);
                continue;
            }
            String qid = entry.qualifiedName();
            if (!entry.isStatic()) {
                MovedType direct = movedByOldFqn.get(qid);
                if (direct != null) {
                    importsChanged = true;
                    if (!targetPkg.equals(direct.newPkg()) && !direct.newPkg().isEmpty()) {
                        updatedImports.add(new JavaImportManager.ImportEntry(false, direct.newFqn()));
                        importedSimpleNames.add(direct.simpleName());
                    }
                    continue;
                }
                // Inner class import: `import old.pkg.Outer.Inner;`
                MovedType outerMatch = findEnclosingMovedType(qid, movedByOldFqn);
                if (outerMatch != null) {
                    importsChanged = true;
                    String suffix = qid.substring(outerMatch.oldFqn().length());
                    String newQid = outerMatch.newFqn() + suffix;
                    updatedImports.add(new JavaImportManager.ImportEntry(false, newQid));
                    importedSimpleNames.add(simpleNameOf(newQid));
                    continue;
                }
                // If this file moved into targetPkg, drop now-redundant same-package explicit imports
                if (packageChanged && !targetPkg.isEmpty() && !qid.endsWith(".*")) {
                    int lastDot = qid.lastIndexOf('.');
                    String ownerPkg = lastDot > 0 ? qid.substring(0, lastDot) : "";
                    if (ownerPkg.equals(targetPkg)) {
                        importsChanged = true;
                        continue;
                    }
                }
                updatedImports.add(entry);
                if (!qid.endsWith(".*")) {
                    importedSimpleNames.add(simpleNameOf(qid));
                }
            } else {
                // Static import: `import static old.pkg.Outer.MEMBER;` or `import static old.pkg.Outer.*;`
                MovedType staticMatch = findEnclosingMovedType(qid, movedByOldFqn);
                if (staticMatch != null) {
                    importsChanged = true;
                    String suffix = qid.substring(staticMatch.oldFqn().length());
                    updatedImports.add(new JavaImportManager.ImportEntry(true, staticMatch.newFqn() + suffix));
                } else {
                    updatedImports.add(entry);
                }
            }
        }

        // Add imports for moved types that were previously visible implicitly via same-package or wildcard import
        Set<String> pkgsToCheckForMoved = new LinkedHashSet<>();
        if (!currentPkg.isEmpty()) {
            pkgsToCheckForMoved.add(currentPkg);
        }
        pkgsToCheckForMoved.addAll(wildcardPkgs);
        for (String pkg : pkgsToCheckForMoved) {
            List<MovedType> movedOut = movedByOldPkg.get(pkg);
            if (movedOut == null) {
                continue;
            }
            for (MovedType mt : movedOut) {
                if (mt.oldPath().equals(file)) {
                    continue;
                }
                if (targetPkg.equals(mt.newPkg()) || mt.newPkg().isEmpty()) {
                    continue;
                }
                if (usedBodyIdentifiers.contains(mt.simpleName()) && importedSimpleNames.add(mt.simpleName())) {
                    updatedImports.add(new JavaImportManager.ImportEntry(false, mt.newFqn()));
                    importsChanged = true;
                }
            }
        }

        // If this file moved out of currentPkg, add imports for unmoved sibling types it references
        if (packageChanged && !currentPkg.isEmpty()) {
            Set<String> unmovedSiblings = unmovedTypesByPkg.get(currentPkg);
            if (unmovedSiblings != null) {
                for (String siblingName : unmovedSiblings) {
                    if (usedBodyIdentifiers.contains(siblingName) && importedSimpleNames.add(siblingName)) {
                        updatedImports.add(new JavaImportManager.ImportEntry(false, currentPkg + "." + siblingName));
                        importsChanged = true;
                    }
                }
            }
        }

        // Compute FQN replacements in body lines (strictly after headerEndLine)
        List<TextEdit> bodyEdits = computeBodyFqnEdits(lines, headerEndLine, allMovedTypes);

        if (!packageChanged && !importsChanged && bodyEdits.isEmpty()) {
            return List.of();
        }

        List<TextEdit> edits = new ArrayList<>();

        // Emit non-overlapping package & import edits
        if (packageChanged && importsChanged && packageLine < 0 && firstImportLine < 0) {
            // Both package and imports are newly inserted at top of file -> combine into one TextEdit
            StringBuilder header = new StringBuilder();
            if (!targetPkg.isEmpty()) {
                header.append("package ").append(targetPkg).append(";").append(lineSep).append(lineSep);
            }
            if (!updatedImports.isEmpty()) {
                header.append(JavaImportManager.formatImports(updatedImports, lineSep));
                if (lines.length > 0 && !lines[0].isBlank()) {
                    header.append(lineSep);
                }
            }
            edits.add(new TextEdit(new Range(new Position(0, 0), new Position(0, 0)), header.toString()));
        } else {
            if (packageChanged) {
                if (packageLine >= 0) {
                    if (!targetPkg.isEmpty()) {
                        edits.add(new TextEdit(
                                new Range(new Position(packageLine, 0), new Position(packageLine, lines[packageLine].length())),
                                "package " + targetPkg + ";"
                        ));
                    } else {
                        int endLine = packageLine + 1 < lines.length ? packageLine + 1 : packageLine;
                        int endCol = packageLine + 1 < lines.length ? 0 : lines[packageLine].length();
                        edits.add(new TextEdit(
                                new Range(new Position(packageLine, 0), new Position(endLine, endCol)),
                                ""
                        ));
                    }
                } else if (!targetPkg.isEmpty()) {
                    String trailing = (lines.length > 0 && !lines[0].isBlank()) ? lineSep + lineSep : lineSep;
                    edits.add(new TextEdit(
                            new Range(new Position(0, 0), new Position(0, 0)),
                            "package " + targetPkg + ";" + trailing
                    ));
                }
            }

            if (importsChanged) {
                String formattedImports = JavaImportManager.formatImports(updatedImports, lineSep);
                if (firstImportLine >= 0) {
                    Position start = new Position(firstImportLine, 0);
                    int endLine = lastImportLine + 1;
                    Position end;
                    if (endLine < lines.length) {
                        // If all imports were removed and surrounded by blank lines, collapse one extra blank line
                        if (formattedImports.isEmpty()
                                && firstImportLine > 0 && lines[firstImportLine - 1].isBlank()
                                && lines[endLine].isBlank()
                                && endLine + 1 < lines.length) {
                            endLine++;
                        }
                        end = new Position(endLine, 0);
                    } else {
                        end = new Position(lastImportLine, lines[lastImportLine].length());
                    }
                    edits.add(new TextEdit(new Range(start, end), formattedImports));
                } else if (!formattedImports.isEmpty()) {
                    if (packageLine >= 0) {
                        int afterPkg = packageLine + 1;
                        if (afterPkg < lines.length && lines[afterPkg].isBlank()) {
                            int insertLine = afterPkg + 1;
                            Position pos = insertLine < lines.length
                                    ? new Position(insertLine, 0)
                                    : new Position(afterPkg, lines[afterPkg].length());
                            String leading = insertLine < lines.length ? "" : lineSep;
                            String trailing = (insertLine < lines.length && !lines[insertLine].isBlank()) ? lineSep : "";
                            edits.add(new TextEdit(new Range(pos, pos), leading + formattedImports + trailing));
                        } else {
                            Position pos = afterPkg < lines.length
                                    ? new Position(afterPkg, 0)
                                    : new Position(packageLine, lines[packageLine].length());
                            String leading = afterPkg < lines.length ? "" : lineSep;
                            String trailing = (afterPkg < lines.length && !lines[afterPkg].isBlank()) ? lineSep : "";
                            edits.add(new TextEdit(new Range(pos, pos), leading + lineSep + formattedImports + trailing));
                        }
                    } else {
                        String trailing = (lines.length > 0 && !lines[0].isBlank()) ? lineSep : "";
                        edits.add(new TextEdit(new Range(new Position(0, 0), new Position(0, 0)), formattedImports + trailing));
                    }
                }
            }
        }

        edits.addAll(bodyEdits);
        return edits;
    }

    private static MovedType findEnclosingMovedType(String qualifiedName, Map<String, MovedType> movedByOldFqn) {
        for (Map.Entry<String, MovedType> e : movedByOldFqn.entrySet()) {
            String oldFqn = e.getKey();
            if (qualifiedName.startsWith(oldFqn + ".")) {
                return e.getValue();
            }
        }
        return null;
    }

    private static String simpleNameOf(String fqn) {
        int dot = fqn.lastIndexOf('.');
        return dot >= 0 ? fqn.substring(dot + 1) : fqn;
    }

    private static List<TextEdit> computeBodyFqnEdits(
            String[] lines,
            int startLine,
            List<MovedType> movedTypes
    ) {
        List<TextEdit> edits = new ArrayList<>();
        // Only consider types with non-empty oldPkg (qualified FQN containing a dot)
        List<MovedType> qualifiedMoved = movedTypes.stream()
                .filter(mt -> !mt.oldPkg().isEmpty() && !mt.oldFqn().equals(mt.newFqn()))
                .toList();
        if (qualifiedMoved.isEmpty()) {
            return edits;
        }
        for (int lineIdx = startLine; lineIdx < lines.length; lineIdx++) {
            String line = lines[lineIdx];
            if (line.isBlank()) {
                continue;
            }
            for (MovedType mt : qualifiedMoved) {
                String oldFqn = mt.oldFqn();
                int idx = 0;
                while ((idx = line.indexOf(oldFqn, idx)) >= 0) {
                    int end = idx + oldFqn.length();
                    boolean leftOk = idx == 0 || (!Character.isJavaIdentifierPart(line.charAt(idx - 1)) && line.charAt(idx - 1) != '.');
                    boolean rightOk = end >= line.length() || !Character.isJavaIdentifierPart(line.charAt(end));
                    if (leftOk && rightOk) {
                        edits.add(new TextEdit(
                                new Range(new Position(lineIdx, idx), new Position(lineIdx, end)),
                                mt.newFqn()
                        ));
                    }
                    idx = end;
                }
            }
        }
        return edits;
    }

    private static Set<String> collectBodyIdentifiers(String bodyText) {
        Set<String> idents = new HashSet<>();
        if (bodyText == null || bodyText.isBlank()) {
            return idents;
        }
        String stripped = stripCommentsAndStrings(bodyText);
        Matcher m = IDENTIFIER_TOKEN.matcher(stripped);
        while (m.find()) {
            idents.add(m.group(1));
        }
        if (bodyText.contains("/**")) {
            Matcher jm = JAVADOC_COMMENT.matcher(bodyText);
            while (jm.find()) {
                Matcher rm = JAVADOC_REF.matcher(jm.group(1));
                while (rm.find()) {
                    String ref = rm.group(1);
                    if (ref != null && !ref.isEmpty()) {
                        idents.add(ref);
                        int dot = ref.lastIndexOf('.');
                        if (dot >= 0 && dot + 1 < ref.length()) {
                            idents.add(ref.substring(dot + 1));
                        }
                    }
                }
            }
        }
        return idents;
    }

    private static String stripCommentsAndStrings(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int n = source.length();
        int i = 0;
        while (i < n) {
            char c = source.charAt(i);
            char next = i + 1 < n ? source.charAt(i + 1) : '\0';
            if (c == '/' && next == '/') {
                while (i < n && source.charAt(i) != '\n') {
                    out.append(' ');
                    i++;
                }
                continue;
            }
            if (c == '/' && next == '*') {
                out.append("  ");
                i += 2;
                while (i < n) {
                    if (source.charAt(i) == '*' && i + 1 < n && source.charAt(i + 1) == '/') {
                        out.append("  ");
                        i += 2;
                        break;
                    }
                    out.append(source.charAt(i) == '\n' ? '\n' : ' ');
                    i++;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                char quote = c;
                out.append(' ');
                i++;
                while (i < n) {
                    if (source.charAt(i) == '\\' && i + 1 < n) {
                        out.append("  ");
                        i += 2;
                        continue;
                    }
                    if (source.charAt(i) == quote) {
                        out.append(' ');
                        i++;
                        break;
                    }
                    out.append(source.charAt(i) == '\n' ? '\n' : ' ');
                    i++;
                }
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static List<String> extractTopLevelTypeNames(URI fileUri, Path filePath, String source) {
        List<String> names = new ArrayList<>();
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler != null && source != null && !source.isBlank()) {
            try {
                JavaFileObject fileObj = new SimpleJavaFileObject(fileUri, JavaFileObject.Kind.SOURCE) {
                    @Override
                    public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                        return source;
                    }
                };
                JavacTask task = (JavacTask) compiler.getTask(null, null, d -> {}, List.of(), null, List.of(fileObj));
                for (CompilationUnitTree unit : task.parse()) {
                    for (Tree decl : unit.getTypeDecls()) {
                        if (decl instanceof ClassTree ct) {
                            String simple = ct.getSimpleName().toString();
                            if (!simple.isEmpty() && !simple.contains("<")) {
                                names.add(simple);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (names.isEmpty() && filePath != null && filePath.getFileName() != null) {
            String fn = filePath.getFileName().toString();
            if (fn.endsWith(".java") && !"package-info.java".equals(fn) && !"module-info.java".equals(fn)) {
                names.add(fn.substring(0, fn.length() - ".java".length()));
            }
        }
        return names;
    }
}
