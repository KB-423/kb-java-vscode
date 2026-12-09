package dev.kblang.maven.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerArgumentsTest {
    @Test
    void parsesConfiguredMavenPathAndBuildOptions(@TempDir Path tempDir) {
        WorkerArguments arguments = WorkerArguments.parse(new String[]{
                "--project", tempDir.toString(),
                "--maven-home", "/opt/maven",
                "--profiles", "dev,local",
                "--offline"
        });

        assertEquals(tempDir, arguments.projectRoot);
        assertEquals("/opt/maven", arguments.mavenHome);
        assertEquals(java.util.List.of("dev", "local"), arguments.profiles);
        assertTrue(arguments.offline);
    }
}
