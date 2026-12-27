package dev.kblang.maven;

import org.eclipse.aether.repository.RemoteRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MavenSettingsParserTest {

    @Test
    void parsesLocalRepoMirrorsAndActiveProfiles(@TempDir Path tempDir) throws Exception {
        Path settingsFile = tempDir.resolve("settings.xml");
        Files.writeString(settingsFile, """
                <settings>
                  <localRepository>/data/m2/repo</localRepository>
                  <offline>true</offline>
                  <mirrors>
                    <mirror>
                      <id>aliyunmaven</id>
                      <mirrorOf>*</mirrorOf>
                      <url>https://maven.aliyun.com/repository/public</url>
                    </mirror>
                  </mirrors>
                  <activeProfiles>
                    <activeProfile>local-dev</activeProfile>
                  </activeProfiles>
                </settings>
                """);

        MavenSettingsParser.ParsedSettings parsed = MavenSettingsParser.parse(settingsFile);
        assertEquals("/data/m2/repo", parsed.localRepository);
        assertTrue(parsed.offline);
        assertEquals(List.of("local-dev"), parsed.activeProfiles);
        assertEquals(1, parsed.mirrors.size());

        RemoteRepository central = new RemoteRepository.Builder(
                "central", "default", "https://repo.maven.apache.org/maven2/"
        ).build();
        List<RemoteRepository> effective = MavenSettingsParser.applyMirrors(List.of(central), parsed);
        assertEquals(1, effective.size());
        assertEquals("https://maven.aliyun.com/repository/public", effective.get(0).getUrl());
    }

    @Test
    void parsesProfilePropertiesAndResolvesActiveOnes(@TempDir Path tempDir) throws Exception {
        Path settingsFile = tempDir.resolve("settings.xml");
        Files.writeString(settingsFile, """
                <settings>
                  <profiles>
                    <profile>
                      <id>default-prof</id>
                      <activation>
                        <activeByDefault>true</activeByDefault>
                      </activation>
                      <properties>
                        <slf4j.version>2.0.16</slf4j.version>
                      </properties>
                    </profile>
                    <profile>
                      <id>custom-prof</id>
                      <properties>
                        <custom.version>1.2.3</custom.version>
                      </properties>
                    </profile>
                  </profiles>
                  <activeProfiles>
                    <activeProfile>custom-prof</activeProfile>
                  </activeProfiles>
                </settings>
                """);

        MavenSettingsParser.ParsedSettings parsed = MavenSettingsParser.parse(settingsFile);
        var props = parsed.activeProperties(List.of());
        assertEquals("2.0.16", props.getProperty("slf4j.version"));
        assertEquals("1.2.3", props.getProperty("custom.version"));
    }

    @Test
    void mirrorOfRespectsNegatedRepositoryExclusions(@TempDir Path tempDir) throws Exception {
        Path settingsFile = tempDir.resolve("settings.xml");
        Files.writeString(settingsFile, """
                <settings>
                  <mirrors>
                    <mirror>
                      <id>public-mirror</id>
                      <mirrorOf>*,!internal-repo</mirrorOf>
                      <url>https://mirror.example.com/public</url>
                    </mirror>
                  </mirrors>
                </settings>
                """);

        MavenSettingsParser.ParsedSettings parsed = MavenSettingsParser.parse(settingsFile);
        RemoteRepository central = new RemoteRepository.Builder(
                "central", "default", "https://repo.maven.apache.org/maven2/"
        ).build();
        RemoteRepository internal = new RemoteRepository.Builder(
                "internal-repo", "default", "https://nexus.corp.local/releases/"
        ).build();

        List<RemoteRepository> effective = MavenSettingsParser.applyMirrors(List.of(central, internal), parsed);
        assertEquals(2, effective.size());
        assertEquals("https://mirror.example.com/public", effective.get(0).getUrl());
        assertEquals("https://nexus.corp.local/releases/", effective.get(1).getUrl());
    }
}
