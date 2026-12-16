package dev.kblang.semantic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CamelCaseMatcherTest {

    @Test
    void matchesUpperMixedLowerAcronymsAndSnakeCase() {
        // Uppercase acronyms
        assertTrue(CamelCaseMatcher.matches("NullPointerException", "NPE"));
        assertTrue(CamelCaseMatcher.matches("ArrayIndexOutOfBoundsException", "AIOOBE"));
        assertTrue(CamelCaseMatcher.matches("IscSSOUserBean", "ISUB"));
        assertTrue(CamelCaseMatcher.matches("IscSSOUserBean", "ISSOUB"));
        assertTrue(CamelCaseMatcher.matches("IscSSOUserBean", "IscSUB"));

        // Mixed-case camel humps
        assertTrue(CamelCaseMatcher.matches("getUserName", "gUN"));
        assertTrue(CamelCaseMatcher.matches("getUserName", "getUN"));
        assertTrue(CamelCaseMatcher.matches("getDefaultUserDetailsService", "gDUDS"));
        assertTrue(CamelCaseMatcher.matches("getDefaultUserDetailsService", "gDUS")); // skipping 1 hump allowed

        // All-lowercase camel abbreviations
        assertTrue(CamelCaseMatcher.matches("NullPointerException", "npe"));
        assertTrue(CamelCaseMatcher.matches("HashMap", "hm"));
        assertTrue(CamelCaseMatcher.matches("ArrayList", "arrl"));
        assertTrue(CamelCaseMatcher.matches("getUserName", "gun"));
        assertTrue(CamelCaseMatcher.matches("IscSSOUserBean", "isub"));

        // Snake-case constants
        assertTrue(CamelCaseMatcher.matches("MAX_RETRY_COUNT", "MRC"));
        assertTrue(CamelCaseMatcher.matches("MAX_RETRY_COUNT", "mrc"));
    }

    @Test
    void rejectsNonLeadingOrInvalidMidWordMatches() {
        // Leading character must match
        assertFalse(CamelCaseMatcher.matches("getSet", "set"));
        assertFalse(CamelCaseMatcher.matches("findUser", "User"));

        // Uppercase query character must hit a word start / uppercase char, not lowercase mid-word
        assertFalse(CamelCaseMatcher.matches("getunhandled", "gUN"));
        assertFalse(CamelCaseMatcher.matches("String", "SR"));
    }

    @Test
    void ranksExactAbovePrefixAboveCamelAboveSkippedHump() {
        int exact = CamelCaseMatcher.matchScore("List", "List");
        int prefixCs = CamelCaseMatcher.matchScore("ListIterator", "List");
        int prefixIc = CamelCaseMatcher.matchScore("listIterator", "List");
        int camelCs = CamelCaseMatcher.matchScore("NullPointerException", "NPE");
        int camelIc = CamelCaseMatcher.matchScore("NullPointerException", "npe");

        assertTrue(exact < prefixCs, "exact < prefixCs");
        assertTrue(prefixCs < prefixIc, "prefixCs < prefixIc");
        assertTrue(prefixIc < camelCs, "prefixIc < camelCs");
        assertTrue(camelCs < camelIc, "camelCs < camelIc");

        // Fewer skipped humps ranks better
        int directHumps = CamelCaseMatcher.matchScore("getUserName", "gUN");
        int skippedHump = CamelCaseMatcher.matchScore("getUniqueUserName", "gUN");
        assertTrue(directHumps < skippedHump,
                "Direct hump match (" + directHumps + ") should outrank skipped-hump match (" + skippedHump + ")");
    }
}
