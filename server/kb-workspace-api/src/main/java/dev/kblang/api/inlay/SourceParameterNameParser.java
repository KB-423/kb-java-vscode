package dev.kblang.api.inlay;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shared parser that extracts real method/constructor parameter names from actual {@code .java}
 * source text (e.g. {@code -sources.jar} or JDK {@code src.zip}) using {@code javac}'s syntax tree.
 * <p>
 * Used by both Java ({@code kb-semantic-core}) and Kotlin ({@code kb-kotlin-k2}) when calling
 * Java interface abstract methods that carry neither {@code MethodParameters} nor {@code LocalVariableTable}.
 */
public final class SourceParameterNameParser {

    private SourceParameterNameParser() {
    }

    /**
     * Parses Java source text and returns parameter name lists keyed strictly by
     * {@code simpleName(Type1,Type2)} (overload-disambiguated). Ambiguous keys that
     * collide after type normalization within the same source file are omitted.
     */
    public static Map<String, List<String>> parse(String sourceContent) {
        Map<String, List<String>> map = new HashMap<>();
        Set<String> ambiguousKeys = new HashSet<>();
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null || sourceContent == null || sourceContent.isBlank()) {
            return map;
        }
        JavaFileObject fileObj = new SimpleJavaFileObject(
                URI.create("string:///ParamNames.java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return sourceContent;
            }
        };
        try {
            JavacTask task = (JavacTask) compiler.getTask(null, null, d -> {}, List.of(), null, List.of(fileObj));
            for (CompilationUnitTree unit : task.parse()) {
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitMethod(MethodTree node, Void unused) {
                        List<? extends VariableTree> params = node.getParameters();
                        if (!params.isEmpty()) {
                            List<String> names = new ArrayList<>(params.size());
                            StringBuilder typeSig = new StringBuilder();
                            for (int i = 0; i < params.size(); i++) {
                                VariableTree vt = params.get(i);
                                names.add(vt.getName().toString());
                                if (i > 0) typeSig.append(',');
                                typeSig.append(normalizeTypeName(vt.getType() != null ? vt.getType().toString() : ""));
                            }
                            String key = node.getName().toString() + "(" + typeSig + ")";
                            if (!ambiguousKeys.contains(key)) {
                                if (map.containsKey(key)) {
                                    map.remove(key);
                                    ambiguousKeys.add(key);
                                } else {
                                    map.put(key, names);
                                }
                            }
                        }
                        return super.visitMethod(node, unused);
                    }
                }.scan(unit, null);
            }
        } catch (Exception e) {
            System.err.println("[kb-workspace-api] SourceParameterNameParser failed: " + e.getMessage());
        }
        return map;
    }

    public static String normalizeTypeName(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.trim();
        while (s.startsWith("@")) {
            int sp = s.indexOf(' ');
            if (sp < 0) break;
            s = s.substring(sp + 1).trim();
        }
        int lt = s.indexOf('<');
        if (lt >= 0) {
            int gt = s.lastIndexOf('>');
            s = gt > lt ? s.substring(0, lt) + s.substring(gt + 1) : s.substring(0, lt);
        }
        s = s.replace("...", "[]").replaceAll("\\s+", "");
        int dot = s.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < s.length()) {
            s = s.substring(dot + 1);
        }
        return s;
    }
}
