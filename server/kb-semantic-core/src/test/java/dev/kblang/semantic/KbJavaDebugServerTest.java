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
        Path jdk8Home = Path.of("/home/kitasaitamablues/jdk/java-se-8u44-ri");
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
