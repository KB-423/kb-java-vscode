package dev.kblang.semantic;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.microsoft.java.debug.core.DebugUtility;
import com.microsoft.java.debug.core.IDebugSession;
import com.sun.jdi.Bootstrap;
import com.sun.jdi.VirtualMachineManager;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class KbJavaDebugServerTest {

    @Test
    void parsesMajorJavaVersionsAndCommandLines() {
        assertEquals(8, KbJavaDebugServer.parseMajorJavaVersion("1.8.0_44"));
        assertEquals(8, KbJavaDebugServer.parseMajorJavaVersion("1.8"));
        assertEquals(8, KbJavaDebugServer.parseMajorJavaVersion("8"));
        assertEquals(11, KbJavaDebugServer.parseMajorJavaVersion("11.0.22"));
        assertEquals(17, KbJavaDebugServer.parseMajorJavaVersion("17.0.9"));
        assertEquals(21, KbJavaDebugServer.parseMajorJavaVersion("21.0.4"));
        assertEquals(25, KbJavaDebugServer.parseMajorJavaVersion("25.0.5.1"));

        assertEquals(
                List.of("-Xmx256m", "-cp", "/path/with spaces/a.jar:/b.jar", "-Dfoo=bar baz"),
                KbJavaDebugServer.splitCommandLine("-Xmx256m -cp \"/path/with spaces/a.jar:/b.jar\" \"-Dfoo=bar baz\"")
        );
    }

    @Test
    void detectsLegacyJdkFromRtJarOrReleaseFile(@TempDir Path tmp) throws Exception {
        Path jdk8 = tmp.resolve("jdk8");
        Files.createDirectories(jdk8.resolve("jre/lib"));
        Files.writeString(jdk8.resolve("jre/lib/rt.jar"), "");
        assertTrue(KbJavaDebugServer.isLegacyJdkWithoutVirtualThreads(jdk8));

        Path jdk17 = tmp.resolve("jdk17");
        Files.createDirectories(jdk17);
        Files.writeString(jdk17.resolve("release"), "JAVA_VERSION=\"17.0.9\"\n");
        assertTrue(KbJavaDebugServer.isLegacyJdkWithoutVirtualThreads(jdk17));

        Path jdk21 = tmp.resolve("jdk21");
        Files.createDirectories(jdk21);
        Files.writeString(jdk21.resolve("release"), "JAVA_VERSION=\"21.0.4\"\n");
        assertFalse(KbJavaDebugServer.isLegacyJdkWithoutVirtualThreads(jdk21));
    }

    @Test
    void launchesJdk8DebuggeeWithoutIncludeVirtualThreads(@TempDir Path tmp) throws Exception {
        String configuredJdk8 = System.getProperty("kb.test.jdk8.home", System.getenv("KB_TEST_JDK8_HOME"));
        if (configuredJdk8 == null || configuredJdk8.isBlank()) {
            return;
        }
        Path jdk8Home = Path.of(configuredJdk8);
        Path java8 = jdk8Home.resolve("bin/java");
        Path javac8 = jdk8Home.resolve("bin/javac");
        if (!Files.isExecutable(java8) || !Files.isExecutable(javac8)) {
            return;
        }

        Path src = tmp.resolve("Hello8.java");
        Files.writeString(src,
                "public class Hello8 { public static void main(String[] args) { System.out.println(\"JDK8_OK\"); } }\n",
                StandardCharsets.UTF_8);
        Process compile = new ProcessBuilder(javac8.toString(), src.toString())
                .directory(tmp.toFile())
                .redirectErrorStream(true)
                .start();
        assertTrue(compile.waitFor(15, TimeUnit.SECONDS));
        assertEquals(0, compile.exitValue(), new String(compile.getInputStream().readAllBytes(), StandardCharsets.UTF_8));

        VirtualMachineManager vmm = KbJavaDebugServer.wrapVirtualMachineManager(Bootstrap.virtualMachineManager(), null);
        IDebugSession session = DebugUtility.launch(
                vmm,
                "Hello8",
                "",
                "",
                "",
                tmp.toString(),
                tmp.toString(),
                null,
                java8.toString()
        );
        try {
            assertNotNull(session.getVM());
            assertTrue(session.getVM().version().startsWith("1.8"),
                    "Expected JDK 1.8 debuggee, got: " + session.getVM().version());
            Process proc = session.process();
            assertNotNull(proc, "Expected wrapped VM process for Debug Console output");
            session.getVM().resume();
            assertTrue(proc.waitFor(15, TimeUnit.SECONDS), "JDK 8 debuggee did not exit");
            String stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(stdout.contains("JDK8_OK"), "Expected JDK8_OK in stdout, got: " + stdout);
            assertEquals(0, proc.exitValue());
        } finally {
            try {
                session.terminate();
            } catch (Exception ignored) {
            }
        }
    }

    @Test
    void dapBreakpointStopsAtRequestedSourceLine(@TempDir Path tmp) throws Exception {
        Path sourceRoot = tmp.resolve("src");
        Path packageDir = sourceRoot.resolve("demo");
        Path classes = tmp.resolve("classes");
        Files.createDirectories(packageDir);
        Files.createDirectories(classes);
        Path source = packageDir.resolve("BreakpointApp.java");
        Files.writeString(source, """
                package demo;

                public class BreakpointApp {
                    public static void main(String[] args) {
                        int marker = 41;
                        marker++;
                        System.out.println("BREAKPOINT_HIT:" + marker);
                    }
                }
                """, StandardCharsets.UTF_8);

        Path javac = Path.of(System.getProperty("java.home"), "bin", "javac");
        Process compile = new ProcessBuilder(
                javac.toString(), "-g", "-d", classes.toString(), source.toString())
                .redirectErrorStream(true)
                .start();
        assertTrue(compile.waitFor(15, TimeUnit.SECONDS));
        assertEquals(0, compile.exitValue(),
                new String(compile.getInputStream().readAllBytes(), StandardCharsets.UTF_8));

        WorkspaceIndex workspaceIndex = new WorkspaceIndex();
        ModuleInfo module = new ModuleInfo("sample", tmp.toString());
        module.setSourceRoots(List.of(sourceRoot.toString()));
        module.setClasspath(List.of(classes.toString()));
        module.setOutputDir(classes.toString());
        WorkspaceContext workspace = new WorkspaceContext("sample", tmp.toString(), "unmanaged");
        workspace.setModules(List.of(module));
        workspaceIndex.updateWorkspace(workspace);

        GlobalClassIndex globalClassIndex = new GlobalClassIndex();
        JarSourceResolver jarSourceResolver = new JarSourceResolver(workspaceIndex);
        JavaCompilerEngine compilerEngine =
                new JavaCompilerEngine(workspaceIndex, jarSourceResolver, globalClassIndex);
        KbJavaDebugServer debugServer =
                new KbJavaDebugServer(workspaceIndex, globalClassIndex, jarSourceResolver, compilerEngine);
        int port = debugServer.startDebugSession();

        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(15_000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));

            JsonObject initialize = new JsonObject();
            initialize.addProperty("clientID", "kb-java-test");
            initialize.addProperty("adapterID", "kb-java");
            initialize.addProperty("pathFormat", "path");
            initialize.addProperty("linesStartAt1", true);
            initialize.addProperty("columnsStartAt1", true);
            initialize.addProperty("supportsRunInTerminalRequest", false);
            sendDap(writer, 1, "initialize", initialize);
            JsonObject initializeResponse = readDap(reader, "response", 1);
            assertTrue(initializeResponse.get("success").getAsBoolean(), initializeResponse.toString());

            JsonObject launch = new JsonObject();
            launch.addProperty("type", "kb-java");
            launch.addProperty("name", "Breakpoint test");
            launch.addProperty("request", "launch");
            launch.addProperty("mainClass", "demo.BreakpointApp");
            launch.addProperty("cwd", tmp.toString());
            launch.addProperty("args", "");
            launch.addProperty("vmArgs", "-Dfile.encoding=UTF-8");
            launch.addProperty("console", "internalConsole");
            JsonArray classPaths = new JsonArray();
            classPaths.add(classes.toString());
            launch.add("classPaths", classPaths);
            JsonArray sourcePaths = new JsonArray();
            sourcePaths.add(sourceRoot.toString());
            launch.add("sourcePaths", sourcePaths);
            sendDap(writer, 2, "launch", launch);
            JsonObject launchResponse = readDap(reader, "response", 2);
            assertTrue(launchResponse.get("success").getAsBoolean(), launchResponse.toString());

            JsonObject breakpointSource = new JsonObject();
            breakpointSource.addProperty("name", source.getFileName().toString());
            breakpointSource.addProperty("path", source.toString());
            breakpointSource.addProperty("sourceReference", 0);
            JsonObject sourceBreakpoint = new JsonObject();
            sourceBreakpoint.addProperty("line", 6);
            JsonArray breakpoints = new JsonArray();
            breakpoints.add(sourceBreakpoint);
            JsonObject setBreakpoints = new JsonObject();
            setBreakpoints.add("source", breakpointSource);
            setBreakpoints.add("breakpoints", breakpoints);
            setBreakpoints.addProperty("sourceModified", false);
            sendDap(writer, 3, "setBreakpoints", setBreakpoints);
            JsonObject setBreakpointsResponse = readDap(reader, "response", 3);
            assertTrue(setBreakpointsResponse.get("success").getAsBoolean(),
                    setBreakpointsResponse.toString());

            sendDap(writer, 4, "configurationDone", new JsonObject());
            JsonObject stopped = readDap(reader, "event", 0, "stopped");
            assertEquals("breakpoint", stopped.getAsJsonObject("body").get("reason").getAsString());

            JsonObject threads = new JsonObject();
            sendDap(writer, 5, "threads", threads);
            JsonObject threadsResponse = readDap(reader, "response", 5);
            assertTrue(threadsResponse.get("success").getAsBoolean(), threadsResponse.toString());
            JsonArray threadList = threadsResponse.getAsJsonObject("body").getAsJsonArray("threads");
            assertFalse(threadList.isEmpty());

            JsonObject stackTrace = new JsonObject();
            stackTrace.addProperty("threadId", threadList.get(0).getAsJsonObject().get("id").getAsLong());
            stackTrace.addProperty("startFrame", 0);
            stackTrace.addProperty("levels", 1);
            sendDap(writer, 6, "stackTrace", stackTrace);
            JsonObject stackTraceResponse = readDap(reader, "response", 6);
            assertTrue(stackTraceResponse.get("success").getAsBoolean(), stackTraceResponse.toString());
            JsonObject topFrame =
                    stackTraceResponse.getAsJsonObject("body").getAsJsonArray("stackFrames").get(0).getAsJsonObject();
            assertEquals(source.toString(), topFrame.getAsJsonObject("source").get("path").getAsString());
            assertEquals(6, topFrame.get("line").getAsInt());

            JsonObject disconnect = new JsonObject();
            disconnect.addProperty("terminateDebuggee", true);
            sendDap(writer, 7, "disconnect", disconnect);
            JsonObject disconnectResponse = readDap(reader, "response", 7);
            assertTrue(disconnectResponse.get("success").getAsBoolean(), disconnectResponse.toString());
        }
    }

    @Test
    void dapBreakpointStopsInDecompiledClassFile(@TempDir Path tmp) throws Exception {
        Path sourceRoot = tmp.resolve("src");
        Path packageDir = sourceRoot.resolve("demo");
        Path classes = tmp.resolve("classes");
        Path jar = tmp.resolve("app.jar");
        Files.createDirectories(packageDir);
        Files.createDirectories(classes);
        Path source = packageDir.resolve("BreakpointApp.java");
        Files.writeString(source, """
                package demo;

                public class BreakpointApp {
                    public static void main(String[] args) {
                        int marker = 41;
                        marker++;
                        System.out.println("CLASS_BREAKPOINT_HIT:" + marker);
                    }
                }
                """, StandardCharsets.UTF_8);

        Path javac = Path.of(System.getProperty("java.home"), "bin", "javac");
        Process compile = new ProcessBuilder(
                javac.toString(), "-g", "-d", classes.toString(), source.toString())
                .redirectErrorStream(true)
                .start();
        assertTrue(compile.waitFor(15, TimeUnit.SECONDS));
        assertEquals(0, compile.exitValue(),
                new String(compile.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        createJar(classes, jar);

        WorkspaceIndex workspaceIndex = new WorkspaceIndex();
        ModuleInfo module = new ModuleInfo("sample", tmp.toString());
        module.setClasspath(List.of(jar.toString()));
        WorkspaceContext workspace = new WorkspaceContext("sample", tmp.toString(), "unmanaged");
        workspace.setModules(List.of(module));
        workspaceIndex.updateWorkspace(workspace);

        GlobalClassIndex globalClassIndex = new GlobalClassIndex();
        globalClassIndex.reindexWorkspaceSync(workspaceIndex);
        JarSourceResolver jarSourceResolver = new JarSourceResolver(workspaceIndex);
        JavaCompilerEngine compilerEngine =
                new JavaCompilerEngine(workspaceIndex, jarSourceResolver, globalClassIndex);
        String classUri = JarSourceResolver.toJarUri(jar, "demo/BreakpointApp.class");
        String decompiledSource = jarSourceResolver.resolve(classUri).getContent();
        int breakpointLine = findLineContaining(decompiledSource, "SYSTEM.OUT.PRINTLN") + 1;
        assertTrue(breakpointLine > 0, decompiledSource);

        KbJavaDebugServer debugServer =
                new KbJavaDebugServer(workspaceIndex, globalClassIndex, jarSourceResolver, compilerEngine);
        int port = debugServer.startDebugSession();

        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(15_000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));

            JsonObject initialize = new JsonObject();
            initialize.addProperty("clientID", "kb-java-test");
            initialize.addProperty("adapterID", "kb-java");
            initialize.addProperty("pathFormat", "path");
            initialize.addProperty("linesStartAt1", true);
            initialize.addProperty("columnsStartAt1", true);
            initialize.addProperty("supportsRunInTerminalRequest", false);
            sendDap(writer, 1, "initialize", initialize);
            assertTrue(readDap(reader, "response", 1).get("success").getAsBoolean());

            JsonObject launch = new JsonObject();
            launch.addProperty("type", "java");
            launch.addProperty("name", "Class breakpoint test");
            launch.addProperty("request", "launch");
            launch.addProperty("mainClass", "demo.BreakpointApp");
            launch.addProperty("cwd", tmp.toString());
            launch.addProperty("args", "");
            launch.addProperty("vmArgs", "-Dfile.encoding=UTF-8");
            launch.addProperty("console", "internalConsole");
            JsonArray classPaths = new JsonArray();
            classPaths.add(jar.toString());
            launch.add("classPaths", classPaths);
            sendDap(writer, 2, "launch", launch);
            assertTrue(readDap(reader, "response", 2).get("success").getAsBoolean());

            JsonObject breakpointSource = new JsonObject();
            breakpointSource.addProperty("name", "BreakpointApp.class");
            breakpointSource.addProperty("path", classUri);
            breakpointSource.addProperty("sourceReference", 0);
            JsonObject sourceBreakpoint = new JsonObject();
            sourceBreakpoint.addProperty("line", breakpointLine);
            JsonArray breakpoints = new JsonArray();
            breakpoints.add(sourceBreakpoint);
            JsonObject setBreakpoints = new JsonObject();
            setBreakpoints.add("source", breakpointSource);
            setBreakpoints.add("breakpoints", breakpoints);
            setBreakpoints.addProperty("sourceModified", false);
            sendDap(writer, 3, "setBreakpoints", setBreakpoints);
            assertTrue(readDap(reader, "response", 3).get("success").getAsBoolean());

            sendDap(writer, 4, "configurationDone", new JsonObject());
            JsonObject stopped = readDap(reader, "event", 0, "stopped");
            assertEquals("breakpoint", stopped.getAsJsonObject("body").get("reason").getAsString());

            JsonObject threads = new JsonObject();
            sendDap(writer, 5, "threads", threads);
            JsonObject threadsResponse = readDap(reader, "response", 5);
            long threadId = threadsResponse.getAsJsonObject("body")
                    .getAsJsonArray("threads").get(0).getAsJsonObject().get("id").getAsLong();

            JsonObject stackTrace = new JsonObject();
            stackTrace.addProperty("threadId", threadId);
            stackTrace.addProperty("startFrame", 0);
            stackTrace.addProperty("levels", 1);
            sendDap(writer, 6, "stackTrace", stackTrace);
            JsonObject stackTraceResponse = readDap(reader, "response", 6);
            JsonObject topFrame = stackTraceResponse.getAsJsonObject("body")
                    .getAsJsonArray("stackFrames").get(0).getAsJsonObject();
            assertEquals(classUri, topFrame.getAsJsonObject("source").get("path").getAsString());
            assertEquals(breakpointLine, topFrame.get("line").getAsInt());

            JsonObject disconnect = new JsonObject();
            disconnect.addProperty("terminateDebuggee", true);
            sendDap(writer, 7, "disconnect", disconnect);
            assertTrue(readDap(reader, "response", 7).get("success").getAsBoolean());
        }
    }

    @Test
    void resolvesLocalClassFileAsDecompiledJava(@TempDir Path tmp) throws Exception {
        Path source = tmp.resolve("LocalClass.java");
        Path classes = tmp.resolve("classes");
        Files.createDirectories(classes);
        Files.writeString(source, """
                public class LocalClass {
                    public int value() {
                        return 42;
                    }
                }
                """, StandardCharsets.UTF_8);
        Path javac = Path.of(System.getProperty("java.home"), "bin", "javac");
        Process compile = new ProcessBuilder(
                javac.toString(), "-g", "-d", classes.toString(), source.toString())
                .redirectErrorStream(true)
                .start();
        assertTrue(compile.waitFor(15, TimeUnit.SECONDS));
        assertEquals(0, compile.exitValue(),
                new String(compile.getInputStream().readAllBytes(), StandardCharsets.UTF_8));

        Path classFile = classes.resolve("LocalClass.class");
        String classUri = JarSourceResolver.toClassUri(classFile);
        JarSourceResolver resolver = new JarSourceResolver(new WorkspaceIndex());
        var resolved = resolver.resolve(classUri);

        assertTrue(resolved.isDecompiled());
        assertEquals("vineflower", resolved.getSourceOrigin());
        assertTrue(resolved.getContent().contains("class LocalClass"));
        assertTrue(resolved.getContent().contains("return 42"));
    }

    @Test
    void dapDebugConsoleEvaluateCompletionsConditionalAndLogpoint(@TempDir Path tmp) throws Exception {
        Path sourceRoot = tmp.resolve("src");
        Path packageDir = sourceRoot.resolve("demo");
        Path classes = tmp.resolve("classes");
        Files.createDirectories(packageDir);
        Files.createDirectories(classes);
        Path source = packageDir.resolve("EvalApp.java");
        Files.writeString(source, """
                package demo;

                import java.util.Arrays;
                import java.util.List;

                public class EvalApp {
                    private static final int STATIC_BASE = 10;
                    private int instanceFactor = 3;

                    private int multiply(int x) {
                        return x * instanceFactor;
                    }

                    public void run() {
                        int marker = 41;
                        String label = "hello";
                        int[] nums = new int[]{2, 4, 6};
                        List<String> items = Arrays.asList("a", "b");
                        int sum = 0;
                        for (int i = 0; i < 5; i++) {
                            sum += i;
                            marker = marker + 1;
                        }
                        System.out.println(label + ":" + marker + ":" + sum + ":" + nums.length + ":" + items.size());
                    }

                    public static void main(String[] args) {
                        new EvalApp().run();
                    }
                }
                """, StandardCharsets.UTF_8);

        Path javac = Path.of(System.getProperty("java.home"), "bin", "javac");
        Process compile = new ProcessBuilder(
                javac.toString(), "-g", "-d", classes.toString(), source.toString())
                .redirectErrorStream(true)
                .start();
        assertTrue(compile.waitFor(15, TimeUnit.SECONDS));
        assertEquals(0, compile.exitValue(),
                new String(compile.getInputStream().readAllBytes(), StandardCharsets.UTF_8));

        WorkspaceIndex workspaceIndex = new WorkspaceIndex();
        ModuleInfo module = new ModuleInfo("sample", tmp.toString());
        module.setSourceRoots(List.of(sourceRoot.toString()));
        module.setClasspath(List.of(classes.toString()));
        module.setOutputDir(classes.toString());
        WorkspaceContext workspace = new WorkspaceContext("sample", tmp.toString(), "unmanaged");
        workspace.setModules(List.of(module));
        workspaceIndex.updateWorkspace(workspace);

        GlobalClassIndex globalClassIndex = new GlobalClassIndex();
        JarSourceResolver jarSourceResolver = new JarSourceResolver(workspaceIndex);
        JavaCompilerEngine compilerEngine =
                new JavaCompilerEngine(workspaceIndex, jarSourceResolver, globalClassIndex);
        KbJavaDebugServer debugServer =
                new KbJavaDebugServer(workspaceIndex, globalClassIndex, jarSourceResolver, compilerEngine);
        int port = debugServer.startDebugSession();

        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(15_000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));

            int seq = 1;
            JsonObject initialize = new JsonObject();
            initialize.addProperty("clientID", "kb-java-test");
            initialize.addProperty("adapterID", "kb-java");
            initialize.addProperty("pathFormat", "path");
            initialize.addProperty("linesStartAt1", true);
            initialize.addProperty("columnsStartAt1", true);
            initialize.addProperty("supportsRunInTerminalRequest", false);
            sendDap(writer, seq, "initialize", initialize);
            assertTrue(readDap(reader, "response", seq++).get("success").getAsBoolean());

            JsonObject launch = new JsonObject();
            launch.addProperty("type", "kb-java");
            launch.addProperty("name", "Eval test");
            launch.addProperty("request", "launch");
            launch.addProperty("mainClass", "demo.EvalApp");
            launch.addProperty("cwd", tmp.toString());
            launch.addProperty("args", "");
            launch.addProperty("vmArgs", "-Dfile.encoding=UTF-8");
            launch.addProperty("console", "internalConsole");
            JsonArray classPaths = new JsonArray();
            classPaths.add(classes.toString());
            launch.add("classPaths", classPaths);
            JsonArray sourcePaths = new JsonArray();
            sourcePaths.add(sourceRoot.toString());
            launch.add("sourcePaths", sourcePaths);
            sendDap(writer, seq, "launch", launch);
            assertTrue(readDap(reader, "response", seq++).get("success").getAsBoolean());

            // Line 21: `sum += i;` -> logpoint; Line 22: `marker = marker + 1;` -> conditional breakpoint `i == 3`
            JsonObject breakpointSource = new JsonObject();
            breakpointSource.addProperty("name", source.getFileName().toString());
            breakpointSource.addProperty("path", source.toString());
            breakpointSource.addProperty("sourceReference", 0);

            JsonObject logBp = new JsonObject();
            logBp.addProperty("line", 21);
            logBp.addProperty("logMessage", "LOOP_LOG i={i} sum={sum}");

            JsonObject condBp = new JsonObject();
            condBp.addProperty("line", 22);
            condBp.addProperty("condition", "i == 3");

            JsonArray breakpoints = new JsonArray();
            breakpoints.add(logBp);
            breakpoints.add(condBp);
            JsonObject setBreakpoints = new JsonObject();
            setBreakpoints.add("source", breakpointSource);
            setBreakpoints.add("breakpoints", breakpoints);
            setBreakpoints.addProperty("sourceModified", false);
            sendDap(writer, seq, "setBreakpoints", setBreakpoints);
            JsonObject setBpResp = readDap(reader, "response", seq++);
            assertTrue(setBpResp.get("success").getAsBoolean(), setBpResp.toString());

            sendDap(writer, seq++, "configurationDone", new JsonObject());

            // Collect console output events (logpoints) until conditional breakpoint stops at i == 3
            StringBuilder consoleLogs = new StringBuilder();
            JsonObject stopped = readDapUntilStopped(reader, consoleLogs);
            assertEquals("breakpoint", stopped.getAsJsonObject("body").get("reason").getAsString());
            assertTrue(consoleLogs.toString().contains("LOOP_LOG i=0 sum=0"), "Missing logpoint i=0: " + consoleLogs);
            assertTrue(consoleLogs.toString().contains("LOOP_LOG i=3 sum=3"), "Missing logpoint i=3: " + consoleLogs);

            // Fetch top stack frame id
            sendDap(writer, seq, "threads", new JsonObject());
            JsonObject threadsResp = readDap(reader, "response", seq++);
            long threadId = threadsResp.getAsJsonObject("body")
                    .getAsJsonArray("threads").get(0).getAsJsonObject().get("id").getAsLong();

            JsonObject stackTrace = new JsonObject();
            stackTrace.addProperty("threadId", threadId);
            stackTrace.addProperty("startFrame", 0);
            stackTrace.addProperty("levels", 1);
            sendDap(writer, seq, "stackTrace", stackTrace);
            JsonObject stackResp = readDap(reader, "response", seq++);
            JsonObject topFrame = stackResp.getAsJsonObject("body")
                    .getAsJsonArray("stackFrames").get(0).getAsJsonObject();
            assertEquals(22, topFrame.get("line").getAsInt());
            int frameId = topFrame.get("id").getAsInt();

            // 1. Evaluate locals, fields, arithmetic, string ops, method calls, arrays, static calls, new object, assignment
            assertEquals("3", evalInFrame(writer, reader, seq++, frameId, "i"));
            assertEquals("6", evalInFrame(writer, reader, seq++, frameId, "sum"));
            assertEquals("54", evalInFrame(writer, reader, seq++, frameId, "marker + STATIC_BASE"));
            assertEquals("9", evalInFrame(writer, reader, seq++, frameId, "this.multiply(i)"));
            assertEquals("3", evalInFrame(writer, reader, seq++, frameId, "nums.length"));
            assertEquals("4", evalInFrame(writer, reader, seq++, frameId, "nums[1]"));
            assertEquals("2", evalInFrame(writer, reader, seq++, frameId, "items.size()"));
            assertEquals("\"HELLO\"", evalInFrame(writer, reader, seq++, frameId, "label.toUpperCase()"));
            // Regression: local variable access AFTER a method invocation (which invalidates prior JDI StackFrame)
            assertEquals("\"HELLO:44\"", evalInFrame(writer, reader, seq++, frameId, "label.toUpperCase() + \":\" + marker"));
            assertEquals("46", evalInFrame(writer, reader, seq++, frameId, "items.size() + marker"));
            // Regression: array creation with short reference type name and primitive type
            assertEquals("2", evalInFrame(writer, reader, seq++, frameId, "new String[2].length"));
            assertEquals("\"y\"", evalInFrame(writer, reader, seq++, frameId, "new String[]{\"x\", \"y\"}[1]"));
            assertEquals("8", evalInFrame(writer, reader, seq++, frameId, "new int[]{7, 8}[1]"));
            assertEquals("44", evalInFrame(writer, reader, seq++, frameId, "Math.max(marker, 10)"));
            assertEquals("true", evalInFrame(writer, reader, seq++, frameId, "label instanceof String"));
            assertEquals("\"hi!\"", evalInFrame(writer, reader, seq++, frameId, "new StringBuilder(\"hi\").append(\"!\").toString()"));
            assertEquals("100", evalInFrame(writer, reader, seq++, frameId, "marker = 100"));
            assertEquals("100", evalInFrame(writer, reader, seq++, frameId, "marker"));
            // Audit regressions: nested class static access, array cast/instanceof/class literals, trailing comment, bad-type assign
            assertEquals("\"RUNNABLE\"", evalInFrame(writer, reader, seq++, frameId, "Thread.State.RUNNABLE.name()"));
            assertEquals("true", evalInFrame(writer, reader, seq++, frameId, "nums instanceof int[]"));
            assertEquals("6", evalInFrame(writer, reader, seq++, frameId, "((int[]) nums)[2]"));
            assertEquals("\"String[]\"", evalInFrame(writer, reader, seq++, frameId, "String[].class.getSimpleName()"));
            assertEquals("\"int\"", evalInFrame(writer, reader, seq++, frameId, "int.class.getName()"));
            assertEquals("101", evalInFrame(writer, reader, seq++, frameId, "marker + 1 // trailing comment"));
            JsonObject badAssign = new JsonObject();
            badAssign.addProperty("expression", "marker = \"not-an-int\"");
            badAssign.addProperty("frameId", frameId);
            badAssign.addProperty("context", "repl");
            sendDap(writer, seq, "evaluate", badAssign);
            JsonObject badAssignResp = readDap(reader, "response", seq++);
            assertFalse(badAssignResp.get("success").getAsBoolean(),
                    "Assigning String to int local must fail with type error: " + badAssignResp);
            assertTrue(badAssignResp.toString().contains("ClassCastException")
                            || badAssignResp.toString().contains("Cannot convert"),
                    "Expected ClassCastException, not unresolved symbol: " + badAssignResp);

            // 2. Debug Console completions: verify exact label, text, and type fields
            JsonObject topComp = new JsonObject();
            topComp.addProperty("frameId", frameId);
            topComp.addProperty("text", "mar");
            topComp.addProperty("line", 1);
            topComp.addProperty("column", 4);
            sendDap(writer, seq, "completions", topComp);
            JsonObject topCompResp = readDap(reader, "response", seq++);
            assertTrue(topCompResp.get("success").getAsBoolean(), topCompResp.toString());
            JsonArray topTargets = topCompResp.getAsJsonObject("body").getAsJsonArray("targets");
            boolean foundMarkerItem = false;
            for (var el : topTargets) {
                JsonObject item = el.getAsJsonObject();
                if ("marker".equals(item.get("label").getAsString())) {
                    assertEquals("marker", item.get("text").getAsString());
                    assertEquals("variable", item.get("type").getAsString());
                    foundMarkerItem = true;
                }
            }
            assertTrue(foundMarkerItem, "Expected 'marker' completion with text='marker' and type='variable', got: " + topTargets);

            JsonObject memberComp = new JsonObject();
            memberComp.addProperty("frameId", frameId);
            memberComp.addProperty("text", "label.toUp");
            memberComp.addProperty("line", 1);
            memberComp.addProperty("column", 11);
            sendDap(writer, seq, "completions", memberComp);
            JsonObject memberCompResp = readDap(reader, "response", seq++);
            assertTrue(memberCompResp.get("success").getAsBoolean(), memberCompResp.toString());
            JsonArray memberTargets = memberCompResp.getAsJsonObject("body").getAsJsonArray("targets");
            boolean foundToUpperItem = false;
            for (var el : memberTargets) {
                JsonObject item = el.getAsJsonObject();
                if ("toUpperCase()".equals(item.get("label").getAsString())) {
                    assertEquals("toUpperCase()", item.get("text").getAsString());
                    assertEquals("method", item.get("type").getAsString());
                    foundToUpperItem = true;
                }
            }
            assertTrue(foundToUpperItem, "Expected 'toUpperCase()' completion with text='toUpperCase()' and type='method', got: " + memberTargets);

            JsonObject disconnect = new JsonObject();
            disconnect.addProperty("terminateDebuggee", true);
            sendDap(writer, seq, "disconnect", disconnect);
            assertTrue(readDap(reader, "response", seq).get("success").getAsBoolean());
        }
    }

    private static String evalInFrame(
            BufferedWriter writer,
            BufferedReader reader,
            int seq,
            int frameId,
            String expression
    ) throws Exception {
        JsonObject args = new JsonObject();
        args.addProperty("expression", expression);
        args.addProperty("frameId", frameId);
        args.addProperty("context", "repl");
        sendDap(writer, seq, "evaluate", args);
        JsonObject resp = readDap(reader, "response", seq);
        assertTrue(resp.get("success").getAsBoolean(),
                "Evaluate failed for '" + expression + "': " + resp);
        return resp.getAsJsonObject("body").get("result").getAsString();
    }

    private static JsonObject readDapUntilStopped(BufferedReader reader, StringBuilder consoleLogs) throws Exception {
        while (true) {
            int contentLength = -1;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                if (line.startsWith("Content-Length:")) {
                    contentLength = Integer.parseInt(line.substring("Content-Length:".length()).trim());
                }
            }
            assertTrue(contentLength >= 0, "Missing DAP Content-Length header");
            char[] body = new char[contentLength];
            int offset = 0;
            while (offset < contentLength) {
                int read = reader.read(body, offset, contentLength - offset);
                assertTrue(read > 0, "Unexpected end of DAP message");
                offset += read;
            }
            JsonObject message = JsonParser.parseString(new String(body)).getAsJsonObject();
            if ("event".equals(message.get("type").getAsString())) {
                String evt = message.get("event").getAsString();
                if ("output".equals(evt) && message.has("body")) {
                    JsonObject b = message.getAsJsonObject("body");
                    if (b.has("output")) {
                        consoleLogs.append(b.get("output").getAsString());
                    }
                } else if ("stopped".equals(evt)) {
                    return message;
                }
            }
        }
    }

    @Test
    void hotCodeReplaceRedefinesMethodBodyRejectsSchemaChangeAndRetainsBaseline(@TempDir Path tmp) throws Exception {
        Path srcRoot = Files.createDirectories(tmp.resolve("src/main/java"));
        Path demoPkg = Files.createDirectories(srcRoot.resolve("demo"));
        Path outDir = Files.createDirectories(tmp.resolve("target/classes"));

        Path workerFile = demoPkg.resolve("Worker.java");
        Path mainFile = demoPkg.resolve("HotMain.java");
        String workerV1 = """
                package demo;
                public class Worker {
                    public static String message() {
                        return "V1";
                    }
                }
                """;
        String mainSrc = """
                package demo;
                public class HotMain {
                    public static void main(String[] args) {
                        String first = Worker.message();
                        System.out.println("FIRST=" + first); // BREAK_HERE
                        String second = Worker.message();
                        System.out.println("SECOND=" + second);
                    }
                }
                """;
        Files.writeString(workerFile, workerV1, StandardCharsets.UTF_8);
        Files.writeString(mainFile, mainSrc, StandardCharsets.UTF_8);

        javax.tools.JavaCompiler javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);
        assertEquals(0, javac.run(null, null, null, "-g", "-d", outDir.toString(),
                workerFile.toString(), mainFile.toString()));

        WorkspaceIndex workspaceIndex = new WorkspaceIndex();
        WorkspaceContext ws = new WorkspaceContext(tmp.toString(), tmp.toString(), "maven");
        ws.setTargetJavaVersion(String.valueOf(Runtime.version().feature()));
        ModuleInfo mod = new ModuleInfo("hcr-app", tmp.toString());
        mod.setSourceRoots(List.of(srcRoot.toString()));
        mod.setOutputDir(outDir.toString());
        ws.setModules(List.of(mod));
        workspaceIndex.updateWorkspace(ws);

        GlobalClassIndex globalIndex = new GlobalClassIndex();
        JarSourceResolver jarResolver = new JarSourceResolver(workspaceIndex);
        JavaCompilerEngine compilerEngine = new JavaCompilerEngine(workspaceIndex, jarResolver, globalIndex);
        KbJavaDebugServer debugServer = new KbJavaDebugServer(workspaceIndex, globalIndex, jarResolver, compilerEngine);

        int port = debugServer.startDebugSession();
        StringBuilder consoleLogs = new StringBuilder();
        try (Socket socket = new Socket("127.0.0.1", port);
             BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
            socket.setSoTimeout(20_000);
            int seq = 1;

            JsonObject initArgs = new JsonObject();
            initArgs.addProperty("adapterID", "java");
            initArgs.addProperty("linesStartAt1", true);
            initArgs.addProperty("columnsStartAt1", true);
            sendDap(writer, seq, "initialize", initArgs);
            assertTrue(readDap(reader, "response", seq++).get("success").getAsBoolean());

            JsonObject launchArgs = new JsonObject();
            launchArgs.addProperty("mainClass", "demo.HotMain");
            launchArgs.addProperty("projectName", "hcr-app");
            launchArgs.addProperty("cwd", tmp.toString());
            launchArgs.addProperty("console", "internalConsole");
            JsonArray cp = new JsonArray();
            cp.add(outDir.toString());
            launchArgs.add("classPaths", cp);
            sendDap(writer, seq, "launch", launchArgs);
            assertTrue(readDap(reader, "response", seq++).get("success").getAsBoolean());

            int bpLine = findLineContaining(mainSrc, "BREAK_HERE") + 1;
            JsonObject bpArgs = new JsonObject();
            JsonObject sourceObj = new JsonObject();
            sourceObj.addProperty("path", mainFile.toAbsolutePath().normalize().toString());
            bpArgs.add("source", sourceObj);
            JsonArray bps = new JsonArray();
            JsonObject bp = new JsonObject();
            bp.addProperty("line", bpLine);
            bps.add(bp);
            bpArgs.add("breakpoints", bps);
            sendDap(writer, seq, "setBreakpoints", bpArgs);
            assertTrue(readDap(reader, "response", seq++).get("success").getAsBoolean());

            sendDap(writer, seq, "configurationDone", new JsonObject());
            assertTrue(readDap(reader, "response", seq++).get("success").getAsBoolean());

            JsonObject stopped = readDapUntilStopped(reader, consoleLogs);
            long threadId = stopped.getAsJsonObject("body").get("threadId").getAsLong();

            // 1. Modify Worker.message() body V1 -> V2, compile incrementally, and redefineClasses
            Path workerClass = outDir.resolve("demo/Worker.class");
            long prevClassTime = Files.getLastModifiedTime(workerClass).toMillis();
            Files.writeString(workerFile, """
                    package demo;
                    public class Worker {
                        public static String message() {
                            return "V2";
                        }
                    }
                    """, StandardCharsets.UTF_8);
            Files.setLastModifiedTime(workerFile, java.nio.file.attribute.FileTime.fromMillis(prevClassTime + 5_000));

            JavaCompilerEngine.CompileWorkspaceResult compV2 = compilerEngine.compileWorkspaceIncremental(tmp.toString(), true);
            assertTrue(compV2.success(), "Incremental compile V2 must succeed: " + compV2.errors());
            assertTrue(compV2.updatedClassFiles().stream().anyMatch(p -> p.endsWith("Worker.class")),
                    "Expected updatedClassFiles to include Worker.class, got: " + compV2.updatedClassFiles());

            sendDap(writer, seq, "redefineClasses", new JsonObject());
            JsonObject redefV2 = readDap(reader, "response", seq++);
            assertTrue(redefV2.get("success").getAsBoolean());
            JsonObject bodyV2 = redefV2.getAsJsonObject("body");
            assertFalse(bodyV2.has("errorMessage") && !bodyV2.get("errorMessage").isJsonNull(),
                    "Expected no HCR error for method-body change, got: " + bodyV2);
            assertTrue(bodyV2.getAsJsonArray("changedClasses").toString().contains("demo.Worker"),
                    "Expected demo.Worker in changedClasses, got: " + bodyV2);

            // 2. Add a brand-new unloaded class -> redefineClasses succeeds cleanly without errors
            Path extraFile = demoPkg.resolve("ExtraUnloaded.java");
            Files.writeString(extraFile, """
                    package demo;
                    public class ExtraUnloaded {
                        public static int num() { return 7; }
                    }
                    """, StandardCharsets.UTF_8);
            JavaCompilerEngine.CompileWorkspaceResult compExtra = compilerEngine.compileWorkspaceIncremental(tmp.toString(), true);
            assertTrue(compExtra.success(), "Incremental compile for ExtraUnloaded must succeed: " + compExtra.errors());

            sendDap(writer, seq, "redefineClasses", new JsonObject());
            JsonObject redefExtra = readDap(reader, "response", seq++);
            JsonObject bodyExtra = redefExtra.getAsJsonObject("body");
            assertFalse(bodyExtra.has("errorMessage") && !bodyExtra.get("errorMessage").isJsonNull(),
                    "Unloaded class must not trigger HCR error, got: " + bodyExtra);
            assertEquals(0, bodyExtra.getAsJsonArray("changedClasses").size());

            // 3. Structural schema change (add field) -> rejected with clear errorMessage & baseline preserved
            long v2ClassTime = Files.getLastModifiedTime(workerClass).toMillis();
            Files.writeString(workerFile, """
                    package demo;
                    public class Worker {
                        public int addedField = 123;
                        public static String message() {
                            return "V_BAD";
                        }
                    }
                    """, StandardCharsets.UTF_8);
            Files.setLastModifiedTime(workerFile, java.nio.file.attribute.FileTime.fromMillis(v2ClassTime + 5_000));
            assertTrue(compilerEngine.compileWorkspaceIncremental(tmp.toString(), true).success());

            sendDap(writer, seq, "redefineClasses", new JsonObject());
            JsonObject redefBad = readDap(reader, "response", seq++);
            JsonObject bodyBad = redefBad.getAsJsonObject("body");
            assertTrue(bodyBad.has("errorMessage") && !bodyBad.get("errorMessage").isJsonNull()
                            && !bodyBad.get("errorMessage").getAsString().isBlank(),
                    "Expected clear errorMessage for schema change, got: " + bodyBad);

            // 4. Revert schema change & update body to V3 -> succeeds because baseline was NOT advanced on failure
            long badClassTime = Files.getLastModifiedTime(workerClass).toMillis();
            Files.writeString(workerFile, """
                    package demo;
                    public class Worker {
                        public static String message() {
                            return "V3";
                        }
                    }
                    """, StandardCharsets.UTF_8);
            Files.setLastModifiedTime(workerFile, java.nio.file.attribute.FileTime.fromMillis(badClassTime + 5_000));
            assertTrue(compilerEngine.compileWorkspaceIncremental(tmp.toString(), true).success());

            sendDap(writer, seq, "redefineClasses", new JsonObject());
            JsonObject redefV3 = readDap(reader, "response", seq++);
            JsonObject bodyV3 = redefV3.getAsJsonObject("body");
            assertFalse(bodyV3.has("errorMessage") && !bodyV3.get("errorMessage").isJsonNull(),
                    "Expected V3 method-body HCR to succeed after reverting schema change, got: " + bodyV3);
            assertTrue(bodyV3.getAsJsonArray("changedClasses").toString().contains("demo.Worker"));

            // 5. Resume program and verify live stdout now prints SECOND=V3 (initial was FIRST=V1)
            JsonObject contArgs = new JsonObject();
            contArgs.addProperty("threadId", threadId);
            sendDap(writer, seq, "continue", contArgs);
            assertTrue(readDap(reader, "response", seq++).get("success").getAsBoolean());

            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && !consoleLogs.toString().contains("SECOND=V3")) {
                int contentLength = -1;
                String line;
                while ((line = reader.readLine()) != null && !line.isEmpty()) {
                    if (line.startsWith("Content-Length:")) {
                        contentLength = Integer.parseInt(line.substring("Content-Length:".length()).trim());
                    }
                }
                if (contentLength < 0) break;
                char[] buf = new char[contentLength];
                int off = 0;
                while (off < contentLength) {
                    int r = reader.read(buf, off, contentLength - off);
                    if (r <= 0) break;
                    off += r;
                }
                JsonObject msg = JsonParser.parseString(new String(buf, 0, off)).getAsJsonObject();
                if ("event".equals(msg.get("type").getAsString())) {
                    String evt = msg.get("event").getAsString();
                    if ("output".equals(evt) && msg.has("body") && msg.getAsJsonObject("body").has("output")) {
                        consoleLogs.append(msg.getAsJsonObject("body").get("output").getAsString());
                    } else if ("terminated".equals(evt)) {
                        break;
                    }
                }
            }
            assertTrue(consoleLogs.toString().contains("FIRST=V1"), "Expected FIRST=V1 in logs: " + consoleLogs);
            assertTrue(consoleLogs.toString().contains("SECOND=V3"),
                    "Expected live hot-reloaded SECOND=V3 in logs, got: " + consoleLogs);

            sendDap(writer, seq, "disconnect", new JsonObject());
        }
    }

    private static void createJar(Path classes, Path jar) throws Exception {
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar));
             Stream<Path> paths = Files.walk(classes)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                String entryName = classes.relativize(path).toString().replace('\\', '/');
                output.putNextEntry(new JarEntry(entryName));
                Files.copy(path, output);
                output.closeEntry();
            }
        }
    }

    private static int findLineContaining(String source, String needle) {
        String[] lines = source.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].toUpperCase(java.util.Locale.ROOT).contains(needle)) {
                return i;
            }
        }
        return -1;
    }

    private static void sendDap(BufferedWriter writer, int sequence, String command, JsonObject arguments)
            throws Exception {
        JsonObject request = new JsonObject();
        request.addProperty("seq", sequence);
        request.addProperty("type", "request");
        request.addProperty("command", command);
        request.add("arguments", arguments);
        String body = request.toString();
        writer.write("Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n");
        writer.write(body);
        writer.flush();
    }

    @Test
    void enrichesDapOutputEventsWithStackTraceSourceAndLine() throws Exception {
        java.io.ByteArrayOutputStream sink = new java.io.ByteArrayOutputStream();
        KbJavaDebugServer.StackTraceEnrichingOutputStream out =
                new KbJavaDebugServer.StackTraceEnrichingOutputStream(sink, (fqn, fileName) -> {
                    if ("demo.App".equals(fqn) && "App.java".equals(fileName)) {
                        return new KbJavaDebugServer.ResolvedStackSource("App.java", "/work/src/demo/App.java");
                    }
                    if ("demo.HelperKt".equals(fqn) && "Helper.kt".equals(fileName)) {
                        return new KbJavaDebugServer.ResolvedStackSource("Helper.kt", "/work/src/demo/Helper.kt");
                    }
                    return null;
                });

        JsonObject body = new JsonObject();
        body.addProperty("category", "stderr");
        body.addProperty("output",
                "java.lang.IllegalStateException: boom\n"
                        + "\tat demo.App.run(App.java:42)\n"
                        + "\tat app/demo.HelperKt.compute(Helper.kt:18)\n"
                        + "\tat java.base/java.lang.Thread.run(Thread.java:1583)\n");
        JsonObject event = new JsonObject();
        event.addProperty("seq", 7);
        event.addProperty("type", "event");
        event.addProperty("event", "output");
        event.add("body", body);

        byte[] payload = event.toString().getBytes(StandardCharsets.UTF_8);
        byte[] header = ("Content-Length: " + payload.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        out.write(header);
        out.write(payload);
        out.flush();

        BufferedReader reader = new BufferedReader(new InputStreamReader(
                new java.io.ByteArrayInputStream(sink.toByteArray()), StandardCharsets.UTF_8));
        JsonObject line1 = readDap(reader, "event", -1, "output");
        assertFalse(line1.getAsJsonObject("body").has("source"));

        JsonObject line2 = readDap(reader, "event", -1, "output");
        JsonObject body2 = line2.getAsJsonObject("body");
        assertEquals(42, body2.get("line").getAsInt());
        assertEquals("/work/src/demo/App.java", body2.getAsJsonObject("source").get("path").getAsString());

        JsonObject line3 = readDap(reader, "event", -1, "output");
        JsonObject body3 = line3.getAsJsonObject("body");
        assertEquals(18, body3.get("line").getAsInt());
        assertEquals("/work/src/demo/Helper.kt", body3.getAsJsonObject("source").get("path").getAsString());

        JsonObject line4 = readDap(reader, "event", -1, "output");
        assertFalse(line4.getAsJsonObject("body").has("source"));
    }

    @Test
    void resolvesTypeSourceUriForJavaKotlinAndAbbreviatedPackages(@TempDir Path tmp) throws Exception {
        Path srcMain = tmp.resolve("src/main/java");
        Path ktMain = tmp.resolve("src/main/kotlin");
        Path javaFile = srcMain.resolve("com/example/service/OrderService.java");
        Path ktFile = ktMain.resolve("com/example/service/OrderHelper.kt");
        Files.createDirectories(javaFile.getParent());
        Files.createDirectories(ktFile.getParent());
        Files.writeString(javaFile, "package com.example.service;\npublic class OrderService {}\n");
        Files.writeString(ktFile, "package com.example.service\nfun helper() = 1\n");

        ModuleInfo mod = new ModuleInfo("demo", tmp.toString());
        mod.setSourceRoots(List.of(srcMain.toString(), ktMain.toString()));
        WorkspaceContext ws = new WorkspaceContext(tmp.toString(), tmp.toString(), "maven");
        ws.setModules(List.of(mod));

        WorkspaceIndex wsIndex = new WorkspaceIndex();
        wsIndex.updateWorkspace(ws);
        GlobalClassIndex classIndex = new GlobalClassIndex();
        JarSourceResolver jarResolver = new JarSourceResolver(wsIndex);
        KbJavaDebugServer server = new KbJavaDebugServer(wsIndex, classIndex, jarResolver, null);

        assertEquals(javaFile.toAbsolutePath().normalize().toUri().toString(),
                server.resolveTypeSourceUri("com.example.service.OrderService$Inner", "OrderService.java"));
        assertEquals(ktFile.toAbsolutePath().normalize().toUri().toString(),
                server.resolveTypeSourceUri("com.example.service.OrderHelperKt", null));
        assertEquals(javaFile.toAbsolutePath().normalize().toUri().toString(),
                server.resolveTypeSourceUri("c.e.s.OrderService", null));
        assertTrue(KbJavaDebugServer.matchesAbbreviatedPackage("org.springframework.boot", "o.s.boot"));
        assertFalse(KbJavaDebugServer.matchesAbbreviatedPackage("org.springframework.boot", "o.x.boot"));
    }

    @Test
    void resolvesRuntimeClasspathClassUsingJarFileNameHintAndPassesHintInDapOutput(@TempDir Path tmp) throws Exception {
        Path runtimeJar = tmp.resolve("netty-common-4.1.123.Final.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(runtimeJar))) {
            jos.putNextEntry(new JarEntry("io/netty/util/internal/ThreadExecutorMap.class"));
            jos.write(new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
            jos.closeEntry();
        }

        ModuleInfo mod = new ModuleInfo("demo", tmp.toString());
        mod.setRuntimeClasspath(List.of(runtimeJar.toString()));
        WorkspaceContext ws = new WorkspaceContext(tmp.toString(), tmp.toString(), "maven");
        ws.setModules(List.of(mod));

        WorkspaceIndex wsIndex = new WorkspaceIndex();
        wsIndex.updateWorkspace(ws);
        GlobalClassIndex classIndex = new GlobalClassIndex();
        JarSourceResolver jarResolver = new JarSourceResolver(wsIndex);
        KbJavaDebugServer server = new KbJavaDebugServer(wsIndex, classIndex, jarResolver, null);

        String expectedUri = JarSourceResolver.toJarUri(runtimeJar, "io/netty/util/internal/ThreadExecutorMap.class");
        assertEquals(expectedUri, server.resolveTypeSourceUri(
                "io.netty.util.internal.ThreadExecutorMap$2",
                "ThreadExecutorMap.java",
                "netty-common-4.1.123.Final.jar"
        ));
        // Wrong JAR name must not falsely match
        assertNull(server.resolveTypeSourceUri(
                "io.netty.util.internal.ThreadExecutorMap$2",
                "ThreadExecutorMap.java",
                "other-1.0.0.jar"
        ));

        java.io.ByteArrayOutputStream sink = new java.io.ByteArrayOutputStream();
        KbJavaDebugServer.StackTraceEnrichingOutputStream out =
                new KbJavaDebugServer.StackTraceEnrichingOutputStream(sink, new KbJavaDebugServer.StackSourceResolver() {
                    @Override
                    public KbJavaDebugServer.ResolvedStackSource resolve(String fqn, String fileName) {
                        return null;
                    }

                    @Override
                    public KbJavaDebugServer.ResolvedStackSource resolve(String fqn, String fileName, String jarFileName) {
                        String uri = server.resolveTypeSourceUri(fqn, fileName, jarFileName);
                        return uri != null ? new KbJavaDebugServer.ResolvedStackSource(fileName, uri) : null;
                    }
                });

        JsonObject body = new JsonObject();
        body.addProperty("category", "stderr");
        body.addProperty("output",
                "        at io.netty.util.internal.ThreadExecutorMap$2.run(ThreadExecutorMap.java:74) ~[netty-common-4.1.123.Final.jar:4.1.123.Final]\n");
        JsonObject event = new JsonObject();
        event.addProperty("seq", 9);
        event.addProperty("type", "event");
        event.addProperty("event", "output");
        event.add("body", body);

        byte[] payload = event.toString().getBytes(StandardCharsets.UTF_8);
        byte[] header = ("Content-Length: " + payload.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        out.write(header);
        out.write(payload);
        out.flush();

        BufferedReader reader = new BufferedReader(new InputStreamReader(
                new java.io.ByteArrayInputStream(sink.toByteArray()), StandardCharsets.UTF_8));
        JsonObject enriched = readDap(reader, "event", -1, "output");
        JsonObject enrichedBody = enriched.getAsJsonObject("body");
        assertEquals(74, enrichedBody.get("line").getAsInt());
        assertEquals(expectedUri, enrichedBody.getAsJsonObject("source").get("path").getAsString());
    }

    @Test
    void disconnectClosesSingleSessionSocketCleanly() throws Exception {
        WorkspaceIndex workspaceIndex = new WorkspaceIndex();
        GlobalClassIndex globalClassIndex = new GlobalClassIndex();
        JarSourceResolver jarSourceResolver = new JarSourceResolver(workspaceIndex);
        JavaCompilerEngine compilerEngine =
                new JavaCompilerEngine(workspaceIndex, jarSourceResolver, globalClassIndex);
        KbJavaDebugServer server =
                new KbJavaDebugServer(workspaceIndex, globalClassIndex, jarSourceResolver, compilerEngine);
        int port = server.startDebugSession();
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));

            sendDap(writer, 1, "initialize", new JsonObject());
            JsonObject initResp = readDap(reader, "response", 1);
            assertTrue(initResp.get("success").getAsBoolean(), initResp.toString());

            JsonObject disconnectArgs = new JsonObject();
            disconnectArgs.addProperty("terminateDebuggee", false);
            sendDap(writer, 2, "disconnect", disconnectArgs);
            JsonObject disconnectResp = readDap(reader, "response", 2);
            assertTrue(disconnectResp.get("success").getAsBoolean(), disconnectResp.toString());

            // Single-session DAP server must close the socket right after flushing disconnect response.
            assertEquals(-1, reader.read(), "Expected clean EOF after disconnect response");
        }
    }

    private static JsonObject readDap(BufferedReader reader, String type, int requestSequence)
            throws Exception {
        return readDap(reader, type, requestSequence, null);
    }

    private static JsonObject readDap(
            BufferedReader reader,
            String type,
            int requestSequence,
            String event
    ) throws Exception {
        while (true) {
            int contentLength = -1;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                if (line.startsWith("Content-Length:")) {
                    contentLength = Integer.parseInt(line.substring("Content-Length:".length()).trim());
                }
            }
            assertTrue(contentLength >= 0, "Missing DAP Content-Length header");
            char[] body = new char[contentLength];
            int offset = 0;
            while (offset < contentLength) {
                int read = reader.read(body, offset, contentLength - offset);
                assertTrue(read > 0, "Unexpected end of DAP message");
                offset += read;
            }
            JsonObject message = JsonParser.parseString(new String(body)).getAsJsonObject();
            if (!type.equals(message.get("type").getAsString())) {
                continue;
            }
            if ("response".equals(type) && message.get("request_seq").getAsInt() != requestSequence) {
                continue;
            }
            if (event != null && !event.equals(message.get("event").getAsString())) {
                continue;
            }
            return message;
        }
    }
}
