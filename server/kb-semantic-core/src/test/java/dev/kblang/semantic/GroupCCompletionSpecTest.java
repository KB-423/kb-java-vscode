package dev.kblang.semantic;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Group C specification tests for {@code kb-java-server}:
 * complete coverage of C1–C10 in {@code docs/lsp-capability-spec.md}.
 */
class GroupCCompletionSpecTest {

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
    @DisplayName("C1 & C2: All visible sources coexist without shadowing and obey ranking + module isolation")
    void c1_c2_allSourcesCoexistAndRespectRankingAndIsolation(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);

        // Prefix `Sys` matches: same-pkg `SysLocal`, sibling module `SysUser`, external JAR `SysJarTool`, JDK `System`
        // And MUST NOT include unrelated module's `SysSecret`
        CursorSource cs = CursorSource.parse("""
                package core;
                public class Scratch {
                    void test() {
                        Sys$0
                    }
                }
                """);
        Path file = f.corePkg.resolve("Scratch.java");
        Files.writeString(file, cs.text());
        openDoc(f, file, cs.text());

        CompletionList list = complete(f, file, cs.position());
        List<String> labels = labelsOf(list);
        assertTrue(labels.contains("SysLocal"), "Missing same-package SysLocal: " + labels);
        assertTrue(labels.contains("SysUser"), "Missing sibling-module SysUser: " + labels);
        assertTrue(labels.contains("SysJarTool"), "Missing dependency JAR SysJarTool: " + labels);
        assertTrue(labels.contains("System"), "Missing JDK System: " + labels);
        assertFalse(labels.contains("SysSecret"), "Unrelated module SysSecret must be isolated: " + labels);

        // Ranking: same-package workspace class ranks ahead of dependency JAR and JDK
        int idxLocal = labels.indexOf("SysLocal");
        int idxJar = labels.indexOf("SysJarTool");
        assertTrue(idxLocal < idxJar,
                "Expected same-package SysLocal (" + idxLocal + ") to rank before JAR SysJarTool (" + idxJar + ")");
    }

    @Test
    @DisplayName("C3: Auto-import adds import edit for non-conflicting class and inserts FQN on simple-name conflict")
    void c3_autoImportAndSimpleNameConflictInsertsFqn(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);

        // 1. Non-conflicting cross-module class attaches import edit
        CursorSource noConflict = CursorSource.parse("""
                package core;
                public class ImportDemo {
                    void f() {
                        SysUs$0
                    }
                }
                """);
        Path file = f.corePkg.resolve("ImportDemo.java");
        Files.writeString(file, noConflict.text());
        openDoc(f, file, noConflict.text());

        CompletionItem sysUser = findItem(complete(f, file, noConflict.position()), "SysUser");
        assertEquals("SysUser", sysUser.getInsertText());
        assertNotNull(sysUser.getAdditionalTextEdits());
        assertTrue(sysUser.getAdditionalTextEdits().stream()
                .anyMatch(e -> e.getNewText().contains("import system.SysUser;")));

        // 2. Simple-name conflict: file already imports java.util.Date, completing java.sql.Date inserts FQN
        CursorSource conflict = CursorSource.parse("""
                package core;
                import java.util.Date;
                public class ImportDemo {
                    void f() {
                        Dat$0
                    }
                }
                """);
        changeDoc(f, file, 2, conflict.text());
        CompletionList dateList = complete(f, file, conflict.position());
        CompletionItem sqlDate = dateList.getItems().stream()
                .filter(i -> "java.sql.Date".equals(i.getDetail()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected java.sql.Date in " + labelsOf(dateList)));
        assertEquals("java.sql.Date", sqlDate.getInsertText(),
                "Conflicting simple name must insert FQN instead of shadowing existing import");
        assertTrue(sqlDate.getAdditionalTextEdits() == null || sqlDate.getAdditionalTextEdits().isEmpty(),
                "Conflicting FQN insertion must not add duplicate import");
    }

    @Test
    @DisplayName("C4: Empty-prefix Ctrl+Space returns locals, methods, keywords, and visible project classes")
    void c4_emptyPrefixCtrlSpaceReturnsScopeAndVisibleClasses(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);

        CursorSource cs = CursorSource.parse("""
                package core;
                public class EmptyPrefix {
                    void helper() {}
                    void test(String localArg) {
                        $0
                    }
                }
                """);
        Path file = f.corePkg.resolve("EmptyPrefix.java");
        Files.writeString(file, cs.text());
        openDoc(f, file, cs.text());

        List<String> labels = labelsOf(complete(f, file, cs.position()));
        assertTrue(labels.contains("localArg"), "Expected local param on empty prefix: " + labels);
        assertTrue(labels.contains("helper"), "Expected class method on empty prefix: " + labels);
        assertTrue(labels.contains("return"), "Expected keyword on empty prefix: " + labels);
        assertTrue(labels.contains("SysLocal") || labels.contains("SysUser"),
                "Expected visible workspace classes on empty prefix Ctrl+Space: " + labels);
    }

    @Test
    @DisplayName("C5 & C6: Member completion covers instance, static, inherited, generic, and unsaved cross-module edits")
    void c5_c6_memberCompletionInheritedGenericAndUnsavedCrossModule(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);

        CursorSource cs = CursorSource.parse("""
                package core;
                import java.util.List;
                import system.SysUser;
                public class MemberDemo {
                    void test(SysUser user, List<SysUser> users) {
                        user.$0
                    }
                }
                """);
        Path file = f.corePkg.resolve("MemberDemo.java");
        Files.writeString(file, cs.text());
        openDoc(f, file, cs.text());

        List<String> members = labelsOf(complete(f, file, cs.position()));
        assertTrue(members.stream().anyMatch(l -> l.startsWith("displayName(")), "Expected instance member");
        assertTrue(members.stream().anyMatch(l -> l.startsWith("entityId(")), "Expected inherited transitive member");

        // Generic element member: users.get(0).
        CursorSource genericCs = CursorSource.parse("""
                package core;
                import java.util.List;
                import system.SysUser;
                public class MemberDemo {
                    void test(SysUser user, List<SysUser> users) {
                        users.get(0).$0
                    }
                }
                """);
        changeDoc(f, file, 2, genericCs.text());
        List<String> genericMembers = labelsOf(complete(f, file, genericCs.position()));
        assertTrue(genericMembers.stream().anyMatch(l -> l.startsWith("displayName(")),
                "Expected generic List<SysUser>.get(0) to resolve SysUser members, got: " + genericMembers);

        // C6: Unsaved edit in sibling mod-system is immediately visible
        String modifiedSysUser = Files.readString(f.sysUserFile)
                .replace("public String displayName()", "public String freshUnsaved() { return \"ok\"; }\n    public String displayName()");
        openDoc(f, f.sysUserFile, modifiedSysUser);
        List<String> afterUnsaved = labelsOf(complete(f, file, genericCs.position()));
        assertTrue(afterUnsaved.stream().anyMatch(l -> l.startsWith("freshUnsaved(")),
                "Expected unsaved method from sibling module, got: " + afterUnsaved);
    }

    @Test
    @DisplayName("C7 & C8: Incomplete syntax (missing semicolon, unclosed paren, lambda chain) and 1-char typo tolerance")
    void c7_c8_incompleteSyntaxLambdaChainAndFuzzyTolerance(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);

        // C7: Incomplete lambda chain with unclosed `(` and no `;`
        CursorSource lambdaCs = CursorSource.parse("""
                package core;
                import java.util.List;
                import system.SysUser;
                public class ChainDemo {
                    void test(List<SysUser> users) {
                        users.stream().map(u -> u.dis$0
                    }
                }
                """);
        Path file = f.corePkg.resolve("ChainDemo.java");
        Files.writeString(file, lambdaCs.text());
        openDoc(f, file, lambdaCs.text());

        CompletionList chainList = complete(f, file, lambdaCs.position());
        assertTrue(chainList.isIncomplete(), "CompletionList must remain incomplete for incremental requery");
        List<String> chainLabels = labelsOf(chainList);
        assertTrue(chainLabels.stream().anyMatch(l -> l.startsWith("displayName(")),
                "Expected lambda parameter 'u' type inferred inside unclosed map(...), got: " + chainLabels);

        // C8: 1-character typo tolerance (`pringln` -> `println`) with exact filterText & textEdit
        CursorSource typoCs = CursorSource.parse("""
                package core;
                public class ChainDemo {
                    void test() {
                        System.out.pringln$0
                    }
                }
                """);
        changeDoc(f, file, 2, typoCs.text());
        CompletionList typoList = complete(f, file, typoCs.position());
        CompletionItem println = typoList.getItems().stream()
                .filter(i -> i.getLabel().startsWith("println("))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected fuzzy println, got: " + labelsOf(typoList)));
        assertEquals("pringln", println.getFilterText());
        assertNotNull(println.getTextEdit());
    }

    @Test
    @DisplayName("C9: Contextual completion for @annotations, new constructor, variable name suggestion, and postfix")
    void c9_contextualAnnotationNewVarNameAndPostfix(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        Path file = f.corePkg.resolve("ContextDemo.java");

        // 1. @ annotation completion
        CursorSource annoCs = CursorSource.parse("""
                package core;
                @Aud$0
                public class ContextDemo {}
                """);
        Files.writeString(file, annoCs.text());
        openDoc(f, file, annoCs.text());
        assertTrue(labelsOf(complete(f, file, annoCs.position())).contains("AuditMark"));

        // 2. `new ` constructor completion
        CursorSource newCs = CursorSource.parse("""
                package core;
                public class ContextDemo {
                    void f() {
                        new SysUs$0
                    }
                }
                """);
        changeDoc(f, file, 2, newCs.text());
        CompletionItem newItem = findItem(complete(f, file, newCs.position()), "SysUser");
        assertTrue(newItem.getInsertText().contains("SysUser("));

        // 3. Variable name suggestion after type
        CursorSource varNameCs = CursorSource.parse("""
                package core;
                import system.SysUser;
                public class ContextDemo {
                    void f() {
                        SysUser $0
                    }
                }
                """);
        changeDoc(f, file, 3, varNameCs.text());
        List<String> varLabels = labelsOf(complete(f, file, varNameCs.position()));
        assertTrue(varLabels.contains("sysUser") || varLabels.contains("user"),
                "Expected camelCase variable name suggestion for SysUser, got: " + varLabels);

        // 4. Postfix completion (.var / .sout)
        CursorSource postfixCs = CursorSource.parse("""
                package core;
                public class ContextDemo {
                    void f(String text) {
                        text.sou$0
                    }
                }
                """);
        changeDoc(f, file, 4, postfixCs.text());
        assertTrue(labelsOf(complete(f, file, postfixCs.position())).contains("sout"));
    }

    @Test
    @DisplayName("C11: Member completion uses real member filterText, avoids short-prefix noise, and stays consistent under concurrent didChange")
    void c11_memberCompletionFilterTextPrecisionAndConcurrency(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        Path builderFile = f.corePkg.resolve("AuthBuilderDemo.java");
        String builderSrc = """
                package core;
                public class AuthBuilderDemo {
                    public String getConfigurer() { return ""; }
                    public String getDefaultUserDetailsService() { return ""; }
                    public void eraseCredentials() {}
                    public void apply(Object o) {}

                    void demo(AuthBuilderDemo authenticationManagerBuilder) {
                        authenticationManagerBuilder.getConfig
                    }
                }
                """;
        Files.writeString(builderFile, builderSrc);
        openDoc(f, builderFile, builderSrc);

        // 1. Short prefix `.g` must not include unrelated Object/builder methods like wait()/notify()/equals()
        CursorSource oneChar = CursorSource.parse("""
                package core;
                public class AuthBuilderDemo {
                    public String getConfigurer() { return ""; }
                    public String getDefaultUserDetailsService() { return ""; }
                    public void eraseCredentials() {}
                    public void apply(Object o) {}

                    void demo(AuthBuilderDemo authenticationManagerBuilder) {
                        authenticationManagerBuilder.g$0
                    }
                }
                """);
        changeDoc(f, builderFile, 2, oneChar.text());
        CompletionList oneCharList = complete(f, builderFile, oneChar.position());
        List<String> oneCharLabels = labelsOf(oneCharList);
        assertTrue(oneCharLabels.stream().anyMatch(l -> l.startsWith("getConfigurer(")),
                "Expected getConfigurer for .g, got: " + oneCharLabels);
        assertTrue(oneCharLabels.stream().noneMatch(l -> l.startsWith("wait(") || l.startsWith("equals(") || l.startsWith("apply(")),
                "Short prefix .g must not match unrelated methods via typo distance, got: " + oneCharLabels);

        // 2. Prefix `.get` & subsequence `.getCfg` must keep filterText = actual member name
        CursorSource getPrefix = CursorSource.parse("""
                package core;
                public class AuthBuilderDemo {
                    public String getConfigurer() { return ""; }
                    public String getDefaultUserDetailsService() { return ""; }
                    public void eraseCredentials() {}
                    public void apply(Object o) {}

                    void demo(AuthBuilderDemo authenticationManagerBuilder) {
                        authenticationManagerBuilder.get$0
                    }
                }
                """);
        changeDoc(f, builderFile, 3, getPrefix.text());
        CompletionList getList = complete(f, builderFile, getPrefix.position());
        CompletionItem cfgFromGet = getList.getItems().stream()
                .filter(i -> i.getLabel().startsWith("getConfigurer("))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected getConfigurer for .get, got: " + labelsOf(getList)));
        assertEquals("getConfigurer", cfgFromGet.getFilterText(),
                "Normal prefix match must keep filterText=memberName so VS Code does not filter it out on next keystroke");

        CursorSource subseq = CursorSource.parse("""
                package core;
                public class AuthBuilderDemo {
                    public String getConfigurer() { return ""; }
                    public String getDefaultUserDetailsService() { return ""; }
                    public void eraseCredentials() {}
                    public void apply(Object o) {}

                    void demo(AuthBuilderDemo authenticationManagerBuilder) {
                        authenticationManagerBuilder.getCfg$0
                    }
                }
                """);
        changeDoc(f, builderFile, 4, subseq.text());
        CompletionList subseqList = complete(f, builderFile, subseq.position());
        CompletionItem cfgFromSubseq = subseqList.getItems().stream()
                .filter(i -> i.getLabel().startsWith("getConfigurer("))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected getConfigurer for .getCfg, got: " + labelsOf(subseqList)));
        assertEquals("getConfigurer", cfgFromSubseq.getFilterText());

        // 3. Concurrent didChange + completion must never lose edits or leak synthetic `.__kb()` into openDocuments
        String typedPrefix = "getConfigurer";
        List<java.util.concurrent.CompletableFuture<Either<List<CompletionItem>, CompletionList>>> inFlight = new java.util.ArrayList<>();
        int version = 5;
        String lastText = "";
        Position lastPos = null;
        for (int len = 1; len <= typedPrefix.length(); len++) {
            String curPrefix = typedPrefix.substring(0, len);
            CursorSource step = CursorSource.parse("""
                    package core;
                    public class AuthBuilderDemo {
                        public String getConfigurer() { return ""; }
                        public String getDefaultUserDetailsService() { return ""; }
                        public void eraseCredentials() {}
                        public void apply(Object o) {}

                        void demo(AuthBuilderDemo authenticationManagerBuilder) {
                            authenticationManagerBuilder.%s$0
                        }
                    }
                    """.formatted(curPrefix));
            lastText = step.text();
            lastPos = step.position();
            changeDoc(f, builderFile, version++, lastText);
            inFlight.add(f.server.getTextDocumentService().completion(
                    new CompletionParams(new TextDocumentIdentifier(builderFile.toUri().toString()), lastPos)
            ));
        }
        for (var fut : inFlight) {
            fut.get(TIMEOUT_SEC, TimeUnit.SECONDS);
        }
        assertEquals(lastText, f.server.getCompilerEngine().getDocumentContent(builderFile.toUri()),
                "Concurrent completion must not overwrite or corrupt in-memory document content");
        CompletionList finalList = complete(f, builderFile, lastPos);
        assertTrue(labelsOf(finalList).stream().anyMatch(l -> l.startsWith("getConfigurer(")),
                "Expected getConfigurer after rapid typing, got: " + labelsOf(finalList));
    }

    @Test
    @DisplayName("C12: Type-slot completion on pasted declaration prioritizes class auto-import and suppresses variable-name suggestions")
    void c12_pastedDeclarationTypeCompletionAndAutoImport(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);
        Path pasteFile = f.corePkg.resolve("PasteImportDemo.java");

        // 1. Cursor at end of unimported type name: `SysUser| sysUser = null;`
        CursorSource endOfType = CursorSource.parse("""
                package core;
                public class PasteImportDemo {
                    void demo() {
                        SysUser$0 sysUser = null;
                    }
                }
                """);
        Files.writeString(pasteFile, endOfType.text());
        openDoc(f, pasteFile, endOfType.text());
        CompletionList endList = complete(f, pasteFile, endOfType.position());
        List<String> endLabels = labelsOf(endList);
        assertTrue(endLabels.contains("SysUser"),
                "Expected SysUser class completion for auto-import, got: " + endLabels);
        assertFalse(endLabels.contains("sysUser"),
                "Type declaration slot must not suggest local variable name 'sysUser', got: " + endLabels);
        CompletionItem sysUserItem = findItem(endList, "SysUser");
        assertEquals(CompletionItemKind.Class, sysUserItem.getKind());
        assertNotNull(sysUserItem.getAdditionalTextEdits(), "Expected auto-import edit for system.SysUser");
        assertTrue(sysUserItem.getAdditionalTextEdits().stream().anyMatch(e -> e.getNewText().contains("import system.SysUser;")),
                "Expected import system.SysUser; edit");

        // 2. Cursor in the middle of unimported type name: `Sys|User sysUser = null;`
        CursorSource midType = CursorSource.parse("""
                package core;
                public class PasteImportDemo {
                    void demo() {
                        Sys$0User sysUser = null;
                    }
                }
                """);
        changeDoc(f, pasteFile, 2, midType.text());
        CompletionList midList = complete(f, pasteFile, midType.position());
        CompletionItem midItem = findItem(midList, "SysUser");
        assertNotNull(midItem.getTextEdit(), "Expected full-identifier textEdit when cursor is inside type name");
        Range editRange = midItem.getTextEdit().getLeft().getRange();
        assertEquals(8, editRange.getStart().getCharacter());
        assertEquals(15, editRange.getEnd().getCharacter());

        // 3. Cursor after space when variable name already exists: `SysUser |sysUser = null;`
        CursorSource afterSpace = CursorSource.parse("""
                package core;
                public class PasteImportDemo {
                    void demo() {
                        SysUser $0sysUser = null;
                    }
                }
                """);
        changeDoc(f, pasteFile, 3, afterSpace.text());
        List<String> afterSpaceLabels = labelsOf(complete(f, pasteFile, afterSpace.position()));
        assertFalse(afterSpaceLabels.contains("user"),
                "VariableNameSuggester must not suggest variable names when an identifier already follows cursor: " + afterSpaceLabels);
    }

    @Test
    @DisplayName("C10: Static import members (explicit & wildcard) and @Override method skeleton completion")
    void c10_staticImportsAndOverrideMethodSkeletons(@TempDir Path tempDir) throws Exception {
        Fixture f = createFixture(tempDir);

        // 1. Explicit & wildcard static imports
        CursorSource staticCs = CursorSource.parse("""
                package core;
                import static java.lang.Math.max;
                import static system.SysUser.*;
                public class StaticImportDemo {
                    void f() {
                        ma$0
                    }
                }
                """);
        Path staticFile = f.corePkg.resolve("StaticImportDemo.java");
        Files.writeString(staticFile, staticCs.text());
        openDoc(f, staticFile, staticCs.text());
        List<String> staticLabels = labelsOf(complete(f, staticFile, staticCs.position()));
        assertTrue(staticLabels.contains("max"), "Expected explicit static import 'max', got: " + staticLabels);

        CursorSource wildcardCs = CursorSource.parse("""
                package core;
                import static system.SysUser.*;
                public class StaticImportDemo {
                    void f() {
                        DEFAULT_$0
                    }
                }
                """);
        changeDoc(f, staticFile, 2, wildcardCs.text());
        List<String> wildcardLabels = labelsOf(complete(f, staticFile, wildcardCs.position()));
        assertTrue(wildcardLabels.contains("DEFAULT_ROLE"),
                "Expected wildcard static import constant DEFAULT_ROLE, got: " + wildcardLabels);

        // 2. @Override method skeleton completion inside class body
        CursorSource ovrCs = CursorSource.parse("""
                package core;
                import system.SysUser;
                public class CustomUser extends SysUser {
                    dis$0
                }
                """);
        Path ovrFile = f.corePkg.resolve("CustomUser.java");
        Files.writeString(ovrFile, ovrCs.text());
        openDoc(f, ovrFile, ovrCs.text());
        CompletionList ovrList = complete(f, ovrFile, ovrCs.position());
        CompletionItem ovrItem = ovrList.getItems().stream()
                .filter(i -> i.getLabel().startsWith("displayName(") && i.getInsertText() != null
                        && i.getInsertText().contains("@Override"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected @Override skeleton for displayName, got: " + labelsOf(ovrList)));
        assertTrue(ovrItem.getInsertText().contains("public String displayName()"));
    }

    // =========================================================================
    // Fixture & Helpers
    // =========================================================================

    private Fixture createFixture(Path tempDir) throws Exception {
        Path jar = buildJar(
                tempDir.resolve("jars"),
                "sys-jar-1.0.jar",
                "com/jar/SysJarTool.java",
                "package com.jar; public class SysJarTool { public static String ping() { return \"ok\"; } }"
        );

        Path commonRoot = tempDir.resolve("mod-common");
        Path systemRoot = tempDir.resolve("mod-system");
        Path coreRoot = tempDir.resolve("mod-core");
        Path unrelatedRoot = tempDir.resolve("mod-unrelated");

        Path commonPkg = Files.createDirectories(commonRoot.resolve("src/main/java/common"));
        Path systemPkg = Files.createDirectories(systemRoot.resolve("src/main/java/system"));
        Path corePkg = Files.createDirectories(coreRoot.resolve("src/main/java/core"));
        Path unrelatedPkg = Files.createDirectories(unrelatedRoot.resolve("src/main/java/secret"));

        Files.writeString(commonPkg.resolve("BaseEntity.java"), """
                package common;
                public class BaseEntity {
                    public String entityId() { return "id-1"; }
                }
                """);
        Files.writeString(systemPkg.resolve("AuditMark.java"), """
                package system;
                public @interface AuditMark {}
                """);
        Path sysUserFile = systemPkg.resolve("SysUser.java");
        Files.writeString(sysUserFile, """
                package system;
                import common.BaseEntity;
                public class SysUser extends BaseEntity {
                    public static final String DEFAULT_ROLE = "USER";
                    public String displayName() { return "Alice"; }
                }
                """);
        Files.writeString(corePkg.resolve("SysLocal.java"), """
                package core;
                public class SysLocal {}
                """);
        Files.writeString(unrelatedPkg.resolve("SysSecret.java"), """
                package secret;
                public class SysSecret {}
                """);

        ModuleInfo common = mavenModule("mod-common", commonRoot);
        ModuleInfo system = mavenModule("mod-system", systemRoot, common);
        ModuleInfo core = mavenModule("mod-core", coreRoot, system);
        core.setClasspath(List.of(jar.toString()));
        ModuleInfo unrelated = mavenModule("mod-unrelated", unrelatedRoot);

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("21");
        ctx.setModules(List.of(common, system, core, unrelated));

        KbJavaLanguageServer server = new KbJavaLanguageServer();
        server.updateWorkspace(ctx);
        server.getGlobalClassIndex().reindexWorkspaceSync(server.getWorkspaceIndex());
        this.activeServer = server;
        return new Fixture(server, corePkg, sysUserFile);
    }

    private static ModuleInfo mavenModule(String name, Path root, ModuleInfo... deps) {
        ModuleInfo m = new ModuleInfo(name, root.toString());
        m.setGroupId("dev.kblang.groupc");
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

    private static void openDoc(Fixture f, Path file, String text) {
        f.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(file.toUri().toString(), "java", 1, text)
        ));
    }

    private static void changeDoc(Fixture f, Path file, int version, String text) {
        f.server.getTextDocumentService().didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(file.toUri().toString(), version),
                List.of(new TextDocumentContentChangeEvent(text))
        ));
    }

    private static CompletionList complete(Fixture f, Path file, Position pos) throws Exception {
        Either<List<CompletionItem>, CompletionList> res = f.server.getTextDocumentService().completion(
                new CompletionParams(new TextDocumentIdentifier(file.toUri().toString()), pos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        return res.isRight() ? res.getRight() : new CompletionList(false, res.getLeft());
    }

    private static List<String> labelsOf(CompletionList list) {
        return list.getItems().stream().map(CompletionItem::getLabel).toList();
    }

    private static CompletionItem findItem(CompletionList list, String label) {
        return list.getItems().stream()
                .filter(i -> label.equals(i.getLabel()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing item '" + label + "' in " + labelsOf(list)));
    }

    private record Fixture(KbJavaLanguageServer server, Path corePkg, Path sysUserFile) {
    }

    record CursorSource(String text, Position position) {
        static CursorSource parse(String marked) {
            int idx = marked.indexOf("$0");
            assertTrue(idx >= 0, "Expected $0 cursor marker");
            String before = marked.substring(0, idx);
            String clean = before + marked.substring(idx + 2);
            int line = 0;
            int lastNewline = -1;
            for (int i = 0; i < before.length(); i++) {
                if (before.charAt(i) == '\n') {
                    line++;
                    lastNewline = i;
                }
            }
            return new CursorSource(clean, new Position(line, before.length() - lastNewline - 1));
        }
    }
}
