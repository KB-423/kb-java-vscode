package dev.kblang.api.inlay;

import java.util.Locale;
import java.util.Set;

/**
 * Shared parameter-name inlay hint policy for Java, Kotlin, and Gradle KTS.
 * <p>
 * Keeps configuration normalization, synthetic parameter filtering, and mode-aware
 * noise reduction consistent across all JVM language servers.
 */
public final class ParameterHintPolicy {

    public static final String MODE_LITERALS = "literals";
    public static final String MODE_ALL = "all";
    public static final String MODE_NONE = "none";

    /**
     * Kept intentionally small so {@code literals} mode stays predictable:
     * only truly noisy single-arg output methods are suppressed here (alongside single-arg setters).
     */
    private static final Set<String> NOISY_SINGLE_PARAM_METHODS = Set.of(
            "print", "println", "printf"
    );

    private ParameterHintPolicy() {
    }

    /**
     * Normalizes user configuration into {@code "literals"}, {@code "all"}, or {@code "none"}.
     */
    public static String normalizeMode(String mode) {
        if (mode == null) {
            return MODE_LITERALS;
        }
        String trimmed = mode.trim().toLowerCase(Locale.ROOT);
        if (MODE_NONE.equals(trimmed)) {
            return MODE_NONE;
        }
        if (MODE_ALL.equals(trimmed)) {
            return MODE_ALL;
        }
        return MODE_LITERALS;
    }

    /**
     * Returns {@code true} for compiler-synthesized or unnamed placeholder parameter names
     * ({@code arg0}, {@code p0}, {@code _}, blank).
     */
    public static boolean isSyntheticParameterName(String name) {
        if (name == null || name.isBlank() || "_".equals(name)) {
            return true;
        }
        if (name.startsWith("arg") && name.length() > 3 && allDigits(name, 3)) {
            return true;
        }
        if (name.startsWith("p") && name.length() > 1 && allDigits(name, 1)) {
            return true;
        }
        return false;
    }

    /**
     * Returns {@code true} when an argument identifier already conveys the same name as the parameter
     * (e.g., passing {@code args} to {@code args}, or {@code userId} to {@code userId}).
     */
    public static boolean isSameNameArgument(String argIdentifier, String paramName) {
        if (argIdentifier == null || argIdentifier.isBlank() || paramName == null || paramName.isBlank()) {
            return false;
        }
        String a = stripLeadingUnderscores(argIdentifier.trim());
        String p = stripLeadingUnderscores(paramName.trim());
        return !a.isEmpty() && a.equalsIgnoreCase(p);
    }

    /**
     * Mode-aware noise reduction:
     * <ul>
     *   <li>Always suppresses synthetic parameter names ({@code arg0}, {@code p0}, {@code _}).</li>
     *   <li>In {@code all} mode, shows all real parameter names (only same-name arguments are filtered separately).</li>
     *   <li>In {@code literals} mode, suppresses only high-noise single-parameter calls
     *       ({@code print}/{@code println}/{@code printf} and single-arg {@code setXxx} setters).</li>
     * </ul>
     */
    public static boolean shouldSuppressForCall(
            String mode,
            String methodName,
            int parameterCount,
            String paramName,
            boolean isConstructor
    ) {
        if (isSyntheticParameterName(paramName)) {
            return true;
        }
        if (MODE_ALL.equals(normalizeMode(mode))) {
            return false;
        }
        if (!isConstructor && parameterCount == 1 && methodName != null && !methodName.isEmpty()) {
            if (NOISY_SINGLE_PARAM_METHODS.contains(methodName)) {
                return true;
            }
            if (isSingleArgSetter(methodName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSingleArgSetter(String methodName) {
        return methodName.length() > 3
                && methodName.startsWith("set")
                && Character.isUpperCase(methodName.charAt(3));
    }

    private static boolean allDigits(String s, int fromIndex) {
        for (int i = fromIndex; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static String stripLeadingUnderscores(String s) {
        int i = 0;
        while (i < s.length() && s.charAt(i) == '_') {
            i++;
        }
        return i == 0 ? s : s.substring(i);
    }
}
