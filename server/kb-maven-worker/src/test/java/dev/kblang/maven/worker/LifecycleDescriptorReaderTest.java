package dev.kblang.maven.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LifecycleDescriptorReaderTest {
    @Test
    void readsLifecyclePhasesFromSelectedMavenCore(@TempDir Path tempDir) throws Exception {
        Path mavenHome = Files.createDirectories(tempDir.resolve("maven"));
        Path lib = Files.createDirectories(mavenHome.resolve("lib"));
        Path coreJar = lib.resolve("maven-core-3.9.0.jar");
        try (OutputStream output = Files.newOutputStream(coreJar);
             ZipOutputStream zip = new ZipOutputStream(output)) {
            zip.putNextEntry(new ZipEntry("META-INF/plexus/components.xml"));
            zip.write(componentsXml().getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        var definition = LifecycleDescriptorReader.read(mavenHome);

        assertEquals("3.9.0", definition.mavenVersion());
        assertEquals(2, definition.lifecycles().size());
        assertEquals("default", definition.lifecycles().get(0).id);
        assertTrue(definition.lifecycles().get(0).phases.contains("compile"));
        assertEquals("clean", definition.lifecycles().get(1).id);
        assertTrue(definition.lifecycles().get(1).phases.contains("post-clean"));
        var jarBindings = definition.defaultBindings().get("jar");
        assertEquals("compile", jarBindings.get(0).phase);
        assertEquals("maven-compiler-plugin", jarBindings.get(0).artifactId);
        assertEquals("3.13.0", jarBindings.get(0).version);
        assertEquals("compile", jarBindings.get(0).goal);
    }

    private static String componentsXml() {
        return """
                <component-set>
                  <components>
                    <component>
                      <role>org.apache.maven.lifecycle.Lifecycle</role>
                      <role-hint>default</role-hint>
                      <configuration>
                        <id>default</id>
                        <phases>
                          <phase>validate</phase>
                          <phase>compile</phase>
                          <phase>test</phase>
                          <phase>package</phase>
                        </phases>
                      </configuration>
                    </component>
                    <component>
                      <role>org.apache.maven.lifecycle.Lifecycle</role>
                      <role-hint>clean</role-hint>
                      <configuration>
                        <id>clean</id>
                        <phases>
                          <phase>pre-clean</phase>
                          <phase>clean</phase>
                          <phase>post-clean</phase>
                        </phases>
                      </configuration>
                    </component>
                    <component>
                      <role>org.apache.maven.lifecycle.mapping.LifecycleMapping</role>
                      <role-hint>jar</role-hint>
                      <configuration>
                        <lifecycles>
                          <lifecycle>
                            <id>default</id>
                            <phases>
                              <compile>org.apache.maven.plugins:maven-compiler-plugin:3.13.0:compile</compile>
                            </phases>
                          </lifecycle>
                        </lifecycles>
                      </configuration>
                    </component>
                  </components>
                </component-set>
                """;
    }
}
