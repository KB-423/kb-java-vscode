package dev.kblang.kotlin;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.plugin.SharedDocumentStore;
import dev.kblang.api.plugin.VirtualJavaStub;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Generates lightweight in-memory {@link VirtualJavaStub} sources from Kotlin files so {@code javac}
 * can resolve uncompiled Kotlin classes, objects, and top-level {@code *Kt} facade functions
 * in mixed Java/Kotlin modules.
 */
final class KotlinJavaStubGenerator {

    private static final Pattern PACKAGE_PATTERN = Pattern.compile("^\\s*package\\s+([A-Za-z0-9_.]+)");
    private static final Pattern CLASS_PATTERN = Pattern.compile(
            "^\\s*(?:(?:public|internal|open|abstract|sealed|data|final|enum)\\s+)*(class|interface|object)\\s+([A-Za-z_][A-Za-z0-9_]*)"
    );
    private static final Pattern TOP_LEVEL_FUN_PATTERN = Pattern.compile(
            "^(?:(?:public|internal|inline|suspend|tailrec|infix|operator)\\s+)*fun\\s+(?:<[^>]+>\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s*\\(([^)]*)\\)(?:\\s*:\\s*([A-Za-z0-9_?.<> ,]+))?"
    );

    private KotlinJavaStubGenerator() {
    }

    static List<VirtualJavaStub> generateForModule(ModuleInfo module, SharedDocumentStore docs) {
        if (module == null || module.getSourceRoots() == null) {
            return List.of();
        }
        List<VirtualJavaStub> stubs = new ArrayList<>();
        for (String rootStr : module.getSourceRoots()) {
            Path root = Path.of(rootStr);
            if (!Files.isDirectory(root)) continue;
            try (Stream<Path> walk = Files.walk(root)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".kt"))
                        .forEach(ktFile -> {
                            String content = docs != null
                                    ? docs.readCurrentContent(ktFile.toUri())
                                    : readQuietly(ktFile);
                            if (content != null && !content.isBlank()) {
                                stubs.addAll(generateForFile(ktFile, content));
                            }
                        });
            } catch (IOException ignored) {
            }
        }
        return stubs;
    }

    static List<VirtualJavaStub> generateForFile(Path ktFile, String content) {
        List<VirtualJavaStub> out = new ArrayList<>();
        String[] lines = content.replace("\r\n", "\n").split("\n", -1);
        String pkg = "";
        List<String> topLevelMethods = new ArrayList<>();
        Map<String, Integer> facadeLines = new LinkedHashMap<>();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (pkg.isEmpty()) {
                Matcher pm = PACKAGE_PATTERN.matcher(line);
                if (pm.find()) {
                    pkg = pm.group(1);
                    continue;
                }
            }
            Matcher cm = CLASS_PATTERN.matcher(line);
            if (cm.find() && !line.startsWith(" ") && !line.startsWith("\t")) {
                String kind = cm.group(1);
                String name = cm.group(2);
                String fqn = pkg.isEmpty() ? name : pkg + "." + name;
                String javaKind = "interface".equals(kind) ? "interface" : "class";
                StringBuilder sb = new StringBuilder();
                if (!pkg.isEmpty()) sb.append("package ").append(pkg).append(";\n\n");
                sb.append("public ").append(javaKind).append(" ").append(name).append(" {\n");
                if ("object".equals(kind)) {
                    sb.append("    public static final ").append(name).append(" INSTANCE = new ").append(name).append("();\n");
                }
                sb.append("}\n");
                String src = sb.toString();
                out.add(new VirtualJavaStub(fqn, pkg, src, ktFile.toUri(), Map.of(name, i), sha256(src)));
                continue;
            }
            Matcher fm = TOP_LEVEL_FUN_PATTERN.matcher(line);
            if (fm.find()) {
                String fnName = fm.group(1);
                String rawParams = fm.group(2) != null ? fm.group(2).trim() : "";
                String rawRet = fm.group(3) != null ? fm.group(3).trim() : "Unit";
                String javaRet = mapKotlinTypeToJava(rawRet);
                String javaParams = mapParamsToJava(rawParams);
                topLevelMethods.add("    public static " + javaRet + " " + fnName + "(" + javaParams + ") { throw new RuntimeException(\"Stub\"); }");
                facadeLines.putIfAbsent(fnName, i);
            }
        }

        if (!topLevelMethods.isEmpty()) {
            String fileName = ktFile.getFileName().toString();
            String base = fileName.endsWith(".kt") ? fileName.substring(0, fileName.length() - 3) : fileName;
            String facadeName = Character.toUpperCase(base.charAt(0)) + base.substring(1) + "Kt";
            String fqn = pkg.isEmpty() ? facadeName : pkg + "." + facadeName;
            StringBuilder sb = new StringBuilder();
            if (!pkg.isEmpty()) sb.append("package ").append(pkg).append(";\n\n");
            sb.append("public final class ").append(facadeName).append(" {\n");
            for (String m : topLevelMethods) {
                sb.append(m).append("\n");
            }
            sb.append("}\n");
            String src = sb.toString();
            out.add(new VirtualJavaStub(fqn, pkg, src, ktFile.toUri(), facadeLines, sha256(src)));
        }
        return out;
    }

    private static String mapParamsToJava(String rawParams) {
        if (rawParams.isEmpty()) return "";
        String[] parts = rawParams.split(",");
        List<String> mapped = new ArrayList<>();
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            int eq = part.indexOf('=');
            if (eq >= 0) part = part.substring(0, eq).trim();
            int colon = part.indexOf(':');
            if (colon > 0) {
                String pName = part.substring(0, colon).replace("vararg ", "").trim();
                String pType = mapKotlinTypeToJava(part.substring(colon + 1).trim());
                mapped.add(pType + " " + pName);
            } else {
                mapped.add("Object arg" + i);
            }
        }
        return String.join(", ", mapped);
    }

    private static String mapKotlinTypeToJava(String kt) {
        String clean = kt.endsWith("?") ? kt.substring(0, kt.length() - 1).trim() : kt.trim();
        return switch (clean) {
            case "Unit" -> "void";
            case "Int" -> kt.endsWith("?") ? "Integer" : "int";
            case "Long" -> kt.endsWith("?") ? "Long" : "long";
            case "Double" -> kt.endsWith("?") ? "Double" : "double";
            case "Float" -> kt.endsWith("?") ? "Float" : "float";
            case "Boolean" -> kt.endsWith("?") ? "Boolean" : "boolean";
            case "Short" -> kt.endsWith("?") ? "Short" : "short";
            case "Byte" -> kt.endsWith("?") ? "Byte" : "byte";
            case "Char" -> kt.endsWith("?") ? "Character" : "char";
            case "Any" -> "Object";
            case "String" -> "String";
            default -> "Object";
        };
    }

    private static String readQuietly(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }
}
