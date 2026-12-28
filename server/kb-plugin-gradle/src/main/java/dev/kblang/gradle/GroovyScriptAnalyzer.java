package dev.kblang.gradle;

import dev.kblang.api.rpc.AnalyzeGroovyScriptParams;
import dev.kblang.api.rpc.AnalyzeGroovyScriptResult;
import dev.kblang.api.rpc.AnalyzeGroovyScriptResult.ScriptDiagnostic;
import dev.kblang.api.rpc.AnalyzeGroovyScriptResult.ScriptFoldingRange;
import dev.kblang.api.rpc.AnalyzeGroovyScriptResult.ScriptReference;
import dev.kblang.api.rpc.AnalyzeGroovyScriptResult.ScriptSymbol;
import groovy.lang.GroovyClassLoader;
import org.codehaus.groovy.ast.ASTNode;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.CodeVisitorSupport;
import org.codehaus.groovy.ast.MethodNode;
import org.codehaus.groovy.ast.ModuleNode;
import org.codehaus.groovy.ast.expr.ArgumentListExpression;
import org.codehaus.groovy.ast.expr.ClosureExpression;
import org.codehaus.groovy.ast.expr.ConstantExpression;
import org.codehaus.groovy.ast.expr.DeclarationExpression;
import org.codehaus.groovy.ast.expr.Expression;
import org.codehaus.groovy.ast.expr.MapEntryExpression;
import org.codehaus.groovy.ast.expr.MapExpression;
import org.codehaus.groovy.ast.expr.MethodCallExpression;
import org.codehaus.groovy.ast.expr.NamedArgumentListExpression;
import org.codehaus.groovy.ast.expr.PropertyExpression;
import org.codehaus.groovy.ast.expr.TupleExpression;
import org.codehaus.groovy.ast.expr.VariableExpression;
import org.codehaus.groovy.ast.stmt.BlockStatement;
import org.codehaus.groovy.ast.stmt.ExpressionStatement;
import org.codehaus.groovy.ast.stmt.Statement;
import org.codehaus.groovy.control.CompilationFailedException;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.codehaus.groovy.control.ErrorCollector;
import org.codehaus.groovy.control.MultipleCompilationErrorsException;
import org.codehaus.groovy.control.Phases;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.control.messages.Message;
import org.codehaus.groovy.control.messages.SyntaxErrorMessage;
import org.codehaus.groovy.syntax.SyntaxException;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-syntax Groovy AST analyzer for Gradle Groovy DSL scripts ({@code build.gradle},
 * {@code settings.gradle}, {@code *.gradle}) using Apache Groovy {@link Phases#CONVERSION}.
 *
 * <p>Never compiles to bytecode or executes script code.</p>
 */
final class GroovyScriptAnalyzer {

    private GroovyScriptAnalyzer() {
    }

    static AnalyzeGroovyScriptResult analyze(AnalyzeGroovyScriptParams params) {
        AnalyzeGroovyScriptResult result = new AnalyzeGroovyScriptResult();
        if (params == null || params.getContent() == null) {
            return result;
        }
        String scriptName = params.getUri() != null && !params.getUri().isBlank()
                ? params.getUri()
                : "build.gradle";
        String content = params.getContent();

        ParseOutcome primary = parseToAst(scriptName, content);
        result.getDiagnostics().addAll(primary.diagnostics);

        ModuleNode ast = primary.moduleNode;
        if (ast == null) {
            // Best-effort recovery for mid-typing completion and syntax errors on other lines:
            // 1) try blanking the cursor line alone,
            // 2) try blanking lines with unbalanced '(' / ')' or '[' / ']' (Groovy 4 often blames the enclosing '{'),
            // 3) try blanking reported error lines directly (capped at 8).
            if (params.getLine() != null) {
                String recovered = blankLine(content, params.getLine());
                if (recovered != null) {
                    ast = parseToAst(scriptName, recovered).moduleNode;
                }
            }
            if (ast == null) {
                Set<Integer> unbalanced = findUnbalancedBracketLines(content, 8);
                if (!unbalanced.isEmpty()) {
                    if (params.getLine() != null && unbalanced.size() < 8) {
                        unbalanced.add(params.getLine());
                    }
                    String recovered = blankLines(content, unbalanced);
                    if (recovered != null) {
                        ast = parseToAst(scriptName, recovered).moduleNode;
                    }
                }
            }
            if (ast == null && !primary.diagnostics.isEmpty()) {
                Set<Integer> linesToBlank = new LinkedHashSet<>();
                if (params.getLine() != null) {
                    linesToBlank.add(params.getLine());
                }
                for (ScriptDiagnostic diag : primary.diagnostics) {
                    if (linesToBlank.size() >= 8) {
                        break;
                    }
                    if (diag != null && diag.getStartLine() >= 0) {
                        linesToBlank.add(diag.getStartLine());
                    }
                }
                String recovered = blankLines(content, linesToBlank);
                if (recovered != null) {
                    ast = parseToAst(scriptName, recovered).moduleNode;
                }
            }
        }
        if (ast == null) {
            return result;
        }

        extractSymbols(ast, result.getSymbols());
        extractFoldingRanges(ast, result.getFoldingRanges());
        extractReferences(ast, result.getReferences());
        if (params.getLine() != null && params.getCharacter() != null) {
            result.setBlockPath(findBlockPath(ast, params.getLine() + 1, params.getCharacter() + 1));
        }
        return result;
    }

    private record ParseOutcome(ModuleNode moduleNode, List<ScriptDiagnostic> diagnostics) {
    }

    private static ParseOutcome parseToAst(String name, String content) {
        CompilerConfiguration config = new CompilerConfiguration();
        ErrorCollector collector = new ErrorCollector(config);
        List<ScriptDiagnostic> diagnostics = new ArrayList<>();
        try {
            SourceUnit unit = new SourceUnit(name, content, config, (GroovyClassLoader) null, collector);
            unit.parse();
            unit.completePhase();
            unit.convert();
            ModuleNode ast = unit.getAST();
            collectErrors(collector, diagnostics);
            return new ParseOutcome(ast, diagnostics);
        } catch (MultipleCompilationErrorsException e) {
            collectErrors(e.getErrorCollector(), diagnostics);
            return new ParseOutcome(null, diagnostics);
        } catch (CompilationFailedException e) {
            collectErrors(collector, diagnostics);
            if (diagnostics.isEmpty()) {
                diagnostics.add(new ScriptDiagnostic(0, 0, 0, 1, "error", e.getMessage()));
            }
            return new ParseOutcome(null, diagnostics);
        } catch (Throwable t) {
            collectErrors(collector, diagnostics);
            if (diagnostics.isEmpty()) {
                diagnostics.add(new ScriptDiagnostic(0, 0, 0, 1, "error",
                        t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
            }
            return new ParseOutcome(null, diagnostics);
        }
    }

    private static void collectErrors(ErrorCollector collector, List<ScriptDiagnostic> out) {
        if (collector == null || collector.getErrors() == null) {
            return;
        }
        for (Message msg : collector.getErrors()) {
            if (msg instanceof SyntaxErrorMessage sem) {
                SyntaxException cause = sem.getCause();
                int sl = Math.max(0, cause.getStartLine() - 1);
                int sc = Math.max(0, cause.getStartColumn() - 1);
                int el = Math.max(sl, cause.getEndLine() - 1);
                int ec = cause.getEndColumn() > 0 ? Math.max(0, cause.getEndColumn() - 1) : sc + 1;
                if (el == sl && ec <= sc) {
                    ec = sc + 1;
                }
                String text = cause.getOriginalMessage();
                if (text == null || text.isBlank()) {
                    text = cause.getMessage();
                }
                out.add(new ScriptDiagnostic(sl, sc, el, ec, "error", text));
            } else if (msg instanceof org.codehaus.groovy.control.messages.SimpleMessage sm) {
                String text = sm.getMessage();
                if (text != null && !text.isBlank()) {
                    out.add(new ScriptDiagnostic(0, 0, 0, 1, "error", text));
                }
            } else if (msg instanceof org.codehaus.groovy.control.messages.ExceptionMessage em) {
                Throwable cause = em.getCause();
                String text = cause != null && cause.getMessage() != null ? cause.getMessage() : String.valueOf(cause);
                out.add(new ScriptDiagnostic(0, 0, 0, 1, "error", text));
            }
        }
    }

    private static Set<Integer> findUnbalancedBracketLines(String content, int limit) {
        Set<Integer> result = new LinkedHashSet<>();
        String[] lines = content.split("\n", -1);
        for (int lineIdx = 0; lineIdx < lines.length && result.size() < limit; lineIdx++) {
            String line = lines[lineIdx];
            int parens = 0;
            int brackets = 0;
            boolean inSingle = false;
            boolean inDouble = false;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                char next = i + 1 < line.length() ? line.charAt(i + 1) : '\0';
                if (!inSingle && !inDouble && c == '/' && next == '/') {
                    break;
                }
                if (c == '\\' && (inSingle || inDouble)) {
                    i++;
                    continue;
                }
                if (!inDouble && c == '\'') {
                    inSingle = !inSingle;
                    continue;
                }
                if (!inSingle && c == '"') {
                    inDouble = !inDouble;
                    continue;
                }
                if (inSingle || inDouble) {
                    continue;
                }
                if (c == '(') parens++;
                else if (c == ')') parens--;
                else if (c == '[') brackets++;
                else if (c == ']') brackets--;
            }
            if (parens != 0 || brackets != 0) {
                result.add(lineIdx);
            }
        }
        return result;
    }

    private static String blankLine(String content, int zeroBasedLine) {
        return blankLines(content, Set.of(zeroBasedLine));
    }

    private static String blankLines(String content, Set<Integer> zeroBasedLines) {
        if (zeroBasedLines == null || zeroBasedLines.isEmpty()) {
            return null;
        }
        String[] lines = content.split("\n", -1);
        boolean modified = false;
        for (Integer zeroBasedLine : zeroBasedLines) {
            if (zeroBasedLine == null || zeroBasedLine < 0 || zeroBasedLine >= lines.length) {
                continue;
            }
            String orig = lines[zeroBasedLine];
            // Preserve opening/closing braces on the line if any, otherwise replace with spaces
            StringBuilder replacement = new StringBuilder(orig.length());
            for (int i = 0; i < orig.length(); i++) {
                char c = orig.charAt(i);
                replacement.append((c == '{' || c == '}') ? c : ' ');
            }
            lines[zeroBasedLine] = replacement.toString();
            modified = true;
        }
        return modified ? String.join("\n", lines) : null;
    }

    private static void extractSymbols(ModuleNode ast, List<ScriptSymbol> out) {
        BlockStatement block = ast.getStatementBlock();
        if (block != null) {
            for (Statement stmt : block.getStatements()) {
                ScriptSymbol sym = statementToSymbol(stmt);
                if (sym != null) {
                    out.add(sym);
                }
            }
        }
        for (MethodNode method : ast.getMethods()) {
            if (method.getLineNumber() > 0 && !method.isSynthetic()) {
                out.add(new ScriptSymbol(
                        method.getName(),
                        "def",
                        "function",
                        toZero(method.getLineNumber()),
                        toZero(method.getColumnNumber()),
                        toZero(method.getLastLineNumber()),
                        toZero(method.getLastColumnNumber())
                ));
            }
        }
        for (ClassNode cls : ast.getClasses()) {
            if (!cls.isScript() && cls.getLineNumber() > 0) {
                out.add(new ScriptSymbol(
                        cls.getNameWithoutPackage(),
                        cls.isInterface() ? "interface" : "class",
                        cls.isInterface() ? "interface" : "class",
                        toZero(cls.getLineNumber()),
                        toZero(cls.getColumnNumber()),
                        toZero(cls.getLastLineNumber()),
                        toZero(cls.getLastColumnNumber())
                ));
            }
        }
    }

    private static ScriptSymbol statementToSymbol(Statement stmt) {
        if (!(stmt instanceof ExpressionStatement es)) {
            return null;
        }
        Expression expr = es.getExpression();
        if (expr instanceof MethodCallExpression mce) {
            String blockName = extractBlockCallName(mce);
            if (blockName == null || mce.getLineNumber() <= 0) {
                return null;
            }
            ClosureExpression closure = findTrailingClosure(mce);
            String label = buildSymbolLabel(mce, blockName);
            String kind = closure != null ? "namespace" : "method";
            ScriptSymbol sym = new ScriptSymbol(
                    label,
                    closure != null ? "block" : "call",
                    kind,
                    toZero(mce.getLineNumber()),
                    toZero(mce.getColumnNumber()),
                    toZero(mce.getLastLineNumber()),
                    toZero(mce.getLastColumnNumber())
            );
            if (closure != null && closure.getCode() instanceof BlockStatement nested) {
                for (Statement childStmt : nested.getStatements()) {
                    ScriptSymbol child = statementToSymbol(childStmt);
                    if (child != null && "namespace".equals(child.getKind())) {
                        sym.getChildren().add(child);
                    }
                }
            }
            return sym;
        }
        if (expr instanceof DeclarationExpression decl && decl.getLeftExpression() instanceof VariableExpression ve) {
            return new ScriptSymbol(
                    ve.getName(),
                    "variable",
                    "variable",
                    toZero(decl.getLineNumber()),
                    toZero(decl.getColumnNumber()),
                    toZero(decl.getLastLineNumber()),
                    toZero(decl.getLastColumnNumber())
            );
        }
        return null;
    }

    private static String buildSymbolLabel(MethodCallExpression mce, String blockName) {
        String firstStrArg = firstStringArgument(mce);
        if (firstStrArg != null && ("register".equals(mce.getMethodAsString())
                || "named".equals(mce.getMethodAsString())
                || "create".equals(mce.getMethodAsString())
                || "task".equals(blockName)
                || "include".equals(blockName))) {
            return blockName + " '" + firstStrArg + "'";
        }
        return blockName;
    }

    private static void extractFoldingRanges(ModuleNode ast, List<ScriptFoldingRange> out) {
        Set<String> seen = new LinkedHashSet<>();
        CodeVisitorSupport visitor = new CodeVisitorSupport() {
            @Override
            public void visitClosureExpression(ClosureExpression expression) {
                addFold(expression, seen, out);
                super.visitClosureExpression(expression);
            }

            @Override
            public void visitBlockStatement(BlockStatement block) {
                addFold(block, seen, out);
                super.visitBlockStatement(block);
            }
        };
        if (ast.getStatementBlock() != null) {
            ast.getStatementBlock().visit(visitor);
        }
        for (MethodNode m : ast.getMethods()) {
            addFold(m, seen, out);
            if (m.getCode() != null) {
                m.getCode().visit(visitor);
            }
        }
        for (ClassNode c : ast.getClasses()) {
            if (!c.isScript()) {
                addFold(c, seen, out);
            }
        }
    }

    private static void addFold(ASTNode node, Set<String> seen, List<ScriptFoldingRange> out) {
        if (node == null || node.getLineNumber() <= 0 || node.getLastLineNumber() <= node.getLineNumber()) {
            return;
        }
        int start = node.getLineNumber() - 1;
        int end = node.getLastLineNumber() - 1;
        if (end > start && seen.add(start + ":" + end)) {
            out.add(new ScriptFoldingRange(start, end));
        }
    }

    private static void extractReferences(ModuleNode ast, List<ScriptReference> out) {
        CodeVisitorSupport visitor = new CodeVisitorSupport() {
            @Override
            public void visitMethodCallExpression(MethodCallExpression call) {
                String method = call.getMethodAsString();
                if ("project".equals(method) || "findProject".equals(method)) {
                    for (Expression arg : flattenArgs(call.getArguments())) {
                        if (arg instanceof ConstantExpression ce && ce.getValue() instanceof String s && !s.isBlank()) {
                            addRef("project", s, arg, out);
                        } else if (arg instanceof MapExpression mapExpr) {
                            for (MapEntryExpression entry : mapExpr.getMapEntryExpressions()) {
                                if (entry.getKeyExpression() instanceof ConstantExpression k
                                        && "path".equals(k.getValue())
                                        && entry.getValueExpression() instanceof ConstantExpression v
                                        && v.getValue() instanceof String s && !s.isBlank()) {
                                    addRef("project", s, entry.getValueExpression(), out);
                                }
                            }
                        }
                    }
                } else if ("include".equals(method)) {
                    for (Expression arg : flattenArgs(call.getArguments())) {
                        if (arg instanceof ConstantExpression ce && ce.getValue() instanceof String s && !s.isBlank()) {
                            addRef("include", s, arg, out);
                        }
                    }
                } else if ("includeBuild".equals(method)) {
                    for (Expression arg : flattenArgs(call.getArguments())) {
                        if (arg instanceof ConstantExpression ce && ce.getValue() instanceof String s && !s.isBlank()) {
                            addRef("includeBuild", s, arg, out);
                        }
                    }
                } else if ("apply".equals(method)) {
                    for (Expression arg : flattenArgs(call.getArguments())) {
                        if (arg instanceof MapExpression mapExpr) {
                            for (MapEntryExpression entry : mapExpr.getMapEntryExpressions()) {
                                if (entry.getKeyExpression() instanceof ConstantExpression k
                                        && "from".equals(k.getValue())
                                        && entry.getValueExpression() instanceof ConstantExpression v
                                        && v.getValue() instanceof String s && !s.isBlank()) {
                                    addRef("applyFrom", s, entry.getValueExpression(), out);
                                }
                            }
                        }
                    }
                }
                super.visitMethodCallExpression(call);
            }

            @Override
            public void visitPropertyExpression(PropertyExpression expr) {
                // Only record outermost `libs.xxx.yyy` chain (skip sub-chains)
                String chain = extractLibsChain(expr);
                if (chain != null) {
                    addRef("versionCatalog", chain, expr, out);
                    return; // do not descend into sub-PropertyExpressions of the same libs.* chain
                }
                super.visitPropertyExpression(expr);
            }
        };
        if (ast.getStatementBlock() != null) {
            ast.getStatementBlock().visit(visitor);
        }
        for (MethodNode m : ast.getMethods()) {
            if (m.getCode() != null) {
                m.getCode().visit(visitor);
            }
        }
    }

    private static String extractLibsChain(Expression expr) {
        Deque<String> parts = new ArrayDeque<>();
        Expression cur = expr;
        while (cur instanceof PropertyExpression pe) {
            String prop = pe.getPropertyAsString();
            if (prop == null) return null;
            parts.addFirst(prop);
            cur = pe.getObjectExpression();
        }
        if (cur instanceof VariableExpression ve && "libs".equals(ve.getName()) && !parts.isEmpty()) {
            return "libs." + String.join(".", parts);
        }
        return null;
    }

    private static void addRef(String kind, String target, ASTNode node, List<ScriptReference> out) {
        if (node.getLineNumber() <= 0) return;
        out.add(new ScriptReference(
                kind,
                target,
                toZero(node.getLineNumber()),
                toZero(node.getColumnNumber()),
                toZero(node.getLastLineNumber()),
                toZero(node.getLastColumnNumber())
        ));
    }

    private static List<String> findBlockPath(ModuleNode ast, int oneBasedLine, int oneBasedCol) {
        List<String> bestPath = new ArrayList<>();
        Deque<String> stack = new ArrayDeque<>();

        CodeVisitorSupport visitor = new CodeVisitorSupport() {
            @Override
            public void visitMethodCallExpression(MethodCallExpression call) {
                ClosureExpression closure = findTrailingClosure(call);
                String name = extractBlockCallName(call);
                if (closure != null && name != null && containsPosition(closure, oneBasedLine, oneBasedCol)) {
                    stack.addLast(name);
                    if (stack.size() > bestPath.size()) {
                        bestPath.clear();
                        bestPath.addAll(stack);
                    }
                    closure.visit(this);
                    stack.removeLast();
                    return;
                }
                super.visitMethodCallExpression(call);
            }
        };
        if (ast.getStatementBlock() != null) {
            ast.getStatementBlock().visit(visitor);
        }
        if (ast.getMethods() != null) {
            for (var method : ast.getMethods()) {
                if (method != null && method.getCode() != null) {
                    method.getCode().visit(visitor);
                }
            }
        }
        return bestPath;
    }

    private static boolean containsPosition(ASTNode node, int line, int col) {
        int sl = node.getLineNumber();
        int sc = node.getColumnNumber();
        int el = node.getLastLineNumber();
        int ec = node.getLastColumnNumber();
        if (sl <= 0 || el <= 0) return false;
        if (line < sl || line > el) return false;
        if (line == sl && col < sc) return false;
        if (line == el && ec > 0 && col > ec) return false;
        return true;
    }

    private static ClosureExpression findTrailingClosure(MethodCallExpression call) {
        List<Expression> args = flattenArgs(call.getArguments());
        if (args.isEmpty()) return null;
        Expression last = args.get(args.size() - 1);
        return last instanceof ClosureExpression ce ? ce : null;
    }

    private static String firstStringArgument(MethodCallExpression call) {
        for (Expression arg : flattenArgs(call.getArguments())) {
            if (arg instanceof ConstantExpression ce && ce.getValue() instanceof String s) {
                return s;
            }
        }
        return null;
    }

    private static List<Expression> flattenArgs(Expression argsExpr) {
        if (argsExpr instanceof ArgumentListExpression ale) {
            return ale.getExpressions();
        }
        if (argsExpr instanceof TupleExpression te) {
            return te.getExpressions();
        }
        if (argsExpr instanceof NamedArgumentListExpression nale) {
            return List.of(nale);
        }
        return argsExpr != null ? List.of(argsExpr) : List.of();
    }

    private static String extractBlockCallName(MethodCallExpression call) {
        String method = call.getMethodAsString();
        if (method == null || method.isBlank()) return null;
        Expression obj = call.getObjectExpression();
        if (obj instanceof VariableExpression ve && ("this".equals(ve.getName()) || "super".equals(ve.getName()))) {
            return method;
        }
        if (obj instanceof VariableExpression ve) {
            return ve.getName() + "." + method;
        }
        if (obj instanceof PropertyExpression pe) {
            String left = pe.getText();
            if (left != null && !left.isBlank() && left.length() < 40) {
                return left + "." + method;
            }
        }
        return method;
    }

    private static int toZero(int oneBased) {
        return Math.max(0, oneBased - 1);
    }

    private static final java.util.Map<String, String> RESOLVED_API_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Resolves a Gradle API or extension FQN to a {@code kb-jar://} URI strictly from the
     * explicit JAR entries in the owning project's {@code scriptClasspath}.
     */
    static String resolveGradleApiClass(String fqn, List<String> scriptClasspath) {
        if (fqn == null || fqn.isBlank() || scriptClasspath == null || scriptClasspath.isEmpty()) {
            return null;
        }
        String internalPath = fqn.trim().replace('.', '/') + ".class";
        Set<java.nio.file.Path> candidateJars = new LinkedHashSet<>();
        for (String raw : scriptClasspath) {
            if (raw == null || raw.isBlank()) continue;
            java.nio.file.Path p = java.nio.file.Path.of(raw).toAbsolutePath().normalize();
            if (java.nio.file.Files.isRegularFile(p) && raw.endsWith(".jar")) {
                candidateJars.add(p);
            }
        }
        return findEntryInJars(candidateJars, internalPath);
    }

    private static String findEntryInJars(Set<java.nio.file.Path> jars, String internalPath) {
        if (RESOLVED_API_CACHE.size() > 4096) {
            RESOLVED_API_CACHE.clear();
        }
        for (java.nio.file.Path jarPath : jars) {
            String cacheKey = jarPath + "!" + internalPath;
            String cached = RESOLVED_API_CACHE.get(cacheKey);
            if (cached != null) {
                if (!cached.isEmpty()) {
                    return cached;
                }
                continue;
            }
            boolean found = false;
            boolean readFailed = false;
            try (java.util.jar.JarFile jar = new java.util.jar.JarFile(jarPath.toFile())) {
                if (jar.getJarEntry(internalPath) != null) {
                    String rawPath = jarPath.toUri().getRawPath();
                    String uri = (rawPath.startsWith("/") ? "kb-jar://" : "kb-jar:///") + rawPath + "!/" + internalPath;
                    RESOLVED_API_CACHE.put(cacheKey, uri);
                    found = true;
                    return uri;
                }
            } catch (Exception e) {
                readFailed = true;
                System.err.println("[kb-gradle-server] Failed to inspect JAR " + jarPath + " for " + internalPath + ": " + e.getMessage());
            }
            if (!found && !readFailed) {
                RESOLVED_API_CACHE.put(cacheKey, "");
            }
        }
        return null;
    }
}
