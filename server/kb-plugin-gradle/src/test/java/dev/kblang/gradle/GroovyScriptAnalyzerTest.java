package dev.kblang.gradle;

import dev.kblang.api.rpc.AnalyzeGroovyScriptParams;
import dev.kblang.api.rpc.AnalyzeGroovyScriptResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GroovyScriptAnalyzerTest {

    @Test
    void extractsBlockPathSymbolsFoldingAndReferencesFromValidGroovyBuildScript() {
        String script = """
                plugins {
                    id 'java'
                }

                apply from: 'gradle/common.gradle'

                android {
                    defaultConfig {
                        minSdk 24
                    }
                }

                dependencies {
                    implementation project(':mod-core')
                    implementation libs.guava
                    // fake { brace in comment should never confuse AST
                    def fakeStr = "fake { brace in string"
                }

                tasks.register('customCheck') {
                    doLast {
                        println 'ok'
                    }
                }
                """;

        int minSdkLine = 8;
        AnalyzeGroovyScriptResult res = GroovyScriptAnalyzer.analyze(
                new AnalyzeGroovyScriptParams("build.gradle", script, minSdkLine, 12)
        );

        assertTrue(res.getDiagnostics().isEmpty(), "Valid Groovy script must have 0 diagnostics, got: " + res.getDiagnostics());
        assertEquals(List.of("android", "defaultConfig"), res.getBlockPath(),
                "Expected nested AST block path ['android', 'defaultConfig']");

        assertTrue(res.getSymbols().stream().anyMatch(s -> "plugins".equals(s.getName())));
        assertTrue(res.getSymbols().stream().anyMatch(s -> "android".equals(s.getName())
                && s.getChildren().stream().anyMatch(c -> "defaultConfig".equals(c.getName()))));
        assertTrue(res.getSymbols().stream().anyMatch(s -> "dependencies".equals(s.getName())));
        assertTrue(res.getSymbols().stream().anyMatch(s -> s.getName().contains("customCheck")));

        assertFalse(res.getFoldingRanges().isEmpty(), "Expected multi-line folding ranges");

        assertTrue(res.getReferences().stream().anyMatch(
                r -> "project".equals(r.getKind()) && ":mod-core".equals(r.getTarget())
        ), "Expected project(':mod-core') reference");
        assertTrue(res.getReferences().stream().anyMatch(
                r -> "applyFrom".equals(r.getKind()) && "gradle/common.gradle".equals(r.getTarget())
        ), "Expected apply from: 'gradle/common.gradle' reference");
        assertTrue(res.getReferences().stream().anyMatch(
                r -> "versionCatalog".equals(r.getKind()) && "libs.guava".equals(r.getTarget())
        ), "Expected libs.guava version catalog reference");
    }

    @Test
    void reportsExactGroovySyntaxErrorsAndRecoversBlockPathWhileTyping() {
        String broken = """
                dependencies {
                    implementation(
                }
                """;
        AnalyzeGroovyScriptResult res = GroovyScriptAnalyzer.analyze(
                new AnalyzeGroovyScriptParams("build.gradle", broken, 1, 19)
        );
        assertFalse(res.getDiagnostics().isEmpty(), "Expected Groovy syntax diagnostic for unclosed '('");
        assertEquals("error", res.getDiagnostics().get(0).getSeverity());
        assertEquals(List.of("dependencies"), res.getBlockPath(),
                "Expected blockPath recovery while typing inside dependencies { ... }");
    }

    @Test
    void extractsIncludeReferencesFromSettingsGradle() {
        String settings = """
                rootProject.name = 'demo'
                include ':app', ':core'
                """;
        AnalyzeGroovyScriptResult res = GroovyScriptAnalyzer.analyze(
                new AnalyzeGroovyScriptParams("settings.gradle", settings, 1, 10)
        );
        assertTrue(res.getDiagnostics().isEmpty());
        assertTrue(res.getReferences().stream().anyMatch(r -> "include".equals(r.getKind()) && ":app".equals(r.getTarget())));
        assertTrue(res.getReferences().stream().anyMatch(r -> "include".equals(r.getKind()) && ":core".equals(r.getTarget())));
    }
}
