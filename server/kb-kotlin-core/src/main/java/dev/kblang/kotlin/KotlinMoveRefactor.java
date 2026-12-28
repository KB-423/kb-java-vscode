package dev.kblang.kotlin;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.kotlin.k2.K2AnalysisFacade;
import org.eclipse.lsp4j.FileRename;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.RenameFilesParams;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.jetbrains.kotlin.psi.KtDeclaration;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtNamedDeclaration;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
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
 * Computes {@link WorkspaceEdit} for {@code workspace/willRenameFiles} when Kotlin ({@code .kt}) files,
 * Java ({@code .java}) files in mixed workspaces, or package directories are moved across packages:
 * <ul>
 *   <li>Updates each moved {@code .kt} file's {@code package} declaration to match its destination directory.</li>
 *   <li>Updates explicit, wildcard, and aliased imports, adds imports for previously same-package references,
 *       removes newly redundant same-package imports, and updates FQN references across all workspace
 *       {@code .kt} files.</li>
 * </ul>
 */
final class KotlinMoveRefactor {

    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", ".gradle", ".idea", ".vscode", "target", "build", "out", "node_modules"
    );

    private static final Pattern IMPORT_LINE = Pattern.compile(
            "^(\\s*import\\s+)([A-Za-z_][A-Za-z0-9_.*]*)(\\s+as\\s+[A-Za-z_][A-Za-z0-9_]*)?(\\s*;?\\s*(?://.*)?)$"
    );
    private static final Pattern PACKAGE_LINE = Pattern.compile(
            "^\\s*package\\s+([A-Za-z_][A-Za-z0-9_.]*)\\s*;?\\s*(?://.*)?$"
    );
    private static final Pattern JAVA_TOP_LEVEL_TYPE = Pattern.compile(
            "\\b(?:class|interface|enum|record|@interface)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b"
    );
    private static final Pattern IDENTIFIER_TOKEN = Pattern.compile("\\b([A-Za-z_][A-Za-z0-9_]*)\\b");

    private KotlinMoveRefactor() {
    }

    private record FileMovePair(Path oldPath, Path newPath, String rawOldUri, boolean isKotlin) {
    }

    private record MovedFileInfo(
            Path oldPath,
            Path newPath,
            String rawOldUri,
            String oldPkg,
            String newPkg,
            boolean isKotlin,
            List<String> topLevelNames
    ) {
    }

    private record MovedSymbol(
            Path oldPath,
            String oldPkg,
            String newPkg,
            String simpleName,
            String oldFqn,
            String newFqn
    ) {
    }

    static WorkspaceEdit computeWillRenameEdits(KotlinCompilerEngine engine, RenameFilesParams params) {
        if (engine == null || params == null || params.getFiles() == null || params.getFiles().isEmpty()) {
            return null;
        }

        List<FileMovePair> pairs = expandJvmMoves(params.getFiles());
        if (pairs.isEmpty()) {
            return null;
        }

        Map<Path, MovedFileInfo> movedFilesByOldPath = new LinkedHashMap<>();
        List<MovedSymbol> movedSymbols = new ArrayList<>();
        Map<String, MovedSymbol> movedByOldFqn = new LinkedHashMap<>();
        Map<String, List<MovedSymbol>> movedByOldPkg = new LinkedHashMap<>();

        for (FileMovePair pair : pairs) {
            URI oldUri = pair.oldPath().toUri();
            URI newUri = pair.newPath().toUri();
            String source = engine.getDocumentContent(oldUri);
            if (source == null) {
                continue;
            }
            String declaredPkg = KotlinCompilerEngine.extractPackageName(source);
            String inferredOldPkg = engine.inferPackageNameForFile(oldUri);
            String oldPkg = !declaredPkg.isEmpty() ? declaredPkg : inferredOldPkg;
            String newPkg = engine.inferPackageNameForFile(newUri);
            if (oldPkg.equals(newPkg)) {
                continue;
            }

            List<String> topLevelNames = pair.isKotlin()
                    ? extractKotlinTopLevelNames(pair.oldPath(), source)
                    : extractJavaTopLevelNames(pair.oldPath(), source);
            MovedFileInfo info = new MovedFileInfo(
                    pair.oldPath(), pair.newPath(), pair.rawOldUri(), oldPkg, newPkg, pair.isKotlin(), topLevelNames
            );
            movedFilesByOldPath.put(pair.oldPath(), info);

            for (String simpleName : topLevelNames) {
                String oldFqn = oldPkg.isEmpty() ? simpleName : (oldPkg + "." + simpleName);
                String newFqn = newPkg.isEmpty() ? simpleName : (newPkg + "." + simpleName);
                MovedSymbol ms = new MovedSymbol(pair.oldPath(), oldPkg, newPkg, simpleName, oldFqn, newFqn);
                movedSymbols.add(ms);
                movedByOldFqn.put(oldFqn, ms);
                movedByOldPkg.computeIfAbsent(oldPkg, k -> new ArrayList<>()).add(ms);
            }
        }

        if (movedFilesByOldPath.isEmpty()) {
            return null;
        }

        // Collect all workspace .kt files + sibling .kt files in affected directories
        Set<Path> candidateKtFiles = new LinkedHashSet<>();
        for (MovedFileInfo info : movedFilesByOldPath.values()) {
            if (info.isKotlin()) {
                candidateKtFiles.add(info.oldPath());
            }
        }
        candidateKtFiles.addAll(engine.collectAllKotlinSourceFiles());
        for (MovedFileInfo info : movedFilesByOldPath.values()) {
            Path parent = info.oldPath().getParent();
            if (parent != null && Files.isDirectory(parent)) {
                try (var stream = Files.list(parent)) {
                    stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".kt"))
                            .map(p -> p.toAbsolutePath().normalize())
                            .forEach(candidateKtFiles::add);
                } catch (IOException e) {
                    System.err.println("[kb-kotlin-server] KotlinMoveRefactor failed to list " + parent + ": " + e.getMessage());
                }
            }
        }

        // Identify symbols remaining in affected old packages (for moved .kt files that still reference them)
        Map<String, Set<String>> unmovedSymbolsByPkg = new HashMap<>();
        Set<String> affectedOldPkgs = movedByOldPkg.keySet();
        for (Path p : candidateKtFiles) {
            if (movedFilesByOldPath.containsKey(p)) {
                continue;
            }
            String src = engine.getDocumentContent(p.toUri());
            if (src == null) continue;
            String pkg = KotlinCompilerEngine.extractPackageName(src);
            if (pkg.isEmpty()) {
                pkg = engine.inferPackageNameForFile(p.toUri());
            }
            if (!pkg.isEmpty() && affectedOldPkgs.contains(pkg)) {
                unmovedSymbolsByPkg.computeIfAbsent(pkg, k -> new LinkedHashSet<>())
                        .addAll(extractKotlinTopLevelNames(p, src));
            }
        }

        Map<String, List<TextEdit>> changes = new LinkedHashMap<>();
        for (Path ktFile : candidateKtFiles) {
            MovedFileInfo selfMove = movedFilesByOldPath.get(ktFile);
            URI fileUri = ktFile.toUri();
            String source = engine.getDocumentContent(fileUri);
            if (source == null) continue;

            List<TextEdit> edits = computeEditsForKotlinFile(
                    source,
                    selfMove,
                    engine.inferPackageNameForFile(fileUri),
                    movedSymbols,
                    movedByOldFqn,
                    movedByOldPkg,
                    unmovedSymbolsByPkg
            );
            if (!edits.isEmpty()) {
                String uriKey = (selfMove != null && selfMove.rawOldUri() != null)
                        ? selfMove.rawOldUri()
                        : fileUri.toString();
                changes.put(uriKey, edits);
            }
        }

        return changes.isEmpty() ? null : new WorkspaceEdit(changes);
    }

    private static List<TextEdit> computeEditsForKotlinFile(
            String source,
            MovedFileInfo selfMove,
            String inferredPkg,
            List<MovedSymbol> movedSymbols,
            Map<String, MovedSymbol> movedByOldFqn,
            Map<String, List<MovedSymbol>> movedByOldPkg,
            Map<String, Set<String>> unmovedSymbolsByPkg
    ) {
        String[] lines = source.split("\n", -1);
        String lineSep = source.contains("\r\n") ? "\r\n" : "\n";

        String declaredPkg = KotlinCompilerEngine.extractPackageName(source);
        String currentOldPkg = !declaredPkg.isEmpty() ? declaredPkg : inferredPkg;
        String effectiveNewPkg = selfMove != null ? selfMove.newPkg() : currentOldPkg;

        int pkgLineIdx = -1;
        int firstImportLine = -1;
        int lastImportLine = -1;
        List<String> rewrittenImports = new ArrayList<>();
        Set<String> presentImportTargets = new LinkedHashSet<>();
        boolean importsChanged = false;

        for (int i = 0; i < lines.length; i++) {
            String raw = stripCr(lines[i]);
            if (pkgLineIdx < 0 && PACKAGE_LINE.matcher(raw).matches()) {
                pkgLineIdx = i;
                continue;
            }
            Matcher im = IMPORT_LINE.matcher(raw);
            if (im.matches()) {
                if (firstImportLine < 0) firstImportLine = i;
                lastImportLine = i;
                String prefix = im.group(1);
                String target = im.group(2);
                String alias = im.group(3) != null ? im.group(3) : "";
                String suffix = im.group(4) != null ? im.group(4) : "";

                String updatedTarget = rewriteImportTarget(target, movedByOldFqn);
                if (!updatedTarget.equals(target)) {
                    importsChanged = true;
                }
                // Drop newly redundant same-package non-aliased import
                if (alias.isEmpty() && !updatedTarget.endsWith(".*") && !effectiveNewPkg.isEmpty()) {
                    int lastDot = updatedTarget.lastIndexOf('.');
                    String impPkg = lastDot > 0 ? updatedTarget.substring(0, lastDot) : "";
                    if (impPkg.equals(effectiveNewPkg)) {
                        importsChanged = true;
                        continue;
                    }
                }
                if (presentImportTargets.add(updatedTarget + alias)) {
                    rewrittenImports.add(prefix + updatedTarget + alias + suffix);
                } else {
                    importsChanged = true;
                }
            }
        }

        // Collect identifiers used in the body (after imports)
        int bodyStartLine = Math.max(pkgLineIdx, lastImportLine) + 1;
        Set<String> bodyIdentifiers = collectBodyIdentifiers(lines, bodyStartLine);

        // Add imports for symbols that moved OUT of this file's package (when this file stays in oldPkg)
        if (selfMove == null) {
            List<MovedSymbol> movedOut = movedByOldPkg.get(currentOldPkg);
            if (movedOut != null) {
                for (MovedSymbol ms : movedOut) {
                    if (!ms.newPkg().isEmpty()
                            && !ms.newPkg().equals(effectiveNewPkg)
                            && bodyIdentifiers.contains(ms.simpleName())
                            && presentImportTargets.add(ms.newFqn())) {
                        rewrittenImports.add("import " + ms.newFqn());
                        importsChanged = true;
                    }
                }
            }
        } else {
            // Moved file: add imports for unmoved symbols left behind in its old package
            Set<String> leftBehind = unmovedSymbolsByPkg.get(selfMove.oldPkg());
            if (leftBehind != null && !selfMove.oldPkg().isEmpty()) {
                for (String symName : leftBehind) {
                    if (bodyIdentifiers.contains(symName)) {
                        String fqn = selfMove.oldPkg() + "." + symName;
                        if (presentImportTargets.add(fqn)) {
                            rewrittenImports.add("import " + fqn);
                            importsChanged = true;
                        }
                    }
                }
            }
        }

        List<TextEdit> edits = new ArrayList<>();

        // 1. Update package declaration for moved .kt file
        boolean pkgNeedsUpdate = selfMove != null && !selfMove.oldPkg().equals(selfMove.newPkg());
        if (pkgNeedsUpdate) {
            if (pkgLineIdx >= 0) {
                if (selfMove.newPkg().isEmpty()) {
                    int endLine = pkgLineIdx + 1 < lines.length ? pkgLineIdx + 1 : pkgLineIdx;
                    int endChar = pkgLineIdx + 1 < lines.length ? 0 : stripCr(lines[pkgLineIdx]).length();
                    edits.add(new TextEdit(new Range(new Position(pkgLineIdx, 0), new Position(endLine, endChar)), ""));
                } else {
                    edits.add(new TextEdit(
                            new Range(new Position(pkgLineIdx, 0), new Position(pkgLineIdx, stripCr(lines[pkgLineIdx]).length())),
                            "package " + selfMove.newPkg()
                    ));
                }
            } else if (!selfMove.newPkg().isEmpty()) {
                edits.add(new TextEdit(
                        new Range(new Position(0, 0), new Position(0, 0)),
                        "package " + selfMove.newPkg() + lineSep + lineSep
                ));
            }
        }

        // 2. Update or insert imports
        if (importsChanged) {
            if (firstImportLine >= 0) {
                String block = String.join(lineSep, rewrittenImports);
                if (rewrittenImports.isEmpty()) {
                    int endLine = lastImportLine + 1 < lines.length ? lastImportLine + 1 : lastImportLine;
                    int endChar = lastImportLine + 1 < lines.length ? 0 : stripCr(lines[lastImportLine]).length();
                    edits.add(new TextEdit(
                            new Range(new Position(firstImportLine, 0), new Position(endLine, endChar)),
                            ""
                    ));
                } else {
                    edits.add(new TextEdit(
                            new Range(new Position(firstImportLine, 0), new Position(lastImportLine, stripCr(lines[lastImportLine]).length())),
                            block
                    ));
                }
            } else if (!rewrittenImports.isEmpty()) {
                int insertLine = pkgLineIdx >= 0 ? pkgLineIdx + 1 : 0;
                String prefix = (pkgLineIdx >= 0 && (insertLine >= lines.length || !stripCr(lines[insertLine]).isBlank()))
                        ? lineSep : "";
                String block = prefix + String.join(lineSep, rewrittenImports) + lineSep;
                edits.add(new TextEdit(
                        new Range(new Position(insertLine, 0), new Position(insertLine, 0)),
                        block
                ));
            }
        }

        // 3. Rewrite fully-qualified references in the file body
        for (int i = bodyStartLine; i < lines.length; i++) {
            String raw = stripCr(lines[i]);
            String rewritten = raw;
            for (MovedSymbol ms : movedSymbols) {
                if (ms.oldPkg().isEmpty() || !rewritten.contains(ms.oldFqn())) {
                    continue;
                }
                String replacement = ms.newPkg().equals(effectiveNewPkg) ? ms.simpleName() : ms.newFqn();
                rewritten = rewritten.replaceAll(
                        "(?<![A-Za-z0-9_.])" + Pattern.quote(ms.oldFqn()) + "(?![A-Za-z0-9_])",
                        Matcher.quoteReplacement(replacement)
                );
            }
            if (!rewritten.equals(raw)) {
                edits.add(new TextEdit(
                        new Range(new Position(i, 0), new Position(i, raw.length())),
                        rewritten
                ));
            }
        }

        return edits;
    }

    private static String rewriteImportTarget(String target, Map<String, MovedSymbol> movedByOldFqn) {
        MovedSymbol exact = movedByOldFqn.get(target);
        if (exact != null) {
            return exact.newFqn();
        }
        // Handle nested class / member import (e.g. `old.pkg.Foo.Bar` or `old.pkg.Foo.*`)
        for (Map.Entry<String, MovedSymbol> entry : movedByOldFqn.entrySet()) {
            String oldFqn = entry.getKey();
            if (target.startsWith(oldFqn + ".")) {
                return entry.getValue().newFqn() + target.substring(oldFqn.length());
            }
        }
        return target;
    }

    private static Set<String> collectBodyIdentifiers(String[] lines, int startLine) {
        Set<String> ids = new HashSet<>();
        for (int i = Math.max(0, startLine); i < lines.length; i++) {
            String line = stripCr(lines[i]);
            int commentIdx = line.indexOf("//");
            if (commentIdx >= 0) {
                line = line.substring(0, commentIdx);
            }
            Matcher m = IDENTIFIER_TOKEN.matcher(line);
            while (m.find()) {
                ids.add(m.group(1));
            }
        }
        return ids;
    }

    private static List<String> extractKotlinTopLevelNames(Path path, String source) {
        List<String> names = new ArrayList<>();
        try {
            KtFile ktFile = K2AnalysisFacade.parseFile(path.getFileName().toString(), source);
            for (KtDeclaration decl : ktFile.getDeclarations()) {
                if (decl instanceof KtNamedDeclaration nd && nd.getName() != null && !nd.getName().isBlank()) {
                    names.add(nd.getName());
                }
            }
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] KotlinMoveRefactor PSI parse failed for " + path + ": " + e.getMessage());
        }
        return names;
    }

    private static List<String> extractJavaTopLevelNames(Path path, String source) {
        List<String> names = new ArrayList<>();
        String fileName = path.getFileName() != null ? path.getFileName().toString() : "";
        if (fileName.endsWith(".java")) {
            names.add(fileName.substring(0, fileName.length() - 5));
        }
        Matcher m = JAVA_TOP_LEVEL_TYPE.matcher(source);
        while (m.find()) {
            String n = m.group(1);
            if (!names.contains(n)) {
                names.add(n);
            }
        }
        return names;
    }

    private static List<FileMovePair> expandJvmMoves(List<FileRename> renames) {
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
            } catch (Exception e) {
                System.err.println("[kb-kotlin-server] Invalid willRenameFiles URI: " + e.getMessage());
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
                            String fn = file.getFileName().toString();
                            boolean isKt = fn.endsWith(".kt");
                            boolean isJava = fn.endsWith(".java");
                            if (isKt || isJava) {
                                Path normOld = file.toAbsolutePath().normalize();
                                if (seenOld.add(normOld)) {
                                    Path rel = oldPath.relativize(normOld);
                                    Path target = newPath.resolve(rel).toAbsolutePath().normalize();
                                    pairs.add(new FileMovePair(normOld, target, normOld.toUri().toString(), isKt));
                                }
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    });
                } catch (IOException e) {
                    System.err.println("[kb-kotlin-server] KotlinMoveRefactor walk failed for " + oldPath + ": " + e.getMessage());
                }
            } else {
                String fn = oldPath.getFileName().toString();
                boolean isKt = fn.endsWith(".kt") && newPath.getFileName().toString().endsWith(".kt");
                boolean isJava = fn.endsWith(".java") && newPath.getFileName().toString().endsWith(".java");
                if ((isKt || isJava) && seenOld.add(oldPath)) {
                    pairs.add(new FileMovePair(oldPath, newPath, rename.getOldUri(), isKt));
                }
            }
        }
        return pairs;
    }

    private static String stripCr(String line) {
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }
}
