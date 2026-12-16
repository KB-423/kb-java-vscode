package dev.kblang.api.cron;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class CronExpressionAnalyzerTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    // 2026-12-16 10:00:00 (Wednesday)
    private static final ZonedDateTime BASE_TIME = ZonedDateTime.of(2026, 12, 16, 10, 0, 0, 0, SHANGHAI);

    @Test
    void parsesSpring6FieldAndComputesNextExecutionsInChineseAndEnglish() {
        CronExpressionAnalyzer.CronAnalysis zh = CronExpressionAnalyzer.analyzeStandalone(
                "0 30 8 * * 1-5", CronExpressionAnalyzer.Dialect.SPRING, SHANGHAI, BASE_TIME, 5, Locale.SIMPLIFIED_CHINESE
        ).orElseThrow();
        assertTrue(zh.valid());
        assertEquals("Spring Cron (6 fields)", zh.dialectLabel());
        assertEquals("每周一至周五 08:30:00", zh.summary());
        assertEquals("每周一至周五 08:30:00", zh.toInlayLabel());
        assertFalse(zh.toInlayLabel().startsWith("↳"));
        assertEquals(5, zh.nextExecutions().size());
        assertEquals(ZonedDateTime.of(2026, 12, 17, 8, 30, 0, 0, SHANGHAI), zh.nextExecutions().get(0));
        assertEquals(ZonedDateTime.of(2026, 12, 18, 8, 30, 0, 0, SHANGHAI), zh.nextExecutions().get(1));
        assertEquals(ZonedDateTime.of(2026, 12, 21, 8, 30, 0, 0, SHANGHAI), zh.nextExecutions().get(2));
        assertTrue(zh.toHoverMarkdown().contains("2026-12-17 08:30:00"));
        assertTrue(zh.toHoverMarkdown().contains("周四"));
        assertTrue(zh.toHoverMarkdown().contains("Asia/Shanghai"));

        // Non-Chinese locales (e.g. English, Japanese, German) must render in English
        for (Locale nonZh : List.of(Locale.ENGLISH, Locale.JAPANESE, Locale.GERMAN)) {
            CronExpressionAnalyzer.CronAnalysis en = CronExpressionAnalyzer.analyzeStandalone(
                    "0 30 8 * * 1-5", CronExpressionAnalyzer.Dialect.SPRING, SHANGHAI, BASE_TIME, 5, nonZh
            ).orElseThrow();
            assertEquals("Mon-Fri at 08:30:00", en.summary());
            assertEquals("Mon-Fri at 08:30:00", en.toInlayLabel());
            assertTrue(en.toHoverMarkdown().contains("**Cron Expression**"));
            assertTrue(en.toHoverMarkdown().contains("Next 5 executions:"));
            assertTrue(en.toHoverMarkdown().contains("2026-12-17 08:30:00"));
            assertTrue(en.toHoverMarkdown().contains("(Thu)"));
        }
    }

    @Test
    void parsesUnix5FieldAndSpringMacros() {
        var unixZh = CronExpressionAnalyzer.analyzeStandalone(
                "*/15 * * * *", CronExpressionAnalyzer.Dialect.SPRING, SHANGHAI, BASE_TIME, 3, Locale.SIMPLIFIED_CHINESE
        ).orElseThrow();
        assertEquals("Unix Cron (5 fields)", unixZh.dialectLabel());
        assertEquals("每 15 分钟执行", unixZh.summary());
        assertEquals(ZonedDateTime.of(2026, 12, 16, 10, 15, 0, 0, SHANGHAI), unixZh.nextExecutions().get(0));
        assertEquals(ZonedDateTime.of(2026, 12, 16, 10, 30, 0, 0, SHANGHAI), unixZh.nextExecutions().get(1));

        var unixEn = CronExpressionAnalyzer.analyzeStandalone(
                "*/15 * * * *", CronExpressionAnalyzer.Dialect.SPRING, SHANGHAI, BASE_TIME, 3, Locale.US
        ).orElseThrow();
        assertEquals("Every 15 minutes", unixEn.summary());

        var dailyZh = CronExpressionAnalyzer.analyzeStandalone(
                "@daily", CronExpressionAnalyzer.Dialect.SPRING, SHANGHAI, BASE_TIME, 2, Locale.SIMPLIFIED_CHINESE
        ).orElseThrow();
        assertEquals("Spring Cron Macro", dailyZh.dialectLabel());
        assertEquals("每天 00:00:00", dailyZh.summary());
        assertEquals(ZonedDateTime.of(2026, 12, 17, 0, 0, 0, 0, SHANGHAI), dailyZh.nextExecutions().get(0));

        var dailyEn = CronExpressionAnalyzer.analyzeStandalone(
                "@daily", CronExpressionAnalyzer.Dialect.SPRING, SHANGHAI, BASE_TIME, 2, Locale.ENGLISH
        ).orElseThrow();
        assertEquals("Daily at 00:00:00", dailyEn.summary());
    }

    @Test
    void parsesQuartz7FieldAndSpecialModifiers() {
        var lastDay = CronExpressionAnalyzer.analyzeStandalone(
                "0 59 23 L * ? 2026-2027", CronExpressionAnalyzer.Dialect.QUARTZ, SHANGHAI, BASE_TIME, 3, Locale.SIMPLIFIED_CHINESE
        ).orElseThrow();
        assertEquals("Quartz Cron (7 fields)", lastDay.dialectLabel());
        assertTrue(lastDay.summary().contains("最后一天"));
        assertEquals(ZonedDateTime.of(2026, 12, 31, 23, 59, 0, 0, SHANGHAI), lastDay.nextExecutions().get(0));
        assertEquals(ZonedDateTime.of(2027, 1, 31, 23, 59, 0, 0, SHANGHAI), lastDay.nextExecutions().get(1));
        assertEquals(ZonedDateTime.of(2027, 2, 28, 23, 59, 0, 0, SHANGHAI), lastDay.nextExecutions().get(2));

        var lastDayEn = CronExpressionAnalyzer.analyzeStandalone(
                "0 59 23 L * ? 2026-2027", CronExpressionAnalyzer.Dialect.QUARTZ, SHANGHAI, BASE_TIME, 3, Locale.ENGLISH
        ).orElseThrow();
        assertTrue(lastDayEn.summary().contains("Last day of every month"));

        var leapDay = CronExpressionAnalyzer.analyzeStandalone(
                "0 0 0 29 2 ?", CronExpressionAnalyzer.Dialect.SPRING, SHANGHAI, BASE_TIME, 1, Locale.ENGLISH
        ).orElseThrow();
        assertEquals(ZonedDateTime.of(2028, 2, 29, 0, 0, 0, 0, SHANGHAI), leapDay.nextExecutions().get(0));

        var secondMon = CronExpressionAnalyzer.analyzeStandalone(
                "0 0 9 ? * MON#2", CronExpressionAnalyzer.Dialect.SPRING, SHANGHAI, BASE_TIME, 1, Locale.ENGLISH
        ).orElseThrow();
        assertEquals(ZonedDateTime.of(2027, 1, 11, 9, 0, 0, 0, SHANGHAI), secondMon.nextExecutions().get(0));
        assertTrue(secondMon.summary().contains("2nd Mon of every month"));
    }

    @Test
    void rejectsNonStandaloneOrInvalidStrings() {
        List<String> nonCrons = List.of(
                "",
                "hello world",
                "cron: 0 30 8 * * ?",
                "0 30 8 * * ? extra",
                "0 30 8 * * ?\nnext line",
                "${task.sync.cron}",
                "0 60 8 * * ?",
                "0 30 25 * * ?",
                "0 30 8 ? * ?",
                "SELECT * FROM users"
        );
        for (String s : nonCrons) {
            assertTrue(CronExpressionAnalyzer.analyzeStandalone(s).isEmpty(),
                    "Expected non-cron string to be rejected: '" + s + "'");
        }
    }
}
