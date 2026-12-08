package dev.kblang.maven;

import dev.kblang.api.WorkspaceContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class MavenProjectImporterTest {

    @Test
    void supportsDetectsPomXml(@TempDir Path tempDir) throws Exception {
        MavenProjectImporter importer = new MavenProjectImporter();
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
                                <version>3.5.10</version>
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

        MavenProjectImporter importer = new MavenProjectImporter();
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
        assertTrue(module.getPlugins().stream()
                .anyMatch(plugin -> "spring-boot-maven-plugin".equals(plugin.getArtifactId())));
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

        MavenProjectImporter importer = new MavenProjectImporter();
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

        MavenProjectImporter importer = new MavenProjectImporter();
        WorkspaceContext ctx = importer.importProject(tempDir);

        var mod = ctx.getModules().get(0);
        assertTrue(mod.getAnnotationProcessorPath().stream().anyMatch(p -> p.contains("slf4j-api")),
                "Expected annotationProcessorPath resolved via Aether, got: " + mod.getAnnotationProcessorPath());
        assertTrue(mod.getGeneratedSourceRoots().stream()
                        .map(path -> path.replace('\\', '/'))
                        .anyMatch(r -> r.endsWith("target/custom-apt-src")),
                "Expected custom generatedSourcesDirectory, got: " + mod.getGeneratedSourceRoots());
    }
}
