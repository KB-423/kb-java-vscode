package dev.kblang.api.cron;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Zero-dependency Cron expression parser, validator, localized human-readable summarizer
 * (Chinese for {@code zh} locales, English for all other locales), and next-execution calculator
 * built on {@code java.time.*}.
 * <p>
 * Supports 5-field Unix cron, 6-field Spring/Quartz cron, 7-field Quartz cron, and Spring macros
 * ({@code @yearly}, {@code @annually}, {@code @monthly}, {@code @weekly}, {@code @daily},
 * {@code @midnight}, {@code @hourly}).
 */
public final class CronExpressionAnalyzer {

    public enum Dialect {
        SPRING,
        QUARTZ,
        UNIX
    }

    public record CronAnalysis(
            boolean valid,
            String expression,
            String dialectLabel,
            String summary,
            List<ZonedDateTime> nextExecutions,
            ZoneId zone,
            String errorMessage,
            Locale locale
    ) {
        public String toInlayLabel() {
            if (!valid || summary == null || summary.isBlank()) {
                return "";
            }
            return summary;
        }

        public String toHoverMarkdown() {
            boolean zh = isChineseLocale(locale);
            StringBuilder md = new StringBuilder();
            if (!valid) {
                if (zh) {
                    md.append("**Cron 表达式语法错误**\n\n");
                    md.append("`").append(expression).append("`\n\n");
                    md.append("⚠️ ").append(errorMessage != null ? errorMessage : "无效的 Cron 表达式");
                } else {
                    md.append("**Invalid Cron Expression**\n\n");
                    md.append("`").append(expression).append("`\n\n");
                    md.append("⚠️ ").append(errorMessage != null ? errorMessage : "Invalid cron expression");
                }
                return md.toString();
            }
            if (zh) {
                md.append("**Cron 表达式** (`").append(dialectLabel).append("`)\n\n");
                md.append("- **含义**：").append(summary).append("\n");
                md.append("- **表达式**：`").append(expression).append("`\n");
                md.append("- **时区**：`").append(zone.getId()).append("`\n");
                if (!nextExecutions.isEmpty()) {
                    md.append("\n**接下来 ").append(nextExecutions.size()).append(" 次执行时间：**\n");
                    for (ZonedDateTime dt : nextExecutions) {
                        md.append("- `").append(EXEC_TIME_FMT.format(dt)).append("` (")
                                .append(chineseDayOfWeek(dt.getDayOfWeek())).append(")\n");
                    }
                }
            } else {
                md.append("**Cron Expression** (`").append(dialectLabel).append("`)\n\n");
                md.append("- **Schedule**: ").append(summary).append("\n");
                md.append("- **Expression**: `").append(expression).append("`\n");
                md.append("- **Time Zone**: `").append(zone.getId()).append("`\n");
                if (!nextExecutions.isEmpty()) {
                    md.append("\n**Next ").append(nextExecutions.size()).append(" executions:**\n");
                    for (ZonedDateTime dt : nextExecutions) {
                        md.append("- `").append(EXEC_TIME_FMT.format(dt)).append("` (")
                                .append(englishDayOfWeekShort(dt.getDayOfWeek().getValue())).append(")\n");
                    }
                }
            }
            return md.toString().trim();
        }
    }

    public record StringLiteralSpan(int startOffset, int endOffset, String value) {
    }

    private static final DateTimeFormatter EXEC_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int DEFAULT_NEXT_COUNT = 5;
    private static final int MAX_SEARCH_YEAR = 2099;

    private static final Map<String, String> SPRING_MACROS = Map.of(
            "@yearly", "0 0 0 1 1 *",
            "@annually", "0 0 0 1 1 *",
            "@monthly", "0 0 0 1 * *",
            "@weekly", "0 0 0 * * 0",
            "@daily", "0 0 0 * * *",
            "@midnight", "0 0 0 * * *",
            "@hourly", "0 0 * * * *"
    );

    private static final Map<String, Integer> MONTH_NAMES = Map.ofEntries(
            Map.entry("JAN", 1), Map.entry("FEB", 2), Map.entry("MAR", 3), Map.entry("APR", 4),
            Map.entry("MAY", 5), Map.entry("JUN", 6), Map.entry("JUL", 7), Map.entry("AUG", 8),
            Map.entry("SEP", 9), Map.entry("OCT", 10), Map.entry("NOV", 11), Map.entry("DEC", 12)
    );

    // Canonical ISO DayOfWeek index: 1=MON .. 7=SUN
    private static final Map<String, Integer> DOW_NAME_TO_ISO = Map.of(
            "MON", 1, "TUE", 2, "WED", 3, "THU", 4, "FRI", 5, "SAT", 6, "SUN", 7
    );

    private CronExpressionAnalyzer() {
    }

    public static boolean isChineseLocale(Locale locale) {
        Locale effective = locale != null ? locale : Locale.getDefault();
        return "zh".equalsIgnoreCase(effective.getLanguage());
    }

    /**
     * Analyzes a standalone string literal only if it strictly represents a pure Cron expression
     * with no extraneous text. Returns {@link Optional#empty()} for non-cron strings.
     */
    public static Optional<CronAnalysis> analyzeStandalone(String raw) {
        return analyzeStandalone(
                raw, Dialect.SPRING, ZoneId.systemDefault(), ZonedDateTime.now(ZoneId.systemDefault()),
                DEFAULT_NEXT_COUNT, Locale.getDefault()
        );
    }

    public static Optional<CronAnalysis> analyzeStandalone(
            String raw,
            Dialect preferredDialect,
            ZoneId zone,
            ZonedDateTime referenceTime,
            int nextCount
    ) {
        return analyzeStandalone(raw, preferredDialect, zone, referenceTime, nextCount, Locale.getDefault());
    }

    public static Optional<CronAnalysis> analyzeStandalone(
            String raw,
            Dialect preferredDialect,
            ZoneId zone,
            ZonedDateTime referenceTime,
            int nextCount,
            Locale locale
    ) {
        if (raw == null || raw.isEmpty()) {
            return Optional.empty();
        }
        // Standalone cron must be single-line and have no leading/trailing extra prose
        if (raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0) {
            return Optional.empty();
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return Optional.empty();
        }
        if (trimmed.contains("${") || trimmed.contains("#{")) {
            return Optional.empty();
        }

        CronAnalysis analysis = analyze(trimmed, preferredDialect, zone, referenceTime, nextCount, locale);
        return analysis.valid() ? Optional.of(analysis) : Optional.empty();
    }

    /**
     * Strictly parses and validates a Cron expression (returning detailed error info when invalid).
     */
    public static CronAnalysis analyze(
            String raw,
            Dialect preferredDialect,
            ZoneId zone,
            ZonedDateTime referenceTime,
            int nextCount
    ) {
        return analyze(raw, preferredDialect, zone, referenceTime, nextCount, Locale.getDefault());
    }

    public static CronAnalysis analyze(
            String raw,
            Dialect preferredDialect,
            ZoneId zone,
            ZonedDateTime referenceTime,
            int nextCount,
            Locale locale
    ) {
        Locale effectiveLocale = locale != null ? locale : Locale.getDefault();
        boolean zh = isChineseLocale(effectiveLocale);
        ZoneId effectiveZone = zone != null ? zone : ZoneId.systemDefault();
        ZonedDateTime baseTime = referenceTime != null
                ? referenceTime.withZoneSameInstant(effectiveZone)
                : ZonedDateTime.now(effectiveZone);
        int count = Math.max(1, Math.min(nextCount > 0 ? nextCount : DEFAULT_NEXT_COUNT, 20));

        if (raw == null || raw.isBlank()) {
            return invalid(raw == null ? "" : raw, effectiveZone, effectiveLocale,
                    zh ? "Cron 表达式不能为空" : "Cron expression must not be blank");
        }
        String trimmed = raw.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (SPRING_MACROS.containsKey(lower)) {
            String expanded = SPRING_MACROS.get(lower);
            CronAnalysis expandedResult = analyze(expanded, Dialect.SPRING, effectiveZone, baseTime, count, effectiveLocale);
            return new CronAnalysis(
                    true,
                    trimmed,
                    "Spring Cron Macro",
                    describeMacro(lower, zh),
                    expandedResult.nextExecutions(),
                    effectiveZone,
                    null,
                    effectiveLocale
            );
        }

        String[] parts = trimmed.split("\\s+");
        if (parts.length < 5 || parts.length > 7) {
            return invalid(trimmed, effectiveZone, effectiveLocale,
                    zh
                            ? "Cron 表达式应包含 5、6 或 7 个空格分隔的字段，当前为 " + parts.length + " 个字段"
                            : "Cron expression must have 5, 6, or 7 whitespace-separated fields, found " + parts.length);
        }

        Dialect effectiveDialect;
        String dialectLabel;
        String secRaw;
        String minRaw;
        String hourRaw;
        String domRaw;
        String monthRaw;
        String dowRaw;
        String yearRaw;
        boolean hasSeconds;

        if (parts.length == 5) {
            effectiveDialect = Dialect.UNIX;
            dialectLabel = "Unix Cron (5 fields)";
            hasSeconds = false;
            secRaw = "0";
            minRaw = parts[0];
            hourRaw = parts[1];
            domRaw = parts[2];
            monthRaw = parts[3];
            dowRaw = parts[4];
            yearRaw = "*";
        } else if (parts.length == 6) {
            effectiveDialect = preferredDialect == Dialect.QUARTZ ? Dialect.QUARTZ : Dialect.SPRING;
            dialectLabel = effectiveDialect == Dialect.QUARTZ ? "Quartz Cron (6 fields)" : "Spring Cron (6 fields)";
            hasSeconds = true;
            secRaw = parts[0];
            minRaw = parts[1];
            hourRaw = parts[2];
            domRaw = parts[3];
            monthRaw = parts[4];
            dowRaw = parts[5];
            yearRaw = "*";
        } else {
            effectiveDialect = Dialect.QUARTZ;
            dialectLabel = "Quartz Cron (7 fields)";
            hasSeconds = true;
            secRaw = parts[0];
            minRaw = parts[1];
            hourRaw = parts[2];
            domRaw = parts[3];
            monthRaw = parts[4];
            dowRaw = parts[5];
            yearRaw = parts[6];
        }

        if ("?".equals(domRaw) && "?".equals(dowRaw)) {
            return invalid(trimmed, effectiveZone, effectiveLocale,
                    zh
                            ? "日(day-of-month) 和 周(day-of-week) 不能同时为 '?'"
                            : "Day-of-month and day-of-week cannot both be '?'");
        }

        try {
            FieldSpec sec = parseNumericField(secRaw, 0, 59, null, zh ? "秒" : "Second");
            FieldSpec min = parseNumericField(minRaw, 0, 59, null, zh ? "分" : "Minute");
            FieldSpec hour = parseNumericField(hourRaw, 0, 23, null, zh ? "时" : "Hour");
            DomFieldSpec dom = parseDomField(domRaw);
            FieldSpec month = parseNumericField(monthRaw, 1, 12, MONTH_NAMES, zh ? "月" : "Month");
            DowFieldSpec dow = parseDowField(dowRaw, effectiveDialect);
            FieldSpec year = parts.length == 7
                    ? parseNumericField(yearRaw, 1970, MAX_SEARCH_YEAR, null, zh ? "年" : "Year")
                    : FieldSpec.wildcard(1970, MAX_SEARCH_YEAR);

            ParsedCron cron = new ParsedCron(hasSeconds, sec, min, hour, dom, month, dow, year);
            List<ZonedDateTime> next = computeNextExecutions(cron, baseTime, count);
            String summary = zh
                    ? describeChinese(cron, secRaw, minRaw, hourRaw, domRaw, monthRaw, dowRaw, yearRaw, effectiveDialect)
                    : describeEnglish(cron, secRaw, minRaw, hourRaw, domRaw, monthRaw, dowRaw, yearRaw);
            return new CronAnalysis(true, trimmed, dialectLabel, summary, next, effectiveZone, null, effectiveLocale);
        } catch (CronParseException e) {
            return invalid(trimmed, effectiveZone, effectiveLocale, e.getMessage());
        }
    }

    /**
     * Scans string literals in Java/Kotlin source text while skipping line and block comments.
     */
    public static List<StringLiteralSpan> scanStringLiterals(String source) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        List<StringLiteralSpan> spans = new ArrayList<>();
        int n = source.length();
        int i = 0;
        while (i < n) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < n) {
                char next = source.charAt(i + 1);
                if (next == '/') {
                    i += 2;
                    while (i < n && source.charAt(i) != '\n') i++;
                    continue;
                }
                if (next == '*') {
                    i += 2;
                    while (i + 1 < n && !(source.charAt(i) == '*' && source.charAt(i + 1) == '/')) i++;
                    i = Math.min(n, i + 2);
                    continue;
                }
            }
            if (c == '\'') {
                i++;
                while (i < n) {
                    char ch = source.charAt(i++);
                    if (ch == '\\' && i < n) {
                        i++;
                    } else if (ch == '\'' || ch == '\n') {
                        break;
                    }
                }
                continue;
            }
            if (c == '"') {
                // Skip triple-quoted raw strings / text blocks
                if (i + 2 < n && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                    i += 3;
                    int end = source.indexOf("\"\"\"", i);
                    i = end >= 0 ? end + 3 : n;
                    continue;
                }
                int start = i;
                i++;
                StringBuilder sb = new StringBuilder();
                boolean closed = false;
                while (i < n) {
                    char ch = source.charAt(i++);
                    if (ch == '\\' && i < n) {
                        char esc = source.charAt(i++);
                        switch (esc) {
                            case 'n' -> sb.append('\n');
                            case 'r' -> sb.append('\r');
                            case 't' -> sb.append('\t');
                            case '"' -> sb.append('"');
                            case '\\' -> sb.append('\\');
                            default -> sb.append(esc);
                        }
                    } else if (ch == '"') {
                        closed = true;
                        break;
                    } else if (ch == '\n' || ch == '\r') {
                        break;
                    } else {
                        sb.append(ch);
                    }
                }
                if (closed) {
                    spans.add(new StringLiteralSpan(start, i, sb.toString()));
                }
                continue;
            }
            i++;
        }
        return spans;
    }

    private static CronAnalysis invalid(String expr, ZoneId zone, Locale locale, String error) {
        return new CronAnalysis(false, expr, "Cron", "", List.of(), zone, error, locale);
    }

    private static String describeMacro(String lowerMacro, boolean zh) {
        if (zh) {
            return switch (lowerMacro) {
                case "@yearly", "@annually" -> "每年 1月1日 00:00:00";
                case "@monthly" -> "每月 1日 00:00:00";
                case "@weekly" -> "每周日 00:00:00";
                case "@daily", "@midnight" -> "每天 00:00:00";
                case "@hourly" -> "每小时整点";
                default -> lowerMacro;
            };
        }
        return switch (lowerMacro) {
            case "@yearly", "@annually" -> "Yearly on Jan 1 at 00:00:00";
            case "@monthly" -> "Monthly on day 1 at 00:00:00";
            case "@weekly" -> "Weekly on Sun at 00:00:00";
            case "@daily", "@midnight" -> "Daily at 00:00:00";
            case "@hourly" -> "Every hour";
            default -> lowerMacro;
        };
    }

    // =========================================================================
    // Field parsing
    // =========================================================================

    private static final class CronParseException extends RuntimeException {
        CronParseException(String message) {
            super(message);
        }
    }

    private record FieldSpec(BitSet values, int min, int max, boolean wildcard, int step) {
        static FieldSpec wildcard(int min, int max) {
            BitSet bs = new BitSet(max + 1);
            bs.set(min, max + 1);
            return new FieldSpec(bs, min, max, true, 1);
        }

        boolean matches(int value) {
            return value >= min && value <= max && values.get(value);
        }

        int nextOrSame(int from) {
            if (from < min) from = min;
            if (from > max) return -1;
            int next = values.nextSetBit(from);
            return (next >= min && next <= max) ? next : -1;
        }

        int first() {
            return nextOrSame(min);
        }

        int singleValue() {
            return values.cardinality() == 1 ? values.nextSetBit(min) : -1;
        }
    }

    private record DomFieldSpec(
            BitSet fixedDays,
            boolean wildcard,
            boolean lastDay,
            int lastDayOffset,
            boolean lastWeekday,
            int nearestWeekdayTarget
    ) {
        boolean matches(LocalDate date) {
            if (wildcard) {
                return true;
            }
            int dom = date.getDayOfMonth();
            int len = date.lengthOfMonth();
            if (fixedDays.get(dom)) {
                return true;
            }
            if (lastDay && dom == Math.max(1, len - lastDayOffset)) {
                return true;
            }
            if (lastWeekday && dom == computeLastWeekday(date.getYear(), date.getMonthValue())) {
                return true;
            }
            if (nearestWeekdayTarget > 0 && dom == computeNearestWeekday(date.getYear(), date.getMonthValue(), nearestWeekdayTarget)) {
                return true;
            }
            return false;
        }
    }

    private record DowFieldSpec(
            BitSet isoDays, // 1=MON .. 7=SUN
            boolean wildcard,
            int lastIsoDow, // 1..7 or 0 if unused
            int nthIsoDow,  // 1..7 or 0 if unused
            int nthOccurrence // 1..5 or 0 if unused
    ) {
        boolean matches(LocalDate date) {
            if (wildcard) {
                return true;
            }
            int iso = date.getDayOfWeek().getValue(); // 1=MON .. 7=SUN
            if (isoDays.get(iso)) {
                return true;
            }
            if (lastIsoDow > 0 && iso == lastIsoDow && date.plusDays(7).getMonthValue() != date.getMonthValue()) {
                return true;
            }
            if (nthIsoDow > 0 && iso == nthIsoDow) {
                int occurrence = (date.getDayOfMonth() - 1) / 7 + 1;
                if (occurrence == nthOccurrence) {
                    return true;
                }
            }
            return false;
        }
    }

    private record ParsedCron(
            boolean hasSeconds,
            FieldSpec sec,
            FieldSpec min,
            FieldSpec hour,
            DomFieldSpec dom,
            FieldSpec month,
            DowFieldSpec dow,
            FieldSpec year
    ) {
        boolean matchesDate(LocalDate date) {
            if (dom.wildcard() && dow.wildcard()) {
                return true;
            }
            if (dom.wildcard()) {
                return dow.matches(date);
            }
            if (dow.wildcard()) {
                return dom.matches(date);
            }
            return dom.matches(date) || dow.matches(date);
        }
    }

    private static FieldSpec parseNumericField(
            String raw,
            int min,
            int max,
            Map<String, Integer> names,
            String fieldLabel
    ) {
        if (raw == null || raw.isEmpty()) {
            throw new CronParseException(fieldLabel + "字段不能为空");
        }
        String upper = raw.toUpperCase(Locale.ROOT);
        if ("*".equals(upper)) {
            return FieldSpec.wildcard(min, max);
        }
        BitSet bs = new BitSet(max + 1);
        int detectedStep = 1;
        String[] segments = upper.split(",", -1);
        for (String seg : segments) {
            if (seg.isEmpty()) {
                throw new CronParseException(fieldLabel + "字段存在空项: '" + raw + "'");
            }
            String[] stepParts = seg.split("/", -1);
            if (stepParts.length > 2) {
                throw new CronParseException(fieldLabel + "字段步长语法错误: '" + seg + "'");
            }
            int step = 1;
            if (stepParts.length == 2) {
                step = parsePositiveInt(stepParts[1], fieldLabel + "步长");
                if (step <= 0 || step > (max - min + 1)) {
                    throw new CronParseException(fieldLabel + "步长超出范围: '" + stepParts[1] + "'");
                }
                if (segments.length == 1) {
                    detectedStep = step;
                }
            }
            String base = stepParts[0];
            if ("*".equals(base)) {
                for (int v = min; v <= max; v += step) {
                    bs.set(v);
                }
            } else if (base.contains("-")) {
                String[] rangeParts = base.split("-", -1);
                if (rangeParts.length != 2) {
                    throw new CronParseException(fieldLabel + "范围语法错误: '" + base + "'");
                }
                int start = parseAtom(rangeParts[0], min, max, names, fieldLabel);
                int end = parseAtom(rangeParts[1], min, max, names, fieldLabel);
                if (start > end) {
                    throw new CronParseException(fieldLabel + "范围起始值大于结束值: '" + base + "'");
                }
                for (int v = start; v <= end; v += step) {
                    bs.set(v);
                }
            } else {
                int val = parseAtom(base, min, max, names, fieldLabel);
                if (stepParts.length == 2) {
                    for (int v = val; v <= max; v += step) {
                        bs.set(v);
                    }
                } else {
                    bs.set(val);
                }
            }
        }
        if (bs.isEmpty()) {
            throw new CronParseException(fieldLabel + "字段未匹配任何有效值");
        }
        return new FieldSpec(bs, min, max, false, detectedStep);
    }

    private static DomFieldSpec parseDomField(String raw) {
        String upper = raw.toUpperCase(Locale.ROOT);
        if ("*".equals(upper) || "?".equals(upper)) {
            return new DomFieldSpec(new BitSet(), true, false, 0, false, 0);
        }
        if ("L".equals(upper)) {
            return new DomFieldSpec(new BitSet(), false, true, 0, false, 0);
        }
        if ("LW".equals(upper) || "WL".equals(upper)) {
            return new DomFieldSpec(new BitSet(), false, false, 0, true, 0);
        }
        if (upper.startsWith("L-")) {
            int offset = parsePositiveInt(upper.substring(2), "日偏移");
            if (offset < 1 || offset > 30) {
                throw new CronParseException("日字段 L-偏移 超出范围 (1-30): '" + raw + "'");
            }
            return new DomFieldSpec(new BitSet(), false, true, offset, false, 0);
        }
        if (upper.endsWith("W") && upper.length() > 1) {
            int target = parsePositiveInt(upper.substring(0, upper.length() - 1), "最近工作日");
            if (target < 1 || target > 31) {
                throw new CronParseException("日字段工作日目标超出范围 (1-31): '" + raw + "'");
            }
            return new DomFieldSpec(new BitSet(), false, false, 0, false, target);
        }
        FieldSpec numeric = parseNumericField(upper, 1, 31, null, "日");
        return new DomFieldSpec(numeric.values(), false, false, 0, false, 0);
    }

    private static DowFieldSpec parseDowField(String raw, Dialect dialect) {
        String upper = raw.toUpperCase(Locale.ROOT);
        if ("*".equals(upper) || "?".equals(upper)) {
            return new DowFieldSpec(new BitSet(), true, 0, 0, 0);
        }
        if ("L".equals(upper)) {
            // Standalone L in DOW means Saturday (Quartz) or Sunday (Spring) — treat as Saturday (6) in Quartz, Sunday (7) in Spring
            int iso = dialect == Dialect.QUARTZ ? 6 : 7;
            BitSet bs = new BitSet(8);
            bs.set(iso);
            return new DowFieldSpec(bs, false, 0, 0, 0);
        }
        if (upper.endsWith("L") && upper.length() > 1 && !upper.contains(",") && !upper.contains("-")) {
            int iso = parseDowAtomToIso(upper.substring(0, upper.length() - 1), dialect);
            return new DowFieldSpec(new BitSet(), false, iso, 0, 0);
        }
        if (upper.contains("#") && !upper.contains(",") && !upper.contains("-")) {
            String[] parts = upper.split("#", -1);
            if (parts.length != 2) {
                throw new CronParseException("周字段 '#' 语法错误: '" + raw + "'");
            }
            int iso = parseDowAtomToIso(parts[0], dialect);
            int nth = parsePositiveInt(parts[1], "第N个星期");
            if (nth < 1 || nth > 5) {
                throw new CronParseException("周字段 '#' 序号超出范围 (1-5): '" + raw + "'");
            }
            return new DowFieldSpec(new BitSet(), false, 0, iso, nth);
        }

        BitSet isoDays = new BitSet(8);
        String[] segments = upper.split(",", -1);
        for (String seg : segments) {
            if (seg.isEmpty()) {
                throw new CronParseException("周字段存在空项: '" + raw + "'");
            }
            String[] stepParts = seg.split("/", -1);
            if (stepParts.length > 2) {
                throw new CronParseException("周字段步长语法错误: '" + seg + "'");
            }
            int step = stepParts.length == 2 ? parsePositiveInt(stepParts[1], "周步长") : 1;
            if (step <= 0 || step > 7) {
                throw new CronParseException("周字段步长超出范围 (1-7): '" + seg + "'");
            }
            String base = stepParts[0];
            if ("*".equals(base)) {
                for (int d = 1; d <= 7; d += step) {
                    isoDays.set(d);
                }
            } else if (base.contains("-")) {
                String[] rangeParts = base.split("-", -1);
                if (rangeParts.length != 2) {
                    throw new CronParseException("周字段范围语法错误: '" + base + "'");
                }
                int start = parseDowAtomToIso(rangeParts[0], dialect);
                int end = parseDowAtomToIso(rangeParts[1], dialect);
                if (start <= end) {
                    for (int d = start; d <= end; d += step) {
                        isoDays.set(d);
                    }
                } else {
                    // Wrap-around e.g. FRI-MON (5 -> 6 -> 7 -> 1) or SUN-FRI (7 -> 1..5)
                    int cur = start;
                    int safety = 0;
                    while (safety++ < 8) {
                        isoDays.set(cur);
                        if (cur == end) {
                            break;
                        }
                        for (int s = 0; s < step; s++) {
                            cur = (cur % 7) + 1;
                            if (cur == end && s < step - 1) {
                                safety = 8;
                                break;
                            }
                        }
                    }
                }
            } else {
                int iso = parseDowAtomToIso(base, dialect);
                if (stepParts.length == 2) {
                    for (int d = iso; d <= 7; d += step) {
                        isoDays.set(d);
                    }
                } else {
                    isoDays.set(iso);
                }
            }
        }
        return new DowFieldSpec(isoDays, false, 0, 0, 0);
    }

    private static int parseDowAtomToIso(String atom, Dialect dialect) {
        if (DOW_NAME_TO_ISO.containsKey(atom)) {
            return DOW_NAME_TO_ISO.get(atom);
        }
        int num = parseNonNegativeInt(atom, "周");
        if (dialect == Dialect.QUARTZ) {
            // Quartz: 1=SUN, 2=MON, 3=TUE, 4=WED, 5=THU, 6=FRI, 7=SAT
            if (num < 1 || num > 7) {
                throw new CronParseException("Quartz 周字段值超出范围 (1-7): '" + atom + "'");
            }
            return num == 1 ? 7 : num - 1;
        }
        // Spring / Unix: 0 or 7 = SUN, 1=MON .. 6=SAT
        if (num < 0 || num > 7) {
            throw new CronParseException("周字段值超出范围 (0-7): '" + atom + "'");
        }
        return num == 0 ? 7 : num;
    }

    private static int parseAtom(String atom, int min, int max, Map<String, Integer> names, String fieldLabel) {
        if (names != null && names.containsKey(atom)) {
            return names.get(atom);
        }
        int val = parseNonNegativeInt(atom, fieldLabel);
        if (val < min || val > max) {
            throw new CronParseException(fieldLabel + "字段值 '" + atom + "' 超出合法范围 (" + min + "-" + max + ")");
        }
        return val;
    }

    private static int parseNonNegativeInt(String s, String fieldLabel) {
        if (s == null || s.isEmpty()) {
            throw new CronParseException(fieldLabel + "字段包含无效数字");
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                throw new CronParseException(fieldLabel + "字段包含非法字符: '" + s + "'");
            }
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new CronParseException(fieldLabel + "字段数值溢出: '" + s + "'");
        }
    }

    private static int parsePositiveInt(String s, String fieldLabel) {
        int val = parseNonNegativeInt(s, fieldLabel);
        if (val <= 0) {
            throw new CronParseException(fieldLabel + "必须大于 0: '" + s + "'");
        }
        return val;
    }

    private static int computeLastWeekday(int year, int month) {
        LocalDate last = YearMonth.of(year, month).atEndOfMonth();
        DayOfWeek dow = last.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY) {
            return last.getDayOfMonth() - 1;
        }
        if (dow == DayOfWeek.SUNDAY) {
            return last.getDayOfMonth() - 2;
        }
        return last.getDayOfMonth();
    }

    private static int computeNearestWeekday(int year, int month, int targetDay) {
        int len = YearMonth.of(year, month).lengthOfMonth();
        int clamped = Math.min(targetDay, len);
        LocalDate d = LocalDate.of(year, month, clamped);
        DayOfWeek dow = d.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY) {
            return clamped == 1 ? 3 : clamped - 1;
        }
        if (dow == DayOfWeek.SUNDAY) {
            return clamped == len ? clamped - 2 : clamped + 1;
        }
        return clamped;
    }

    // =========================================================================
    // Next execution calculation
    // =========================================================================

    private static List<ZonedDateTime> computeNextExecutions(ParsedCron cron, ZonedDateTime reference, int count) {
        List<ZonedDateTime> results = new ArrayList<>(count);
        ZonedDateTime cur = reference.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
        int maxYear = Math.min(MAX_SEARCH_YEAR, reference.getYear() + 12);
        int iterations = 0;

        while (results.size() < count && cur.getYear() <= maxYear && iterations++ < 20_000) {
            int year = cur.getYear();
            int nextYear = cron.year().nextOrSame(year);
            if (nextYear < 0 || nextYear > maxYear) {
                break;
            }
            if (nextYear != year) {
                cur = ZonedDateTime.of(nextYear, 1, 1, 0, 0, 0, 0, cur.getZone());
                continue;
            }

            int month = cur.getMonthValue();
            int nextMonth = cron.month().nextOrSame(month);
            if (nextMonth < 0) {
                cur = ZonedDateTime.of(year + 1, 1, 1, 0, 0, 0, 0, cur.getZone());
                continue;
            }
            if (nextMonth != month) {
                cur = ZonedDateTime.of(year, nextMonth, 1, 0, 0, 0, 0, cur.getZone());
                continue;
            }

            if (!cron.matchesDate(cur.toLocalDate())) {
                LocalDate nextDate = cur.toLocalDate().plusDays(1);
                cur = nextDate.atStartOfDay(cur.getZone());
                continue;
            }

            int hour = cur.getHour();
            int nextHour = cron.hour().nextOrSame(hour);
            if (nextHour < 0) {
                cur = cur.toLocalDate().plusDays(1).atStartOfDay(cur.getZone());
                continue;
            }
            if (nextHour != hour) {
                cur = cur.withHour(nextHour).withMinute(0).withSecond(0);
                continue;
            }

            int minute = cur.getMinute();
            int nextMin = cron.min().nextOrSame(minute);
            if (nextMin < 0) {
                cur = cur.plusHours(1).withMinute(0).withSecond(0);
                continue;
            }
            if (nextMin != minute) {
                cur = cur.withMinute(nextMin).withSecond(0);
                continue;
            }

            int second = cur.getSecond();
            int nextSec = cron.sec().nextOrSame(second);
            if (nextSec < 0) {
                cur = cur.plusMinutes(1).withSecond(0);
                continue;
            }
            if (nextSec != second) {
                cur = cur.withSecond(nextSec);
                continue;
            }

            results.add(cur);
            cur = cur.plusSeconds(1);
        }
        return results;
    }

    // =========================================================================
    // Concise Chinese summary
    // =========================================================================

    private static String describeChinese(
            ParsedCron cron,
            String secRaw,
            String minRaw,
            String hourRaw,
            String domRaw,
            String monthRaw,
            String dowRaw,
            String yearRaw,
            Dialect dialect
    ) {
        boolean allDate = cron.month().wildcard() && cron.dom().wildcard() && cron.dow().wildcard() && cron.year().wildcard();

        // Simple periodic intervals when date is wildcard
        if (allDate) {
            if (cron.hasSeconds() && cron.hour().wildcard() && cron.min().wildcard()) {
                if (cron.sec().wildcard()) {
                    return "每秒执行";
                }
                if (secRaw.contains("/") && (secRaw.startsWith("*/") || secRaw.startsWith("0/"))) {
                    return "每 " + cron.sec().step() + " 秒执行";
                }
            }
            if (cron.hour().wildcard() && (cron.sec().singleValue() == 0 || !cron.hasSeconds())) {
                if (cron.min().wildcard()) {
                    return "每分钟执行";
                }
                if (minRaw.contains("/") && (minRaw.startsWith("*/") || minRaw.startsWith("0/"))) {
                    return "每 " + cron.min().step() + " 分钟执行";
                }
            }
            if ((cron.min().singleValue() == 0) && (cron.sec().singleValue() == 0 || !cron.hasSeconds())) {
                if (cron.hour().wildcard()) {
                    return "每小时整点执行";
                }
                if (hourRaw.contains("/") && (hourRaw.startsWith("*/") || hourRaw.startsWith("0/"))) {
                    return "每 " + cron.hour().step() + " 小时执行";
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        if (!cron.year().wildcard()) {
            sb.append(yearRaw).append("年 ");
        }
        if (!cron.month().wildcard()) {
            sb.append(formatMonthPart(cron.month(), monthRaw)).append(" ");
        }
        if (cron.dom().wildcard() && cron.dow().wildcard()) {
            if (cron.month().wildcard() && cron.year().wildcard()) {
                sb.append("每天 ");
            } else {
                sb.append("每日 ");
            }
        } else {
            if (!cron.dom().wildcard()) {
                sb.append(formatDomPart(cron.dom(), domRaw, cron.month().wildcard())).append(" ");
            }
            if (!cron.dow().wildcard()) {
                sb.append(formatDowPart(cron.dow())).append(" ");
            }
        }

        sb.append(formatTimePart(cron, secRaw, minRaw, hourRaw));
        return sb.toString().trim();
    }

    private static String formatMonthPart(FieldSpec month, String raw) {
        int single = month.singleValue();
        if (single > 0) {
            return "每年 " + single + "月";
        }
        return raw + "月";
    }

    private static String formatDomPart(DomFieldSpec dom, String raw, boolean monthWildcard) {
        String prefix = monthWildcard ? "每月" : "";
        if (dom.lastWeekday()) {
            return prefix + "最后一个工作日";
        }
        if (dom.lastDay()) {
            return dom.lastDayOffset() == 0
                    ? prefix + "最后一天"
                    : prefix + "倒数第" + (dom.lastDayOffset() + 1) + "天";
        }
        if (dom.nearestWeekdayTarget() > 0) {
            return prefix + dom.nearestWeekdayTarget() + "日最近工作日";
        }
        if (dom.fixedDays().cardinality() == 1) {
            return prefix + dom.fixedDays().nextSetBit(1) + "日";
        }
        return prefix + raw + "日";
    }

    private static String formatDowPart(DowFieldSpec dow) {
        if (dow.lastIsoDow() > 0) {
            return "每月最后一个" + chineseDayOfWeek(DayOfWeek.of(dow.lastIsoDow()));
        }
        if (dow.nthIsoDow() > 0) {
            return "每月第" + dow.nthOccurrence() + "个" + chineseDayOfWeek(DayOfWeek.of(dow.nthIsoDow()));
        }
        BitSet bs = dow.isoDays();
        if (bs.cardinality() == 5 && bs.get(1) && bs.get(2) && bs.get(3) && bs.get(4) && bs.get(5)) {
            return "每周一至周五";
        }
        if (bs.cardinality() == 2 && bs.get(6) && bs.get(7)) {
            return "每周末";
        }
        List<String> names = new ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            if (bs.get(d)) {
                names.add(chineseDayOfWeekShort(d));
            }
        }
        return "每周" + String.join("、", names);
    }

    private static String formatTimePart(ParsedCron cron, String secRaw, String minRaw, String hourRaw) {
        int h = cron.hour().singleValue();
        int m = cron.min().singleValue();
        int s = cron.sec().singleValue();
        if (h >= 0 && m >= 0 && (!cron.hasSeconds() || s >= 0)) {
            return cron.hasSeconds()
                    ? String.format("%02d:%02d:%02d", h, m, s)
                    : String.format("%02d:%02d", h, m);
        }
        List<String> parts = new ArrayList<>();
        if (cron.hour().wildcard()) {
            parts.add("每小时");
        } else if (hourRaw.contains("/") && (hourRaw.startsWith("*/") || hourRaw.startsWith("0/"))) {
            parts.add("每" + cron.hour().step() + "小时");
        } else {
            parts.add(hourRaw + "点");
        }
        if (cron.min().wildcard()) {
            parts.add("每分");
        } else if (minRaw.contains("/") && (minRaw.startsWith("*/") || minRaw.startsWith("0/"))) {
            parts.add("每" + cron.min().step() + "分");
        } else {
            parts.add(m >= 0 ? String.format("%02d分", m) : minRaw + "分");
        }
        if (cron.hasSeconds() && s != 0) {
            if (cron.sec().wildcard()) {
                parts.add("每秒");
            } else if (secRaw.contains("/") && (secRaw.startsWith("*/") || secRaw.startsWith("0/"))) {
                parts.add("每" + cron.sec().step() + "秒");
            } else {
                parts.add(s >= 0 ? String.format("%02d秒", s) : secRaw + "秒");
            }
        }
        return String.join(" ", parts);
    }

    private static String chineseDayOfWeek(DayOfWeek dow) {
        return "周" + chineseDayOfWeekShort(dow.getValue());
    }

    private static String chineseDayOfWeekShort(int isoValue) {
        return switch (isoValue) {
            case 1 -> "一";
            case 2 -> "二";
            case 3 -> "三";
            case 4 -> "四";
            case 5 -> "五";
            case 6 -> "六";
            case 7 -> "日";
            default -> "?";
        };
    }

    // =========================================================================
    // Concise English summary
    // =========================================================================

    private static String describeEnglish(
            ParsedCron cron,
            String secRaw,
            String minRaw,
            String hourRaw,
            String domRaw,
            String monthRaw,
            String dowRaw,
            String yearRaw
    ) {
        boolean allDate = cron.month().wildcard() && cron.dom().wildcard() && cron.dow().wildcard() && cron.year().wildcard();

        if (allDate) {
            if (cron.hasSeconds() && cron.hour().wildcard() && cron.min().wildcard()) {
                if (cron.sec().wildcard()) {
                    return "Every second";
                }
                if (secRaw.contains("/") && (secRaw.startsWith("*/") || secRaw.startsWith("0/"))) {
                    int step = cron.sec().step();
                    return step == 1 ? "Every second" : "Every " + step + " seconds";
                }
            }
            if (cron.hour().wildcard() && (cron.sec().singleValue() == 0 || !cron.hasSeconds())) {
                if (cron.min().wildcard()) {
                    return "Every minute";
                }
                if (minRaw.contains("/") && (minRaw.startsWith("*/") || minRaw.startsWith("0/"))) {
                    int step = cron.min().step();
                    return step == 1 ? "Every minute" : "Every " + step + " minutes";
                }
            }
            if ((cron.min().singleValue() == 0) && (cron.sec().singleValue() == 0 || !cron.hasSeconds())) {
                if (cron.hour().wildcard()) {
                    return "Every hour";
                }
                if (hourRaw.contains("/") && (hourRaw.startsWith("*/") || hourRaw.startsWith("0/"))) {
                    int step = cron.hour().step();
                    return step == 1 ? "Every hour" : "Every " + step + " hours";
                }
            }
        }

        List<String> dateParts = new ArrayList<>();
        if (cron.dom().wildcard() && cron.dow().wildcard()) {
            dateParts.add("Daily");
        } else {
            if (!cron.dom().wildcard()) {
                dateParts.add(formatDomPartEnglish(cron.dom(), domRaw, cron.month().wildcard()));
            }
            if (!cron.dow().wildcard()) {
                dateParts.add(formatDowPartEnglish(cron.dow()));
            }
        }
        if (!cron.month().wildcard()) {
            dateParts.add("in " + formatMonthPartEnglish(cron.month(), monthRaw));
        }
        if (!cron.year().wildcard()) {
            dateParts.add("(" + yearRaw + ")");
        }

        String timePart = formatTimePartEnglish(cron, secRaw, minRaw, hourRaw);
        return String.join(" ", dateParts) + " " + timePart;
    }

    private static String formatMonthPartEnglish(FieldSpec month, String raw) {
        int single = month.singleValue();
        if (single > 0) {
            return englishMonthShort(single);
        }
        return "months " + raw;
    }

    private static String formatDomPartEnglish(DomFieldSpec dom, String raw, boolean monthWildcard) {
        String scope = monthWildcard ? " of every month" : "";
        if (dom.lastWeekday()) {
            return "Last weekday" + scope;
        }
        if (dom.lastDay()) {
            return dom.lastDayOffset() == 0
                    ? "Last day" + scope
                    : dom.lastDayOffset() + " days before month end";
        }
        if (dom.nearestWeekdayTarget() > 0) {
            return "Nearest weekday to day " + dom.nearestWeekdayTarget() + scope;
        }
        if (dom.fixedDays().cardinality() == 1) {
            return (monthWildcard ? "Monthly on day " : "On day ") + dom.fixedDays().nextSetBit(1);
        }
        return (monthWildcard ? "Monthly on days " : "On days ") + raw;
    }

    private static String formatDowPartEnglish(DowFieldSpec dow) {
        if (dow.lastIsoDow() > 0) {
            return "Last " + englishDayOfWeekShort(dow.lastIsoDow()) + " of every month";
        }
        if (dow.nthIsoDow() > 0) {
            return englishOrdinal(dow.nthOccurrence()) + " " + englishDayOfWeekShort(dow.nthIsoDow()) + " of every month";
        }
        BitSet bs = dow.isoDays();
        if (bs.cardinality() == 5 && bs.get(1) && bs.get(2) && bs.get(3) && bs.get(4) && bs.get(5)) {
            return "Mon-Fri";
        }
        if (bs.cardinality() == 2 && bs.get(6) && bs.get(7)) {
            return "Weekends";
        }
        List<String> names = new ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            if (bs.get(d)) {
                names.add(englishDayOfWeekShort(d));
            }
        }
        return "Every " + String.join(", ", names);
    }

    private static String formatTimePartEnglish(ParsedCron cron, String secRaw, String minRaw, String hourRaw) {
        int h = cron.hour().singleValue();
        int m = cron.min().singleValue();
        int s = cron.sec().singleValue();
        if (h >= 0 && m >= 0 && (!cron.hasSeconds() || s >= 0)) {
            return "at " + (cron.hasSeconds()
                    ? String.format("%02d:%02d:%02d", h, m, s)
                    : String.format("%02d:%02d", h, m));
        }
        List<String> parts = new ArrayList<>();
        if (cron.hour().wildcard()) {
            parts.add("every hour");
        } else if (hourRaw.contains("/") && (hourRaw.startsWith("*/") || hourRaw.startsWith("0/"))) {
            parts.add("every " + cron.hour().step() + " hours");
        } else {
            parts.add("hour " + hourRaw);
        }
        if (cron.min().wildcard()) {
            parts.add("every minute");
        } else if (minRaw.contains("/") && (minRaw.startsWith("*/") || minRaw.startsWith("0/"))) {
            parts.add("every " + cron.min().step() + " minutes");
        } else {
            parts.add("minute " + (m >= 0 ? String.format("%02d", m) : minRaw));
        }
        if (cron.hasSeconds() && s != 0) {
            if (cron.sec().wildcard()) {
                parts.add("every second");
            } else if (secRaw.contains("/") && (secRaw.startsWith("*/") || secRaw.startsWith("0/"))) {
                parts.add("every " + cron.sec().step() + " seconds");
            } else {
                parts.add("second " + (s >= 0 ? String.format("%02d", s) : secRaw));
            }
        }
        return String.join(", ", parts);
    }

    private static String englishDayOfWeekShort(int isoValue) {
        return switch (isoValue) {
            case 1 -> "Mon";
            case 2 -> "Tue";
            case 3 -> "Wed";
            case 4 -> "Thu";
            case 5 -> "Fri";
            case 6 -> "Sat";
            case 7 -> "Sun";
            default -> "?";
        };
    }

    private static String englishMonthShort(int month) {
        return switch (month) {
            case 1 -> "Jan";
            case 2 -> "Feb";
            case 3 -> "Mar";
            case 4 -> "Apr";
            case 5 -> "May";
            case 6 -> "Jun";
            case 7 -> "Jul";
            case 8 -> "Aug";
            case 9 -> "Sep";
            case 10 -> "Oct";
            case 11 -> "Nov";
            case 12 -> "Dec";
            default -> String.valueOf(month);
        };
    }

    private static String englishOrdinal(int n) {
        return switch (n) {
            case 1 -> "1st";
            case 2 -> "2nd";
            case 3 -> "3rd";
            default -> n + "th";
        };
    }
}
