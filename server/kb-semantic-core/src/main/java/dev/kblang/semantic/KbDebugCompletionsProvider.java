package dev.kblang.semantic;

import com.microsoft.java.debug.core.adapter.ICompletionsProvider;
import com.microsoft.java.debug.core.protocol.Types;
import com.sun.jdi.ArrayReference;
import com.sun.jdi.Field;
import com.sun.jdi.LocalVariable;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import com.sun.jdi.Value;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Provides Debug Console expression completions (local variables, {@code this},
 * instance/static fields, and methods) directly from the suspended JDI {@link StackFrame}.
 */
final class KbDebugCompletionsProvider implements ICompletionsProvider {

    private final KbJdiEvaluationProvider evaluator;

    KbDebugCompletionsProvider(KbJdiEvaluationProvider evaluator) {
        this.evaluator = evaluator;
    }

    @Override
    public List<Types.CompletionItem> codeComplete(StackFrame frame, String snippet, int line, int column) {
        if (frame == null) {
            return List.of();
        }
        String text = snippet != null ? snippet : "";
        int offset = computeOffset(text, line, column);
        String beforeCursor = text.substring(0, Math.min(offset, text.length()));

        // Extract trailing identifier prefix
        int prefixStart = beforeCursor.length();
        while (prefixStart > 0 && Character.isJavaIdentifierPart(beforeCursor.charAt(prefixStart - 1))) {
            prefixStart--;
        }
        String prefix = beforeCursor.substring(prefixStart);
        String prefixLower = prefix.toLowerCase(Locale.ROOT);
        String beforePrefix = beforeCursor.substring(0, prefixStart).trim();

        Map<String, Types.CompletionItem> items = new LinkedHashMap<>();

        if (beforePrefix.endsWith(".")) {
            String receiverExpr = extractReceiverExpression(beforePrefix.substring(0, beforePrefix.length() - 1).trim());
            if (!receiverExpr.isEmpty()) {
                collectMemberCompletions(frame, receiverExpr, prefixLower, items);
            }
            return new ArrayList<>(items.values());
        }

        // Top-level completions: locals, 'this', fields, methods on current frame
        try {
            for (LocalVariable lv : frame.visibleVariables()) {
                addIfMatches(items, lv.name(), lv.name(), "variable", prefixLower, "1_" + lv.name());
            }
        } catch (Exception ignored) {
        }

        ObjectReference thisObj = frame.thisObject();
        if (thisObj != null) {
            addIfMatches(items, "this", "this", "keyword", prefixLower, "0_this");
            collectTypeMembers(thisObj.referenceType(), false, prefixLower, items);
        } else {
            ReferenceType declType = frame.location().declaringType();
            if (declType != null) {
                collectTypeMembers(declType, true, prefixLower, items);
            }
        }

        return new ArrayList<>(items.values());
    }

    private void collectMemberCompletions(
            StackFrame frame,
            String receiverExpr,
            String prefixLower,
            Map<String, Types.CompletionItem> items
    ) {
        if (containsAssignmentOrIncrement(receiverExpr)) {
            return;
        }
        try {
            Value val = evaluator.evaluateSync(receiverExpr, frame);
            if (val instanceof ArrayReference) {
                addIfMatches(items, "length", "length", "field", prefixLower, "1_length");
                return;
            }
            if (val instanceof ObjectReference obj) {
                collectTypeMembers(obj.referenceType(), false, prefixLower, items);
                return;
            }
        } catch (Exception ignored) {
            // Fall through to static type lookup
        }
        ReferenceType staticType = evaluator.resolveTypeSync(receiverExpr, frame);
        if (staticType != null) {
            collectTypeMembers(staticType, true, prefixLower, items);
        }
    }

    private static void collectTypeMembers(
            ReferenceType type,
            boolean staticOnly,
            String prefixLower,
            Map<String, Types.CompletionItem> items
    ) {
        if (type == null) {
            return;
        }
        for (Field f : type.allFields()) {
            if (f.isSynthetic()) continue;
            if (staticOnly && !f.isStatic()) continue;
            addIfMatches(items, f.name(), f.name(), "field", prefixLower, "2_" + f.name());
        }
        for (Method m : type.allMethods()) {
            if (m.isSynthetic() || m.isBridge() || m.isConstructor() || m.isStaticInitializer()) continue;
            if (staticOnly && !m.isStatic()) continue;
            String name = m.name();
            String insert = m.argumentTypeNames().isEmpty() ? (name + "()") : (name + "(");
            String label = name + "(" + formatParamSummary(m.argumentTypeNames()) + ")";
            addIfMatches(items, label, insert, "method", prefixLower, "3_" + name);
        }
    }

    private static void addIfMatches(
            Map<String, Types.CompletionItem> items,
            String label,
            String text,
            String type,
            String prefixLower,
            String sortText
    ) {
        if (!prefixLower.isEmpty() && !label.toLowerCase(Locale.ROOT).startsWith(prefixLower)) {
            return;
        }
        items.computeIfAbsent(label, k -> {
            Types.CompletionItem item = new Types.CompletionItem(label, text);
            item.type = type;
            item.sortText = sortText;
            return item;
        });
    }

    private static String formatParamSummary(List<String> paramTypes) {
        if (paramTypes == null || paramTypes.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < paramTypes.size(); i++) {
            if (i > 0) sb.append(", ");
            String t = paramTypes.get(i);
            int dot = t.lastIndexOf('.');
            sb.append(dot >= 0 ? t.substring(dot + 1) : t);
        }
        return sb.toString();
    }

    private static String extractReceiverExpression(String beforeDot) {
        if (beforeDot.isEmpty()) {
            return "";
        }
        int i = beforeDot.length() - 1;
        int parenDepth = 0;
        int bracketDepth = 0;
        while (i >= 0) {
            char c = beforeDot.charAt(i);
            if (c == ')') parenDepth++;
            else if (c == '(') {
                if (parenDepth == 0) break;
                parenDepth--;
            } else if (c == ']') bracketDepth++;
            else if (c == '[') {
                if (bracketDepth == 0) break;
                bracketDepth--;
            } else if (parenDepth == 0 && bracketDepth == 0
                    && !Character.isJavaIdentifierPart(c) && c != '.') {
                break;
            }
            i--;
        }
        return beforeDot.substring(i + 1).trim();
    }

    private static boolean containsAssignmentOrIncrement(String expr) {
        if (expr.contains("++") || expr.contains("--")) {
            return true;
        }
        for (int i = 0; i < expr.length(); i++) {
            if (expr.charAt(i) == '=') {
                char prev = i > 0 ? expr.charAt(i - 1) : '\0';
                char next = i + 1 < expr.length() ? expr.charAt(i + 1) : '\0';
                if (prev != '=' && prev != '!' && prev != '<' && prev != '>' && next != '=') {
                    return true;
                }
            }
        }
        return false;
    }

    private static int computeOffset(String text, int line, int column) {
        if (line <= 1) {
            return Math.max(0, column - 1);
        }
        int curLine = 1;
        int idx = 0;
        while (idx < text.length() && curLine < line) {
            if (text.charAt(idx) == '\n') {
                curLine++;
            }
            idx++;
        }
        return Math.min(text.length(), idx + Math.max(0, column - 1));
    }
}
