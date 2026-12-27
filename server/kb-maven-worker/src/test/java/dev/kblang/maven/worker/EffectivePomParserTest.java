package dev.kblang.maven.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EffectivePomParserTest {
    @Test
    void parsesRealPluginsAndExecutionsFromEffectivePom(@TempDir Path tempDir) throws Exception {
        Path module = Files.createDirectories(tempDir.resolve("module-a"));
        Path pom = tempDir.resolve("effective.xml");
        Files.writeString(pom, """
                <projects>
                  <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <groupId>dev.kblang.test</groupId>
                    <artifactId>module-a</artifactId>
                    <version>1.0.0</version>
                    <build>
                      <directory>%s</directory>
                      <plugins>
                        <plugin>
                          <artifactId>maven-clean-plugin</artifactId>
                          <version>3.2.0</version>
                          <executions>
                            <execution>
                              <id>default-clean</id>
                              <phase>clean</phase>
                              <goals><goal>clean</goal></goals>
                            </execution>
                          </executions>
                        </plugin>
                      </plugins>
                    </build>
                  </project>
                </projects>
                """.formatted(module.resolve("target")));

        var projects = EffectivePomParser.parse(pom);

        assertEquals(1, projects.size());
        var project = projects.get(0);
        assertEquals("module-a", project.artifactId);
        assertEquals(module.toAbsolutePath().normalize().toString(), project.moduleRoot);
        assertEquals("maven-clean-plugin", project.plugins.get(0).artifactId);
        assertEquals("3.2.0", project.plugins.get(0).version);
        assertTrue(project.plugins.get(0).executions.get(0).goals.contains("clean"));
    }

    @Test
    void ignoresNestedProjectElementsAndResolvesNestedBuildDirectory(@TempDir Path tempDir) throws Exception {
        Path module = Files.createDirectories(tempDir.resolve("nested-mod"));
        Files.writeString(module.resolve("pom.xml"), "<project/>");
        Path nestedBuild = Files.createDirectories(module.resolve("out/target"));
        Path pom = tempDir.resolve("effective.xml");
        Files.writeString(pom, """
                <projects>
                  <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <groupId>dev.kblang.test</groupId>
                    <artifactId>nested-mod</artifactId>
                    <version>1.0.0</version>
                    <build>
                      <directory>%s</directory>
                      <plugins>
                        <plugin>
                          <artifactId>some-plugin</artifactId>
                          <configuration>
                            <project><artifactId>decoy</artifactId></project>
                          </configuration>
                        </plugin>
                      </plugins>
                    </build>
                  </project>
                </projects>
                """.formatted(nestedBuild));

        var projects = EffectivePomParser.parse(pom);
        assertEquals(1, projects.size());
        assertEquals("nested-mod", projects.get(0).artifactId);
        assertEquals(module.toAbsolutePath().normalize().toString(), projects.get(0).moduleRoot);
    }
}
