package dev.kblang.semantic;

import com.microsoft.java.debug.core.IEvaluatableBreakpoint;
import com.microsoft.java.debug.core.adapter.IEvaluationProvider;
import com.sun.jdi.ArrayReference;
import com.sun.jdi.ArrayType;
import com.sun.jdi.BooleanValue;
import com.sun.jdi.ByteValue;
import com.sun.jdi.CharValue;
import com.sun.jdi.ClassLoaderReference;
import com.sun.jdi.ClassNotLoadedException;
import com.sun.jdi.ClassType;
import com.sun.jdi.DoubleValue;
import com.sun.jdi.Field;
import com.sun.jdi.FloatValue;
import com.sun.jdi.IntegerValue;
import com.sun.jdi.InterfaceType;
import com.sun.jdi.InvocationException;
import com.sun.jdi.LocalVariable;
import com.sun.jdi.LongValue;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.PrimitiveType;
import com.sun.jdi.PrimitiveValue;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.ShortValue;
import com.sun.jdi.StackFrame;
import com.sun.jdi.StringReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Type;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import com.sun.source.tree.ArrayAccessTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.CompoundAssignmentTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.InstanceOfTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewArrayTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.tree.UnaryTree;
import com.sun.source.util.JavacTask;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JDI-backed {@link IEvaluationProvider} for Debug Console, Watch, Hover,
 * Conditional Breakpoints, Logpoints, and object {@code toString()} / method invocation.
 * Parses Java expressions with the in-process {@code javac} parser and evaluates the AST directly against JDI.
 */
final class KbJdiEvaluationProvider implements IEvaluationProvider {

    private static final int INVOKE_OPTIONS = ObjectReference.INVOKE_SINGLE_THREADED;
    private final ConcurrentHashMap<Long, AtomicInteger> evaluatingThreads = new ConcurrentHashMap<>();

    private static final Map<String, String> JAVA_LANG_SHORT_NAMES = Map.ofEntries(
            Map.entry("Object", "java.lang.Object"),
            Map.entry("String", "java.lang.String"),
            Map.entry("StringBuilder", "java.lang.StringBuilder"),
            Map.entry("StringBuffer", "java.lang.StringBuffer"),
            Map.entry("CharSequence", "java.lang.CharSequence"),
            Map.entry("Boolean", "java.lang.Boolean"),
            Map.entry("Byte", "java.lang.Byte"),
            Map.entry("Short", "java.lang.Short"),
            Map.entry("Character", "java.lang.Character"),
            Map.entry("Integer", "java.lang.Integer"),
            Map.entry("Long", "java.lang.Long"),
            Map.entry("Float", "java.lang.Float"),
            Map.entry("Double", "java.lang.Double"),
            Map.entry("Number", "java.lang.Number"),
            Map.entry("Math", "java.lang.Math"),
            Map.entry("StrictMath", "java.lang.StrictMath"),
            Map.entry("System", "java.lang.System"),
            Map.entry("Runtime", "java.lang.Runtime"),
            Map.entry("Thread", "java.lang.Thread"),
            Map.entry("Class", "java.lang.Class"),
            Map.entry("Throwable", "java.lang.Throwable"),
            Map.entry("Exception", "java.lang.Exception"),
            Map.entry("RuntimeException", "java.lang.RuntimeException"),
            Map.entry("Error", "java.lang.Error"),
            Map.entry("Enum", "java.lang.Enum"),
            Map.entry("Arrays", "java.util.Arrays"),
            Map.entry("Collections", "java.util.Collections"),
            Map.entry("Objects", "java.util.Objects"),
            Map.entry("List", "java.util.List"),
            Map.entry("Map", "java.util.Map"),
            Map.entry("Set", "java.util.Set"),
            Map.entry("ArrayList", "java.util.ArrayList"),
            Map.entry("HashMap", "java.util.HashMap"),
            Map.entry("HashSet", "java.util.HashSet"),
            Map.entry("Optional", "java.util.Optional")
    );

    @Override
    public boolean isInEvaluation(ThreadReference thread) {
        if (thread == null) {
            return false;
        }
        AtomicInteger count = evaluatingThreads.get(thread.uniqueID());
        return count != null && count.get() > 0;
    }

    @Override
    public void clearState(ThreadReference thread) {
        if (thread != null) {
            evaluatingThreads.remove(thread.uniqueID());
        }
    }

    private void enterEvaluation(long threadId) {
        evaluatingThreads.computeIfAbsent(threadId, k -> new AtomicInteger()).incrementAndGet();
    }

    private void exitEvaluation(long threadId) {
        evaluatingThreads.computeIfPresent(threadId, (k, v) -> v.decrementAndGet() <= 0 ? null : v);
    }

    @Override
    public CompletableFuture<Value> evaluate(String expression, ThreadReference thread, int depth) {
        if (thread == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Thread is null"));
        }
        long threadId = thread.uniqueID();
        enterEvaluation(threadId);
        try {
            StackFrame frame = thread.frame(depth);
            EvalContext ctx = new EvalContext(thread.virtualMachine(), thread, depth, frame.thisObject(),
                    frame.location().declaringType());
            Value result = evaluateExpression(expression, ctx);
            return CompletableFuture.completedFuture(result);
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(unwrapThrowable(t));
        } finally {
            exitEvaluation(threadId);
        }
    }

    @Override
    public CompletableFuture<Value> evaluate(String expression, ObjectReference thisContext, ThreadReference thread) {
        if (thread == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Thread is null"));
        }
        long threadId = thread.uniqueID();
        enterEvaluation(threadId);
        try {
            ReferenceType declaringType = thisContext != null ? thisContext.referenceType() : null;
            EvalContext ctx = new EvalContext(thread.virtualMachine(), thread, -1, thisContext, declaringType);
            Value result = evaluateExpression(expression, ctx);
            return CompletableFuture.completedFuture(result);
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(unwrapThrowable(t));
        } finally {
            exitEvaluation(threadId);
        }
    }

    @Override
    public CompletableFuture<Value> evaluateForBreakpoint(IEvaluatableBreakpoint breakpoint, ThreadReference thread) {
        if (breakpoint == null || thread == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Breakpoint or thread is null"));
        }
        long threadId = thread.uniqueID();
        enterEvaluation(threadId);
        try {
            StackFrame frame = thread.frame(0);
            EvalContext ctx = new EvalContext(thread.virtualMachine(), thread, 0, frame.thisObject(),
                    frame.location().declaringType());
            if (breakpoint.containsLogpointExpression()
                    && breakpoint.getLogMessage() != null && !breakpoint.getLogMessage().isBlank()) {
                String rendered = evaluateLogMessage(breakpoint.getLogMessage(), ctx);
                return CompletableFuture.completedFuture(ctx.vm.mirrorOf(rendered));
            }
            if (breakpoint.containsConditionalExpression()
                    && breakpoint.getCondition() != null && !breakpoint.getCondition().isBlank()) {
                Value condVal = evaluateExpression(breakpoint.getCondition(), ctx);
                boolean boolResult = toBoolean(condVal, ctx);
                return CompletableFuture.completedFuture(ctx.vm.mirrorOf(boolResult));
            }
            return CompletableFuture.completedFuture(ctx.vm.mirrorOf(true));
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(unwrapThrowable(t));
        } finally {
            exitEvaluation(threadId);
        }
    }

    @Override
    public CompletableFuture<Value> invokeMethod(
            ObjectReference thisContext,
            String methodName,
            String methodSignature,
            Value[] args,
            ThreadReference thread,
            boolean invokeSuper
    ) {
        if (thisContext == null || thread == null || methodName == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid invokeMethod arguments"));
        }
        long threadId = thread.uniqueID();
        enterEvaluation(threadId);
        try {
            ReferenceType targetType = thisContext.referenceType();
            if (invokeSuper && targetType instanceof ClassType ct && ct.superclass() != null) {
                targetType = ct.superclass();
            }
            List<Value> argList = args != null ? Arrays.asList(args) : List.of();
            Method method = null;
            if (methodSignature != null && !methodSignature.isBlank()) {
                List<Method> exact = targetType.methodsByName(methodName, methodSignature);
                if (!exact.isEmpty()) {
                    method = exact.get(0);
                }
            }
            EvalContext ctx = new EvalContext(thread.virtualMachine(), thread, -1, thisContext, targetType);
            if (method == null) {
                ResolvedMethod resolved = resolveBestMethod(targetType, methodName, argList, false, invokeSuper, ctx);
                if (resolved == null) {
                    throw new IllegalArgumentException(
                            "Method not found: " + targetType.name() + "." + methodName
                                    + (methodSignature != null ? methodSignature : ""));
                }
                method = resolved.method;
                argList = resolved.coercedArgs;
            }
            int options = invokeSuper
                    ? (INVOKE_OPTIONS | ObjectReference.INVOKE_NONVIRTUAL)
                    : INVOKE_OPTIONS;
            Value result = thisContext.invokeMethod(thread, method, argList, options);
            return CompletableFuture.completedFuture(result);
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(unwrapThrowable(t));
        } finally {
            exitEvaluation(threadId);
        }
    }

    /**
     * Evaluates an expression synchronously within the given frame (also used by {@link KbDebugCompletionsProvider}).
     */
    Value evaluateSync(String expression, StackFrame frame) throws Exception {
        ThreadReference thread = frame.thread();
        long threadId = thread.uniqueID();
        int depth = findFrameDepth(thread, frame);
        enterEvaluation(threadId);
        try {
            EvalContext ctx = new EvalContext(thread.virtualMachine(), thread, depth, frame.thisObject(),
                    frame.location().declaringType());
            return evaluateExpression(expression, ctx);
        } finally {
            exitEvaluation(threadId);
        }
    }

    ReferenceType resolveTypeSync(String name, StackFrame frame) {
        ThreadReference thread = frame.thread();
        long threadId = thread.uniqueID();
        int depth = findFrameDepth(thread, frame);
        enterEvaluation(threadId);
        try {
            EvalContext ctx = new EvalContext(thread.virtualMachine(), thread, depth, frame.thisObject(),
                    frame.location().declaringType());
            return resolveReferenceType(name, ctx);
        } finally {
            exitEvaluation(threadId);
        }
    }

    private static int findFrameDepth(ThreadReference thread, StackFrame frame) {
        try {
            List<StackFrame> frames = thread.frames();
            for (int i = 0; i < frames.size(); i++) {
                if (frames.get(i).equals(frame)) {
                    return i;
                }
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    // -------------------------------------------------------------------------
    // Parsing & top-level evaluation
    // -------------------------------------------------------------------------

    private String evaluateLogMessage(String template, EvalContext ctx) throws Exception {
        StringBuilder out = new StringBuilder();
        int len = template.length();
        int i = 0;
        while (i < len) {
            char c = template.charAt(i);
            if (c == '\\' && i + 1 < len && (template.charAt(i + 1) == '{' || template.charAt(i + 1) == '}')) {
                out.append(template.charAt(i + 1));
                i += 2;
                continue;
            }
            if (c == '{') {
                int depth = 1;
                int j = i + 1;
                boolean inStr = false;
                boolean inChar = false;
                while (j < len && depth > 0) {
                    char ch = template.charAt(j);
                    if (inStr) {
                        if (ch == '\\' && j + 1 < len) {
                            j += 2;
                            continue;
                        }
                        if (ch == '"') inStr = false;
                    } else if (inChar) {
                        if (ch == '\\' && j + 1 < len) {
                            j += 2;
                            continue;
                        }
                        if (ch == '\'') inChar = false;
                    } else {
                        if (ch == '"') inStr = true;
                        else if (ch == '\'') inChar = true;
                        else if (ch == '{') depth++;
                        else if (ch == '}') depth--;
                    }
                    j++;
                }
                if (depth == 0) {
                    String innerExpr = template.substring(i + 1, j - 1).trim();
                    Value val = evaluateExpression(innerExpr, ctx);
                    out.append(stringifyValue(val, ctx));
                    i = j;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private Value evaluateExpression(String rawExpression, EvalContext ctx) throws Exception {
        if (rawExpression == null || rawExpression.isBlank()) {
            throw new IllegalArgumentException("Empty expression cannot be evaluated.");
        }
        String trimmed = rawExpression.trim();
        // Strip optional trailing semicolon for convenience in Debug Console
        while (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Empty expression cannot be evaluated.");
        }

        ExpressionTree exprTree = parseAsExpression(trimmed);
        return evalTree(exprTree, ctx);
    }

    private static ExpressionTree parseAsExpression(String expr) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("System Java compiler is unavailable");
        }
        // Try parsing as a return expression first (newlines guard against trailing // comments)
        ExpressionTree parsed = tryParseWrapped(compiler,
                "class __KbEval__ { Object __eval__() { return (\n" + expr + "\n); } }", true);
        if (parsed != null) {
            return parsed;
        }
        // Fallback: parse as an expression statement (handles assignments, void calls, etc.)
        parsed = tryParseWrapped(compiler,
                "class __KbEval__ { void __eval__() {\n" + expr + "\n; } }", false);
        if (parsed != null) {
            return parsed;
        }
        throw new IllegalArgumentException("Cannot parse expression: " + expr);
    }

    private static ExpressionTree tryParseWrapped(JavaCompiler compiler, String source, boolean expectReturn) {
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        JavaFileObject file = new SimpleJavaFileObject(URI.create("string:///__KbEval__.java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        JavacTask task = (JavacTask) compiler.getTask(null, null, diags, List.of(), null, List.of(file));
        try {
            Iterable<? extends CompilationUnitTree> units = task.parse();
            for (Diagnostic<?> d : diags.getDiagnostics()) {
                if (d.getKind() == Diagnostic.Kind.ERROR) {
                    return null;
                }
            }
            for (CompilationUnitTree unit : units) {
                for (Tree td : unit.getTypeDecls()) {
                    if (td instanceof ClassTree ct) {
                        for (Tree member : ct.getMembers()) {
                            if (member instanceof MethodTree mt && mt.getBody() != null
                                    && !mt.getBody().getStatements().isEmpty()) {
                                StatementTree stmt = mt.getBody().getStatements().get(0);
                                if (expectReturn && stmt instanceof ReturnTree rt) {
                                    ExpressionTree e = rt.getExpression();
                                    return (e instanceof ParenthesizedTree pt) ? pt.getExpression() : e;
                                }
                                if (!expectReturn && stmt instanceof ExpressionStatementTree est) {
                                    return est.getExpression();
                                }
                            }
                        }
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // AST Evaluator
    // -------------------------------------------------------------------------

    private Value evalTree(ExpressionTree tree, EvalContext ctx) throws Exception {
        if (tree instanceof ParenthesizedTree pt) {
            return evalTree(pt.getExpression(), ctx);
        }
        if (tree instanceof LiteralTree lt) {
            return evalLiteral(lt, ctx);
        }
        if (tree instanceof IdentifierTree id) {
            return evalIdentifier(id.getName().toString(), ctx);
        }
        if (tree instanceof MemberSelectTree ms) {
            return evalMemberSelect(ms, ctx);
        }
        if (tree instanceof ArrayAccessTree aa) {
            return evalArrayAccess(aa, ctx);
        }
        if (tree instanceof MethodInvocationTree mi) {
            return evalMethodInvocation(mi, ctx);
        }
        if (tree instanceof NewClassTree nc) {
            return evalNewClass(nc, ctx);
        }
        if (tree instanceof NewArrayTree na) {
            return evalNewArray(na, ctx);
        }
        if (tree instanceof UnaryTree ut) {
            return evalUnary(ut, ctx);
        }
        if (tree instanceof BinaryTree bt) {
            return evalBinary(bt, ctx);
        }
        if (tree instanceof ConditionalExpressionTree ct) {
            boolean cond = toBoolean(evalTree(ct.getCondition(), ctx), ctx);
            return cond ? evalTree(ct.getTrueExpression(), ctx) : evalTree(ct.getFalseExpression(), ctx);
        }
        if (tree instanceof TypeCastTree cast) {
            Value v = evalTree(cast.getExpression(), ctx);
            return evalCast(cast.getType().toString(), v, ctx);
        }
        if (tree instanceof InstanceOfTree iof) {
            Value v = evalTree(iof.getExpression(), ctx);
            return ctx.vm.mirrorOf(evalInstanceOf(v, iof.getType().toString(), ctx));
        }
        if (tree instanceof AssignmentTree at) {
            Value rhs = evalTree(at.getExpression(), ctx);
            return assignTarget(at.getVariable(), rhs, ctx);
        }
        if (tree instanceof CompoundAssignmentTree cat) {
            Value current = evalTree(cat.getVariable(), ctx);
            Value rhs = evalTree(cat.getExpression(), ctx);
            Value computed = evalBinaryKind(compoundToBinary(cat.getKind()), current, rhs, ctx);
            return assignTarget(cat.getVariable(), computed, ctx);
        }
        throw new UnsupportedOperationException("Unsupported expression kind: " + tree.getKind());
    }

    private Value evalLiteral(LiteralTree lt, EvalContext ctx) {
        Object val = lt.getValue();
        if (val == null) {
            return null;
        }
        if (val instanceof Boolean b) return ctx.vm.mirrorOf(b);
        if (val instanceof Integer i) return ctx.vm.mirrorOf(i);
        if (val instanceof Long l) return ctx.vm.mirrorOf(l);
        if (val instanceof Float f) return ctx.vm.mirrorOf(f);
        if (val instanceof Double d) return ctx.vm.mirrorOf(d);
        if (val instanceof Character c) return ctx.vm.mirrorOf(c);
        if (val instanceof Byte b) return ctx.vm.mirrorOf(b);
        if (val instanceof Short s) return ctx.vm.mirrorOf(s);
        if (val instanceof String s) return ctx.vm.mirrorOf(s);
        throw new UnsupportedOperationException("Unsupported literal type: " + val.getClass().getName());
    }

    private Value evalIdentifier(String name, EvalContext ctx) throws Exception {
        if ("this".equals(name)) {
            if (ctx.thisObject == null) {
                throw new IllegalStateException("'this' is not available in a static context");
            }
            return ctx.thisObject;
        }
        if ("super".equals(name)) {
            if (ctx.thisObject == null) {
                throw new IllegalStateException("'super' is not available in a static context");
            }
            return ctx.thisObject;
        }
        // 1. Local variable in current stack frame (re-fetched because prior invokeMethod invalidates old StackFrame)
        StackFrame frame = ctx.currentFrame();
        if (frame != null) {
            try {
                LocalVariable lv = frame.visibleVariableByName(name);
                if (lv != null) {
                    return frame.getValue(lv);
                }
            } catch (Exception ignored) {
                // AbsentInformationException when compiled without -g
            }
        }
        // 2. Instance field on 'this'
        if (ctx.thisObject != null) {
            Field f = findField(ctx.thisObject.referenceType(), name);
            if (f != null) {
                return f.isStatic() ? f.declaringType().getValue(f) : ctx.thisObject.getValue(f);
            }
        }
        // 3. Static field on declaring type
        if (ctx.declaringType != null) {
            Field f = findField(ctx.declaringType, name);
            if (f != null && f.isStatic()) {
                return f.declaringType().getValue(f);
            }
        }
        throw new IllegalArgumentException("Cannot resolve symbol: " + name);
    }

    private Value evalMemberSelect(MemberSelectTree ms, EvalContext ctx) throws Exception {
        String member = ms.getIdentifier().toString();
        // Class literal: Foo.class / int.class / String[].class
        if ("class".equals(member)) {
            String typeName = stripGenerics(ms.getExpression().toString());
            Value primClass = resolvePrimitiveClassObject(typeName, ctx);
            if (primClass != null) {
                return primClass;
            }
            ReferenceType rt = resolveReferenceType(typeName, ctx);
            if (rt != null) {
                return rt.classObject();
            }
            throw new IllegalArgumentException("Cannot resolve class literal: " + typeName + ".class");
        }

        // Try evaluating expression as a value first; only fall back to static type name if expression looks like a type
        Value receiver = null;
        boolean resolvedAsValue = false;
        IllegalArgumentException valueError = null;
        try {
            receiver = evalTree(ms.getExpression(), ctx);
            resolvedAsValue = true;
        } catch (IllegalArgumentException e) {
            if (!isPotentialTypeNameExpression(ms.getExpression())) {
                throw e;
            }
            valueError = e;
        }

        if (resolvedAsValue) {
            if (receiver == null) {
                throw new NullPointerException("Cannot access field '" + member + "' on null");
            }
            if (receiver instanceof ArrayReference arr && "length".equals(member)) {
                return ctx.vm.mirrorOf(arr.length());
            }
            if (receiver instanceof ObjectReference obj) {
                Field f = findField(obj.referenceType(), member);
                if (f != null) {
                    return f.isStatic() ? f.declaringType().getValue(f) : obj.getValue(f);
                }
                throw new IllegalArgumentException(
                        "Field '" + member + "' not found on " + obj.referenceType().name());
            }
            throw new IllegalArgumentException("Cannot access member '" + member + "' on primitive value");
        }

        ReferenceType staticType = resolveReferenceType(stripGenerics(ms.getExpression().toString()), ctx);
        if (staticType != null) {
            Field f = findField(staticType, member);
            if (f != null && f.isStatic()) {
                return f.declaringType().getValue(f);
            }
            throw new IllegalArgumentException("Static field '" + member + "' not found on " + staticType.name());
        }
        throw valueError != null ? valueError : new IllegalArgumentException("Cannot resolve expression: " + ms);
    }

    private Value evalArrayAccess(ArrayAccessTree aa, EvalContext ctx) throws Exception {
        Value arrVal = evalTree(aa.getExpression(), ctx);
        if (arrVal == null) {
            throw new NullPointerException("Cannot index into null array");
        }
        if (!(arrVal instanceof ArrayReference arr)) {
            throw new IllegalArgumentException("Expression is not an array: " + aa.getExpression());
        }
        int idx = toInt(evalTree(aa.getIndex(), ctx), ctx);
        if (idx < 0 || idx >= arr.length()) {
            throw new ArrayIndexOutOfBoundsException("Index " + idx + " out of bounds for length " + arr.length());
        }
        return arr.getValue(idx);
    }

    private Value evalMethodInvocation(MethodInvocationTree mi, EvalContext ctx) throws Exception {
        List<Value> args = new ArrayList<>(mi.getArguments().size());
        for (ExpressionTree argTree : mi.getArguments()) {
            args.add(evalTree(argTree, ctx));
        }

        ExpressionTree select = mi.getMethodSelect();
        if (select instanceof IdentifierTree id) {
            String methodName = id.getName().toString();
            // 1. Instance method on 'this'
            if (ctx.thisObject != null) {
                ResolvedMethod rm = resolveBestMethod(ctx.thisObject.referenceType(), methodName, args, false, false, ctx);
                if (rm != null) {
                    return invokeResolved(ctx.thisObject, ctx.thisObject.referenceType(), rm, false, ctx);
                }
            }
            // 2. Static method on declaring type
            if (ctx.declaringType != null) {
                ResolvedMethod rm = resolveBestMethod(ctx.declaringType, methodName, args, true, false, ctx);
                if (rm != null) {
                    return invokeResolved(null, ctx.declaringType, rm, false, ctx);
                }
            }
            throw new IllegalArgumentException("Method not found: " + methodName + "(" + args.size() + " args)");
        }

        if (select instanceof MemberSelectTree ms) {
            String methodName = ms.getIdentifier().toString();
            ExpressionTree expr = ms.getExpression();

            // Handle super.foo(...)
            if (expr instanceof IdentifierTree id && "super".equals(id.getName().toString())) {
                if (ctx.thisObject == null) {
                    throw new IllegalStateException("'super' is not available in a static context");
                }
                if (ctx.thisObject.referenceType() instanceof ClassType ct && ct.superclass() != null) {
                    ResolvedMethod rm = resolveBestMethod(ct.superclass(), methodName, args, false, true, ctx);
                    if (rm != null) {
                        return invokeResolved(ctx.thisObject, ct.superclass(), rm, true, ctx);
                    }
                }
                throw new IllegalArgumentException("Super method not found: " + methodName);
            }

            // Try evaluating receiver as an object first; only fall back to static class if receiver looks like a type name
            Value receiver = null;
            boolean resolvedAsValue = false;
            IllegalArgumentException valueError = null;
            try {
                receiver = evalTree(expr, ctx);
                resolvedAsValue = true;
            } catch (IllegalArgumentException e) {
                if (!isPotentialTypeNameExpression(expr)) {
                    throw e;
                }
                valueError = e;
            }

            if (resolvedAsValue) {
                if (receiver == null) {
                    throw new NullPointerException("Cannot invoke '" + methodName + "' on null");
                }
                if (receiver instanceof PrimitiveValue pv) {
                    receiver = boxPrimitive(pv, ctx);
                }
                if (receiver instanceof ObjectReference obj) {
                    ResolvedMethod rm = resolveBestMethod(obj.referenceType(), methodName, args, false, false, ctx);
                    if (rm != null) {
                        return invokeResolved(obj, obj.referenceType(), rm, false, ctx);
                    }
                    throw new IllegalArgumentException(
                            "Method '" + methodName + "' with " + args.size() + " args not found on "
                                    + obj.referenceType().name());
                }
                throw new IllegalArgumentException("Cannot invoke method '" + methodName + "' on " + receiver);
            }

            // Static method call on a class/interface
            ReferenceType staticType = resolveReferenceType(stripGenerics(expr.toString()), ctx);
            if (staticType != null) {
                ResolvedMethod rm = resolveBestMethod(staticType, methodName, args, true, false, ctx);
                if (rm != null) {
                    return invokeResolved(null, staticType, rm, false, ctx);
                }
                throw new IllegalArgumentException(
                        "Static method '" + methodName + "' with " + args.size() + " args not found on "
                                + staticType.name());
            }
            throw valueError != null
                    ? valueError
                    : new IllegalArgumentException("Cannot resolve receiver for method '" + methodName + "': " + expr);
        }

        throw new UnsupportedOperationException("Unsupported method invocation: " + mi);
    }

    private Value evalNewClass(NewClassTree nc, EvalContext ctx) throws Exception {
        String typeName = stripGenerics(nc.getIdentifier().toString());
        ReferenceType rt = resolveReferenceType(typeName, ctx);
        if (!(rt instanceof ClassType ct)) {
            throw new IllegalArgumentException("Cannot instantiate type: " + typeName);
        }
        List<Value> args = new ArrayList<>(nc.getArguments().size());
        for (ExpressionTree argTree : nc.getArguments()) {
            args.add(evalTree(argTree, ctx));
        }
        ResolvedMethod ctor = resolveBestMethod(ct, "<init>", args, false, false, ctx);
        if (ctor == null) {
            throw new IllegalArgumentException("Constructor not found for " + ct.name() + " with " + args.size() + " args");
        }
        try {
            return ct.newInstance(ctx.thread, ctor.method, ctor.coercedArgs, INVOKE_OPTIONS);
        } catch (InvocationException ie) {
            throw formatInvocationException(ie, ctx);
        }
    }

    private Value evalNewArray(NewArrayTree na, EvalContext ctx) throws Exception {
        if (na.getType() == null) {
            throw new IllegalArgumentException("Array creation requires an explicit element type");
        }
        String elemTypeName = stripGenerics(na.getType().toString());
        ArrayType arrayType = resolveArrayType(elemTypeName, ctx);
        if (arrayType == null) {
            throw new IllegalArgumentException("Array type not available in target VM: " + elemTypeName + "[]");
        }
        if (na.getInitializers() != null) {
            List<? extends ExpressionTree> inits = na.getInitializers();
            ArrayReference arr = arrayType.newInstance(inits.size());
            Type componentType = arrayType.componentType();
            for (int i = 0; i < inits.size(); i++) {
                Value v = evalTree(inits.get(i), ctx);
                arr.setValue(i, coerceValue(v, componentType, ctx));
            }
            return arr;
        }
        if (!na.getDimensions().isEmpty()) {
            int length = toInt(evalTree(na.getDimensions().get(0), ctx), ctx);
            return arrayType.newInstance(length);
        }
        throw new IllegalArgumentException("Invalid array creation: " + na);
    }

    private ArrayType resolveArrayType(String elemTypeName, EvalContext ctx) {
        String jdiArrayName;
        String jvmBinaryName;
        if (isPrimitiveTypeName(elemTypeName)) {
            jdiArrayName = elemTypeName + "[]";
            jvmBinaryName = "[" + primitiveJvmDescriptor(elemTypeName);
        } else {
            ReferenceType compType = resolveReferenceType(elemTypeName, ctx);
            if (compType == null) {
                return null;
            }
            jdiArrayName = compType.name() + "[]";
            jvmBinaryName = compType instanceof ArrayType
                    ? "[" + compType.signature()
                    : "[L" + compType.name() + ";";
        }
        List<ReferenceType> loaded = ctx.vm.classesByName(jdiArrayName);
        for (ReferenceType rt : loaded) {
            if (rt instanceof ArrayType at) {
                return at;
            }
        }
        ReferenceType resolved = tryLoadClass(jvmBinaryName, ctx);
        if (resolved instanceof ArrayType at) {
            return at;
        }
        loaded = ctx.vm.classesByName(jdiArrayName);
        for (ReferenceType rt : loaded) {
            if (rt instanceof ArrayType at) {
                return at;
            }
        }
        return null;
    }

    private static String primitiveJvmDescriptor(String name) {
        return switch (name) {
            case "boolean" -> "Z";
            case "byte" -> "B";
            case "short" -> "S";
            case "char" -> "C";
            case "int" -> "I";
            case "long" -> "J";
            case "float" -> "F";
            case "double" -> "D";
            default -> throw new IllegalArgumentException("Not a primitive type: " + name);
        };
    }

    private static boolean isPotentialTypeNameExpression(ExpressionTree expr) {
        if (expr instanceof IdentifierTree id) {
            String name = id.getName().toString();
            return !"this".equals(name) && !"super".equals(name);
        }
        if (expr instanceof MemberSelectTree ms) {
            return isPotentialTypeNameExpression(ms.getExpression());
        }
        return false;
    }

    private Value evalUnary(UnaryTree ut, EvalContext ctx) throws Exception {
        Tree.Kind kind = ut.getKind();
        if (kind == Tree.Kind.PREFIX_INCREMENT || kind == Tree.Kind.PREFIX_DECREMENT
                || kind == Tree.Kind.POSTFIX_INCREMENT || kind == Tree.Kind.POSTFIX_DECREMENT) {
            Value oldVal = evalTree(ut.getExpression(), ctx);
            int delta = (kind == Tree.Kind.PREFIX_INCREMENT || kind == Tree.Kind.POSTFIX_INCREMENT) ? 1 : -1;
            Value newVal = addDelta(oldVal, delta, ctx);
            assignTarget(ut.getExpression(), newVal, ctx);
            return (kind == Tree.Kind.POSTFIX_INCREMENT || kind == Tree.Kind.POSTFIX_DECREMENT) ? oldVal : newVal;
        }
        Value v = evalTree(ut.getExpression(), ctx);
        return switch (kind) {
            case LOGICAL_COMPLEMENT -> ctx.vm.mirrorOf(!toBoolean(v, ctx));
            case UNARY_PLUS -> promoteNumeric(v, ctx);
            case UNARY_MINUS -> negateNumeric(v, ctx);
            case BITWISE_COMPLEMENT -> bitwiseNot(v, ctx);
            default -> throw new UnsupportedOperationException("Unsupported unary operator: " + kind);
        };
    }

    private Value evalBinary(BinaryTree bt, EvalContext ctx) throws Exception {
        Tree.Kind kind = bt.getKind();
        // Short-circuit logical operators
        if (kind == Tree.Kind.CONDITIONAL_AND) {
            if (!toBoolean(evalTree(bt.getLeftOperand(), ctx), ctx)) {
                return ctx.vm.mirrorOf(false);
            }
            return ctx.vm.mirrorOf(toBoolean(evalTree(bt.getRightOperand(), ctx), ctx));
        }
        if (kind == Tree.Kind.CONDITIONAL_OR) {
            if (toBoolean(evalTree(bt.getLeftOperand(), ctx), ctx)) {
                return ctx.vm.mirrorOf(true);
            }
            return ctx.vm.mirrorOf(toBoolean(evalTree(bt.getRightOperand(), ctx), ctx));
        }
        Value left = evalTree(bt.getLeftOperand(), ctx);
        Value right = evalTree(bt.getRightOperand(), ctx);
        return evalBinaryKind(kind, left, right, ctx);
    }

    private Value evalBinaryKind(Tree.Kind kind, Value left, Value right, EvalContext ctx) throws Exception {
        // String concatenation for '+'
        if (kind == Tree.Kind.PLUS && (left instanceof StringReference || right instanceof StringReference)) {
            return ctx.vm.mirrorOf(stringifyValue(left, ctx) + stringifyValue(right, ctx));
        }
        if (kind == Tree.Kind.EQUAL_TO || kind == Tree.Kind.NOT_EQUAL_TO) {
            boolean eq = equalsValues(left, right, ctx);
            return ctx.vm.mirrorOf(kind == Tree.Kind.EQUAL_TO ? eq : !eq);
        }

        // Unbox wrappers for arithmetic / bitwise / comparison
        Value l = unboxIfWrapper(left, ctx);
        Value r = unboxIfWrapper(right, ctx);

        if (l instanceof BooleanValue lb && r instanceof BooleanValue rb) {
            return switch (kind) {
                case AND -> ctx.vm.mirrorOf(lb.booleanValue() & rb.booleanValue());
                case OR -> ctx.vm.mirrorOf(lb.booleanValue() | rb.booleanValue());
                case XOR -> ctx.vm.mirrorOf(lb.booleanValue() ^ rb.booleanValue());
                default -> throw new IllegalArgumentException("Operator " + kind + " cannot be applied to boolean");
            };
        }

        if (!(l instanceof PrimitiveValue lp) || !(r instanceof PrimitiveValue rp)) {
            throw new IllegalArgumentException("Operator " + kind + " cannot be applied to " + l + " and " + r);
        }

        // Shift operators
        if (kind == Tree.Kind.LEFT_SHIFT || kind == Tree.Kind.RIGHT_SHIFT || kind == Tree.Kind.UNSIGNED_RIGHT_SHIFT) {
            if (lp instanceof LongValue) {
                long lv = lp.longValue();
                long rv = rp.longValue();
                return switch (kind) {
                    case LEFT_SHIFT -> ctx.vm.mirrorOf(lv << rv);
                    case RIGHT_SHIFT -> ctx.vm.mirrorOf(lv >> rv);
                    default -> ctx.vm.mirrorOf(lv >>> rv);
                };
            }
            int lv = lp.intValue();
            int rv = rp.intValue();
            return switch (kind) {
                case LEFT_SHIFT -> ctx.vm.mirrorOf(lv << rv);
                case RIGHT_SHIFT -> ctx.vm.mirrorOf(lv >> rv);
                default -> ctx.vm.mirrorOf(lv >>> rv);
            };
        }

        boolean isDouble = lp instanceof DoubleValue || rp instanceof DoubleValue;
        boolean isFloat = !isDouble && (lp instanceof FloatValue || rp instanceof FloatValue);
        boolean isLong = !isDouble && !isFloat && (lp instanceof LongValue || rp instanceof LongValue);

        if (isDouble) {
            double a = lp.doubleValue();
            double b = rp.doubleValue();
            return switch (kind) {
                case PLUS -> ctx.vm.mirrorOf(a + b);
                case MINUS -> ctx.vm.mirrorOf(a - b);
                case MULTIPLY -> ctx.vm.mirrorOf(a * b);
                case DIVIDE -> ctx.vm.mirrorOf(a / b);
                case REMAINDER -> ctx.vm.mirrorOf(a % b);
                case LESS_THAN -> ctx.vm.mirrorOf(a < b);
                case LESS_THAN_EQUAL -> ctx.vm.mirrorOf(a <= b);
                case GREATER_THAN -> ctx.vm.mirrorOf(a > b);
                case GREATER_THAN_EQUAL -> ctx.vm.mirrorOf(a >= b);
                default -> throw new IllegalArgumentException("Unsupported double operator: " + kind);
            };
        }
        if (isFloat) {
            float a = lp.floatValue();
            float b = rp.floatValue();
            return switch (kind) {
                case PLUS -> ctx.vm.mirrorOf(a + b);
                case MINUS -> ctx.vm.mirrorOf(a - b);
                case MULTIPLY -> ctx.vm.mirrorOf(a * b);
                case DIVIDE -> ctx.vm.mirrorOf(a / b);
                case REMAINDER -> ctx.vm.mirrorOf(a % b);
                case LESS_THAN -> ctx.vm.mirrorOf(a < b);
                case LESS_THAN_EQUAL -> ctx.vm.mirrorOf(a <= b);
                case GREATER_THAN -> ctx.vm.mirrorOf(a > b);
                case GREATER_THAN_EQUAL -> ctx.vm.mirrorOf(a >= b);
                default -> throw new IllegalArgumentException("Unsupported float operator: " + kind);
            };
        }
        if (isLong) {
            long a = lp.longValue();
            long b = rp.longValue();
            return switch (kind) {
                case PLUS -> ctx.vm.mirrorOf(a + b);
                case MINUS -> ctx.vm.mirrorOf(a - b);
                case MULTIPLY -> ctx.vm.mirrorOf(a * b);
                case DIVIDE -> ctx.vm.mirrorOf(a / b);
                case REMAINDER -> ctx.vm.mirrorOf(a % b);
                case AND -> ctx.vm.mirrorOf(a & b);
                case OR -> ctx.vm.mirrorOf(a | b);
                case XOR -> ctx.vm.mirrorOf(a ^ b);
                case LESS_THAN -> ctx.vm.mirrorOf(a < b);
                case LESS_THAN_EQUAL -> ctx.vm.mirrorOf(a <= b);
                case GREATER_THAN -> ctx.vm.mirrorOf(a > b);
                case GREATER_THAN_EQUAL -> ctx.vm.mirrorOf(a >= b);
                default -> throw new IllegalArgumentException("Unsupported long operator: " + kind);
            };
        }
        int a = lp.intValue();
        int b = rp.intValue();
        return switch (kind) {
            case PLUS -> ctx.vm.mirrorOf(a + b);
            case MINUS -> ctx.vm.mirrorOf(a - b);
            case MULTIPLY -> ctx.vm.mirrorOf(a * b);
            case DIVIDE -> ctx.vm.mirrorOf(a / b);
            case REMAINDER -> ctx.vm.mirrorOf(a % b);
            case AND -> ctx.vm.mirrorOf(a & b);
            case OR -> ctx.vm.mirrorOf(a | b);
            case XOR -> ctx.vm.mirrorOf(a ^ b);
            case LESS_THAN -> ctx.vm.mirrorOf(a < b);
            case LESS_THAN_EQUAL -> ctx.vm.mirrorOf(a <= b);
            case GREATER_THAN -> ctx.vm.mirrorOf(a > b);
            case GREATER_THAN_EQUAL -> ctx.vm.mirrorOf(a >= b);
            default -> throw new IllegalArgumentException("Unsupported int operator: " + kind);
        };
    }

    private Value assignTarget(ExpressionTree target, Value value, EvalContext ctx) throws Exception {
        if (target instanceof IdentifierTree id) {
            String name = id.getName().toString();
            StackFrame frame = ctx.currentFrame();
            if (frame != null) {
                LocalVariable lv = null;
                try {
                    lv = frame.visibleVariableByName(name);
                } catch (Exception ignored) {
                    // AbsentInformationException when compiled without -g
                }
                if (lv != null) {
                    Value coerced = coerceValue(value, lv.type(), ctx);
                    StackFrame writeFrame = ctx.currentFrame();
                    if (writeFrame != null) {
                        writeFrame.setValue(lv, coerced);
                        return coerced;
                    }
                }
            }
            if (ctx.thisObject != null) {
                Field f = findField(ctx.thisObject.referenceType(), name);
                if (f != null) {
                    return writeField(ctx.thisObject, f, value, ctx);
                }
            }
            if (ctx.declaringType != null) {
                Field f = findField(ctx.declaringType, name);
                if (f != null && f.isStatic()) {
                    return writeField(null, f, value, ctx);
                }
            }
            throw new IllegalArgumentException("Cannot assign to unresolved symbol: " + name);
        }
        if (target instanceof MemberSelectTree ms) {
            String fieldName = ms.getIdentifier().toString();
            try {
                Value recv = evalTree(ms.getExpression(), ctx);
                if (recv instanceof ObjectReference obj) {
                    Field f = findField(obj.referenceType(), fieldName);
                    if (f != null) {
                        return writeField(obj, f, value, ctx);
                    }
                }
            } catch (IllegalArgumentException ignored) {
            }
            ReferenceType rt = resolveReferenceType(stripGenerics(ms.getExpression().toString()), ctx);
            if (rt != null) {
                Field f = findField(rt, fieldName);
                if (f != null && f.isStatic()) {
                    return writeField(null, f, value, ctx);
                }
            }
            throw new IllegalArgumentException("Cannot assign to field: " + ms);
        }
        if (target instanceof ArrayAccessTree aa) {
            Value arrVal = evalTree(aa.getExpression(), ctx);
            if (!(arrVal instanceof ArrayReference arr)) {
                throw new IllegalArgumentException("Assignment target is not an array: " + aa.getExpression());
            }
            int idx = toInt(evalTree(aa.getIndex(), ctx), ctx);
            Type compType = ((ArrayType) arr.referenceType()).componentType();
            Value coerced = coerceValue(value, compType, ctx);
            arr.setValue(idx, coerced);
            return coerced;
        }
        throw new IllegalArgumentException("Unsupported assignment target: " + target);
    }

    private Value writeField(ObjectReference targetObj, Field field, Value value, EvalContext ctx) throws Exception {
        Value coerced = coerceValue(value, field.type(), ctx);
        if (field.isStatic()) {
            if (field.declaringType() instanceof ClassType ct) {
                ct.setValue(field, coerced);
                return coerced;
            }
            throw new IllegalArgumentException("Cannot assign static field on non-class type: " + field.name());
        }
        targetObj.setValue(field, coerced);
        return coerced;
    }

    private Value evalCast(String rawTypeName, Value v, EvalContext ctx) throws Exception {
        String typeName = stripGenerics(rawTypeName);
        if (isPrimitiveTypeName(typeName)) {
            Value unboxed = unboxIfWrapper(v, ctx);
            if (!(unboxed instanceof PrimitiveValue pv)) {
                throw new ClassCastException("Cannot cast " + v + " to " + typeName);
            }
            return castPrimitive(pv, typeName, ctx);
        }
        if (v == null) {
            return null;
        }
        ReferenceType targetType = resolveReferenceType(typeName, ctx);
        if (targetType == null) {
            throw new IllegalArgumentException("Cannot resolve cast target type: " + typeName);
        }
        Value boxed = (v instanceof PrimitiveValue pv) ? boxPrimitive(pv, ctx) : v;
        if (boxed instanceof ObjectReference obj && isAssignableTo(obj.referenceType(), targetType)) {
            return obj;
        }
        throw new ClassCastException("Cannot cast " + boxed.type().name() + " to " + targetType.name());
    }

    private boolean evalInstanceOf(Value v, String rawTypeName, EvalContext ctx) {
        if (!(v instanceof ObjectReference obj)) {
            return false;
        }
        ReferenceType targetType = resolveReferenceType(stripGenerics(rawTypeName), ctx);
        return targetType != null && isAssignableTo(obj.referenceType(), targetType);
    }

    // -------------------------------------------------------------------------
    // Method resolution & invocation
    // -------------------------------------------------------------------------

    private record ResolvedMethod(Method method, List<Value> coercedArgs, int score) {
    }

    private Value invokeResolved(
            ObjectReference receiver,
            ReferenceType declaringType,
            ResolvedMethod rm,
            boolean invokeSuper,
            EvalContext ctx
    ) throws Exception {
        try {
            if (rm.method.isStatic()) {
                ReferenceType owner = rm.method.declaringType();
                if (owner instanceof ClassType ct) {
                    return ct.invokeMethod(ctx.thread, rm.method, rm.coercedArgs, INVOKE_OPTIONS);
                }
                if (owner instanceof InterfaceType it) {
                    return it.invokeMethod(ctx.thread, rm.method, rm.coercedArgs, INVOKE_OPTIONS);
                }
                throw new IllegalArgumentException("Cannot invoke static method on " + owner.name());
            }
            int options = invokeSuper ? (INVOKE_OPTIONS | ObjectReference.INVOKE_NONVIRTUAL) : INVOKE_OPTIONS;
            return receiver.invokeMethod(ctx.thread, rm.method, rm.coercedArgs, options);
        } catch (InvocationException ie) {
            throw formatInvocationException(ie, ctx);
        }
    }

    private ResolvedMethod resolveBestMethod(
            ReferenceType targetType,
            String methodName,
            List<Value> args,
            boolean staticOnly,
            boolean invokeSuper,
            EvalContext ctx
    ) {
        List<Method> candidates = new ArrayList<>();
        if ("<init>".equals(methodName)) {
            for (Method m : targetType.methodsByName("<init>")) {
                if (m.declaringType().equals(targetType)) {
                    candidates.add(m);
                }
            }
        } else {
            candidates.addAll(targetType.methodsByName(methodName));
        }

        ResolvedMethod best = null;
        for (Method m : candidates) {
            if (m.isBridge() || m.isSynthetic()) {
                continue;
            }
            if (staticOnly && !m.isStatic()) {
                continue;
            }
            if (invokeSuper && m.isAbstract()) {
                continue;
            }
            ResolvedMethod matched = tryMatchMethod(m, args, ctx);
            if (matched != null && isBetterCandidate(matched, best, targetType)) {
                best = matched;
            }
        }
        return best;
    }

    private static boolean isBetterCandidate(ResolvedMethod candidate, ResolvedMethod currentBest, ReferenceType targetType) {
        if (currentBest == null) {
            return true;
        }
        if (candidate.score != currentBest.score) {
            return candidate.score < currentBest.score;
        }
        // Prefer concrete methods over abstract ones, and more specific subclass overrides
        if (candidate.method.isAbstract() != currentBest.method.isAbstract()) {
            return !candidate.method.isAbstract();
        }
        ReferenceType candDecl = candidate.method.declaringType();
        ReferenceType bestDecl = currentBest.method.declaringType();
        if (!candDecl.equals(bestDecl)) {
            if (candDecl.equals(targetType)) {
                return true;
            }
            if (bestDecl.equals(targetType)) {
                return false;
            }
            return isAssignableTo(candDecl, bestDecl);
        }
        return false;
    }

    private ResolvedMethod tryMatchMethod(Method m, List<Value> args, EvalContext ctx) {
        List<Type> paramTypes;
        try {
            paramTypes = m.argumentTypes();
        } catch (ClassNotLoadedException e) {
            // Fallback to argumentTypeNames if some parameter type isn't loaded yet
            List<String> names = m.argumentTypeNames();
            if (!m.isVarArgs() && names.size() != args.size()) {
                return null;
            }
            paramTypes = new ArrayList<>(names.size());
            for (String n : names) {
                Type resolved = resolveAnyType(n, ctx);
                if (resolved == null) {
                    return null;
                }
                paramTypes.add(resolved);
            }
        }

        // 1. Direct (non-varargs) match
        if (paramTypes.size() == args.size()) {
            List<Value> coerced = new ArrayList<>(args.size());
            int totalScore = 0;
            boolean ok = true;
            for (int i = 0; i < args.size(); i++) {
                MatchResult mr = matchArgument(args.get(i), paramTypes.get(i), ctx);
                if (mr == null) {
                    ok = false;
                    break;
                }
                coerced.add(mr.value);
                totalScore += mr.cost;
            }
            if (ok) {
                return new ResolvedMethod(m, coerced, totalScore);
            }
        }

        // 2. Varargs match
        if (m.isVarArgs() && !paramTypes.isEmpty() && args.size() >= paramTypes.size() - 1) {
            Type lastParam = paramTypes.get(paramTypes.size() - 1);
            if (lastParam instanceof ArrayType varargArrayType) {
                try {
                    Type compType = varargArrayType.componentType();
                    int fixedCount = paramTypes.size() - 1;
                    List<Value> coerced = new ArrayList<>(paramTypes.size());
                    int totalScore = 50; // Prefer non-varargs when both match
                    for (int i = 0; i < fixedCount; i++) {
                        MatchResult mr = matchArgument(args.get(i), paramTypes.get(i), ctx);
                        if (mr == null) return null;
                        coerced.add(mr.value);
                        totalScore += mr.cost;
                    }
                    int varCount = args.size() - fixedCount;
                    ArrayReference varArr = varargArrayType.newInstance(varCount);
                    for (int i = 0; i < varCount; i++) {
                        MatchResult mr = matchArgument(args.get(fixedCount + i), compType, ctx);
                        if (mr == null) return null;
                        varArr.setValue(i, mr.value);
                        totalScore += mr.cost;
                    }
                    coerced.add(varArr);
                    return new ResolvedMethod(m, coerced, totalScore);
                } catch (Exception ignored) {
                }
            }
        }

        return null;
    }

    private record MatchResult(Value value, int cost) {
    }

    private MatchResult matchArgument(Value arg, Type paramType, EvalContext ctx) {
        if (arg == null) {
            return (paramType instanceof PrimitiveType) ? null : new MatchResult(null, 5);
        }
        if (paramType instanceof PrimitiveType pt) {
            Value unboxed = unboxIfWrapper(arg, ctx);
            if (!(unboxed instanceof PrimitiveValue pv)) {
                return null;
            }
            int cost = (arg instanceof PrimitiveValue) ? 0 : 10;
            String target = pt.name();
            String actual = pv.type().name();
            if (target.equals(actual)) {
                return new MatchResult(pv, cost);
            }
            if (canWidenPrimitive(actual, target)) {
                return new MatchResult(castPrimitive(pv, target, ctx), cost + 2);
            }
            return null;
        }
        if (paramType instanceof ReferenceType rt) {
            if (arg instanceof PrimitiveValue pv) {
                try {
                    ObjectReference boxed = boxPrimitive(pv, ctx);
                    if (isAssignableTo(boxed.referenceType(), rt)) {
                        return new MatchResult(boxed, 10);
                    }
                } catch (Exception ignored) {
                }
                return null;
            }
            if (arg instanceof ObjectReference obj) {
                if (obj.referenceType().equals(rt)) {
                    return new MatchResult(obj, 0);
                }
                if (isAssignableTo(obj.referenceType(), rt)) {
                    return new MatchResult(obj, 3);
                }
            }
        }
        return null;
    }

    private Value coerceValue(Value value, Type targetType, EvalContext ctx) throws Exception {
        MatchResult mr = matchArgument(value, targetType, ctx);
        if (mr != null) {
            return mr.value;
        }
        if (targetType instanceof PrimitiveType pt && value instanceof PrimitiveValue pv) {
            return castPrimitive(pv, pt.name(), ctx);
        }
        throw new ClassCastException("Cannot convert " + value + " to " + targetType.name());
    }

    // -------------------------------------------------------------------------
    // Type / Field / Value helpers
    // -------------------------------------------------------------------------

    private ReferenceType resolveReferenceType(String name, EvalContext ctx) {
        if (name == null || name.isBlank()) {
            return null;
        }
        String clean = name.trim();
        // 0. Array type suffix (e.g. int[], String[], String[][])
        if (clean.endsWith("[]")) {
            return resolveArrayType(clean.substring(0, clean.length() - 2).trim(), ctx);
        }
        // 1. Direct lookup in loaded classes
        List<ReferenceType> exact = ctx.vm.classesByName(clean);
        if (!exact.isEmpty()) {
            return exact.get(0);
        }
        // 2. Common java.lang / java.util short names
        String knownFqn = JAVA_LANG_SHORT_NAMES.get(clean);
        if (knownFqn != null) {
            List<ReferenceType> known = ctx.vm.classesByName(knownFqn);
            if (!known.isEmpty()) {
                return known.get(0);
            }
            ReferenceType loaded = tryLoadClass(knownFqn, ctx);
            if (loaded != null) {
                return loaded;
            }
        }
        // 3. Same package as declaring type
        if (ctx.declaringType != null && !clean.contains(".")) {
            String declName = ctx.declaringType.name();
            int lastDot = declName.lastIndexOf('.');
            if (lastDot > 0) {
                String pkgCandidate = declName.substring(0, lastDot + 1) + clean;
                List<ReferenceType> samePkg = ctx.vm.classesByName(pkgCandidate);
                if (!samePkg.isEmpty()) {
                    return samePkg.get(0);
                }
                ReferenceType loaded = tryLoadClass(pkgCandidate, ctx);
                if (loaded != null) {
                    return loaded;
                }
            }
            // Nested class on declaring type
            String nestedCandidate = declName + "$" + clean;
            List<ReferenceType> nested = ctx.vm.classesByName(nestedCandidate);
            if (!nested.isEmpty()) {
                return nested.get(0);
            }
        }
        // 4. Suffix match across all loaded classes (e.g. imported class simple name)
        if (!clean.contains(".")) {
            String suffixDot = "." + clean;
            String suffixDollar = "$" + clean;
            for (ReferenceType rt : ctx.vm.allClasses()) {
                String rn = rt.name();
                if (rn.endsWith(suffixDot) || rn.endsWith(suffixDollar)) {
                    return rt;
                }
            }
        } else {
            // Try loading FQN via Class.forName in target VM
            ReferenceType loaded = tryLoadClass(clean, ctx);
            if (loaded != null) {
                return loaded;
            }
            // Nested class syntax (e.g. Thread.State, Map.Entry, com.demo.Outer.Inner)
            int lastDot = clean.lastIndexOf('.');
            if (lastDot > 0 && lastDot + 1 < clean.length()) {
                ReferenceType outer = resolveReferenceType(clean.substring(0, lastDot), ctx);
                if (outer != null) {
                    String binaryNested = outer.name() + "$" + clean.substring(lastDot + 1);
                    List<ReferenceType> nestedLoaded = ctx.vm.classesByName(binaryNested);
                    if (!nestedLoaded.isEmpty()) {
                        return nestedLoaded.get(0);
                    }
                    ReferenceType resolvedNested = tryLoadClass(binaryNested, ctx);
                    if (resolvedNested != null) {
                        return resolvedNested;
                    }
                }
            }
        }
        return null;
    }

    private Value resolvePrimitiveClassObject(String typeName, EvalContext ctx) {
        String wrapper = switch (typeName) {
            case "boolean" -> "java.lang.Boolean";
            case "byte" -> "java.lang.Byte";
            case "short" -> "java.lang.Short";
            case "char" -> "java.lang.Character";
            case "int" -> "java.lang.Integer";
            case "long" -> "java.lang.Long";
            case "float" -> "java.lang.Float";
            case "double" -> "java.lang.Double";
            case "void" -> "java.lang.Void";
            default -> null;
        };
        if (wrapper == null) {
            return null;
        }
        ReferenceType rt = resolveReferenceType(wrapper, ctx);
        if (rt != null) {
            Field typeField = rt.fieldByName("TYPE");
            if (typeField != null && typeField.isStatic()) {
                return rt.getValue(typeField);
            }
        }
        return null;
    }

    private ReferenceType tryLoadClass(String fqn, EvalContext ctx) {
        try {
            List<ReferenceType> classTypes = ctx.vm.classesByName("java.lang.Class");
            if (classTypes.isEmpty() || !(classTypes.get(0) instanceof ClassType classClass)) {
                return null;
            }
            ClassLoaderReference loader = ctx.declaringType != null ? ctx.declaringType.classLoader() : null;
            if (loader != null) {
                List<Method> forName3 = classClass.methodsByName(
                        "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;");
                if (!forName3.isEmpty()) {
                    try {
                        classClass.invokeMethod(ctx.thread, forName3.get(0),
                                List.of(ctx.vm.mirrorOf(fqn), ctx.vm.mirrorOf(true), loader), INVOKE_OPTIONS);
                        List<ReferenceType> loaded = ctx.vm.classesByName(fqn);
                        if (!loaded.isEmpty()) {
                            return loaded.get(0);
                        }
                    } catch (Exception ignored) {
                        // Fallback to 1-arg Class.forName below
                    }
                }
            }
            List<Method> forNameMethods = classClass.methodsByName("forName", "(Ljava/lang/String;)Ljava/lang/Class;");
            if (forNameMethods.isEmpty()) {
                return null;
            }
            classClass.invokeMethod(ctx.thread, forNameMethods.get(0),
                    List.of(ctx.vm.mirrorOf(fqn)), INVOKE_OPTIONS);
            List<ReferenceType> loaded = ctx.vm.classesByName(fqn);
            return loaded.isEmpty() ? null : loaded.get(0);
        } catch (Exception ignored) {
            return null;
        }
    }

    private Type resolveAnyType(String name, EvalContext ctx) {
        if (isPrimitiveTypeName(name)) {
            return switch (name) {
                case "boolean" -> ctx.vm.mirrorOf(false).type();
                case "byte" -> ctx.vm.mirrorOf((byte) 0).type();
                case "short" -> ctx.vm.mirrorOf((short) 0).type();
                case "char" -> ctx.vm.mirrorOf('\0').type();
                case "int" -> ctx.vm.mirrorOf(0).type();
                case "long" -> ctx.vm.mirrorOf(0L).type();
                case "float" -> ctx.vm.mirrorOf(0.0f).type();
                case "double" -> ctx.vm.mirrorOf(0.0d).type();
                default -> null;
            };
        }
        return resolveReferenceType(name, ctx);
    }

    static Field findField(ReferenceType type, String name) {
        if (type == null || name == null) {
            return null;
        }
        Field direct = type.fieldByName(name);
        if (direct != null) {
            return direct;
        }
        if (type instanceof ClassType ct && ct.superclass() != null) {
            return findField(ct.superclass(), name);
        }
        return null;
    }

    private static boolean isAssignableTo(ReferenceType actual, ReferenceType target) {
        if (actual == null || target == null) {
            return false;
        }
        if (actual.equals(target) || "java.lang.Object".equals(target.name())) {
            return true;
        }
        if (actual instanceof ClassType ct) {
            for (ClassType sup = ct.superclass(); sup != null; sup = sup.superclass()) {
                if (sup.equals(target)) {
                    return true;
                }
            }
            for (InterfaceType iface : ct.allInterfaces()) {
                if (iface.equals(target)) {
                    return true;
                }
            }
        } else if (actual instanceof InterfaceType it) {
            for (InterfaceType sup : it.superinterfaces()) {
                if (isAssignableTo(sup, target)) {
                    return true;
                }
            }
        } else if (actual instanceof ArrayType actualArr && target instanceof ArrayType targetArr) {
            try {
                Type ac = actualArr.componentType();
                Type tc = targetArr.componentType();
                if (ac.equals(tc)) {
                    return true;
                }
                if (ac instanceof ReferenceType ar && tc instanceof ReferenceType tr) {
                    return isAssignableTo(ar, tr);
                }
            } catch (ClassNotLoadedException ignored) {
            }
        }
        return false;
    }

    private String stringifyValue(Value v, EvalContext ctx) {
        if (v == null) {
            return "null";
        }
        if (v instanceof StringReference sr) {
            return sr.value();
        }
        if (v instanceof PrimitiveValue pv) {
            if (pv instanceof BooleanValue bv) return Boolean.toString(bv.booleanValue());
            if (pv instanceof CharValue cv) return Character.toString(cv.charValue());
            if (pv instanceof ByteValue bv) return Byte.toString(bv.byteValue());
            if (pv instanceof ShortValue sv) return Short.toString(sv.shortValue());
            if (pv instanceof IntegerValue iv) return Integer.toString(iv.intValue());
            if (pv instanceof LongValue lv) return Long.toString(lv.longValue());
            if (pv instanceof FloatValue fv) return Float.toString(fv.floatValue());
            if (pv instanceof DoubleValue dv) return Double.toString(dv.doubleValue());
        }
        if (v instanceof ObjectReference obj) {
            try {
                List<Method> toStringMethods = obj.referenceType().methodsByName("toString", "()Ljava/lang/String;");
                if (!toStringMethods.isEmpty()) {
                    Value res = obj.invokeMethod(ctx.thread, toStringMethods.get(0), Collections.emptyList(), INVOKE_OPTIONS);
                    if (res instanceof StringReference sr) {
                        return sr.value();
                    }
                    return "null";
                }
            } catch (Exception ignored) {
            }
            return obj.referenceType().name() + "@" + obj.uniqueID();
        }
        return String.valueOf(v);
    }

    private boolean equalsValues(Value left, Value right, EvalContext ctx) {
        if (left == null && right == null) return true;
        if (left == null || right == null) return false;
        if (left instanceof PrimitiveValue || right instanceof PrimitiveValue) {
            Value lu = unboxIfWrapper(left, ctx);
            Value ru = unboxIfWrapper(right, ctx);
            if (lu instanceof BooleanValue lb && ru instanceof BooleanValue rb) {
                return lb.booleanValue() == rb.booleanValue();
            }
            if (lu instanceof PrimitiveValue lp && ru instanceof PrimitiveValue rp) {
                if (lp instanceof DoubleValue || rp instanceof DoubleValue) {
                    return lp.doubleValue() == rp.doubleValue();
                }
                if (lp instanceof FloatValue || rp instanceof FloatValue) {
                    return lp.floatValue() == rp.floatValue();
                }
                if (lp instanceof LongValue || rp instanceof LongValue) {
                    return lp.longValue() == rp.longValue();
                }
                return lp.intValue() == rp.intValue();
            }
            return false;
        }
        return left.equals(right);
    }

    private boolean toBoolean(Value v, EvalContext ctx) {
        Value unboxed = unboxIfWrapper(v, ctx);
        if (unboxed instanceof BooleanValue bv) {
            return bv.booleanValue();
        }
        throw new IllegalArgumentException("Expected boolean value, got: " + (v == null ? "null" : v.type().name()));
    }

    private int toInt(Value v, EvalContext ctx) {
        Value unboxed = unboxIfWrapper(v, ctx);
        if (unboxed instanceof PrimitiveValue pv && !(pv instanceof BooleanValue)
                && !(pv instanceof FloatValue) && !(pv instanceof DoubleValue) && !(pv instanceof LongValue)) {
            return pv.intValue();
        }
        throw new IllegalArgumentException("Expected integer value, got: " + (v == null ? "null" : v.type().name()));
    }

    private Value promoteNumeric(Value v, EvalContext ctx) {
        Value unboxed = unboxIfWrapper(v, ctx);
        if (!(unboxed instanceof PrimitiveValue pv) || pv instanceof BooleanValue) {
            throw new IllegalArgumentException("Numeric value expected, got: " + v);
        }
        if (pv instanceof ByteValue || pv instanceof ShortValue || pv instanceof CharValue) {
            return ctx.vm.mirrorOf(pv.intValue());
        }
        return pv;
    }

    private Value negateNumeric(Value v, EvalContext ctx) {
        Value unboxed = unboxIfWrapper(v, ctx);
        if (!(unboxed instanceof PrimitiveValue pv) || pv instanceof BooleanValue) {
            throw new IllegalArgumentException("Numeric value expected, got: " + v);
        }
        if (pv instanceof DoubleValue dv) return ctx.vm.mirrorOf(-dv.doubleValue());
        if (pv instanceof FloatValue fv) return ctx.vm.mirrorOf(-fv.floatValue());
        if (pv instanceof LongValue lv) return ctx.vm.mirrorOf(-lv.longValue());
        return ctx.vm.mirrorOf(-pv.intValue());
    }

    private Value bitwiseNot(Value v, EvalContext ctx) {
        Value unboxed = unboxIfWrapper(v, ctx);
        if (unboxed instanceof LongValue lv) return ctx.vm.mirrorOf(~lv.longValue());
        if (unboxed instanceof PrimitiveValue pv && !(pv instanceof BooleanValue)
                && !(pv instanceof FloatValue) && !(pv instanceof DoubleValue)) {
            return ctx.vm.mirrorOf(~pv.intValue());
        }
        throw new IllegalArgumentException("Integral value expected for '~', got: " + v);
    }

    private Value addDelta(Value v, int delta, EvalContext ctx) {
        Value unboxed = unboxIfWrapper(v, ctx);
        if (!(unboxed instanceof PrimitiveValue pv) || pv instanceof BooleanValue) {
            throw new IllegalArgumentException("Numeric value expected for ++/--, got: " + v);
        }
        if (pv instanceof ByteValue bv) return ctx.vm.mirrorOf((byte) (bv.byteValue() + delta));
        if (pv instanceof ShortValue sv) return ctx.vm.mirrorOf((short) (sv.shortValue() + delta));
        if (pv instanceof CharValue cv) return ctx.vm.mirrorOf((char) (cv.charValue() + delta));
        if (pv instanceof IntegerValue iv) return ctx.vm.mirrorOf(iv.intValue() + delta);
        if (pv instanceof LongValue lv) return ctx.vm.mirrorOf(lv.longValue() + delta);
        if (pv instanceof FloatValue fv) return ctx.vm.mirrorOf(fv.floatValue() + delta);
        if (pv instanceof DoubleValue dv) return ctx.vm.mirrorOf(dv.doubleValue() + delta);
        return ctx.vm.mirrorOf(pv.intValue() + delta);
    }

    private Value unboxIfWrapper(Value v, EvalContext ctx) {
        if (!(v instanceof ObjectReference obj)) {
            return v;
        }
        String typeName = obj.referenceType().name();
        String methodName = switch (typeName) {
            case "java.lang.Boolean" -> "booleanValue";
            case "java.lang.Byte" -> "byteValue";
            case "java.lang.Short" -> "shortValue";
            case "java.lang.Character" -> "charValue";
            case "java.lang.Integer" -> "intValue";
            case "java.lang.Long" -> "longValue";
            case "java.lang.Float" -> "floatValue";
            case "java.lang.Double" -> "doubleValue";
            default -> null;
        };
        if (methodName == null) {
            return v;
        }
        try {
            List<Method> methods = obj.referenceType().methodsByName(methodName);
            for (Method m : methods) {
                if (m.argumentTypeNames().isEmpty()) {
                    return obj.invokeMethod(ctx.thread, m, Collections.emptyList(), INVOKE_OPTIONS);
                }
            }
        } catch (Exception ignored) {
        }
        return v;
    }

    private ObjectReference boxPrimitive(PrimitiveValue pv, EvalContext ctx) throws Exception {
        String wrapperFqn;
        String sig;
        if (pv instanceof BooleanValue) {
            wrapperFqn = "java.lang.Boolean";
            sig = "(Z)Ljava/lang/Boolean;";
        } else if (pv instanceof ByteValue) {
            wrapperFqn = "java.lang.Byte";
            sig = "(B)Ljava/lang/Byte;";
        } else if (pv instanceof ShortValue) {
            wrapperFqn = "java.lang.Short";
            sig = "(S)Ljava/lang/Short;";
        } else if (pv instanceof CharValue) {
            wrapperFqn = "java.lang.Character";
            sig = "(C)Ljava/lang/Character;";
        } else if (pv instanceof IntegerValue) {
            wrapperFqn = "java.lang.Integer";
            sig = "(I)Ljava/lang/Integer;";
        } else if (pv instanceof LongValue) {
            wrapperFqn = "java.lang.Long";
            sig = "(J)Ljava/lang/Long;";
        } else if (pv instanceof FloatValue) {
            wrapperFqn = "java.lang.Float";
            sig = "(F)Ljava/lang/Float;";
        } else if (pv instanceof DoubleValue) {
            wrapperFqn = "java.lang.Double";
            sig = "(D)Ljava/lang/Double;";
        } else {
            throw new IllegalArgumentException("Unsupported primitive value: " + pv);
        }
        ReferenceType rt = resolveReferenceType(wrapperFqn, ctx);
        if (!(rt instanceof ClassType ct)) {
            throw new IllegalStateException("Wrapper class not available: " + wrapperFqn);
        }
        List<Method> valueOf = ct.methodsByName("valueOf", sig);
        return (ObjectReference) ct.invokeMethod(ctx.thread, valueOf.get(0), List.of(pv), INVOKE_OPTIONS);
    }

    private static Value castPrimitive(PrimitiveValue pv, String target, EvalContext ctx) {
        return switch (target) {
            case "boolean" -> {
                if (pv instanceof BooleanValue bv) yield bv;
                throw new ClassCastException("Cannot cast " + pv.type().name() + " to boolean");
            }
            case "byte" -> ctx.vm.mirrorOf(pv.byteValue());
            case "short" -> ctx.vm.mirrorOf(pv.shortValue());
            case "char" -> ctx.vm.mirrorOf(pv.charValue());
            case "int" -> ctx.vm.mirrorOf(pv.intValue());
            case "long" -> ctx.vm.mirrorOf(pv.longValue());
            case "float" -> ctx.vm.mirrorOf(pv.floatValue());
            case "double" -> ctx.vm.mirrorOf(pv.doubleValue());
            default -> throw new ClassCastException("Unknown primitive type: " + target);
        };
    }

    private static boolean canWidenPrimitive(String from, String to) {
        return switch (from) {
            case "byte" -> to.equals("short") || to.equals("int") || to.equals("long") || to.equals("float") || to.equals("double");
            case "short", "char" -> to.equals("int") || to.equals("long") || to.equals("float") || to.equals("double");
            case "int" -> to.equals("long") || to.equals("float") || to.equals("double");
            case "long" -> to.equals("float") || to.equals("double");
            case "float" -> to.equals("double");
            default -> false;
        };
    }

    private static boolean isPrimitiveTypeName(String name) {
        return switch (name) {
            case "boolean", "byte", "short", "char", "int", "long", "float", "double" -> true;
            default -> false;
        };
    }

    private static String stripGenerics(String typeName) {
        int lt = typeName.indexOf('<');
        return lt >= 0 ? typeName.substring(0, lt).trim() : typeName.trim();
    }

    private static Tree.Kind compoundToBinary(Tree.Kind kind) {
        return switch (kind) {
            case PLUS_ASSIGNMENT -> Tree.Kind.PLUS;
            case MINUS_ASSIGNMENT -> Tree.Kind.MINUS;
            case MULTIPLY_ASSIGNMENT -> Tree.Kind.MULTIPLY;
            case DIVIDE_ASSIGNMENT -> Tree.Kind.DIVIDE;
            case REMAINDER_ASSIGNMENT -> Tree.Kind.REMAINDER;
            case AND_ASSIGNMENT -> Tree.Kind.AND;
            case OR_ASSIGNMENT -> Tree.Kind.OR;
            case XOR_ASSIGNMENT -> Tree.Kind.XOR;
            case LEFT_SHIFT_ASSIGNMENT -> Tree.Kind.LEFT_SHIFT;
            case RIGHT_SHIFT_ASSIGNMENT -> Tree.Kind.RIGHT_SHIFT;
            case UNSIGNED_RIGHT_SHIFT_ASSIGNMENT -> Tree.Kind.UNSIGNED_RIGHT_SHIFT;
            default -> throw new UnsupportedOperationException("Unsupported compound assignment: " + kind);
        };
    }

    private RuntimeException formatInvocationException(InvocationException ie, EvalContext ctx) {
        ObjectReference exObj = ie.exception();
        String typeName = exObj.referenceType().name();
        String msg = null;
        try {
            List<Method> getMsg = exObj.referenceType().methodsByName("getMessage", "()Ljava/lang/String;");
            if (!getMsg.isEmpty()) {
                Value res = exObj.invokeMethod(ctx.thread, getMsg.get(0), Collections.emptyList(), INVOKE_OPTIONS);
                if (res instanceof StringReference sr) {
                    msg = sr.value();
                }
            }
        } catch (Exception ignored) {
        }
        return new RuntimeException(msg != null ? (typeName + ": " + msg) : typeName, ie);
    }

    private static Throwable unwrapThrowable(Throwable t) {
        if (t instanceof java.util.concurrent.CompletionException ce && ce.getCause() != null) {
            return ce.getCause();
        }
        return t;
    }

    private static final class EvalContext {
        final VirtualMachine vm;
        final ThreadReference thread;
        final int frameDepth;
        final ObjectReference thisObject;
        final ReferenceType declaringType;

        EvalContext(
                VirtualMachine vm,
                ThreadReference thread,
                int frameDepth,
                ObjectReference thisObject,
                ReferenceType declaringType
        ) {
            this.vm = vm;
            this.thread = thread;
            this.frameDepth = frameDepth;
            this.thisObject = thisObject;
            this.declaringType = declaringType;
        }

        StackFrame currentFrame() {
            if (frameDepth < 0) {
                return null;
            }
            try {
                return thread.frame(frameDepth);
            } catch (Exception ignored) {
                return null;
            }
        }
    }
}
