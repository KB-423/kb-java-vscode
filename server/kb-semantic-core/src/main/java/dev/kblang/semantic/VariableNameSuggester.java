package dev.kblang.semantic;

import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generates IDEA-style camelCase and constant variable name suggestions from a preceding Java type
 * (e.g. {@code private GradleServiceImpl } -> {@code gradleServiceImpl}, {@code serviceImpl}, {@code impl}).
 */
public final class VariableNameSuggester {

    private static final Pattern TYPE_AND_PREFIX = Pattern.compile(
            "(?:^|[,(;{]\\s*|(?:public|private|protected|static|final|volatile|transient)\\s+)*"
                    + "([A-Z][A-Za-z0-9_$.]*(?:<[^>;={}]*>)?(?:\\s*\\[\\s*\\])*)\\s+([A-Za-z_][A-Za-z0-9_]*)?$"
    );

    private static final Set<String> NON_TYPE_KEYWORDS = Set.of(
            "return", "throw", "new", "import", "package", "else", "case", "instanceof",
            "extends", "implements", "throws", "assert", "yield", "break", "continue"
    );

    private VariableNameSuggester() {
    }

    public static List<CompletionItem> suggest(String beforeCursor) {
        if (beforeCursor == null || beforeCursor.isBlank()) {
            return List.of();
        }
        String trimmedLeft = beforeCursor.stripLeading();
        for (String kw : NON_TYPE_KEYWORDS) {
            if (trimmedLeft.startsWith(kw + " ") || trimmedLeft.startsWith(kw + "\t")) {
                return List.of();
            }
        }

        Matcher matcher = TYPE_AND_PREFIX.matcher(beforeCursor);
        if (!matcher.find()) {
            return List.of();
        }

        String rawType = matcher.group(1);
        String typedPrefix = matcher.group(2) != null ? matcher.group(2) : "";
        if (rawType == null || rawType.isBlank()) {
            return List.of();
        }

        // Strip generics and array brackets to get the core simple type name
        String coreType = rawType.replaceAll("<.*>", "").replaceAll("\\[\\s*\\]", "").trim();
        int lastDot = coreType.lastIndexOf('.');
        String simpleType = lastDot >= 0 ? coreType.substring(lastDot + 1) : coreType;
        if (simpleType.isEmpty() || NON_TYPE_KEYWORDS.contains(simpleType.toLowerCase(Locale.ROOT))) {
            return List.of();
        }

        boolean isConstant = beforeCursor.contains("static") && beforeCursor.contains("final");
        List<String> words = splitCamelCase(simpleType);
        if (words.isEmpty()) {
            return List.of();
        }

        Set<String> candidates = new LinkedHashSet<>();
        if (isConstant) {
            candidates.add(String.join("_", words).toUpperCase(Locale.ROOT));
        }

        // Full camelCase and progressive suffix camelCase: GradleServiceImpl -> gradleServiceImpl, serviceImpl, impl
        for (int start = 0; start < words.size(); start++) {
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < words.size(); i++) {
                String w = words.get(i);
                if (i == start) {
                    sb.append(w.toLowerCase(Locale.ROOT));
                } else {
                    sb.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1).toLowerCase(Locale.ROOT));
                }
            }
            candidates.add(sb.toString());
        }

        // Single-letter abbreviation for short/common types like String -> s
        String firstInitial = words.get(0).substring(0, 1).toLowerCase(Locale.ROOT);
        candidates.add(firstInitial);

        String lowerPrefix = typedPrefix.toLowerCase(Locale.ROOT);
        List<CompletionItem> items = new ArrayList<>();
        int rank = 0;
        for (String name : candidates) {
            if (!lowerPrefix.isEmpty() && !name.toLowerCase(Locale.ROOT).startsWith(lowerPrefix)) {
                continue;
            }
            if (NON_TYPE_KEYWORDS.contains(name)) {
                continue;
            }
            CompletionItem item = new CompletionItem(name);
            item.setKind(isConstant && name.equals(name.toUpperCase(Locale.ROOT))
                    ? CompletionItemKind.Constant
                    : CompletionItemKind.Variable);
            item.setDetail("Suggested name for " + simpleType);
            item.setSortText(String.format("00_%02d_%s", rank++, name));
            items.add(item);
        }
        return items;
    }

    static List<String> splitCamelCase(String identifier) {
        List<String> words = new ArrayList<>();
        int start = 0;
        for (int i = 1; i < identifier.length(); i++) {
            char c = identifier.charAt(i);
            char prev = identifier.charAt(i - 1);
            boolean boundary = (Character.isUpperCase(c) && Character.isLowerCase(prev))
                    || (Character.isUpperCase(c) && Character.isUpperCase(prev)
                        && i + 1 < identifier.length() && Character.isLowerCase(identifier.charAt(i + 1)));
            if (boundary) {
                words.add(identifier.substring(start, i));
                start = i;
            }
        }
        words.add(identifier.substring(start));
        return words;
    }
}
