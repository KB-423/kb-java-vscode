package dev.kblang.api.inlay;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Zero-dependency JVM {@code .class} bytecode parser that extracts method parameter names
 * from {@code MethodParameters} ({@code -parameters}) and {@code Code -> LocalVariableTable} ({@code -g}).
 * <p>
 * Shared by Java ({@code kb-semantic-core}) and Kotlin/KTS ({@code kb-kotlin-k2}) so calls to
 * Java libraries compiled without {@code -parameters} still resolve real parameter names.
 */
public final class BytecodeParameterNameParser {

    private static final int ACC_STATIC = 0x0008;

    private BytecodeParameterNameParser() {
    }

    /**
     * Parses JVM {@code .class} bytes and returns a map keyed by {@code methodName + descriptor}
     * (e.g. {@code "run(Ljava/lang/Class;[Ljava/lang/String;)Lorg/springframework/context/ConfigurableApplicationContext;"}).
     */
    public static Map<String, List<String>> parse(byte[] classBytes) throws IOException {
        Map<String, List<String>> out = new HashMap<>();
        if (classBytes == null || classBytes.length < 10) {
            return out;
        }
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

    /**
     * Looks up parameter names by {@code methodName + paramDescriptorPrefix} (ignoring return type),
     * falling back to a unique match by {@code methodName} and parameter count when unambiguous.
     */
    public static List<String> lookup(
            Map<String, List<String>> parsed,
            String methodName,
            String paramDescriptorPrefix,
            int paramCount
    ) {
        if (parsed == null || parsed.isEmpty() || methodName == null) {
            return null;
        }
        if (paramDescriptorPrefix != null && !paramDescriptorPrefix.isEmpty()) {
            String prefix = methodName + paramDescriptorPrefix;
            for (Map.Entry<String, List<String>> e : parsed.entrySet()) {
                if (e.getKey().startsWith(prefix) && e.getValue().size() == paramCount) {
                    return e.getValue();
                }
            }
        }
        List<String> uniqueMatch = null;
        String namePrefix = methodName + "(";
        for (Map.Entry<String, List<String>> e : parsed.entrySet()) {
            if (e.getKey().startsWith(namePrefix) && e.getValue().size() == paramCount) {
                if (uniqueMatch != null) {
                    return null; // ambiguous overload with same arity
                }
                uniqueMatch = e.getValue();
            }
        }
        return uniqueMatch;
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
        Arrays.fill(bestStartPc, Integer.MAX_VALUE);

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
}
