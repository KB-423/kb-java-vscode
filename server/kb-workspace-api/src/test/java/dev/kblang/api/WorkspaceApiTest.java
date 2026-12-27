package dev.kblang.api;

import com.google.gson.Gson;
import dev.kblang.api.rpc.TransportConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceApiTest {

    @Test
    void transportConfigParsesStdioAndSocket() {
        TransportConfig defaultCfg = TransportConfig.parse(new String[0]);
        assertEquals(TransportConfig.Mode.STDIO, defaultCfg.mode());

        TransportConfig stdioCfg = TransportConfig.parse(new String[]{"--stdio"});
        assertEquals(TransportConfig.Mode.STDIO, stdioCfg.mode());

        TransportConfig socketCfg = TransportConfig.parse(new String[]{"--socket", "9876"});
        assertEquals(TransportConfig.Mode.SOCKET, socketCfg.mode());
        assertEquals(9876, socketCfg.port());

        TransportConfig socketEqCfg = TransportConfig.parse(new String[]{"--socket=5432"});
        assertEquals(TransportConfig.Mode.SOCKET, socketEqCfg.mode());
        assertEquals(5432, socketEqCfg.port());
    }

    @Test
    void workspaceContextRoundTripsJson() {
        WorkspaceContext ctx = new WorkspaceContext("/tmp/demo", "/tmp/demo", "gradle");
        ctx.setTargetJavaVersion("21");
        ModuleInfo module = new ModuleInfo("demo", "/tmp/demo");
        module.setSourceRoots(List.of("/tmp/demo/src/main/java"));
        module.setClasspath(List.of("/tmp/libs/guava.jar"));
        module.setSourceJars(List.of("/tmp/libs/guava-sources.jar"));
        ctx.setModules(List.of(module));

        Gson gson = new Gson();
        String json = gson.toJson(ctx);
        WorkspaceContext restored = gson.fromJson(json, WorkspaceContext.class);

        assertEquals(ctx, restored);
    }

    @Test
    void equalsAndHashCodeCoverAllSemanticFields() {
        WorkspaceContext a = new WorkspaceContext("/tmp/demo", "/tmp/demo", "gradle");
        WorkspaceContext b = new WorkspaceContext("/tmp/demo", "/tmp/demo", "gradle");
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());

        b.setScriptClasspath(List.of("/tmp/gradle-api.jar"));
        assertNotEquals(a, b);

        ModuleInfo m1 = new ModuleInfo("app", "/tmp/demo/app");
        ModuleInfo m2 = new ModuleInfo("app", "/tmp/demo/app");
        assertEquals(m1, m2);
        m2.getAnnotationProcessorPath().add("/tmp/lombok.jar");
        assertNotEquals(m1, m2);
        m2.setAnnotationProcessorPath(List.of());
        m2.getTasks().add(new BuildTaskInfo("compileJava", ":compileJava", "build", "Compile Java"));
        assertNotEquals(m1, m2);
    }
}
