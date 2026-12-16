package dev.kblang.semantic;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.Position;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LombokAndCompletionTest {

    private static Path resolveLombokJarForTest() throws Exception {
        Class<?> mainClass = Class.forName("lombok.launch.Main");
        Path jar = Path.of(mainClass.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toAbsolutePath().normalize();
        assertTrue(Files.isRegularFile(jar), "Expected runtime Lombok JAR to exist: " + jar);
        return jar;
    }

    private static Path createRuoYiStyleWorkspace(Path root, Path lombokJar) throws Exception {
        Path commonRoot = root.resolve("ruoyi-common");
        Path commonSrc = commonRoot.resolve("src/main/java");
        Path bizRoot = root.resolve("ruoyi-biz");
        Path bizSrc = bizRoot.resolve("src/main/java");

        Path domainDir = commonSrc.resolve("com/ruoyi/common/core/domain");
        Path entityDir = domainDir.resolve("entity");
        Path modelDir = domainDir.resolve("model");
        Path utilsDir = commonSrc.resolve("com/ruoyi/common/utils");
        Path bizPkgDir = bizSrc.resolve("com/ruoyi/biz/service");
        Path bizSplitDomainDir = bizSrc.resolve("com/ruoyi/common/core/domain/entity");

        Files.createDirectories(entityDir);
        Files.createDirectories(modelDir);
        Files.createDirectories(utilsDir);
        Files.createDirectories(bizPkgDir);
        Files.createDirectories(bizSplitDomainDir);

        Files.writeString(domainDir.resolve("BaseEntity.java"), """
                package com.ruoyi.common.core.domain;
                import lombok.Data;

                @Data
                public class BaseEntity {
                    private String createBy;
                    private String remark;
                }
                """);

        Files.writeString(entityDir.resolve("SysRole.java"), """
                package com.ruoyi.common.core.domain.entity;
                import com.ruoyi.common.core.domain.BaseEntity;
                import lombok.Data;

                @Data
                public class SysRole extends BaseEntity {
                    private Long roleId;
                    private String roleName;
                }
                """);

        Files.writeString(entityDir.resolve("SysUser.java"), """
                package com.ruoyi.common.core.domain.entity;
                import com.ruoyi.common.core.domain.BaseEntity;
                import java.util.List;
                import lombok.Data;

                @Data
                public class SysUser extends BaseEntity {
                    private Long userId;
                    private String userName;
                    private List<SysRole> roles;
                }
                """);

        Files.writeString(modelDir.resolve("LoginUser.java"), """
                package com.ruoyi.common.core.domain.model;
                import com.ruoyi.common.core.domain.entity.SysUser;
                import java.util.Set;
                import lombok.Data;

                @Data
                public class LoginUser {
                    private Long userId;
                    private SysUser user;
                    private Set<String> permissions;
                }
                """);

        Files.writeString(utilsDir.resolve("SecurityUtils.java"), """
                package com.ruoyi.common.utils;
                import com.ruoyi.common.core.domain.model.LoginUser;

                public class SecurityUtils {
                    public static LoginUser getLoginUser() {
                        return new LoginUser();
                    }
                }
                """);

        // Same-package Lombok entity living in a DIFFERENT module (split package)
        Files.writeString(bizSplitDomainDir.resolve("SplitDept.java"), """
                package com.ruoyi.common.core.domain.entity;
                import lombok.Data;

                @Data
                public class SplitDept {
                    private Long deptId;
                }
                """);

        // Nested class with Lombok @Data
        Files.writeString(bizPkgDir.resolve("OuterHolder.java"), """
                package com.ruoyi.biz.service;
                import lombok.Data;

                public class OuterHolder {
                    @Data
                    public static class InnerDto {
                        private String innerCode;
                    }
                }
                """);

        Path serviceFile = bizPkgDir.resolve("WlwkBizPurposeServiceImpl.java");
        Files.writeString(serviceFile, """
                package com.ruoyi.biz.service;

                import com.ruoyi.common.core.domain.entity.SysRole;
                import com.ruoyi.common.utils.SecurityUtils;
                import com.ruoyi.biz.service.OuterHolder.InnerDto;
                import java.util.List;
                import java.util.stream.Collectors;

                public class WlwkBizPurposeServiceImpl {
                    public String getActivePurposeById(Long id) {
                        boolean hasPerm = SecurityUtils.getLoginUser().getPermissions().contains("admin");
                        List<Long> roleIds = SecurityUtils.getLoginUser().getUser().getRoles().stream()
                                .map(SysRole::getRoleId)
                                .collect(Collectors.toList());
                        String creator = SecurityUtils.getLoginUser().getUser().getCreateBy();
                        InnerDto dto = new InnerDto();
                        return hasPerm + ":" + roleIds.size() + ":" + creator + ":" + dto.getInnerCode();
                    }
                }
                """);

        return serviceFile;
    }

    private static KbJavaLanguageServer createServerForWorkspace(Path root, Path lombokJar) {
        KbJavaLanguageServer server = new KbJavaLanguageServer();
        WorkspaceContext ctx = new WorkspaceContext(root.toString(), root.toString(), "maven");
        ctx.setTargetJavaVersion("21");

        ModuleInfo commonMod = new ModuleInfo("ruoyi-common", root.resolve("ruoyi-common").toString());
        commonMod.setGroupId("com.ruoyi");
        commonMod.setSourceRoots(List.of(root.resolve("ruoyi-common/src/main/java").toString()));
        commonMod.setClasspath(List.of(lombokJar.toString()));

        ModuleInfo bizMod = new ModuleInfo("ruoyi-biz", root.resolve("ruoyi-biz").toString());
        bizMod.setGroupId("com.ruoyi");
        bizMod.setSourceRoots(List.of(root.resolve("ruoyi-biz/src/main/java").toString()));
        bizMod.setClasspath(List.of(lombokJar.toString()));
        DependencyInfo commonDep = new DependencyInfo();
        commonDep.setGroupId("com.ruoyi");
        commonDep.setArtifactId("ruoyi-common");
        commonDep.setVersion("1.0.0");
        commonDep.setScope("compile");
        bizMod.setDependencies(List.of(commonDep));

        ctx.setModules(List.of(commonMod, bizMod));
        server.updateWorkspace(ctx);
        return server;
    }

    @Test
    void lombokChainedGettersAndMethodReferencesHaveZeroErrorsAndFullCompletions(@TempDir Path tempDir) throws Exception {
        Path lombokJar = resolveLombokJarForTest();
        Path serviceFile = createRuoYiStyleWorkspace(tempDir, lombokJar);
        KbJavaLanguageServer server = createServerForWorkspace(tempDir, lombokJar);
        try {
            JavaCompilerEngine engine = server.getCompilerEngine();
            URI uri = serviceFile.toUri();

            // 1. Diagnostics: ZERO errors on transitive Lombok getters + SysRole::getRoleId + BaseEntity + nested @Data
            List<Diagnostic> diags = engine.diagnose(uri).getOrDefault(uri, List.of());
            List<Diagnostic> errors = diags.stream()
                    .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                    .toList();
            assertTrue(errors.isEmpty(), "Expected zero compiler errors with Lombok, got: " + errors);

            // 2. Hover & Go-to-Definition on SysRole::getRoleId
            String originalSource = Files.readString(serviceFile);
            String[] lines = originalSource.split("\n", -1);
            int roleRefLine = -1;
            int roleRefCol = -1;
            for (int i = 0; i < lines.length; i++) {
                int idx = lines[i].indexOf("SysRole::getRoleId");
                if (idx >= 0) {
                    roleRefLine = i;
                    roleRefCol = idx + "SysRole::".length();
                    break;
                }
            }
            assertTrue(roleRefLine >= 0);
            Position roleRefPos = new Position(roleRefLine, roleRefCol + 2);
            Hover hover = engine.hover(uri, roleRefPos);
            assertNotNull(hover, "Expected hover on SysRole::getRoleId");
            assertTrue(hover.getContents().getRight().getValue().contains("getRoleId"),
                    "Expected hover to mention getRoleId, got: " + hover.getContents().getRight().getValue());

            var defLinks = engine.goToDefinitionLinks(uri, roleRefPos);
            assertFalse(defLinks.isEmpty(), "Expected go-to-definition for SysRole::getRoleId");
            assertTrue(defLinks.get(0).getTargetUri().endsWith("SysRole.java"),
                    "Expected definition in SysRole.java, got: " + defLinks);

            // 3. Completion on `SecurityUtils.getLoginUser().get<cursor>().contains("admin")` (mid-chain with parens)
            String midChainSource = originalSource.replace(
                    "SecurityUtils.getLoginUser().getPermissions().contains(\"admin\")",
                    "SecurityUtils.getLoginUser().get().contains(\"admin\")"
            );
            engine.openDocument(uri, midChainSource);
            int permLine = findLineContaining(midChainSource, "SecurityUtils.getLoginUser().get().contains");
            int permCol = midChainSource.split("\n", -1)[permLine].indexOf(".get()") + ".get".length();
            List<CompletionItem> loginUserItems = engine.complete(uri, new Position(permLine, permCol));
            assertTrue(loginUserItems.stream().anyMatch(c -> c.getLabel().startsWith("getPermissions")),
                    "Expected getPermissions in LoginUser completion, got: " + labels(loginUserItems));
            assertTrue(loginUserItems.stream().anyMatch(c -> c.getLabel().startsWith("getUser(")),
                    "Expected getUser in LoginUser completion, got: " + labels(loginUserItems));
            // Verify no duplicate parens when `()` already follows cursor
            CompletionItem permItem = loginUserItems.stream()
                    .filter(c -> c.getLabel().startsWith("getPermissions"))
                    .findFirst().orElseThrow();
            assertEquals("getPermissions", permItem.getTextEdit().getLeft().getNewText(),
                    "Should not duplicate () when () already follows cursor");

            // 4. Completion on incomplete `SecurityUtils.getLoginUser().get<cursor>().contains` (no args/semicolon)
            String incompleteMidChain = originalSource.replace(
                    "boolean hasPerm = SecurityUtils.getLoginUser().getPermissions().contains(\"admin\");",
                    "SecurityUtils.getLoginUser().get().contains"
            );
            engine.openDocument(uri, incompleteMidChain);
            int incLine = findLineContaining(incompleteMidChain, "SecurityUtils.getLoginUser().get().contains");
            int incCol = incompleteMidChain.split("\n", -1)[incLine].indexOf(".get()") + ".get".length();
            List<CompletionItem> incItems = engine.complete(uri, new Position(incLine, incCol));
            assertTrue(incItems.stream().anyMatch(c -> c.getLabel().startsWith("getPermissions")),
                    "Expected getPermissions on incomplete mid-chain, got: " + labels(incItems));

            // 5. Completion on `SecurityUtils.getLoginUser().getUser().get<cursor>` (Lombok receiver -> Lombok members)
            String chainedUserSource = originalSource.replace(
                    "String creator = SecurityUtils.getLoginUser().getUser().getCreateBy();",
                    "SecurityUtils.getLoginUser().getUser().get"
            );
            engine.openDocument(uri, chainedUserSource);
            int userLine = findLineEndingWith(chainedUserSource, "SecurityUtils.getLoginUser().getUser().get");
            int userCol = chainedUserSource.split("\n", -1)[userLine].length();
            List<CompletionItem> userItems = engine.complete(uri, new Position(userLine, userCol));
            assertTrue(userItems.stream().anyMatch(c -> c.getLabel().startsWith("getRoles(")),
                    "Expected getRoles in SysUser completion, got: " + labels(userItems));
            assertTrue(userItems.stream().anyMatch(c -> c.getLabel().startsWith("getUserId(")),
                    "Expected getUserId in SysUser completion, got: " + labels(userItems));
            assertTrue(userItems.stream().anyMatch(c -> c.getLabel().startsWith("getCreateBy(")),
                    "Expected inherited BaseEntity getCreateBy in SysUser completion, got: " + labels(userItems));

            // 6. Multi-line `if` completion: `if (id != null\n && SecurityUtils.getLoginUser().get<cursor>().contains("admin")) {`
            String multiLineIfSource = originalSource.replace(
                    "boolean hasPerm = SecurityUtils.getLoginUser().getPermissions().contains(\"admin\");",
                    "boolean hasPerm = false;\n        if (id != null\n                && SecurityUtils.getLoginUser().get().contains(\"admin\")) {\n            hasPerm = true;\n        }"
            );
            engine.openDocument(uri, multiLineIfSource);
            int mlLine = findLineContaining(multiLineIfSource, "&& SecurityUtils.getLoginUser().get().contains");
            int mlCol = multiLineIfSource.split("\n", -1)[mlLine].indexOf(".get()") + ".get".length();
            List<CompletionItem> mlItems = engine.complete(uri, new Position(mlLine, mlCol));
            assertTrue(mlItems.stream().anyMatch(c -> c.getLabel().startsWith("getPermissions")),
                    "Expected getPermissions in multi-line if completion, got: " + labels(mlItems));

            // 7. Method reference completion on `SysRole::get<cursor>`
            String mrefSource = originalSource.replace("SysRole::getRoleId", "SysRole::get");
            engine.openDocument(uri, mrefSource);
            int mrLine = findLineContaining(mrefSource, "SysRole::get");
            int mrCol = mrefSource.split("\n", -1)[mrLine].indexOf("SysRole::get") + "SysRole::get".length();
            List<CompletionItem> mrItems = engine.complete(uri, new Position(mrLine, mrCol));
            assertTrue(mrItems.stream().anyMatch(c -> "getRoleId".equals(c.getLabel())),
                    "Expected getRoleId in SysRole::get completion, got: " + labels(mrItems));
            assertTrue(mrItems.stream().anyMatch(c -> "getCreateBy".equals(c.getLabel())),
                    "Expected inherited BaseEntity getCreateBy in SysRole::get completion, got: " + labels(mrItems));
        } finally {
            server.shutdown();
        }
    }

    @Test
    void legacyProjectLombokJarAutomaticallyUsesBundledProcessorOnModernJdk(@TempDir Path tempDir) throws Exception {
        // Test with an older Lombok JAR if present in local ~/.m2 (e.g. 1.18.36 or 1.18.24 which crash on JDK 25)
        Path m2Lombok = Path.of(System.getProperty("user.home"),
                ".m2/repository/org/projectlombok/lombok/1.18.36/lombok-1.18.36.jar");
        if (!Files.isRegularFile(m2Lombok)) {
            m2Lombok = Path.of(System.getProperty("user.home"),
                    ".m2/repository/org/projectlombok/lombok/1.18.24/lombok-1.18.24.jar");
        }
        if (!Files.isRegularFile(m2Lombok)) {
            // Skip only if neither legacy JAR is cached locally
            return;
        }

        Path serviceFile = createRuoYiStyleWorkspace(tempDir, m2Lombok);
        KbJavaLanguageServer server = createServerForWorkspace(tempDir, m2Lombok);
        try {
            JavaCompilerEngine engine = server.getCompilerEngine();
            List<Diagnostic> errors = engine.diagnose(serviceFile.toUri())
                    .getOrDefault(serviceFile.toUri(), List.of()).stream()
                    .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                    .toList();
            assertTrue(errors.isEmpty(),
                    "Legacy project Lombok JAR (" + m2Lombok.getFileName() + ") should work via bundled Lombok processor, got: " + errors);
        } finally {
            server.shutdown();
        }
    }

    @Test
    void lombokAnnotationsDoNotReportGhostErrorsDuringSyntaxErrors(@TempDir Path tempDir) throws Exception {
        Path lombokJar = resolveLombokJarForTest();
        Path srcDir = tempDir.resolve("ruoyi-common/src/main/java/demo");
        Files.createDirectories(srcDir);

        // Cross-file Lombok entity with @Data, @Builder, @AllArgsConstructor
        Path entityFile = srcDir.resolve("UserEntity.java");
        Files.writeString(entityFile, """
                package demo;

                import lombok.AllArgsConstructor;
                import lombok.Builder;
                import lombok.Data;

                @Data
                @Builder
                @AllArgsConstructor
                public class UserEntity {
                    private String name;
                    private boolean active;
                }
                """);

        Path logFile = srcDir.resolve("LogDemo.java");
        // Deliberate syntax error (`int x = ;`) + real unimported type (`MissingType m = null;`)
        // in a @Slf4j + @Data + @RequiredArgsConstructor class using cross-file UserEntity.
        String brokenSource = """
                package demo;

                import lombok.Data;
                import lombok.RequiredArgsConstructor;
                import lombok.extern.slf4j.Slf4j;

                @Slf4j
                @Data
                @RequiredArgsConstructor
                public class LogDemo {
                    private final String serviceName;
                    private String title;

                    public void run(UserEntity e) {
                        int x = ;
                        MissingType m = null;
                        String a = e.getName();
                        boolean b = e.isActive();
                        UserEntity built = UserEntity.builder().name("a").build();
                        UserEntity ctor = new UserEntity("a", true);
                        String t = this.getTitle();
                        log.info("hello");
                    }
                }
                """;
        Files.writeString(logFile, brokenSource);

        KbJavaLanguageServer server = createServerForWorkspace(tempDir, lombokJar);
        try {
            JavaCompilerEngine engine = server.getCompilerEngine();
            engine.openDocument(logFile.toUri(), brokenSource);
            List<Diagnostic> errors = engine.diagnose(logFile.toUri())
                    .getOrDefault(logFile.toUri(), List.of()).stream()
                    .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                    .toList();
            assertFalse(errors.isEmpty(), "Expected real syntax error to still be reported");
            assertTrue(errors.stream().anyMatch(d -> d.getMessage() != null && d.getMessage().contains("MissingType")),
                    "Real unimported class MissingType must still be reported, got: " + errors);
            assertTrue(errors.stream().noneMatch(d -> {
                        String m = d.getMessage();
                        if (m == null) return false;
                        return m.contains("variable log") || m.contains("变量 log")
                                || m.contains("getName") || m.contains("isActive")
                                || m.contains("builder") || m.contains("getTitle")
                                || m.contains("serviceName")
                                || m.contains("UserEntity");
                    }),
                    "Cascading Lombok errors must be suppressed during parse errors, got: " + errors);
        } finally {
            server.shutdown();
        }
    }

    private static int findLineContaining(String source, String needle) {
        String[] lines = source.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains(needle)) {
                return i;
            }
        }
        throw new AssertionError("Line containing '" + needle + "' not found");
    }

    private static int findLineEndingWith(String source, String suffix) {
        String[] lines = source.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].stripTrailing().endsWith(suffix)) {
                return i;
            }
        }
        throw new AssertionError("Line ending with '" + suffix + "' not found");
    }

    private static List<String> labels(List<CompletionItem> items) {
        return items.stream().map(CompletionItem::getLabel).toList();
    }
}
