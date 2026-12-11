package demo.core;

/**
 * Shared Java utility in mod-core used by both Java and Kotlin callers in mod-mixed.
 */
public final class CoreUtil {
    private CoreUtil() {
    }

    /**
     * Formats a non-null display badge.
     */
    public static String formatBadge(String label) {
        return "[" + label + "]";
    }
}
