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
    void recoversSymbolsAndBlockPathWhenSyntaxErrorIsOnAnotherLine() {
        String brokenElsewhere = """
                plugins {
                    id 'java'
                def bad = ((((
                }

                dependencies {
                    implementation 'org.slf4j:slf4j-api:2.0.16'
                }
                """;
        AnalyzeGroovyScriptResult res = GroovyScriptAnalyzer.analyze(
                new AnalyzeGroovyScriptParams("build.gradle", brokenElsewhere, 6, 4)
        );
        assertFalse(res.getDiagnostics().isEmpty(), "Expected Groovy syntax diagnostic on broken line");
        assertEquals(List.of("dependencies"), res.getBlockPath(),
                "Expected blockPath recovery even when syntax error is on a different line");
        assertTrue(res.getSymbols().stream().anyMatch(s -> "dependencies".equals(s.getName())),
                "Expected symbols recovery even when syntax error is on a different line");
    }

    @Test
    void extractsIncludeAndIncludeBuildReferencesFromSettingsGradle() {
        String settings = """
                rootProject.name = 'demo'
                includeBuild 'included-lib'
                include ':app', ':core'
                """;
        AnalyzeGroovyScriptResult res = GroovyScriptAnalyzer.analyze(
                new AnalyzeGroovyScriptParams("settings.gradle", settings, 1, 10)
        );
        assertTrue(res.getDiagnostics().isEmpty());
        assertTrue(res.getReferences().stream().anyMatch(r -> "includeBuild".equals(r.getKind()) && "included-lib".equals(r.getTarget())));
        assertTrue(res.getReferences().stream().anyMatch(r -> "include".equals(r.getKind()) && ":app".equals(r.getTarget())));
        assertTrue(res.getReferences().stream().anyMatch(r -> "include".equals(r.getKind()) && ":core".equals(r.getTarget())));
    }

    @Test
    void resolveGradleApiClassSearchesOnlyExplicitScriptClasspathJars(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) throws Exception {
        java.nio.file.Path libDir = java.nio.file.Files.createDirectories(tempDir.resolve("lib"));
        java.nio.file.Path pluginsDir = java.nio.file.Files.createDirectories(libDir.resolve("plugins"));
        java.nio.file.Path listedJar = pluginsDir.resolve("gradle-plugin-a.jar");
        java.nio.file.Path unlistedSiblingJar = libDir.resolve("gradle-core-api.jar");

        try (java.util.jar.JarOutputStream jos = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(listedJar))) {
            jos.putNextEntry(new java.util.jar.JarEntry("org/example/ListedApi.class"));
            jos.write(new byte[]{0});
            jos.closeEntry();
        }
        try (java.util.jar.JarOutputStream jos = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(unlistedSiblingJar))) {
            jos.putNextEntry(new java.util.jar.JarEntry("org/gradle/api/Project.class"));
            jos.write(new byte[]{0});
            jos.closeEntry();
        }

        String found = GroovyScriptAnalyzer.resolveGradleApiClass("org.example.ListedApi", List.of(listedJar.toString()));
        assertNotNull(found);
        assertTrue(found.endsWith("!/org/example/ListedApi.class"));

        // Must NOT traverse up to parent lib/ directory to discover unlisted sibling JARs
        String notFound = GroovyScriptAnalyzer.resolveGradleApiClass("org.gradle.api.Project", List.of(listedJar.toString()));
        assertNull(notFound, "Must not scan unlisted parent/sibling JARs outside explicit scriptClasspath");
    }
}
