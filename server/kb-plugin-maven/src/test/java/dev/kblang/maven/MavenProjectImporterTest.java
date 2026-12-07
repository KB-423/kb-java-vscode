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
                    <dependencies>
                        <dependency>
                            <groupId>org.slf4j</groupId>
                            <artifactId>slf4j-api</artifactId>
                            <version>2.0.16</version>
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
                .anyMatch(s -> s.endsWith("src/main/java")));
        assertTrue(ctx.getModules().get(0).getClasspath().stream()
                .anyMatch(cp -> cp.contains("slf4j-api")));
    }
}
