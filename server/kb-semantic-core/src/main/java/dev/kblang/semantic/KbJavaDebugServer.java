package dev.kblang.semantic;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.microsoft.java.debug.core.JavaBreakpointLocation;
import com.microsoft.java.debug.core.DebugSettings;
import com.microsoft.java.debug.core.adapter.HotCodeReplaceEvent;
import com.microsoft.java.debug.core.adapter.ICompletionsProvider;
import com.microsoft.java.debug.core.adapter.IEvaluationProvider;
import com.microsoft.java.debug.core.adapter.IHotCodeReplaceProvider;
import com.microsoft.java.debug.core.adapter.IProviderContext;
import com.microsoft.java.debug.core.adapter.ISourceLookUpProvider;
import com.microsoft.java.debug.core.adapter.IVirtualMachineManagerProvider;
import com.microsoft.java.debug.core.adapter.ProtocolServer;
import com.microsoft.java.debug.core.adapter.ProviderContext;
import com.microsoft.java.debug.core.protocol.Types;
import com.sun.jdi.Bootstrap;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.VirtualMachineManager;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.IllegalConnectorArgumentsException;
import com.sun.jdi.connect.LaunchingConnector;
import com.sun.jdi.connect.ListeningConnector;
import com.sun.jdi.connect.Transport;
import com.sun.jdi.connect.VMStartException;
import io.reactivex.Observable;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LineMap;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.jar.JarFile;

/**
 * Hosts Microsoft's official {@code com.microsoft.java.debug.core} DAP {@link ProtocolServer}
 * over a loopback TCP socket for each VS Code debug session, backed by {@link WorkspaceIndex},
 * {@link GlobalClassIndex}, and {@link JarSourceResolver} without requiring {@code redhat.java}.
 */
public final class KbJavaDebugServer {

    private final WorkspaceIndex workspaceIndex;
    private final GlobalClassIndex globalClassIndex;
    private final JarSourceResolver jarSourceResolver;
    private final JavaCompilerEngine compilerEngine;

    public KbJavaDebugServer(
            WorkspaceIndex workspaceIndex,
            GlobalClassIndex globalClassIndex,
            JarSourceResolver jarSourceResolver,
            JavaCompilerEngine compilerEngine
    ) {
        this.workspaceIndex = workspaceIndex;
        this.globalClassIndex = globalClassIndex;
        this.jarSourceResolver = jarSourceResolver;
        this.compilerEngine = compilerEngine;
    }

    /**
     * Starts a single-session loopback DAP server on an ephemeral port and returns the port number.
     */
    public int startDebugSession() throws IOException {
        DebugSettings.getCurrent().debugSupportOnDecompiledSource = DebugSettings.Switch.ON;
        ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        int port = serverSocket.getLocalPort();
        Thread acceptThread = new Thread(() -> {
            try (ServerSocket ss = serverSocket; Socket client = ss.accept()) {
                client.setTcpNoDelay(true);
                IProviderContext context = createProviderContext();
                java.io.OutputStream enrichedOut = new StackTraceEnrichingOutputStream(
                        client.getOutputStream(),
                        new StackSourceResolver() {
                            @Override
                            public ResolvedStackSource resolve(String fqn, String fileName) {
                                return resolveStackTraceSource(fqn, fileName, null);
                            }

                            @Override
                            public ResolvedStackSource resolve(String fqn, String fileName, String jarFileName) {
                                return resolveStackTraceSource(fqn, fileName, jarFileName);
                            }
                        }
                );
                ProtocolServer protocolServer = new ProtocolServer(
                        client.getInputStream(),
                        enrichedOut,
                        context
                ) {
                    @Override
                    protected void dispatchRequest(com.microsoft.java.debug.core.protocol.Messages.Request request) {
                        super.dispatchRequest(request);
                        if ("disconnect".equals(request.command)) {
                            stop();
                            try {
                                enrichedOut.flush();
                            } catch (IOException ignored) {
                                // Peer may already have closed the stream.
                            }
                            try {
                                client.shutdownOutput();
                            } catch (IOException ignored) {
                                // Peer may already have closed the output half.
                            }
                            try {
                                client.shutdownInput();
                            } catch (IOException ignored) {
                                // Peer may already have closed the input half.
                            }
                            try {
                                client.close();
                            } catch (IOException ignored) {
                                // Peer may already have closed the socket.
                            }
                        }
                    }
                };
                protocolServer.run();
            } catch (Exception e) {
                System.err.println("[kb-java-debug] Debug session ended: " + e.getMessage());
            }
        }, "kb-java-dap-" + port);
        acceptThread.setDaemon(true);
        acceptThread.start();
        return port;
    }

    private IProviderContext createProviderContext() {
        ProviderContext context = new ProviderContext();
        context.registerProvider(IVirtualMachineManagerProvider.class, new IVirtualMachineManagerProvider() {
            @Override
            public VirtualMachineManager getVirtualMachineManager() {
                return wrapVirtualMachineManager(Bootstrap.virtualMachineManager(), compilerEngine);
            }
        });
        context.registerProvider(ISourceLookUpProvider.class, new KbSourceLookUpProvider());
        context.registerProvider(IHotCodeReplaceProvider.class, new KbHotCodeReplaceProvider(workspaceIndex));
        KbJdiEvaluationProvider evaluationProvider = new KbJdiEvaluationProvider();
        context.registerProvider(IEvaluationProvider.class, evaluationProvider);
        context.registerProvider(ICompletionsProvider.class, new KbDebugCompletionsProvider(evaluationProvider));
        return context;
    }

    private final class KbSourceLookUpProvider implements ISourceLookUpProvider {

        @Override
        public boolean supportsRealtimeBreakpointVerification() {
            return false;
        }

        @Override
        public String[] getFullyQualifiedName(String uri, int[] lines, int[] columns) {
            if (lines == null || lines.length == 0) {
                return new String[0];
            }
            String source = readSource(uri);
            String[] result = new String[lines.length];
            if (source == null || source.isBlank()) {
                String fallback = guessFqnFromPath(uri);
                java.util.Arrays.fill(result, fallback);
                return result;
            }
            for (int i = 0; i < lines.length; i++) {
                result[i] = resolveEnclosingTypeFqnAtLine(uri, source, lines[i]);
            }
            return result;
        }

        @Override
        public JavaBreakpointLocation[] getBreakpointLocations(String uri, Types.SourceBreakpoint[] sourceBreakpoints) {
            if (sourceBreakpoints == null || sourceBreakpoints.length == 0) {
                return new JavaBreakpointLocation[0];
            }
            int[] lines = new int[sourceBreakpoints.length];
            int[] cols = new int[sourceBreakpoints.length];
            for (int i = 0; i < sourceBreakpoints.length; i++) {
                lines[i] = sourceBreakpoints[i].line;
                cols[i] = sourceBreakpoints[i].column;
            }
            String[] fqns = getFullyQualifiedName(uri, lines, cols);
            JavaBreakpointLocation[] locs = new JavaBreakpointLocation[sourceBreakpoints.length];
            for (int i = 0; i < sourceBreakpoints.length; i++) {
                JavaBreakpointLocation loc = new JavaBreakpointLocation(lines[i], cols[i]);
                loc.setClassName(fqns[i]);
                locs[i] = loc;
            }
            return locs;
        }

        @Override
        public String getSourceFileURI(String fullyQualifiedName, String sourcePath) {
            return resolveTypeSourceUri(fullyQualifiedName, sourcePath);
        }

        @Override
        public String getSourceContents(String uri) {
            return readSource(uri);
        }

        @Override
        public int[] getOriginalLineMappings(String uri) {
            return buildDecompiledLineMappings(uri, true);
        }

        @Override
        public int[] getDecompiledLineMappings(String uri) {
            return buildDecompiledLineMappings(uri, false);
        }

        @Override
        public String getJavaRuntimeVersion(String projectName) {
            // 1. Prefer configured kb.java.javaHome (so JDK 8 target JVMs never receive JDK 19+ `includevirtualthreads=n`)
            Path customHome = compilerEngine != null ? compilerEngine.getConfiguredJavaHome() : null;
            if (customHome != null) {
                String fromHome = detectJavaVersionFromHome(customHome);
                if (fromHome != null) {
                    return fromHome;
                }
            }
            // 2. Prefer matching module targetJavaVersion, then fall back to workspace targetJavaVersion
            for (WorkspaceContext ws : workspaceIndex.getWorkspaces()) {
                if (projectName != null && !projectName.isBlank()) {
                    for (ModuleInfo m : ws.getModules()) {
                        if (projectName.equals(m.getName())
                                && m.getTargetJavaVersion() != null && !m.getTargetJavaVersion().isBlank()) {
                            String ver = m.getTargetJavaVersion().trim();
                            return "8".equals(ver) ? "1.8" : ver;
                        }
                    }
                }
                boolean matches = projectName == null || projectName.isBlank()
                        || ws.getModules().stream().anyMatch(m -> projectName.equals(m.getName()));
                if (matches && ws.getTargetJavaVersion() != null && !ws.getTargetJavaVersion().isBlank()) {
                    String ver = ws.getTargetJavaVersion().trim();
                    return "8".equals(ver) ? "1.8" : ver;
                }
            }
            return System.getProperty("java.version");
        }

        @Override
        public List<MethodInvocation> findMethodInvocations(String uri, int lineNumber) {
            return List.of();
        }
    }

    private static String detectJavaVersionFromHome(Path javaHome) {
        if (Files.isRegularFile(javaHome.resolve("jre/lib/rt.jar"))
                || Files.isRegularFile(javaHome.resolve("lib/rt.jar"))) {
            return "1.8";
        }
        Path releaseFile = javaHome.resolve("release");
        if (Files.isRegularFile(releaseFile)) {
            try {
                for (String line : Files.readAllLines(releaseFile, StandardCharsets.UTF_8)) {
                    String t = line.strip();
                    if (t.startsWith("JAVA_VERSION=")) {
                        String v = t.substring("JAVA_VERSION=".length()).replace("\"", "").trim();
                        if (!v.isEmpty()) {
                            return v;
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    static int parseMajorJavaVersion(String version) {
        if (version == null || version.isBlank()) {
            return -1;
        }
        String v = version.trim();
        if (v.startsWith("1.")) {
            v = v.substring(2);
        }
        int end = 0;
        while (end < v.length() && Character.isDigit(v.charAt(end))) {
            end++;
        }
        if (end == 0) {
            return -1;
        }
        try {
            return Integer.parseInt(v.substring(0, end));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static boolean isLegacyJdkWithoutVirtualThreads(Path javaHome) {
        if (javaHome == null) {
            return false;
        }
        String ver = detectJavaVersionFromHome(javaHome);
        int major = parseMajorJavaVersion(ver);
        return major > 0 && major < 19;
    }

    /**
     * Wraps {@link VirtualMachineManager} so that {@link com.microsoft.java.debug.core.DebugUtility#launch}
     * uses {@link JdkCompatLaunchingConnector}. On JDK 19+, the host JDK's {@code SunCommandLineLauncher}
     * hardcodes {@code includevirtualthreads=n} in {@code -Xrunjdwp}, which causes JDK 8-18 target JVMs
     * to exit immediately with {@code ERROR: JDWP option syntax error}.
     */
    static VirtualMachineManager wrapVirtualMachineManager(
            VirtualMachineManager delegate,
            JavaCompilerEngine compilerEngine
    ) {
        return (VirtualMachineManager) Proxy.newProxyInstance(
                VirtualMachineManager.class.getClassLoader(),
                new Class<?>[]{VirtualMachineManager.class},
                (proxy, method, args) -> {
                    if ("launchingConnectors".equals(method.getName()) && (args == null || args.length == 0)) {
                        List<LaunchingConnector> connectors = delegate.launchingConnectors();
                        if (connectors == null || connectors.isEmpty()) {
                            return connectors;
                        }
                        LaunchingConnector sunLauncher = connectors.get(0);
                        for (LaunchingConnector c : connectors) {
                            if ("com.sun.tools.jdi.SunCommandLineLauncher".equals(c.getClass().getName())) {
                                sunLauncher = c;
                                break;
                            }
                        }
                        return List.of(new JdkCompatLaunchingConnector(delegate, sunLauncher, compilerEngine));
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                }
        );
    }

    static List<String> splitCommandLine(String input) {
        List<String> result = new ArrayList<>();
        if (input == null || input.isBlank()) {
            return result;
        }
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean hasToken = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                } else {
                    current.append(c);
                }
            } else if (inDouble) {
                if (c == '"' ) {
                    inDouble = false;
                } else if (c == '\\' && i + 1 < input.length()) {
                    char next = input.charAt(i + 1);
                    if (next == '"' || next == '\\') {
                        current.append(next);
                        i++;
                    } else {
                        current.append(c);
                    }
                } else {
                    current.append(c);
                }
            } else {
                if (Character.isWhitespace(c)) {
                    if (hasToken) {
                        result.add(current.toString());
                        current.setLength(0);
                        hasToken = false;
                    }
                } else if (c == '\'') {
                    inSingle = true;
                    hasToken = true;
                } else if (c == '"') {
                    inDouble = true;
                    hasToken = true;
                } else {
                    current.append(c);
                    hasToken = true;
                }
            }
        }
        if (hasToken) {
            result.add(current.toString());
        }
        return result;
    }

    private static VirtualMachine wrapVirtualMachineWithProcess(VirtualMachine vm, Process proc) {
        return (VirtualMachine) Proxy.newProxyInstance(
                VirtualMachine.class.getClassLoader(),
                new Class<?>[]{VirtualMachine.class},
                (proxy, method, args) -> {
                    if ("process".equals(method.getName()) && (args == null || args.length == 0)) {
                        return proc;
                    }
                    try {
                        return method.invoke(vm, args);
                    } catch (InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                }
        );
    }

    static final class JdkCompatLaunchingConnector implements LaunchingConnector {
        private final VirtualMachineManager vmm;
        private final LaunchingConnector delegate;
        private final JavaCompilerEngine compilerEngine;

        JdkCompatLaunchingConnector(
                VirtualMachineManager vmm,
                LaunchingConnector delegate,
                JavaCompilerEngine compilerEngine
        ) {
            this.vmm = vmm;
            this.delegate = delegate;
            this.compilerEngine = compilerEngine;
        }

        @Override
        public VirtualMachine launch(Map<String, ? extends Connector.Argument> arguments)
                throws IOException, IllegalConnectorArgumentsException, VMStartException {
            String home = argValue(arguments, "home");
            if (home == null || home.isBlank()) {
                Path configured = compilerEngine != null ? compilerEngine.getConfiguredJavaHome() : null;
                home = configured != null ? configured.toString() : System.getProperty("java.home");
            }
            if (isLegacyJdkWithoutVirtualThreads(Path.of(home))) {
                return launchViaSocketListen(home, arguments);
            }
            Map<String, Connector.Argument> delegateArgs = new LinkedHashMap<>();
            Map<String, Connector.Argument> allowed = delegate.defaultArguments();
            for (Map.Entry<String, ? extends Connector.Argument> e : arguments.entrySet()) {
                if (allowed.containsKey(e.getKey())) {
                    delegateArgs.put(e.getKey(), e.getValue());
                }
            }
            return delegate.launch(delegateArgs);
        }

        private VirtualMachine launchViaSocketListen(
                String javaHome,
                Map<String, ? extends Connector.Argument> arguments
        ) throws IOException, IllegalConnectorArgumentsException, VMStartException {
            ListeningConnector listener = null;
            for (ListeningConnector lc : vmm.listeningConnectors()) {
                if ("com.sun.jdi.SocketListen".equals(lc.name())) {
                    listener = lc;
                    break;
                }
            }
            if (listener == null && !vmm.listeningConnectors().isEmpty()) {
                listener = vmm.listeningConnectors().get(0);
            }
            if (listener == null) {
                throw new IOException("No JDI SocketListen connector available");
            }

            Map<String, Connector.Argument> listenArgs = listener.defaultArguments();
            if (listenArgs.containsKey("localAddress")) {
                listenArgs.get("localAddress").setValue("127.0.0.1");
            }
            if (listenArgs.containsKey("port")) {
                listenArgs.get("port").setValue("0");
            }
            if (listenArgs.containsKey("timeout")) {
                listenArgs.get("timeout").setValue("30000");
            }

            String listenAddr = listener.startListening(listenArgs);
            Process proc = null;
            try {
                String vmexec = argValue(arguments, "vmexec");
                if (vmexec == null || vmexec.isBlank()) {
                    vmexec = "java";
                }
                Path javaBin = Path.of(javaHome, "bin", vmexec);
                if (!Files.exists(javaBin) && !vmexec.endsWith(".exe")) {
                    Path exeCandidate = Path.of(javaHome, "bin", vmexec + ".exe");
                    if (Files.exists(exeCandidate)) {
                        javaBin = exeCandidate;
                    }
                }
                String options = argValue(arguments, "options");
                String main = argValue(arguments, "main");
                String suspendRaw = argValue(arguments, "suspend");
                boolean suspend = suspendRaw == null || suspendRaw.isBlank() || Boolean.parseBoolean(suspendRaw);
                String cwd = argValue(arguments, "cwd");

                List<String> cmd = new ArrayList<>();
                cmd.add(javaBin.toString());
                cmd.addAll(splitCommandLine(options));
                cmd.add("-agentlib:jdwp=transport=dt_socket,server=n,suspend="
                        + (suspend ? "y" : "n") + ",address=" + listenAddr);
                cmd.addAll(splitCommandLine(main));

                ProcessBuilder pb = new ProcessBuilder(cmd);
                if (cwd != null && !cwd.isBlank()) {
                    Path cwdPath = Path.of(cwd);
                    if (Files.isDirectory(cwdPath)) {
                        pb.directory(cwdPath.toFile());
                    }
                }
                proc = pb.start();
                VirtualMachine vm = listener.accept(listenArgs);
                return wrapVirtualMachineWithProcess(vm, proc);
            } catch (IOException | IllegalConnectorArgumentsException e) {
                if (proc != null) {
                    proc.destroyForcibly();
                }
                throw e;
            } catch (Exception e) {
                if (proc != null) {
                    proc.destroyForcibly();
                }
                throw new IOException("Failed to launch JDK debuggee: " + e.getMessage(), e);
            } finally {
                try {
                    listener.stopListening(listenArgs);
                } catch (Exception ignored) {
                }
            }
        }

        private static String argValue(Map<String, ? extends Connector.Argument> args, String key) {
            if (args == null) {
                return null;
            }
            Connector.Argument arg = args.get(key);
            return arg != null ? arg.value() : null;
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public String description() {
            return delegate.description();
        }

        @Override
        public Transport transport() {
            return delegate.transport();
        }

        @Override
        public Map<String, Connector.Argument> defaultArguments() {
            Map<String, Connector.Argument> args = new LinkedHashMap<>(delegate.defaultArguments());
            args.putIfAbsent("cwd", new SimpleStringArgument("cwd", "Working directory", "", false));
            return args;
        }
    }

    private static final class SimpleStringArgument implements Connector.StringArgument {
        private final String name;
        private final String description;
        private final boolean mustSpecify;
        private String value;

        SimpleStringArgument(String name, String description, String defaultValue, boolean mustSpecify) {
            this.name = name;
            this.description = description;
            this.value = defaultValue;
            this.mustSpecify = mustSpecify;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String label() {
            return name;
        }

        @Override
        public String description() {
            return description;
        }

        @Override
        public String value() {
            return value;
        }

        @Override
        public void setValue(String value) {
            this.value = value;
        }

        @Override
        public boolean isValid(String value) {
            return true;
        }

        @Override
        public boolean mustSpecify() {
            return mustSpecify;
        }
    }

    private String readSource(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            return null;
        }
        try {
            if (rawUri.startsWith(JarSourceResolver.SCHEME + ":")
                    || rawUri.startsWith(JarSourceResolver.CLASS_SCHEME + ":")) {
                return jarSourceResolver.resolve(rawUri).getContent();
            }
            Path p = rawUri.startsWith("file:") ? Path.of(URI.create(rawUri)) : Path.of(rawUri);
            if (Files.isRegularFile(p)) {
                return Files.readString(p, StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private int[] buildDecompiledLineMappings(String rawUri, boolean originalToDecompiled) {
        if (rawUri == null
                || (!rawUri.startsWith(JarSourceResolver.SCHEME + ":")
                && !rawUri.startsWith(JarSourceResolver.CLASS_SCHEME + ":"))) {
            return null;
        }
        try {
            var source = jarSourceResolver.resolve(rawUri);
            if (!source.isDecompiled()) {
                return null;
            }
            int offset = source.getContent().startsWith("// Decompiled by Vineflower\n") ? 1 : 0;
            int lineCount = source.getContent().split("\\R", -1).length;
            if (lineCount <= offset) {
                return null;
            }
            int mappingCount = lineCount - offset;
            int[] mappings = new int[mappingCount * 2];
            for (int i = 0; i < mappingCount; i++) {
                int originalLine = i + 1;
                int renderedLine = originalLine + offset;
                mappings[i * 2] = originalToDecompiled ? originalLine : renderedLine;
                mappings[i * 2 + 1] = originalToDecompiled ? renderedLine : originalLine;
            }
            return mappings;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String resolveEnclosingTypeFqnAtLine(String rawUri, String source, int targetLine1Based) {
        String pkg = JavaCompilerEngine.extractPackageName(source);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return guessFqnFromPath(rawUri);
        }
        JavaFileObject fileObj = new SimpleJavaFileObject(
                URI.create("string:///DebugLookup.java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        try {
            JavacTask task = (JavacTask) compiler.getTask(null, null, d -> {}, List.of(), null, List.of(fileObj));
            Trees trees = Trees.instance(task);
            SourcePositions positions = trees.getSourcePositions();
            final String[] bestFqn = new String[1];
            final String[] topLevelFqn = new String[1];
            final long[] bestSpan = {Long.MAX_VALUE};

            for (CompilationUnitTree unit : task.parse()) {
                LineMap lm = unit.getLineMap();
                new TreeScanner<Void, String>() {
                    @Override
                    public Void visitClass(ClassTree node, String enclosingFqn) {
                        String simple = node.getSimpleName().toString();
                        if (simple.isEmpty()) {
                            return super.visitClass(node, enclosingFqn);
                        }
                        String fqn = enclosingFqn != null
                                ? enclosingFqn + "$" + simple
                                : (pkg.isEmpty() ? simple : pkg + "." + simple);
                        if (topLevelFqn[0] == null) {
                            topLevelFqn[0] = fqn;
                        }
                        long start = positions.getStartPosition(unit, node);
                        long end = positions.getEndPosition(unit, node);
                        if (start >= 0 && end >= start) {
                            long startLine = lm.getLineNumber(start);
                            long endLine = lm.getLineNumber(end);
                            if (targetLine1Based >= startLine && targetLine1Based <= endLine) {
                                long span = end - start;
                                if (span <= bestSpan[0]) {
                                    bestSpan[0] = span;
                                    bestFqn[0] = fqn;
                                }
                            }
                        }
                        return super.visitClass(node, fqn);
                    }
                }.scan(unit, null);
            }
            if (bestFqn[0] != null) return bestFqn[0];
            if (topLevelFqn[0] != null) return topLevelFqn[0];
        } catch (Exception ignored) {
        }
        return guessFqnFromPath(rawUri);
    }

    public String resolveTypeSourceUri(String fullyQualifiedName, String sourcePath) {
        return resolveTypeSourceUri(fullyQualifiedName, sourcePath, null);
    }

    public String resolveTypeSourceUri(String fullyQualifiedName, String sourcePath, String jarFileName) {
        if (fullyQualifiedName == null || fullyQualifiedName.isBlank()) {
            return null;
        }
        String topLevelFqn = stripInnerClass(fullyQualifiedName.trim());
        int lastDot = topLevelFqn.lastIndexOf('.');
        String pkg = lastDot > 0 ? topLevelFqn.substring(0, lastDot) : "";
        String simpleName = lastDot >= 0 ? topLevelFqn.substring(lastDot + 1) : topLevelFqn;
        String pkgPath = pkg.replace('.', '/');

        List<String> relCandidates = new ArrayList<>();
        if (sourcePath != null && !sourcePath.isBlank()) {
            String normalizedSource = sourcePath.replace('\\', '/').trim();
            if (normalizedSource.contains("/")) {
                relCandidates.add(normalizedSource);
            } else if (!pkgPath.isEmpty()) {
                relCandidates.add(pkgPath + "/" + normalizedSource);
            } else {
                relCandidates.add(normalizedSource);
            }
        }
        String fqnSlash = topLevelFqn.replace('.', '/');
        relCandidates.add(fqnSlash + ".java");
        relCandidates.add(fqnSlash + ".kt");
        if (simpleName.endsWith("Kt") && simpleName.length() > 2) {
            String ktBase = simpleName.substring(0, simpleName.length() - 2);
            relCandidates.add((pkgPath.isEmpty() ? "" : pkgPath + "/") + ktBase + ".kt");
        }

        // 1. Search workspace source/test/generated roots
        for (WorkspaceContext ws : workspaceIndex.getWorkspaces()) {
            for (Path root : workspaceIndex.collectAllSourceRoots(ws)) {
                for (String rel : relCandidates) {
                    Path candidate = root.resolve(rel);
                    if (Files.isRegularFile(candidate)) {
                        return candidate.toAbsolutePath().normalize().toUri().toString();
                    }
                }
            }
        }

        // 1b. Search currently open standalone / editor documents (covers standalone .java/.kt debugging)
        if (compilerEngine != null) {
            String expectedJava = simpleName + ".java";
            String expectedFile = sourcePath != null && !sourcePath.isBlank() && !sourcePath.contains("/")
                    ? sourcePath.trim()
                    : expectedJava;
            String filenameFallback = null;
            for (Map.Entry<URI, String> entry : compilerEngine.getOpenDocumentsSnapshot().entrySet()) {
                URI openUri = entry.getKey();
                if (openUri == null || !"file".equalsIgnoreCase(openUri.getScheme())) {
                    continue;
                }
                Path openPath;
                try {
                    openPath = Path.of(openUri).toAbsolutePath().normalize();
                } catch (Exception ignored) {
                    continue;
                }
                String fileName = openPath.getFileName() != null ? openPath.getFileName().toString() : "";
                if (!fileName.equals(expectedFile) && !fileName.equals(expectedJava)) {
                    continue;
                }
                String docPkg = JavaCompilerEngine.extractPackageName(entry.getValue());
                if (pkg.equals(docPkg) || matchesAbbreviatedPackage(docPkg, pkg)) {
                    return openPath.toUri().toString();
                }
                if (filenameFallback == null) {
                    filenameFallback = openPath.toUri().toString();
                }
            }
            if (filenameFallback != null) {
                return filenameFallback;
            }
        }

        // 2. Search compiled class directories for a local bytecode virtual document
        String relClassPath = fqnSlash + ".class";
        for (WorkspaceContext ws : workspaceIndex.getWorkspaces()) {
            for (var module : ws.getModules()) {
                if (module.getOutputDir() != null) {
                    Path candidate = Path.of(module.getOutputDir()).resolve(relClassPath);
                    if (Files.isRegularFile(candidate)) {
                        return JarSourceResolver.toClassUri(candidate);
                    }
                }
                java.util.Set<String> lookupClasspath = new java.util.LinkedHashSet<>(module.getClasspath());
                lookupClasspath.addAll(module.getRuntimeClasspath());
                for (String cp : lookupClasspath) {
                    Path root = Path.of(cp);
                    if (!Files.isDirectory(root)) {
                        continue;
                    }
                    Path candidate = root.resolve(relClassPath);
                    if (Files.isRegularFile(candidate)) {
                        return JarSourceResolver.toClassUri(candidate);
                    }
                }
            }
        }

        // 2b. If the caller provided a JAR filename hint (e.g. from Logback `~[foo.jar:ver]`),
        // look directly inside matching workspace JARs across compile/runtime/test scopes.
        if (jarFileName != null && !jarFileName.isBlank()) {
            String hintMatch = findClassInNamedWorkspaceJar(relClassPath, jarFileName.trim());
            if (hintMatch != null) {
                return hintMatch;
            }
        }

        // 3. Search GlobalClassIndex (exact FQN first, then Logback/SLF4J abbreviated package match)
        GlobalClassIndex.ClassEntry abbreviatedMatch = null;
        for (GlobalClassIndex.ClassEntry entry : globalClassIndex.findExactBySimpleName(simpleName)) {
            if (topLevelFqn.equals(entry.fqn())) {
                return entry.locationUri();
            }
            if (abbreviatedMatch == null && !pkg.isEmpty() && matchesAbbreviatedPackage(entry.packageName(), pkg)) {
                abbreviatedMatch = entry;
            }
        }
        if (abbreviatedMatch != null) {
            return abbreviatedMatch.locationUri();
        }

        // 4. Fallback: walk workspace source roots for Logback abbreviated package names (e.g. d.m.s.DefaultGreetingService)
        if (!pkg.isEmpty() && isLikelyAbbreviatedPackage(pkg)) {
            String targetJava = simpleName + ".java";
            String targetKt = simpleName + ".kt";
            for (WorkspaceContext ws : workspaceIndex.getWorkspaces()) {
                for (Path root : workspaceIndex.collectAllSourceRoots(ws)) {
                    if (!Files.isDirectory(root)) {
                        continue;
                    }
                    try (var stream = Files.walk(root, 12)) {
                        Optional<Path> found = stream
                                .filter(Files::isRegularFile)
                                .filter(p -> {
                                    String fn = p.getFileName().toString();
                                    if (!fn.equals(targetJava) && !fn.equals(targetKt)) {
                                        return false;
                                    }
                                    Path relParent = root.relativize(p).getParent();
                                    String candidatePkg = relParent == null ? ""
                                            : relParent.toString().replace('\\', '/').replace('/', '.');
                                    return matchesAbbreviatedPackage(candidatePkg, pkg);
                                })
                                .findFirst();
                        if (found.isPresent()) {
                            return found.get().toAbsolutePath().normalize().toUri().toString();
                        }
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        return null;
    }

    static boolean matchesAbbreviatedPackage(String fullPkg, String candidatePkg) {
        if (fullPkg == null || candidatePkg == null || fullPkg.isEmpty() || candidatePkg.isEmpty()) {
            return false;
        }
        if (fullPkg.equals(candidatePkg)) {
            return true;
        }
        String[] fullSegs = fullPkg.split("\\.");
        String[] candSegs = candidatePkg.split("\\.");
        if (fullSegs.length != candSegs.length) {
            return false;
        }
        for (int i = 0; i < fullSegs.length; i++) {
            String f = fullSegs[i];
            String c = candSegs[i];
            if (f.equals(c)) {
                continue;
            }
            if (c.length() == 1 && !f.isEmpty() && f.charAt(0) == c.charAt(0)) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static boolean isLikelyAbbreviatedPackage(String pkg) {
        for (String seg : pkg.split("\\.")) {
            if (seg.length() == 1) {
                return true;
            }
        }
        return false;
    }

    private String findClassInNamedWorkspaceJar(String relClassPath, String jarFileName) {
        String targetName = Path.of(jarFileName).getFileName().toString();
        java.util.Set<Path> checked = new java.util.LinkedHashSet<>();
        for (WorkspaceContext ws : workspaceIndex.getWorkspaces()) {
            for (var module : ws.getModules()) {
                List<List<String>> lists = List.of(
                        module.getClasspath(),
                        module.getRuntimeClasspath(),
                        module.getTestClasspath(),
                        module.getTestRuntimeClasspath()
                );
                for (List<String> list : lists) {
                    if (list == null) {
                        continue;
                    }
                    for (String entry : list) {
                        if (entry == null || entry.isBlank()) {
                            continue;
                        }
                        Path jarPath = Path.of(entry);
                        Path fileName = jarPath.getFileName();
                        if (fileName == null || !fileName.toString().equalsIgnoreCase(targetName)) {
                            continue;
                        }
                        if (!checked.add(jarPath.toAbsolutePath().normalize()) || !Files.isRegularFile(jarPath)) {
                            continue;
                        }
                        try (JarFile jf = new JarFile(jarPath.toFile())) {
                            if (jf.getJarEntry(relClassPath) != null) {
                                return JarSourceResolver.toJarUri(jarPath, relClassPath);
                            }
                        } catch (IOException ignored) {
                        }
                    }
                }
            }
        }
        return null;
    }

    private ResolvedStackSource resolveStackTraceSource(String fqn, String fileName, String jarFileName) {
        String uriStr = resolveTypeSourceUri(fqn, fileName, jarFileName);
        if (uriStr == null || uriStr.isBlank()) {
            return null;
        }
        String dapPath = uriStr;
        if (uriStr.startsWith("file:")) {
            try {
                dapPath = Path.of(URI.create(uriStr)).toAbsolutePath().normalize().toString();
            } catch (Exception ignored) {
            }
        }
        String displayName = (fileName != null && !fileName.isBlank()) ? fileName : guessFqnFromPath(uriStr);
        return new ResolvedStackSource(displayName, dapPath);
    }

    record ResolvedStackSource(String name, String path) {
    }

    @FunctionalInterface
    interface StackSourceResolver {
        ResolvedStackSource resolve(String fqn, String fileName);

        default ResolvedStackSource resolve(String fqn, String fileName, String jarFileName) {
            return resolve(fqn, fileName);
        }
    }

    /**
     * Wraps the DAP socket {@link java.io.OutputStream} to enrich {@code output} events containing
     * Java/Kotlin stack trace frames with DAP {@code source} and {@code line} attributes so VS Code's
     * Debug Console renders clickable jump links on every stack frame.
     */
    static final class StackTraceEnrichingOutputStream extends java.io.OutputStream {
        private static final java.util.regex.Pattern STACK_FRAME_PATTERN = java.util.regex.Pattern.compile(
                "\\bat\\s+(?:[A-Za-z0-9_.$-]+(?:@[A-Za-z0-9_.$-]+)?/)?([A-Za-z_$][A-Za-z0-9_$.]*)\\.(?:<init>|<clinit>|[A-Za-z_$][A-Za-z0-9_$]*)\\(([^():\\r\\n]+\\.(?:java|kt)):(\\d+)\\)(?=(?:\\s+~?\\[([A-Za-z0-9._-]+\\.jar)(?:!/)?:[^\\]]*\\])?)"
        );

        private final java.io.OutputStream delegate;
        private final StackSourceResolver resolver;
        private final java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();

        StackTraceEnrichingOutputStream(java.io.OutputStream delegate, StackSourceResolver resolver) {
            this.delegate = delegate;
            this.resolver = resolver;
        }

        @Override
        public synchronized void write(int b) throws IOException {
            buffer.write(b);
            drainCompleteFrames();
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) throws IOException {
            buffer.write(b, off, len);
            drainCompleteFrames();
        }

        @Override
        public synchronized void flush() throws IOException {
            drainCompleteFrames();
            delegate.flush();
        }

        @Override
        public synchronized void close() throws IOException {
            drainCompleteFrames();
            if (buffer.size() > 0) {
                delegate.write(buffer.toByteArray());
                buffer.reset();
            }
            delegate.close();
        }

        private void drainCompleteFrames() throws IOException {
            byte[] data = buffer.toByteArray();
            int offset = 0;
            while (offset < data.length) {
                int headerEnd = indexOfHeaderEnd(data, offset);
                if (headerEnd < 0) {
                    break;
                }
                String header = new String(data, offset, headerEnd - offset, StandardCharsets.US_ASCII);
                int contentLength = parseContentLength(header);
                if (contentLength < 0) {
                    // Malformed frame: pass through raw bytes to avoid stalling stream
                    delegate.write(data, offset, data.length - offset);
                    offset = data.length;
                    break;
                }
                int bodyStart = headerEnd + 4;
                int frameEnd = bodyStart + contentLength;
                if (frameEnd > data.length) {
                    break;
                }
                processFrame(data, offset, bodyStart, contentLength);
                offset = frameEnd;
            }
            if (offset > 0) {
                buffer.reset();
                if (offset < data.length) {
                    buffer.write(data, offset, data.length - offset);
                }
            }
        }

        private void processFrame(byte[] data, int frameStart, int bodyStart, int contentLength) throws IOException {
            String json = new String(data, bodyStart, contentLength, StandardCharsets.UTF_8);
            if (!json.contains("\"output\"") || (!json.contains(".java:") && !json.contains(".kt:"))) {
                delegate.write(data, frameStart, (bodyStart - frameStart) + contentLength);
                return;
            }
            try {
                JsonElement parsed = JsonParser.parseString(json);
                if (!parsed.isJsonObject()) {
                    delegate.write(data, frameStart, (bodyStart - frameStart) + contentLength);
                    return;
                }
                JsonObject obj = parsed.getAsJsonObject();
                if (!"event".equals(getAsString(obj, "type")) || !"output".equals(getAsString(obj, "event"))) {
                    delegate.write(data, frameStart, (bodyStart - frameStart) + contentLength);
                    return;
                }
                JsonObject body = obj.has("body") && obj.get("body").isJsonObject()
                        ? obj.getAsJsonObject("body")
                        : null;
                if (body == null || body.has("source")) {
                    delegate.write(data, frameStart, (bodyStart - frameStart) + contentLength);
                    return;
                }
                String outputText = getAsString(body, "output");
                if (outputText == null || outputText.isEmpty() || !STACK_FRAME_PATTERN.matcher(outputText).find()) {
                    delegate.write(data, frameStart, (bodyStart - frameStart) + contentLength);
                    return;
                }

                // Split by lines so every stack frame gets its own DAP source/line anchor without shifting text.
                List<String> chunks = splitPreservingLineEndings(outputText);
                for (String chunk : chunks) {
                    JsonObject clone = obj.deepCopy();
                    JsonObject cloneBody = clone.getAsJsonObject("body");
                    cloneBody.addProperty("output", chunk);
                    java.util.regex.Matcher m = STACK_FRAME_PATTERN.matcher(chunk);
                    if (m.find()) {
                        String fqn = m.group(1);
                        String fileName = m.group(2);
                        int line = Integer.parseInt(m.group(3));
                        String jarFileName = m.group(4);
                        ResolvedStackSource resolved = resolver.resolve(fqn, fileName, jarFileName);
                        if (resolved != null && resolved.path() != null && !resolved.path().isBlank()) {
                            JsonObject src = new JsonObject();
                            src.addProperty("name", resolved.name());
                            src.addProperty("path", resolved.path());
                            cloneBody.add("source", src);
                            cloneBody.addProperty("line", line);
                        }
                    }
                    writeDapFrame(clone.toString());
                }
            } catch (Exception ignored) {
                delegate.write(data, frameStart, (bodyStart - frameStart) + contentLength);
            }
        }

        private void writeDapFrame(String json) throws IOException {
            byte[] payload = json.getBytes(StandardCharsets.UTF_8);
            byte[] header = ("Content-Length: " + payload.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
            delegate.write(header);
            delegate.write(payload);
        }

        private static List<String> splitPreservingLineEndings(String text) {
            List<String> out = new ArrayList<>();
            int start = 0;
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\n') {
                    out.add(text.substring(start, i + 1));
                    start = i + 1;
                }
            }
            if (start < text.length()) {
                out.add(text.substring(start));
            }
            return out;
        }

        private static String getAsString(JsonObject obj, String key) {
            return obj.has(key) && obj.get(key).isJsonPrimitive() ? obj.get(key).getAsString() : null;
        }

        private static int indexOfHeaderEnd(byte[] data, int from) {
            for (int i = from; i <= data.length - 4; i++) {
                if (data[i] == '\r' && data[i + 1] == '\n' && data[i + 2] == '\r' && data[i + 3] == '\n') {
                    return i;
                }
            }
            return -1;
        }

        private static int parseContentLength(String header) {
            for (String line : header.split("\r\n")) {
                int colon = line.indexOf(':');
                if (colon > 0 && "Content-Length".equalsIgnoreCase(line.substring(0, colon).trim())) {
                    try {
                        return Integer.parseInt(line.substring(colon + 1).trim());
                    } catch (NumberFormatException ignored) {
                        return -1;
                    }
                }
            }
            return -1;
        }
    }

    private static String stripInnerClass(String fqn) {
        int dollar = fqn.indexOf('$');
        return dollar > 0 ? fqn.substring(0, dollar) : fqn;
    }

    private static String guessFqnFromPath(String rawUri) {
        if (rawUri == null) {
            return "";
        }
        String s = rawUri.replace('\\', '/');
        int idx = s.lastIndexOf('/');
        String name = idx >= 0 ? s.substring(idx + 1) : s;
        if (name.endsWith(".java")) {
            return name.substring(0, name.length() - 5);
        }
        if (name.endsWith(".class")) {
            return name.substring(0, name.length() - 6);
        }
        return name;
    }
}
