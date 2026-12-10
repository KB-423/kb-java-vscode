package dev.kblang.semantic;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Group D specification tests for {@code kb-java-server}:
 * zero false diagnostics across multi-module/generated/JAR/JDK (D1)
 * and accurate error reporting + full-identifier diagnostic ranges (D2).
 */
class GroupDDiagnosticsSpecTest {

    private static final long TIMEOUT_SEC = 10;
    private KbJavaLanguageServer activeServer;

    @AfterEach
    void tearDown() throws Exception {
        if (activeServer != null) {
            activeServer.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
            activeServer = null;
        }
    }

    @Test
    @DisplayName("D1: Valid multi-module file referencing direct/transitive siblings, generated sources, JAR, and JDK has 0 errors")
    void d1_validCrossModuleGeneratedJarAndJdkFileHasZeroErrors(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        List<Diagnostic> errors = errorsFor(f.server, f.validFile);
        assertTrue(errors.isEmpty(), "Valid multi-module file must produce 0 errors, got: " + errors);
    }

    @Test
    @DisplayName("D2: Syntax, unresolved symbol, type mismatch, unrelated module, and scope violation report full-identifier Error ranges")
    void d2_realErrorsReportFullIdentifierRangesAndCatchScopeAndIsolationViolations(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);

        // 1. Unresolved symbol: diagnostic range spans full identifier `MissingSymbolName`, not 1 char
        Path unresolved = f.corePkg.resolve("UnresolvedErr.java");
        Files.writeString(unresolved, """
                package core;
                public class UnresolvedErr {
                    MissingSymbolName broken;
                }
                """);
        List<Diagnostic> unresolvedErrors = errorsFor(f.server, unresolved);
        assertFalse(unresolvedErrors.isEmpty(), "Expected error for MissingSymbolName");
        Diagnostic symDiag = unresolvedErrors.get(0);
        assertEquals(2, symDiag.getRange().getStart().getLine());
        int span = symDiag.getRange().getEnd().getCharacter() - symDiag.getRange().getStart().getCharacter();
        assertTrue(span >= "MissingSymbolName".length(),
                "Diagnostic range must span full identifier, got span=" + span + ", range=" + symDiag.getRange());

        // 2. Type mismatch
        Path typeErr = f.corePkg.resolve("TypeMismatchErr.java");
        Files.writeString(typeErr, """
                package core;
                public class TypeMismatchErr {
                    int n = "not-an-int";
                }
                """);
        assertFalse(errorsFor(f.server, typeErr).isEmpty(), "Expected type mismatch error");

        // 3. Syntax error
        Path syntaxErr = f.corePkg.resolve("SyntaxErr.java");
        Files.writeString(syntaxErr, """
                package core;
                public class SyntaxErr {
                    void f() { int a = 1 }
                }
                """);
        assertFalse(errorsFor(f.server, syntaxErr).isEmpty(), "Expected syntax error for missing semicolon");

        // 4. Unrelated module import
        Path unrelatedErr = f.corePkg.resolve("UnrelatedErr.java");
        Files.writeString(unrelatedErr, """
                package core;
                import secret.HiddenClass;
                public class UnrelatedErr {
                    HiddenClass leaked;
                }
                """);
        assertFalse(errorsFor(f.server, unrelatedErr).isEmpty(), "Expected error importing unrelated module");

        // 5. Scope violation: main source referencing test source
        Path scopeErr = f.corePkg.resolve("ScopeErr.java");
        Files.writeString(scopeErr, """
                package core;
                public class ScopeErr {
                    String s = TestOnlySupport.tag();
                }
                """);
        assertFalse(errorsFor(f.server, scopeErr).isEmpty(), "Expected error when main references src/test/java");
    }

    private Fixture createFixture(Path tempDir) throws Exception {
        Path jar = buildJar(
                tempDir.resolve("jars"),
                "ext-diag-1.0.jar",
                "com/diag/ExtLib.java",
                "package com.diag; public class ExtLib { public static String ok() { return \"ok\"; } }"
        );
        Path commonRoot = tempDir.resolve("mod-common");
        Path sysRoot = tempDir.resolve("mod-system");
        Path coreRoot = tempDir.resolve("mod-core");
        Path unrelatedRoot = tempDir.resolve("mod-unrelated");

        Path commonPkg = Files.createDirectories(commonRoot.resolve("src/main/java/common"));
        Path sysPkg = Files.createDirectories(sysRoot.resolve("src/main/java/system"));
        Path corePkg = Files.createDirectories(coreRoot.resolve("src/main/java/core"));
        Path coreTestPkg = Files.createDirectories(coreRoot.resolve("src/test/java/core"));
        Path coreGenPkg = Files.createDirectories(coreRoot.resolve("target/generated-sources/annotations/gen"));
        Path unrelatedPkg = Files.createDirectories(unrelatedRoot.resolve("src/main/java/secret"));

        Files.writeString(commonPkg.resolve("BaseModel.java"), "package common; public class BaseModel { public String id() { return \"1\"; } }");
        Files.writeString(sysPkg.resolve("SysUser.java"), "package system; import common.BaseModel; public class SysUser extends BaseModel {}");
        Files.writeString(coreGenPkg.resolve("GenConst.java"), "package gen; public class GenConst { public static final String K = \"k\"; }");
        Files.writeString(coreTestPkg.resolve("TestOnlySupport.java"), "package core; public class TestOnlySupport { public static String tag() { return \"t\"; } }");
        Files.writeString(unrelatedPkg.resolve("HiddenClass.java"), "package secret; public class HiddenClass {}");

        Path validFile = corePkg.resolve("ValidConsumer.java");
        Files.writeString(validFile, """
                package core;
                import com.diag.ExtLib;
                import gen.GenConst;
                import system.SysUser;
                import java.util.List;
                public class ValidConsumer {
                    List<String> items = List.of(new SysUser().id(), ExtLib.ok(), GenConst.K);
                }
                """);

        ModuleInfo common = mavenModule("mod-common", commonRoot);
        ModuleInfo sys = mavenModule("mod-system", sysRoot, common);
        ModuleInfo core = mavenModule("mod-core", coreRoot, sys);
        core.setTestSourceRoots(List.of(coreRoot.resolve("src/test/java").toString()));
        core.setClasspath(List.of(jar.toString()));
        ModuleInfo unrelated = mavenModule("mod-unrelated", unrelatedRoot);

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ctx.setModules(List.of(common, sys, core, unrelated));

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        server.updateWorkspace(ctx);
        this.activeServer = server;
        return new Fixture(server, corePkg, validFile);
    }

    private static List<Diagnostic> errorsFor(KbJavaLanguageServer server, Path file) {
        URI normalized = file.toAbsolutePath().normalize().toUri();
        Map<URI, List<Diagnostic>> map = server.getCompilerEngine().diagnose(file.toUri());
        return map.getOrDefault(normalized, List.of()).stream()
                .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                .toList();
    }

    private static ModuleInfo mavenModule(String name, Path root, ModuleInfo... deps) {
        ModuleInfo m = new ModuleInfo(name, root.toString());
        m.setGroupId("dev.kblang.groupd");
        m.setSourceRoots(List.of(root.resolve("src/main/java").toString()));
        m.setLanguages(List.of("java"));
        for (ModuleInfo d : deps) {
            m.getDependencies().add(new DependencyInfo(
                    m.getGroupId(), d.getName(), "1.0.0-SNAPSHOT", "compile",
                    Path.of(d.getRootDir()).resolve("pom.xml").toString(), null
            ));
        }
        return m;
    }

    private static Path buildJar(Path workDir, String jarName, String relJavaPath, String source) throws Exception {
        Path javaFile = workDir.resolve("src").resolve(relJavaPath);
        Files.createDirectories(javaFile.getParent());
        Files.writeString(javaFile, source);
        Path classesDir = Files.createDirectories(workDir.resolve("classes"));
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, "-g", "-d", classesDir.toString(), javaFile.toString()));
        String classEntry = relJavaPath.replace(".java", ".class");
        Path jarPath = workDir.resolve(jarName);
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            jos.putNextEntry(new JarEntry(classEntry));
            jos.write(Files.readAllBytes(classesDir.resolve(classEntry)));
            jos.closeEntry();
        }
        return jarPath;
    }

    private record Fixture(KbJavaLanguageServer server, Path corePkg, Path validFile) {
    }
}
