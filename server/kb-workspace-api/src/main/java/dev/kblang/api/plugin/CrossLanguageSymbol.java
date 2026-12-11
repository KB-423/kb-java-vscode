package dev.kblang.api.plugin;

/**
 * Canonical JVM symbol key used to bridge references, implementations, and renames
 * across Java and Kotlin inside {@code kb-jvm-server}.
 *
 * @param fqn        Fully-qualified JVM type name (e.g. {@code demo.core.CoreUtil},
 *                   {@code demo.core.Greeter}, or {@code demo.mixed.KotlinMathExtKt}).
 * @param memberName Optional method/property/field simple name (null or blank for type symbols).
 */
public record CrossLanguageSymbol(String fqn, String memberName) {
    public boolean isTypeOnly() {
        return memberName == null || memberName.isBlank();
    }

    public String simpleTypeName() {
        if (fqn == null || fqn.isBlank()) {
            return "";
        }
        int dot = fqn.lastIndexOf('.');
        return dot >= 0 ? fqn.substring(dot + 1) : fqn;
    }

    public String packageName() {
        if (fqn == null || fqn.isBlank()) {
            return "";
        }
        int dot = fqn.lastIndexOf('.');
        return dot > 0 ? fqn.substring(0, dot) : "";
    }
}
