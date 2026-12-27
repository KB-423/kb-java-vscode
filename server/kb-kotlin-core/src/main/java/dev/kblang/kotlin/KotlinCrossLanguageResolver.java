package dev.kblang.kotlin;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.CrossLanguageSymbol;
import dev.kblang.api.plugin.HostServices;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Resolves JVM symbol keys and searches Kotlin source files for cross-language references
 * and implementations in mixed Java/Kotlin workspaces.
 */
final class KotlinCrossLanguageResolver {

    private static final Pattern PACKAGE_PATTERN = Pattern.compile("^\\s*package\\s+([\\w.]+)");
    private static final Pattern IMPORT_PATTERN = Pattern.compile("^\\s*import\\s+([\\w.*]+)(?:\\s+as\\s+(\\w+))?");
    private static final Pattern TYPE_DECL_PATTERN = Pattern.compile(
            "\\b(?:class|interface|object)\\s+([A-Za-z_][\\w]*)\\b"
    );
    private static final Pattern FUN_DECL_PATTERN = Pattern.compile(
            "\\bfun\\s+(?:<[^>]+>\\s+)?(?:[\\w.?<>]+\\.)?([A-Za-z_][\\w]*)\\s*\\("
    );
    private static final Pattern PROP_DECL_PATTERN = Pattern.compile(
            "\\b(?:val|var)\\s+([A-Za-z_][\\w]*)\\b"
    );

    private KotlinCrossLanguageResolver() {
    }

    static Optional<CrossLanguageSymbol> resolveSymbolKey(HostServices host, URI uri, Position pos) {
        if (host == null || uri == null || pos == null) {
            return Optional.empty();
        }
        String text = readDocument(host, uri);
        if (text == null || text.isEmpty()) {
            return Optional.empty();
        }
        String[] lines = text.split("\n", -1);
        if (pos.getLine() < 0 || pos.getLine() >= lines.length) {
            return Optional.empty();
        }
        String line = lines[pos.getLine()];
        int[] span = identifierSpan(line, pos.getCharacter());
        if (span == null) {
            return Optional.empty();
        }
        String ident = line.substring(span[0], span[1]);
        KtHeader header = parseHeader(lines);

        // 1. Type declaration in this file
        Matcher typeMatcher = TYPE_DECL_PATTERN.matcher(line);
        while (typeMatcher.find()) {
            if (typeMatcher.start(1) == span[0] && ident.equals(typeMatcher.group(1))) {
                String fqn = header.packageName.isEmpty() ? ident : header.packageName + "." + ident;
                return Optional.of(new CrossLanguageSymbol(fqn, null));
            }
        }

        // 2. Function declaration in this file (member or top-level *Kt facade)
        Matcher funMatcher = FUN_DECL_PATTERN.matcher(line);
        if (funMatcher.find() && funMatcher.start(1) == span[0]) {
            String owner = findEnclosingTypeIfIndented(lines, pos.getLine());
            if (owner != null) {
                String ownerFqn = header.packageName.isEmpty() ? owner : header.packageName + "." + owner;
                return Optional.of(new CrossLanguageSymbol(ownerFqn, ident));
            }
            String facade = fileFacadeFqn(uri, header.packageName);
            if (!facade.isEmpty()) {
                return Optional.of(new CrossLanguageSymbol(facade, ident));
            }
        }

        // 2b. Property declaration in this file
        Matcher propMatcher = PROP_DECL_PATTERN.matcher(line);
        if (propMatcher.find() && propMatcher.start(1) == span[0]) {
            String owner = findEnclosingTypeIfIndented(lines, pos.getLine());
            if (owner != null) {
                String ownerFqn = header.packageName.isEmpty() ? owner : header.packageName + "." + owner;
                return Optional.of(new CrossLanguageSymbol(ownerFqn, ident));
            }
            String facade = fileFacadeFqn(uri, header.packageName);
            if (!facade.isEmpty()) {
                return Optional.of(new CrossLanguageSymbol(facade, ident));
            }
        }

        // 3. Qualified reference: Qualifier.ident
        if (span[0] > 0 && line.charAt(span[0] - 1) == '.') {
            String qualifier = extractQualifierBeforeDot(line, span[0] - 1);
            if (!qualifier.isEmpty()) {
                String resolvedOwner = resolveTypeFqn(qualifier, header);
                if (resolvedOwner != null) {
                    return Optional.of(new CrossLanguageSymbol(resolvedOwner, ident));
                }
            }
        }

        // 4. Direct import hit (could be type `demo.core.CoreUtil` or Java static `demo.mixed.JavaMathHelper.clamp`)
        String imported = header.imports.get(ident);
        if (imported != null) {
            int lastDot = imported.lastIndexOf('.');
            if (lastDot > 0) {
                String parent = imported.substring(0, lastDot);
                int parentDot = parent.lastIndexOf('.');
                String parentSimple = parentDot >= 0 ? parent.substring(parentDot + 1) : parent;
                if (!parentSimple.isEmpty() && Character.isUpperCase(parentSimple.charAt(0))) {
                    // Static member import from a class, e.g. demo.mixed.JavaMathHelper.clamp
                    return Optional.of(new CrossLanguageSymbol(parent, ident));
                }
            }
            return Optional.of(new CrossLanguageSymbol(imported, null));
        }

        // 5. Same-package unqualified type fallback
        if (!ident.isEmpty() && Character.isUpperCase(ident.charAt(0)) && !header.packageName.isEmpty()) {
            return Optional.of(new CrossLanguageSymbol(header.packageName + "." + ident, null));
        }

        return Optional.empty();
    }

    static List<Location> findReferences(
            HostServices host,
            String symbolFqn,
            String memberName,
            boolean includeDeclaration
    ) {
        if (host == null || symbolFqn == null || symbolFqn.isBlank()) {
            return List.of();
        }
        CrossLanguageSymbol sym = new CrossLanguageSymbol(symbolFqn, memberName);
        String simpleType = sym.simpleTypeName();
        String targetPkg = sym.packageName();
        boolean isTypeOnly = sym.isTypeOnly();
        String targetToken = isTypeOnly ? simpleType : memberName;

        List<Location> results = new ArrayList<>();
        for (Path ktFile : collectKotlinFiles(host)) {
            URI fileUri = ktFile.toUri().normalize();
            String text = readDocument(host, fileUri);
            if (text == null || !text.contains(targetToken)) {
                continue;
            }
            String[] lines = text.split("\n", -1);
            KtHeader header = parseHeader(lines);
            boolean directStaticImport = !isTypeOnly
                    && (symbolFqn + "." + memberName).equals(header.imports.get(memberName));
            boolean referencesTargetType = isFileReferencingSymbol(text, header, symbolFqn, targetPkg, simpleType, memberName);
            if (!referencesTargetType && !directStaticImport) {
                continue;
            }

            Pattern tokenPattern = Pattern.compile("\\b" + Pattern.quote(targetToken) + "\\b");
            boolean inBlockComment = false;
            for (int lineIdx = 0; lineIdx < lines.length; lineIdx++) {
                String rawLine = lines[lineIdx];
                String trimmed = rawLine.trim();
                if (inBlockComment) {
                    int endIdx = rawLine.indexOf("*/");
                    if (endIdx < 0) {
                        continue;
                    }
                    inBlockComment = false;
                    rawLine = " ".repeat(endIdx + 2) + rawLine.substring(endIdx + 2);
                    trimmed = rawLine.trim();
                }
                if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("package ")) {
                    continue;
                }
                if (trimmed.startsWith("/*")) {
                    int endIdx = rawLine.indexOf("*/", rawLine.indexOf("/*") + 2);
                    if (endIdx < 0) {
                        inBlockComment = true;
                        continue;
                    }
                    rawLine = " ".repeat(endIdx + 2) + rawLine.substring(endIdx + 2);
                    trimmed = rawLine.trim();
                }
                if (trimmed.startsWith("import ")) {
                    if (isTypeOnly && rawLine.contains(symbolFqn)) {
                        int idx = rawLine.lastIndexOf(simpleType);
                        if (idx >= 0) {
                            results.add(new Location(fileUri.toString(),
                                    new Range(new Position(lineIdx, idx), new Position(lineIdx, idx + simpleType.length()))));
                        }
                    } else if (!isTypeOnly && rawLine.contains(symbolFqn + "." + memberName)) {
                        int idx = rawLine.lastIndexOf(memberName);
                        if (idx >= 0) {
                            results.add(new Location(fileUri.toString(),
                                    new Range(new Position(lineIdx, idx), new Position(lineIdx, idx + memberName.length()))));
                        }
                    }
                    continue;
                }

                Matcher m = tokenPattern.matcher(rawLine);
                while (m.find()) {
                    int start = m.start();
                    int end = m.end();
                    if (isInsideStringOrComment(rawLine, start)) {
                        continue;
                    }
                    boolean isDecl = isDeclarationSite(rawLine, start, isTypeOnly);
                    if (!includeDeclaration && isDecl) {
                        continue;
                    }
                    if (isTypeOnly) {
                        results.add(new Location(fileUri.toString(),
                                new Range(new Position(lineIdx, start), new Position(lineIdx, end))));
                    } else {
                        boolean qualified = start > 0 && rawLine.charAt(start - 1) == '.';
                        boolean isCall = end < rawLine.length() && rawLine.substring(end).stripLeading().startsWith("(");
                        if (qualified || (directStaticImport && isCall) || (includeDeclaration && isDecl)) {
                            results.add(new Location(fileUri.toString(),
                                    new Range(new Position(lineIdx, start), new Position(lineIdx, end))));
                        }
                    }
                }
                int openBlock = lines[lineIdx].lastIndexOf("/*");
                int closeBlock = lines[lineIdx].lastIndexOf("*/");
                if (openBlock > closeBlock && !isInsideStringOrComment(lines[lineIdx], openBlock)) {
                    inBlockComment = true;
                }
            }
        }
        return results;
    }

    static List<Location> findImplementations(HostServices host, String symbolFqn, String memberName) {
        if (host == null || symbolFqn == null || symbolFqn.isBlank()) {
            return List.of();
        }
        CrossLanguageSymbol sym = new CrossLanguageSymbol(symbolFqn, memberName);
        String simpleType = sym.simpleTypeName();
        String targetPkg = sym.packageName();
        Pattern implPattern = Pattern.compile(
                "\\b(?:class|object|interface)\\s+([A-Za-z_][\\w]*)[^\\{]*:[^\\{]*\\b"
                        + Pattern.quote(simpleType) + "\\b"
        );

        List<Location> results = new ArrayList<>();
        for (Path ktFile : collectKotlinFiles(host)) {
            URI fileUri = ktFile.toUri().normalize();
            String text = readDocument(host, fileUri);
            if (text == null || !text.contains(simpleType)) {
                continue;
            }
            String[] lines = text.split("\n", -1);
            KtHeader header = parseHeader(lines);
            if (!isFileReferencingSymbol(text, header, symbolFqn, targetPkg, simpleType, null)) {
                continue;
            }

            for (int i = 0; i < lines.length; i++) {
                Matcher m = implPattern.matcher(lines[i]);
                if (m.find()) {
                    if (sym.isTypeOnly()) {
                        results.add(new Location(fileUri.toString(),
                                new Range(new Position(i, m.start(1)), new Position(i, m.end(1)))));
                    } else {
                        Pattern overridePattern = Pattern.compile("\\boverride\\s+fun\\s+" + Pattern.quote(memberName) + "\\b");
                        int braceDepth = 0;
                        boolean seenOpenBrace = false;
                        for (int c = 0; c < lines[i].length(); c++) {
                            char ch = lines[i].charAt(c);
                            if (ch == '{') {
                                braceDepth++;
                                seenOpenBrace = true;
                            } else if (ch == '}') {
                                braceDepth--;
                            }
                        }
                        if (seenOpenBrace && braceDepth <= 0) {
                            continue;
                        }
                        for (int j = i + 1; j < lines.length; j++) {
                            String ml = lines[j];
                            Matcher om = overridePattern.matcher(ml);
                            if (om.find()) {
                                int nameStart = ml.indexOf(memberName, om.start());
                                if (nameStart >= 0) {
                                    results.add(new Location(fileUri.toString(),
                                            new Range(new Position(j, nameStart), new Position(j, nameStart + memberName.length()))));
                                    break;
                                }
                            }
                            for (int c = 0; c < ml.length(); c++) {
                                char ch = ml.charAt(c);
                                if (ch == '{') {
                                    braceDepth++;
                                    seenOpenBrace = true;
                                } else if (ch == '}') {
                                    braceDepth--;
                                }
                            }
                            if (seenOpenBrace && braceDepth <= 0) {
                                break;
                            }
                        }
                    }
                }
            }
        }
        return results;
    }

    private static boolean isFileReferencingSymbol(
            String text,
            KtHeader header,
            String symbolFqn,
            String targetPkg,
            String simpleType,
            String memberName
    ) {
        if (targetPkg.equals(header.packageName)) return true;
        if (symbolFqn.equals(header.imports.get(simpleType))) return true;
        if (header.wildcardImports.contains(targetPkg)) return true;
        if (memberName != null && (symbolFqn + "." + memberName).equals(header.imports.get(memberName))) return true;
        if (header.wildcardImports.contains(symbolFqn)) return true;
        return text.contains(symbolFqn);
    }

    private static List<Path> collectKotlinFiles(HostServices host) {
        Set<Path> files = new LinkedHashSet<>();
        for (WorkspaceContext ws : host.workspaces()) {
            if (ws.getModules() == null) continue;
            for (ModuleInfo mod : ws.getModules()) {
                addRoots(files, mod.getSourceRoots());
                addRoots(files, mod.getGeneratedSourceRoots());
                addRoots(files, mod.getTestSourceRoots());
                addRoots(files, mod.getTestGeneratedSourceRoots());
            }
        }
        return new ArrayList<>(files);
    }

    private static void addRoots(Set<Path> out, List<String> roots) {
        if (roots == null) return;
        for (String r : roots) {
            Path dir = Path.of(r);
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> s = Files.walk(dir)) {
                s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".kt"))
                        .forEach(p -> out.add(p.toAbsolutePath().normalize()));
            } catch (Exception ignored) {
            }
        }
    }

    private static String readDocument(HostServices host, URI uri) {
        Optional<String> open = host.documents().getOpenContent(uri);
        if (open.isPresent()) {
            return open.get();
        }
        try {
            Path p = Path.of(uri);
            if (Files.isRegularFile(p)) {
                return Files.readString(p, StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static KtHeader parseHeader(String[] lines) {
        KtHeader h = new KtHeader();
        for (String line : lines) {
            Matcher pm = PACKAGE_PATTERN.matcher(line);
            if (pm.find()) {
                h.packageName = pm.group(1);
                continue;
            }
            Matcher im = IMPORT_PATTERN.matcher(line);
            if (im.find()) {
                String target = im.group(1);
                String alias = im.group(2);
                if (target.endsWith(".*")) {
                    h.wildcardImports.add(target.substring(0, target.length() - 2));
                } else {
                    int dot = target.lastIndexOf('.');
                    String simple = alias != null ? alias : (dot >= 0 ? target.substring(dot + 1) : target);
                    h.imports.put(simple, target);
                }
            }
        }
        return h;
    }

    private static String fileFacadeFqn(URI uri, String packageName) {
        try {
            String fileName = Path.of(uri).getFileName().toString();
            if (!fileName.endsWith(".kt")) return "";
            String base = fileName.substring(0, fileName.length() - 3);
            if (base.isEmpty()) return "";
            String facadeSimple = Character.toUpperCase(base.charAt(0)) + base.substring(1) + "Kt";
            return packageName.isEmpty() ? facadeSimple : packageName + "." + facadeSimple;
        } catch (Exception e) {
            return "";
        }
    }

    private static String findEnclosingTypeIfIndented(String[] lines, int lineIdx) {
        String current = lines[lineIdx];
        if (!current.startsWith(" ") && !current.startsWith("\t")) {
            return null;
        }
        for (int i = lineIdx - 1; i >= 0; i--) {
            Matcher m = TYPE_DECL_PATTERN.matcher(lines[i]);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    private static String resolveTypeFqn(String qualifier, KtHeader header) {
        if (qualifier.contains(".")) {
            return qualifier;
        }
        String imported = header.imports.get(qualifier);
        if (imported != null) {
            return imported;
        }
        if (Character.isUpperCase(qualifier.charAt(0))) {
            return header.packageName.isEmpty() ? qualifier : header.packageName + "." + qualifier;
        }
        return null;
    }

    private static String extractQualifierBeforeDot(String line, int dotIdx) {
        int i = dotIdx - 1;
        while (i >= 0 && (Character.isJavaIdentifierPart(line.charAt(i)) || line.charAt(i) == '.')) {
            i--;
        }
        return line.substring(i + 1, dotIdx);
    }

    private static int[] identifierSpan(String line, int col) {
        if (line.isEmpty()) return null;
        int idx = Math.min(Math.max(col, 0), line.length() - 1);
        if (!Character.isJavaIdentifierPart(line.charAt(idx))) {
            if (idx > 0 && Character.isJavaIdentifierPart(line.charAt(idx - 1))) {
                idx--;
            } else {
                return null;
            }
        }
        int start = idx;
        while (start > 0 && Character.isJavaIdentifierPart(line.charAt(start - 1))) {
            start--;
        }
        int end = idx + 1;
        while (end < line.length() && Character.isJavaIdentifierPart(line.charAt(end))) {
            end++;
        }
        return new int[]{start, end};
    }

    private static boolean isInsideStringOrComment(String line, int index) {
        int slComment = line.indexOf("//");
        if (slComment >= 0 && slComment < index) return true;
        boolean inStr = false;
        for (int i = 0; i < index; i++) {
            char c = line.charAt(i);
            if (c == '\\' && inStr) {
                i++;
                continue;
            }
            if (c == '"') inStr = !inStr;
        }
        return inStr;
    }

    private static boolean isDeclarationSite(String line, int start, boolean isTypeOnly) {
        if (isTypeOnly) {
            Matcher m = TYPE_DECL_PATTERN.matcher(line);
            while (m.find()) {
                if (m.start(1) == start) return true;
            }
            return false;
        }
        Matcher fm = FUN_DECL_PATTERN.matcher(line);
        if (fm.find() && fm.start(1) == start) return true;
        Matcher pm = PROP_DECL_PATTERN.matcher(line);
        return pm.find() && pm.start(1) == start;
    }

    private static final class KtHeader {
        String packageName = "";
        final Map<String, String> imports = new HashMap<>();
        final Set<String> wildcardImports = new LinkedHashSet<>();
    }
}
