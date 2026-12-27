package dev.kblang.semantic;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;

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

    void clearCache() {
        classCache.clear();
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
        }
        Map<String, List<String>> methodMap = classCache.computeIfAbsent(binaryName,
                bn -> loadParameterNamesForClass(session, jarSourceResolver, owner, bn));
        if (methodMap.isEmpty()) {
            return defaults;
        }

        String methodName = exec.getKind() == ElementKind.CONSTRUCTOR
                ? "<init>"
                : exec.getSimpleName().toString();
        String desc = toJvmDescriptor(exec, session.types(), session.elements());
        List<String> found = methodMap.get(methodName + desc);
        if (found == null) {
            // Fallback key used by source-based extraction: simpleName#paramCount
            String simpleName = exec.getKind() == ElementKind.CONSTRUCTOR
                    ? owner.getSimpleName().toString()
                    : methodName;
            found = methodMap.get(simpleName + "#" + params.size());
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
        if (name == null || !name.startsWith("arg") || name.length() <= 3) {
            return false;
        }
        for (int i = 3; i < name.length(); i++) {
            if (!Character.isDigit(name.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private Map<String, List<String>> loadParameterNamesForClass(
            JavaCompilerEngine.AnalysisSession session,
            JarSourceResolver jarSourceResolver,
            TypeElement owner,
            String binaryName
    ) {
        Map<String, List<String>> result = new HashMap<>();
        try {
            // 1. Fast path: read bytecode LocalVariableTable / MethodParameters directly (<0.2ms)
            byte[] classBytes = readClassBytes(session, owner, binaryName);
            if (classBytes != null) {
                result.putAll(parseBytecodeParameterNames(classBytes));
            }
            // 2. Fallback: if bytecode had no debug info (e.g. compiled with -g:none), check real -sources.jar / src.zip
            if (result.isEmpty() && jarSourceResolver != null) {
                Optional<String> src = readRealSourceIfAvailable(session, jarSourceResolver, owner, binaryName);
                src.ifPresent(content -> result.putAll(parseSourceParameterNames(content)));
            }
        } catch (Exception ignored) {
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
        Map<String, List<String>> out = new HashMap<>();
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(classBytes));
        if (in.readInt() != 0xCAFEBABE) {
            return out;
        }
        in.readUnsignedShort(); // minor
        in.readUnsignedShort(); // major

        int cpCount = in.readUnsignedShort();
        String[] utf8 = new String[cpCount];
        for (int i = 1; i < cpCount; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> utf8[i] = in.readUTF();
                case 3, 4 -> in.skipBytes(4);
                case 5, 6 -> {
                    in.skipBytes(8);
                    i++; // 8-byte constants occupy 2 CP slots
                }
                case 7, 8, 16, 19, 20 -> in.skipBytes(2);
                case 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
                case 15 -> in.skipBytes(3);
                default -> {
                    return out; // unknown constant pool tag
                }
            }
        }

        in.readUnsignedShort(); // access_flags
        in.readUnsignedShort(); // this_class
        in.readUnsignedShort(); // super_class

        int interfacesCount = in.readUnsignedShort();
        in.skipBytes(interfacesCount * 2);

        int fieldsCount = in.readUnsignedShort();
        for (int i = 0; i < fieldsCount; i++) {
            in.skipBytes(6); // access, name, descriptor
            skipAttributes(in);
        }

        int methodsCount = in.readUnsignedShort();
        for (int i = 0; i < methodsCount; i++) {
            int access = in.readUnsignedShort();
            String name = utf8[in.readUnsignedShort()];
            String desc = utf8[in.readUnsignedShort()];
            int attrCount = in.readUnsignedShort();

            boolean isStatic = (access & ACC_STATIC) != 0;
            int[] paramSlots = computeParameterSlots(desc, isStatic);
            String[] fromMethodParams = null;
            String[] fromLvt = null;

            for (int a = 0; a < attrCount; a++) {
                String attrName = utf8[in.readUnsignedShort()];
                int attrLen = in.readInt();
                if ("MethodParameters".equals(attrName) && paramSlots.length > 0) {
                    int count = in.readUnsignedByte();
                    String[] names = new String[count];
                    for (int p = 0; p < count; p++) {
                        int nameIdx = in.readUnsignedShort();
                        in.readUnsignedShort(); // param access flags
                        if (nameIdx > 0 && nameIdx < utf8.length) {
                            names[p] = utf8[nameIdx];
                        }
                    }
                    if (count == paramSlots.length) {
                        fromMethodParams = names;
                    }
                } else if ("Code".equals(attrName) && paramSlots.length > 0) {
                    fromLvt = parseCodeAttributeForLvt(in, attrLen, utf8, paramSlots);
                } else {
                    skipFully(in, attrLen);
                }
            }

            if (paramSlots.length > 0 && name != null && desc != null) {
                String[] chosen = hasAnyValidName(fromMethodParams) ? fromMethodParams
                        : (hasAnyValidName(fromLvt) ? fromLvt : null);
                if (chosen != null) {
                    List<String> list = new ArrayList<>(chosen.length);
                    for (String n : chosen) {
                        list.add(n);
                    }
                    out.put(name + desc, list);
                }
            }
        }
        return out;
    }

    private static String[] parseCodeAttributeForLvt(
            DataInputStream in,
            int attrLen,
            String[] utf8,
            int[] paramSlots
    ) throws IOException {
        byte[] buf = in.readNBytes(attrLen);
        DataInputStream codeIn = new DataInputStream(new ByteArrayInputStream(buf));
        codeIn.skipBytes(4); // max_stack, max_locals
        int codeLen = codeIn.readInt();
        skipFully(codeIn, codeLen);
        int exLen = codeIn.readUnsignedShort();
        skipFully(codeIn, exLen * 8);

        int subAttrCount = codeIn.readUnsignedShort();
        String[] result = new String[paramSlots.length];
        int[] bestStartPc = new int[paramSlots.length];
        java.util.Arrays.fill(bestStartPc, Integer.MAX_VALUE);

        Map<Integer, Integer> slotToParamIdx = new HashMap<>();
        for (int i = 0; i < paramSlots.length; i++) {
            slotToParamIdx.put(paramSlots[i], i);
        }

        for (int s = 0; s < subAttrCount; s++) {
            String subName = utf8[codeIn.readUnsignedShort()];
            int subLen = codeIn.readInt();
            if ("LocalVariableTable".equals(subName)) {
                int lvtCount = codeIn.readUnsignedShort();
                for (int j = 0; j < lvtCount; j++) {
                    int startPc = codeIn.readUnsignedShort();
                    codeIn.readUnsignedShort(); // length
                    int nameIdx = codeIn.readUnsignedShort();
                    codeIn.readUnsignedShort(); // descriptor
                    int slot = codeIn.readUnsignedShort();
                    Integer paramIdx = slotToParamIdx.get(slot);
                    if (paramIdx != null && startPc < bestStartPc[paramIdx]
                            && nameIdx > 0 && nameIdx < utf8.length) {
                        String varName = utf8[nameIdx];
                        if (varName != null && !varName.isBlank() && !"this".equals(varName)) {
                            result[paramIdx] = varName;
                            bestStartPc[paramIdx] = startPc;
                        }
                    }
                }
            } else {
                skipFully(codeIn, subLen);
            }
        }
        return result;
    }

    private static int[] computeParameterSlots(String descriptor, boolean isStatic) {
        if (descriptor == null || !descriptor.startsWith("(")) {
            return new int[0];
        }
        int end = descriptor.indexOf(')');
        if (end <= 1) {
            return new int[0];
        }
        List<Integer> slots = new ArrayList<>();
        int slot = isStatic ? 0 : 1;
        int i = 1;
        while (i < end) {
            char c = descriptor.charAt(i);
            slots.add(slot);
            if (c == 'J' || c == 'D') {
                slot += 2;
                i++;
            } else if (c == 'L') {
                int semi = descriptor.indexOf(';', i);
                if (semi < 0 || semi >= end) {
                    break;
                }
                slot++;
                i = semi + 1;
            } else if (c == '[') {
                while (i < end && descriptor.charAt(i) == '[') {
                    i++;
                }
                if (i < end && descriptor.charAt(i) == 'L') {
                    int semi = descriptor.indexOf(';', i);
                    if (semi < 0 || semi >= end) {
                        break;
                    }
                    i = semi + 1;
                } else {
                    i++;
                }
                slot++;
            } else {
                slot++;
                i++;
            }
        }
        int[] arr = new int[slots.size()];
        for (int k = 0; k < slots.size(); k++) {
            arr[k] = slots.get(k);
        }
        return arr;
    }

    private static boolean hasAnyValidName(String[] names) {
        if (names == null) return false;
        for (String n : names) {
            if (n != null && !n.isBlank()) return true;
        }
        return false;
    }

    private static void skipAttributes(DataInputStream in) throws IOException {
        int attrCount = in.readUnsignedShort();
        for (int i = 0; i < attrCount; i++) {
            in.readUnsignedShort(); // name index
            int len = in.readInt();
            skipFully(in, len);
        }
    }

    private static void skipFully(DataInputStream in, int n) throws IOException {
        int remaining = n;
        while (remaining > 0) {
            int skipped = in.skipBytes(remaining);
            if (skipped <= 0) {
                break;
            }
            remaining -= skipped;
        }
    }

    private static Map<String, List<String>> parseSourceParameterNames(String sourceContent) {
        Map<String, List<String>> map = new HashMap<>();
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
                            for (VariableTree vt : params) {
                                names.add(vt.getName().toString());
                            }
                            map.putIfAbsent(node.getName().toString() + "#" + params.size(), names);
                        }
                        return super.visitMethod(node, unused);
                    }
                }.scan(unit, null);
            }
        } catch (Exception ignored) {
        }
        return map;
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
