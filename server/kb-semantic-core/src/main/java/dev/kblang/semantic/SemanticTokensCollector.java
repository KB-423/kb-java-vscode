package dev.kblang.semantic;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import org.eclipse.lsp4j.SemanticTokenModifiers;
import org.eclipse.lsp4j.SemanticTokenTypes;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensLegend;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * Collects LSP {@link SemanticTokens} from a {@code javac} {@link CompilationUnitTree}
 * so imported classes, annotations, interfaces, methods, fields, and parameters receive full semantic highlighting.
 */
public final class SemanticTokensCollector {

    public static final String TOKEN_TYPE_ANNOTATION = "annotation";

    public static final List<String> TOKEN_TYPES = List.of(
            SemanticTokenTypes.Namespace,     // 0
            SemanticTokenTypes.Class,         // 1
            SemanticTokenTypes.Interface,     // 2
            SemanticTokenTypes.Enum,          // 3
            SemanticTokenTypes.TypeParameter, // 4
            SemanticTokenTypes.Method,        // 5
            SemanticTokenTypes.Property,      // 6
            SemanticTokenTypes.Variable,      // 7
            SemanticTokenTypes.Parameter,     // 8
            SemanticTokenTypes.EnumMember,    // 9
            TOKEN_TYPE_ANNOTATION             // 10
    );

    public static final List<String> TOKEN_MODIFIERS = List.of(
            SemanticTokenModifiers.Declaration, // bit 0
            SemanticTokenModifiers.Static,      // bit 1
            SemanticTokenModifiers.Readonly,    // bit 2
            SemanticTokenModifiers.Deprecated   // bit 3
    );

    private static final int TYPE_NAMESPACE = 0;
    private static final int TYPE_CLASS = 1;
    private static final int TYPE_INTERFACE = 2;
    private static final int TYPE_ENUM = 3;
    private static final int TYPE_TYPE_PARAM = 4;
    private static final int TYPE_METHOD = 5;
    private static final int TYPE_PROPERTY = 6;
    private static final int TYPE_VARIABLE = 7;
    private static final int TYPE_PARAMETER = 8;
    private static final int TYPE_ENUM_MEMBER = 9;
    private static final int TYPE_ANNOTATION = 10;

    private static final int MOD_DECLARATION = 1 << 0;
    private static final int MOD_STATIC = 1 << 1;
    private static final int MOD_READONLY = 1 << 2;
    private static final int MOD_DEPRECATED = 1 << 3;

    private SemanticTokensCollector() {
    }

    public static SemanticTokensLegend legend() {
        return new SemanticTokensLegend(TOKEN_TYPES, TOKEN_MODIFIERS);
    }

    private record RawToken(int line, int col, int length, int type, int modifiers) {
    }

    public static SemanticTokens collect(CompilationUnitTree unit, Trees trees, String sourceText) {
        return collect(unit, trees, null, sourceText);
    }

    public static SemanticTokens collect(CompilationUnitTree unit, Trees trees, Elements elements, String sourceText) {
        SourcePositions positions = trees.getSourcePositions();
        LineMap lineMap = unit.getLineMap();
        List<RawToken> tokens = new ArrayList<>();

        new TreePathScanner<Void, Void>() {
            @Override
            public Void visitIdentifier(IdentifierTree node, Void unused) {
                long start = positions.getStartPosition(unit, node);
                String name = node.getName().toString();
                if (start >= 0 && !name.isEmpty() && !"<error>".equals(name)
                        && matchesIdentifierAt(sourceText, start, name)) {
                    TreePath path = getCurrentPath();
                    Tree parentLeaf = path.getParentPath() != null ? path.getParentPath().getLeaf() : null;
                    if (parentLeaf instanceof AnnotationTree) {
                        addToken(tokens, lineMap, start, name.length(), TYPE_ANNOTATION, 0);
                    } else if (isNewClassConstructorName(path)) {
                        addToken(tokens, lineMap, start, name.length(), TYPE_METHOD, 0);
                    } else {
                        Element el = trees.getElement(path);
                        if (el == null && elements != null && isInsideImport(path)) {
                            el = elements.getPackageElement(name);
                        }
                        if (el != null) {
                            int type = mapElementKind(el);
                            if (type >= 0) {
                                addToken(tokens, lineMap, start, name.length(), type, mapModifiers(el, false));
                            }
                        }
                    }
                }
                return super.visitIdentifier(node, unused);
            }

            @Override
            public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                String name = node.getIdentifier().toString();
                if (!name.isEmpty() && !"<error>".equals(name) && !"*".equals(name)) {
                    long exprEnd = positions.getEndPosition(unit, node.getExpression());
                    long nodeEnd = positions.getEndPosition(unit, node);
                    if (exprEnd >= 0 && nodeEnd >= exprEnd) {
                        long idx = findDeclarationNamePos(sourceText, exprEnd, nodeEnd, name);
                        if (idx >= exprEnd && idx + name.length() <= nodeEnd) {
                            TreePath path = getCurrentPath();
                            Tree parentLeaf = path.getParentPath() != null ? path.getParentPath().getLeaf() : null;
                            if (parentLeaf instanceof AnnotationTree) {
                                addToken(tokens, lineMap, idx, name.length(), TYPE_ANNOTATION, 0);
                            } else if (isNewClassConstructorName(path)) {
                                addToken(tokens, lineMap, idx, name.length(), TYPE_METHOD, 0);
                            } else {
                                Element el = resolveMemberSelectElement(trees, elements, path, node, parentLeaf);
                                if (el != null) {
                                    int type = mapElementKind(el);
                                    if (type >= 0) {
                                        addToken(tokens, lineMap, idx, name.length(), type, mapModifiers(el, false));
                                    }
                                }
                            }
                        }
                    }
                }
                return super.visitMemberSelect(node, unused);
            }

            @Override
            public Void visitMemberReference(MemberReferenceTree node, Void unused) {
                if (node.getMode() == MemberReferenceTree.ReferenceMode.INVOKE) {
                    String name = node.getName().toString();
                    if (!name.isEmpty() && !"<error>".equals(name) && !"<init>".equals(name)) {
                        long exprEnd = positions.getEndPosition(unit, node.getQualifierExpression());
                        long nodeEnd = positions.getEndPosition(unit, node);
                        if (exprEnd >= 0 && nodeEnd >= exprEnd) {
                            long idx = findDeclarationNamePos(sourceText, exprEnd, nodeEnd, name);
                            if (idx >= exprEnd && idx + name.length() <= nodeEnd) {
                                Element el = trees.getElement(getCurrentPath());
                                int mods = el != null ? mapModifiers(el, false) : 0;
                                addToken(tokens, lineMap, idx, name.length(), TYPE_METHOD, mods);
                            }
                        }
                    }
                }
                return super.visitMemberReference(node, unused);
            }

            @Override
            public Void visitClass(ClassTree node, Void unused) {
                String name = node.getSimpleName().toString();
                if (!name.isEmpty()) {
                    Element el = trees.getElement(getCurrentPath());
                    if (el != null) {
                        long start = positions.getStartPosition(unit, node);
                        long end = positions.getEndPosition(unit, node);
                        long searchFrom = advancePast(unit, positions, start, node.getModifiers());
                        long bodyStart = findDeclarationNamePos(sourceText, searchFrom, end, name);
                        if (bodyStart >= 0) {
                            addToken(tokens, lineMap, bodyStart, name.length(),
                                    mapElementKind(el), mapModifiers(el, true));
                        }
                    }
                }
                return super.visitClass(node, unused);
            }

            @Override
            public Void visitMethod(MethodTree node, Void unused) {
                String name = node.getName().toString();
                if (!"<init>".equals(name) && !name.isEmpty()) {
                    Element el = trees.getElement(getCurrentPath());
                    if (el != null) {
                        long start = positions.getStartPosition(unit, node);
                        long end = positions.getEndPosition(unit, node);
                        long searchFrom = advancePast(unit, positions, start, node.getModifiers());
                        for (Tree tp : node.getTypeParameters()) {
                            searchFrom = advancePast(unit, positions, searchFrom, tp);
                        }
                        searchFrom = advancePast(unit, positions, searchFrom, node.getReturnType());
                        long namePos = findDeclarationNamePos(sourceText, searchFrom, end, name);
                        if (namePos >= 0) {
                            addToken(tokens, lineMap, namePos, name.length(),
                                    TYPE_METHOD, mapModifiers(el, true));
                        }
                    }
                }
                return super.visitMethod(node, unused);
            }

            @Override
            public Void visitVariable(VariableTree node, Void unused) {
                String name = node.getName().toString();
                if (!name.isEmpty()) {
                    Element el = trees.getElement(getCurrentPath());
                    if (el != null) {
                        long start = positions.getStartPosition(unit, node);
                        long end = positions.getEndPosition(unit, node);
                        long searchFrom = advancePast(unit, positions, start, node.getModifiers());
                        searchFrom = advancePast(unit, positions, searchFrom, node.getType());
                        long namePos = findDeclarationNamePos(sourceText, searchFrom, end, name);
                        if (namePos >= 0) {
                            int type = mapElementKind(el);
                            if (type >= 0) {
                                addToken(tokens, lineMap, namePos, name.length(),
                                        type, mapModifiers(el, true));
                            }
                        }
                    }
                }
                return super.visitVariable(node, unused);
            }
        }.scan(unit, null);

        tokens.sort(Comparator.comparingInt(RawToken::line).thenComparingInt(RawToken::col));

        List<Integer> data = new ArrayList<>(tokens.size() * 5);
        int prevLine = 0;
        int prevCol = 0;
        for (RawToken t : tokens) {
            if (t.line == prevLine && t.col < prevCol) {
                continue; // skip overlapping duplicate
            }
            int deltaLine = t.line - prevLine;
            int deltaCol = deltaLine == 0 ? (t.col - prevCol) : t.col;
            data.add(deltaLine);
            data.add(deltaCol);
            data.add(t.length);
            data.add(t.type);
            data.add(t.modifiers);
            prevLine = t.line;
            prevCol = t.col;
        }
        return new SemanticTokens(data);
    }

    private static void addToken(
            List<RawToken> tokens,
            LineMap lineMap,
            long offset,
            int length,
            int type,
            int modifiers
    ) {
        if (offset < 0 || length <= 0) {
            return;
        }
        long line1 = lineMap.getLineNumber(offset);
        if (line1 <= 0) {
            return;
        }
        long lineStart = lineMap.getStartPosition(line1);
        int line = (int) (line1 - 1);
        int col = lineStart >= 0
                ? (int) Math.max(0, offset - lineStart)
                : (int) Math.max(0, lineMap.getColumnNumber(offset) - 1);
        tokens.add(new RawToken(line, col, length, type, modifiers));
    }

    private static boolean matchesIdentifierAt(String sourceText, long offset, String name) {
        if (offset < 0 || name == null || name.isEmpty()) {
            return false;
        }
        int start = (int) offset;
        int end = start + name.length();
        if (end > sourceText.length()) {
            return false;
        }
        if (!sourceText.regionMatches(start, name, 0, name.length())) {
            return false;
        }
        boolean leftOk = start == 0 || !Character.isJavaIdentifierPart(sourceText.charAt(start - 1));
        boolean rightOk = end >= sourceText.length() || !Character.isJavaIdentifierPart(sourceText.charAt(end));
        return leftOk && rightOk;
    }

    private static long advancePast(
            CompilationUnitTree unit,
            SourcePositions positions,
            long current,
            Tree child
    ) {
        if (child == null) {
            return current;
        }
        long childEnd = positions.getEndPosition(unit, child);
        return childEnd > current ? childEnd : current;
    }

    /**
     * Locates the declaration identifier {@code name} within {@code [declStart, declEnd)} while
     * skipping Java comments, string literals, text blocks, and character literals so annotation
     * arguments such as {@code @GetMapping("/areas/counties")} never match the method name {@code counties}.
     */
    private static long findDeclarationNamePos(String sourceText, long declStart, long declEnd, String name) {
        if (declStart < 0 || declStart >= sourceText.length() || name == null || name.isEmpty()) {
            return -1;
        }
        int from = (int) declStart;
        int limit = (declEnd > declStart)
                ? (int) Math.min(sourceText.length(), declEnd)
                : Math.min(sourceText.length(), from + 512);
        int nameLen = name.length();
        int i = from;
        while (i < limit) {
            char c = sourceText.charAt(i);
            // Line comment
            if (c == '/' && i + 1 < limit && sourceText.charAt(i + 1) == '/') {
                i += 2;
                while (i < limit && sourceText.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            // Block comment
            if (c == '/' && i + 1 < limit && sourceText.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < limit && !(sourceText.charAt(i) == '*' && sourceText.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(limit, i + 2);
                continue;
            }
            // Text block """..."""
            if (c == '"' && i + 2 < limit && sourceText.charAt(i + 1) == '"' && sourceText.charAt(i + 2) == '"') {
                i += 3;
                while (i < limit) {
                    if (sourceText.charAt(i) == '\\') {
                        i += 2;
                        continue;
                    }
                    if (sourceText.charAt(i) == '"' && i + 2 < limit
                            && sourceText.charAt(i + 1) == '"' && sourceText.charAt(i + 2) == '"') {
                        i += 3;
                        break;
                    }
                    i++;
                }
                continue;
            }
            // String literal "..."
            if (c == '"') {
                i++;
                while (i < limit) {
                    char sc = sourceText.charAt(i++);
                    if (sc == '\\' && i < limit) {
                        i++;
                    } else if (sc == '"' || sc == '\n') {
                        break;
                    }
                }
                continue;
            }
            // Character literal '...'
            if (c == '\'') {
                i++;
                while (i < limit) {
                    char sc = sourceText.charAt(i++);
                    if (sc == '\\' && i < limit) {
                        i++;
                    } else if (sc == '\'' || sc == '\n') {
                        break;
                    }
                }
                continue;
            }
            if (c == name.charAt(0) && i + nameLen <= limit && matchesIdentifierAt(sourceText, i, name)) {
                return i;
            }
            i++;
        }
        return -1;
    }

    private static int mapElementKind(Element el) {
        if (el == null) {
            return -1;
        }
        String simpleName = el.getSimpleName() != null ? el.getSimpleName().toString() : "";
        if ("<any?>".equals(simpleName) || "<error>".equals(simpleName)) {
            return -1;
        }
        if (el.getKind() == ElementKind.CLASS || el.getKind() == ElementKind.OTHER) {
            TypeMirror type = el.asType();
            if (type != null && type.getKind() == TypeKind.ERROR) {
                return -1;
            }
        }
        return switch (el.getKind()) {
            case PACKAGE, MODULE -> TYPE_NAMESPACE;
            case CLASS, RECORD -> TYPE_CLASS;
            case INTERFACE -> TYPE_INTERFACE;
            case ENUM -> TYPE_ENUM;
            case ANNOTATION_TYPE -> TYPE_ANNOTATION;
            case TYPE_PARAMETER -> TYPE_TYPE_PARAM;
            case METHOD, CONSTRUCTOR -> TYPE_METHOD;
            case FIELD, RECORD_COMPONENT -> TYPE_PROPERTY;
            case LOCAL_VARIABLE, EXCEPTION_PARAMETER, RESOURCE_VARIABLE, BINDING_VARIABLE -> TYPE_VARIABLE;
            case PARAMETER -> TYPE_PARAMETER;
            case ENUM_CONSTANT -> TYPE_ENUM_MEMBER;
            default -> -1;
        };
    }

    private static int mapModifiers(Element el, boolean isDeclaration) {
        int mods = isDeclaration ? MOD_DECLARATION : 0;
        Set<Modifier> elMods = el.getModifiers();
        if (elMods.contains(Modifier.STATIC)) {
            mods |= MOD_STATIC;
        }
        if (elMods.contains(Modifier.FINAL)) {
            mods |= MOD_READONLY;
        }
        return mods;
    }

    static Element resolveImportMemberElement(
            Trees trees,
            Elements elements,
            TreePath memberSelectPath,
            MemberSelectTree node,
            ImportTree importTree
    ) {
        if (importTree.isStatic()) {
            String memberName = node.getIdentifier().toString();
            if ("*".equals(memberName)) {
                return null;
            }
            Element ownerEl = trees.getElement(new TreePath(memberSelectPath, node.getExpression()));
            TypeElement owner = ownerEl instanceof TypeElement te
                    ? te
                    : (elements != null ? elements.getTypeElement(node.getExpression().toString()) : null);
            if (owner == null) {
                return null;
            }
            Iterable<? extends Element> candidates = elements != null
                    ? elements.getAllMembers(owner)
                    : owner.getEnclosedElements();
            Element best = null;
            int bestPriority = Integer.MAX_VALUE;
            for (Element candidate : candidates) {
                if (!memberName.equals(candidate.getSimpleName().toString())) {
                    continue;
                }
                boolean isStaticMember = candidate.getModifiers().contains(Modifier.STATIC)
                        || candidate.getKind() == ElementKind.ENUM_CONSTANT
                        || candidate instanceof TypeElement;
                if (!isStaticMember) {
                    continue;
                }
                int priority = switch (candidate.getKind()) {
                    case ENUM_CONSTANT -> 0;
                    case FIELD -> 1;
                    case ANNOTATION_TYPE, CLASS, INTERFACE, ENUM, RECORD -> 2;
                    case METHOD -> 3;
                    default -> 4;
                };
                if (priority < bestPriority) {
                    bestPriority = priority;
                    best = candidate;
                }
            }
            return best;
        }
        Element direct = trees.getElement(memberSelectPath);
        if (direct != null) {
            return direct;
        }
        if (elements != null) {
            TypeElement te = elements.getTypeElement(node.toString());
            if (te != null) {
                return te;
            }
        }
        return null;
    }

    private static Element resolveMemberSelectElement(
            Trees trees,
            Elements elements,
            TreePath path,
            MemberSelectTree node,
            Tree parentLeaf
    ) {
        if (parentLeaf instanceof ImportTree importTree) {
            return resolveImportMemberElement(trees, elements, path, node, importTree);
        }
        Element el = trees.getElement(path);
        if (el != null) {
            return el;
        }
        if (elements != null && isInsideImport(path)) {
            String qname = node.toString();
            TypeElement te = elements.getTypeElement(qname);
            if (te != null) {
                return te;
            }
            return elements.getPackageElement(qname);
        }
        return null;
    }

    private static boolean isNewClassConstructorName(TreePath path) {
        if (path == null || path.getParentPath() == null) {
            return false;
        }
        Tree leaf = path.getLeaf();
        Tree parentLeaf = path.getParentPath().getLeaf();
        if (parentLeaf instanceof NewClassTree nc && nc.getIdentifier() == leaf) {
            return true;
        }
        if (parentLeaf instanceof ParameterizedTypeTree ptt && ptt.getType() == leaf) {
            TreePath grandParent = path.getParentPath().getParentPath();
            return grandParent != null
                    && grandParent.getLeaf() instanceof NewClassTree nc
                    && nc.getIdentifier() == ptt;
        }
        return false;
    }

    private static boolean isInsideImport(TreePath path) {
        TreePath cur = path.getParentPath();
        while (cur != null) {
            if (cur.getLeaf() instanceof ImportTree) {
                return true;
            }
            cur = cur.getParentPath();
        }
        return false;
    }
}
