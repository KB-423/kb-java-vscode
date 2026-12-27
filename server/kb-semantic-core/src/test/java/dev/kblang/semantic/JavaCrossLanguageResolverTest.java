package dev.kblang.semantic;

import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.HostServices;
import dev.kblang.api.plugin.SharedDecompiler;
import dev.kblang.api.plugin.SharedDocumentStore;
import dev.kblang.api.plugin.SharedJarIndex;
import org.eclipse.lsp4j.Location;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaCrossLanguageResolverTest {

    @Test
    void handlesUrlStringsBlockCommentsMultiLineHeadersAndBraceDepth(@TempDir Path tempDir) throws Exception {
        Path src = Files.createDirectories(tempDir.resolve("src/main/java/demo"));
        Path javaFile = src.resolve("ServiceImpl.java");
        Files.writeString(javaFile, """
                package demo;

                public class ServiceImpl
                        implements Greeter {
                    public String greet() { return "https://example.com"; }
                    /*
                     * Greeter inside block comment should not be matched
                     */
                }

                class Unrelated {
                    public String greet() { return "other"; }
                }
                """);

        WorkspaceContext ws = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ModuleInfo mod = new ModuleInfo("demo", tempDir.toString());
        mod.getSourceRoots().add(tempDir.resolve("src/main/java").toString());
        ws.getModules().add(mod);

        HostServices host = new HostServices() {
            @Override
            public SharedDocumentStore documents() {
                return new SharedDocumentStore() {
                    @Override public Optional<String> getOpenContent(URI uri) { return Optional.empty(); }
                    @Override public String readCurrentContent(URI uri) { return null; }
                    @Override public Map<URI, String> snapshotOpenDocuments() { return Map.of(); }
                    @Override public long revision() { return 0; }
                };
            }
            @Override public Collection<WorkspaceContext> workspaces() { return List.of(ws); }
            @Override public dev.kblang.api.plugin.CrossLanguageBridge bridge() { return null; }
            @Override public org.eclipse.lsp4j.services.LanguageClient client() { return null; }
            @Override public ExecutorService pluginExecutor(String pluginId) { return null; }
        };

        List<Location> refs = JavaCrossLanguageResolver.findReferences(host, "demo.Greeter", null, true);
        assertEquals(1, refs.size(), "Block comment mention must be ignored; got: " + refs);

        List<Location> typeImpls = JavaCrossLanguageResolver.findImplementations(host, "demo.Greeter", null);
        assertEquals(1, typeImpls.size(), "Multi-line implements header must match; got: " + typeImpls);

        List<Location> methodImpls = JavaCrossLanguageResolver.findImplementations(host, "demo.Greeter", "greet");
        assertEquals(1, methodImpls.size(), "Single-line method body must match and stop at class brace; got: " + methodImpls);
        assertTrue(methodImpls.get(0).getRange().getStart().getLine() == 4);
    }
}
