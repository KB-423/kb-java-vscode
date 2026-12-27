package dev.kblang.kotlin;

import dev.kblang.api.plugin.SharedJarIndex;
import kotlin.metadata.Attributes;
import kotlin.metadata.ClassKind;
import kotlin.metadata.KmClass;
import kotlin.metadata.KmClassifier;
import kotlin.metadata.KmConstructor;
import kotlin.metadata.KmDeclarationContainer;
import kotlin.metadata.KmFunction;
import kotlin.metadata.KmPackage;
import kotlin.metadata.KmProperty;
import kotlin.metadata.KmType;
import kotlin.metadata.KmTypeAlias;
import kotlin.metadata.KmTypeParameter;
import kotlin.metadata.KmTypeProjection;
import kotlin.metadata.KmValueParameter;
import kotlin.metadata.KmVariance;
import kotlin.metadata.Modality;
import kotlin.metadata.Visibility;
import kotlin.metadata.jvm.KotlinClassHeader;
import kotlin.metadata.jvm.KotlinClassMetadata;
import org.jetbrains.org.objectweb.asm.AnnotationVisitor;
import org.jetbrains.org.objectweb.asm.ClassReader;
import org.jetbrains.org.objectweb.asm.ClassVisitor;
import org.jetbrains.org.objectweb.asm.Opcodes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Renders IDEA-style Kotlin declaration stubs ({@code { /* compiled code *&#47; }}) directly from
 * {@code @kotlin.Metadata} bytecode annotations using {@code kotlin-metadata-jvm}.
 */
final class KotlinMetadataStubRenderer {

    private KotlinMetadataStubRenderer() {
    }

    /**
     * Reads {@code @kotlin.Metadata} from raw {@code .class} bytes without triggering full decompilation.
     */
    static Optional<KotlinClassMetadata> readMetadata(byte[] classBytes) {
        if (classBytes == null || classBytes.length < 16) {
            return Optional.empty();
        }
        try {
            MetadataCollector collector = new MetadataCollector();
            new ClassReader(classBytes).accept(
                    collector,
                    ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES
            );
            KotlinClassHeader header = collector.toHeader();
            if (header == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(KotlinClassMetadata.readLenient(header));
        } catch (Throwable ignored) {
            return Optional.empty();
        }
    }

    /**
     * If {@code classBytes} is a {@code MultiFileClassFacade} ({@code k=4}), returns its internal part
     * class names (e.g. {@code kotlin/math/MathKt__MathJVMKt}).
     */
    static List<String> extractMultiFilePartNames(byte[] classBytes) {
        Optional<KotlinClassMetadata> meta = readMetadata(classBytes);
        if (meta.isPresent() && meta.get() instanceof KotlinClassMetadata.MultiFileClassFacade facade) {
            return List.copyOf(facade.getPartClassNames());
        }
        return List.of();
    }

    /**
     * Extracts public top-level and extension functions/properties from {@code @kotlin.Metadata}
     * inside {@code FileFacade} / {@code MultiFileClassPart} bytecode for {@link SharedJarIndex}.
     */
    static List<SharedJarIndex.JarCallableEntry> extractPublicCallables(
            String internalClassPath,
            byte[] classBytes
    ) {
        Optional<KotlinClassMetadata> metaOpt = readMetadata(classBytes);
        if (metaOpt.isEmpty()) {
            return List.of();
        }
        KmPackage kmPkg = null;
        KotlinClassMetadata meta = metaOpt.get();
        if (meta instanceof KotlinClassMetadata.FileFacade facade) {
            kmPkg = facade.getKmPackage();
        } else if (meta instanceof KotlinClassMetadata.MultiFileClassPart part) {
            kmPkg = part.getKmPackage();
        }
        if (kmPkg == null) {
            return List.of();
        }
        String pkg = packageFromInternalPath(internalClassPath);
        List<SharedJarIndex.JarCallableEntry> out = new ArrayList<>();
        for (KmFunction fn : kmPkg.getFunctions()) {
            Visibility vis = Attributes.getVisibility(fn);
            if (vis != Visibility.PUBLIC && vis != Visibility.PROTECTED) {
                continue;
            }
            String name = fn.getName();
            if (name == null || name.isBlank() || name.startsWith("<")) {
                continue;
            }
            String receiverFqn = extractReceiverTypeFqn(fn.getReceiverParameterType());
            String fqn = pkg.isEmpty() ? name : pkg + "." + name;
            out.add(new SharedJarIndex.JarCallableEntry(name, pkg, fqn, receiverFqn, false));
        }
        for (KmProperty prop : kmPkg.getProperties()) {
            Visibility vis = Attributes.getVisibility(prop);
            if (vis != Visibility.PUBLIC && vis != Visibility.PROTECTED) {
                continue;
            }
            String name = prop.getName();
            if (name == null || name.isBlank() || name.startsWith("<")) {
                continue;
            }
            String receiverFqn = extractReceiverTypeFqn(prop.getReceiverParameterType());
            String fqn = pkg.isEmpty() ? name : pkg + "." + name;
            out.add(new SharedJarIndex.JarCallableEntry(name, pkg, fqn, receiverFqn, true));
        }
        return out;
    }

    private static String extractReceiverTypeFqn(KmType receiverType) {
        if (receiverType == null) {
            return "";
        }
        KmClassifier classifier = receiverType.getClassifier();
        if (classifier instanceof KmClassifier.Class cls) {
            return cls.getName().replace('/', '.');
        }
        if (classifier instanceof KmClassifier.TypeAlias alias) {
            return alias.getName().replace('/', '.');
        }
        return "";
    }

    /**
     * Renders a readable Kotlin declaration stub if {@code classBytes} carries supported
     * {@code @kotlin.Metadata}; returns {@link Optional#empty()} for plain Java classes.
     */
    static Optional<String> render(
            String internalClassPath,
            byte[] classBytes,
            Function<String, Optional<byte[]>> classEntryLoader
    ) {
        Optional<KotlinClassMetadata> metaOpt = readMetadata(classBytes);
        if (metaOpt.isEmpty()) {
            return Optional.empty();
        }
        KotlinClassMetadata meta = metaOpt.get();
        String pkg = packageFromInternalPath(internalClassPath);

        if (meta instanceof KotlinClassMetadata.Class clsMeta) {
            return Optional.of(renderClass(clsMeta.getKmClass(), classEntryLoader));
        }
        if (meta instanceof KotlinClassMetadata.FileFacade facadeMeta) {
            return Optional.of(renderPackage(pkg, List.of(facadeMeta.getKmPackage())));
        }
        if (meta instanceof KotlinClassMetadata.MultiFileClassPart partMeta) {
            return Optional.of(renderPackage(pkg, List.of(partMeta.getKmPackage())));
        }
        if (meta instanceof KotlinClassMetadata.MultiFileClassFacade multiMeta) {
            List<KmPackage> parts = new ArrayList<>();
            for (String partInternalName : multiMeta.getPartClassNames()) {
                String partPath = partInternalName.endsWith(".class")
                        ? partInternalName
                        : partInternalName + ".class";
                Optional<byte[]> partBytes = classEntryLoader.apply(partPath);
                if (partBytes.isPresent()) {
                    Optional<KotlinClassMetadata> partMeta = readMetadata(partBytes.get());
                    if (partMeta.isPresent()
                            && partMeta.get() instanceof KotlinClassMetadata.MultiFileClassPart part) {
                        parts.add(part.getKmPackage());
                    }
                }
            }
            if (!parts.isEmpty()) {
                return Optional.of(renderPackage(pkg, parts));
            }
        }
        return Optional.empty();
    }

    private static String renderClass(
            KmClass kmClass,
            Function<String, Optional<byte[]>> classEntryLoader
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("// Kotlin metadata stub (decompiled declaration)\n");
        String internalName = kmClass.getName();
        String pkg = packageFromInternalPath(internalName);
        if (!pkg.isEmpty()) {
            sb.append("package ").append(pkg).append("\n\n");
        }
        renderClassBody(sb, kmClass, "", classEntryLoader);
        return sb.toString();
    }

    private static void renderClassBody(
            StringBuilder sb,
            KmClass kmClass,
            String indent,
            Function<String, Optional<byte[]>> classEntryLoader
    ) {
        Map<Integer, String> typeParamNames = new HashMap<>();
        for (KmTypeParameter tp : kmClass.getTypeParameters()) {
            typeParamNames.put(tp.getId(), tp.getName());
        }

        StringBuilder header = new StringBuilder(indent);
        appendVisibility(header, Attributes.getVisibility(kmClass));
        ClassKind kind = Attributes.getKind(kmClass);
        Modality modality = Attributes.getModality(kmClass);
        if (kind == ClassKind.CLASS) {
            appendModality(header, modality, false);
        } else if (kind == ClassKind.INTERFACE && modality == Modality.SEALED) {
            header.append("sealed ");
        }
        if (Attributes.isExpect(kmClass)) header.append("expect ");
        if (Attributes.isExternal(kmClass)) header.append("external ");
        if (Attributes.isInner(kmClass)) header.append("inner ");
        if (Attributes.isData(kmClass)) header.append("data ");
        if (Attributes.isValue(kmClass)) header.append("value ");
        if (Attributes.isFunInterface(kmClass)) header.append("fun ");

        switch (kind) {
            case INTERFACE -> header.append("interface ");
            case ENUM_CLASS -> header.append("enum class ");
            case ANNOTATION_CLASS -> header.append("annotation class ");
            case OBJECT -> header.append("object ");
            case COMPANION_OBJECT -> header.append("companion object ");
            default -> header.append("class ");
        }

        String simpleName = simpleNameFromKmName(kmClass.getName());
        if (kind != ClassKind.COMPANION_OBJECT || !"Companion".equals(simpleName)) {
            header.append(simpleName);
        }
        appendTypeParameters(header, kmClass.getTypeParameters(), typeParamNames);

        KmConstructor primaryCtor = null;
        for (KmConstructor ctor : kmClass.getConstructors()) {
            if (!Attributes.isSecondary(ctor)) {
                primaryCtor = ctor;
                break;
            }
        }
        if (primaryCtor != null && kind != ClassKind.OBJECT && kind != ClassKind.COMPANION_OBJECT
                && kind != ClassKind.INTERFACE) {
            Visibility ctorVis = Attributes.getVisibility(primaryCtor);
            if (ctorVis != Visibility.PUBLIC) {
                header.append(" ");
                appendVisibility(header, ctorVis);
                header.append("constructor");
            }
            header.append("(");
            appendValueParameters(header, primaryCtor.getValueParameters(), typeParamNames);
            header.append(")");
        }

        List<String> supers = new ArrayList<>();
        for (KmType superType : kmClass.getSupertypes()) {
            String rendered = formatType(superType, typeParamNames);
            if (!"kotlin.Any".equals(rendered) && !"Any".equals(rendered)) {
                supers.add(rendered);
            }
        }
        if (!supers.isEmpty()) {
            header.append(" : ").append(String.join(", ", supers));
        }

        header.append(" {\n");
        sb.append(header);

        String memberIndent = indent + "    ";
        if (kind == ClassKind.ENUM_CLASS && !kmClass.getEnumEntries().isEmpty()) {
            sb.append(memberIndent)
                    .append(String.join(", ", kmClass.getEnumEntries()))
                    .append(";\n\n");
        }

        for (KmConstructor ctor : kmClass.getConstructors()) {
            if (Attributes.isSecondary(ctor)) {
                sb.append(memberIndent);
                appendVisibility(sb, Attributes.getVisibility(ctor));
                sb.append("constructor(");
                appendValueParameters(sb, ctor.getValueParameters(), typeParamNames);
                sb.append(") { /* compiled code */ }\n");
            }
        }

        renderContainerMembers(sb, kmClass, memberIndent, typeParamNames, kind == ClassKind.INTERFACE);

        String companionName = kmClass.getCompanionObject();
        if (companionName != null && !companionName.isBlank()) {
            String companionPath = kmClass.getName().replace('.', '$') + "$" + companionName + ".class";
            Optional<byte[]> companionBytes = classEntryLoader.apply(companionPath);
            if (companionBytes.isPresent()) {
                Optional<KotlinClassMetadata> compMeta = readMetadata(companionBytes.get());
                if (compMeta.isPresent() && compMeta.get() instanceof KotlinClassMetadata.Class compCls) {
                    sb.append("\n");
                    renderClassBody(sb, compCls.getKmClass(), memberIndent, classEntryLoader);
                }
            }
        }

        for (String nestedName : kmClass.getNestedClasses()) {
            if (nestedName == null || nestedName.isBlank() || nestedName.equals(companionName)) {
                continue;
            }
            String nestedPath = kmClass.getName().replace('.', '$') + "$" + nestedName + ".class";
            Optional<byte[]> nestedBytes = classEntryLoader.apply(nestedPath);
            if (nestedBytes.isPresent()) {
                Optional<KotlinClassMetadata> nestedMeta = readMetadata(nestedBytes.get());
                if (nestedMeta.isPresent() && nestedMeta.get() instanceof KotlinClassMetadata.Class nestedCls) {
                    sb.append("\n");
                    renderClassBody(sb, nestedCls.getKmClass(), memberIndent, classEntryLoader);
                }
            }
        }

        sb.append(indent).append("}\n");
    }

    private static String renderPackage(String pkg, List<KmPackage> packages) {
        StringBuilder sb = new StringBuilder();
        sb.append("// Kotlin metadata stub (decompiled declaration)\n");
        if (!pkg.isEmpty()) {
            sb.append("package ").append(pkg).append("\n\n");
        }
        for (KmPackage kmPackage : packages) {
            renderContainerMembers(sb, kmPackage, "", Map.of(), false);
        }
        return sb.toString();
    }

    private static void renderContainerMembers(
            StringBuilder sb,
            KmDeclarationContainer container,
            String indent,
            Map<Integer, String> outerTypeParams,
            boolean inInterface
    ) {
        for (KmTypeAlias alias : container.getTypeAliases()) {
            Map<Integer, String> tpMap = mergeTypeParams(outerTypeParams, alias.getTypeParameters());
            sb.append(indent);
            appendVisibility(sb, Attributes.getVisibility(alias));
            sb.append("typealias ").append(alias.getName());
            appendTypeParameters(sb, alias.getTypeParameters(), tpMap);
            sb.append(" = ").append(formatType(alias.getUnderlyingType(), tpMap)).append("\n");
        }

        for (KmProperty prop : container.getProperties()) {
            Map<Integer, String> tpMap = mergeTypeParams(outerTypeParams, prop.getTypeParameters());
            sb.append(indent);
            appendVisibility(sb, Attributes.getVisibility(prop));
            if (!inInterface) {
                appendModality(sb, Attributes.getModality(prop), false);
            }
            if (Attributes.isExpect(prop)) sb.append("expect ");
            if (Attributes.isExternal(prop)) sb.append("external ");
            if (Attributes.isConst(prop)) sb.append("const ");
            if (Attributes.isLateinit(prop)) sb.append("lateinit ");
            sb.append(Attributes.isVar(prop) ? "var " : "val ");
            if (!prop.getTypeParameters().isEmpty()) {
                appendTypeParameters(sb, prop.getTypeParameters(), tpMap);
                sb.append(" ");
            }
            if (prop.getReceiverParameterType() != null) {
                sb.append(formatType(prop.getReceiverParameterType(), tpMap)).append(".");
            }
            sb.append(prop.getName()).append(": ")
                    .append(formatType(prop.getReturnType(), tpMap)).append("\n");
        }

        for (KmFunction fn : container.getFunctions()) {
            Map<Integer, String> tpMap = mergeTypeParams(outerTypeParams, fn.getTypeParameters());
            sb.append(indent);
            appendVisibility(sb, Attributes.getVisibility(fn));
            Modality modality = Attributes.getModality(fn);
            if (!inInterface) {
                appendModality(sb, modality, false);
            }
            if (Attributes.isExpect(fn)) sb.append("expect ");
            if (Attributes.isExternal(fn)) sb.append("external ");
            if (Attributes.isInline(fn)) sb.append("inline ");
            if (Attributes.isTailrec(fn)) sb.append("tailrec ");
            if (Attributes.isSuspend(fn)) sb.append("suspend ");
            if (Attributes.isOperator(fn)) sb.append("operator ");
            if (Attributes.isInfix(fn)) sb.append("infix ");
            sb.append("fun ");
            if (!fn.getTypeParameters().isEmpty()) {
                appendTypeParameters(sb, fn.getTypeParameters(), tpMap);
                sb.append(" ");
            }
            if (fn.getReceiverParameterType() != null) {
                sb.append(formatType(fn.getReceiverParameterType(), tpMap)).append(".");
            }
            sb.append(fn.getName()).append("(");
            appendValueParameters(sb, fn.getValueParameters(), tpMap);
            sb.append("): ").append(formatType(fn.getReturnType(), tpMap));
            if (modality == Modality.ABSTRACT && inInterface) {
                sb.append("\n");
            } else {
                sb.append(" { /* compiled code */ }\n");
            }
        }
    }

    private static Map<Integer, String> mergeTypeParams(
            Map<Integer, String> outer,
            List<KmTypeParameter> inner
    ) {
        if (inner.isEmpty()) {
            return outer;
        }
        Map<Integer, String> merged = new HashMap<>(outer);
        for (KmTypeParameter tp : inner) {
            merged.put(tp.getId(), tp.getName());
        }
        return merged;
    }

    private static void appendVisibility(StringBuilder sb, Visibility vis) {
        if (vis == null || vis == Visibility.PUBLIC) {
            return;
        }
        switch (vis) {
            case INTERNAL -> sb.append("internal ");
            case PROTECTED -> sb.append("protected ");
            case PRIVATE, PRIVATE_TO_THIS -> sb.append("private ");
            default -> {
            }
        }
    }

    private static void appendModality(StringBuilder sb, Modality modality, boolean includeFinal) {
        if (modality == null) {
            return;
        }
        switch (modality) {
            case ABSTRACT -> sb.append("abstract ");
            case OPEN -> sb.append("open ");
            case SEALED -> sb.append("sealed ");
            case FINAL -> {
                if (includeFinal) sb.append("final ");
            }
        }
    }

    private static void appendTypeParameters(
            StringBuilder sb,
            List<KmTypeParameter> params,
            Map<Integer, String> tpMap
    ) {
        if (params.isEmpty()) {
            return;
        }
        sb.append("<");
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) sb.append(", ");
            KmTypeParameter tp = params.get(i);
            if (Attributes.isReified(tp)) sb.append("reified ");
            if (tp.getVariance() == KmVariance.IN) sb.append("in ");
            else if (tp.getVariance() == KmVariance.OUT) sb.append("out ");
            sb.append(tp.getName());
            if (!tp.getUpperBounds().isEmpty()) {
                String bound = formatType(tp.getUpperBounds().get(0), tpMap);
                if (!"Any?".equals(bound) && !"kotlin.Any?".equals(bound)) {
                    sb.append(" : ").append(bound);
                }
            }
        }
        sb.append(">");
    }

    private static void appendValueParameters(
            StringBuilder sb,
            List<KmValueParameter> params,
            Map<Integer, String> tpMap
    ) {
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) sb.append(", ");
            KmValueParameter p = params.get(i);
            if (Attributes.isCrossinline(p)) sb.append("crossinline ");
            if (Attributes.isNoinline(p)) sb.append("noinline ");
            if (p.getVarargElementType() != null) {
                sb.append("vararg ").append(p.getName()).append(": ")
                        .append(formatType(p.getVarargElementType(), tpMap));
            } else {
                sb.append(p.getName()).append(": ").append(formatType(p.getType(), tpMap));
            }
            if (Attributes.getDeclaresDefaultValue(p)) {
                sb.append(" = ...");
            }
        }
    }

    private static String formatType(KmType type, Map<Integer, String> tpMap) {
        if (type == null) {
            return "Any";
        }
        StringBuilder sb = new StringBuilder();
        if (Attributes.isSuspend(type)) {
            sb.append("suspend ");
        }
        KmClassifier classifier = type.getClassifier();
        if (classifier instanceof KmClassifier.Class cls) {
            sb.append(shortenKotlinTypeName(cls.getName()));
        } else if (classifier instanceof KmClassifier.TypeAlias alias) {
            sb.append(shortenKotlinTypeName(alias.getName()));
        } else if (classifier instanceof KmClassifier.TypeParameter tp) {
            sb.append(tpMap.getOrDefault(tp.getId(), "T" + tp.getId()));
        } else {
            sb.append("Any");
        }

        List<KmTypeProjection> args = type.getArguments();
        if (!args.isEmpty()) {
            sb.append("<");
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) sb.append(", ");
                KmTypeProjection proj = args.get(i);
                if (proj.getType() == null) {
                    sb.append("*");
                } else {
                    if (proj.getVariance() == KmVariance.IN) sb.append("in ");
                    else if (proj.getVariance() == KmVariance.OUT) sb.append("out ");
                    sb.append(formatType(proj.getType(), tpMap));
                }
            }
            sb.append(">");
        }
        if (Attributes.isNullable(type)) {
            sb.append("?");
        }
        return sb.toString();
    }

    private static String shortenKotlinTypeName(String raw) {
        String dot = raw.replace('/', '.');
        if (dot.startsWith("kotlin.")) {
            String rest = dot.substring("kotlin.".length());
            if (!rest.contains(".")) {
                return rest;
            }
        }
        if (dot.startsWith("kotlin.collections.")) {
            String rest = dot.substring("kotlin.collections.".length());
            if (!rest.contains(".")) {
                return rest;
            }
        }
        return dot;
    }

    private static String packageFromInternalPath(String internalPath) {
        if (internalPath == null) return "";
        String norm = internalPath.replace('\\', '/');
        while (norm.startsWith("/")) norm = norm.substring(1);
        int slash = norm.lastIndexOf('/');
        return slash > 0 ? norm.substring(0, slash).replace('/', '.') : "";
    }

    private static String simpleNameFromKmName(String kmName) {
        int slash = kmName.lastIndexOf('/');
        String local = slash >= 0 ? kmName.substring(slash + 1) : kmName;
        int dot = local.lastIndexOf('.');
        return dot >= 0 ? local.substring(dot + 1) : local;
    }

    private static final class MetadataCollector extends ClassVisitor {
        private Integer kind;
        private int[] metadataVersion;
        private final List<String> data1 = new ArrayList<>();
        private final List<String> data2 = new ArrayList<>();
        private String extraString;
        private String packageName;
        private Integer extraInt;
        private boolean found;

        MetadataCollector() {
            super(Opcodes.ASM9);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            if (!"Lkotlin/Metadata;".equals(descriptor)) {
                return null;
            }
            found = true;
            return new AnnotationVisitor(Opcodes.ASM9) {
                @Override
                public void visit(String name, Object value) {
                    if ("k".equals(name) && value instanceof Integer i) kind = i;
                    else if ("mv".equals(name) && value instanceof int[] arr) metadataVersion = arr;
                    else if ("xs".equals(name) && value instanceof String s) extraString = s;
                    else if ("pn".equals(name) && value instanceof String s) packageName = s;
                    else if ("xi".equals(name) && value instanceof Integer i) extraInt = i;
                }

                @Override
                public AnnotationVisitor visitArray(String name) {
                    if ("d1".equals(name)) {
                        return new StringArrayCollector(data1);
                    }
                    if ("d2".equals(name)) {
                        return new StringArrayCollector(data2);
                    }
                    return null;
                }
            };
        }

        KotlinClassHeader toHeader() {
            if (!found) {
                return null;
            }
            return new KotlinClassHeader(
                    kind,
                    metadataVersion,
                    data1.toArray(String[]::new),
                    data2.toArray(String[]::new),
                    extraString,
                    packageName,
                    extraInt
            );
        }
    }

    private static final class StringArrayCollector extends AnnotationVisitor {
        private final List<String> target;

        StringArrayCollector(List<String> target) {
            super(Opcodes.ASM9);
            this.target = target;
        }

        @Override
        public void visit(String name, Object value) {
            if (value instanceof String s) {
                target.add(s);
            }
        }
    }
}
