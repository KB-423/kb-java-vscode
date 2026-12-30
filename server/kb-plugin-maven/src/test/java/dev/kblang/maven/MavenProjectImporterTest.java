package dev.kblang.maven;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class MavenProjectImporterTest {

    @Test
    void supportsDetectsPomXml(@TempDir Path tempDir) throws Exception {
        MavenProjectImporter importer = newImporter();
        assertFalse(importer.supports(tempDir));

        Files.writeString(tempDir.resolve("pom.xml"), "<project/>");
        assertTrue(importer.supports(tempDir));
    }

    @Test
    void importsMavenProjectAndResolvesDependencies(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>dev.kblang.test</groupId>
                    <artifactId>sample-maven</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <maven.compiler.release>21</maven.compiler.release>
                    </properties>
                    <repositories>
                        <repository>
                            <id>test-central</id>
                            <url>https://repo.maven.apache.org/maven2/</url>
                        </repository>
                    </repositories>
                    <pluginRepositories>
                        <pluginRepository>
                            <id>test-plugins</id>
                            <url>https://repo.maven.apache.org/maven2/</url>
                        </pluginRepository>
                    </pluginRepositories>
                    <build>
                        <pluginManagement>
                            <plugins>
                                <plugin>
                                    <groupId>org.apache.maven.plugins</groupId>
                                    <artifactId>maven-clean-plugin</artifactId>
                                    <version>3.2.0</version>
                                </plugin>
                                <plugin>
                                    <groupId>org.apache.maven.plugins</groupId>
                                    <artifactId>maven-compiler-plugin</artifactId>
                                    <version>3.13.0</version>
                                </plugin>
                            </plugins>
                        </pluginManagement>
                        <plugins>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-compiler-plugin</artifactId>
                                <executions>
                                    <execution>
                                        <id>custom-compile</id>
                                        <phase>process-classes</phase>
                                        <goals>
                                            <goal>compile</goal>
                                        </goals>
                                    </execution>
                                </executions>
                            </plugin>
                            <plugin>
                                <groupId>org.springframework.boot</groupId>
                                <artifactId>spring-boot-maven-plugin</artifactId>
                                <version>3.5.4</version>
                                <executions>
                                    <execution>
                                        <id>repackage</id>
                                        <phase>package</phase>
                                        <goals>
                                            <goal>repackage</goal>
                                        </goals>
                                    </execution>
                                </executions>
                            </plugin>
                        </plugins>
                    </build>
                    <dependencies>
                        <dependency>
                            <groupId>org.slf4j</groupId>
                            <artifactId>slf4j-api</artifactId>
                            <version>2.0.16</version>
                            <optional>true</optional>
                            <exclusions>
                                <exclusion>
                                    <groupId>org.example</groupId>
                                    <artifactId>excluded-api</artifactId>
                                </exclusion>
                            </exclusions>
                        </dependency>
                    </dependencies>
                </project>
                """);
        Path srcDir = tempDir.resolve("src/main/java/demo");
        Files.createDirectories(srcDir);
        Files.writeString(srcDir.resolve("App.java"), "package demo; public class App {}");

        MavenProjectImporter importer = newImporter();
        WorkspaceContext ctx = importer.importProject(tempDir);

        assertEquals("maven", ctx.getBuildTool());
        assertEquals("21", ctx.getTargetJavaVersion());
        assertEquals(1, ctx.getModules().size());
        assertTrue(ctx.getModules().get(0).getSourceRoots().stream()
                .anyMatch(s -> s.replace('\\', '/').endsWith("src/main/java")));
        assertTrue(ctx.getModules().get(0).getClasspath().stream()
                .anyMatch(cp -> cp.contains("slf4j-api")));
        var module = ctx.getModules().get(0);
        assertEquals("dev.kblang.test", module.getGroupId());
        assertEquals("1.0.0", module.getVersion());
        assertEquals("jar", module.getPackaging());
        assertTrue(module.getLanguages().contains("java"));
        assertTrue(module.getTasks().stream().anyMatch(task -> "deploy".equals(task.getName())));
        assertTrue(module.getTasks().stream().anyMatch(task -> "clean".equals(task.getGroup())));
        assertTrue(module.getTasks().stream().anyMatch(task -> "default".equals(task.getGroup())));
        assertTrue(module.getTasks().stream().anyMatch(task -> "site".equals(task.getGroup())));
        var compiler = module.getPlugins().stream()
                .filter(plugin -> "maven-compiler-plugin".equals(plugin.getArtifactId()))
                .findFirst()
                .orElseThrow();
        assertEquals("3.13.0", compiler.getVersion());
        assertTrue(compiler.getExecutions().stream()
                .anyMatch(execution -> "custom-compile".equals(execution.getId())
                        && "process-classes".equals(execution.getPhase())
                        && execution.getGoals().contains("compile")));
        assertTrue(compiler.getGoals().stream().anyMatch(goal -> "compile".equals(goal.getGoal())));
        assertTrue(compiler.getGoals().stream().anyMatch(goal -> "testCompile".equals(goal.getGoal())));
        assertTrue(compiler.getGoals().stream().anyMatch(goal -> "help".equals(goal.getGoal())));
        var springBoot = module.getPlugins().stream()
                .filter(plugin -> "spring-boot-maven-plugin".equals(plugin.getArtifactId()))
                .findFirst()
                .orElseThrow();
        assertTrue(springBoot.getGoals().stream().anyMatch(goal -> "repackage".equals(goal.getGoal())));
        assertTrue(springBoot.getGoals().stream().anyMatch(goal -> "run".equals(goal.getGoal())));
        assertTrue(springBoot.getGoals().stream().anyMatch(goal -> "help".equals(goal.getGoal())));
        var clean = module.getPlugins().stream()
                .filter(plugin -> "maven-clean-plugin".equals(plugin.getArtifactId()))
                .findFirst()
                .orElseThrow();
        assertTrue(clean.getExecutions().stream()
                .anyMatch(execution -> "default-clean".equals(execution.getId())
                        && execution.getGoals().contains("clean")));
        assertEquals("3.2.0", clean.getVersion());
        assertTrue(clean.getGoals().stream().anyMatch(goal -> "clean".equals(goal.getGoal())));
        assertTrue(clean.getGoals().stream().anyMatch(goal -> "help".equals(goal.getGoal())));
        var install = module.getPlugins().stream()
                .filter(plugin -> "maven-install-plugin".equals(plugin.getArtifactId()))
                .findFirst()
                .orElseThrow();
        if (install.getVersion() == null) {
            assertTrue(install.getGoals().isEmpty(),
                    "Unresolved plugin versions must not receive invented goals");
        }
        assertTrue(ctx.getRepositories().stream().anyMatch(repository -> "local".equals(repository.getType())));
        assertTrue(ctx.getRepositories().stream()
                .anyMatch(repository -> "test-central".equals(repository.getId())));
        assertTrue(ctx.getRepositories().stream()
                .anyMatch(repository -> "test-plugins".equals(repository.getId())));
        var slf4j = module.getDependencies().stream()
                .filter(dependency -> "slf4j-api".equals(dependency.getArtifactId()))
                .findFirst()
                .orElseThrow();
        assertTrue(slf4j.isDirect());
        assertTrue(slf4j.isOptional());
        assertEquals("jar", slf4j.getType());
        assertTrue(slf4j.getExclusions().contains("org.example:excluded-api"));
    }

    @Test
    void doesNotInventGoalsForUnresolvedLifecyclePlugin(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>dev.kblang.test</groupId>
                    <artifactId>unresolved-plugin</artifactId>
                    <version>1.0.0</version>
                    <build>
                        <plugins>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-clean-plugin</artifactId>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """);

        MavenWorkerModel emptyWorkerModel = new MavenWorkerModel();
        WorkspaceContext ctx = new MavenProjectImporter(
                (root, params, settings, localRepository) -> emptyWorkerModel
        ).importProject(tempDir);
        var clean = ctx.getModules().get(0).getPlugins().stream()
                .filter(plugin -> "maven-clean-plugin".equals(plugin.getArtifactId()))
                .findFirst()
                .orElseThrow();

        assertNull(clean.getVersion());
        assertTrue(clean.getGoals().isEmpty(),
                "An unresolved plugin must expose no synthetic goals");
    }

    @Test
    void importsMultiModuleReactorAndPropagatesSiblingTransitiveDependencies(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>dev.kblang.reactor</groupId>
                    <artifactId>reactor-root</artifactId>
                    <version>1.0.0-SNAPSHOT</version>
                    <packaging>pom</packaging>
                    <modules>
                        <module>mod-common</module>
                        <module>mod-app</module>
                    </modules>
                    <properties>
                        <maven.compiler.release>21</maven.compiler.release>
                    </properties>
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>dev.kblang.reactor</groupId>
                                <artifactId>mod-common</artifactId>
                                <version>1.0.0-SNAPSHOT</version>
                            </dependency>
                            <dependency>
                                <groupId>org.slf4j</groupId>
                                <artifactId>slf4j-api</artifactId>
                                <version>2.0.16</version>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                </project>
                """);

        Path commonDir = tempDir.resolve("mod-common");
        Files.createDirectories(commonDir.resolve("src/main/java/common"));
        Files.writeString(commonDir.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>dev.kblang.reactor</groupId>
                        <artifactId>reactor-root</artifactId>
                        <version>1.0.0-SNAPSHOT</version>
                    </parent>
                    <artifactId>mod-common</artifactId>
                    <dependencies>
                        <dependency>
                            <groupId>org.slf4j</groupId>
                            <artifactId>slf4j-api</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """);
        Files.writeString(commonDir.resolve("src/main/java/common/CommonUtil.java"),
                "package common; public class CommonUtil {}");

        Path appDir = tempDir.resolve("mod-app");
        Files.createDirectories(appDir.resolve("src/main/java/app"));
        Files.writeString(appDir.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>dev.kblang.reactor</groupId>
                        <artifactId>reactor-root</artifactId>
                        <version>1.0.0-SNAPSHOT</version>
                    </parent>
                    <artifactId>mod-app</artifactId>
                    <dependencies>
                        <dependency>
                            <groupId>dev.kblang.reactor</groupId>
                            <artifactId>mod-common</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """);
        Files.writeString(appDir.resolve("src/main/java/app/App.java"),
                "package app; public class App {}");

        MavenProjectImporter importer = newImporter();
        WorkspaceContext ctx = importer.importProject(tempDir);

        var appModule = ctx.getModules().stream()
                .filter(m -> "mod-app".equals(m.getName()))
                .findFirst()
                .orElseThrow();
        assertTrue(appModule.getClasspath().stream().anyMatch(cp -> cp.contains("slf4j-api")),
                "Expected mod-app to inherit slf4j-api transitively through reactor sibling mod-common, got: "
                        + appModule.getClasspath());
        assertTrue(appModule.getDependencies().stream().anyMatch(d -> "mod-common".equals(d.getArtifactId())),
                "Expected reactor sibling mod-common in mod-app dependency tree");
        // Contract with the language servers: a reactor sibling keeps the module's real coordinates
        // (groupId + module name as artifactId) and is not written into the classpath as a binary entry.
        var sibling = appModule.getDependencies().stream()
                .filter(d -> "mod-common".equals(d.getArtifactId()))
                .findFirst()
                .orElseThrow();
        assertEquals("dev.kblang.reactor", sibling.getGroupId());
        String siblingRoot = commonDir.toAbsolutePath().normalize().toString();
        assertTrue(appModule.getClasspath().stream().noneMatch(cp -> cp.startsWith(siblingRoot)),
                "Reactor siblings must be resolved from sources, got: " + appModule.getClasspath());
        assertTrue(appModule.getGeneratedSourceRoots().stream()
                        .map(path -> path.replace('\\', '/'))
                        .anyMatch(r -> r.endsWith("mod-app/target/generated-sources/annotations")),
                "Expected default Maven generated-sources/annotations root");
    }

    @Test
    void extractsAnnotationProcessorPathsAndGeneratedSourcesDirectory(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>dev.kblang.apt</groupId>
                    <artifactId>apt-demo</artifactId>
                    <version>1.0.0</version>
                    <build>
                        <plugins>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-compiler-plugin</artifactId>
                                <configuration>
                                    <generatedSourcesDirectory>target/custom-apt-src</generatedSourcesDirectory>
                                    <annotationProcessorPaths>
                                        <path>
                                            <groupId>org.slf4j</groupId>
                                            <artifactId>slf4j-api</artifactId>
                                            <version>2.0.16</version>
                                        </path>
                                    </annotationProcessorPaths>
                                </configuration>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """);
        Files.createDirectories(tempDir.resolve("src/main/java/demo"));
        Files.writeString(tempDir.resolve("src/main/java/demo/App.java"), "package demo; public class App {}");

        MavenProjectImporter importer = newImporter();
        WorkspaceContext ctx = importer.importProject(tempDir);

        var mod = ctx.getModules().get(0);
        assertTrue(mod.getAnnotationProcessorPath().stream().anyMatch(p -> p.contains("slf4j-api")),
                "Expected annotationProcessorPath resolved via Aether, got: " + mod.getAnnotationProcessorPath());
        assertTrue(mod.getGeneratedSourceRoots().stream()
                        .map(path -> path.replace('\\', '/'))
                        .anyMatch(r -> r.endsWith("target/custom-apt-src")),
                "Expected custom generatedSourcesDirectory, got: " + mod.getGeneratedSourceRoots());
    }

    @Test
    void separatesCompileRuntimeAndTestScopesIntoDistinctClasspaths(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>dev.kblang.scopes</groupId>
                    <artifactId>scope-demo</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.slf4j</groupId>
                            <artifactId>slf4j-api</artifactId>
                            <version>2.0.16</version>
                            <scope>compile</scope>
                        </dependency>
                        <dependency>
                            <groupId>org.slf4j</groupId>
                            <artifactId>slf4j-simple</artifactId>
                            <version>2.0.16</version>
                            <scope>runtime</scope>
                        </dependency>
                        <dependency>
                            <groupId>org.junit.jupiter</groupId>
                            <artifactId>junit-jupiter-api</artifactId>
                            <version>5.11.4</version>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>
                </project>
                """);
        Files.createDirectories(tempDir.resolve("src/main/java/demo"));
        Files.writeString(tempDir.resolve("src/main/java/demo/App.java"), "package demo; public class App {}");

        MavenProjectImporter importer = newImporter();
        WorkspaceContext ctx = importer.importProject(tempDir);

        var mod = ctx.getModules().get(0);
        // compile scope -> compile + runtime + testCompile + testRuntime
        assertTrue(mod.getClasspath().stream().anyMatch(cp -> cp.contains("slf4j-api")),
                "Expected compile dep slf4j-api in classpath");
        assertTrue(mod.getRuntimeClasspath().stream().anyMatch(cp -> cp.contains("slf4j-api")),
                "Expected compile dep slf4j-api in runtimeClasspath");

        // runtime scope -> NOT in main compile classpath, YES in runtimeClasspath & testRuntimeClasspath
        assertTrue(mod.getClasspath().stream().noneMatch(cp -> cp.contains("slf4j-simple")),
                "runtime dep slf4j-simple must NOT leak into main compile classpath: " + mod.getClasspath());
        assertTrue(mod.getRuntimeClasspath().stream().anyMatch(cp -> cp.contains("slf4j-simple")),
                "Expected runtime dep slf4j-simple in runtimeClasspath: " + mod.getRuntimeClasspath());
        assertTrue(mod.getTestRuntimeClasspath().stream().anyMatch(cp -> cp.contains("slf4j-simple")),
                "Expected runtime dep slf4j-simple in testRuntimeClasspath: " + mod.getTestRuntimeClasspath());

        // test scope -> NOT in main compile/runtime, YES in testClasspath & testRuntimeClasspath
        assertTrue(mod.getClasspath().stream().noneMatch(cp -> cp.contains("junit-jupiter-api")),
                "test dep junit-jupiter-api must NOT leak into main compile classpath: " + mod.getClasspath());
        assertTrue(mod.getRuntimeClasspath().stream().noneMatch(cp -> cp.contains("junit-jupiter-api")),
                "test dep junit-jupiter-api must NOT leak into main runtimeClasspath: " + mod.getRuntimeClasspath());
        assertTrue(mod.getTestClasspath().stream().anyMatch(cp -> cp.contains("junit-jupiter-api")),
                "Expected test dep junit-jupiter-api in testClasspath: " + mod.getTestClasspath());
        assertTrue(mod.getTestRuntimeClasspath().stream().anyMatch(cp -> cp.contains("junit-jupiter-api")),
                "Expected test dep junit-jupiter-api in testRuntimeClasspath: " + mod.getTestRuntimeClasspath());
    }

    @Test
    void resolvesPropertyReferencesInDependenciesAndAnnotationProcessorPaths(@TempDir Path tempDir) throws Exception {
        Path settingsFile = tempDir.resolve("settings.xml");
        Files.writeString(settingsFile, """
                <settings>
                  <profiles>
                    <profile>
                      <id>versions</id>
                      <activation>
                        <activeByDefault>true</activeByDefault>
                      </activation>
                      <properties>
                        <ext.slf4j.version>2.0.16</ext.slf4j.version>
                      </properties>
                    </profile>
                  </profiles>
                </settings>
                """);
        Files.writeString(tempDir.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>dev.kblang.props</groupId>
                    <artifactId>props-demo</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <apt.slf4j.version>${ext.slf4j.version}</apt.slf4j.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.slf4j</groupId>
                            <artifactId>slf4j-api</artifactId>
                            <version>${ext.slf4j.version}</version>
                        </dependency>
                    </dependencies>
                    <build>
                        <plugins>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-compiler-plugin</artifactId>
                                <configuration>
                                    <annotationProcessorPaths>
                                        <path>
                                            <groupId>org.slf4j</groupId>
                                            <artifactId>slf4j-api</artifactId>
                                            <version>${apt.slf4j.version}</version>
                                        </path>
                                    </annotationProcessorPaths>
                                </configuration>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """);
        Files.createDirectories(tempDir.resolve("src/main/java/demo"));
        Files.writeString(tempDir.resolve("src/main/java/demo/App.java"), "package demo; public class App {}");

        var params = new dev.kblang.api.rpc.ImportProjectParams(tempDir.toString());
        params.setUserSettingsFile(settingsFile.toString());
        params.setForceRefresh(true);

        MavenProjectImporter importer = newImporter();
        WorkspaceContext ctx = importer.importProject(tempDir, params);

        var mod = ctx.getModules().get(0);
        assertTrue(mod.getClasspath().stream().anyMatch(cp -> cp.contains("slf4j-api-2.0.16")),
                "Expected ${ext.slf4j.version} resolved in classpath, got: " + mod.getClasspath());
        assertTrue(mod.getAnnotationProcessorPath().stream().anyMatch(p -> p.contains("slf4j-api-2.0.16")),
                "Expected ${apt.slf4j.version} resolved in annotationProcessorPath, got: " + mod.getAnnotationProcessorPath());
    }

    @Test
    void fallsBackToLastKnownGoodSnapshotWhenPomBecomesInvalid(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>dev.kblang.fallback</groupId>
                    <artifactId>fallback-demo</artifactId>
                    <version>1.0.0</version>
                </project>
                """);
        Files.createDirectories(tempDir.resolve("src/main/java/demo"));
        Files.writeString(tempDir.resolve("src/main/java/demo/App.java"), "package demo; public class App {}");

        MavenProjectImporter importer = newImporter();
        WorkspaceContext good = importer.importProject(tempDir);
        assertFalse(good.isStale());
        assertEquals(1, good.getModules().size());

        // Break pom.xml syntax
        Files.writeString(tempDir.resolve("pom.xml"), "<project><broken");

        var refreshParams = new dev.kblang.api.rpc.ImportProjectParams(tempDir.toString());
        refreshParams.setForceRefresh(true);
        WorkspaceContext fallback = importer.importProject(tempDir, refreshParams);
        assertTrue(fallback.isStale(), "Expected stale=true on fallback");
        assertTrue(fallback.isFromCache(), "Expected fromCache=true on fallback");
        assertNotNull(fallback.getSyncError(), "Expected syncError populated");
        assertEquals(1, fallback.getModules().size());
        assertEquals("fallback-demo", fallback.getModules().get(0).getName());
    }

    @Test
    void includesSystemScopeLocalJarsInBothCompileAndRuntimeClasspaths(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>dev.kblang.sysdemo</groupId>
                    <artifactId>sysdemo-parent</artifactId>
                    <version>1.0.0</version>
                    <packaging>pom</packaging>
                    <modules>
                        <module>sdk-mod</module>
                        <module>app-mod</module>
                    </modules>
                </project>
                """);

        Path sdkMod = tempDir.resolve("sdk-mod");
        Path libDir = sdkMod.resolve("lib");
        Files.createDirectories(libDir);
        Path localJar = libDir.resolve("local-sdk-1.0.jar").toAbsolutePath().normalize();
        try (var jos = new java.util.jar.JarOutputStream(Files.newOutputStream(localJar))) {
            jos.putNextEntry(new java.util.jar.JarEntry("META-INF/MANIFEST.MF"));
            jos.write("Manifest-Version: 1.0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        Files.writeString(sdkMod.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>dev.kblang.sysdemo</groupId>
                        <artifactId>sysdemo-parent</artifactId>
                        <version>1.0.0</version>
                    </parent>
                    <artifactId>sdk-mod</artifactId>
                    <dependencies>
                        <dependency>
                            <groupId>com.example.local</groupId>
                            <artifactId>local-sdk</artifactId>
                            <version>1.0</version>
                            <scope>system</scope>
                            <systemPath>${pom.basedir}/lib/local-sdk-1.0.jar</systemPath>
                        </dependency>
                    </dependencies>
                </project>
                """);

        Path appMod = tempDir.resolve("app-mod");
        Files.createDirectories(appMod);
        Files.writeString(appMod.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>dev.kblang.sysdemo</groupId>
                        <artifactId>sysdemo-parent</artifactId>
                        <version>1.0.0</version>
                    </parent>
                    <artifactId>app-mod</artifactId>
                    <dependencies>
                        <dependency>
                            <groupId>dev.kblang.sysdemo</groupId>
                            <artifactId>sdk-mod</artifactId>
                            <version>1.0.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """);

        var params = new dev.kblang.api.rpc.ImportProjectParams(tempDir.toString());
        params.setForceRefresh(true);
        WorkspaceContext ctx = newImporter().importProject(tempDir, params);

        String expectedJar = localJar.toString();
        var sdkInfo = ctx.getModules().stream().filter(m -> "sdk-mod".equals(m.getName())).findFirst().orElseThrow();
        var appInfo = ctx.getModules().stream().filter(m -> "app-mod".equals(m.getName())).findFirst().orElseThrow();

        // Direct module (sdk-mod) must resolve ${pom.basedir}/lib/local-sdk-1.0.jar to both compile and runtime
        assertTrue(sdkInfo.getClasspath().contains(expectedJar), "sdk-mod compile classpath missing system JAR: " + sdkInfo.getClasspath());
        assertTrue(sdkInfo.getRuntimeClasspath().contains(expectedJar), "sdk-mod runtimeClasspath missing system JAR: " + sdkInfo.getRuntimeClasspath());
        assertTrue(sdkInfo.getTestClasspath().contains(expectedJar), "sdk-mod testClasspath missing system JAR: " + sdkInfo.getTestClasspath());
        assertTrue(sdkInfo.getTestRuntimeClasspath().contains(expectedJar), "sdk-mod testRuntimeClasspath missing system JAR: " + sdkInfo.getTestRuntimeClasspath());

        // Dependent module (app-mod) must inherit the system JAR in both compile and runtime classpaths
        assertTrue(appInfo.getClasspath().contains(expectedJar), "app-mod compile classpath missing transitive system JAR: " + appInfo.getClasspath());
        assertTrue(appInfo.getRuntimeClasspath().contains(expectedJar), "app-mod runtimeClasspath missing transitive system JAR: " + appInfo.getRuntimeClasspath());
        assertTrue(appInfo.getTestClasspath().contains(expectedJar), "app-mod testClasspath missing transitive system JAR: " + appInfo.getTestClasspath());
        assertTrue(appInfo.getTestRuntimeClasspath().contains(expectedJar), "app-mod testRuntimeClasspath missing transitive system JAR: " + appInfo.getTestRuntimeClasspath());
    }

    @Test
    void filtersOutDeletedActiveProfilesNotPresentInPomOrSettings(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>dev.kblang.profiledemo</groupId>
                    <artifactId>profile-demo</artifactId>
                    <version>1.0.0</version>
                    <profiles>
                        <profile>
                            <id>gauss-driver</id>
                        </profile>
                    </profiles>
                </project>
                """);
        var params = new dev.kblang.api.rpc.ImportProjectParams(tempDir.toString());
        params.setForceRefresh(true);
        params.setProfiles(java.util.List.of("local-pg", "gauss-driver"));

        WorkspaceContext ctx = newImporter().importProject(tempDir, params);
        assertEquals(java.util.List.of("gauss-driver"), ctx.getAvailableProfiles());
        assertEquals(java.util.List.of("gauss-driver"), ctx.getActiveProfiles(),
                "Deleted profile 'local-pg' must be filtered out of activeProfiles");
    }

    @Test
    void extractsPerModuleJavaVersionsAndEnablePreview(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>dev.kblang.verdemo</groupId>
                    <artifactId>ver-parent</artifactId>
                    <version>1.0.0</version>
                    <packaging>pom</packaging>
                    <modules>
                        <module>mod-v8</module>
                        <module>mod-v21-preview</module>
                    </modules>
                </project>
                """);
        Path mod8 = tempDir.resolve("mod-v8");
        Files.createDirectories(mod8.resolve("src/main/java"));
        Files.writeString(mod8.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>dev.kblang.verdemo</groupId>
                        <artifactId>ver-parent</artifactId>
                        <version>1.0.0</version>
                    </parent>
                    <artifactId>mod-v8</artifactId>
                    <properties>
                        <maven.compiler.release>8</maven.compiler.release>
                    </properties>
                </project>
                """);
        Path mod21 = tempDir.resolve("mod-v21-preview");
        Files.createDirectories(mod21.resolve("src/main/java"));
        Files.writeString(mod21.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>dev.kblang.verdemo</groupId>
                        <artifactId>ver-parent</artifactId>
                        <version>1.0.0</version>
                    </parent>
                    <artifactId>mod-v21-preview</artifactId>
                    <build>
                        <plugins>
                            <plugin>
                                <artifactId>maven-compiler-plugin</artifactId>
                                <configuration>
                                    <release>21</release>
                                    <compilerArgs>
                                        <arg>--enable-preview</arg>
                                    </compilerArgs>
                                </configuration>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """);

        var params = new dev.kblang.api.rpc.ImportProjectParams(tempDir.toString());
        params.setForceRefresh(true);
        WorkspaceContext ctx = newImporter().importProject(tempDir, params);

        ModuleInfo m8 = ctx.getModules().stream().filter(m -> "mod-v8".equals(m.getName())).findFirst().orElseThrow();
        ModuleInfo m21 = ctx.getModules().stream().filter(m -> "mod-v21-preview".equals(m.getName())).findFirst().orElseThrow();

        assertEquals("8", m8.getTargetJavaVersion());
        assertEquals("8", m8.getSourceJavaVersion());
        assertFalse(m8.isEnablePreview());

        assertEquals("21", m21.getTargetJavaVersion());
        assertEquals("21", m21.getSourceJavaVersion());
        assertTrue(m21.isEnablePreview());
    }

    private static MavenProjectImporter newImporter() {
        return new MavenProjectImporter(new TestMavenLifecycleProvider());
    }
}
