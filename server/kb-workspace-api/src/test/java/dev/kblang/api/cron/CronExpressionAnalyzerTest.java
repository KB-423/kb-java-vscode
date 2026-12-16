package dev.kblang.api.cron;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class CronExpressionAnalyzerTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    // 2026-12-16 10:00:00 (Wednesday)
    private static final ZonedDateTime BASE_TIME = ZonedDateTime.of(2026, 12, 16, 10, 0, 0, 0, SHANGHAI);

    @Test
    void parsesSpring6FieldAndComputesNextExecutions() {
        Optional<CronExpressionAnalyzer.CronAnalysis> opt = CronExpressionAnalyzer.analyzeStandalone(
                "0 30 8 * * 1-5", CronExpressionAnalyzer.Dialect.SPRING, SHANGHAI, BASE_TIME, 5
        );
        assertTrue(opt.isPresent());
        CronExpressionAnalyzer.CronAnalysis res = opt.get();
        assertTrue(res.valid());
        assertEquals("Spring Cron (6 fields)", res.dialectLabel());
        assertEquals("每周一至周五 08:30:00", res.summary());
        assertEquals(5, res.nextExecutions().size());
        assertEquals(ZonedDateTime.of(2026, 12, 17, 8, 30, 0, 0, SHANGHAI), res.nextExecutions().get(0));
        assertEquals(ZonedDateTime.of(2026, 12, 18, 8, 30, 0, 0, SHANGHAI), res.nextExecutions().get(1));
        assertEquals(ZonedDateTime.of(2026, 12, 21, 8, 30, 0, 0, SHANGHAI), res.nextExecutions().get(2));
        assertTrue(res.toHoverMarkdown().contains("2026-12-17 08:30:00"));
        assertTrue(res.toHoverMarkdown().contains("Asia/Shanghai"));
    }

    @Test
    void parsesUnix5FieldAndSpringMacros() {
        var unix = CronExpressionAnalyzer.analyzeStandalone(
                "*/15 * * * *", CronExpressionAnalyzer.Dialect.SPRING, SHANGHAI, BASE_TIME, 3
        ).orElseThrow();
        assertEquals("Unix Cron (5 fields)", unix.dialectLabel());
        assertEquals("每 15 分钟执行", unix.summary());
        assertEquals(ZonedDateTime.of(2026, 12, 16, 10, 15, 0, 0, SHANGHAI), unix.nextExecutions().get(0));
        assertEquals(ZonedDateTime.of(2026, 12, 16, 10, 30, 0, 0, SHANGHAI), unix.nextExecutions().get(1));

        var daily = CronExpressionAnalyzer.analyzeStandalone(
                "@daily", CronExpressionAnalyzer.Dialect.SPRING, SHANGHAI, BASE_TIME, 2
        ).orElseThrow();
        assertEquals("Spring Cron Macro", daily.dialectLabel());
        assertEquals("每天 00:00:00", daily.summary());
        assertEquals(ZonedDateTime.of(2026, 12, 17, 0, 0, 0, 0, SHANGHAI), daily.nextExecutions().get(0));
    }

    @Test
    void parsesQuartz7FieldAndSpecialModifiers() {
        var lastDay = CronExpressionAnalyzer.analyzeStandalone(
                "0 59 23 L * ? 2026-2027", CronExpressionAnalyzer.Dialect.QUARTZ, SHANGHAI, BASE_TIME, 3
        ).orElseThrow();
        assertEquals("Quartz Cron (7 fields)", lastDay.dialectLabel());
        assertTrue(lastDay.summary().contains("最后一天"));
        assertEquals(ZonedDateTime.of(2026, 12, 31, 23, 59, 0, 0, SHANGHAI), lastDay.nextExecutions().get(0));
        assertEquals(ZonedDateTime.of(2027, 1, 31, 23, 59, 0, 0, SHANGHAI), lastDay.nextExecutions().get(1));
        assertEquals(ZonedDateTime.of(2027, 2, 28, 23, 59, 0, 0, SHANGHAI), lastDay.nextExecutions().get(2));

        var leapDay = CronExpressionAnalyzer.analyzeStandalone(
                "0 0 0 29 2 ?", CronExpressionAnalyzer.Dialect.SPRING, SHANGHAI, BASE_TIME, 1
        ).orElseThrow();
        assertEquals(ZonedDateTime.of(2028, 2, 29, 0, 0, 0, 0, SHANGHAI), leapDay.nextExecutions().get(0));

        var secondMon = CronExpressionAnalyzer.analyzeStandalone(
                "0 0 9 ? * MON#2", CronExpressionAnalyzer.Dialect.SPRING, SHANGHAI, BASE_TIME, 1
        ).orElseThrow();
        assertEquals(ZonedDateTime.of(2027, 1, 11, 9, 0, 0, 0, SHANGHAI), secondMon.nextExecutions().get(0));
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
