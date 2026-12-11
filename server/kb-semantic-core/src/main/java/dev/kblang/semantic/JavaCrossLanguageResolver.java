package dev.kblang.semantic;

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
 * Resolves JVM symbol keys and searches Java source files for cross-language references
 * and implementations in mixed Java/Kotlin workspaces.
 */
final class JavaCrossLanguageResolver {

    private static final Pattern PACKAGE_PATTERN = Pattern.compile("^\\s*package\\s+([\\w.]+)\\s*;");
    private static final Pattern IMPORT_PATTERN = Pattern.compile("^\\s*import\\s+(static\\s+)?([\\w.*]+)\\s*;");
    private static final Pattern TYPE_DECL_PATTERN = Pattern.compile(
            "\\b(?:class|interface|enum|record)\\s+([A-Za-z_$][\\w$]*)\\b"
    );
    private static final Pattern METHOD_DECL_PATTERN = Pattern.compile(
            "(?:public|protected|private|static|final|abstract|synchronized|default|native|\\s)+[\\w<>\\[\\],?\\s]+\\s+([A-Za-z_$][\\w$]*)\\s*\\("
    );

    private JavaCrossLanguageResolver() {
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
        FileHeader header = parseHeader(lines);

        // 1. Check if cursor is on a type declaration in this file
        Matcher typeMatcher = TYPE_DECL_PATTERN.matcher(line);
        while (typeMatcher.find()) {
            if (typeMatcher.start(1) == span[0] && ident.equals(typeMatcher.group(1))) {
                String fqn = header.packageName.isEmpty() ? ident : header.packageName + "." + ident;
                return Optional.of(new CrossLanguageSymbol(fqn, null));
            }
        }

        // 2. Check if cursor is on a qualified call/reference: Qualifier.ident
        if (span[0] > 0 && line.charAt(span[0] - 1) == '.') {
            String qualifier = extractQualifierBeforeDot(line, span[0] - 1);
            if (!qualifier.isEmpty()) {
                String resolvedOwner = resolveTypeFqn(qualifier, header);
                if (resolvedOwner != null) {
                    return Optional.of(new CrossLanguageSymbol(resolvedOwner, ident));
                }
            }
        }

        // 3. Check if cursor is on a method declaration in this file
        String enclosingType = findEnclosingTypeName(lines, pos.getLine());
        if (enclosingType != null && !enclosingType.equals(ident)) {
            Matcher methodMatcher = METHOD_DECL_PATTERN.matcher(line);
            if (methodMatcher.find() && methodMatcher.start(1) == span[0]) {
                String ownerFqn = header.packageName.isEmpty()
                        ? enclosingType
                        : header.packageName + "." + enclosingType;
                return Optional.of(new CrossLanguageSymbol(ownerFqn, ident));
            }
        }

        // 4. Static import hit
        String staticOwner = header.staticImports.get(ident);
        if (staticOwner != null) {
            return Optional.of(new CrossLanguageSymbol(staticOwner, ident));
        }

        // 5. Explicit type import hit
        String importedFqn = header.typeImports.get(ident);
        if (importedFqn != null) {
            return Optional.of(new CrossLanguageSymbol(importedFqn, null));
        }

        // 6. Fallback to enclosing type member or same-package type
        if (enclosingType != null && ident.equals(enclosingType)) {
            String fqn = header.packageName.isEmpty() ? ident : header.packageName + "." + ident;
            return Optional.of(new CrossLanguageSymbol(fqn, null));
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
        for (Path javaFile : collectJavaFiles(host)) {
            URI fileUri = javaFile.toUri().normalize();
            String text = readDocument(host, fileUri);
            if (text == null || !text.contains(targetToken)) {
                continue;
            }
            String[] lines = text.split("\n", -1);
            FileHeader header = parseHeader(lines);
            boolean referencesTargetType = isFileReferencingSymbol(text, header, symbolFqn, targetPkg, simpleType, memberName);
            if (!referencesTargetType) {
                continue;
            }

            Pattern tokenPattern = Pattern.compile("\\b" + Pattern.quote(targetToken) + "\\b");
            for (int lineIdx = 0; lineIdx < lines.length; lineIdx++) {
                String rawLine = lines[lineIdx];
                String trimmed = rawLine.trim();
                if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*") || trimmed.startsWith("package ")) {
                    continue;
                }
                if (trimmed.startsWith("import ")) {
                    // Only include exact matching import if type-only or static member import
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
                    if (!includeDeclaration && isDeclarationSite(rawLine, start, isTypeOnly)) {
                        continue;
                    }
                    if (isTypeOnly) {
                        results.add(new Location(fileUri.toString(),
                                new Range(new Position(lineIdx, start), new Position(lineIdx, end))));
                    } else {
                        // Match Type.member, static-imported member(, or method call/override
                        boolean qualified = start > 0 && rawLine.charAt(start - 1) == '.';
                        boolean staticImported = symbolFqn.equals(header.staticImports.get(memberName))
                                || header.staticWildcardImports.contains(symbolFqn);
                        boolean isCallOrDecl = end < rawLine.length() && rawLine.substring(end).stripLeading().startsWith("(");
                        if (qualified || (staticImported && isCallOrDecl)) {
                            results.add(new Location(fileUri.toString(),
                                    new Range(new Position(lineIdx, start), new Position(lineIdx, end))));
                        }
                    }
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
                "\\b(?:class|enum|record|interface)\\s+([A-Za-z_$][\\w$]*)[^\\{]*\\b(?:implements|extends)\\b[^\\{]*\\b"
                        + Pattern.quote(simpleType) + "\\b"
        );

        List<Location> results = new ArrayList<>();
        for (Path javaFile : collectJavaFiles(host)) {
            URI fileUri = javaFile.toUri().normalize();
            String text = readDocument(host, fileUri);
            if (text == null || !text.contains(simpleType)) {
                continue;
            }
            String[] lines = text.split("\n", -1);
            FileHeader header = parseHeader(lines);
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
                        Pattern methodPattern = Pattern.compile("\\b" + Pattern.quote(memberName) + "\\s*\\(");
                        for (int j = i + 1; j < lines.length; j++) {
                            String ml = lines[j];
                            if (ml.trim().startsWith("//") || ml.trim().startsWith("*")) continue;
                            Matcher mm = methodPattern.matcher(ml);
                            if (mm.find() && !ml.contains(";")) {
                                int nameStart = mm.start();
                                results.add(new Location(fileUri.toString(),
                                        new Range(new Position(j, nameStart), new Position(j, nameStart + memberName.length()))));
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
            FileHeader header,
            String symbolFqn,
            String targetPkg,
            String simpleType,
            String memberName
    ) {
        if (targetPkg.equals(header.packageName)) return true;
        if (symbolFqn.equals(header.typeImports.get(simpleType))) return true;
        if (header.wildcardImports.contains(targetPkg)) return true;
        if (memberName != null && symbolFqn.equals(header.staticImports.get(memberName))) return true;
        if (header.staticWildcardImports.contains(symbolFqn)) return true;
        return text.contains(symbolFqn);
    }

    private static List<Path> collectJavaFiles(HostServices host) {
        Set<Path> files = new LinkedHashSet<>();
        for (WorkspaceContext ws : host.workspaces()) {
            if (ws.getModules() == null) continue;
            for (ModuleInfo mod : ws.getModules()) {
                addRoots(files, mod.getSourceRoots());
                addRoots(files, mod.getTestSourceRoots());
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
                        .filter(p -> p.getFileName().toString().endsWith(".java"))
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

    private static FileHeader parseHeader(String[] lines) {
        FileHeader h = new FileHeader();
        for (String line : lines) {
            Matcher pm = PACKAGE_PATTERN.matcher(line);
            if (pm.find()) {
                h.packageName = pm.group(1);
                continue;
            }
            Matcher im = IMPORT_PATTERN.matcher(line);
            if (im.find()) {
                boolean isStatic = im.group(1) != null;
                String target = im.group(2);
                if (isStatic) {
                    if (target.endsWith(".*")) {
                        h.staticWildcardImports.add(target.substring(0, target.length() - 2));
                    } else {
                        int dot = target.lastIndexOf('.');
                        if (dot > 0) {
                            h.staticImports.put(target.substring(dot + 1), target.substring(0, dot));
                        }
                    }
                } else {
                    if (target.endsWith(".*")) {
                        h.wildcardImports.add(target.substring(0, target.length() - 2));
                    } else {
                        int dot = target.lastIndexOf('.');
                        if (dot > 0) {
                            h.typeImports.put(target.substring(dot + 1), target);
                        }
                    }
                }
            }
        }
        return h;
    }

    private static String resolveTypeFqn(String qualifier, FileHeader header) {
        if (qualifier.contains(".")) {
            return qualifier;
        }
        String imported = header.typeImports.get(qualifier);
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

    private static String findEnclosingTypeName(String[] lines, int lineIdx) {
        for (int i = lineIdx; i >= 0; i--) {
            Matcher m = TYPE_DECL_PATTERN.matcher(lines[i]);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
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
        Matcher m = METHOD_DECL_PATTERN.matcher(line);
        return m.find() && m.start(1) == start;
    }

    private static final class FileHeader {
        String packageName = "";
        final Map<String, String> typeImports = new HashMap<>();
        final Set<String> wildcardImports = new LinkedHashSet<>();
        final Map<String, String> staticImports = new HashMap<>();
        final Set<String> staticWildcardImports = new LinkedHashSet<>();
    }
}
