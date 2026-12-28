package dev.kblang.semantic;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;

import dev.kblang.api.inlay.BytecodeParameterNameParser;
import dev.kblang.api.inlay.ParameterHintPolicy;
import dev.kblang.api.inlay.SourceParameterNameParser;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.ModuleElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fast, zero-dependency parameter name resolver for compiled {@code .class} files (JARs &amp; JDK modules).
 * <p>
 * {@code javac} only reads Java 8 {@code MethodParameters} ({@code -parameters}), so JARs compiled with
 * {@code -g} report {@code arg0, arg1, ...} even though real parameter names exist in {@code LocalVariableTable}.
 * This reader parses {@code MethodParameters} and {@code LocalVariableTable} directly from bytecode (&lt;0.2ms,
 * no decompilation) and falls back to {@code -sources.jar} / JDK {@code src.zip} when available.
 */
final class ClassParameterNameReader {

    private static final int ACC_STATIC = 0x0008;

    private static final int MAX_CLASS_CACHE = 2048;
    private final Map<String, Map<String, List<String>>> classCache = new ConcurrentHashMap<>();
    private final Set<String> sourceLoadedClasses = ConcurrentHashMap.newKeySet();

    void clearCache() {
        classCache.clear();
        sourceLoadedClasses.clear();
    }

    /**
     * Resolves real parameter names for {@code exec}, returning a list of the exact same size as
     * {@code exec.getParameters()}. Falls back to {@code javac}'s parameter names when unavailable.
     */
    List<String> resolveParameterNames(
            JavaCompilerEngine.AnalysisSession session,
            JarSourceResolver jarSourceResolver,
            ExecutableElement exec
    ) {
        List<? extends VariableElement> params = exec.getParameters();
        if (params.isEmpty()) {
            return List.of();
        }
        List<String> defaults = new ArrayList<>(params.size());
        boolean needsLookup = false;
        for (VariableElement p : params) {
            String n = p.getSimpleName().toString();
            defaults.add(n);
            if (isSyntheticArgName(n)) {
                needsLookup = true;
            }
        }
        if (!needsLookup || session == null) {
            return defaults;
        }
        if (!(exec.getEnclosingElement() instanceof TypeElement owner)) {
            return defaults;
        }

        String binaryName = session.elements().getBinaryName(owner).toString();
        if (classCache.size() > MAX_CLASS_CACHE) {
            classCache.clear();
            sourceLoadedClasses.clear();
        }
        Map<String, List<String>> methodMap = classCache.computeIfAbsent(binaryName,
                bn -> loadBytecodeParameterNamesForClass(session, owner, bn));

        String methodName = exec.getKind() == ElementKind.CONSTRUCTOR
                ? "<init>"
                : exec.getSimpleName().toString();
        String desc = toJvmDescriptor(exec, session.types(), session.elements());
        List<String> found = methodMap.get(methodName + desc);
        if (found == null) {
            String simpleName = exec.getKind() == ElementKind.CONSTRUCTOR
                    ? owner.getSimpleName().toString()
                    : methodName;
            String typedSourceKey = buildTypedSourceKey(simpleName, params, session.types());
            found = methodMap.get(typedSourceKey);
            if (found == null) {
                found = methodMap.get(simpleName + "#" + params.size());
            }
            // Interface abstract methods (e.g. List.add, Map.put) have no LocalVariableTable even when
            // default/static methods on the same interface do: lazily load real -sources.jar / src.zip.
            if (found == null && jarSourceResolver != null && sourceLoadedClasses.add(binaryName)) {
                try {
                    Optional<String> src = readRealSourceIfAvailable(session, jarSourceResolver, owner, binaryName);
                    src.ifPresent(content -> methodMap.putAll(parseSourceParameterNames(content)));
                } catch (Exception e) {
                    System.err.println("[kb-java-server] Failed to read source parameter names for " + binaryName + ": " + e.getMessage());
                }
                found = methodMap.get(typedSourceKey);
                if (found == null) {
                    found = methodMap.get(simpleName + "#" + params.size());
                }
            }
        }
        if (found != null && found.size() == params.size()) {
            List<String> merged = new ArrayList<>(params.size());
            for (int i = 0; i < params.size(); i++) {
                String candidate = found.get(i);
                merged.add(candidate != null && !candidate.isBlank() ? candidate : defaults.get(i));
            }
            return merged;
        }
        return defaults;
    }

    static boolean isSyntheticArgName(String name) {
        return ParameterHintPolicy.isSyntheticParameterName(name);
    }

    private Map<String, List<String>> loadBytecodeParameterNamesForClass(
            JavaCompilerEngine.AnalysisSession session,
            TypeElement owner,
            String binaryName
    ) {
        Map<String, List<String>> result = new ConcurrentHashMap<>();
        try {
            byte[] classBytes = readClassBytes(session, owner, binaryName);
            if (classBytes != null) {
                result.putAll(parseBytecodeParameterNames(classBytes));
            }
        } catch (Exception e) {
            System.err.println("[kb-java-server] Failed to parse bytecode parameter names for " + binaryName + ": " + e.getMessage());
        }
        return result;
    }

    private static byte[] readClassBytes(
            JavaCompilerEngine.AnalysisSession session,
            TypeElement owner,
            String binaryName
    ) throws IOException {
        JavaFileObject classFile = session.fileManager().getJavaFileForInput(
                StandardLocation.CLASS_PATH, binaryName, JavaFileObject.Kind.CLASS);
        if (classFile != null) {
            try (InputStream is = classFile.openInputStream()) {
                return is.readAllBytes();
            }
        }
        ModuleElement mod = session.elements().getModuleOf(owner);
        if (mod != null && !mod.isUnnamed()) {
            String internalPath = binaryName.replace('.', '/') + ".class";
            FileSystem jrtFs = FileSystems.getFileSystem(URI.create("jrt:/"));
            Path p = jrtFs.getPath("modules", mod.getQualifiedName().toString(), internalPath);
            if (Files.exists(p)) {
                return Files.readAllBytes(p);
            }
        }
        for (Set<JavaFileManager.Location> modSet :
                session.fileManager().listLocationsForModules(StandardLocation.SYSTEM_MODULES)) {
            for (JavaFileManager.Location modLoc : modSet) {
                JavaFileObject jdkClass = session.fileManager().getJavaFileForInput(
                        modLoc, binaryName, JavaFileObject.Kind.CLASS);
                if (jdkClass != null) {
                    try (InputStream is = jdkClass.openInputStream()) {
                        return is.readAllBytes();
                    }
                }
            }
        }
        return null;
    }

    private static Optional<String> readRealSourceIfAvailable(
            JavaCompilerEngine.AnalysisSession session,
            JarSourceResolver jarSourceResolver,
            TypeElement owner,
            String binaryName
    ) throws IOException {
        JavaFileObject classFile = session.fileManager().getJavaFileForInput(
                StandardLocation.CLASS_PATH, binaryName, JavaFileObject.Kind.CLASS);
        if (classFile != null) {
            String raw = classFile.toUri().toString();
            if (raw.startsWith("jar:file:")) {
                int bang = raw.indexOf("!/");
                if (bang > 0) {
                    Path jarPath = Path.of(URI.create(raw.substring("jar:".length(), bang)));
                    String kbJarUri = JarSourceResolver.toJarUri(jarPath, raw.substring(bang + 2));
                    var res = jarSourceResolver.resolveFromSourcesOnly(kbJarUri);
                    if (res.isPresent()) {
                        return Optional.of(res.get().getContent());
                    }
                }
            }
        }
        ModuleElement mod = session.elements().getModuleOf(owner);
        if (mod != null && !mod.isUnnamed()) {
            String jrtUri = JarSourceResolver.toJrtUri(
                    mod.getQualifiedName().toString(), binaryName.replace('.', '/') + ".class");
            var res = jarSourceResolver.resolveFromSourcesOnly(jrtUri);
            if (res.isPresent()) {
                return Optional.of(res.get().getContent());
            }
        }
        return Optional.empty();
    }

    /**
     * Parses JVM {@code .class} bytes to extract parameter names from {@code MethodParameters} and
     * {@code Code -> LocalVariableTable}. Key format: {@code methodName + descriptor}.
     */
    static Map<String, List<String>> parseBytecodeParameterNames(byte[] classBytes) throws IOException {
        return BytecodeParameterNameParser.parse(classBytes);
    }

    private static Map<String, List<String>> parseSourceParameterNames(String sourceContent) {
        return SourceParameterNameParser.parse(sourceContent);
    }

    private static String buildTypedSourceKey(String simpleName, List<? extends VariableElement> params, Types types) {
        StringBuilder sb = new StringBuilder(simpleName).append('(');
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(normalizeMirrorSimpleName(params.get(i).asType(), types));
        }
        sb.append(')');
        return sb.toString();
    }

    private static String normalizeMirrorSimpleName(TypeMirror type, Types types) {
        if (type == null) return "";
        if (type.getKind().isPrimitive()) {
            return type.toString();
        }
        if (type instanceof ArrayType at) {
            return normalizeMirrorSimpleName(at.getComponentType(), types) + "[]";
        }
        if (type instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
            return te.getSimpleName().toString();
        }
        return SourceParameterNameParser.normalizeTypeName(type.toString());
    }

    private static String toJvmDescriptor(ExecutableElement exec, Types types, Elements elements) {
        StringBuilder sb = new StringBuilder("(");
        for (VariableElement param : exec.getParameters()) {
            appendTypeDescriptor(sb, param.asType(), types, elements);
        }
        sb.append(')');
        if (exec.getKind() == ElementKind.CONSTRUCTOR) {
            sb.append('V');
        } else {
            appendTypeDescriptor(sb, exec.getReturnType(), types, elements);
        }
        return sb.toString();
    }

    private static void appendTypeDescriptor(StringBuilder sb, TypeMirror rawType, Types types, Elements elements) {
        TypeMirror t = rawType;
        if (t == null) {
            sb.append("Ljava/lang/Object;");
            return;
        }
        if (t.getKind() == TypeKind.VOID) {
            sb.append('V');
            return;
        }
        if (t.getKind().isPrimitive()) {
            sb.append(switch (t.getKind()) {
                case BOOLEAN -> "Z";
                case BYTE -> "B";
                case CHAR -> "C";
                case SHORT -> "S";
                case INT -> "I";
                case LONG -> "J";
                case FLOAT -> "F";
                case DOUBLE -> "D";
                default -> "Ljava/lang/Object;";
            });
            return;
        }
        try {
            t = types.erasure(t);
        } catch (Exception ignored) {
        }
        if (t instanceof ArrayType at) {
            sb.append('[');
            appendTypeDescriptor(sb, at.getComponentType(), types, elements);
            return;
        }
        if (t instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
            sb.append('L')
                    .append(elements.getBinaryName(te).toString().replace('.', '/'))
                    .append(';');
            return;
        }
        sb.append("Ljava/lang/Object;");
    }
}
