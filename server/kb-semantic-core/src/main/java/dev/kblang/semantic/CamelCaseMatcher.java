package dev.kblang.semantic;

/**
 * Zero-allocation IDEA-style CamelCase / hump matcher and scorer for Java identifiers.
 * <p>
 * Supports:
 * <ul>
 *   <li>Exact match (tier 0)</li>
 *   <li>Case-sensitive prefix (tier 1: {@code 100..999})</li>
 *   <li>Case-insensitive prefix (tier 2: {@code 1000..1999})</li>
 *   <li>Case-sensitive CamelCase hump match (tier 3: {@code 2000..2999}), e.g. {@code NPE} -&gt; {@code NullPointerException},
 *       {@code IscLU} -&gt; {@code IscLoginUser}, {@code gUN} -&gt; {@code getUserName}, {@code MRC} -&gt; {@code MAX_RETRY_COUNT}</li>
 *   <li>Case-insensitive / all-lowercase CamelCase hump match (tier 4: {@code 3000..3999}), e.g. {@code npe} -&gt; {@code NullPointerException},
 *       {@code hm} -&gt; {@code HashMap}, {@code arrl} -&gt; {@code ArrayList}, {@code gun} -&gt; {@code getUserName}</li>
 * </ul>
 * The first character of {@code query} must always match {@code candidate.charAt(0)} case-insensitively,
 * preventing noisy mid-word false positives (e.g. {@code set} will never match {@code getSet}).
 */
final class CamelCaseMatcher {

    static final int NO_MATCH = -1;
    static final int TIER_EXACT = 0;
    static final int TIER_EXACT_IC = 50;
    static final int TIER_PREFIX_CS = 100;
    static final int TIER_PREFIX_IC = 1_000;
    static final int TIER_CAMEL_CS = 2_000;
    static final int TIER_CAMEL_IC = 3_000;

    private static final int UNMATCHED_PENALTY = 1_000_000;

    private CamelCaseMatcher() {
    }

    static boolean matches(String candidate, String query) {
        return matchScore(candidate, query) >= 0;
    }

    /**
     * Returns a non-negative rank score (smaller is better), or {@link #NO_MATCH} ({@code -1}) if not matched.
     */
    static int matchScore(String candidate, String query) {
        if (candidate == null || candidate.isEmpty()) {
            return NO_MATCH;
        }
        if (query == null || query.isEmpty()) {
            return TIER_PREFIX_IC + Math.min(999, candidate.length());
        }
        int cLen = candidate.length();
        int qLen = query.length();
        if (qLen > cLen) {
            return NO_MATCH;
        }

        // Fast reject: leading character must match case-insensitively
        char q0 = query.charAt(0);
        char c0 = candidate.charAt(0);
        if (Character.toLowerCase(c0) != Character.toLowerCase(q0)) {
            return NO_MATCH;
        }

        // Tier 0: exact match
        if (cLen == qLen) {
            if (candidate.equals(query)) {
                return TIER_EXACT;
            }
            if (candidate.equalsIgnoreCase(query)) {
                return TIER_EXACT_IC;
            }
            return NO_MATCH;
        }

        // Tier 1: case-sensitive prefix
        if (candidate.startsWith(query)) {
            return TIER_PREFIX_CS + Math.min(899, cLen - qLen);
        }

        // Tier 2: case-insensitive prefix
        if (candidate.regionMatches(true, 0, query, 0, qLen)) {
            return TIER_PREFIX_IC + Math.min(999, cLen - qLen);
        }

        // Single-character query already checked above
        if (qLen < 2) {
            return NO_MATCH;
        }

        // Tier 3 & 4: CamelCase / snake_case hump matching
        int penalty = matchCamel(candidate, query, 1, 1, 0, true);
        if (penalty < UNMATCHED_PENALTY) {
            boolean leadingCaseMatches = (c0 == q0);
            boolean hasUpperInQuery = containsUpperCase(query);
            int base = (hasUpperInQuery && leadingCaseMatches) ? TIER_CAMEL_CS : TIER_CAMEL_IC;
            return base + Math.min(999, penalty + (cLen - qLen));
        }

        return NO_MATCH;
    }

    /**
     * Returns whether {@code index} in {@code candidate} is a CamelCase / snake_case word start
     * (or an uppercase letter inside an acronym like {@code SSO} in {@code IscSSOUserBean}).
     */
    static boolean isWordStart(String candidate, int index) {
        if (index <= 0 || index >= candidate.length()) {
            return index == 0;
        }
        char c = candidate.charAt(index);
        char prev = candidate.charAt(index - 1);
        if (prev == '_' || prev == '$') {
            return c != '_' && c != '$';
        }
        if (Character.isUpperCase(c)) {
            return true;
        }
        if (Character.isDigit(c) && !Character.isDigit(prev)) {
            return true;
        }
        return false;
    }

    private static boolean containsUpperCase(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isUpperCase(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Zero-allocation backtracking hump matcher starting from {@code query[qi]} and {@code candidate[ci]}.
     *
     * @param prevAdjacent true if {@code ci} immediately follows the previously matched candidate character
     * @return minimal skip-hump penalty, or {@link #UNMATCHED_PENALTY} if unmatched
     */
    private static int matchCamel(
            String candidate,
            String query,
            int qi,
            int ci,
            int skippedHumps,
            boolean prevAdjacent
    ) {
        int qLen = query.length();
        if (qi == qLen) {
            return skippedHumps * 40;
        }
        int cLen = candidate.length();
        if (ci >= cLen || (cLen - ci) < (qLen - qi)) {
            return UNMATCHED_PENALTY;
        }

        char qc = query.charAt(qi);
        char qcLower = Character.toLowerCase(qc);
        boolean qUpper = Character.isUpperCase(qc);

        int best = UNMATCHED_PENALTY;

        // Option A: Continue matching contiguously inside the current word.
        // If query char is uppercase, only allow contiguous match on an uppercase/hump char
        // (e.g. `ISSO` matching `IscSSOUserBean`, while preventing `gUN` from matching `getun...`).
        if (prevAdjacent) {
            char cc = candidate.charAt(ci);
            boolean charMatches = qUpper
                    ? (cc == qc || (isWordStart(candidate, ci) && Character.toLowerCase(cc) == qcLower))
                    : (Character.toLowerCase(cc) == qcLower);
            if (charMatches) {
                int res = matchCamel(candidate, query, qi + 1, ci + 1, skippedHumps, true);
                if (res < best) {
                    best = res;
                    if (best == skippedHumps * 40) {
                        return best;
                    }
                }
            }
        }

        // Option B: Jump to a subsequent word start (hump) in candidate
        int humpsSeen = 0;
        for (int idx = ci; idx <= cLen - (qLen - qi); idx++) {
            if (!isWordStart(candidate, idx)) {
                continue;
            }
            // Avoid double-testing idx == ci if Option A already tested it cleanly
            if (idx == ci && prevAdjacent) {
                continue;
            }
            char cc = candidate.charAt(idx);
            if (Character.toLowerCase(cc) == qcLower) {
                int extraPenalty = (qUpper && cc != qc) ? 15 : 0;
                int res = matchCamel(candidate, query, qi + 1, idx + 1, skippedHumps + humpsSeen, true);
                if (res < UNMATCHED_PENALTY) {
                    res += extraPenalty;
                    if (res < best) {
                        best = res;
                        if (best == skippedHumps * 40) {
                            return best;
                        }
                    }
                }
            }
            humpsSeen++;
            if (skippedHumps + humpsSeen > 8) {
                break;
            }
        }

        return best;
    }
}
