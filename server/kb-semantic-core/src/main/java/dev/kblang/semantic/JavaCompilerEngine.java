package dev.kblang.semantic;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeParameterTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.cron.CronExpressionAnalyzer;
import dev.kblang.api.plugin.CrossLanguageBridge;
import dev.kblang.api.plugin.HostServices;
import dev.kblang.api.plugin.VirtualJavaStub;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.CompletionItemLabelDetails;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.FormattingOptions;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.MarkupContent;
import org.eclipse.lsp4j.MarkupKind;
import org.eclipse.lsp4j.ParameterInformation;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.RenameFile;
import org.eclipse.lsp4j.ResourceOperation;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureInformation;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentEdit;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.ForwardingJavaFileObject;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Compiler-backed semantic engine powered by the JDK Compiler Tree API ({@code javac}).
 * Supports in-memory editor buffers, diagnostics, and F12 Go to Definition across workspace
 * sources, third-party JARs, and JDK modules.
 */
public class JavaCompilerEngine {
    private final WorkspaceIndex workspaceIndex;
    private final JarSourceResolver jarSourceResolver;
    private final GlobalClassIndex globalClassIndex;
    private final ClassParameterNameReader parameterNameReader = new ClassParameterNameReader();
    private final Map<URI, String> openDocuments = new ConcurrentHashMap<>();
    private final Map<URI, String> virtualDocuments = new ConcurrentHashMap<>();
    private final Map<URI, AnalysisSession> virtualSessionCache = new ConcurrentHashMap<>();
    private final Map<Path, Boolean> jarIsLombokProcessorCache = new ConcurrentHashMap<>();
    private final Map<String, StandardJavaFileManager> workspaceFileManagers = new ConcurrentHashMap<>();
    private final AtomicLong stateRevision = new AtomicLong(1);
    private final Object compileLock = new Object();
    private final Map<URI, CachedSnapshot> sessionCache = new ConcurrentHashMap<>();
    private final Map<URI, CachedCompletionSession> completionSessionCache = new ConcurrentHashMap<>();
    private volatile Path configuredJavaHome;
    private volatile boolean syncInProgress = false;
    private volatile HostServices hostServices;

    private record CachedSnapshot(long revision, String workspaceKey, URI targetUri, AnalysisSession session) {
    }

    private record CachedCompletionSession(String workspaceKey, String patchedSource, AnalysisSession session) {
    }

    public JavaCompilerEngine(
            WorkspaceIndex workspaceIndex,
            JarSourceResolver jarSourceResolver,
            GlobalClassIndex globalClassIndex
    ) {
        this.workspaceIndex = workspaceIndex;
        this.jarSourceResolver = jarSourceResolver;
        this.globalClassIndex = globalClassIndex;
    }

    public GlobalClassIndex getGlobalClassIndex() {
        return globalClassIndex;
    }

    public WorkspaceIndex getWorkspaceIndex() {
        return workspaceIndex;
    }

    public void setHostServices(HostServices hostServices) {
        this.hostServices = hostServices;
        if (hostServices != null) {
            if (hostServices.jarIndex() != null) {
                this.globalClassIndex.setSharedJarIndex(hostServices.jarIndex());
            }
            if (hostServices.decompiler() != null) {
                this.jarSourceResolver.setSharedDecompiler(hostServices.decompiler());
            }
        }
    }

    public JarSourceResolver getJarSourceResolver() {
        return jarSourceResolver;
    }

    long getStateRevision() {
        return stateRevision.get();
    }

    private volatile String inlayHintsParameterNames = "literals";
    private volatile List<Path> referencedLibraries = List.of();

    public List<Path> getReferencedLibraries() {
        return referencedLibraries;
    }

    public boolean setReferencedLibraries(List<String> rawPaths) {
        List<Path> next = new ArrayList<>();
        if (rawPaths != null) {
            Set<Path> seen = new java.util.LinkedHashSet<>();
            for (String raw : rawPaths) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                try {
                    Path p = Path.of(raw.trim()).toAbsolutePath().normalize();
                    if (Files.exists(p) && seen.add(p)) {
                        next.add(p);
                    }
                } catch (Exception ignored) {
                }
            }
        }
        List<Path> immutableNext = List.copyOf(next);
        if (immutableNext.equals(this.referencedLibraries)) {
            return false;
        }
        this.referencedLibraries = immutableNext;
        invalidateWorkspaceCache();
        return true;
    }

    public String getInlayHintsParameterNames() {
        return inlayHintsParameterNames;
    }

    public boolean setInlayHintsParameterNames(String mode) {
        String normalized = dev.kblang.api.inlay.ParameterHintPolicy.normalizeMode(mode);
        if (normalized.equals(this.inlayHintsParameterNames)) {
            return false;
        }
        this.inlayHintsParameterNames = normalized;
        return true;
    }

    public Path getConfiguredJavaHome() {
        return configuredJavaHome;
    }

    public boolean setConfiguredJavaHome(String rawJavaHome) {
        Path next = null;
        if (rawJavaHome != null && !rawJavaHome.isBlank()) {
            Path candidate = Path.of(rawJavaHome.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(candidate)) {
                next = candidate;
            }
        }
        Path prev = this.configuredJavaHome;
        if (java.util.Objects.equals(prev, next)) {
            return false;
        }
        this.configuredJavaHome = next;
        jarSourceResolver.setConfiguredJavaHome(next);
        invalidateWorkspaceCache();
        return true;
    }

    public record CompileWorkspaceResult(
            boolean success,
            boolean needsFullBuild,
            int compiledFiles,
            int copiedResources,
            long durationMs,
            List<String> errors,
            List<String> updatedClassFiles
    ) {
        public CompileWorkspaceResult(
                boolean success,
                boolean needsFullBuild,
                int compiledFiles,
                int copiedResources,
                long durationMs,
                List<String> errors
        ) {
            this(success, needsFullBuild, compiledFiles, copiedResources, durationMs, errors, List.of());
        }
    }

    /**
     * IDEA-style in-process incremental compiler for pre-launch / restart / hot-reload builds.
     * Compiles only {@code .java} files newer than their {@code .class} output directly into each
     * module's {@code outputDir} (typically 15ms–800ms). Returns {@code needsFullBuild=true} if a
     * code module has never been built yet so the client falls back to a cold Maven/Gradle build once.
     */
    public CompileWorkspaceResult compileWorkspaceIncremental(String workspaceId) {
        return compileWorkspaceIncremental(workspaceId, false);
    }

    public CompileWorkspaceResult compileWorkspaceIncremental(String workspaceId, boolean includeTests) {
        long startMs = System.currentTimeMillis();
        WorkspaceContext workspace = null;
        for (WorkspaceContext ws : workspaceIndex.getWorkspaces()) {
            if (workspaceId == null || workspaceId.isBlank() || workspaceId.equals(ws.getWorkspaceId())) {
                workspace = ws;
                break;
            }
        }
        if (workspace == null) {
            return new CompileWorkspaceResult(true, false, 0, 0, System.currentTimeMillis() - startMs, List.of(), List.of());
        }

        // 1. Check whether any source module has authoritative classesDirs and compiled classes.
        List<File> allOutputDirs = new ArrayList<>();
        for (var mod : workspace.getModules()) {
            List<Path> outputs = moduleOutputDirs(mod);
            if (!mod.getSourceRoots().isEmpty()) {
                if (outputs.isEmpty()) {
                    return new CompileWorkspaceResult(false, true, 0, 0,
                            System.currentTimeMillis() - startMs,
                            List.of("Output classes directories unresolved for module " + mod.getName()));
                }
                List<Path> existing = outputs.stream().filter(Files::isDirectory).toList();
                if (existing.isEmpty()) {
                    return new CompileWorkspaceResult(false, true, 0, 0,
                            System.currentTimeMillis() - startMs,
                            List.of("No compiled output directories found for module " + mod.getName()));
                }
                allOutputDirs.addAll(existing.stream().map(Path::toFile).toList());
                if (!existing.stream().anyMatch(JavaCompilerEngine::hasAnyClassFile)) {
                    return new CompileWorkspaceResult(false, true, 0, 0,
                            System.currentTimeMillis() - startMs,
                            List.of("No compiled classes found in " + existing));
                }
            }
        }

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return new CompileWorkspaceResult(false, true, 0, 0,
                    System.currentTimeMillis() - startMs,
                    List.of("System JavaCompiler unavailable"));
        }

        List<Path> processorPath = workspaceIndex.collectAnnotationProcessorPath(workspace);
        List<File> lombokJars = collectLombokProcessorJars(processorPath);
        List<File> inProcessLombokJars = resolveInProcessLombokProcessorJars(processorPath);
        int totalCompiled = 0;
        int totalCopied = 0;
        List<String> errors = new ArrayList<>();
        Set<String> updatedClassFiles = new java.util.LinkedHashSet<>();

        synchronized (compileLock) {
            for (var mod : workspace.getModules()) {
                Path outDir = javaOutputDir(mod);
                if (outDir != null && !mod.getSourceRoots().isEmpty()) {
                    Path resourceOutput = mod.getResourcesDir() != null
                            ? Path.of(mod.getResourcesDir()).toAbsolutePath().normalize()
                            : outDir;

                    // Sync modified resource files
                    for (String resRootStr : mod.getResourceRoots()) {
                        Path resRoot = Path.of(resRootStr).toAbsolutePath().normalize();
                        if (!Files.isDirectory(resRoot)) {
                            continue;
                        }
                        try (var stream = Files.walk(resRoot)) {
                            for (Path resFile : stream.filter(Files::isRegularFile).toList()) {
                                Path rel = resRoot.relativize(resFile);
                                Path dest = resourceOutput.resolve(rel);
                                if (Files.isRegularFile(dest)
                                        && Files.getLastModifiedTime(resFile).toMillis()
                                        <= Files.getLastModifiedTime(dest).toMillis()) {
                                    continue;
                                }
                                Files.createDirectories(dest.getParent());
                                Files.copy(resFile, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                totalCopied++;
                            }
                        } catch (IOException ignored) {
                        }
                    }

                    List<String> scanRoots = new ArrayList<>(mod.getSourceRoots());
                    if (mod.getGeneratedSourceRoots() != null) {
                        scanRoots.addAll(mod.getGeneratedSourceRoots());
                    }
                    List<Path> dirtyFiles = collectDirtyJavaFiles(scanRoots, outDir);
                    if (!dirtyFiles.isEmpty()) {
                        List<File> modOutputDirs = collectVisibleOutputDirs(workspace, mod, false);
                        List<Path> modSourceRoots = workspaceIndex.collectSourceRoots(workspace, mod, false);
                        Map<Path, long[]> beforeClasses = snapshotClassFileMeta(outDir);
                        List<String> compileErrors = compileDirtySourceSet(
                                compiler, workspace, mod, dirtyFiles, modOutputDirs, mod.getClasspath(),
                                modSourceRoots, lombokJars, inProcessLombokJars, outDir
                        );
                        totalCompiled += dirtyFiles.size();
                        if (!compileErrors.isEmpty()) {
                            return new CompileWorkspaceResult(false, false, totalCompiled, totalCopied,
                                    System.currentTimeMillis() - startMs, compileErrors, new ArrayList<>(updatedClassFiles));
                        }
                        collectUpdatedClassFiles(outDir, beforeClasses, updatedClassFiles);
                    }
                }

                if (includeTests && mod.getTestSourceRoots() != null && !mod.getTestSourceRoots().isEmpty()) {
                    Path testOutDir = testJavaOutputDir(mod);
                    if (testOutDir != null) {
                        List<String> testScanRoots = new ArrayList<>(mod.getTestSourceRoots());
                        if (mod.getTestGeneratedSourceRoots() != null) {
                            testScanRoots.addAll(mod.getTestGeneratedSourceRoots());
                        }
                        List<Path> dirtyTestFiles = collectDirtyJavaFiles(testScanRoots, testOutDir);
                        if (!dirtyTestFiles.isEmpty()) {
                            try {
                                Files.createDirectories(testOutDir);
                            } catch (IOException ignored) {
                            }
                            List<File> testOutputDirs = collectVisibleOutputDirs(workspace, mod, true);
                            List<String> testCp = new ArrayList<>();
                            if (mod.getTestClasspath() != null && !mod.getTestClasspath().isEmpty()) {
                                testCp.addAll(mod.getTestClasspath());
                            } else {
                                testCp.addAll(mod.getClasspath());
                            }
                            List<Path> testSourceRoots = workspaceIndex.collectSourceRoots(workspace, mod, true);
                            Map<Path, long[]> beforeClasses = snapshotClassFileMeta(testOutDir);
                            List<String> compileErrors = compileDirtySourceSet(
                                    compiler, workspace, mod, dirtyTestFiles, testOutputDirs, testCp,
                                    testSourceRoots, lombokJars, inProcessLombokJars, testOutDir
                            );
                            totalCompiled += dirtyTestFiles.size();
                            if (!compileErrors.isEmpty()) {
                                return new CompileWorkspaceResult(false, false, totalCompiled, totalCopied,
                                        System.currentTimeMillis() - startMs, compileErrors, new ArrayList<>(updatedClassFiles));
                            }
                            collectUpdatedClassFiles(testOutDir, beforeClasses, updatedClassFiles);
                        }
                    }
                }
            }
        }

        return new CompileWorkspaceResult(true, false, totalCompiled, totalCopied,
                System.currentTimeMillis() - startMs, List.of(), new ArrayList<>(updatedClassFiles));
    }

    private List<Path> collectDirtyJavaFiles(List<String> scanRoots, Path outDir) {
        List<Path> dirtyFiles = new ArrayList<>();
        for (String srStr : scanRoots) {
            Path sr = Path.of(srStr).toAbsolutePath().normalize();
            if (!Files.isDirectory(sr)) {
                continue;
            }
            try (var stream = Files.walk(sr)) {
                for (Path javaFile : stream.filter(p -> Files.isRegularFile(p)
                        && p.getFileName().toString().endsWith(".java")).toList()) {
                    Path rel = sr.relativize(javaFile);
                    String relClass = rel.toString().substring(0, rel.toString().length() - 5) + ".class";
                    Path classFile = outDir.resolve(relClass);
                    boolean dirty = !Files.isRegularFile(classFile)
                            || Files.getLastModifiedTime(javaFile).toMillis()
                            > Files.getLastModifiedTime(classFile).toMillis();
                    if (!dirty) {
                        URI javaUri = normalizeUri(javaFile.toUri());
                        String openContent = openDocuments.get(javaUri);
                        if (openContent != null) {
                            String diskContent = readDiskContent(javaUri);
                            if (!openContent.equals(diskContent)) {
                                dirty = true;
                            }
                        }
                    }
                    if (dirty) {
                        dirtyFiles.add(javaFile);
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return dirtyFiles;
    }

    private List<File> collectVisibleOutputDirs(WorkspaceContext workspace, ModuleInfo mod, boolean includeTestOut) {
        List<ModuleInfo> visibleMods = workspaceIndex.collectVisibleModules(workspace, mod);
        List<File> modOutputDirs = new ArrayList<>();
        for (ModuleInfo vm : visibleMods) {
            if (vm.getOutputDir() != null) {
                Path p = Path.of(vm.getOutputDir());
                if (Files.isDirectory(p) && !modOutputDirs.contains(p.toFile())) modOutputDirs.add(p.toFile());
            }
            for (String cd : vm.getClassesDirs()) {
                Path p = Path.of(cd);
                if (Files.isDirectory(p) && !modOutputDirs.contains(p.toFile())) modOutputDirs.add(p.toFile());
            }
        }
        if (includeTestOut) {
            for (String tcd : mod.getTestClassesDirs()) {
                Path p = Path.of(tcd);
                if (Files.isDirectory(p) && !modOutputDirs.contains(p.toFile())) modOutputDirs.add(p.toFile());
            }
        }
        return modOutputDirs;
    }

    private List<String> compileDirtySourceSet(
            JavaCompiler compiler,
            WorkspaceContext workspace,
            ModuleInfo mod,
            List<Path> dirtyFiles,
            List<File> modOutputDirs,
            List<String> rawClasspath,
            List<Path> modSourceRoots,
            List<File> lombokJars,
            List<File> inProcessLombokJars,
            Path outDir
    ) {
        String effectiveTargetVersion = resolveIncrementalTargetVersion(
                outDir, dirtyFiles, modSourceRoots, resolveEffectiveTargetJavaVersion(workspace, mod)
        );
        Path externalJavac = resolveExternalJavac();
        if (externalJavac != null) {
            return compileDirtyWithExternalJavac(
                    externalJavac, mod, dirtyFiles, modOutputDirs, rawClasspath, modSourceRoots,
                    lombokJars, outDir, effectiveTargetVersion
            );
        }

        List<String> errors = new ArrayList<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            List<File> cpFiles = new ArrayList<>(modOutputDirs);
            if (rawClasspath != null) {
                for (String cpEntry : rawClasspath) {
                    Path p = Path.of(cpEntry);
                    if (Files.exists(p) && !cpFiles.contains(p.toFile())) {
                        cpFiles.add(p.toFile());
                    }
                }
            }
            if (!cpFiles.isEmpty()) {
                fm.setLocation(StandardLocation.CLASS_PATH, cpFiles);
            }
            if (!modSourceRoots.isEmpty()) {
                fm.setLocation(StandardLocation.SOURCE_PATH,
                        modSourceRoots.stream().map(Path::toFile).toList());
            }
            Files.createDirectories(outDir);
            fm.setLocation(StandardLocation.CLASS_OUTPUT, List.of(outDir.toFile()));
            if (!inProcessLombokJars.isEmpty()) {
                fm.setLocation(StandardLocation.ANNOTATION_PROCESSOR_PATH, inProcessLombokJars);
            }

            List<JavaFileObject> units = new ArrayList<>(dirtyFiles.size());
            for (Path df : dirtyFiles) {
                URI uri = normalizeUri(df.toUri());
                units.add(toJavaFileObject(uri, df));
            }

            List<String> opts = new ArrayList<>();
            opts.add("-g");
            opts.add("-parameters");
            opts.add("-Xlint:none");
            if (effectiveTargetVersion != null) {
                String ver = normalizeReleaseVersion(effectiveTargetVersion);
                if (ver != null) {
                    opts.add("--release");
                    opts.add(ver);
                    if (mod != null && mod.isEnablePreview() && Integer.parseInt(ver) == Runtime.version().feature()) {
                        opts.add("--enable-preview");
                    }
                }
            }
            if (inProcessLombokJars.isEmpty()) {
                opts.add("-proc:none");
            } else if (Runtime.version().feature() >= 21) {
                opts.add("-proc:full");
            }

            DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
            JavaFileManager wrappedFm = new InMemorySourceFileManager(fm, openDocuments);
            JavacTask task = (JavacTask) compiler.getTask(null, wrappedFm, diags, opts, null, units);
            boolean ok = Boolean.TRUE.equals(task.call());
            if (!ok) {
                for (Diagnostic<? extends JavaFileObject> d : diags.getDiagnostics()) {
                    if (d.getKind() == Diagnostic.Kind.ERROR) {
                        String src = d.getSource() != null ? d.getSource().getName() : "<unknown>";
                        errors.add(src + ":" + d.getLineNumber() + ": " + d.getMessage(Locale.getDefault()));
                    }
                }
                if (errors.isEmpty()) {
                    errors.add("Incremental javac failed for module " + mod.getName());
                }
            }
        } catch (Exception e) {
            errors.add("Incremental compile error in " + mod.getName() + ": " + e.getMessage());
        }
        return errors;
    }

    private static Map<Path, long[]> snapshotClassFileMeta(Path outDir) {
        Map<Path, long[]> meta = new HashMap<>();
        if (outDir == null || !Files.isDirectory(outDir)) {
            return meta;
        }
        try (var stream = Files.walk(outDir)) {
            for (Path p : stream.filter(f -> Files.isRegularFile(f)
                    && f.getFileName().toString().endsWith(".class")).toList()) {
                Path norm = p.toAbsolutePath().normalize();
                meta.put(norm, new long[]{Files.getLastModifiedTime(norm).toMillis(), Files.size(norm)});
            }
        } catch (IOException ignored) {
        }
        return meta;
    }

    private static void collectUpdatedClassFiles(Path outDir, Map<Path, long[]> before, Set<String> updatedOut) {
        if (outDir == null || !Files.isDirectory(outDir)) {
            return;
        }
        try (var stream = Files.walk(outDir)) {
            for (Path p : stream.filter(f -> Files.isRegularFile(f)
                    && f.getFileName().toString().endsWith(".class")).toList()) {
                Path norm = p.toAbsolutePath().normalize();
                long mtime = Files.getLastModifiedTime(norm).toMillis();
                long size = Files.size(norm);
                long[] prev = before.get(norm);
                if (prev == null || prev[0] != mtime || prev[1] != size) {
                    updatedOut.add(norm.toString());
                }
            }
        } catch (IOException ignored) {
        }
    }

    private Path resolveExternalJavac() {
        Path customHome = this.configuredJavaHome;
        if (customHome == null) {
            return null;
        }
        String sysHomeStr = System.getProperty("java.home");
        if (sysHomeStr != null) {
            Path sysHome = Path.of(sysHomeStr).toAbsolutePath().normalize();
            if (customHome.equals(sysHome)) {
                return null;
            }
        }
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path javacBin = customHome.resolve("bin").resolve(isWin ? "javac.exe" : "javac");
        return Files.isRegularFile(javacBin) ? javacBin : null;
    }

    private List<String> compileDirtyWithExternalJavac(
            Path javacBin,
            dev.kblang.api.ModuleInfo mod,
            List<Path> dirtyFiles,
            List<File> allOutputDirs,
            List<String> rawClasspath,
            List<Path> allSourceRoots,
            List<File> lombokJars,
            Path outDir,
            String targetJavaVersion
    ) {
        List<String> errors = new ArrayList<>();
        Path argFile = null;
        try {
            Files.createDirectories(outDir);
            List<String> argLines = new ArrayList<>();
            argLines.add("-encoding");
            argLines.add("UTF-8");
            argLines.add("-g");
            argLines.add("-parameters");
            argLines.add("-Xlint:none");
            argLines.add("-d");
            argLines.add(quoteJavacArg(outDir.toString()));

            List<String> cpEntries = new ArrayList<>();
            for (File out : allOutputDirs) {
                cpEntries.add(out.getAbsolutePath());
            }
            if (rawClasspath != null) {
                for (String cpEntry : rawClasspath) {
                    if (Files.exists(Path.of(cpEntry)) && !cpEntries.contains(cpEntry)) {
                        cpEntries.add(cpEntry);
                    }
                }
            }
            if (!cpEntries.isEmpty()) {
                argLines.add("-cp");
                argLines.add(quoteJavacArg(String.join(File.pathSeparator, cpEntries)));
            }
            if (!allSourceRoots.isEmpty()) {
                argLines.add("-sourcepath");
                argLines.add(quoteJavacArg(allSourceRoots.stream()
                        .map(Path::toString)
                        .reduce((a, b) -> a + File.pathSeparator + b)
                        .orElse("")));
            }
            if (!lombokJars.isEmpty()) {
                argLines.add("-processorpath");
                argLines.add(quoteJavacArg(lombokJars.stream()
                        .map(File::getAbsolutePath)
                        .reduce((a, b) -> a + File.pathSeparator + b)
                        .orElse("")));
            }
            boolean isJdk8 = configuredJavaHome != null
                    && Files.isRegularFile(configuredJavaHome.resolve("jre/lib/rt.jar"));
            if (targetJavaVersion != null) {
                String ver = parseTargetJavaFeature(targetJavaVersion);
                if (ver != null) {
                    boolean targetIs8 = "8".equals(ver);
                    if (isJdk8 && targetIs8) {
                        argLines.add("-source");
                        argLines.add("1.8");
                        argLines.add("-target");
                        argLines.add("1.8");
                    } else if (isJdk8) {
                        argLines.add("-source");
                        argLines.add(ver);
                        argLines.add("-target");
                        argLines.add(ver);
                    } else {
                        argLines.add("--release");
                        argLines.add(ver);
                    }
                }
            }
            for (Path df : dirtyFiles) {
                argLines.add(quoteJavacArg(df.toAbsolutePath().normalize().toString()));
            }

            argFile = Files.createTempFile("kb-javac-", ".argfile");
            Files.writeString(argFile, String.join("\n", argLines) + "\n", StandardCharsets.UTF_8);

            ProcessBuilder pb = new ProcessBuilder(javacBin.toString(), "@" + argFile);
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = proc.waitFor();
            if (code != 0) {
                for (String line : output.split("\\r?\\n")) {
                    if (!line.isBlank()) {
                        errors.add(line);
                    }
                }
                if (errors.isEmpty()) {
                    errors.add(javacBin + " exited with code " + code);
                }
            }
        } catch (Exception e) {
            errors.add("External javac failed: " + e.getMessage());
        } finally {
            if (argFile != null) {
                try {
                    Files.deleteIfExists(argFile);
                } catch (IOException ignored) {
                }
            }
        }
        return errors;
    }

    private static String quoteJavacArg(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static boolean hasAnyClassFile(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return false;
        }
        try (var stream = Files.walk(dir, 12)) {
            return stream.anyMatch(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".class"));
        } catch (IOException e) {
            return false;
        }
    }

    private static List<Path> moduleOutputDirs(ModuleInfo module) {
        Set<Path> dirs = new java.util.LinkedHashSet<>();
        if (module.getOutputDir() != null && !module.getOutputDir().isBlank()) {
            dirs.add(Path.of(module.getOutputDir()).toAbsolutePath().normalize());
        }
        for (String classesDir : module.getClassesDirs()) {
            if (classesDir != null && !classesDir.isBlank()) {
                dirs.add(Path.of(classesDir).toAbsolutePath().normalize());
            }
        }
        return new ArrayList<>(dirs);
    }

    private static Path javaOutputDir(ModuleInfo module) {
        if (module.getOutputDir() != null && !module.getOutputDir().isBlank()) {
            return Path.of(module.getOutputDir()).toAbsolutePath().normalize();
        }
        List<Path> outputs = moduleOutputDirs(module);
        for (Path output : outputs) {
            String normalized = output.toString().replace('\\', '/');
            if (normalized.contains("/classes/java/")) {
                return output;
            }
        }
        return outputs.isEmpty() ? null : outputs.get(0);
    }

    private static Path testJavaOutputDir(ModuleInfo module) {
        if (module.getTestClassesDirs() == null || module.getTestClassesDirs().isEmpty()) {
            return null;
        }
        List<Path> dirs = new ArrayList<>();
        for (String tcd : module.getTestClassesDirs()) {
            if (tcd != null && !tcd.isBlank()) {
                dirs.add(Path.of(tcd).toAbsolutePath().normalize());
            }
        }
        for (Path dir : dirs) {
            String normalized = dir.toString().replace('\\', '/');
            if (normalized.contains("/classes/java/")) {
                return dir;
            }
        }
        return dirs.isEmpty() ? null : dirs.get(0);
    }

    public void invalidateSessionCache() {
        stateRevision.incrementAndGet();
        sessionCache.clear();
        completionSessionCache.clear();
    }

    public void setSyncInProgress(boolean syncInProgress) {
        this.syncInProgress = syncInProgress;
    }

    public boolean isSyncInProgress() {
        return syncInProgress;
    }

    public void invalidateWorkspaceCache() {
        syncInProgress = false;
        synchronized (compileLock) {
            stateRevision.incrementAndGet();
            sessionCache.clear();
            completionSessionCache.clear();
            virtualSessionCache.clear();
            jarIsLombokProcessorCache.clear();
            jarSourceResolver.clearCache();
            parameterNameReader.clearCache();
            List<StandardJavaFileManager> toClose = new ArrayList<>(workspaceFileManagers.values());
            workspaceFileManagers.clear();
            for (StandardJavaFileManager fm : toClose) {
                try {
                    fm.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    public void prewarmWorkspaceAsync(WorkspaceContext context) {
        if (context == null) return;
        CompletableFuture.runAsync(() -> {
            List<Path> files = workspaceIndex.collectAllJavaSourceFiles(context);
            if (!files.isEmpty()) {
                try (AnalysisSession ignored = getOrCreateSession(normalizeUri(files.get(0).toUri()), context)) {
                    // Warm up workspace file manager and initial analysis cache
                } catch (Exception ignored) {
                }
            }
        });
    }

    public void openDocument(URI uri, String content) {
        URI normalized = normalizeUri(uri);
        String safeContent = content != null ? content : "";
        String prev = openDocuments.put(normalized, safeContent);
        if (prev != null) {
            if (!prev.equals(safeContent)) {
                stateRevision.incrementAndGet();
                invalidateCompletionSessionsExcept(normalized);
            }
            return;
        }
        String disk = readDiskContent(normalized);
        if (disk == null || !disk.equals(safeContent)) {
            stateRevision.incrementAndGet();
            invalidateCompletionSessionsExcept(normalized);
        }
    }

    public void updateDocument(URI uri, String content) {
        URI normalized = normalizeUri(uri);
        String safeContent = content != null ? content : "";
        String prev = openDocuments.put(normalized, safeContent);
        if (!safeContent.equals(prev)) {
            stateRevision.incrementAndGet();
            invalidateCompletionSessionsExcept(normalized);
        }
    }

    public void applyIncrementalChanges(URI uri, List<TextDocumentContentChangeEvent> changes) {
        URI normalized = normalizeUri(uri);
        openDocuments.compute(normalized, (key, existing) -> {
            String text = existing != null ? existing : readDiskContent(normalized);
            if (text == null) {
                text = "";
            }
            for (TextDocumentContentChangeEvent change : changes) {
                Range range = change.getRange();
                if (range == null) {
                    text = change.getText();
                } else {
                    int startOffset = positionToStringOffset(text, range.getStart());
                    int endOffset = positionToStringOffset(text, range.getEnd());
                    if (startOffset >= 0 && endOffset >= startOffset && endOffset <= text.length()) {
                        String repl = change.getText() != null ? change.getText() : "";
                        text = text.substring(0, startOffset) + repl + text.substring(endOffset);
                    }
                    // Ignore out-of-bounds incremental edits rather than replacing the entire file.
                }
            }
            return text;
        });
        stateRevision.incrementAndGet();
        invalidateCompletionSessionsExcept(normalized);
    }

    /**
     * Converts an LSP UTF-16 {@link Position} to a Java {@code String} char index, clamping within the
     * target line (before {@code \r} or {@code \n}) so CRLF line endings and UTF-16 surrogate pairs
     * (e.g. Emoji) stay aligned.
     */
    private static int positionToStringOffset(String text, Position pos) {
        if (pos == null || pos.getLine() < 0 || pos.getCharacter() < 0) {
            return -1;
        }
        int line = 0;
        int idx = 0;
        int len = text.length();
        while (line < pos.getLine() && idx < len) {
            if (text.charAt(idx++) == '\n') {
                line++;
            }
        }
        if (line != pos.getLine()) {
            return -1;
        }
        int lineEnd = idx;
        while (lineEnd < len) {
            char c = text.charAt(lineEnd);
            if (c == '\n' || c == '\r') {
                break;
            }
            lineEnd++;
        }
        return Math.min(lineEnd, idx + pos.getCharacter());
    }

    public String getDocumentContent(URI uri) {
        return readCurrentContent(normalizeUri(uri));
    }

    public void openVirtualDocument(URI uri, String content) {
        if (uri == null || content == null) {
            return;
        }
        virtualDocuments.put(uri, content);
        virtualSessionCache.remove(uri);
    }

    public void closeVirtualDocument(URI uri) {
        if (uri == null) {
            return;
        }
        virtualDocuments.remove(uri);
        virtualSessionCache.remove(uri);
    }

    static final String UNTITLED_SCHEME = "untitled";
    private static final Path UNTITLED_BACKING_DIR = Path.of(
            System.getProperty("java.io.tmpdir", "."), "kb-lang-untitled"
    ).toAbsolutePath().normalize();

    static boolean isVirtualUri(URI uri) {
        return uri != null && (JarSourceResolver.SCHEME.equalsIgnoreCase(uri.getScheme())
                || JarSourceResolver.CLASS_SCHEME.equalsIgnoreCase(uri.getScheme()));
    }

    static boolean isUntitledUri(String rawUri) {
        return rawUri != null && rawUri.startsWith(UNTITLED_SCHEME + ":");
    }

    static boolean isEditableUri(String rawUri) {
        return rawUri != null && (rawUri.startsWith("file:") || isUntitledUri(rawUri));
    }

    static boolean isUntitledBackingUri(URI normalizedUri) {
        if (normalizedUri == null || !"file".equalsIgnoreCase(normalizedUri.getScheme())) {
            return false;
        }
        try {
            return Path.of(normalizedUri).toAbsolutePath().normalize().startsWith(UNTITLED_BACKING_DIR);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Maps an editor document URI to an analysis URI safe for {@code Path.of(...)} and {@code javac}.
     * For {@code untitled:} buffers, produces a deterministic virtual {@code file:} URI under a
     * synthetic temp directory without touching disk (content is served from {@link #openDocuments}).
     */
    static URI resolveAnalysisUri(String rawUri) {
        if (isUntitledUri(rawUri)) {
            String suffix = rawUri.substring((UNTITLED_SCHEME + ":").length());
            String sanitized = suffix.replaceAll("[^A-Za-z0-9_]", "_");
            if (sanitized.isEmpty() || !Character.isJavaIdentifierStart(sanitized.charAt(0))) {
                sanitized = "Untitled_" + sanitized;
            }
            String hash = Integer.toHexString(rawUri.hashCode());
            String fileName = sanitized + "_" + hash + ".java";
            return UNTITLED_BACKING_DIR.resolve(fileName).toUri();
        }
        URI uri = URI.create(rawUri);
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return Path.of(uri).toAbsolutePath().normalize().toUri();
        }
        return uri;
    }

    public Map<URI, String> getOpenDocumentsSnapshot() {
        return Map.copyOf(openDocuments);
    }

    public void closeDocument(URI uri) {
        URI normalized = normalizeUri(uri);
        String removed = openDocuments.remove(normalized);
        if (removed == null) {
            return;
        }
        String disk = readDiskContent(normalized);
        if (disk == null || !disk.equals(removed)) {
            stateRevision.incrementAndGet();
        }
        completionSessionCache.remove(normalized);
    }

    /**
     * A receiver session stays valid while the user only changes the identifier after its dot. Clear it when
     * another document changes, so completion still sees fresh in-memory sibling sources.
     */
    private void invalidateCompletionSessionsExcept(URI uri) {
        completionSessionCache.keySet().removeIf(key -> !key.equals(uri));
    }

    public Map<URI, List<org.eclipse.lsp4j.Diagnostic>> diagnose(URI fileUri) {
        URI normalizedUri = normalizeUri(fileUri);
        Map<URI, List<org.eclipse.lsp4j.Diagnostic>> result = new HashMap<>();
        result.put(normalizedUri, new ArrayList<>());
        if (syncInProgress) {
            return result;
        }
        Path targetPath = Path.of(normalizedUri);
        if (!openDocuments.containsKey(normalizedUri) && !Files.isRegularFile(targetPath)) {
            return result;
        }
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return result;
            }
            Map<URI, CompilationUnitTree> unitMap = new HashMap<>();
            for (CompilationUnitTree u : session.units) {
                unitMap.put(normalizeUri(u.getSourceFile().toUri()), u);
            }
            // javac DiagnosticSource lazily mutates its internal char[] buffer and is not thread-safe
            // when multiple threads read diagnostics from the same cached AnalysisSession concurrently.
            String targetSource = readCurrentContent(normalizedUri);
            boolean aptSkipped = session.parseErrorsPresent()
                    || session.annotationProcessingFallback()
                    || hasAptBlockingErrorForUri(session.diagnostics, normalizedUri);
            LombokAptSkipContext lombokSkipCtx = aptSkipped
                    ? buildLombokAptSkipContext(session, targetSource)
                    : null;
            synchronized (session) {
                Set<Integer> errorLines = new java.util.HashSet<>();
                for (Diagnostic<? extends JavaFileObject> diag : session.diagnostics.getDiagnostics()) {
                    if (diag.getSource() == null || diag.getLineNumber() <= 0) {
                        continue;
                    }
                    URI diagUri = normalizeUri(diag.getSource().toUri());
                    // Only publish diagnostics for the target document itself; implicitly loaded SOURCE_PATH files
                    // may not have Lombok APT executed on their own transitive references and would cause ghost errors.
                    if (!diagUri.equals(normalizedUri)) {
                        continue;
                    }
                    if (lombokSkipCtx != null && isCascadingLombokDiagnostic(diag, lombokSkipCtx)) {
                        continue;
                    }
                    if (isUntitledBackingUri(normalizedUri)
                            && ("compiler.err.class.public.should.be.in.file".equals(diag.getCode())
                            || "compiler.err.class.public.should.be.declared.in.file".equals(diag.getCode()))) {
                        continue;
                    }
                    Range diagRange = computeDiagnosticRange(diag, unitMap.get(diagUri), targetSource);
                    DiagnosticSeverity severity = mapSeverity(diag.getKind());
                    if (severity == DiagnosticSeverity.Error) {
                        errorLines.add(diagRange.getStart().getLine());
                    }

                    org.eclipse.lsp4j.Diagnostic lspDiag = new org.eclipse.lsp4j.Diagnostic(
                            diagRange,
                            diag.getMessage(Locale.getDefault()),
                            severity,
                            "javac"
                    );
                    result.computeIfAbsent(diagUri, k -> new ArrayList<>()).add(lspDiag);
                }

                // Warn explicitly when module targets a newer Java version than the running backend JDK
                ModuleInfo diagModule = workspace != null
                        ? workspaceIndex.findModuleForFile(workspace, targetPath).orElse(null)
                        : null;
                String requestedJavaVer = resolveEffectiveTargetJavaVersion(workspace, diagModule);
                String requestedFeature = parseTargetJavaFeature(requestedJavaVer);
                if (requestedFeature != null) {
                    int requestedNum = Integer.parseInt(requestedFeature);
                    int backendNum = Runtime.version().feature();
                    if (requestedNum > backendNum) {
                        org.eclipse.lsp4j.Diagnostic jdkDiag = new org.eclipse.lsp4j.Diagnostic(
                                new Range(new Position(0, 0), new Position(0, 1)),
                                "Module targets Java " + requestedNum + ", but KB Java backend is running on JDK "
                                        + backendNum + ". Set kb.backend.javaHome to JDK " + requestedNum + "+ for full syntax support.",
                                DiagnosticSeverity.Warning,
                                "kb-java"
                        );
                        result.computeIfAbsent(normalizedUri, k -> new ArrayList<>()).add(jdkDiag);
                    }
                }

                // Detect package-path mismatch & unused / duplicate / redundant imports
                CompilationUnitTree targetUnit = unitMap.get(normalizedUri);
                if (targetUnit != null) {
                    Path fn = targetPath.getFileName();
                    boolean isModuleInfo = fn != null && "module-info.java".equals(fn.toString());
                    if (!isModuleInfo) {
                        resolveExpectedPackageName(normalizedUri).ifPresent(expectedPkg -> {
                            org.eclipse.lsp4j.Diagnostic pkgDiag = JavaImportManager.diagnosePackageMismatch(
                                    targetUnit, session.positions(), targetSource, expectedPkg, errorLines
                            );
                            if (pkgDiag != null) {
                                result.computeIfAbsent(normalizedUri, k -> new ArrayList<>()).add(pkgDiag);
                            }
                        });
                    }
                    if (!hasSyntaxErrorForUri(session.diagnostics, normalizedUri)) {
                        List<org.eclipse.lsp4j.Diagnostic> unusedImports = JavaImportManager.diagnoseUnusedImports(
                                targetUnit, session.positions(), targetSource, errorLines
                        );
                        if (!unusedImports.isEmpty()) {
                            result.computeIfAbsent(normalizedUri, k -> new ArrayList<>()).addAll(unusedImports);
                        }
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[kb-java-server] Diagnostics failed for " + fileUri + ": " + e);
        }
        return result;
    }

    /**
     * Returns definition links with exact {@code originSelectionRange} for the hovered source token
     * so VS Code updates Ctrl/Cmd+Hover underlines and link anchors cleanly across multiple occurrences
     * of the same symbol (e.g. multiple {@code String} references in the same file).
     */
    public List<LocationLink> goToDefinitionLinks(URI fileUri, Position position) {
        URI normalizedUri = normalizeUri(fileUri);
        Range originRange = computeOriginSelectionRange(normalizedUri, position);
        if (originRange == null || !isSingleLineRange(originRange) || !containsPosition(originRange, position)) {
            return List.of();
        }
        List<Location> locations = goToDefinition(fileUri, position);
        if (locations.isEmpty()) {
            return List.of();
        }
        List<LocationLink> links = new ArrayList<>(locations.size());
        for (Location loc : locations) {
            links.add(new LocationLink(
                    loc.getUri(),
                    loc.getRange(),
                    loc.getRange(),
                    originRange
            ));
        }
        return links;
    }

    private Range computeOriginSelectionRange(URI normalizedUri, Position position) {
        try {
            WorkspaceContext workspace = isVirtualUri(normalizedUri)
                    ? null
                    : workspaceIndex.findWorkspaceForFile(Path.of(normalizedUri)).orElse(null);
            try (AnalysisSession session = createSession(normalizedUri, workspace)) {
                if (session == null) {
                    return null;
                }
                CompilationUnitTree targetUnit = findUnit(session.units, normalizedUri);
                if (targetUnit == null) {
                    return null;
                }
                long offset = toOffset(targetUnit, position);
                if (offset < 0) {
                    return null;
                }
                TreePath nodePath = findDeepestNodeAtOffset(targetUnit, session.positions(), offset);
                if (nodePath == null) {
                    return null;
                }
                return originSelectionRangeForNode(
                        targetUnit, nodePath, session.positions(), readCurrentContent(normalizedUri), position
                );
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Range originSelectionRangeForNode(
            CompilationUnitTree unit,
            TreePath nodePath,
            SourcePositions positions,
            String sourceText,
            Position cursorPosition
    ) {
        LineMap lm = unit.getLineMap();
        if (lm == null || nodePath == null || nodePath.getLeaf() == null) {
            return null;
        }
        Tree leaf = nodePath.getLeaf();
        Range candidate = null;
        if (leaf instanceof MemberSelectTree mst) {
            candidate = findMemberIdentifierRange(unit, mst, positions, lm, sourceText, mst.getIdentifier().toString());
        } else if (leaf instanceof MemberReferenceTree mrt) {
            candidate = findMemberReferenceNameRange(unit, mrt, positions, lm, sourceText);
        } else if (leaf instanceof IdentifierTree id) {
            long start = positions.getStartPosition(unit, id);
            long end = positions.getEndPosition(unit, id);
            if (start >= 0) {
                if (end < start) {
                    end = start + id.getName().length();
                }
                Position s = offsetToPosition(lm, start);
                Position e = offsetToPosition(lm, end);
                candidate = new Range(s, e);
            }
        } else if (leaf instanceof ClassTree ct) {
            String simpleName = ct.getSimpleName().toString();
            candidate = findDeclNameRangeStrict(unit, ct, positions, lm, sourceText, simpleName);
        } else if (leaf instanceof MethodTree mt) {
            String rawName = mt.getName().toString();
            String effectiveName = "<init>".equals(rawName) ? findEnclosingClassName(nodePath) : rawName;
            candidate = findDeclNameRangeStrict(unit, mt, positions, lm, sourceText, effectiveName);
        } else if (leaf instanceof VariableTree vt) {
            candidate = findDeclNameRangeStrict(unit, vt, positions, lm, sourceText, vt.getName().toString());
        }
        if (candidate == null || !isSingleLineRange(candidate)) {
            return null;
        }
        if (cursorPosition != null && !containsPosition(candidate, cursorPosition)) {
            return null;
        }
        return candidate;
    }

    private static boolean isSingleLineRange(Range r) {
        return r != null && r.getStart() != null && r.getEnd() != null
                && r.getStart().getLine() == r.getEnd().getLine()
                && r.getEnd().getCharacter() > r.getStart().getCharacter();
    }

    private static boolean containsPosition(Range r, Position p) {
        if (r == null || p == null || r.getStart() == null || r.getEnd() == null) {
            return false;
        }
        if (p.getLine() < r.getStart().getLine() || p.getLine() > r.getEnd().getLine()) {
            return false;
        }
        if (p.getLine() == r.getStart().getLine() && p.getCharacter() < r.getStart().getCharacter()) {
            return false;
        }
        if (p.getLine() == r.getEnd().getLine() && p.getCharacter() > r.getEnd().getCharacter()) {
            return false;
        }
        return true;
    }

    public List<Location> goToDefinition(URI fileUri, Position position) {
        URI normalizedUri = normalizeUri(fileUri);
        WorkspaceContext workspace = isVirtualUri(normalizedUri)
                ? null
                : workspaceIndex.findWorkspaceForFile(Path.of(normalizedUri)).orElse(null);

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return List.of();
            }

            CompilationUnitTree targetUnit = findUnit(session.units, normalizedUri);
            if (targetUnit == null) {
                return List.of();
            }

            long offset = toOffset(targetUnit, position);
            if (offset < 0) {
                return List.of();
            }

            TreePath nodePath = findDeepestNodeAtOffset(targetUnit, session.positions(), offset);
            if (nodePath == null) {
                return List.of();
            }

            Element resolvedElement = resolveElement(session.trees, session.elements, nodePath);
            if (resolvedElement == null) {
                return List.of();
            }

            // Case 0: Symbol is synthesized from an uncompiled Kotlin file via CrossLanguageBridge VirtualJavaStub
            Optional<Location> kotlinStubLoc = resolveKotlinStubLocation(session, resolvedElement);
            if (kotlinStubLoc.isPresent()) {
                return List.of(kotlinStubLoc.get());
            }

            // Case 1: Symbol is defined in a workspace .java source file
            TreePath declPath = session.trees.getPath(resolvedElement);
            if (declPath == null && resolvedElement.getKind() == ElementKind.CONSTRUCTOR
                    && resolvedElement.getEnclosingElement() != null) {
                // Implicit default constructor of a workspace class has no MethodTree; fall back to class declaration
                declPath = session.trees.getPath(resolvedElement.getEnclosingElement());
            }
            if (declPath != null) {
                CompilationUnitTree declUnit = declPath.getCompilationUnit();
                if (declUnit.getSourceFile() instanceof InMemorySourceFileManager.VirtualStubJavaFileObject stubJfo) {
                    VirtualJavaStub stub = stubJfo.stub();
                    String symbolName = resolvedElement.getKind() == ElementKind.CONSTRUCTOR
                            ? resolvedElement.getEnclosingElement().getSimpleName().toString()
                            : resolvedElement.getSimpleName().toString();
                    int line = stub.symbolLines() != null
                            ? stub.symbolLines().getOrDefault(symbolName, 0)
                            : 0;
                    Range ktRange = new Range(new Position(line, 0), new Position(line, 0));
                    return List.of(new Location(stub.originKotlinUri().toString(), ktRange));
                }

                // If Lombok/APT generated a synthetic getter/setter (e.g. setVar -> var), jump to the field declaration
                Optional<Location> lombokFieldLoc = resolveLombokGeneratedFieldLocation(session, resolvedElement, declPath);
                if (lombokFieldLoc.isPresent()) {
                    return List.of(lombokFieldLoc.get());
                }

                URI declSourceUri = normalizeUri(declUnit.getSourceFile().toUri());
                // If decl is inside the current virtual document, map its URI back to the kb-jar:// URI
                URI effectiveDeclUri = isVirtualUri(normalizedUri) && "string".equalsIgnoreCase(declSourceUri.getScheme())
                        ? normalizedUri
                        : declSourceUri;
                String declText = readCurrentContent(effectiveDeclUri);
                LineMap lm = declUnit.getLineMap();
                String declName = resolvedElement.getKind() == ElementKind.CONSTRUCTOR
                        ? resolvedElement.getEnclosingElement().getSimpleName().toString()
                        : resolvedElement.getSimpleName().toString();
                if (declPath.getLeaf() instanceof ClassTree
                        || declPath.getLeaf() instanceof MethodTree
                        || declPath.getLeaf() instanceof VariableTree) {
                    Range nameRange = findDeclNameRange(
                            declUnit, declPath.getLeaf(), session.positions(), lm, declText, declName);
                    return List.of(new Location(effectiveDeclUri.toString(), nameRange));
                }
                long startPos = session.positions().getStartPosition(declUnit, declPath.getLeaf());
                long endPos = session.positions().getEndPosition(declUnit, declPath.getLeaf());
                if (startPos >= 0) {
                    Position start = offsetToPosition(lm, startPos);
                    Position end = endPos >= startPos ? offsetToPosition(lm, endPos) : start;
                    return List.of(new Location(effectiveDeclUri.toString(), new Range(start, end)));
                }
            } else if (resolvedElement instanceof ExecutableElement exec) {
                Optional<Location> lombokFallback = resolveLombokFieldByEnclosingClass(session, exec);
                if (lombokFallback.isPresent()) {
                    return List.of(lombokFallback.get());
                }
            }

            // Case 1b: Symbol is in another workspace .java file loaded lazily via SOURCE_PATH
            Optional<Location> wsSourceLoc = resolveWorkspaceSourceLocation(session, resolvedElement);
            if (wsSourceLoc.isPresent()) {
                return List.of(wsSourceLoc.get());
            }

            // Case 2: Symbol is in a third-party JAR or JDK module
            Optional<Location> externalLoc = resolveExternalLocation(session, resolvedElement);
            return externalLoc.map(List::of).orElse(List.of());

        } catch (Exception e) {
            System.err.println("[kb-java-server] goToDefinition failed: " + e.getMessage());
            return List.of();
        }
    }

    public Hover hover(URI fileUri, Position position) {
        URI normalizedUri = normalizeUri(fileUri);
        WorkspaceContext workspace = isVirtualUri(normalizedUri)
                ? null
                : workspaceIndex.findWorkspaceForFile(Path.of(normalizedUri)).orElse(null);

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return null;
            }
            CompilationUnitTree targetUnit = findUnit(session.units, normalizedUri);
            if (targetUnit == null) {
                return null;
            }
            long offset = toOffset(targetUnit, position);
            if (offset < 0) {
                return null;
            }
            TreePath nodePath = findDeepestNodeAtOffset(targetUnit, session.positions(), offset);
            if (nodePath == null) {
                return null;
            }
            if (nodePath.getLeaf() instanceof LiteralTree lit
                    && lit.getKind() == Tree.Kind.STRING_LITERAL
                    && lit.getValue() instanceof String strVal) {
                Hover cronHover = buildCronLiteralHover(targetUnit, nodePath, lit, strVal, session.positions());
                if (cronHover != null) {
                    return cronHover;
                }
            }
            Element element = resolveElement(session.trees, session.elements, nodePath);
            if (element == null) {
                return null;
            }

            String signature = formatElementSignature(session, element);
            StringBuilder md = new StringBuilder();
            md.append("```java\n").append(signature).append("\n```");

            if (element instanceof VariableElement ve && ve.getConstantValue() instanceof String constStr) {
                java.time.ZoneId zone = InlayHintProvider.extractScheduledZone(nodePath);
                CronExpressionAnalyzer.Dialect dialect = InlayHintProvider.detectCronDialect(nodePath);
                CronExpressionAnalyzer.analyzeStandalone(constStr, dialect, zone, null, 5)
                        .ifPresent(analysis -> md.append("\n\n---\n\n").append(analysis.toHoverMarkdown()));
            }

            TreePath declPath = session.trees.getPath(element);
            if (declPath != null) {
                String doc = session.trees.getDocComment(declPath);
                if (doc != null && !doc.isBlank()) {
                    md.append("\n\n---\n\n").append(doc.strip());
                }
            } else {
                Optional<Location> wsSourceLoc = resolveWorkspaceSourceLocation(session, element);
                if (wsSourceLoc.isPresent()) {
                    String wsSrc = readCurrentContent(normalizeUri(URI.create(wsSourceLoc.get().getUri())));
                    String wsDoc = extractJavadocBeforeLine(wsSrc, wsSourceLoc.get().getRange().getStart().getLine());
                    if (wsDoc != null && !wsDoc.isBlank()) {
                        md.append("\n\n---\n\n").append(wsDoc);
                    }
                } else {
                    // Extract Javadoc only from real -sources.jar / src.zip (never decompile on hover)
                    resolveExternalJavadocFast(session, element).ifPresent(extDoc -> {
                        if (!extDoc.isBlank()) {
                            md.append("\n\n---\n\n").append(extDoc);
                        }
                    });
                }
            }

            Range hoverRange = originSelectionRangeForNode(
                    targetUnit, nodePath, session.positions(), readCurrentContent(normalizedUri), position
            );
            if (hoverRange == null) {
                return null;
            }
            return new Hover(new MarkupContent(MarkupKind.MARKDOWN, md.toString()), hoverRange);
        } catch (Exception e) {
            System.err.println("[kb-java-server] hover failed: " + e.getMessage());
            return null;
        }
    }

    private static Hover buildCronLiteralHover(
            CompilationUnitTree unit,
            TreePath nodePath,
            LiteralTree lit,
            String strVal,
            SourcePositions positions
    ) {
        java.time.ZoneId zone = InlayHintProvider.extractScheduledZone(nodePath);
        CronExpressionAnalyzer.Dialect dialect = InlayHintProvider.detectCronDialect(nodePath);
        Optional<CronExpressionAnalyzer.CronAnalysis> analysisOpt =
                CronExpressionAnalyzer.analyzeStandalone(strVal, dialect, zone, null, 5);
        if (analysisOpt.isEmpty()) {
            return null;
        }
        long start = positions.getStartPosition(unit, lit);
        long end = positions.getEndPosition(unit, lit);
        if (start < 0 || end <= start) {
            return null;
        }
        LineMap lm = unit.getLineMap();
        Range range = new Range(offsetToPosition(lm, start), offsetToPosition(lm, end));
        return new Hover(new MarkupContent(MarkupKind.MARKDOWN, analysisOpt.get().toHoverMarkdown()), range);
    }

    public List<Location> references(URI fileUri, Position position, boolean includeDeclaration) {
        URI normalizedUri = normalizeUri(fileUri);
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);

        try {
            String targetName;
            try (AnalysisSession initial = createSession(normalizedUri, workspace)) {
                if (initial == null) {
                    return List.of();
                }
                Element initialTarget = findElementAt(initial, normalizedUri, position);
                if (initialTarget == null) {
                    return List.of();
                }
                targetName = initialTarget.getKind() == ElementKind.CONSTRUCTOR
                        ? initialTarget.getEnclosingElement().getSimpleName().toString()
                        : initialTarget.getSimpleName().toString();
            }

            List<Path> candidateFiles = workspace != null
                    ? prefilterWorkspaceFilesContaining(workspace, targetPath, targetName)
                    : List.of(targetPath);

            try (AnalysisSession session = createMultiFileSession(normalizedUri, candidateFiles, workspace)) {
                if (session == null) {
                    return List.of();
                }
                Element target = findElementAt(session, normalizedUri, position);
                if (target == null) {
                    return List.of();
                }

                List<Location> locations = new ArrayList<>();
                for (CompilationUnitTree unit : session.units) {
                    String unitUri = unit.getSourceFile().toUri().toString();
                    String unitText = readCurrentContent(normalizeUri(unit.getSourceFile().toUri()));
                    LineMap lm = unit.getLineMap();

                    new TreePathScanner<Void, Void>() {
                        @Override
                        public Void visitIdentifier(IdentifierTree node, Void unused) {
                            if (node.getName().toString().equals(targetName)) {
                                Element el = session.trees.getElement(getCurrentPath());
                                if (matchesReferenceTarget(session.elements, target, el)) {
                                    Range r = toRange(unit, node, session.positions(), lm);
                                    locations.add(new Location(unitUri, r));
                                }
                            }
                            return super.visitIdentifier(node, unused);
                        }

                        @Override
                        public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                            if (node.getIdentifier().toString().equals(targetName)) {
                                Element el = session.trees.getElement(getCurrentPath());
                                if (matchesReferenceTarget(session.elements, target, el)) {
                                    Range r = findMemberIdentifierRange(unit, node, session.positions(), lm, unitText, targetName);
                                    locations.add(new Location(unitUri, r));
                                }
                            }
                            return super.visitMemberSelect(node, unused);
                        }

                        @Override
                        public Void visitMemberReference(MemberReferenceTree node, Void unused) {
                            boolean matchesName = node.getMode() == MemberReferenceTree.ReferenceMode.INVOKE
                                    ? node.getName().toString().equals(targetName)
                                    : target.getKind() == ElementKind.CONSTRUCTOR;
                            if (matchesName) {
                                Element el = resolveElement(session.trees, session.elements, getCurrentPath());
                                if (matchesReferenceTarget(session.elements, target, el)) {
                                    Range r = findMemberReferenceNameRange(unit, node, session.positions(), lm, unitText);
                                    if (r != null) {
                                        locations.add(new Location(unitUri, r));
                                    }
                                }
                            }
                            return super.visitMemberReference(node, unused);
                        }

                        @Override
                        public Void visitClass(ClassTree node, Void unused) {
                            if (includeDeclaration && node.getSimpleName().toString().equals(targetName)) {
                                Element el = session.trees.getElement(getCurrentPath());
                                if (target.equals(el)) {
                                    locations.add(new Location(unitUri,
                                            findDeclNameRange(unit, node, session.positions(), lm, unitText, targetName)));
                                }
                            }
                            return super.visitClass(node, unused);
                        }

                        @Override
                        public Void visitMethod(MethodTree node, Void unused) {
                            String mName = "<init>".equals(node.getName().toString())
                                    ? findEnclosingClassName(getCurrentPath())
                                    : node.getName().toString();
                            if (targetName.equals(mName)) {
                                Element el = session.trees.getElement(getCurrentPath());
                                boolean isDecl = target.equals(el);
                                boolean isOverride = !isDecl && matchesReferenceTarget(session.elements, target, el);
                                if ((includeDeclaration && isDecl) || isOverride) {
                                    locations.add(new Location(unitUri,
                                            findDeclNameRange(unit, node, session.positions(), lm, unitText, targetName)));
                                }
                            }
                            return super.visitMethod(node, unused);
                        }

                        @Override
                        public Void visitVariable(VariableTree node, Void unused) {
                            if (includeDeclaration && node.getName().toString().equals(targetName)) {
                                Element el = session.trees.getElement(getCurrentPath());
                                if (target.equals(el)) {
                                    locations.add(new Location(unitUri,
                                            findDeclNameRange(unit, node, session.positions(), lm, unitText, targetName)));
                                }
                            }
                            return super.visitVariable(node, unused);
                        }
                    }.scan(unit, null);
                }
                return deduplicateLocations(locations);
            }
        } catch (Exception e) {
            System.err.println("[kb-java-server] references failed: " + e.getMessage());
            return List.of();
        }
    }

    public List<Location> implementation(URI fileUri, Position position) {
        URI normalizedUri = normalizeUri(fileUri);
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);

        try {
            String searchToken;
            try (AnalysisSession initial = createSession(normalizedUri, workspace)) {
                if (initial == null) {
                    return List.of();
                }
                Element initialTarget = findElementAt(initial, normalizedUri, position);
                if (initialTarget == null) {
                    return List.of();
                }
                searchToken = initialTarget.getSimpleName().toString();
            }

            List<Path> candidateFiles = workspace != null
                    ? prefilterWorkspaceFilesContaining(workspace, targetPath, searchToken)
                    : List.of(targetPath);

            try (AnalysisSession session = createMultiFileSession(normalizedUri, candidateFiles, workspace)) {
                if (session == null) {
                    return List.of();
                }
                Element target = findElementAt(session, normalizedUri, position);
                if (target == null) {
                    return List.of();
                }

                List<Location> locations = new ArrayList<>();
                Types types = session.types();

                for (CompilationUnitTree unit : session.units) {
                    String unitUri = unit.getSourceFile().toUri().toString();
                    String unitText = readCurrentContent(normalizeUri(unit.getSourceFile().toUri()));
                    LineMap lm = unit.getLineMap();

                    new TreePathScanner<Void, Void>() {
                        @Override
                        public Void visitClass(ClassTree node, Void unused) {
                            if (target instanceof TypeElement targetType) {
                                Element el = session.trees.getElement(getCurrentPath());
                                if (el instanceof TypeElement candidate && !candidate.equals(targetType)) {
                                    if (types.isSubtype(types.erasure(candidate.asType()), types.erasure(targetType.asType()))) {
                                        locations.add(new Location(unitUri,
                                                findDeclNameRange(unit, node, session.positions(), lm, unitText,
                                                        node.getSimpleName().toString())));
                                    }
                                }
                            }
                            return super.visitClass(node, unused);
                        }

                        @Override
                        public Void visitMethod(MethodTree node, Void unused) {
                            if (target instanceof ExecutableElement targetMethod
                                    && targetMethod.getEnclosingElement() instanceof TypeElement ownerType) {
                                Element el = session.trees.getElement(getCurrentPath());
                                if (el instanceof ExecutableElement candidate
                                        && !candidate.equals(targetMethod)
                                        && candidate.getEnclosingElement() instanceof TypeElement candidateOwner) {
                                    if (session.elements.overrides(candidate, targetMethod, candidateOwner)
                                            && types.isSubtype(types.erasure(candidateOwner.asType()),
                                                    types.erasure(ownerType.asType()))) {
                                        locations.add(new Location(unitUri,
                                                findDeclNameRange(unit, node, session.positions(), lm, unitText,
                                                        node.getName().toString())));
                                    }
                                }
                            }
                            return super.visitMethod(node, unused);
                        }
                    }.scan(unit, null);
                }
                return deduplicateLocations(locations);
            }
        } catch (Exception e) {
            System.err.println("[kb-java-server] implementation failed: " + e.getMessage());
            return List.of();
        }
    }

    public Range prepareRename(URI fileUri, Position position) {
        URI normalizedUri = normalizeUri(fileUri);
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return null;
            }
            CompilationUnitTree unit = findUnit(session.units, normalizedUri);
            if (unit == null) {
                return null;
            }
            long offset = toOffset(unit, position);
            if (offset < 0) {
                return null;
            }
            TreePath path = findDeepestNodeAtOffset(unit, session.positions(), offset);
            if (path == null) {
                return null;
            }
            Element el = resolveElement(session.trees, session.elements, path);
            if (el == null) {
                return null;
            }
            if (session.trees.getPath(el) == null && resolveWorkspaceSourceLocation(session, el).isEmpty()) {
                return null; // Cannot rename external library symbols
            }
            String unitText = readCurrentContent(normalizedUri);
            LineMap lm = unit.getLineMap();
            Tree leaf = path.getLeaf();
            if (leaf instanceof IdentifierTree) {
                return toRange(unit, leaf, session.positions(), lm);
            }
            if (leaf instanceof MemberSelectTree ms) {
                return findMemberIdentifierRange(unit, ms, session.positions(), lm, unitText,
                        ms.getIdentifier().toString());
            }
            if (leaf instanceof MemberReferenceTree mr && mr.getMode() == MemberReferenceTree.ReferenceMode.INVOKE) {
                return findMemberReferenceNameRange(unit, mr, session.positions(), lm, unitText);
            }
            String name = el.getSimpleName().toString();
            return findDeclNameRange(unit, leaf, session.positions(), lm, unitText, name);
        } catch (Exception e) {
            return null;
        }
    }

    public WorkspaceEdit rename(URI fileUri, Position position, String newName) {
        if (newName == null || newName.isBlank()) {
            return new WorkspaceEdit();
        }
        List<Location> refs = references(fileUri, position, true);
        Map<String, List<TextEdit>> changes = new java.util.LinkedHashMap<>();
        for (Location loc : refs) {
            changes.computeIfAbsent(loc.getUri(), k -> new ArrayList<>())
                    .add(new TextEdit(loc.getRange(), newName));
        }

        RenameFile fileRename = buildTopLevelClassFileRename(fileUri, position, newName);
        if (fileRename != null) {
            List<Either<TextDocumentEdit, ResourceOperation>> docChanges = new ArrayList<>();
            for (Map.Entry<String, List<TextEdit>> entry : changes.entrySet()) {
                VersionedTextDocumentIdentifier docId = new VersionedTextDocumentIdentifier(entry.getKey(), null);
                docChanges.add(Either.forLeft(new TextDocumentEdit(docId, entry.getValue())));
            }
            docChanges.add(Either.forRight(fileRename));
            WorkspaceEdit edit = new WorkspaceEdit();
            edit.setDocumentChanges(docChanges);
            return edit;
        }
        return new WorkspaceEdit(changes);
    }

    private RenameFile buildTopLevelClassFileRename(URI fileUri, Position position, String newName) {
        if (!isValidJavaIdentifier(newName)) {
            return null;
        }
        URI normalizedUri = normalizeUri(fileUri);
        if (isVirtualUri(normalizedUri) || !"file".equalsIgnoreCase(normalizedUri.getScheme())) {
            return null;
        }
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);
        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return null;
            }
            CompilationUnitTree unit = findUnit(session.units, normalizedUri);
            if (unit == null) {
                return null;
            }
            long offset = toOffset(unit, position);
            if (offset < 0) {
                return null;
            }
            TreePath path = findDeepestNodeAtOffset(unit, session.positions(), offset);
            if (path == null) {
                return null;
            }
            Element el = resolveElement(session.trees, session.elements, path);
            if (!(el instanceof TypeElement typeEl)) {
                return null;
            }
            // Only rename the file for top-level type declarations (enclosing element is PackageElement)
            if (typeEl.getEnclosingElement() == null
                    || typeEl.getEnclosingElement().getKind() != ElementKind.PACKAGE) {
                return null;
            }
            TreePath declPath = session.trees.getPath(typeEl);
            URI declUri;
            if (declPath != null && declPath.getCompilationUnit() != null
                    && declPath.getCompilationUnit().getSourceFile() != null) {
                declUri = normalizeUri(declPath.getCompilationUnit().getSourceFile().toUri());
            } else {
                Optional<Location> wsLoc = resolveWorkspaceSourceLocation(session, typeEl);
                if (wsLoc.isEmpty()) {
                    return null;
                }
                declUri = normalizeUri(URI.create(wsLoc.get().getUri()));
            }
            if (!"file".equalsIgnoreCase(declUri.getScheme())) {
                return null;
            }
            Path declPathFs = Path.of(declUri);
            Path fileNamePath = declPathFs.getFileName();
            if (fileNamePath == null) {
                return null;
            }
            String fileName = fileNamePath.toString();
            String oldSimpleName = typeEl.getSimpleName().toString();
            if (!fileName.equals(oldSimpleName + ".java") || oldSimpleName.equals(newName)) {
                return null;
            }
            Path newPath = declPathFs.resolveSibling(newName + ".java");
            if (Files.exists(newPath)) {
                return null;
            }
            return new RenameFile(declUri.toString(), newPath.toAbsolutePath().normalize().toUri().toString());
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isValidJavaIdentifier(String name) {
        if (name == null || name.isEmpty() || !Character.isJavaIdentifierStart(name.charAt(0))) {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            if (!Character.isJavaIdentifierPart(name.charAt(i))) {
                return false;
            }
        }
        return !JAVA_KEYWORDS.contains(name);
    }

    public List<SymbolInformation> workspaceSymbols(String query) {
        List<GlobalClassIndex.ClassEntry> entries = globalClassIndex.searchWorkspaceSymbols(query, 50);
        List<SymbolInformation> result = new ArrayList<>(entries.size());
        for (GlobalClassIndex.ClassEntry entry : entries) {
            Location loc = new Location(entry.locationUri(), new Range(new Position(0, 0), new Position(0, 0)));
            SymbolInformation si = new SymbolInformation(entry.simpleName(), SymbolKind.Class, loc, entry.packageName());
            result.add(si);
        }
        return result;
    }

    public SignatureHelp signatureHelp(URI fileUri, Position position) {
        URI normalizedUri = normalizeUri(fileUri);
        if (isVirtualUri(normalizedUri)) {
            return new SignatureHelp(List.of(), 0, 0);
        }
        String source = readCurrentContent(normalizedUri);
        if (source == null) {
            return new SignatureHelp(List.of(), 0, 0);
        }
        int cursorOffset = positionToStringOffset(source, position);
        CallParenInfo parenInfo = cursorOffset >= 0 ? findEnclosingCallOpenParen(source, cursorOffset) : null;
        int fallbackActiveParam = parenInfo != null ? parenInfo.commaCount() : 0;

        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            SignatureHelp direct = resolveSignatureHelpInSession(session, normalizedUri, position, parenInfo, fallbackActiveParam);
            if (direct != null && !direct.getSignatures().isEmpty()) {
                return direct;
            }
        } catch (Exception e) {
            System.err.println("[kb-java-server] signatureHelp failed: " + e.getMessage());
        }

        // Fallback for incomplete calls while typing (e.g. `obj.method(` or `obj.method()` without `;`)
        if (parenInfo != null && cursorOffset >= 0 && cursorOffset <= source.length()) {
            String restOfLine = extractRestOfLine(source, cursorOffset);
            String trimmedRest = restOfLine.stripLeading();
            String patched;
            if (trimmedRest.startsWith(")")) {
                // Closing `)` already exists on this line; only append `;` at end of line if missing
                int lineEnd = source.indexOf('\n', cursorOffset);
                int insertAt = lineEnd < 0 ? source.length() : lineEnd;
                patched = restOfLine.stripTrailing().endsWith(";")
                        ? source
                        : source.substring(0, insertAt) + ";" + source.substring(insertAt);
            } else {
                String closing = restOfLine.isBlank() ? ");" : ")";
                patched = source.substring(0, cursorOffset) + closing + source.substring(cursorOffset);
            }
            try (AnalysisSession patchedSession = createSessionWithOverride(normalizedUri, patched, workspace)) {
                SignatureHelp fromPatched = resolveSignatureHelpInSession(
                        patchedSession, normalizedUri, position, parenInfo, fallbackActiveParam);
                if (fromPatched != null && !fromPatched.getSignatures().isEmpty()) {
                    return fromPatched;
                }
            } catch (Exception e) {
                System.err.println("[kb-java-server] signatureHelp patched fallback failed: " + e.getMessage());
            }
        }
        return new SignatureHelp(List.of(), 0, 0);
    }

    private record CallParenInfo(int openParenOffset, int commaCount) {
    }

    private static CallParenInfo findEnclosingCallOpenParen(String source, int cursorOffset) {
        int pos = Math.min(cursorOffset, source.length()) - 1;
        int parenDepth = 0;
        int bracketDepth = 0;
        int braceDepth = 0;
        int commas = 0;
        while (pos >= 0) {
            char c = source.charAt(pos);
            if (c == '"' || c == '\'') {
                char quote = c;
                pos--;
                while (pos >= 0) {
                    if (source.charAt(pos) == quote && (pos == 0 || source.charAt(pos - 1) != '\\')) {
                        break;
                    }
                    pos--;
                }
                pos--;
                continue;
            }
            if (c == ')') {
                parenDepth++;
            } else if (c == '(') {
                if (parenDepth == 0 && bracketDepth == 0 && braceDepth == 0) {
                    return new CallParenInfo(pos, commas);
                }
                if (parenDepth > 0) {
                    parenDepth--;
                }
            } else if (c == ']') {
                bracketDepth++;
            } else if (c == '[' && bracketDepth > 0) {
                bracketDepth--;
            } else if (c == '}') {
                braceDepth++;
            } else if (c == '{') {
                if (braceDepth == 0) {
                    return null;
                }
                braceDepth--;
            } else if (c == ';' && parenDepth == 0 && bracketDepth == 0 && braceDepth == 0) {
                return null;
            } else if (c == ',' && parenDepth == 0 && bracketDepth == 0 && braceDepth == 0) {
                commas++;
            }
            pos--;
        }
        return null;
    }

    private static String extractRestOfLine(String source, int offset) {
        int nl = source.indexOf('\n', offset);
        return nl < 0 ? source.substring(offset) : source.substring(offset, nl);
    }

    private SignatureHelp resolveSignatureHelpInSession(
            AnalysisSession session,
            URI normalizedUri,
            Position position,
            CallParenInfo parenInfo,
            int fallbackActiveParam
    ) {
        if (session == null) {
            return null;
        }
        CompilationUnitTree targetUnit = findUnit(session.units, normalizedUri);
        if (targetUnit == null) {
            return null;
        }
        long offset = toOffset(targetUnit, position);
        if (offset < 0) {
            return null;
        }

        TreePath nodePath = findDeepestNodeAtOffset(targetUnit, session.positions(), offset);
        TreePath callPath = findEnclosingCall(nodePath);
        if (callPath == null && parenInfo != null && parenInfo.openParenOffset() >= 0) {
            nodePath = findDeepestNodeAtOffset(targetUnit, session.positions(), parenInfo.openParenOffset());
            callPath = findEnclosingCall(nodePath);
            if (callPath == null && parenInfo.openParenOffset() > 0) {
                nodePath = findDeepestNodeAtOffset(targetUnit, session.positions(), parenInfo.openParenOffset() - 1);
                callPath = findEnclosingCall(nodePath);
            }
        }
        if (callPath == null) {
            return null;
        }

        TypeElement enclosingClass = findEnclosingTypeElement(session.trees, callPath);
        Element callElement = session.trees.getElement(callPath);
        ExecutableElement matchedExec = callElement instanceof ExecutableElement ex ? ex : null;

        List<ExecutableElement> overloads;
        Tree callLeaf = callPath.getLeaf();
        if (callLeaf instanceof NewClassTree nc) {
            TypeElement targetType = resolveNewClassTypeElement(session, callPath, nc, callElement);
            if (targetType == null) {
                return null;
            }
            boolean sameClass = enclosingClass != null && enclosingClass.equals(targetType);
            overloads = collectConstructorOverloads(targetType, sameClass);
        } else if (callLeaf instanceof MethodInvocationTree mi) {
            if (matchedExec != null && matchedExec.getEnclosingElement() instanceof TypeElement owner) {
                boolean sameClass = enclosingClass != null && enclosingClass.equals(owner);
                overloads = collectMethodOverloads(session.elements, owner,
                        matchedExec.getSimpleName().toString(), sameClass, false);
            } else {
                overloads = resolveUnattributedMethodOverloads(session, callPath, mi, enclosingClass);
            }
        } else {
            return null;
        }

        if (overloads.isEmpty()) {
            return null;
        }

        int activeParam = parenInfo != null
                ? fallbackActiveParam
                : countActiveParameter(targetUnit, session.positions(), callLeaf, offset);
        List<SignatureInformation> signatures = new ArrayList<>(overloads.size());
        int activeSig = -1;

        for (int i = 0; i < overloads.size(); i++) {
            ExecutableElement candidate = overloads.get(i);
            if (matchedExec != null && candidate.equals(matchedExec)) {
                activeSig = i;
            }
            signatures.add(toSignatureInformation(session, candidate));
        }
        if (activeSig < 0) {
            for (int i = 0; i < overloads.size(); i++) {
                int paramCount = overloads.get(i).getParameters().size();
                if (paramCount > activeParam || (activeParam == 0 && paramCount == 0)) {
                    activeSig = i;
                    break;
                }
            }
            if (activeSig < 0) {
                activeSig = 0;
            }
        }

        return new SignatureHelp(signatures, activeSig, activeParam);
    }

    private AnalysisSession createSessionWithOverride(
            URI targetUri,
            String overrideContent,
            WorkspaceContext workspace
    ) throws IOException {
        String wsKey = analysisScopeKey(workspace, targetUri);
        synchronized (compileLock) {
            Map<URI, String> documentSnapshot = new java.util.HashMap<>(openDocuments);
            documentSnapshot.put(targetUri, overrideContent);
            return createSessionFresh(targetUri, workspace, wsKey, null, documentSnapshot);
        }
    }

    public List<CompletionItem> complete(URI fileUri, Position position) {
        return complete(fileUri, position, false);
    }

    public List<CompletionItem> complete(URI fileUri, Position position, boolean openParenTriggerOnly) {
        URI normalizedUri = normalizeUri(fileUri);
        String source = readCurrentContent(normalizedUri);
        if (source == null) {
            return List.of();
        }

        String[] lines = source.split("\n", -1);
        int lineIdx = position.getLine();
        if (lineIdx < 0 || lineIdx >= lines.length) {
            return List.of();
        }
        String rawLine = lines[lineIdx];
        String lineText = rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
        int col = Math.min(Math.max(0, position.getCharacter()), lineText.length());
        String beforeCursor = lineText.substring(0, col);

        if (openParenTriggerOnly) {
            List<CompletionItem> attrItems = completeAnnotationAttributes(
                    normalizedUri, source, position, lineIdx, col, lineText
            );
            return attrItems != null ? attrItems : List.of();
        }

        // Check for package declaration completion: `package |` or `package com.ex|`
        List<CompletionItem> packageItems = completePackageDeclaration(normalizedUri, lineIdx, lineText, beforeCursor);
        if (packageItems != null) {
            return packageItems;
        }

        // Check for @ annotation completion: @<prefix>
        int atIdx = findAnnotationAtIndex(beforeCursor);
        if (atIdx >= 0 && !isOffsetInsideStringOrComment(source, lineIdx, atIdx)) {
            String prefix = beforeCursor.substring(atIdx + 1);
            return completeAnnotations(normalizedUri, source, prefix);
        }

        // Check for method reference completion: <expr>::<prefix>
        int colonIdx = findMemberReferenceColonIndex(beforeCursor);
        if (colonIdx > 0 && !isOffsetInsideStringOrComment(source, lineIdx, colonIdx)) {
            String prefix = beforeCursor.substring(colonIdx + 2);
            return completeMethodReferences(normalizedUri, source, lineIdx, colonIdx, prefix);
        }

        // Check for member completion & IDEA postfix completion: <expr>.<prefix>
        int dotIdx = findMemberDotIndex(beforeCursor);
        if (dotIdx > 0 && !isOffsetInsideStringOrComment(source, lineIdx, dotIdx)
                && !isNumericDecimalDot(beforeCursor, dotIdx)) {
            String prefix = beforeCursor.substring(dotIdx + 1);
            List<CompletionItem> members = completeMembers(normalizedUri, source, lineIdx, dotIdx, prefix);
            List<CompletionItem> postfix = PostfixCompletionProvider.provide(lineText, lineIdx, dotIdx, prefix);
            if (postfix.isEmpty()) {
                return members;
            }
            List<CompletionItem> combined = new ArrayList<>(members.size() + postfix.size());
            combined.addAll(members);
            combined.addAll(postfix);
            return combined;
        }

        // Check for annotation attribute completion inside `@Anno(<cursor>)` / `@Anno(cron = "", fix<cursor>)`
        List<CompletionItem> annoAttrItems = completeAnnotationAttributes(
                normalizedUri, source, position, lineIdx, col, lineText
        );
        if (annoAttrItems != null && (!annoAttrItems.isEmpty() || extractTrailingIdentifier(beforeCursor).isEmpty())) {
            return annoAttrItems;
        }

        // IDEA-style type-driven variable name suggestions + scope/class/keyword completion
        String prefix = extractTrailingIdentifier(beforeCursor);
        String afterCursor = lineText.substring(col);
        int wordStart = col - prefix.length();
        int wordEnd = col;
        if (!prefix.isEmpty()) {
            while (wordEnd < lineText.length() && Character.isJavaIdentifierPart(lineText.charAt(wordEnd))) {
                wordEnd++;
            }
        }
        Range identifierRange = !prefix.isEmpty()
                ? new Range(new Position(lineIdx, wordStart), new Position(lineIdx, wordEnd))
                : null;
        String afterWordRest = lineText.substring(wordEnd);
        String beforePrefix = beforeCursor.substring(0, beforeCursor.length() - prefix.length());

        // Type declaration name slot (e.g. `public class Foo|`, `interface Bar|`, `enum Baz|`, `record Qux|`):
        // never suggest global classes with auto-import (which could self-import the declared class) or variable names.
        if (isTypeDeclarationNameContext(beforePrefix)) {
            return completeTypeDeclarationName(normalizedUri, prefix, identifierRange, afterWordRest);
        }

        boolean isAfterNew = beforePrefix.matches(".*\\bnew\\s+$");
        if (!isAfterNew) {
            String precedingType = VariableNameSuggester.extractPrecedingTypeName(beforeCursor, afterCursor);
            if (precedingType != null && !isKnownTypeForCompletion(normalizedUri, source, precedingType)) {
                // Preceding type does not exist: do not fabricate camelCase variable names or unrelated completions.
                return List.of();
            }
        }
        List<CompletionItem> suggestedVars = isAfterNew ? List.of() : VariableNameSuggester.suggest(beforeCursor, afterCursor);
        List<CompletionItem> topLevelHints = collectTopLevelScaffoldCompletions(
                normalizedUri, source, lineIdx, beforeCursor, prefix, identifierRange, afterWordRest
        );
        List<CompletionItem> scopeItems = completeInScope(
                normalizedUri, position, prefix, isAfterNew, identifierRange, afterWordRest
        );
        if (suggestedVars.isEmpty() && topLevelHints.isEmpty()) {
            return scopeItems;
        }
        List<CompletionItem> merged = new ArrayList<>(topLevelHints.size() + suggestedVars.size() + scopeItems.size());
        merged.addAll(topLevelHints);
        merged.addAll(suggestedVars);
        merged.addAll(scopeItems);
        return merged;
    }

    public List<Either<SymbolInformation, DocumentSymbol>> documentSymbols(URI fileUri) {
        URI normalizedUri = normalizeUri(fileUri);
        String source = readCurrentContent(normalizedUri);
        if (source == null) {
            return List.of();
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return List.of();
        }

        URI javaFileUri = isVirtualUri(normalizedUri) ? toSyntheticJavaUri(normalizedUri) : normalizedUri;
        JavaFileObject fileObj = new SimpleJavaFileObject(javaFileUri, JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };

        try {
            JavacTask task = (JavacTask) compiler.getTask(null, null, d -> {}, List.of(), null, List.of(fileObj));
            Iterable<? extends CompilationUnitTree> units = task.parse();
            Trees trees = Trees.instance(task);
            SourcePositions positions = trees.getSourcePositions();

            List<Either<SymbolInformation, DocumentSymbol>> result = new ArrayList<>();
            for (CompilationUnitTree unit : units) {
                LineMap lm = unit.getLineMap();
                for (Tree typeDecl : unit.getTypeDecls()) {
                    if (typeDecl instanceof ClassTree ct) {
                        result.add(Either.forRight(buildClassSymbol(unit, ct, positions, lm)));
                    }
                }
            }
            return result;
        } catch (Exception e) {
            System.err.println("[kb-java-server] documentSymbols failed: " + e.getMessage());
            return List.of();
        }
    }

    public List<TextEdit> format(URI fileUri, FormattingOptions options) {
        URI normalizedUri = normalizeUri(fileUri);
        String source = readCurrentContent(normalizedUri);
        if (source == null) {
            return List.of();
        }
        return JavaCodeFormatter.format(source, options);
    }

    public SemanticTokens semanticTokensFull(URI fileUri) {
        URI normalizedUri = normalizeUri(fileUri);
        String source = readCurrentContent(normalizedUri);
        if (source == null) {
            return new SemanticTokens(List.of());
        }
        WorkspaceContext workspace = isVirtualUri(normalizedUri)
                ? null
                : workspaceIndex.findWorkspaceForFile(Path.of(normalizedUri)).orElse(null);

        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return new SemanticTokens(List.of());
            }
            CompilationUnitTree targetUnit = findUnit(session.units, normalizedUri);
            if (targetUnit == null) {
                return new SemanticTokens(List.of());
            }
            return SemanticTokensCollector.collect(targetUnit, session.trees, session.elements, source);
        } catch (Exception | AssertionError e) {
            System.err.println("[kb-java-server] semanticTokensFull failed: " + e.getMessage());
            return new SemanticTokens(List.of());
        }
    }

    private Optional<Location> resolveExternalLocation(AnalysisSession session, Element element) throws IOException {
        Optional<String> kbJarUri = resolveExternalUri(session, element);
        if (kbJarUri.isEmpty()) {
            return Optional.empty();
        }
        Range range = jarSourceResolver.locateElementFast(kbJarUri.get(), element);
        return Optional.of(new Location(kbJarUri.get(), range));
    }

    private Optional<String> resolveExternalJavadocFast(AnalysisSession session, Element element) {
        try {
            Optional<String> kbJarUri = resolveExternalUri(session, element);
            if (kbJarUri.isEmpty()) {
                return Optional.empty();
            }
            var srcOpt = jarSourceResolver.resolveFromSourcesOnly(kbJarUri.get());
            if (srcOpt.isEmpty()) {
                return Optional.empty();
            }
            Range range = jarSourceResolver.locateElementFast(kbJarUri.get(), element);
            String extDoc = extractJavadocBeforeLine(srcOpt.get().getContent(), range.getStart().getLine());
            return Optional.ofNullable(extDoc);
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private Optional<String> resolveExternalUri(AnalysisSession session, Element element) throws IOException {
        TypeElement topLevelType = topLevelType(element);
        if (topLevelType == null) {
            return Optional.empty();
        }
        String binaryName = session.elements.getBinaryName(topLevelType).toString();

        // 1. Check workspace classpath JARs
        JavaFileObject classFile = session.fileManager.getJavaFileForInput(
                StandardLocation.CLASS_PATH, binaryName, JavaFileObject.Kind.CLASS);
        if (classFile != null) {
            Optional<String> kbJarUri = convertClassFileUriToKbJar(classFile.toUri());
            if (kbJarUri.isPresent()) {
                return kbJarUri;
            }
        }

        // 2. Check JDK system modules (handles both direct jrt:/ and --release ct.sym)
        javax.lang.model.element.ModuleElement moduleEl = session.elements.getModuleOf(topLevelType);
        if (moduleEl != null && !moduleEl.isUnnamed()) {
            String moduleName = moduleEl.getQualifiedName().toString();
            String internalClassPath = binaryName.replace('.', '/') + ".class";
            java.nio.file.FileSystem jrtFs = java.nio.file.FileSystems.getFileSystem(URI.create("jrt:/"));
            if (Files.exists(jrtFs.getPath("modules", moduleName, internalClassPath))) {
                return Optional.of(JarSourceResolver.toJrtUri(moduleName, internalClassPath));
            }
        }

        for (Set<JavaFileManager.Location> modSet :
                session.fileManager.listLocationsForModules(StandardLocation.SYSTEM_MODULES)) {
            for (JavaFileManager.Location modLoc : modSet) {
                JavaFileObject jdkClass = session.fileManager.getJavaFileForInput(
                        modLoc, binaryName, JavaFileObject.Kind.CLASS);
                if (jdkClass != null) {
                    String moduleName = session.fileManager.inferModuleName(modLoc);
                    String internalClassPath = binaryName.replace('.', '/') + ".class";
                    return Optional.of(JarSourceResolver.toJrtUri(moduleName, internalClassPath));
                }
            }
        }

        return Optional.empty();
    }

    private static Optional<String> convertClassFileUriToKbJar(URI rawUri) {
        String s = rawUri.toString();
        if (s.startsWith("jar:file:")) {
            int bangIdx = s.indexOf("!/");
            if (bangIdx > 0) {
                String jarFileUri = s.substring("jar:".length(), bangIdx);
                Path jarPath = Path.of(URI.create(jarFileUri));
                String entryPath = s.substring(bangIdx + 2);
                return Optional.of(JarSourceResolver.toJarUri(jarPath, entryPath));
            }
        }
        if ("file".equalsIgnoreCase(rawUri.getScheme()) && s.endsWith(".class")) {
            Path classFile = Path.of(rawUri);
            if (Files.isRegularFile(classFile)) {
                return Optional.of(JarSourceResolver.toClassUri(classFile));
            }
        }
        return Optional.empty();
    }

    private static TypeElement topLevelType(Element element) {
        Element current = element;
        TypeElement lastType = null;
        while (current != null && current.getKind() != ElementKind.PACKAGE && current.getKind() != ElementKind.MODULE) {
            if (current instanceof TypeElement te) {
                lastType = te;
            }
            current = current.getEnclosingElement();
        }
        return lastType;
    }

    private static Element resolveElement(Trees trees, TreePath path) {
        return resolveElement(trees, null, path);
    }

    private static Element resolveElement(Trees trees, Elements elements, TreePath path) {
        // 1. Explicit `this(...)` / `super(...)` constructor invocation:
        //    resolve the invoked constructor ExecutableElement rather than the enclosing/super TypeElement.
        Tree leaf = path.getLeaf();
        if (leaf instanceof IdentifierTree id) {
            String idName = id.getName().toString();
            if ("this".equals(idName) || "super".equals(idName)) {
                TreePath parent = path.getParentPath();
                if (parent != null && parent.getLeaf() instanceof MethodInvocationTree mi
                        && mi.getMethodSelect() == leaf) {
                    Element invokedCtor = trees.getElement(parent);
                    if (invokedCtor instanceof ExecutableElement) {
                        return invokedCtor;
                    }
                }
            }
        }

        // 2. `new Foo(...)` / `new Foo<T>(...)` / `new pkg.Foo(...)` / `new Foo(...) { ... }`
        TreePath newClassPath = findEnclosingNewClassForIdentifier(path);
        if (newClassPath != null && newClassPath.getLeaf() instanceof NewClassTree nc) {
            Element ctorEl = trees.getElement(newClassPath);
            if (ctorEl instanceof ExecutableElement exec) {
                // For anonymous class `new Foo(args) { ... }`, javac synthesizes an anonymous <init>;
                // resolve the superclass constructor matching the call arguments instead.
                if (nc.getClassBody() != null) {
                    Element superCtor = resolveConstructorByArity(trees, newClassPath, nc, exec);
                    if (superCtor != null) {
                        return superCtor;
                    }
                }
                return exec;
            }
            // Fallback when javac couldn't attribute arguments yet: match constructor by argument count
            Element fallbackCtor = resolveConstructorByArity(trees, newClassPath, nc, null);
            if (fallbackCtor != null) {
                return fallbackCtor;
            }
        }

        Element direct = trees.getElement(path);
        if (direct != null) {
            return direct;
        }
        if (leaf instanceof MemberReferenceTree mr) {
            Element fallback = resolveMemberReferenceFallback(trees, elements, path, mr);
            if (fallback != null) {
                return fallback;
            }
        }
        if (leaf instanceof ImportTree importTree && importTree.getQualifiedIdentifier() instanceof MemberSelectTree ms) {
            return SemanticTokensCollector.resolveImportMemberElement(
                    trees, elements, new TreePath(path, ms), ms, importTree);
        }
        if (leaf instanceof IdentifierTree || leaf instanceof MemberSelectTree) {
            TreePath parent = path.getParentPath();
            if (parent != null) {
                Tree parentLeaf = parent.getLeaf();
                if (parentLeaf instanceof MethodInvocationTree || parentLeaf instanceof NewClassTree) {
                    Element parentEl = trees.getElement(parent);
                    if (parentEl != null) {
                        return parentEl;
                    }
                }
                if (parentLeaf instanceof ImportTree importTree) {
                    if (leaf instanceof MemberSelectTree ms) {
                        return SemanticTokensCollector.resolveImportMemberElement(trees, elements, path, ms, importTree);
                    }
                    return trees.getElement(new TreePath(parent, importTree.getQualifiedIdentifier()));
                }
            }
            if (leaf instanceof MemberSelectTree ms && elements != null && isInsideImportPath(path)) {
                TypeElement te = elements.getTypeElement(ms.toString());
                if (te != null) {
                    return te;
                }
            }
        }
        return null;
    }

    private static TreePath findEnclosingNewClassForIdentifier(TreePath path) {
        if (path == null) {
            return null;
        }
        Tree leaf = path.getLeaf();
        if (!(leaf instanceof IdentifierTree || leaf instanceof MemberSelectTree)) {
            return null;
        }
        TreePath parent = path.getParentPath();
        if (parent == null) {
            return null;
        }
        Tree parentLeaf = parent.getLeaf();
        if (parentLeaf instanceof NewClassTree nc && nc.getIdentifier() == leaf) {
            return parent;
        }
        if (parentLeaf instanceof ParameterizedTypeTree ptt && ptt.getType() == leaf) {
            TreePath grandParent = parent.getParentPath();
            if (grandParent != null && grandParent.getLeaf() instanceof NewClassTree nc
                    && nc.getIdentifier() == ptt) {
                return grandParent;
            }
        }
        return null;
    }

    private static Element resolveConstructorByArity(
            Trees trees,
            TreePath newClassPath,
            NewClassTree nc,
            ExecutableElement syntheticAnonCtor
    ) {
        Tree idTree = nc.getIdentifier();
        TreePath idPath = new TreePath(newClassPath, idTree);
        Element typeEl = trees.getElement(idPath);
        if (!(typeEl instanceof TypeElement) && idTree instanceof ParameterizedTypeTree ptt) {
            typeEl = trees.getElement(new TreePath(idPath, ptt.getType()));
        }
        if (!(typeEl instanceof TypeElement targetType)) {
            return null;
        }
        int argCount = nc.getArguments() != null ? nc.getArguments().size() : 0;
        List<String> synthParams = null;
        if (syntheticAnonCtor != null) {
            synthParams = new ArrayList<>(syntheticAnonCtor.getParameters().size());
            for (VariableElement p : syntheticAnonCtor.getParameters()) {
                synthParams.add(JarSourceResolver.simplifyTypeForMatch(p.asType().toString()));
            }
        }
        ExecutableElement arityMatch = null;
        for (Element enclosed : targetType.getEnclosedElements()) {
            if (!(enclosed instanceof ExecutableElement ctor) || ctor.getKind() != ElementKind.CONSTRUCTOR) {
                continue;
            }
            if (synthParams != null && ctor.getParameters().size() == synthParams.size()) {
                List<String> ctorParams = new ArrayList<>(ctor.getParameters().size());
                for (VariableElement p : ctor.getParameters()) {
                    ctorParams.add(JarSourceResolver.simplifyTypeForMatch(p.asType().toString()));
                }
                if (JarSourceResolver.paramsMatch(ctorParams, synthParams)) {
                    return ctor;
                }
            }
            if (ctor.getParameters().size() == argCount && arityMatch == null) {
                arityMatch = ctor;
            }
        }
        return arityMatch;
    }

    private static boolean isInsideImportPath(TreePath path) {
        TreePath cur = path.getParentPath();
        while (cur != null) {
            if (cur.getLeaf() instanceof ImportTree) {
                return true;
            }
            cur = cur.getParentPath();
        }
        return false;
    }

    private static TreePath findDeepestNodeAtOffset(
            CompilationUnitTree unit,
            SourcePositions positions,
            long offset
    ) {
        final TreePath[] best = new TreePath[1];
        final long[] bestSpan = {Long.MAX_VALUE};

        new TreePathScanner<Void, Void>() {
            @Override
            public Void scan(Tree tree, Void unused) {
                if (tree == null) {
                    return null;
                }
                long start = positions.getStartPosition(unit, tree);
                long end = positions.getEndPosition(unit, tree);
                if (start >= 0 && end < start) {
                    // javac desugars single-element annotations like `@Order(Ordered.HIGHEST_PRECEDENCE)`
                    // into a synthetic `AssignmentTree` (`value = Ordered.HIGHEST_PRECEDENCE`) whose endPos is NOPOS (-1).
                    // Descend into its real RHS expression without matching the synthetic assignment or `value` LHS.
                    if (tree instanceof com.sun.source.tree.AssignmentTree
                            && getCurrentPath() != null
                            && getCurrentPath().getLeaf() instanceof com.sun.source.tree.AnnotationTree) {
                        return super.scan(tree, unused);
                    }
                    if (tree instanceof IdentifierTree id) {
                        end = start + id.getName().length();
                    }
                }
                if (start >= 0 && end >= start && offset >= start && offset <= end) {
                    long span = end - start;
                    if (span <= bestSpan[0]) {
                        bestSpan[0] = span;
                        TreePath parent = getCurrentPath();
                        best[0] = parent != null ? new TreePath(parent, tree) : new TreePath(unit);
                    }
                    return super.scan(tree, unused);
                }
                return null;
            }

            @Override
            public Void visitAssignment(com.sun.source.tree.AssignmentTree node, Void unused) {
                long start = positions.getStartPosition(unit, node);
                long end = positions.getEndPosition(unit, node);
                if (start >= 0 && end < start
                        && getCurrentPath().getParentPath() != null
                        && getCurrentPath().getParentPath().getLeaf() instanceof com.sun.source.tree.AnnotationTree) {
                    return scan(node.getExpression(), unused);
                }
                return super.visitAssignment(node, unused);
            }
        }.scan(unit, null);

        return best[0];
    }

    static Position offsetToPosition(LineMap lm, long offset) {
        if (lm == null || offset < 0) {
            return new Position(0, 0);
        }
        long line1 = lm.getLineNumber(offset);
        if (line1 <= 0) {
            return new Position(0, 0);
        }
        long lineStart = lm.getStartPosition(line1);
        int line = (int) (line1 - 1);
        int col = lineStart >= 0
                ? (int) Math.max(0, offset - lineStart)
                : (int) Math.max(0, lm.getColumnNumber(offset) - 1);
        return new Position(line, col);
    }

    private static long toOffset(CompilationUnitTree unit, Position position) {
        LineMap lineMap = unit.getLineMap();
        if (lineMap == null || position == null) {
            return -1;
        }
        long targetLine = position.getLine() + 1L;
        int targetChar = Math.max(0, position.getCharacter());
        try {
            long lineStart = lineMap.getStartPosition(targetLine);
            if (lineStart < 0) {
                return -1;
            }
            long nextLineStart = lineMap.getStartPosition(targetLine + 1L);
            if (nextLineStart > lineStart) {
                long maxCol = nextLineStart - lineStart - 1L;
                targetChar = (int) Math.min(targetChar, Math.max(0L, maxCol));
            }
            return lineStart + targetChar;
        } catch (Exception e) {
            return -1;
        }
    }

    private AnalysisSession createSession(URI targetUri, WorkspaceContext workspace) throws IOException {
        if (isVirtualUri(targetUri)) {
            return getOrCreateVirtualSession(targetUri);
        }
        if (workspace == null && isAwaitingWorkspaceImport(targetUri)) {
            return null;
        }
        return getOrCreateSession(targetUri, workspace);
    }

    /**
     * Returns {@code true} when a file belongs to a Maven/Gradle project whose own build model
     * has not yet been delivered via {@code kb/updateWorkspace}. Suppressing semantic analysis
     * during this window avoids flooding the editor with false "cannot find symbol" errors even
     * when unrelated workspaces are already loaded.
     */
    boolean isAwaitingWorkspaceImport(URI fileUri) {
        if (fileUri == null || isVirtualUri(fileUri)) {
            return false;
        }
        Path path;
        try {
            path = Path.of(fileUri).toAbsolutePath().normalize();
        } catch (Exception e) {
            return false;
        }
        if (workspaceIndex.findWorkspaceForFile(path).isPresent()) {
            return false;
        }
        Path dir = Files.isDirectory(path) ? path : path.getParent();
        int depth = 0;
        while (dir != null && depth < 12) {
            if (Files.exists(dir.resolve("pom.xml"))
                    || Files.exists(dir.resolve("build.gradle"))
                    || Files.exists(dir.resolve("build.gradle.kts"))
                    || Files.exists(dir.resolve("settings.gradle"))
                    || Files.exists(dir.resolve("settings.gradle.kts"))) {
                return true;
            }
            dir = dir.getParent();
            depth++;
        }
        return false;
    }

    private AnalysisSession getOrCreateVirtualSession(URI virtualUri) throws IOException {
        AnalysisSession cached = virtualSessionCache.get(virtualUri);
        if (cached != null) {
            return cached.acquire();
        }
        AnalysisSession resolved;
        synchronized (compileLock) {
            cached = virtualSessionCache.get(virtualUri);
            if (cached != null) {
                resolved = cached;
            } else {
                String source = readCurrentContent(virtualUri);
                if (source == null || source.isBlank()) {
                    return null;
                }
                JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
                if (compiler == null) {
                    return null;
                }

                String virtualFmKey = "__kb-virtual__";
                StandardJavaFileManager fileManager = workspaceFileManagers.get(virtualFmKey);
                if (fileManager == null) {
                    fileManager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8);
                    java.util.Set<File> cpFiles = new java.util.LinkedHashSet<>();
                    for (WorkspaceContext ws : workspaceIndex.getWorkspaces()) {
                        for (Path p : workspaceIndex.collectClasspath(ws)) {
                            cpFiles.add(p.toFile());
                        }
                    }
                    // Also include the containing JAR of the virtual URI itself if present
                    extractJarFileFromVirtualUri(virtualUri).ifPresent(f -> cpFiles.add(f));
                    if (!cpFiles.isEmpty()) {
                        fileManager.setLocation(StandardLocation.CLASS_PATH, cpFiles);
                    }
                    workspaceFileManagers.put(virtualFmKey, fileManager);
                }

                URI syntheticUri = toSyntheticJavaUri(virtualUri);
                JavaFileObject fileObj = new SimpleJavaFileObject(syntheticUri, JavaFileObject.Kind.SOURCE) {
                    @Override
                    public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                        return source;
                    }
                };

                DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
                List<String> options = List.of("-Xlint:none", "-proc:none");
                JavacTask task = (JavacTask) compiler.getTask(
                        null, fileManager, diagnostics, options, null, List.of(fileObj)
                );
                Iterable<? extends CompilationUnitTree> parsedUnits = task.parse();
                try {
                    task.analyze();
                } catch (Throwable ignored) {
                    // Decompiled or JDK internal sources may have partial errors; keep attributed AST best-effort.
                }

                AnalysisSession session = new AnalysisSession(
                        fileManager,
                        diagnostics,
                        parsedUnits,
                        Trees.instance(task),
                        task.getElements(),
                        task.getTypes()
                );
                if (virtualSessionCache.size() >= 32) {
                    virtualSessionCache.clear();
                }
                virtualSessionCache.put(virtualUri, session);
                resolved = session;
            }
        }
        return resolved.acquire();
    }

    private static URI toSyntheticJavaUri(URI virtualUri) {
        String s = java.net.URLDecoder.decode(virtualUri.toString(), StandardCharsets.UTF_8);
        String entry = s;
        int bang = s.indexOf("!/");
        if (bang >= 0) {
            entry = s.substring(bang + 2);
        } else if (s.startsWith(JarSourceResolver.SCHEME + "://jrt/")) {
            String rest = s.substring((JarSourceResolver.SCHEME + "://jrt/").length());
            int slash = rest.indexOf('/');
            entry = slash >= 0 ? rest.substring(slash + 1) : rest;
        }
        if (entry.endsWith(".class")) {
            entry = entry.substring(0, entry.length() - 6) + ".java";
        } else if (!entry.endsWith(".java")) {
            entry = entry + ".java";
        }
        int lastSlash = entry.lastIndexOf('/');
        String simpleName = lastSlash >= 0 ? entry.substring(lastSlash + 1) : entry;
        int dollar = simpleName.indexOf('$');
        if (dollar > 0) {
            simpleName = simpleName.substring(0, dollar) + ".java";
        }
        return URI.create("string:///" + simpleName);
    }

    private static Optional<File> extractJarFileFromVirtualUri(URI virtualUri) {
        String s = java.net.URLDecoder.decode(virtualUri.toString(), StandardCharsets.UTF_8);
        String prefix = JarSourceResolver.SCHEME + "://";
        if (!s.startsWith(prefix) || s.startsWith(prefix + "jrt/")) {
            return Optional.empty();
        }
        int bang = s.indexOf("!/");
        if (bang <= prefix.length()) {
            return Optional.empty();
        }
        String jarPathStr = s.substring(prefix.length(), bang);
        Path jarPath = JarSourceResolver.localPath(jarPathStr);
        return Files.isRegularFile(jarPath) ? Optional.of(jarPath.toFile()) : Optional.empty();
    }

    private String analysisScopeKey(WorkspaceContext workspace, URI targetUri) {
        if (workspace == null && isUntitledBackingUri(targetUri)) {
            return "__kb-untitled__";
        }
        String workspaceKey = workspace != null && workspace.getWorkspaceId() != null
                ? workspace.getWorkspaceId()
                : targetUri.toString();
        if (workspace == null || targetUri == null || !"file".equals(targetUri.getScheme())) {
            return workspaceKey;
        }
        Path targetPath = Path.of(targetUri);
        ModuleInfo module = workspaceIndex.findModuleForFile(workspace, targetPath).orElse(null);
        if (module == null) {
            return workspaceKey;
        }
        boolean test = workspaceIndex.isTestFile(module, targetPath);
        return workspaceKey + "::" + module.getRootDir() + (test ? "#test" : "#main");
    }

    private AnalysisSession getOrCreateSession(URI targetUri, WorkspaceContext workspace) throws IOException {
        long rev = stateRevision.get();
        String wsKey = analysisScopeKey(workspace, targetUri);

        CachedSnapshot snap = sessionCache.get(targetUri);
        if (snap != null && snap.revision() == rev && snap.workspaceKey().equals(wsKey)) {
            return snap.session().acquire();
        }

        AnalysisSession resolved;
        synchronized (compileLock) {
            rev = stateRevision.get();
            snap = sessionCache.get(targetUri);
            if (snap != null && snap.revision() == rev && snap.workspaceKey().equals(wsKey)) {
                resolved = snap.session();
            } else {
                AnalysisSession fresh = createSessionFresh(
                        targetUri, workspace, wsKey, null, new java.util.HashMap<>(openDocuments)
                );
                if (sessionCache.size() >= 16) {
                    sessionCache.clear();
                }
                sessionCache.put(targetUri, new CachedSnapshot(rev, wsKey, targetUri, fresh));
                resolved = fresh;
            }
        }
        return resolved.acquire();
    }

    private AnalysisSession createMultiFileSession(
            URI targetUri,
            List<Path> candidateFiles,
            WorkspaceContext workspace
    ) throws IOException {
        String wsKey = analysisScopeKey(workspace, targetUri);
        synchronized (compileLock) {
            return createSessionFresh(
                    targetUri, workspace, wsKey, candidateFiles, new java.util.HashMap<>(openDocuments)
            );
        }
    }

    /**
     * {@code javac} only invokes annotation processors (Lombok) on explicit {@code compilationUnits}, not on
     * files loaded implicitly from {@code SOURCE_PATH}. This collects directly imported, wildcard-imported,
     * and same-package workspace {@code .java} files that use Lombok (typically 5–15 files instead of 300+),
     * keeping single-file analysis fast while supporting cross-file {@code @Data}/{@code @Getter}/{@code @Builder}.
     */
    private List<Path> collectReferencedLombokSources(
            URI targetUri,
            WorkspaceContext workspace,
            Map<URI, String> documentSnapshot
    ) {
        String sourceText = readContentFromSnapshot(targetUri, documentSnapshot);
        if (sourceText == null) {
            return List.of();
        }
        ModuleInfo targetModule = workspaceIndex.findModuleForFile(
                workspace, Path.of(targetUri)
        ).orElse(null);
        boolean testSource = workspaceIndex.isTestFile(
                targetModule, Path.of(targetUri)
        );
        List<Path> srcRoots = workspaceIndex.collectSourceRoots(
                workspace, targetModule, testSource
        );
        if (srcRoots.isEmpty()) {
            return List.of();
        }
        Set<Path> result = new java.util.LinkedHashSet<>();
        Set<Path> visited = new java.util.HashSet<>();
        java.util.ArrayDeque<Path> queue = new java.util.ArrayDeque<>();

        enqueueImportedWorkspaceSources(sourceText, srcRoots, visited, queue);
        // Also check same-package sibling files actually referenced by simple name in sourceText
        // across ALL source roots (handles multi-module split packages as well as same directory).
        enqueueSamePackageSiblings(Path.of(targetUri), sourceText, srcRoots, visited, queue);

        // Targeted BFS up to 6 hops (e.g. Controller -> Service -> SecurityUtils -> LoginUser -> SysUser -> SysRole -> BaseEntity).
        // Because same-package siblings are filtered by simple-name mention, the queue stays compact and fast
        // without starving transitive Lombok entities behind unrelated files in large entity packages.
        int hops = 0;
        while (!queue.isEmpty() && result.size() < 256 && hops < 6) {
            int levelSize = queue.size();
            for (int i = 0; i < levelSize && result.size() < 256; i++) {
                Path p = queue.poll();
                if (p == null) continue;
                String content = readContentFromSnapshot(normalizeUri(p.toUri()), documentSnapshot);
                if (content != null) {
                    if (content.contains("lombok.")) {
                        result.add(p);
                    }
                    if (hops < 5) {
                        enqueueImportedWorkspaceSources(content, srcRoots, visited, queue);
                        enqueueSamePackageSiblings(p, content, srcRoots, visited, queue);
                    }
                }
            }
            hops++;
        }
        return new ArrayList<>(result);
    }

    private void enqueueSamePackageSiblings(
            Path filePath,
            String sourceText,
            List<Path> srcRoots,
            Set<Path> visited,
            java.util.ArrayDeque<Path> queue
    ) {
        String pkg = extractPackageName(sourceText);
        if (pkg != null && !pkg.isEmpty()) {
            String pkgRel = pkg.replace('.', '/');
            for (Path root : srcRoots) {
                Path dir = root.resolve(pkgRel);
                if (Files.isDirectory(dir)) {
                    enqueueReferencedSiblingFilesInDir(dir, sourceText, visited, queue);
                }
            }
        } else {
            Path parentDir = filePath != null ? filePath.getParent() : null;
            if (parentDir != null && Files.isDirectory(parentDir)) {
                enqueueReferencedSiblingFilesInDir(parentDir, sourceText, visited, queue);
            }
        }
    }

    private static String stripTrailingLineComment(String line) {
        int idx = line.indexOf("//");
        return idx >= 0 ? line.substring(0, idx) : line;
    }

    private void enqueueImportedWorkspaceSources(
            String sourceText,
            List<Path> srcRoots,
            Set<Path> visited,
            java.util.ArrayDeque<Path> queue
    ) {
        for (String line : sourceText.split("\n")) {
            String t = stripTrailingLineComment(line).strip();
            if (!t.startsWith("import ") || !t.endsWith(";")) {
                if (t.startsWith("public class ") || t.startsWith("class ")
                        || t.startsWith("public interface ") || t.startsWith("public enum ")
                        || t.startsWith("public record ") || t.startsWith("public abstract class ")
                        || t.startsWith("public final class ")) {
                    break;
                }
                continue;
            }
            String imp = t.substring("import ".length(), t.length() - 1).strip();
            if (imp.startsWith("static ")) {
                imp = imp.substring("static ".length()).strip();
                int lastDot = imp.lastIndexOf('.');
                if (lastDot > 0) {
                    imp = imp.substring(0, lastDot);
                }
            }
            if (imp.startsWith("java.") || imp.startsWith("javax.") || imp.startsWith("jakarta.")
                    || imp.startsWith("org.springframework.") || imp.startsWith("lombok.")) {
                continue;
            }
            if (imp.endsWith(".*")) {
                String wildcardTarget = imp.substring(0, imp.length() - 2);
                String pkgRel = wildcardTarget.replace('.', '/');
                for (Path root : srcRoots) {
                    Path dir = root.resolve(pkgRel);
                    if (Files.isDirectory(dir)) {
                        enqueueReferencedSiblingFilesInDir(dir, sourceText, visited, queue);
                    }
                }
                // Also support wildcard imports of nested types (e.g. `import com.foo.Outer.*;`).
                enqueueWorkspaceTypeSource(wildcardTarget, srcRoots, visited, queue);
            } else {
                enqueueWorkspaceTypeSource(imp, srcRoots, visited, queue);
            }
        }
        // Also catch inline fully-qualified class references in the body (e.g. `com.foo.bar.MyEntity`)
        java.util.regex.Matcher m = INLINE_FQN_PATTERN.matcher(sourceText);
        while (m.find()) {
            String fqn = m.group(0);
            if (fqn.startsWith("java.") || fqn.startsWith("javax.") || fqn.startsWith("jakarta.")
                    || fqn.startsWith("org.springframework.") || fqn.startsWith("lombok.")) {
                continue;
            }
            enqueueWorkspaceTypeSource(fqn, srcRoots, visited, queue);
        }
    }

    /**
     * Resolves a workspace {@code .java} file for {@code typeFqn}, walking up enclosing segments
     * to support nested/inner class imports (e.g. {@code com.foo.Outer.Inner} -> {@code Outer.java}).
     */
    private void enqueueWorkspaceTypeSource(
            String typeFqn,
            List<Path> srcRoots,
            Set<Path> visited,
            java.util.ArrayDeque<Path> queue
    ) {
        String current = typeFqn;
        while (current != null && !current.isEmpty()) {
            String relJava = current.replace('.', '/') + ".java";
            for (Path root : srcRoots) {
                Path candidate = root.resolve(relJava);
                if (Files.isRegularFile(candidate)) {
                    Path norm = candidate.toAbsolutePath().normalize();
                    if (visited.add(norm)) {
                        queue.add(norm);
                    }
                    return;
                }
            }
            int lastDot = current.lastIndexOf('.');
            if (lastDot <= 0) {
                return;
            }
            // Only walk up if the dropped segment looks like a nested type or member (starts with uppercase or is after a type)
            String parent = current.substring(0, lastDot);
            int parentLastDot = parent.lastIndexOf('.');
            String parentLastSeg = parentLastDot >= 0 ? parent.substring(parentLastDot + 1) : parent;
            if (parentLastSeg.isEmpty() || !Character.isUpperCase(parentLastSeg.charAt(0))) {
                return;
            }
            current = parent;
        }
    }

    private static final java.util.regex.Pattern INLINE_FQN_PATTERN =
            java.util.regex.Pattern.compile("\\b[a-z][a-z0-9_]*(?:\\.[a-z][a-z0-9_]*)+\\.[A-Z][A-Za-z0-9_]*\\b");

    private void enqueueReferencedSiblingFilesInDir(
            Path dir,
            String referencingSource,
            Set<Path> visited,
            java.util.ArrayDeque<Path> queue
    ) {
        try (var stream = Files.list(dir)) {
            stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".java"))
                    .forEach(p -> {
                        String fileName = p.getFileName().toString();
                        String simpleName = fileName.substring(0, fileName.length() - 5);
                        if (referencingSource != null && !referencingSource.contains(simpleName)) {
                            return;
                        }
                        Path norm = p.toAbsolutePath().normalize();
                        if (visited.add(norm)) {
                            queue.add(norm);
                        }
                    });
        } catch (IOException ignored) {
        }
    }

    private List<Path> prefilterWorkspaceFilesContaining(WorkspaceContext workspace, String token) {
        return prefilterWorkspaceFilesContaining(workspace, null, token);
    }

    private List<Path> prefilterWorkspaceFilesContaining(WorkspaceContext workspace, Path targetFile, String token) {
        if (token == null || token.isBlank()) {
            return List.of();
        }
        List<Path> all;
        ModuleInfo targetModule = targetFile != null
                ? workspaceIndex.findModuleForFile(workspace, targetFile).orElse(null)
                : null;
        if (targetModule != null && workspace.getModules() != null && workspace.getModules().size() > 1) {
            Set<Path> scoped = new java.util.LinkedHashSet<>();
            Set<String> allowedModules = new java.util.HashSet<>();
            for (ModuleInfo m : workspaceIndex.collectVisibleModules(workspace, targetModule)) {
                allowedModules.add(m.getName());
            }
            for (ModuleInfo m : workspace.getModules()) {
                if (m != null && !allowedModules.contains(m.getName())) {
                    for (ModuleInfo dep : workspaceIndex.collectVisibleModules(workspace, m)) {
                        if (targetModule.getName().equals(dep.getName())) {
                            allowedModules.add(m.getName());
                            break;
                        }
                    }
                }
            }
            for (Path p : workspaceIndex.collectAllJavaSourceFiles(workspace)) {
                ModuleInfo owner = workspaceIndex.findModuleForFile(workspace, p).orElse(null);
                if (owner == null || allowedModules.contains(owner.getName())) {
                    scoped.add(p);
                }
            }
            all = new ArrayList<>(scoped);
        } else {
            all = workspaceIndex.collectAllJavaSourceFiles(workspace);
        }
        List<Path> matched = new ArrayList<>();
        for (Path p : all) {
            URI uri = normalizeUri(p.toUri());
            String content = readCurrentContent(uri);
            if (content != null && content.contains(token)) {
                matched.add(p);
            }
        }
        return matched;
    }

    private AnalysisSession createSessionFresh(
            URI targetUri,
            WorkspaceContext workspace,
            String wsKey,
            List<Path> extraSourceFiles,
            Map<URI, String> documentSnapshot
    ) throws IOException {
        return createSessionFresh(targetUri, workspace, wsKey, extraSourceFiles, documentSnapshot, true);
    }

    private AnalysisSession createSessionFresh(
            URI targetUri,
            WorkspaceContext workspace,
            String wsKey,
            List<Path> extraSourceFiles,
            Map<URI, String> documentSnapshot,
            boolean allowClosedFsRetry
    ) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("System JavaCompiler not available (requires JDK, not JRE)");
        }

        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        StandardJavaFileManager baseFileManager = workspaceFileManagers.get(wsKey);
        ModuleInfo targetModule = workspaceIndex.findModuleForFile(
                workspace, Path.of(targetUri)
        ).orElse(null);
        boolean testSource = workspaceIndex.isTestFile(
                targetModule, Path.of(targetUri)
        );
        if (baseFileManager == null) {
            baseFileManager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8);
            List<File> cpFiles;
            if (workspace != null) {
                List<Path> classpath = workspaceIndex.collectClasspath(workspace, targetModule, testSource);
                cpFiles = new ArrayList<>(classpath.stream().map(Path::toFile).toList());
            } else if (isUntitledBackingUri(targetUri)) {
                // Read-only reuse of loaded workspaces' classpath + standalone referencedLibraries
                java.util.Set<File> aggregated = new java.util.LinkedHashSet<>();
                for (WorkspaceContext ws : workspaceIndex.getWorkspaces()) {
                    for (Path p : workspaceIndex.collectClasspath(ws)) {
                        aggregated.add(p.toFile());
                    }
                }
                for (Path lib : this.referencedLibraries) {
                    if (Files.exists(lib)) {
                        aggregated.add(lib.toFile());
                    }
                }
                cpFiles = new ArrayList<>(aggregated);
            } else {
                cpFiles = new ArrayList<>();
                for (Path lib : this.referencedLibraries) {
                    if (Files.exists(lib)) {
                        cpFiles.add(lib.toFile());
                    }
                }
            }
            // For JDK 8 projects with configuredJavaHome, append JDK 8 rt.jar / jce.jar / jsse.jar so
            // removed/internal JDK 8 packages (e.g. javax.xml.bind, sun.misc) resolve cleanly in LSP analysis.
            Path customHome = this.configuredJavaHome;
            if (customHome != null) {
                for (String relJar : List.of("jre/lib/rt.jar", "jre/lib/jce.jar", "jre/lib/jsse.jar", "lib/tools.jar")) {
                    Path jar = customHome.resolve(relJar);
                    if (Files.isRegularFile(jar)) {
                        cpFiles.add(jar.toFile());
                    }
                }
            }
            if (!cpFiles.isEmpty()) {
                baseFileManager.setLocation(StandardLocation.CLASS_PATH, cpFiles);
            }
            List<Path> processorPath = workspace != null
                    ? workspaceIndex.collectAnnotationProcessorPath(workspace, targetModule)
                    : this.referencedLibraries;
            List<File> lombokJars = resolveInProcessLombokProcessorJars(processorPath);
            if (!lombokJars.isEmpty()) {
                baseFileManager.setLocation(StandardLocation.ANNOTATION_PROCESSOR_PATH, lombokJars);
            }
            // Configure SOURCE_PATH with the owning module and its project dependencies once before publishing
            // baseFileManager so concurrent AnalysisSessions never race on JavacFileManager location tables.
            if (workspace != null) {
                List<Path> srcRoots = workspaceIndex.collectSourceRoots(
                        workspace, targetModule, testSource
                );
                if (!srcRoots.isEmpty()) {
                    baseFileManager.setLocation(StandardLocation.SOURCE_PATH, srcRoots.stream().map(Path::toFile).toList());
                }
            }
            workspaceFileManagers.put(wsKey, baseFileManager);
        }

        Map<String, VirtualJavaStub> kotlinStubs = collectKotlinStubsForModule(workspace, targetModule);
        JavaFileManager fileManager = new InMemorySourceFileManager(baseFileManager, documentSnapshot, kotlinStubs);

        List<JavaFileObject> compilationUnits = new ArrayList<>();
        if (extraSourceFiles == null) {
            // Fast single-file compilation mode (with SOURCE_PATH lazy resolution for sibling files),
            // plus directly referenced Lombok workspace files so javac runs Lombok APT on cross-file @Data entities.
            compilationUnits.add(toJavaFileObject(targetUri, Path.of(targetUri), documentSnapshot));
            if (workspace != null) {
                for (Path lombokSrc : collectReferencedLombokSources(targetUri, workspace, documentSnapshot)) {
                    URI srcUri = normalizeUri(lombokSrc.toUri());
                    if (!srcUri.equals(targetUri)) {
                        compilationUnits.add(toJavaFileObject(srcUri, lombokSrc, documentSnapshot));
                    }
                }
            }
        } else {
            Set<URI> addedUris = new java.util.HashSet<>();
            boolean targetIncluded = false;
            for (Path srcPath : extraSourceFiles) {
                URI srcUri = normalizeUri(srcPath.toUri());
                if (srcUri.equals(targetUri)) {
                    targetIncluded = true;
                }
                if (addedUris.add(srcUri)) {
                    compilationUnits.add(toJavaFileObject(srcUri, srcPath, documentSnapshot));
                }
            }
            if (!targetIncluded && addedUris.add(targetUri)) {
                compilationUnits.add(toJavaFileObject(targetUri, Path.of(targetUri), documentSnapshot));
            }
            if (workspace != null) {
                for (Path lombokSrc : collectReferencedLombokSources(targetUri, workspace, documentSnapshot)) {
                    URI srcUri = normalizeUri(lombokSrc.toUri());
                    if (addedUris.add(srcUri)) {
                        compilationUnits.add(toJavaFileObject(srcUri, lombokSrc, documentSnapshot));
                    }
                }
            }
        }

        // IDEA-aligned split:
        // - Code-generating APTs (MyBatis-Flex, MapStruct, QueryDSL) emit real .java files into each module's
        //   generatedSourceRoots (e.g. target/generated-sources/annotations) during `mvn compile` / Gradle build,
        //   which are on SOURCE_PATH.
        // - In-memory AST-injecting APTs (Lombok) run live inside LSP javac on the active file and any lazily
        //   loaded sibling sources from SOURCE_PATH.
        List<Path> processorPath = workspace != null
                ? workspaceIndex.collectAnnotationProcessorPath(workspace, targetModule)
                : this.referencedLibraries;
        List<File> lombokJars = resolveInProcessLombokProcessorJars(processorPath);
        boolean hasLiveProcessors = !lombokJars.isEmpty();
        if (hasLiveProcessors) {
            baseFileManager.setLocation(StandardLocation.ANNOTATION_PROCESSOR_PATH, lombokJars);
        }

        List<String> baseOptions = new ArrayList<>();
        baseOptions.add("-Xlint:none");
        String effectiveTargetJava = resolveEffectiveTargetJavaVersion(workspace, targetModule);
        if (effectiveTargetJava != null) {
            String ver = normalizeReleaseVersion(effectiveTargetJava);
            if (ver != null) {
                baseOptions.add("--release");
                baseOptions.add(ver);
                if (targetModule != null && targetModule.isEnablePreview()
                        && Integer.parseInt(ver) == Runtime.version().feature()) {
                    baseOptions.add("--enable-preview");
                }
            }
        }

        List<String> options = new ArrayList<>(baseOptions);
        if (!hasLiveProcessors) {
            options.add("-proc:none");
        } else if (Runtime.version().feature() >= 21) {
            options.add("-proc:full");
        }

        JavacTask task = (JavacTask) compiler.getTask(
                null, fileManager, diagnostics, options, null, compilationUnits
        );
        Iterable<? extends CompilationUnitTree> parsedUnits;
        boolean parseErrorsPresent = false;
        boolean annotationProcessingFallback = false;
        try {
            Set<URI> excludedCompanionUris = new java.util.LinkedHashSet<>();
            parsedUnits = task.parse();
            parseErrorsPresent = hasParseErrorsForUri(diagnostics, targetUri);
            // In javac, a parse/syntax error in ANY compilationUnit OR lazily-loaded SOURCE_PATH file
            // aborts annotation processing (Lombok) for ALL compilationUnits — including a completely valid
            // targetUri (and its nested @Data classes). Drop any broken non-target files from compilationUnits
            // and hide them from SOURCE_PATH (so javac falls back to compiled .class if available) and retry.
            if (hasLiveProcessors && !parseErrorsPresent && compilationUnits.size() > 1) {
                Set<URI> brokenParseUris = collectParseErrorUrisExcluding(diagnostics, targetUri);
                if (!brokenParseUris.isEmpty()) {
                    excludedCompanionUris.addAll(brokenParseUris);
                    List<JavaFileObject> cleanUnits = compilationUnits.stream()
                            .filter(u -> !excludedCompanionUris.contains(normalizeUri(u.toUri())))
                            .toList();
                    if (!cleanUnits.isEmpty()) {
                        compilationUnits = new ArrayList<>(cleanUnits);
                        fileManager = new InMemorySourceFileManager(
                                baseFileManager, documentSnapshot, kotlinStubs, excludedCompanionUris
                        );
                        diagnostics = new DiagnosticCollector<>();
                        task = (JavacTask) compiler.getTask(
                                null, fileManager, diagnostics, options, null, compilationUnits
                        );
                        parsedUnits = task.parse();
                        parseErrorsPresent = hasParseErrorsForUri(diagnostics, targetUri);
                    }
                }
            }
            task.analyze();
            if (hasLiveProcessors && !parseErrorsPresent) {
                for (int retry = 0; retry < 2; retry++) {
                    Set<URI> lazyBrokenUris = collectAptBlockingErrorUrisExcluding(diagnostics, targetUri);
                    lazyBrokenUris.removeAll(excludedCompanionUris);
                    if (lazyBrokenUris.isEmpty()) {
                        break;
                    }
                    excludedCompanionUris.addAll(lazyBrokenUris);
                    List<JavaFileObject> cleanUnits = compilationUnits.stream()
                            .filter(u -> !excludedCompanionUris.contains(normalizeUri(u.toUri())))
                            .toList();
                    if (cleanUnits.isEmpty()) {
                        break;
                    }
                    compilationUnits = new ArrayList<>(cleanUnits);
                    fileManager = new InMemorySourceFileManager(
                            baseFileManager, documentSnapshot, kotlinStubs, excludedCompanionUris
                    );
                    diagnostics = new DiagnosticCollector<>();
                    task = (JavacTask) compiler.getTask(
                            null, fileManager, diagnostics, options, null, compilationUnits
                    );
                    parsedUnits = task.parse();
                    parseErrorsPresent = hasParseErrorsForUri(diagnostics, targetUri);
                    task.analyze();
                }
            }
        } catch (Throwable aptFailure) {
            if (allowClosedFsRetry && isClosedFileSystemException(aptFailure)) {
                StandardJavaFileManager stale = workspaceFileManagers.remove(wsKey);
                if (stale != null) {
                    try {
                        stale.close();
                    } catch (IOException ignored) {
                    }
                }
                return createSessionFresh(targetUri, workspace, wsKey, extraSourceFiles, documentSnapshot, false);
            }
            if (!hasLiveProcessors) {
                throw aptFailure;
            }
            // Retry with bundled Lombok JAR if we were running a project-provided Lombok JAR that is incompatible with runtime JDK
            Path bundledLombok = findBundledLombokJar();
            boolean alreadyUsingBundled = bundledLombok != null
                    && lombokJars.size() == 1
                    && lombokJars.get(0).toPath().toAbsolutePath().normalize().equals(bundledLombok);
            if (bundledLombok != null && !alreadyUsingBundled) {
                try {
                    baseFileManager.setLocation(StandardLocation.ANNOTATION_PROCESSOR_PATH, List.of(bundledLombok.toFile()));
                    diagnostics = new DiagnosticCollector<>();
                    task = (JavacTask) compiler.getTask(
                            null, fileManager, diagnostics, options, null, compilationUnits
                    );
                    parsedUnits = task.parse();
                    parseErrorsPresent = hasParseErrorsForUri(diagnostics, targetUri);
                    task.analyze();
                } catch (Throwable bundledFailure) {
                    System.err.println("[kb-java-server] Annotation processing failed (bundled retry), falling back to -proc:none: "
                            + bundledFailure.getMessage());
                    annotationProcessingFallback = true;
                    diagnostics = new DiagnosticCollector<>();
                    List<String> fallbackOpts = new ArrayList<>(baseOptions);
                    fallbackOpts.add("-proc:none");
                    task = (JavacTask) compiler.getTask(
                            null, fileManager, diagnostics, fallbackOpts, null, compilationUnits
                    );
                    parsedUnits = task.parse();
                    parseErrorsPresent = hasParseErrorsForUri(diagnostics, targetUri);
                    task.analyze();
                }
            } else {
                // Graceful fallback if a legacy annotation processor is incompatible with runtime JDK
                System.err.println("[kb-java-server] Annotation processing failed, falling back to -proc:none: "
                        + aptFailure.getMessage());
                annotationProcessingFallback = true;
                diagnostics = new DiagnosticCollector<>();
                List<String> fallbackOpts = new ArrayList<>(baseOptions);
                fallbackOpts.add("-proc:none");
                task = (JavacTask) compiler.getTask(
                        null, fileManager, diagnostics, fallbackOpts, null, compilationUnits
                );
                parsedUnits = task.parse();
                parseErrorsPresent = hasParseErrorsForUri(diagnostics, targetUri);
                task.analyze();
            }
        }

        return new AnalysisSession(
                baseFileManager,
                diagnostics,
                parsedUnits,
                Trees.instance(task),
                task.getElements(),
                task.getTypes(),
                kotlinStubs,
                parseErrorsPresent,
                annotationProcessingFallback
        );
    }

    private static boolean isClosedFileSystemException(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 16) {
            if (cur instanceof java.nio.file.ClosedFileSystemException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private Optional<Location> resolveKotlinStubLocation(AnalysisSession session, Element element) {
        if (session == null || element == null || session.kotlinStubs == null || session.kotlinStubs.isEmpty()) {
            return Optional.empty();
        }
        TypeElement topLevel = topLevelType(element);
        if (topLevel == null) {
            return Optional.empty();
        }
        String binaryName = session.elements.getBinaryName(topLevel).toString();
        VirtualJavaStub stub = session.kotlinStubs.get(binaryName);
        if (stub == null || stub.originKotlinUri() == null) {
            return Optional.empty();
        }
        String symbolName = element.getKind() == ElementKind.CONSTRUCTOR
                ? element.getEnclosingElement().getSimpleName().toString()
                : element.getSimpleName().toString();
        int line = stub.symbolLines() != null
                ? stub.symbolLines().getOrDefault(symbolName, 0)
                : 0;
        Range ktRange = new Range(new Position(line, 0), new Position(line, 0));
        return Optional.of(new Location(stub.originKotlinUri().toString(), ktRange));
    }

    /**
     * Resolves a symbol declared in a sibling workspace {@code .java} file that was lazily loaded via
     * {@code SOURCE_PATH} (so {@code trees.getPath(el)} was {@code null}).
     */
    private Optional<Location> resolveWorkspaceSourceLocation(AnalysisSession session, Element element) {
        try {
            TypeElement topLevel = topLevelType(element);
            if (topLevel == null) {
                return Optional.empty();
            }
            String binaryName = session.elements.getBinaryName(topLevel).toString();
            JavaFileObject srcFile = session.fileManager.getJavaFileForInput(
                    StandardLocation.SOURCE_PATH, binaryName, JavaFileObject.Kind.SOURCE);
            if (srcFile == null) {
                return Optional.empty();
            }
            if (srcFile instanceof InMemorySourceFileManager.VirtualStubJavaFileObject stubJfo) {
                VirtualJavaStub stub = stubJfo.stub();
                String symbolName = element.getKind() == ElementKind.CONSTRUCTOR
                        ? element.getEnclosingElement().getSimpleName().toString()
                        : element.getSimpleName().toString();
                int line = stub.symbolLines() != null
                        ? stub.symbolLines().getOrDefault(symbolName, 0)
                        : 0;
                Range ktRange = new Range(new Position(line, 0), new Position(line, 0));
                return Optional.of(new Location(stub.originKotlinUri().toString(), ktRange));
            }
            URI srcUri = normalizeUri(srcFile.toUri());
            String content = readCurrentContent(srcUri);
            if (content == null) {
                return Optional.empty();
            }

            String lombokFieldFallback = element instanceof ExecutableElement exec
                    ? extractAccessorFieldName(exec.getSimpleName().toString())
                    : null;

            Range range = locateDeclarationInSingleSource(srcUri, content, element, lombokFieldFallback);
            return Optional.of(new Location(srcUri.toString(), range));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private static Range locateDeclarationInSingleSource(
            URI uri,
            String source,
            Element element,
            String lombokFieldFallback
    ) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return new Range(new Position(0, 0), new Position(0, 0));
        }
        ElementKind kind = element.getKind();
        String ownerSimple = element.getEnclosingElement() != null
                ? element.getEnclosingElement().getSimpleName().toString()
                : "";
        String symbolName = kind == ElementKind.CONSTRUCTOR
                ? ownerSimple
                : element.getSimpleName().toString();
        List<String> expectedParamTypes = null;
        if ((kind == ElementKind.CONSTRUCTOR || kind == ElementKind.METHOD)
                && element instanceof ExecutableElement exec) {
            expectedParamTypes = new ArrayList<>(exec.getParameters().size());
            for (VariableElement p : exec.getParameters()) {
                expectedParamTypes.add(JarSourceResolver.simplifyTypeForMatch(p.asType().toString()));
            }
        }
        final List<String> targetParams = expectedParamTypes;

        JavaFileObject fileObj = new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        try {
            JavacTask task = (JavacTask) compiler.getTask(null, null, d -> {}, List.of(), null, List.of(fileObj));
            Trees trees = Trees.instance(task);
            SourcePositions positions = trees.getSourcePositions();
            final Range[] exactMatch = new Range[1];
            final Range[] arityMatch = new Range[1];
            final Range[] firstMethodMatch = new Range[1];
            final Range[] fieldFallbackMatch = new Range[1];
            final Range[] classFallbackMatch = new Range[1];

            for (CompilationUnitTree unit : task.parse()) {
                LineMap lm = unit.getLineMap();
                java.util.Deque<String> ownerStack = new java.util.ArrayDeque<>();
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitClass(ClassTree node, Void unused) {
                        String n = node.getSimpleName().toString();
                        if (symbolName.equals(n)) {
                            Range r = findDeclNameRange(unit, node, positions, lm, source, n);
                            if (kind == ElementKind.CLASS || kind == ElementKind.INTERFACE
                                    || kind == ElementKind.ENUM || kind == ElementKind.RECORD
                                    || kind == ElementKind.ANNOTATION_TYPE) {
                                if (exactMatch[0] == null) exactMatch[0] = r;
                            } else if (kind == ElementKind.CONSTRUCTOR && classFallbackMatch[0] == null) {
                                classFallbackMatch[0] = r;
                            }
                        }
                        ownerStack.push(n);
                        try {
                            return super.visitClass(node, unused);
                        } finally {
                            ownerStack.pop();
                        }
                    }

                    @Override
                    public Void visitMethod(MethodTree node, Void unused) {
                        String currentOwner = ownerStack.isEmpty() ? "" : ownerStack.peek();
                        if (!ownerSimple.isEmpty() && !ownerSimple.equals(currentOwner)) {
                            return super.visitMethod(node, unused);
                        }
                        String n = node.getName().toString();
                        boolean isCtor = "<init>".equals(n);
                        boolean matchesKindAndName = (isCtor && kind == ElementKind.CONSTRUCTOR)
                                || (!isCtor && symbolName.equals(n) && kind == ElementKind.METHOD);
                        if (matchesKindAndName) {
                            Range r = findDeclNameRange(unit, node, positions, lm, source, isCtor ? symbolName : n);
                            if (firstMethodMatch[0] == null) {
                                firstMethodMatch[0] = r;
                            }
                            if (targetParams != null) {
                                List<String> declParams = new ArrayList<>(node.getParameters().size());
                                for (VariableTree p : node.getParameters()) {
                                    String rawType = p.getType() != null ? p.getType().toString() : "";
                                    declParams.add(JarSourceResolver.simplifyTypeForMatch(rawType));
                                }
                                if (declParams.size() == targetParams.size()) {
                                    if (arityMatch[0] == null) {
                                        arityMatch[0] = r;
                                    }
                                    if (exactMatch[0] == null && JarSourceResolver.paramsMatch(declParams, targetParams)) {
                                        exactMatch[0] = r;
                                    }
                                }
                            } else if (exactMatch[0] == null) {
                                exactMatch[0] = r;
                            }
                        }
                        return super.visitMethod(node, unused);
                    }

                    @Override
                    public Void visitVariable(VariableTree node, Void unused) {
                        String n = node.getName().toString();
                        if (symbolName.equals(n)
                                && (kind == ElementKind.FIELD || kind == ElementKind.ENUM_CONSTANT
                                || kind == ElementKind.RECORD_COMPONENT)
                                && exactMatch[0] == null) {
                            exactMatch[0] = findDeclNameRange(unit, node, positions, lm, source, n);
                        }
                        if (lombokFieldFallback != null && lombokFieldFallback.equals(n)
                                && fieldFallbackMatch[0] == null) {
                            fieldFallbackMatch[0] = findDeclNameRange(unit, node, positions, lm, source, n);
                        }
                        return super.visitVariable(node, unused);
                    }
                }.scan(unit, null);
            }
            if (exactMatch[0] != null) return exactMatch[0];
            if (arityMatch[0] != null) return arityMatch[0];
            if (firstMethodMatch[0] != null) return firstMethodMatch[0];
            if (fieldFallbackMatch[0] != null) return fieldFallbackMatch[0];
            if (classFallbackMatch[0] != null) return classFallbackMatch[0];
        } catch (Exception ignored) {
        }
        return new Range(new Position(0, 0), new Position(0, 0));
    }

    private Map<String, VirtualJavaStub> collectKotlinStubsForModule(
            WorkspaceContext workspace,
            ModuleInfo targetModule
    ) {
        HostServices hs = this.hostServices;
        if (hs == null || hs.bridge() == null || workspace == null || targetModule == null) {
            return Map.of();
        }
        CrossLanguageBridge bridge = hs.bridge();
        Map<String, VirtualJavaStub> stubs = new HashMap<>();
        List<ModuleInfo> modulesToCheck = workspaceIndex.collectVisibleModules(workspace, targetModule);
        if (modulesToCheck.isEmpty()) {
            modulesToCheck = List.of(targetModule);
        }
        for (ModuleInfo mod : modulesToCheck) {
            if (mod.getLanguages() != null && mod.getLanguages().contains("kotlin")) {
                for (VirtualJavaStub stub : bridge.getKotlinJavaStubs(workspace.getWorkspaceId(), mod.getName())) {
                    if (stub != null && stub.fqn() != null) {
                        stubs.putIfAbsent(stub.fqn(), stub);
                    }
                }
            }
        }
        return stubs;
    }

    /**
     * Wraps {@link StandardJavaFileManager} so {@code SOURCE_PATH} reads serve unsaved in-memory editor buffers
     * from {@link #openDocuments} and synthesized Kotlin {@link VirtualJavaStub}s when present.
     */
    private static final class InMemorySourceFileManager extends ForwardingJavaFileManager<StandardJavaFileManager> {
        private final Map<URI, String> openDocuments;
        private final Map<String, VirtualJavaStub> kotlinStubs;
        private final Set<URI> excludedSourceUris;

        InMemorySourceFileManager(StandardJavaFileManager fileManager, Map<URI, String> openDocuments) {
            this(fileManager, openDocuments, Map.of(), Set.of());
        }

        InMemorySourceFileManager(
                StandardJavaFileManager fileManager,
                Map<URI, String> openDocuments,
                Map<String, VirtualJavaStub> kotlinStubs
        ) {
            this(fileManager, openDocuments, kotlinStubs, Set.of());
        }

        InMemorySourceFileManager(
                StandardJavaFileManager fileManager,
                Map<URI, String> openDocuments,
                Map<String, VirtualJavaStub> kotlinStubs,
                Set<URI> excludedSourceUris
        ) {
            super(fileManager);
            this.openDocuments = openDocuments;
            this.kotlinStubs = kotlinStubs != null ? kotlinStubs : Map.of();
            this.excludedSourceUris = excludedSourceUris != null ? excludedSourceUris : Set.of();
        }

        @Override
        public JavaFileObject getJavaFileForInput(Location location, String className, JavaFileObject.Kind kind)
                throws IOException {
            if (location == StandardLocation.SOURCE_PATH && kind == JavaFileObject.Kind.SOURCE) {
                VirtualJavaStub stub = kotlinStubs.get(className);
                if (stub != null) {
                    return new VirtualStubJavaFileObject(stub);
                }
            }
            JavaFileObject jfo = super.getJavaFileForInput(location, className, kind);
            if (location == StandardLocation.SOURCE_PATH
                    && kind == JavaFileObject.Kind.SOURCE
                    && jfo != null
                    && !excludedSourceUris.isEmpty()
                    && excludedSourceUris.contains(normalizeUri(jfo.toUri()))) {
                return null;
            }
            return wrapIfInMemory(jfo, kind);
        }

        @Override
        public Iterable<JavaFileObject> list(
                Location location,
                String packageName,
                Set<JavaFileObject.Kind> kinds,
                boolean recurse
        ) throws IOException {
            Iterable<JavaFileObject> base = super.list(location, packageName, kinds, recurse);
            boolean includeStubs = location == StandardLocation.SOURCE_PATH
                    && kinds.contains(JavaFileObject.Kind.SOURCE)
                    && !kotlinStubs.isEmpty();
            if (!kinds.contains(JavaFileObject.Kind.SOURCE)) {
                return base;
            }
            List<JavaFileObject> wrapped = new ArrayList<>();
            for (JavaFileObject jfo : base) {
                if (location == StandardLocation.SOURCE_PATH
                        && jfo.getKind() == JavaFileObject.Kind.SOURCE
                        && !excludedSourceUris.isEmpty()
                        && excludedSourceUris.contains(normalizeUri(jfo.toUri()))) {
                    continue;
                }
                wrapped.add(wrapIfInMemory(jfo, jfo.getKind()));
            }
            if (includeStubs) {
                String pkg = packageName == null ? "" : packageName;
                for (VirtualJavaStub stub : kotlinStubs.values()) {
                    String stubPkg = stub.packageName() == null ? "" : stub.packageName();
                    boolean match = recurse
                            ? (pkg.isEmpty() || stubPkg.equals(pkg) || stubPkg.startsWith(pkg + "."))
                            : stubPkg.equals(pkg);
                    if (match) {
                        wrapped.add(new VirtualStubJavaFileObject(stub));
                    }
                }
            }
            return wrapped;
        }

        @Override
        public String inferBinaryName(Location location, JavaFileObject file) {
            if (file instanceof VirtualStubJavaFileObject stubJfo) {
                return stubJfo.stub().fqn();
            }
            return super.inferBinaryName(location, unwrap(file));
        }

        @Override
        public boolean isSameFile(javax.tools.FileObject a, javax.tools.FileObject b) {
            if (a instanceof VirtualStubJavaFileObject || b instanceof VirtualStubJavaFileObject) {
                return a != null && b != null && a.toUri().equals(b.toUri());
            }
            javax.tools.FileObject ua = a instanceof JavaFileObject ja ? unwrap(ja) : a;
            javax.tools.FileObject ub = b instanceof JavaFileObject jb ? unwrap(jb) : b;
            return super.isSameFile(ua, ub);
        }

        @Override
        public void close() {
            // Underlying StandardJavaFileManager is cached per workspace and closed by invalidateWorkspaceCache().
        }

        private JavaFileObject wrapIfInMemory(JavaFileObject jfo, JavaFileObject.Kind kind) {
            if (jfo == null || kind != JavaFileObject.Kind.SOURCE) {
                return jfo;
            }
            URI uri = normalizeUri(jfo.toUri());
            String inMem = openDocuments.get(uri);
            if (inMem != null) {
                return new InMemoryJavaFileObject(jfo, inMem);
            }
            // Bypass StandardJavaFileManager's internal contentCache (which does not invalidate on disk writes)
            // so newly created or edited-and-closed sibling .java files are always read fresh from disk.
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                return new FreshDiskJavaFileObject(jfo, Path.of(uri));
            }
            return jfo;
        }

        private static JavaFileObject unwrap(JavaFileObject jfo) {
            if (jfo instanceof InMemoryJavaFileObject mem) {
                return mem.delegate();
            }
            if (jfo instanceof FreshDiskJavaFileObject disk) {
                return disk.delegate();
            }
            return jfo;
        }

        static final class VirtualStubJavaFileObject extends SimpleJavaFileObject {
            private final VirtualJavaStub stub;

            VirtualStubJavaFileObject(VirtualJavaStub stub) {
                super(URI.create("string:///" + stub.fqn().replace('.', '/') + Kind.SOURCE.extension), Kind.SOURCE);
                this.stub = stub;
            }

            VirtualJavaStub stub() {
                return stub;
            }

            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return stub.javaSource();
            }
        }

        private static final class InMemoryJavaFileObject extends ForwardingJavaFileObject<JavaFileObject> {
            private final String content;

            InMemoryJavaFileObject(JavaFileObject delegate, String content) {
                super(delegate);
                this.content = content;
            }

            JavaFileObject delegate() {
                return fileObject;
            }

            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return content;
            }

            @Override
            public java.io.Reader openReader(boolean ignoreEncodingErrors) {
                return new java.io.StringReader(content);
            }

            @Override
            public java.io.InputStream openInputStream() {
                return new java.io.ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
            }

            @Override
            public long getLastModified() {
                return System.currentTimeMillis();
            }
        }

        private static final class FreshDiskJavaFileObject extends ForwardingJavaFileObject<JavaFileObject> {
            private final Path path;

            FreshDiskJavaFileObject(JavaFileObject delegate, Path path) {
                super(delegate);
                this.path = path;
            }

            JavaFileObject delegate() {
                return fileObject;
            }

            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) throws IOException {
                if (Files.isRegularFile(path)) {
                    return Files.readString(path, StandardCharsets.UTF_8);
                }
                return super.getCharContent(ignoreEncodingErrors);
            }

            @Override
            public java.io.Reader openReader(boolean ignoreEncodingErrors) throws IOException {
                if (Files.isRegularFile(path)) {
                    return Files.newBufferedReader(path, StandardCharsets.UTF_8);
                }
                return super.openReader(ignoreEncodingErrors);
            }

            @Override
            public java.io.InputStream openInputStream() throws IOException {
                if (Files.isRegularFile(path)) {
                    return Files.newInputStream(path);
                }
                return super.openInputStream();
            }

            @Override
            public long getLastModified() {
                try {
                    if (Files.isRegularFile(path)) {
                        return Files.getLastModifiedTime(path).toMillis();
                    }
                } catch (IOException ignored) {
                }
                return super.getLastModified();
            }
        }
    }

    private Optional<Location> resolveLombokGeneratedFieldLocation(
            AnalysisSession session,
            Element resolvedElement,
            TreePath declPath
    ) {
        if (!(resolvedElement instanceof ExecutableElement exec) || !(declPath.getLeaf() instanceof MethodTree mt)) {
            return Optional.empty();
        }
        String methodName = mt.getName().toString();
        String fieldName = extractAccessorFieldName(methodName);
        if (fieldName == null) {
            return Optional.empty();
        }
        CompilationUnitTree declUnit = declPath.getCompilationUnit();
        String sourceText = readCurrentContent(normalizeUri(declUnit.getSourceFile().toUri()));
        if (sourceText != null) {
            long startPos = session.positions().getStartPosition(declUnit, mt);
            if (startPos >= 0 && startPos < sourceText.length()) {
                int endCheck = (int) Math.min(sourceText.length(), startPos + 120);
                String snippet = sourceText.substring((int) startPos, endCheck);
                if (snippet.contains(methodName + "(") || snippet.contains(methodName + " (")) {
                    return Optional.empty(); // Real source method exists
                }
            }
        }
        return findFieldLocationInEnclosingClass(session, exec.getEnclosingElement(), fieldName);
    }

    private Optional<Location> resolveLombokFieldByEnclosingClass(
            AnalysisSession session,
            ExecutableElement exec
    ) {
        String fieldName = extractAccessorFieldName(exec.getSimpleName().toString());
        if (fieldName == null) {
            return Optional.empty();
        }
        return findFieldLocationInEnclosingClass(session, exec.getEnclosingElement(), fieldName);
    }

    private Optional<Location> findFieldLocationInEnclosingClass(
            AnalysisSession session,
            Element enclosingClass,
            String fieldName
    ) {
        if (enclosingClass == null) {
            return Optional.empty();
        }
        TreePath classPath = session.trees.getPath(enclosingClass);
        if (classPath == null || !(classPath.getLeaf() instanceof ClassTree ct)) {
            return Optional.empty();
        }
        CompilationUnitTree declUnit = classPath.getCompilationUnit();
        String unitText = readCurrentContent(normalizeUri(declUnit.getSourceFile().toUri()));
        LineMap lm = declUnit.getLineMap();
        for (Tree member : ct.getMembers()) {
            if (member instanceof VariableTree vt && vt.getName().toString().equals(fieldName)) {
                Range r = findDeclNameRange(declUnit, vt, session.positions(), lm, unitText, fieldName);
                return Optional.of(new Location(declUnit.getSourceFile().toUri().toString(), r));
            }
        }
        return Optional.empty();
    }

    private static String extractAccessorFieldName(String methodName) {
        if (methodName.startsWith("set") && methodName.length() > 3 && Character.isUpperCase(methodName.charAt(3))) {
            return Character.toLowerCase(methodName.charAt(3)) + methodName.substring(4);
        }
        if (methodName.startsWith("get") && methodName.length() > 3 && Character.isUpperCase(methodName.charAt(3))) {
            return Character.toLowerCase(methodName.charAt(3)) + methodName.substring(4);
        }
        if (methodName.startsWith("is") && methodName.length() > 2 && Character.isUpperCase(methodName.charAt(2))) {
            return Character.toLowerCase(methodName.charAt(2)) + methodName.substring(3);
        }
        return null;
    }

    private static volatile Path cachedBundledLombokJar;
    private static volatile boolean bundledLombokSearched;

    /**
     * Resolves the Lombok processor JAR(s) to use for in-process {@code javac} runs.
     * User projects often declare older Lombok versions (e.g. 1.18.16-1.18.36) in {@code pom.xml}
     * that crash on newer server JDKs (e.g. JDK 25 {@code TypeTag.UNKNOWN}). When the project uses
     * Lombok and a newer bundled Lombok JAR is available on the server runtime classpath, we prefer
     * the bundled processor JAR while keeping the project's own JAR on {@code CLASS_PATH}.
     */
    private List<File> resolveInProcessLombokProcessorJars(List<Path> processorPath) {
        List<File> projectLombokJars = collectLombokProcessorJars(processorPath);
        if (projectLombokJars.isEmpty()) {
            return List.of();
        }
        Path bundled = findBundledLombokJar();
        if (bundled == null) {
            return projectLombokJars;
        }
        int[] bundledVer = parseLombokVersion(bundled);
        int[] highestProjectVer = null;
        for (File jar : projectLombokJars) {
            int[] ver = parseLombokVersion(jar.toPath());
            if (ver != null && (highestProjectVer == null || compareVersions(ver, highestProjectVer) > 0)) {
                highestProjectVer = ver;
            }
        }
        if (bundledVer != null && (highestProjectVer == null || compareVersions(bundledVer, highestProjectVer) >= 0)) {
            return List.of(bundled.toFile());
        }
        return projectLombokJars;
    }

    private static Path findBundledLombokJar() {
        if (bundledLombokSearched) {
            return cachedBundledLombokJar;
        }
        bundledLombokSearched = true;
        try {
            Class<?> mainClass = Class.forName("lombok.launch.Main", false, JavaCompilerEngine.class.getClassLoader());
            var codeSource = mainClass.getProtectionDomain() != null
                    ? mainClass.getProtectionDomain().getCodeSource()
                    : null;
            if (codeSource != null && codeSource.getLocation() != null) {
                Path jarPath = Path.of(codeSource.getLocation().toURI()).toAbsolutePath().normalize();
                if (Files.isRegularFile(jarPath) && jarPath.toString().endsWith(".jar")) {
                    cachedBundledLombokJar = jarPath;
                    return jarPath;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static final java.util.regex.Pattern LOMBOK_VERSION_PATTERN =
            java.util.regex.Pattern.compile("lombok[-_]?(\\d+)\\.(\\d+)\\.(\\d+)");

    private static int[] parseLombokVersion(Path jarPath) {
        if (jarPath == null) {
            return null;
        }
        String name = jarPath.getFileName().toString();
        java.util.regex.Matcher m = LOMBOK_VERSION_PATTERN.matcher(name);
        if (m.find()) {
            return new int[]{
                    Integer.parseInt(m.group(1)),
                    Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3))
            };
        }
        return null;
    }

    private static int compareVersions(int[] a, int[] b) {
        int len = Math.min(a.length, b.length);
        for (int i = 0; i < len; i++) {
            if (a[i] != b[i]) {
                return Integer.compare(a[i], b[i]);
            }
        }
        return Integer.compare(a.length, b.length);
    }

    private List<File> collectLombokProcessorJars(List<Path> processorPath) {
        List<File> result = new ArrayList<>();
        for (Path p : processorPath) {
            if (!Files.isRegularFile(p) || !p.toString().endsWith(".jar")) {
                continue;
            }
            boolean isLombok = jarIsLombokProcessorCache.computeIfAbsent(p, jarPath -> {
                try (java.util.jar.JarFile jar = new java.util.jar.JarFile(jarPath.toFile())) {
                    var entry = jar.getJarEntry("META-INF/services/javax.annotation.processing.Processor");
                    if (entry == null) {
                        return false;
                    }
                    try (var is = jar.getInputStream(entry)) {
                        String content = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                        return content.contains("lombok.");
                    }
                } catch (IOException e) {
                    return false;
                }
            });
            if (isLombok) {
                result.add(p.toFile());
            }
        }
        return result;
    }

    private static boolean matchesReferenceTarget(Elements elements, Element target, Element candidate) {
        if (target == null || candidate == null) {
            return false;
        }
        if (target.equals(candidate)) {
            return true;
        }
        if (target instanceof ExecutableElement targetExec
                && candidate instanceof ExecutableElement candExec
                && candExec.getEnclosingElement() instanceof TypeElement candOwner
                && targetExec.getEnclosingElement() instanceof TypeElement targetOwner) {
            return elements.overrides(candExec, targetExec, candOwner)
                    || elements.overrides(targetExec, candExec, targetOwner);
        }
        return false;
    }

    AnalysisSession openSession(URI fileUri) throws IOException {
        URI normalizedUri = normalizeUri(fileUri);
        if (isVirtualUri(normalizedUri)) {
            return getOrCreateVirtualSession(normalizedUri);
        }
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(Path.of(normalizedUri)).orElse(null);
        return createSession(normalizedUri, workspace);
    }

    AnalysisSession openMultiFileSession(URI fileUri, String searchToken) throws IOException {
        URI normalizedUri = normalizeUri(fileUri);
        if (isVirtualUri(normalizedUri)) {
            return getOrCreateVirtualSession(normalizedUri);
        }
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);
        List<Path> candidates = (workspace != null && searchToken != null && !searchToken.isBlank())
                ? prefilterWorkspaceFilesContaining(workspace, searchToken)
                : List.of(targetPath);
        return createMultiFileSession(normalizedUri, candidates, workspace);
    }

    private String readContentFromSnapshot(URI normalizedUri, Map<URI, String> documentSnapshot) {
        if (documentSnapshot != null) {
            String inMem = documentSnapshot.get(normalizedUri);
            if (inMem != null) {
                return inMem;
            }
        }
        return readCurrentContent(normalizedUri);
    }

    private JavaFileObject toJavaFileObject(URI uri, Path path) {
        return toJavaFileObject(uri, path, openDocuments);
    }

    private JavaFileObject toJavaFileObject(URI uri, Path path, Map<URI, String> documentSnapshot) {
        String inMemory = documentSnapshot != null ? documentSnapshot.get(uri) : openDocuments.get(uri);
        if (inMemory != null) {
            return new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return inMemory;
                }
            };
        }
        return new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) throws IOException {
                return Files.readString(path, StandardCharsets.UTF_8);
            }
        };
    }

    static String resolveIncrementalTargetVersion(
            Path outDir,
            List<Path> dirtyFiles,
            List<Path> sourceRoots,
            String workspaceTargetJavaVersion
    ) {
        String existingVer = detectExistingClassfileJavaVersion(outDir, dirtyFiles, sourceRoots);
        if (existingVer != null) {
            return existingVer;
        }
        return workspaceTargetJavaVersion;
    }

    /**
     * Reads the classfile major version of existing compiled output in {@code outDir} so incremental
     * javac matches the bytecode version already loaded by the target JVM (avoiding JDWP HCR
     * NestHost/NestMembers attribute drift such as JDK 8 vs JDK 11+).
     */
    static String detectExistingClassfileJavaVersion(
            Path outDir,
            List<Path> dirtyFiles,
            List<Path> sourceRoots
    ) {
        if (outDir == null || !Files.isDirectory(outDir)) {
            return null;
        }
        if (dirtyFiles != null && sourceRoots != null) {
            for (Path df : dirtyFiles) {
                Path normDf = df.toAbsolutePath().normalize();
                for (Path sr : sourceRoots) {
                    if (sr == null) {
                        continue;
                    }
                    Path normSr = sr.toAbsolutePath().normalize();
                    if (normDf.startsWith(normSr)) {
                        Path rel = normSr.relativize(normDf);
                        String relStr = rel.toString();
                        if (relStr.endsWith(".java")) {
                            Path classFile = outDir.resolve(relStr.substring(0, relStr.length() - 5) + ".class");
                            String ver = readClassfileJavaVersion(classFile);
                            if (ver != null) {
                                return ver;
                            }
                        }
                    }
                }
            }
        }
        try (var stream = Files.walk(outDir)) {
            var it = stream.filter(p -> Files.isRegularFile(p)
                    && p.getFileName().toString().endsWith(".class")
                    && !p.getFileName().toString().equals("module-info.class")
                    && !p.getFileName().toString().equals("package-info.class")).iterator();
            int checked = 0;
            while (it.hasNext() && checked < 8) {
                checked++;
                String ver = readClassfileJavaVersion(it.next());
                if (ver != null) {
                    return ver;
                }
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    static String readClassfileJavaVersion(Path classFile) {
        if (classFile == null || !Files.isRegularFile(classFile)) {
            return null;
        }
        byte[] header = new byte[8];
        try (var in = Files.newInputStream(classFile)) {
            int n = in.readNBytes(header, 0, header.length);
            if (n < 8) {
                return null;
            }
        } catch (IOException e) {
            return null;
        }
        if ((header[0] & 0xFF) != 0xCA || (header[1] & 0xFF) != 0xFE
                || (header[2] & 0xFF) != 0xBA || (header[3] & 0xFF) != 0xBE) {
            return null;
        }
        int major = ((header[6] & 0xFF) << 8) | (header[7] & 0xFF);
        int javaFeature = major - 44;
        return javaFeature >= 8 ? String.valueOf(javaFeature) : null;
    }

    static String resolveEffectiveTargetJavaVersion(WorkspaceContext workspace, ModuleInfo module) {
        if (module != null && module.getTargetJavaVersion() != null && !module.getTargetJavaVersion().isBlank()) {
            return module.getTargetJavaVersion().trim();
        }
        if (workspace != null && workspace.getTargetJavaVersion() != null && !workspace.getTargetJavaVersion().isBlank()) {
            return workspace.getTargetJavaVersion().trim();
        }
        return null;
    }

    private static String parseTargetJavaFeature(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("1.")) {
            trimmed = trimmed.substring(2);
        }
        try {
            int v = Integer.parseInt(trimmed);
            if (v >= 8) {
                return String.valueOf(v);
            }
        } catch (NumberFormatException ignored) {
        }
        return null;
    }

    private static String normalizeReleaseVersion(String raw) {
        String feature = parseTargetJavaFeature(raw);
        if (feature == null) {
            return null;
        }
        int v = Integer.parseInt(feature);
        return v <= Runtime.version().feature() ? feature : null;
    }

    private static CompilationUnitTree findUnit(Iterable<? extends CompilationUnitTree> units, URI normalizedUri) {
        if (isVirtualUri(normalizedUri)) {
            for (CompilationUnitTree unit : units) {
                return unit;
            }
            return null;
        }
        for (CompilationUnitTree unit : units) {
            if (normalizeUri(unit.getSourceFile().toUri()).equals(normalizedUri)) {
                return unit;
            }
        }
        return null;
    }

    private String readCurrentContent(URI normalizedUri) {
        if (isVirtualUri(normalizedUri)) {
            String virtual = virtualDocuments.get(normalizedUri);
            if (virtual != null) {
                return virtual;
            }
            try {
                return jarSourceResolver.resolve(normalizedUri.toString()).getContent();
            } catch (Exception e) {
                return null;
            }
        }
        String inMem = openDocuments.get(normalizedUri);
        if (inMem != null) {
            return inMem;
        }
        return readDiskContent(normalizedUri);
    }

    private static String readDiskContent(URI normalizedUri) {
        if (normalizedUri == null || !"file".equalsIgnoreCase(normalizedUri.getScheme())) {
            return null;
        }
        try {
            return Files.readString(Path.of(normalizedUri), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    List<String> resolveParameterNames(AnalysisSession session, ExecutableElement exec) {
        return parameterNameReader.resolveParameterNames(session, jarSourceResolver, exec);
    }

    private String formatElementSignature(AnalysisSession session, Element element) {
        if (element instanceof ExecutableElement exec) {
            List<? extends VariableElement> rawParams = exec.getParameters();
            List<String> paramNames = resolveParameterNames(session, exec);
            StringBuilder params = new StringBuilder();
            for (int i = 0; i < rawParams.size(); i++) {
                if (i > 0) params.append(", ");
                params.append(simplifyTypeName(rawParams.get(i).asType().toString()))
                        .append(' ')
                        .append(paramNames.get(i));
            }
            String name = exec.getKind() == ElementKind.CONSTRUCTOR
                    ? exec.getEnclosingElement().getSimpleName().toString()
                    : exec.getSimpleName().toString();
            String ret = exec.getKind() == ElementKind.CONSTRUCTOR
                    ? ""
                    : simplifyTypeName(exec.getReturnType().toString()) + " ";
            String owner = exec.getEnclosingElement() instanceof TypeElement te
                    ? te.getQualifiedName().toString() + "."
                    : "";
            return ret + owner + name + "(" + params + ")";
        }
        if (element instanceof VariableElement varEl) {
            return simplifyTypeName(varEl.asType().toString()) + " " + varEl.getSimpleName();
        }
        if (element instanceof TypeElement typeEl) {
            String kind = switch (typeEl.getKind()) {
                case INTERFACE -> "interface";
                case ENUM -> "enum";
                case ANNOTATION_TYPE -> "@interface";
                case RECORD -> "record";
                default -> "class";
            };
            return kind + " " + typeEl.getQualifiedName();
        }
        return element.toString();
    }

    private static String simplifyTypeName(String fqn) {
        return fqn.replace("java.lang.", "");
    }

    private static TreePath findEnclosingCall(TreePath path) {
        TreePath current = path;
        while (current != null) {
            Tree leaf = current.getLeaf();
            if (leaf instanceof MethodInvocationTree || leaf instanceof NewClassTree) {
                return current;
            }
            current = current.getParentPath();
        }
        return null;
    }

    private static int countActiveParameter(
            CompilationUnitTree unit,
            SourcePositions positions,
            Tree callTree,
            long offset
    ) {
        List<? extends ExpressionTree> args = callTree instanceof MethodInvocationTree mi
                ? mi.getArguments()
                : (callTree instanceof NewClassTree nc ? nc.getArguments() : List.of());
        int index = 0;
        for (ExpressionTree arg : args) {
            long argEnd = positions.getEndPosition(unit, arg);
            if (argEnd >= 0 && offset > argEnd) {
                index++;
            }
        }
        return index;
    }

    private static TypeElement findEnclosingTypeElement(Trees trees, TreePath path) {
        TreePath cur = path;
        while (cur != null) {
            if (cur.getLeaf() instanceof ClassTree) {
                Element el = trees.getElement(cur);
                if (el instanceof TypeElement te) {
                    return te;
                }
            }
            cur = cur.getParentPath();
        }
        return null;
    }

    private static TypeElement resolveNewClassTypeElement(
            AnalysisSession session,
            TreePath callPath,
            NewClassTree nc,
            Element callElement
    ) {
        if (callElement instanceof ExecutableElement exec && exec.getEnclosingElement() instanceof TypeElement te) {
            return te;
        }
        if (callElement instanceof TypeElement te) {
            return te;
        }
        TreePath idPath = new TreePath(callPath, nc.getIdentifier());
        Element idEl = session.trees.getElement(idPath);
        if (idEl instanceof TypeElement te) {
            return te;
        }
        TypeMirror idType = session.trees.getTypeMirror(idPath);
        if (idType instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
            return te;
        }
        TypeMirror ncType = session.trees.getTypeMirror(callPath);
        if (ncType instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
            return te;
        }
        return null;
    }

    private static List<ExecutableElement> resolveUnattributedMethodOverloads(
            AnalysisSession session,
            TreePath callPath,
            MethodInvocationTree mi,
            TypeElement enclosingClass
    ) {
        ExpressionTree select = mi.getMethodSelect();
        if (select instanceof MemberSelectTree ms) {
            String methodName = ms.getIdentifier().toString();
            TreePath msPath = new TreePath(callPath, ms);
            TreePath receiverPath = new TreePath(msPath, ms.getExpression());
            Element recEl = session.trees.getElement(receiverPath);
            boolean staticOnly = recEl instanceof TypeElement;
            TypeElement owner = null;
            if (recEl instanceof TypeElement te) {
                owner = te;
            } else {
                TypeMirror recType = session.trees.getTypeMirror(receiverPath);
                if (recType instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
                    owner = te;
                }
            }
            if (owner == null) {
                return List.of();
            }
            boolean sameClass = enclosingClass != null && enclosingClass.equals(owner);
            return collectMethodOverloads(session.elements, owner, methodName, sameClass, staticOnly);
        }
        if (select instanceof IdentifierTree id && enclosingClass != null) {
            return collectMethodOverloads(session.elements, enclosingClass,
                    id.getName().toString(), true, false);
        }
        return List.of();
    }

    private static List<ExecutableElement> collectMethodOverloads(
            Elements elements,
            TypeElement owner,
            String methodName,
            boolean includePrivate,
            boolean staticOnly
    ) {
        List<ExecutableElement> result = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        Iterable<? extends Element> members = elements != null ? elements.getAllMembers(owner) : owner.getEnclosedElements();
        for (Element member : members) {
            if (!(member instanceof ExecutableElement exec) || exec.getKind() != ElementKind.METHOD) {
                continue;
            }
            if (!methodName.equals(exec.getSimpleName().toString())) {
                continue;
            }
            if (!includePrivate && exec.getModifiers().contains(Modifier.PRIVATE)) {
                continue;
            }
            if (staticOnly && !exec.getModifiers().contains(Modifier.STATIC)) {
                continue;
            }
            String key = signatureDedupKey(exec);
            if (seen.add(key)) {
                result.add(exec);
            }
        }
        result.sort(java.util.Comparator.comparingInt(e -> e.getParameters().size()));
        return result;
    }

    private static List<ExecutableElement> collectConstructorOverloads(TypeElement owner, boolean includePrivate) {
        List<ExecutableElement> result = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        for (Element enclosed : owner.getEnclosedElements()) {
            if (!(enclosed instanceof ExecutableElement exec) || exec.getKind() != ElementKind.CONSTRUCTOR) {
                continue;
            }
            if (!includePrivate && exec.getModifiers().contains(Modifier.PRIVATE)) {
                continue;
            }
            String key = signatureDedupKey(exec);
            if (seen.add(key)) {
                result.add(exec);
            }
        }
        result.sort(java.util.Comparator.comparingInt(e -> e.getParameters().size()));
        return result;
    }

    private static String signatureDedupKey(ExecutableElement exec) {
        StringBuilder sb = new StringBuilder(exec.getSimpleName().toString()).append('(');
        List<? extends VariableElement> params = exec.getParameters();
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(simplifyTypeName(params.get(i).asType().toString()));
        }
        return sb.append(')').toString();
    }

    private SignatureInformation toSignatureInformation(AnalysisSession session, ExecutableElement exec) {
        List<ParameterInformation> paramInfos = new ArrayList<>();
        StringBuilder paramsLabel = new StringBuilder();
        List<? extends VariableElement> params = exec.getParameters();
        List<String> paramNames = resolveParameterNames(session, exec);
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) {
                paramsLabel.append(", ");
            }
            VariableElement p = params.get(i);
            String pLabel = simplifyTypeName(p.asType().toString()) + " " + paramNames.get(i);
            paramsLabel.append(pLabel);
            paramInfos.add(new ParameterInformation(pLabel));
        }
        String name = exec.getKind() == ElementKind.CONSTRUCTOR
                ? exec.getEnclosingElement().getSimpleName().toString()
                : exec.getSimpleName().toString();
        String label = name + "(" + paramsLabel + ")";
        SignatureInformation sig = new SignatureInformation(label);
        sig.setParameters(paramInfos);
        return sig;
    }

    private static int findAnnotationAtIndex(String beforeCursor) {
        int i = beforeCursor.length() - 1;
        while (i >= 0 && Character.isJavaIdentifierPart(beforeCursor.charAt(i))) {
            i--;
        }
        if (i >= 0 && beforeCursor.charAt(i) == '@') {
            if (i == 0 || !Character.isJavaIdentifierPart(beforeCursor.charAt(i - 1))) {
                return i;
            }
        }
        return -1;
    }

    Set<Path> visibleSourceRootsForFile(URI normalizedUri) {
        if (normalizedUri == null || !"file".equals(normalizedUri.getScheme())) {
            return null;
        }
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);
        if (workspace == null) {
            return null;
        }
        ModuleInfo module = workspaceIndex.findModuleForFile(workspace, targetPath).orElse(null);
        if (module == null) {
            return null;
        }
        boolean test = workspaceIndex.isTestFile(module, targetPath);
        return new java.util.LinkedHashSet<>(workspaceIndex.collectSourceRoots(workspace, module, test));
    }

    Set<Path> visibleJarsForFile(URI normalizedUri) {
        if (normalizedUri == null || !"file".equals(normalizedUri.getScheme())) {
            return null;
        }
        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);
        if (workspace == null) {
            return null;
        }
        ModuleInfo module = workspaceIndex.findModuleForFile(workspace, targetPath).orElse(null);
        if (module == null) {
            return null;
        }
        boolean test = workspaceIndex.isTestFile(module, targetPath);
        return new java.util.LinkedHashSet<>(workspaceIndex.collectClasspath(workspace, module, test));
    }

    private List<CompletionItem> completeAnnotations(URI normalizedUri, String sourceText, String prefix) {
        if (globalClassIndex == null) {
            return List.of();
        }
        String currentPkg = extractPackageName(sourceText);
        Set<String> existingImports = extractExistingImports(sourceText);
        List<GlobalClassIndex.ClassEntry> entries = globalClassIndex.searchAnnotationsByPrefix(
                prefix, currentPkg, 50,
                visibleSourceRootsForFile(normalizedUri),
                visibleJarsForFile(normalizedUri)
        );

        List<CompletionItem> items = new ArrayList<>(entries.size());
        int rank = 0;
        for (GlobalClassIndex.ClassEntry entry : entries) {
            CompletionItem item = new CompletionItem(entry.simpleName());
            item.setKind(CompletionItemKind.Interface);
            item.setDetail("@" + entry.fqn());
            setPackageLabelDetails(item, entry.packageName());
            item.setFilterText(entry.simpleName());
            item.setSortText(String.format("00_%02d_%s", rank++, entry.simpleName()));

            boolean conflict = hasSimpleNameConflict(entry.simpleName(), entry.fqn(), existingImports);
            String insertBase = conflict ? entry.fqn() : entry.simpleName();
            if ("java.lang.SuppressWarnings".equals(entry.fqn())) {
                item.setInsertText(insertBase + "(\"$1\")");
                item.setInsertTextFormat(InsertTextFormat.Snippet);
            } else {
                item.setInsertText(insertBase);
            }

            if (!conflict && needsImport(entry.packageName(), entry.fqn(), currentPkg, existingImports)) {
                TextEdit importEdit = createImportEdit(sourceText, entry.fqn());
                if (importEdit != null) {
                    item.setAdditionalTextEdits(List.of(importEdit));
                }
            }
            items.add(item);
        }
        return items;
    }

    private record AnnotationAttrContext(
            String annotationName,
            String prefix,
            Set<String> usedAttributes
    ) {
    }

    private List<CompletionItem> completeAnnotationAttributes(
            URI normalizedUri,
            String source,
            Position position,
            int lineIdx,
            int col,
            String lineText
    ) {
        int cursorOffset = positionToStringOffset(source, position);
        if (cursorOffset < 0) {
            return null;
        }
        AnnotationAttrContext ctx = detectAnnotationAttributeContext(source, cursorOffset);
        if (ctx == null) {
            return null;
        }

        Path targetPath = Path.of(normalizedUri);
        WorkspaceContext workspace = isVirtualUri(normalizedUri)
                ? null
                : workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);
        try (AnalysisSession session = createSession(normalizedUri, workspace)) {
            if (session == null) {
                return List.of();
            }
            TypeElement annoType = resolveAnnotationTypeElement(session, normalizedUri, source, ctx.annotationName());
            if (annoType == null || annoType.getKind() != ElementKind.ANNOTATION_TYPE) {
                return List.of();
            }

            String prefix = ctx.prefix();
            int wordStart = Math.max(0, col - prefix.length());
            int wordEnd = col;
            if (!prefix.isEmpty()) {
                while (wordEnd < lineText.length() && Character.isJavaIdentifierPart(lineText.charAt(wordEnd))) {
                    wordEnd++;
                }
            }
            Range replaceRange = new Range(new Position(lineIdx, wordStart), new Position(lineIdx, wordEnd));
            String afterWord = lineText.substring(wordEnd).stripLeading();
            boolean hasFollowingEquals = afterWord.startsWith("=");

            List<CompletionItem> items = new ArrayList<>();
            for (Element enclosed : annoType.getEnclosedElements()) {
                if (!(enclosed instanceof ExecutableElement exec)
                        || exec.getKind() != ElementKind.METHOD
                        || !exec.getParameters().isEmpty()) {
                    continue;
                }
                String attrName = exec.getSimpleName().toString();
                if (ctx.usedAttributes().contains(attrName)) {
                    continue;
                }
                int matchScore = prefix.isEmpty() ? 0 : CamelCaseMatcher.matchScore(attrName, prefix);
                if (matchScore < 0) {
                    continue;
                }

                TypeMirror retType = exec.getReturnType();
                String retTypeStr = retType.toString();
                boolean required = exec.getDefaultValue() == null;

                String insertText;
                boolean isSnippet = !hasFollowingEquals;
                if (hasFollowingEquals) {
                    insertText = attrName;
                } else if (retType.getKind() == javax.lang.model.type.TypeKind.ARRAY) {
                    insertText = attrName + " = {$1}";
                } else if ("java.lang.String".equals(retTypeStr)) {
                    insertText = attrName + " = \"$1\"";
                } else if (retTypeStr.startsWith("java.lang.Class")) {
                    insertText = attrName + " = $1.class";
                } else {
                    insertText = attrName + " = $1";
                }

                CompletionItem item = new CompletionItem(attrName);
                item.setKind(CompletionItemKind.Property);
                String detailType = simplifyTypeName(retTypeStr);
                item.setDetail(required
                        ? detailType + " (required)"
                        : detailType + " (default " + exec.getDefaultValue() + ")");
                item.setFilterText(attrName);
                item.setInsertText(insertText);
                if (isSnippet) {
                    item.setInsertTextFormat(InsertTextFormat.Snippet);
                }
                item.setTextEdit(Either.forLeft(new TextEdit(replaceRange, insertText)));
                item.setSortText(String.format("%s_%04d_%s", required ? "00" : "01", Math.min(9999, matchScore), attrName));
                items.add(item);
            }
            items.sort(Comparator.comparing(CompletionItem::getSortText));
            return items;
        } catch (Exception e) {
            return List.of();
        }
    }

    private TypeElement resolveAnnotationTypeElement(
            AnalysisSession session,
            URI normalizedUri,
            String source,
            String annotationName
    ) {
        if (annotationName == null || annotationName.isBlank()) {
            return null;
        }
        Elements elements = session.elements;
        if (annotationName.contains(".")) {
            return elements.getTypeElement(annotationName);
        }
        Set<String> imports = extractExistingImports(source);
        String suffix = "." + annotationName;
        for (String imp : imports) {
            if (!imp.startsWith("static ") && imp.endsWith(suffix)) {
                TypeElement te = elements.getTypeElement(imp);
                if (te != null) {
                    return te;
                }
            }
        }
        String currentPkg = extractPackageName(source);
        if (!currentPkg.isEmpty()) {
            TypeElement samePkg = elements.getTypeElement(currentPkg + "." + annotationName);
            if (samePkg != null) {
                return samePkg;
            }
        }
        for (String imp : imports) {
            if (!imp.startsWith("static ") && imp.endsWith(".*")) {
                String pkg = imp.substring(0, imp.length() - 2);
                TypeElement te = elements.getTypeElement(pkg + "." + annotationName);
                if (te != null) {
                    return te;
                }
            }
        }
        TypeElement javaLang = elements.getTypeElement("java.lang." + annotationName);
        if (javaLang != null) {
            return javaLang;
        }
        if (globalClassIndex != null) {
            List<GlobalClassIndex.ClassEntry> entries = globalClassIndex.findExactBySimpleName(
                    annotationName,
                    visibleSourceRootsForFile(normalizedUri),
                    visibleJarsForFile(normalizedUri)
            );
            for (GlobalClassIndex.ClassEntry entry : entries) {
                if (entry.isAnnotation()) {
                    TypeElement te = elements.getTypeElement(entry.fqn());
                    if (te != null) {
                        return te;
                    }
                }
            }
        }
        return null;
    }

    private static AnnotationAttrContext detectAnnotationAttributeContext(String source, int cursorOffset) {
        if (source == null || cursorOffset <= 0 || cursorOffset > source.length()) {
            return null;
        }
        // Scan backwards from cursorOffset to find the enclosing unmatched '('
        int parenDepth = 0;
        int braceDepth = 0;
        boolean inString = false;
        boolean inChar = false;
        int openParenIdx = -1;

        for (int i = cursorOffset - 1; i >= 0; i--) {
            char c = source.charAt(i);
            if (inString) {
                if (c == '"' && !isEscapedBackwards(source, i)) {
                    inString = false;
                }
                continue;
            }
            if (inChar) {
                if (c == '\'' && !isEscapedBackwards(source, i)) {
                    inChar = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
                continue;
            }
            if (c == '\'') {
                inChar = true;
                continue;
            }
            if (c == ')') {
                parenDepth++;
            } else if (c == '(') {
                if (parenDepth == 0) {
                    if (braceDepth > 0) {
                        // Cursor is inside an array initializer `{...}` -> attribute value, not attribute name
                        return null;
                    }
                    openParenIdx = i;
                    break;
                }
                parenDepth--;
            } else if (c == '}') {
                braceDepth++;
            } else if (c == '{') {
                if (braceDepth == 0) {
                    return null;
                }
                braceDepth--;
            } else if (c == ';' && parenDepth == 0 && braceDepth == 0) {
                return null;
            }
        }
        if (openParenIdx < 1) {
            return null;
        }

        // Verify that `@AnnotationName` immediately precedes `(`
        int nameEnd = openParenIdx;
        while (nameEnd > 0 && Character.isWhitespace(source.charAt(nameEnd - 1))) {
            nameEnd--;
        }
        int nameStart = nameEnd;
        while (nameStart > 0) {
            char c = source.charAt(nameStart - 1);
            if (Character.isJavaIdentifierPart(c) || c == '.') {
                nameStart--;
            } else {
                break;
            }
        }
        if (nameStart == nameEnd || nameStart == 0) {
            return null;
        }
        int atPos = nameStart - 1;
        while (atPos > 0 && Character.isWhitespace(source.charAt(atPos))) {
            atPos--;
        }
        if (source.charAt(atPos) != '@') {
            return null;
        }
        String annotationName = source.substring(nameStart, nameEnd);
        if (annotationName.isEmpty() || !Character.isJavaIdentifierStart(annotationName.charAt(0))) {
            return null;
        }

        // Parse top-level comma-separated segments inside `( ... cursor`
        String inside = source.substring(openParenIdx + 1, cursorOffset);
        Set<String> usedAttrs = new java.util.HashSet<>();
        int segStart = 0;
        int pDepth = 0;
        int bDepth = 0;
        boolean str = false;
        boolean chr = false;
        for (int i = 0; i < inside.length(); i++) {
            char c = inside.charAt(i);
            if (str) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    str = false;
                }
                continue;
            }
            if (chr) {
                if (c == '\\') {
                    i++;
                } else if (c == '\'') {
                    chr = false;
                }
                continue;
            }
            if (c == '"') {
                str = true;
            } else if (c == '\'') {
                chr = true;
            } else if (c == '(') {
                pDepth++;
            } else if (c == ')') {
                pDepth = Math.max(0, pDepth - 1);
            } else if (c == '{') {
                bDepth++;
            } else if (c == '}') {
                bDepth = Math.max(0, bDepth - 1);
            } else if (c == ',' && pDepth == 0 && bDepth == 0) {
                String seg = inside.substring(segStart, i).trim();
                int eq = seg.indexOf('=');
                if (eq > 0) {
                    String attr = seg.substring(0, eq).trim();
                    if (!attr.isEmpty()) {
                        usedAttrs.add(attr);
                    }
                }
                segStart = i + 1;
            }
        }
        if (str || chr || pDepth > 0 || bDepth > 0) {
            return null;
        }

        String currentSeg = inside.substring(segStart);
        if (currentSeg.indexOf('=') >= 0) {
            // Cursor is on the right-hand side of `=` (attribute value)
            return null;
        }
        String prefix = currentSeg.stripLeading();
        for (int i = 0; i < prefix.length(); i++) {
            char c = prefix.charAt(i);
            if (i == 0 ? !Character.isJavaIdentifierStart(c) : !Character.isJavaIdentifierPart(c)) {
                return null;
            }
        }
        return new AnnotationAttrContext(annotationName, prefix, usedAttrs);
    }

    private static boolean isEscapedBackwards(String s, int quoteIdx) {
        int backslashes = 0;
        for (int i = quoteIdx - 1; i >= 0 && s.charAt(i) == '\\'; i--) {
            backslashes++;
        }
        return (backslashes & 1) == 1;
    }

    private static boolean isNumericDecimalDot(String beforeCursor, int dotIdx) {
        if (dotIdx <= 0) {
            return false;
        }
        int i = dotIdx - 1;
        if (!Character.isDigit(beforeCursor.charAt(i))) {
            return false;
        }
        while (i >= 0 && (Character.isDigit(beforeCursor.charAt(i)) || beforeCursor.charAt(i) == '_')) {
            i--;
        }
        return i < 0 || !Character.isJavaIdentifierPart(beforeCursor.charAt(i));
    }

    private static boolean isOffsetInsideStringOrComment(String source, int lineIdx, int col) {
        if (source == null || lineIdx < 0 || col < 0) {
            return false;
        }
        String[] lines = source.split("\n", -1);
        if (lineIdx >= lines.length) {
            return false;
        }
        boolean inBlockComment = false;
        boolean inTextBlock = false;
        for (int li = 0; li <= lineIdx; li++) {
            String line = lines[li];
            int limit = li == lineIdx ? Math.min(col, line.length()) : line.length();
            boolean inString = false;
            boolean inChar = false;
            for (int i = 0; i < limit; i++) {
                char c = line.charAt(i);
                char next = i + 1 < line.length() ? line.charAt(i + 1) : '\0';
                if (inBlockComment) {
                    if (c == '*' && next == '/') {
                        inBlockComment = false;
                        i++;
                    }
                    continue;
                }
                if (inTextBlock) {
                    if (c == '\\' && i + 1 < limit) {
                        i++;
                        continue;
                    }
                    if (c == '"' && next == '"' && i + 2 < line.length() && line.charAt(i + 2) == '"') {
                        inTextBlock = false;
                        i += 2;
                    }
                    continue;
                }
                if (inString) {
                    if (c == '\\' && i + 1 < limit) {
                        i++;
                        continue;
                    }
                    if (c == '"') {
                        inString = false;
                    }
                    continue;
                }
                if (inChar) {
                    if (c == '\\' && i + 1 < limit) {
                        i++;
                        continue;
                    }
                    if (c == '\'') {
                        inChar = false;
                    }
                    continue;
                }
                if (c == '/' && next == '/') {
                    if (li == lineIdx) {
                        return true;
                    }
                    break;
                }
                if (c == '/' && next == '*') {
                    inBlockComment = true;
                    i++;
                    continue;
                }
                if (c == '"' && next == '"' && i + 2 < line.length() && line.charAt(i + 2) == '"') {
                    inTextBlock = true;
                    i += 2;
                    continue;
                }
                if (c == '"') {
                    inString = true;
                    continue;
                }
                if (c == '\'') {
                    inChar = true;
                }
            }
            if (li == lineIdx) {
                return inBlockComment || inTextBlock || inString || inChar;
            }
        }
        return false;
    }

    private static int findMemberDotIndex(String beforeCursor) {
        int i = beforeCursor.length() - 1;
        while (i >= 0 && Character.isJavaIdentifierPart(beforeCursor.charAt(i))) {
            i--;
        }
        if (i >= 0 && beforeCursor.charAt(i) == '.') {
            return i;
        }
        return -1;
    }

    private static String extractTrailingIdentifier(String beforeCursor) {
        int i = beforeCursor.length() - 1;
        while (i >= 0 && Character.isJavaIdentifierPart(beforeCursor.charAt(i))) {
            i--;
        }
        return beforeCursor.substring(i + 1);
    }

    private record ResolvedCompletionReceiver(
            AnalysisSession session,
            TreePath receiverPath,
            TypeElement typeElement,
            boolean isTypeQualifier
    ) implements AutoCloseable {
        @Override
        public void close() {
            if (session != null) {
                session.close();
            }
        }
    }

    private ResolvedCompletionReceiver resolveCompletionReceiver(
            URI normalizedUri,
            String source,
            int lineIdx,
            int opIdx,
            int opLen,
            String prefix,
            WorkspaceContext workspace
    ) throws IOException {
        String[] lines = source.split("\n", -1);
        String rawLine = lines[lineIdx];
        boolean hasCr = rawLine.endsWith("\r");
        String originalLine = hasCr ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
        String receiverPart = originalLine.substring(0, opIdx);
        String restPart = originalLine.substring(Math.min(originalLine.length(), opIdx + opLen + prefix.length()));
        String cr = hasCr ? "\r" : "";

        List<String> candidateSources = new ArrayList<>(2);
        // 1. In-place patch first when restPart is non-blank: preserves multi-line if/call/stream/ternary
        //    syntax around mid-chain edits like `SecurityUtils.getLoginUser().get<cursor>().contains("x")`.
        if (!restPart.isBlank()) {
            String inPlaceSuffix = (opLen == 1 && restPart.stripLeading().startsWith("("))
                    ? ".__kb" + restPart
                    : ".__kb()" + restPart;
            String[] inPlaceLines = lines.clone();
            inPlaceLines[lineIdx] = receiverPart + inPlaceSuffix + cr;
            candidateSources.add(String.join("\n", inPlaceLines));
        }

        // 2. Statement-truncating patch: handles trailing incomplete expressions like `x.get` or
        //    `SecurityUtils.getLoginUser().get<cursor>().contains` with no closing `;` or `)`.
        String trimmedRest = restPart.stripTrailing();
        boolean opensBlock = trimmedRest.endsWith("{");
        int unclosedParens = countUnclosedParensInStatement(lines, lineIdx, receiverPart);
        StringBuilder sb = new StringBuilder(".__kb()");
        for (int p = 0; p < unclosedParens; p++) {
            sb.append(')');
        }
        sb.append(opensBlock ? " {" : ";");
        String[] truncatedLines = lines.clone();
        truncatedLines[lineIdx] = receiverPart + sb + cr;
        candidateSources.add(String.join("\n", truncatedLines));

        for (String patchedSource : candidateSources) {
            AnalysisSession session = getOrCreateCompletionSession(normalizedUri, patchedSource, workspace);
            boolean transferred = false;
            try {
                CompilationUnitTree targetUnit = findUnit(session.units, normalizedUri);
                if (targetUnit == null) {
                    continue;
                }
                final TreePath[] foundReceiver = new TreePath[1];
                new TreePathScanner<Void, Void>() {
                    @Override
                    public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                        if ("__kb".equals(node.getIdentifier().toString())) {
                            foundReceiver[0] = new TreePath(getCurrentPath(), node.getExpression());
                        }
                        return super.visitMemberSelect(node, unused);
                    }
                }.scan(targetUnit, null);

                TreePath receiverPath = foundReceiver[0];
                if (receiverPath == null) {
                    continue;
                }

                Element receiverEl = session.trees.getElement(receiverPath);
                boolean isTypeQualifier = receiverEl instanceof TypeElement;
                TypeMirror type = session.trees.getTypeMirror(receiverPath);
                TypeElement typeElement = extractTypeElement(type);
                if (typeElement == null && receiverEl instanceof TypeElement directType) {
                    typeElement = directType;
                }
                if (typeElement != null) {
                    transferred = true;
                    return new ResolvedCompletionReceiver(session, receiverPath, typeElement, isTypeQualifier);
                }
            } finally {
                if (!transferred) {
                    session.close();
                }
            }
        }
        return null;
    }

    private static TypeElement extractTypeElement(TypeMirror type) {
        if (type == null || type.getKind() == javax.lang.model.type.TypeKind.ERROR) {
            return null;
        }
        if (type instanceof DeclaredType declaredType
                && declaredType.asElement() instanceof TypeElement te) {
            return te;
        }
        if (type instanceof javax.lang.model.type.TypeVariable tv) {
            return extractTypeElement(tv.getUpperBound());
        }
        if (type instanceof javax.lang.model.type.IntersectionType it) {
            for (TypeMirror bound : it.getBounds()) {
                TypeElement te = extractTypeElement(bound);
                if (te != null) {
                    return te;
                }
            }
        }
        return null;
    }

    private static int countUnclosedParensInStatement(String[] lines, int lineIdx, String receiverPart) {
        StringBuilder stmt = new StringBuilder();
        int startLine = Math.max(0, lineIdx - 8);
        for (int i = lineIdx - 1; i >= startLine; i--) {
            String prev = lines[i];
            int cut = Math.max(prev.lastIndexOf(';'), Math.max(prev.lastIndexOf('{'), prev.lastIndexOf('}')));
            if (cut >= 0) {
                stmt.insert(0, '\n').insert(0, prev.substring(cut + 1));
                break;
            }
            stmt.insert(0, '\n').insert(0, prev);
        }
        stmt.append(receiverPart);
        return countUnclosedParens(stmt.toString());
    }

    private List<CompletionItem> completeMembers(
            URI normalizedUri,
            String source,
            int lineIdx,
            int dotIdx,
            String prefix
    ) {
        String[] lines = source.split("\n", -1);
        String rawLine = lines[lineIdx];
        String originalLine = rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
        String restPart = originalLine.substring(Math.min(originalLine.length(), dotIdx + 1 + prefix.length()));
        boolean hasExistingParens = restPart.stripLeading().startsWith("(");

        try {
            Path targetPath = Path.of(normalizedUri);
            WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);
            try (ResolvedCompletionReceiver resolved = resolveCompletionReceiver(
                    normalizedUri, source, lineIdx, dotIdx, 1, prefix, workspace
            )) {
                if (resolved == null) {
                    return List.of();
                }
                return buildMemberCompletions(
                        resolved.session(),
                        resolved.receiverPath(),
                        resolved.typeElement(),
                        resolved.isTypeQualifier(),
                        lineIdx,
                        dotIdx,
                        prefix,
                        hasExistingParens
                );
            }
        } catch (Exception e) {
            System.err.println("[kb-java-server] completeMembers failed: " + e.getMessage());
            return List.of();
        }
    }

    private static int countUnclosedParens(String text) {
        int depth = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\' && (inSingle || inDouble)) {
                escaped = true;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (!inSingle && !inDouble) {
                if (c == '(') {
                    depth++;
                } else if (c == ')' && depth > 0) {
                    depth--;
                }
            }
        }
        return depth;
    }

    private AnalysisSession getOrCreateCompletionSession(
            URI normalizedUri,
            String patchedSource,
            WorkspaceContext workspace
    ) throws IOException {
        String wsKey = analysisScopeKey(workspace, normalizedUri);
        CachedCompletionSession cached = completionSessionCache.get(normalizedUri);
        if (cached != null && cached.workspaceKey().equals(wsKey)
                && cached.patchedSource().equals(patchedSource)) {
            return cached.session().acquire();
        }

        AnalysisSession session = createSessionWithOverride(normalizedUri, patchedSource, workspace);
        if (completionSessionCache.size() >= 4) {
            completionSessionCache.clear();
        }
        completionSessionCache.put(normalizedUri, new CachedCompletionSession(wsKey, patchedSource, session));
        return session.acquire();
    }

    private List<CompletionItem> buildMemberCompletions(
            AnalysisSession session,
            TreePath receiverPath,
            TypeElement owner,
            boolean staticOnly,
            int lineIdx,
            int dotIdx,
            String prefix,
            boolean hasExistingParens
    ) {
        Elements elements = session.elements;
        TypeElement callSiteTopLevel = findTopLevelEnclosingType(session, receiverPath);
        String lowerPrefix = prefix.toLowerCase(Locale.ROOT);
        List<CompletionItem> items = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        record RankedMember(CompletionItem item, int score) {
        }
        List<RankedMember> rankedItems = new ArrayList<>();
        List<RankedMember> typoItems = new ArrayList<>();
        Range replaceRange = new Range(
                new Position(lineIdx, dotIdx + 1),
                new Position(lineIdx, dotIdx + 1 + prefix.length())
        );

        for (Element member : elements.getAllMembers(owner)) {
            if (member.getModifiers().contains(Modifier.PRIVATE)
                    && !isSameTopLevelType(callSiteTopLevel, member)) {
                continue;
            }
            boolean isNestedType = member instanceof TypeElement;
            if (staticOnly && !isNestedType && !member.getModifiers().contains(Modifier.STATIC)) {
                continue;
            }
            String name = member.getSimpleName().toString();
            if (name.equals("<init>") || name.equals("<clinit>")) {
                continue;
            }
            String lowerName = name.toLowerCase(Locale.ROOT);
            int matchScore = identifierMatchScore(name, lowerName, prefix, lowerPrefix);
            if (matchScore < 0) {
                continue;
            }
            boolean isTypoMatch = matchScore >= TYPO_MATCH_SCORE_BASE;
            int originTier = memberOriginTier(member, owner);
            int rankScore = combineMemberRankScore(matchScore, originTier, lowerPrefix.isEmpty(), lowerName.length());

            if (member instanceof ExecutableElement exec) {
                List<? extends VariableElement> rawParams = exec.getParameters();
                List<String> paramNames = resolveParameterNames(session, exec);
                StringBuilder paramsSb = new StringBuilder();
                for (int i = 0; i < rawParams.size(); i++) {
                    if (i > 0) paramsSb.append(", ");
                    paramsSb.append(simplifyTypeName(rawParams.get(i).asType().toString()))
                            .append(' ')
                            .append(paramNames.get(i));
                }
                String params = paramsSb.toString();
                String key = name + "(" + params + ")";
                if (!seen.add(key)) {
                    continue;
                }
                CompletionItem item = new CompletionItem(name + "(" + params + ")");
                item.setKind(CompletionItemKind.Method);
                item.setDetail(simplifyTypeName(exec.getReturnType().toString()));
                // Keep filterText as the actual member name so VS Code continues filtering smoothly as the
                // user types further characters before the next LSP response arrives; only use prefix when
                // the match relied on 1-character typo tolerance (e.g. pringln -> println).
                item.setFilterText(isTypoMatch ? prefix : name);
                String insert = hasExistingParens
                        ? name
                        : (name + (exec.getParameters().isEmpty() ? "()" : "($1)"));
                item.setTextEdit(Either.forLeft(new TextEdit(replaceRange, insert)));
                item.setSortText(sortText(rankScore, name));
                item.setInsertText(insert);
                if (!hasExistingParens && !exec.getParameters().isEmpty()) {
                    item.setInsertTextFormat(InsertTextFormat.Snippet);
                    item.setCommand(new org.eclipse.lsp4j.Command(
                            "Trigger Parameter Hints", "editor.action.triggerParameterHints"));
                }
                (isTypoMatch ? typoItems : rankedItems).add(new RankedMember(item, rankScore));
            } else if (member instanceof VariableElement field) {
                if (!seen.add("F:" + name)) {
                    continue;
                }
                CompletionItem item = new CompletionItem(name);
                item.setKind(member.getModifiers().contains(Modifier.FINAL)
                        && member.getModifiers().contains(Modifier.STATIC)
                        ? CompletionItemKind.Constant
                        : CompletionItemKind.Field);
                item.setDetail(simplifyTypeName(field.asType().toString()));
                item.setFilterText(isTypoMatch ? prefix : name);
                item.setTextEdit(Either.forLeft(new TextEdit(replaceRange, name)));
                item.setSortText(sortText(rankScore, name));
                (isTypoMatch ? typoItems : rankedItems).add(new RankedMember(item, rankScore));
            } else if (staticOnly && member instanceof TypeElement nestedType) {
                if (!seen.add("T:" + name)) {
                    continue;
                }
                CompletionItem item = new CompletionItem(name);
                item.setKind(switch (nestedType.getKind()) {
                    case INTERFACE -> CompletionItemKind.Interface;
                    case ENUM -> CompletionItemKind.Enum;
                    default -> CompletionItemKind.Class;
                });
                item.setDetail(nestedType.getQualifiedName().toString());
                item.setFilterText(isTypoMatch ? prefix : name);
                item.setTextEdit(Either.forLeft(new TextEdit(replaceRange, name)));
                item.setSortText(sortText(rankScore, name));
                (isTypoMatch ? typoItems : rankedItems).add(new RankedMember(item, rankScore));
            }
        }

        // Typo-tolerance matches use filterText=prefix so VS Code doesn't filter them out locally;
        // only emit them as a fallback when no normal (prefix/substring/subsequence) match exists,
        // otherwise VS Code would rank an exact filterText==prefix typo hit (e.g. getXxx for setXxx) above real setXxx matches.
        List<RankedMember> chosen = rankedItems.isEmpty() ? typoItems : rankedItems;
        chosen.sort(Comparator
                .comparingInt(RankedMember::score)
                .thenComparing(member -> member.item().getLabel()));
        for (RankedMember ranked : chosen) {
            items.add(ranked.item());
        }
        return items;
    }

    private static TypeElement findTopLevelEnclosingType(AnalysisSession session, TreePath path) {
        if (session == null || path == null) {
            return null;
        }
        TreePath cur = path;
        TypeElement enclosing = null;
        while (cur != null) {
            if (cur.getLeaf() instanceof ClassTree) {
                Element el = session.trees.getElement(cur);
                if (el instanceof TypeElement te) {
                    enclosing = topLevelTypeOf(te);
                    if (enclosing != null) {
                        return enclosing;
                    }
                }
            }
            cur = cur.getParentPath();
        }
        return enclosing;
    }

    private static TypeElement topLevelTypeOf(Element element) {
        TypeElement top = element instanceof TypeElement te ? te : null;
        Element cur = element != null ? element.getEnclosingElement() : null;
        while (cur != null) {
            if (cur instanceof TypeElement te) {
                top = te;
            }
            cur = cur.getEnclosingElement();
        }
        return top;
    }

    private static boolean isSameTopLevelType(TypeElement callSiteTopLevel, Element member) {
        if (callSiteTopLevel == null || member == null) {
            return false;
        }
        TypeElement memberTop = topLevelTypeOf(member);
        return memberTop != null && memberTop.getQualifiedName().contentEquals(callSiteTopLevel.getQualifiedName());
    }

    private static final int TYPO_MATCH_SCORE_BASE = 20_000;

    /**
     * Ranks member identifiers by exact match, prefix, CamelCase hump match (case-sensitive &amp; lowercase),
     * substring/subsequence, and (as a fallback for prefixes of length >= 4 with matching leading char)
     * 1-character typo tolerance (e.g. {@code pringln} -> {@code println}).
     */
    private static int identifierMatchScore(String name, String lowerName, String prefix, String lowerPrefix) {
        if (lowerPrefix.isEmpty()) {
            return 10_000 + lowerName.length();
        }
        int camelScore = CamelCaseMatcher.matchScore(name, prefix);
        if (camelScore >= 0) {
            return camelScore;
        }
        if (lowerPrefix.length() >= 2) {
            int subIdx = lowerName.indexOf(lowerPrefix);
            if (subIdx >= 0) {
                return 4_000 + subIdx * 10 + lowerName.length();
            }
            if (isSubsequenceMatch(lowerName, lowerPrefix)) {
                return 5_000 + lowerName.length();
            }
        }
        if (lowerPrefix.length() >= 4
                && lowerName.length() >= lowerPrefix.length() - 1
                && lowerName.charAt(0) == lowerPrefix.charAt(0)) {
            int edits = approximatePrefixDistance(lowerName, lowerPrefix, 1);
            if (edits <= 1) {
                return TYPO_MATCH_SCORE_BASE + edits * 100 + lowerName.length();
            }
        }
        return -1;
    }

    private static boolean isSubsequenceMatch(String lowerCandidate, String lowerQuery) {
        int qi = 0;
        int qLen = lowerQuery.length();
        for (int ci = 0; ci < lowerCandidate.length() && qi < qLen; ci++) {
            if (lowerCandidate.charAt(ci) == lowerQuery.charAt(qi)) {
                qi++;
            }
        }
        return qi == qLen;
    }

    private static int approximatePrefixDistance(String candidate, String query, int maxEdits) {
        int queryLength = query.length();
        int candidateLength = candidate.length();
        if (queryLength == 0) {
            return 0;
        }
        int[] previous = new int[candidateLength + 1];
        for (int j = 0; j <= candidateLength; j++) {
            previous[j] = j;
        }

        for (int i = 1; i <= queryLength; i++) {
            int[] current = new int[candidateLength + 1];
            current[0] = i;
            int best = current[0];
            char queryChar = query.charAt(i - 1);
            for (int j = 1; j <= candidateLength; j++) {
                int substitutionCost = candidate.charAt(j - 1) == queryChar ? 0 : 1;
                current[j] = Math.min(
                        Math.min(previous[j] + 1, current[j - 1] + 1),
                        previous[j - 1] + substitutionCost
                );
                best = Math.min(best, current[j]);
            }
            if (best > maxEdits) {
                return maxEdits + 1;
            }
            previous = current;
        }

        int distance = Integer.MAX_VALUE;
        for (int j = 0; j <= candidateLength; j++) {
            distance = Math.min(distance, previous[j]);
        }
        return distance;
    }

    private static int memberOriginTier(Element member, TypeElement owner) {
        if (member == null || member.getEnclosingElement() == null) {
            return 1;
        }
        Element enclosing = member.getEnclosingElement();
        if (owner != null && enclosing.equals(owner)) {
            return 0; // Declared directly on receiver type
        }
        if (enclosing instanceof TypeElement te && "java.lang.Object".equals(te.getQualifiedName().toString())) {
            return 2; // java.lang.Object members rank last
        }
        return 1; // Inherited from superclass or interface
    }

    /**
     * Combines match quality with member origin locality so:
     * <ul>
     *   <li>Own-class declared members rank before inherited superclass/interface members.</li>
     *   <li>{@code java.lang.Object} members ({@code equals}, {@code hashCode}, {@code toString}, {@code getClass},
     *       {@code wait}, {@code notify}) are pushed behind non-Object members unless exact-matched.</li>
     * </ul>
     */
    private static int combineMemberRankScore(int matchScore, int originTier, boolean emptyPrefix, int nameLength) {
        if (emptyPrefix) {
            return originTier * 10_000 + Math.min(999, nameLength);
        }
        if (matchScore >= TYPO_MATCH_SCORE_BASE) {
            return 90_000 + originTier * 1_000 + Math.min(999, matchScore - TYPO_MATCH_SCORE_BASE);
        }
        if (matchScore < CamelCaseMatcher.TIER_PREFIX_CS) {
            // Exact match stays on top even for Object methods (e.g. `obj.toString`)
            return originTier * 100 + matchScore;
        }
        int matchTier = matchScore / 1_000;
        int detail = matchScore % 1_000;
        if (originTier == 2) {
            return 70_000 + matchTier * 1_000 + detail;
        }
        return (matchTier + 1) * 10_000 + originTier * 2_000 + detail;
    }

    private static String sortText(int score, String name) {
        return String.format("%06d_%s", score, name);
    }

    private static final java.util.regex.Pattern LOMBOK_LOGGER_ANNOTATION_PATTERN = java.util.regex.Pattern.compile(
            "@(?:lombok\\.extern\\.[a-z0-9.]+\\.)?(?:Slf4j|Log4j2|Log4j|Log|CommonsLog|JBossLog|XSlf4j|Flogger|CustomLog)\\b"
    );
    private static final java.util.regex.Pattern LOMBOK_ANY_ANNOTATION_PATTERN = java.util.regex.Pattern.compile(
            "@(?:lombok\\.(?:[a-z0-9.]+\\.)?)?(?:Data|Getter|Setter|Builder|SuperBuilder|Value|With|Wither|"
                    + "AllArgsConstructor|NoArgsConstructor|RequiredArgsConstructor|EqualsAndHashCode|ToString|"
                    + "Delegate|Accessors|Jacksonized|UtilityClass|FieldDefaults|Singular|"
                    + "Slf4j|Log4j2|Log4j|Log|CommonsLog|JBossLog|XSlf4j|Flogger|CustomLog)\\b"
    );
    private static final java.util.regex.Pattern LOMBOK_CONSTRUCTOR_ANNOTATION_PATTERN = java.util.regex.Pattern.compile(
            "@(?:lombok\\.)?(?:RequiredArgsConstructor|AllArgsConstructor|NoArgsConstructor|Data|Value|Builder|SuperBuilder)\\b"
    );

    private record LombokAptSkipContext(
            boolean hasTargetLogger,
            boolean hasTargetLombok,
            boolean hasTargetConstructor,
            Set<String> lombokTypeNames
    ) {
        boolean isEmpty() {
            return !hasTargetLogger && !hasTargetLombok && !hasTargetConstructor && lombokTypeNames.isEmpty();
        }
    }

    private static LombokAptSkipContext buildLombokAptSkipContext(AnalysisSession session, String targetSource) {
        boolean hasTargetLogger = hasLombokLoggerAnnotation(targetSource);
        boolean hasTargetLombok = hasAnyLombokAnnotation(targetSource);
        boolean hasTargetConstructor = hasLombokConstructorAnnotation(targetSource);
        Set<String> lombokTypeNames = new java.util.LinkedHashSet<>();

        for (CompilationUnitTree unit : session.units) {
            String unitSrc = null;
            try {
                CharSequence cs = unit.getSourceFile().getCharContent(true);
                if (cs != null) {
                    unitSrc = cs.toString();
                }
            } catch (Exception ignored) {
            }
            if (!hasAnyLombokAnnotation(unitSrc)) {
                continue;
            }
            String pkg = unit.getPackageName() != null ? unit.getPackageName().toString() : "";
            for (Tree decl : unit.getTypeDecls()) {
                collectDeclaredTypeNames(decl, pkg, lombokTypeNames);
            }
        }

        LombokAptSkipContext ctx = new LombokAptSkipContext(
                hasTargetLogger, hasTargetLombok, hasTargetConstructor, lombokTypeNames
        );
        return ctx.isEmpty() ? null : ctx;
    }

    private static void collectDeclaredTypeNames(Tree decl, String prefix, Set<String> out) {
        if (!(decl instanceof ClassTree ct)) {
            return;
        }
        String simple = ct.getSimpleName().toString();
        if (simple.isEmpty() || simple.contains("<")) {
            return;
        }
        out.add(simple);
        String qualified = prefix.isEmpty() ? simple : (prefix + "." + simple);
        out.add(qualified);
        for (Tree member : ct.getMembers()) {
            if (member instanceof ClassTree nested) {
                collectDeclaredTypeNames(nested, qualified, out);
            }
        }
    }

    private static boolean hasParseErrorsForUri(DiagnosticCollector<JavaFileObject> diagnostics, URI targetUri) {
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            if (d.getKind() == Diagnostic.Kind.ERROR && d.getSource() != null
                    && normalizeUri(d.getSource().toUri()).equals(targetUri)) {
                return true;
            }
        }
        return false;
    }

    private static Set<URI> collectParseErrorUrisExcluding(
            DiagnosticCollector<JavaFileObject> diagnostics,
            URI targetUri
    ) {
        Set<URI> broken = new java.util.LinkedHashSet<>();
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            if (d.getKind() == Diagnostic.Kind.ERROR && d.getSource() != null) {
                URI uri = normalizeUri(d.getSource().toUri());
                if (!uri.equals(targetUri)) {
                    broken.add(uri);
                }
            }
        }
        return broken;
    }

    private static Set<URI> collectAptBlockingErrorUrisExcluding(
            DiagnosticCollector<JavaFileObject> diagnostics,
            URI targetUri
    ) {
        Set<URI> broken = new java.util.LinkedHashSet<>();
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            if (d.getKind() != Diagnostic.Kind.ERROR || d.getSource() == null) {
                continue;
            }
            URI uri = normalizeUri(d.getSource().toUri());
            if (uri.equals(targetUri)) {
                continue;
            }
            String code = d.getCode();
            if (isSyntaxErrorCode(code)
                    || "compiler.err.class.public.should.be.in.file".equals(code)
                    || "compiler.err.duplicate.class".equals(code)) {
                broken.add(uri);
            }
        }
        return broken;
    }

    private static boolean isSyntaxErrorCode(String code) {
        if (code == null) {
            return false;
        }
        return code.startsWith("compiler.err.expected")
                || code.startsWith("compiler.err.illegal.")
                || code.startsWith("compiler.err.unclosed.")
                || code.startsWith("compiler.err.premature.eof")
                || code.startsWith("compiler.err.eof.")
                || code.equals("compiler.err.not.stmt")
                || code.equals("compiler.err.orphaned")
                || code.equals("compiler.err.empty.char.lit")
                || code.equals("compiler.err.mod.not.allowed.here")
                || code.startsWith("compiler.err.invalid.meth.decl")
                || code.startsWith("compiler.err.class.interface.");
    }

    /**
     * Checks whether {@code targetUri} has a javac error that occurs before or during {@code enter},
     * causing javac to skip annotation processing (e.g. syntax errors or public-class-filename mismatch
     * during file rename: {@code compiler.err.class.public.should.be.in.file}).
     */
    private static boolean hasAptBlockingErrorForUri(DiagnosticCollector<JavaFileObject> diagnostics, URI targetUri) {
        if (hasSyntaxErrorForUri(diagnostics, targetUri)) {
            return true;
        }
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            if (d.getKind() != Diagnostic.Kind.ERROR || d.getSource() == null) {
                continue;
            }
            if (!normalizeUri(d.getSource().toUri()).equals(targetUri)) {
                continue;
            }
            String code = d.getCode();
            if ("compiler.err.class.public.should.be.in.file".equals(code)
                    || "compiler.err.duplicate.class".equals(code)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSyntaxErrorForUri(DiagnosticCollector<JavaFileObject> diagnostics, URI targetUri) {
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            if (d.getKind() != Diagnostic.Kind.ERROR || d.getSource() == null) {
                continue;
            }
            if (!normalizeUri(d.getSource().toUri()).equals(targetUri)) {
                continue;
            }
            String code = d.getCode();
            if (code == null) {
                continue;
            }
            if (code.startsWith("compiler.err.expected")
                    || code.startsWith("compiler.err.illegal.")
                    || code.startsWith("compiler.err.unclosed.")
                    || code.startsWith("compiler.err.premature.eof")
                    || code.startsWith("compiler.err.eof.")
                    || code.equals("compiler.err.not.stmt")
                    || code.equals("compiler.err.orphaned")
                    || code.equals("compiler.err.empty.char.lit")
                    || code.equals("compiler.err.mod.not.allowed.here")
                    || code.startsWith("compiler.err.invalid.meth.decl")
                    || code.startsWith("compiler.err.class.interface.")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasLombokLoggerAnnotation(String source) {
        return source != null && LOMBOK_LOGGER_ANNOTATION_PATTERN.matcher(source).find();
    }

    private static boolean hasAnyLombokAnnotation(String source) {
        return source != null && LOMBOK_ANY_ANNOTATION_PATTERN.matcher(source).find();
    }

    private static boolean hasLombokConstructorAnnotation(String source) {
        return source != null && LOMBOK_CONSTRUCTOR_ANNOTATION_PATTERN.matcher(source).find();
    }

    private static boolean isCascadingLombokDiagnostic(
            Diagnostic<? extends JavaFileObject> diag,
            LombokAptSkipContext ctx
    ) {
        if (diag.getKind() != Diagnostic.Kind.ERROR) {
            return false;
        }
        String code = diag.getCode();
        if (code == null) {
            return false;
        }
        String enMsg = diag.getMessage(Locale.ENGLISH);
        String localMsg = diag.getMessage(Locale.getDefault());
        String combined = (enMsg != null ? enMsg : "") + "\n" + (localMsg != null ? localMsg : "");

        // 1. @RequiredArgsConstructor / @AllArgsConstructor / @Data / @Value: `private final` fields not initialized
        if (ctx.hasTargetConstructor() && code.equals("compiler.err.var.might.not.have.been.initialized")) {
            return true;
        }

        // 2. @Data / @Getter / @Delegate: class does not override abstract interface methods
        if (ctx.hasTargetLombok() && code.equals("compiler.err.does.not.override.abstract")) {
            return true;
        }

        // 3. @AllArgsConstructor / @NoArgsConstructor / @RequiredArgsConstructor: constructor argument mismatch
        if (code.startsWith("compiler.err.cant.apply.")) {
            boolean isConstructor = combined.contains("constructor ") || combined.contains("构造器");
            if (isConstructor && (ctx.hasTargetConstructor() || mentionsAnyTypeName(combined, ctx.lombokTypeNames()))) {
                return true;
            }
        }

        // 4. Unresolved symbols caused by Lombok APT not running
        if (code.startsWith("compiler.err.cant.resolve")) {
            // 4a. @Slf4j / @Log4j2 / etc.: unresolved `variable log`
            if (ctx.hasTargetLogger() && (combined.contains("variable log") || combined.contains("变量 log"))) {
                return true;
            }
            // 4b. Unresolved method call on a Lombok-annotated type (or in a Lombok-annotated target class)
            boolean isMethod = combined.contains("method ") || combined.contains("方法 ");
            if (isMethod) {
                if (mentionsAnyTypeName(combined, ctx.lombokTypeNames())) {
                    return true;
                }
                // `this.getXxx()` or bare `getXxx()` in the target class may omit a receiver location line
                if (ctx.hasTargetLombok() && !combined.contains("location:") && !combined.contains("位置:")) {
                    return true;
                }
            }
            // 4c. @Builder / @SuperBuilder generated `*Builder` nested class
            if ((combined.contains("Builder") && (combined.contains("class ") || combined.contains("类 ")))
                    && mentionsAnyTypeName(combined, ctx.lombokTypeNames())) {
                return true;
            }
        }
        return false;
    }

    private static boolean mentionsAnyTypeName(String message, Set<String> typeNames) {
        if (message == null || typeNames.isEmpty()) {
            return false;
        }
        for (String typeName : typeNames) {
            if (containsWord(message, typeName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsWord(String text, String word) {
        int idx = 0;
        int wordLen = word.length();
        while ((idx = text.indexOf(word, idx)) >= 0) {
            boolean leftOk = idx == 0 || !isAsciiIdentChar(text.charAt(idx - 1));
            int end = idx + wordLen;
            boolean rightOk = end >= text.length() || !isAsciiIdentChar(text.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            idx = end;
        }
        return false;
    }

    private static boolean isAsciiIdentChar(char c) {
        return (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '_' || c == '$';
    }

    private List<CompletionItem> completeInScope(
            URI normalizedUri,
            Position position,
            String prefix,
            boolean isAfterNew,
            Range identifierRange,
            String afterWordRest
    ) {
        String lowerPrefix = prefix.toLowerCase(Locale.ROOT);
        boolean startsWithUpper = !prefix.isEmpty() && Character.isUpperCase(prefix.charAt(0));
        // e.g. `IscSSOUserBean| iscSSOUserBean = ...` -> clearly a type declaration slot, not a variable reference.
        boolean isTypeBeforeIdentifier = startsWithUpper
                && afterWordRest != null
                && afterWordRest.matches("^\\s+[a-z_$][A-Za-z0-9_$]*\\b.*");
        String trimmedAfterWord = afterWordRest != null ? afterWordRest.stripLeading() : "";
        boolean hasFollowingParen = !trimmedAfterWord.isEmpty() && trimmedAfterWord.charAt(0) == '(';
        boolean hasFollowingNewSuffix = !trimmedAfterWord.isEmpty()
                && (trimmedAfterWord.charAt(0) == '('
                        || trimmedAfterWord.charAt(0) == '<'
                        || trimmedAfterWord.charAt(0) == '[');
        boolean appendConstructorParens = isAfterNew && !hasFollowingNewSuffix;
        List<CompletionItem> items = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        Set<String> declaredTypesInFile = new java.util.HashSet<>();

        // Fast single-file parse (<2ms, no compileLock) for local variables, methods, and classes in current file
        String sourceTextForParse = readCurrentContent(normalizedUri);
        String currentPkgForParse = extractPackageName(sourceTextForParse);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler != null && sourceTextForParse != null) {
            try {
                JavaFileObject fileObj = new SimpleJavaFileObject(normalizedUri, JavaFileObject.Kind.SOURCE) {
                    @Override
                    public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                        return sourceTextForParse;
                    }
                };
                JavacTask task = (JavacTask) compiler.getTask(null, null, d -> {}, List.of(), null, List.of(fileObj));
                for (CompilationUnitTree targetUnit : task.parse()) {
                    new TreePathScanner<Void, Void>() {
                        @Override
                        public Void visitVariable(VariableTree node, Void unused) {
                            if (!isTypeBeforeIdentifier) {
                                String n = node.getName().toString();
                                int score = !n.contains("<") ? CamelCaseMatcher.matchScore(n, prefix) : -1;
                                if (score >= 0 && seen.add("V:" + n)) {
                                    CompletionItem item = new CompletionItem(n);
                                    item.setKind(CompletionItemKind.Variable);
                                    item.setFilterText(n);
                                    boolean caseMismatch = startsWithUpper && !n.isEmpty() && Character.isLowerCase(n.charAt(0));
                                    String group = caseMismatch ? "04_a_" : "01_a_";
                                    item.setSortText(String.format("%s%04d_%s", group, Math.min(9999, score), n));
                                    items.add(item);
                                }
                            }
                            return super.visitVariable(node, unused);
                        }

                        @Override
                        public Void visitMethod(MethodTree node, Void unused) {
                            if (!isTypeBeforeIdentifier) {
                                String n = node.getName().toString();
                                int score = !"<init>".equals(n) ? CamelCaseMatcher.matchScore(n, prefix) : -1;
                                if (score >= 0 && seen.add("M:" + n)) {
                                    CompletionItem item = new CompletionItem(n);
                                    item.setKind(CompletionItemKind.Method);
                                    item.setFilterText(n);
                                    if (hasFollowingParen) {
                                        item.setInsertText(n);
                                    } else {
                                        item.setInsertText(node.getParameters().isEmpty() ? n + "()" : n + "($1)");
                                        item.setInsertTextFormat(InsertTextFormat.Snippet);
                                    }
                                    String group = startsWithUpper ? "04_b_" : "01_b_";
                                    item.setSortText(String.format("%s%04d_%s", group, Math.min(9999, score), n));
                                    items.add(item);
                                }
                            }
                            return super.visitMethod(node, unused);
                        }

                        @Override
                        public Void visitClass(ClassTree node, Void unused) {
                            String n = node.getSimpleName().toString();
                            if (!n.isEmpty() && !n.contains("<")) {
                                declaredTypesInFile.add(n);
                            }
                            int score = (!n.isEmpty() && !n.contains("<")) ? CamelCaseMatcher.matchScore(n, prefix) : -1;
                            if (score >= 0 && seen.add("C:" + n)) {
                                CompletionItem item = new CompletionItem(n);
                                item.setKind(CompletionItemKind.Class);
                                item.setDetail(currentPkgForParse.isEmpty() ? n : (currentPkgForParse + "." + n));
                                setPackageLabelDetails(item, currentPkgForParse);
                                item.setFilterText(n);
                                String insert = appendConstructorParens ? n + "($1)" : n;
                                if (appendConstructorParens) {
                                    item.setInsertText(insert);
                                    item.setInsertTextFormat(InsertTextFormat.Snippet);
                                    item.setCommand(new org.eclipse.lsp4j.Command(
                                            "Trigger Parameter Hints", "editor.action.triggerParameterHints"));
                                } else {
                                    item.setInsertText(insert);
                                }
                                if (identifierRange != null) {
                                    item.setTextEdit(Either.forLeft(new TextEdit(identifierRange, insert)));
                                }
                                String group = startsWithUpper ? "00_a_" : "02_a_";
                                item.setSortText(String.format("%s%04d_%s", group, Math.min(9999, score), n));
                                items.add(item);
                            }
                            return super.visitClass(node, unused);
                        }
                    }.scan(targetUnit, null);
                }
            } catch (Exception ignored) {
            }
        }

        // Static-imported members (explicit `import static pkg.T.member;` and wildcard `import static pkg.T.*;`)
        if (!isTypeBeforeIdentifier && sourceTextForParse != null && sourceTextForParse.contains("import static ")) {
            addStaticImportCompletions(normalizedUri, sourceTextForParse, prefix, seen, items);
        }

        // @Override method skeleton completion when typing inside a class body with extends/implements
        if (!isTypeBeforeIdentifier && !prefix.isEmpty() && !isAfterNew && sourceTextForParse != null
                && (sourceTextForParse.contains(" extends ") || sourceTextForParse.contains(" implements "))) {
            addOverrideMethodCompletions(normalizedUri, sourceTextForParse, position, prefix, seen, items);
        }

        if (!isTypeBeforeIdentifier) {
            for (String kw : JAVA_KEYWORDS) {
                if (matchesPrefix(kw, lowerPrefix) && seen.add("K:" + kw)) {
                    CompletionItem item = new CompletionItem(kw);
                    item.setKind(CompletionItemKind.Keyword);
                    item.setSortText("03_k_" + kw);
                    items.add(item);
                }
            }
        }

        // Global class completion with auto-import additionalTextEdits (also supports empty prefix Ctrl+Space)
        if (globalClassIndex != null) {
            String sourceText = sourceTextForParse != null ? sourceTextForParse : readCurrentContent(normalizedUri);
            String currentPkg = extractPackageName(sourceText);
            Set<String> existingImports = extractExistingImports(sourceText);
            int limit = prefix.isEmpty() ? 30 : 50;
            // Search visible workspace modules, visible dependency JARs, and JDK together so
            // workspace hits never shadow JDK/JAR classes while unrelated modules stay isolated.
            List<GlobalClassIndex.ClassEntry> globalEntries = globalClassIndex.searchByPrefix(
                    prefix, currentPkg, limit,
                    visibleSourceRootsForFile(normalizedUri),
                    visibleJarsForFile(normalizedUri)
            );
            int rank = 0;
            for (GlobalClassIndex.ClassEntry entry : globalEntries) {
                // Never duplicate or self-import a type declared in the current file
                if (isEntryFromSameFile(entry, normalizedUri)) {
                    continue;
                }
                if (declaredTypesInFile.contains(entry.simpleName())
                        && (currentPkg.isEmpty() || currentPkg.equals(entry.packageName()))) {
                    continue;
                }
                if (!seen.add("G:" + entry.fqn())) {
                    continue;
                }
                CompletionItem item = new CompletionItem(entry.simpleName());
                item.setKind(CompletionItemKind.Class);
                item.setDetail(entry.fqn());
                setPackageLabelDetails(item, entry.packageName());
                boolean conflict = hasSimpleNameConflict(entry.simpleName(), entry.fqn(), existingImports);
                String insertBase = conflict ? entry.fqn() : entry.simpleName();
                String insertText = appendConstructorParens ? insertBase + "($1)" : insertBase;
                if (appendConstructorParens) {
                    item.setInsertText(insertText);
                    item.setInsertTextFormat(InsertTextFormat.Snippet);
                    item.setCommand(new org.eclipse.lsp4j.Command(
                            "Trigger Parameter Hints", "editor.action.triggerParameterHints"));
                } else {
                    item.setInsertText(insertText);
                }
                if (identifierRange != null) {
                    item.setTextEdit(Either.forLeft(new TextEdit(identifierRange, insertText)));
                }
                item.setFilterText(entry.simpleName());
                String sortPrefix = startsWithUpper ? "00_b_" : "02_b_";
                item.setSortText(String.format("%s%03d_%s", sortPrefix, rank++, entry.simpleName()));
                if (!conflict && needsImport(entry.packageName(), entry.fqn(), currentPkg, existingImports)) {
                    TextEdit importEdit = createImportEdit(sourceText, entry.fqn());
                    if (importEdit != null) {
                        item.setAdditionalTextEdits(List.of(importEdit));
                    }
                }
                items.add(item);
            }
        }
        return items;
    }

    private void addStaticImportCompletions(
            URI normalizedUri,
            String sourceText,
            String lowerPrefix,
            Set<String> seen,
            List<CompletionItem> items
    ) {
        List<String> wildcardOwners = new ArrayList<>();
        for (String rawLine : sourceText.split("\n")) {
            String trimmed = rawLine.trim();
            if (!trimmed.startsWith("import static ") || !trimmed.endsWith(";")) {
                continue;
            }
            String spec = trimmed.substring("import static ".length(), trimmed.length() - 1).trim();
            if (spec.endsWith(".*")) {
                wildcardOwners.add(spec.substring(0, spec.length() - 2));
            } else {
                int lastDot = spec.lastIndexOf('.');
                if (lastDot > 0 && lastDot < spec.length() - 1) {
                    String owner = spec.substring(0, lastDot);
                    String member = spec.substring(lastDot + 1);
                    if (matchesPrefix(member, lowerPrefix) && seen.add("SI:" + member)) {
                        CompletionItem item = new CompletionItem(member);
                        item.setKind(CompletionItemKind.Method);
                        item.setDetail("static " + owner);
                        item.setSortText("01_si_" + member);
                        items.add(item);
                    }
                }
            }
        }
        if (wildcardOwners.isEmpty()) {
            return;
        }
        try {
            WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(Path.of(normalizedUri)).orElse(null);
            try (AnalysisSession session = createSession(normalizedUri, workspace)) {
                if (session == null) {
                    return;
                }
                for (String ownerFqn : wildcardOwners) {
                    TypeElement typeEl = session.elements.getTypeElement(ownerFqn);
                    if (typeEl == null) {
                        continue;
                    }
                    for (Element member : session.elements.getAllMembers(typeEl)) {
                        if (!member.getModifiers().contains(Modifier.STATIC)
                                || member.getModifiers().contains(Modifier.PRIVATE)) {
                            continue;
                        }
                        String name = member.getSimpleName().toString();
                        if (!matchesPrefix(name, lowerPrefix) || !seen.add("SI:" + name)) {
                            continue;
                        }
                        CompletionItem item = new CompletionItem(name);
                        if (member instanceof ExecutableElement exec) {
                            item.setKind(CompletionItemKind.Method);
                            item.setInsertText(exec.getParameters().isEmpty() ? name + "()" : name + "($1)");
                            item.setInsertTextFormat(InsertTextFormat.Snippet);
                            item.setDetail("static " + simplifyTypeName(exec.getReturnType().toString()) + " (" + typeEl.getSimpleName() + ")");
                        } else {
                            item.setKind(CompletionItemKind.Constant);
                            item.setDetail("static " + simplifyTypeName(member.asType().toString()) + " (" + typeEl.getSimpleName() + ")");
                        }
                        item.setSortText("01_si_" + name);
                        items.add(item);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void addOverrideMethodCompletions(
            URI normalizedUri,
            String sourceText,
            Position position,
            String lowerPrefix,
            Set<String> seen,
            List<CompletionItem> items
    ) {
        // Only trigger at class-body brace depth (depth == 1) to avoid polluting method-body expressions
        int cursorOffset = positionToStringOffset(sourceText, position);
        if (cursorOffset < 0 || braceDepthAt(sourceText, cursorOffset) != 1) {
            return;
        }
        try {
            // Replace the incomplete typed prefix on the current line with whitespace so javac parses the class cleanly
            String[] lines = sourceText.split("\n", -1);
            int lineIdx = position.getLine();
            if (lineIdx < 0 || lineIdx >= lines.length) {
                return;
            }
            String origLine = lines[lineIdx];
            boolean hasCr = origLine.endsWith("\r");
            lines[lineIdx] = hasCr ? "\r" : "";
            String cleaned = String.join("\n", lines);

            WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(Path.of(normalizedUri)).orElse(null);
            try (AnalysisSession session = createSessionWithOverride(normalizedUri, cleaned, workspace)) {
                if (session == null) {
                    return;
                }
                CompilationUnitTree unit = findUnit(session.units, normalizedUri);
                if (unit == null) {
                    return;
                }
                for (Tree decl : unit.getTypeDecls()) {
                    if (!(decl instanceof ClassTree classTree)) {
                        continue;
                    }
                    TreePath classPath = session.trees.getPath(unit, classTree);
                    if (classPath == null) {
                        continue;
                    }
                    Element classEl = session.trees.getElement(classPath);
                    if (!(classEl instanceof TypeElement typeEl)) {
                        continue;
                    }
                    Set<String> declaredMethods = new java.util.HashSet<>();
                    for (Element enclosed : typeEl.getEnclosedElements()) {
                        if (enclosed instanceof ExecutableElement ex) {
                            declaredMethods.add(ex.getSimpleName() + ":" + ex.getParameters().size());
                        }
                    }
                    for (Element member : session.elements.getAllMembers(typeEl)) {
                        if (!(member instanceof ExecutableElement exec)) {
                            continue;
                        }
                        if (exec.getEnclosingElement().equals(typeEl)) {
                            continue;
                        }
                        String ownerName = exec.getEnclosingElement() instanceof TypeElement te
                                ? te.getQualifiedName().toString() : "";
                        if ("java.lang.Object".equals(ownerName)) {
                            continue;
                        }
                        Set<Modifier> mods = exec.getModifiers();
                        if (mods.contains(Modifier.PRIVATE) || mods.contains(Modifier.STATIC) || mods.contains(Modifier.FINAL)) {
                            continue;
                        }
                        String name = exec.getSimpleName().toString();
                        if ("<init>".equals(name) || "<clinit>".equals(name)) {
                            continue;
                        }
                        if (declaredMethods.contains(name + ":" + exec.getParameters().size())) {
                            continue;
                        }
                        if (!matchesPrefix(name, lowerPrefix) || !seen.add("OVR:" + name + ":" + exec.getParameters().size())) {
                            continue;
                        }
                        String retType = simplifyTypeName(exec.getReturnType().toString());
                        StringBuilder paramsBuf = new StringBuilder();
                        for (int i = 0; i < exec.getParameters().size(); i++) {
                            VariableElement p = exec.getParameters().get(i);
                            if (i > 0) paramsBuf.append(", ");
                            paramsBuf.append(simplifyTypeName(p.asType().toString())).append(' ').append(p.getSimpleName());
                        }
                        String vis = mods.contains(Modifier.PROTECTED) ? "protected " : "public ";
                        String snippet = "@Override\n" + vis + retType + " " + name + "(" + paramsBuf + ") {\n    $0\n}";
                        CompletionItem item = new CompletionItem(name + "(" + paramsBuf + ") — Override");
                        item.setKind(CompletionItemKind.Method);
                        item.setDetail("@Override " + retType + " from " + simplifyTypeName(ownerName));
                        item.setFilterText(name);
                        item.setInsertText(snippet);
                        item.setInsertTextFormat(InsertTextFormat.Snippet);
                        item.setSortText("01_ovr_" + name);
                        items.add(item);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static int braceDepthAt(String text, int offset) {
        int depth = 0;
        int limit = Math.min(offset, text.length());
        for (int i = 0; i < limit; i++) {
            char c = text.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}' && depth > 0) {
                depth--;
            }
        }
        return depth;
    }

    public List<TextEdit> rangeFormat(URI fileUri, Range range, FormattingOptions options) {
        URI normalizedUri = normalizeUri(fileUri);
        String source = readCurrentContent(normalizedUri);
        if (source == null) {
            return List.of();
        }
        return JavaCodeFormatter.rangeFormat(source, range, options);
    }

    private static void setPackageLabelDetails(CompletionItem item, String packageName) {
        if (item == null || packageName == null || packageName.isEmpty()) {
            return;
        }
        CompletionItemLabelDetails labelDetails = new CompletionItemLabelDetails();
        labelDetails.setDescription(packageName);
        item.setLabelDetails(labelDetails);
    }

    private static boolean matchesPrefix(String candidate, String query) {
        return query == null || query.isEmpty() || CamelCaseMatcher.matches(candidate, query);
    }

    private static final List<String> JAVA_KEYWORDS = List.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
            "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
            "finally", "float", "for", "if", "implements", "import", "instanceof", "int",
            "interface", "long", "new", "package", "private", "protected", "public", "record",
            "return", "sealed", "short", "static", "super", "switch", "synchronized", "this",
            "throw", "throws", "try", "var", "void", "while", "yield"
    );

    private static DocumentSymbol buildClassSymbol(
            CompilationUnitTree unit,
            ClassTree ct,
            SourcePositions positions,
            LineMap lm
    ) {
        String name = ct.getSimpleName().isEmpty() ? "<anonymous>" : ct.getSimpleName().toString();
        SymbolKind kind = switch (ct.getKind()) {
            case INTERFACE -> SymbolKind.Interface;
            case ENUM -> SymbolKind.Enum;
            case ANNOTATION_TYPE -> SymbolKind.Interface;
            default -> SymbolKind.Class;
        };
        Range range = toRange(unit, ct, positions, lm);
        DocumentSymbol sym = new DocumentSymbol(name, kind, range, range);
        List<DocumentSymbol> children = new ArrayList<>();
        for (Tree member : ct.getMembers()) {
            if (member instanceof ClassTree nested) {
                children.add(buildClassSymbol(unit, nested, positions, lm));
            } else if (member instanceof MethodTree mt) {
                String mName = mt.getName().toString();
                if ("<init>".equals(mName)) {
                    mName = name;
                }
                Range mRange = toRange(unit, mt, positions, lm);
                SymbolKind mKind = mt.getReturnType() == null ? SymbolKind.Constructor : SymbolKind.Method;
                children.add(new DocumentSymbol(mName, mKind, mRange, mRange));
            } else if (member instanceof VariableTree vt) {
                Range vRange = toRange(unit, vt, positions, lm);
                children.add(new DocumentSymbol(vt.getName().toString(), SymbolKind.Field, vRange, vRange));
            }
        }
        sym.setChildren(children);
        return sym;
    }

    private static Range toRange(CompilationUnitTree unit, Tree tree, SourcePositions positions, LineMap lm) {
        long start = positions.getStartPosition(unit, tree);
        long end = positions.getEndPosition(unit, tree);
        if (start < 0) {
            return new Range(new Position(0, 0), new Position(0, 0));
        }
        Position s = offsetToPosition(lm, start);
        Position e = end >= start ? offsetToPosition(lm, end) : s;
        return new Range(s, e);
    }

    private static Element findElementAt(AnalysisSession session, URI normalizedUri, Position position) {
        CompilationUnitTree unit = findUnit(session.units, normalizedUri);
        if (unit == null) {
            return null;
        }
        long offset = toOffset(unit, position);
        if (offset < 0) {
            return null;
        }
        TreePath path = findDeepestNodeAtOffset(unit, session.positions(), offset);
        if (path == null) {
            return null;
        }
        return resolveElement(session.trees, session.elements, path);
    }

    private static Range findMemberIdentifierRange(
            CompilationUnitTree unit,
            MemberSelectTree node,
            SourcePositions positions,
            LineMap lm,
            String sourceText,
            String name
    ) {
        if (sourceText != null) {
            long exprEnd = positions.getEndPosition(unit, node.getExpression());
            long nodeEnd = positions.getEndPosition(unit, node);
            if (exprEnd >= 0 && nodeEnd >= exprEnd) {
                int from = (int) Math.min(exprEnd, sourceText.length());
                int idx = sourceText.indexOf(name, from);
                if (idx >= from && idx + name.length() <= nodeEnd) {
                    Position s = offsetToPosition(lm, idx);
                    Position e = new Position(s.getLine(), s.getCharacter() + name.length());
                    return new Range(s, e);
                }
            }
        }
        return toRange(unit, node, positions, lm);
    }

    private static Range findDeclNameRange(
            CompilationUnitTree unit,
            Tree node,
            SourcePositions positions,
            LineMap lm,
            String sourceText,
            String name
    ) {
        Range strict = findDeclNameRangeStrict(unit, node, positions, lm, sourceText, name);
        if (strict != null) {
            return strict;
        }
        // Safe single-line fallback at declaration start; never return a multi-line class/method body
        long start = positions.getStartPosition(unit, node);
        if (start >= 0 && lm != null) {
            Position s = offsetToPosition(lm, start);
            return new Range(s, s);
        }
        return new Range(new Position(0, 0), new Position(0, 0));
    }

    private static Range findDeclNameRangeStrict(
            CompilationUnitTree unit,
            Tree node,
            SourcePositions positions,
            LineMap lm,
            String sourceText,
            String name
    ) {
        if (sourceText == null || name == null || name.isEmpty() || lm == null) {
            return null;
        }
        long declStart = positions.getStartPosition(unit, node);
        long declEnd = positions.getEndPosition(unit, node);
        if (declStart < 0 || declStart >= sourceText.length()) {
            return null;
        }
        int from = (int) declStart;
        int limit = declEnd > declStart ? (int) Math.min(declEnd, sourceText.length()) : sourceText.length();

        // Advance past ModifiersTree (annotations + modifier keywords) and return/variable types
        if (node instanceof ClassTree ct) {
            from = advancePastTree(unit, ct.getModifiers(), positions, from, limit);
            int brace = findHeaderTerminator(sourceText, from, limit, '{');
            if (brace > from) {
                limit = brace;
            }
        } else if (node instanceof MethodTree mt) {
            from = advancePastTree(unit, mt.getModifiers(), positions, from, limit);
            for (var tp : mt.getTypeParameters()) {
                from = advancePastTree(unit, tp, positions, from, limit);
            }
            from = advancePastTree(unit, mt.getReturnType(), positions, from, limit);
            if (mt.getBody() != null) {
                long bodyStart = positions.getStartPosition(unit, mt.getBody());
                if (bodyStart > from && bodyStart < limit) {
                    limit = (int) bodyStart;
                }
            }
            int paren = findHeaderTerminator(sourceText, from, limit, '(');
            if (paren > from) {
                limit = paren;
            }
        } else if (node instanceof VariableTree vt) {
            from = advancePastTree(unit, vt.getModifiers(), positions, from, limit);
            from = advancePastTree(unit, vt.getType(), positions, from, limit);
            if (vt.getInitializer() != null) {
                long initStart = positions.getStartPosition(unit, vt.getInitializer());
                if (initStart > from && initStart < limit) {
                    limit = (int) initStart;
                }
            }
        }

        if (from >= limit) {
            return null;
        }

        int foundOffset = findIdentifierSkippingCommentsAndStrings(sourceText, from, limit, name);
        if (foundOffset >= 0) {
            Position s = offsetToPosition(lm, foundOffset);
            Position e = new Position(s.getLine(), s.getCharacter() + name.length());
            return new Range(s, e);
        }
        return null;
    }

    private static int advancePastTree(
            CompilationUnitTree unit,
            Tree child,
            SourcePositions positions,
            int currentFrom,
            int limit
    ) {
        if (child == null) {
            return currentFrom;
        }
        long end = positions.getEndPosition(unit, child);
        if (end > currentFrom && end <= limit) {
            return (int) end;
        }
        return currentFrom;
    }

    private static int findHeaderTerminator(String src, int from, int limit, char target) {
        int i = from;
        while (i < limit) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < limit && src.charAt(i + 1) == '/') {
                int nl = src.indexOf('\n', i + 2);
                i = nl < 0 ? limit : nl + 1;
                continue;
            }
            if (c == '/' && i + 1 < limit && src.charAt(i + 1) == '*') {
                int close = src.indexOf("*/", i + 2);
                i = close < 0 ? limit : close + 2;
                continue;
            }
            if (c == '"' || c == '\'') {
                i = skipQuotedLiteral(src, i, limit, c);
                continue;
            }
            if (c == target) {
                return i;
            }
            i++;
        }
        return -1;
    }

    private static int findIdentifierSkippingCommentsAndStrings(String src, int from, int limit, String name) {
        int nameLen = name.length();
        int i = from;
        while (i + nameLen <= limit) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < limit && src.charAt(i + 1) == '/') {
                int nl = src.indexOf('\n', i + 2);
                i = nl < 0 ? limit : nl + 1;
                continue;
            }
            if (c == '/' && i + 1 < limit && src.charAt(i + 1) == '*') {
                int close = src.indexOf("*/", i + 2);
                i = close < 0 ? limit : close + 2;
                continue;
            }
            if (c == '"' || c == '\'') {
                i = skipQuotedLiteral(src, i, limit, c);
                continue;
            }
            if (c == name.charAt(0) && src.regionMatches(i, name, 0, nameLen)) {
                boolean leftOk = i == 0 || !Character.isJavaIdentifierPart(src.charAt(i - 1));
                int after = i + nameLen;
                boolean rightOk = after >= src.length() || !Character.isJavaIdentifierPart(src.charAt(after));
                if (leftOk && rightOk) {
                    return i;
                }
            }
            i++;
        }
        return -1;
    }

    private static int skipQuotedLiteral(String src, int start, int limit, char quote) {
        int i = start + 1;
        while (i < limit) {
            char c = src.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == quote) {
                return i + 1;
            }
            i++;
        }
        return limit;
    }

    private static String findEnclosingClassName(TreePath path) {
        TreePath cur = path.getParentPath();
        while (cur != null) {
            if (cur.getLeaf() instanceof ClassTree ct) {
                return ct.getSimpleName().toString();
            }
            cur = cur.getParentPath();
        }
        return "";
    }

    private static List<Location> deduplicateLocations(List<Location> locations) {
        Map<String, Location> map = new java.util.LinkedHashMap<>();
        for (Location l : locations) {
            String key = l.getUri() + "#" + l.getRange().getStart().getLine() + ":" + l.getRange().getStart().getCharacter();
            map.putIfAbsent(key, l);
        }
        return new ArrayList<>(map.values());
    }

    private static String extractJavadocBeforeLine(String source, int line) {
        if (source == null || line <= 0) {
            return null;
        }
        String[] lines = source.split("\n", -1);
        int idx = Math.min(line - 1, lines.length - 1);
        while (idx >= 0 && (lines[idx].isBlank() || lines[idx].strip().startsWith("@"))) {
            idx--;
        }
        if (idx < 0 || !lines[idx].strip().endsWith("*/")) {
            return null;
        }
        int endLine = idx;
        while (idx >= 0 && !lines[idx].strip().startsWith("/**")) {
            if (lines[idx].strip().startsWith("/*")) {
                return null;
            }
            idx--;
        }
        if (idx < 0) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = idx; i <= endLine; i++) {
            String cleaned = lines[i].strip()
                    .replaceAll("^/\\*\\*", "")
                    .replaceAll("\\*/$", "")
                    .replaceAll("^\\*", "")
                    .strip();
            if (!cleaned.isEmpty()) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(cleaned);
            }
        }
        return sb.toString();
    }

    static String extractPackageName(String sourceText) {
        if (sourceText == null) return "";
        for (String line : sourceText.split("\n")) {
            String t = line.strip();
            if (t.startsWith("package ") && t.endsWith(";")) {
                return t.substring("package ".length(), t.length() - 1).strip();
            }
            if (t.startsWith("public ") || t.startsWith("class ") || t.startsWith("interface ")) {
                break;
            }
        }
        return "";
    }

    static Set<String> extractExistingImports(String sourceText) {
        Set<String> set = new java.util.HashSet<>();
        if (sourceText == null) return set;
        for (String line : sourceText.split("\n")) {
            String t = line.strip();
            if (t.startsWith("import ") && t.endsWith(";")) {
                set.add(t.substring("import ".length(), t.length() - 1).strip());
            }
        }
        return set;
    }

    static boolean hasSimpleNameConflict(String simpleName, String fqn, Set<String> existingImports) {
        if (simpleName == null || simpleName.isEmpty() || existingImports == null || existingImports.isEmpty()) {
            return false;
        }
        String suffix = "." + simpleName;
        for (String imp : existingImports) {
            if (imp.startsWith("static ")) {
                continue;
            }
            if (imp.equals(fqn)) {
                return false;
            }
            if (imp.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    static boolean needsImport(String pkg, String fqn, String currentPkg, Set<String> existingImports) {
        if (pkg == null || pkg.isEmpty() || "java.lang".equals(pkg) || pkg.equals(currentPkg)) {
            return false;
        }
        if (existingImports.contains(fqn) || existingImports.contains(pkg + ".*")) {
            return false;
        }
        return true;
    }

    static TextEdit createImportEdit(String sourceText, String fqn) {
        return JavaImportManager.createImportEdit(sourceText, fqn, false);
    }

    private static final java.util.regex.Pattern PACKAGE_DECL_LINE = java.util.regex.Pattern.compile(
            "^(\\s*package\\s+)([A-Za-z0-9_.$]*)$"
    );

    private static final java.util.regex.Pattern TYPE_DECL_NAME_PREFIX = java.util.regex.Pattern.compile(
            ".*(?:^|[\\s;{}])(?:@interface|class|interface|enum|record)\\s+$"
    );

    /**
     * Resolves the expected package name for a file located under a known source root (configured in
     * {@link WorkspaceIndex} or standard {@code src/main/java} / {@code src/test/java} directories).
     * Returns {@link Optional#empty()} if the file is outside any known source root or has invalid
     * Java identifier directory segments.
     */
    Optional<String> resolveExpectedPackageName(URI normalizedUri) {
        if (normalizedUri == null || !"file".equalsIgnoreCase(normalizedUri.getScheme())) {
            return Optional.empty();
        }
        Path filePath = Path.of(normalizedUri).toAbsolutePath().normalize();
        Path parentDir = filePath.getParent();
        if (parentDir == null) {
            return Optional.empty();
        }

        // 1. Prefer matching the deepest configured source root in WorkspaceIndex
        WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(filePath).orElse(null);
        if (workspace != null) {
            ModuleInfo mod = workspaceIndex.findModuleForFile(workspace, filePath).orElse(null);
            List<String> roots = new ArrayList<>();
            if (mod != null) {
                roots.addAll(mod.getSourceRoots());
                roots.addAll(mod.getTestSourceRoots());
                roots.addAll(mod.getGeneratedSourceRoots());
                roots.addAll(mod.getTestGeneratedSourceRoots());
            } else {
                for (ModuleInfo m : workspace.getModules()) {
                    roots.addAll(m.getSourceRoots());
                    roots.addAll(m.getTestSourceRoots());
                }
            }
            Path bestRoot = null;
            int bestLen = -1;
            for (String rawRoot : roots) {
                if (rawRoot == null || rawRoot.isBlank()) {
                    continue;
                }
                Path rootPath = Path.of(rawRoot).toAbsolutePath().normalize();
                if (parentDir.startsWith(rootPath) && rootPath.toString().length() > bestLen) {
                    bestRoot = rootPath;
                    bestLen = rootPath.toString().length();
                }
            }
            if (bestRoot != null) {
                if (parentDir.equals(bestRoot)) {
                    return Optional.of("");
                }
                String pkg = toValidPackageName(bestRoot.relativize(parentDir));
                return pkg.isEmpty() ? Optional.empty() : Optional.of(pkg);
            }
        }

        // 2. Fallback to standard Maven/Gradle Java source directory conventions
        String normalizedSlash = parentDir.toString().replace('\\', '/');
        for (String marker : List.of("/src/main/java", "/src/test/java", "/src/main/kotlin", "/src/test/kotlin")) {
            int idx = normalizedSlash.lastIndexOf(marker);
            if (idx >= 0) {
                int after = idx + marker.length();
                if (after == normalizedSlash.length()) {
                    return Optional.of("");
                }
                if (normalizedSlash.charAt(after) == '/') {
                    String rel = normalizedSlash.substring(after + 1);
                    String pkg = toValidPackageName(rel);
                    return pkg.isEmpty() ? Optional.empty() : Optional.of(pkg);
                }
            }
        }
        return Optional.empty();
    }

    String inferPackageNameForFile(URI normalizedUri) {
        Optional<String> expected = resolveExpectedPackageName(normalizedUri);
        if (expected.isPresent()) {
            return expected.get();
        }
        if (normalizedUri == null || !"file".equalsIgnoreCase(normalizedUri.getScheme())) {
            return "";
        }
        Path parentDir = Path.of(normalizedUri).toAbsolutePath().normalize().getParent();
        if (parentDir == null) {
            return "";
        }
        String normalizedSlash = parentDir.toString().replace('\\', '/');
        int idx = normalizedSlash.lastIndexOf("/src/");
        if (idx >= 0) {
            return toValidPackageName(normalizedSlash.substring(idx + "/src/".length()));
        }
        return "";
    }

    private static String toValidPackageName(Path relativeDir) {
        if (relativeDir == null || relativeDir.toString().isEmpty()) {
            return "";
        }
        return toValidPackageName(relativeDir.toString().replace('\\', '/'));
    }

    private static String toValidPackageName(String slashSeparated) {
        if (slashSeparated == null || slashSeparated.isBlank()) {
            return "";
        }
        String[] parts = slashSeparated.split("/");
        List<String> valid = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            if (!isValidJavaIdentifier(part)) {
                return "";
            }
            valid.add(part);
        }
        return String.join(".", valid);
    }

    private List<CompletionItem> completePackageDeclaration(
            URI normalizedUri,
            int lineIdx,
            String lineText,
            String beforeCursor
    ) {
        java.util.regex.Matcher m = PACKAGE_DECL_LINE.matcher(beforeCursor);
        if (!m.matches()) {
            return null;
        }
        String inferredPkg = inferPackageNameForFile(normalizedUri);
        if (inferredPkg.isEmpty()) {
            return List.of();
        }
        String typedPkg = m.group(2);
        if (!typedPkg.isEmpty()
                && !inferredPkg.toLowerCase(Locale.ROOT).startsWith(typedPkg.toLowerCase(Locale.ROOT))) {
            return List.of();
        }

        int pkgStartCol = m.start(2);
        int endCol = beforeCursor.length();
        while (endCol < lineText.length()) {
            char c = lineText.charAt(endCol);
            if (Character.isJavaIdentifierPart(c) || c == '.') {
                endCol++;
            } else {
                break;
            }
        }
        String afterPkg = lineText.substring(endCol).stripLeading();
        boolean hasSemicolon = afterPkg.startsWith(";");
        String insertText = hasSemicolon ? inferredPkg : inferredPkg + ";";

        CompletionItem item = new CompletionItem(inferredPkg);
        item.setKind(CompletionItemKind.Module);
        item.setDetail("package " + inferredPkg + ";");
        item.setInsertText(insertText);
        item.setTextEdit(Either.forLeft(new TextEdit(
                new Range(new Position(lineIdx, pkgStartCol), new Position(lineIdx, endCol)),
                insertText
        )));
        // When typedPkg contains a dot (e.g. `package demo.`), VS Code's word-at-cursor starts after the last dot.
        int lastDot = typedPkg.lastIndexOf('.');
        String filterText = (lastDot >= 0 && lastDot + 1 < inferredPkg.length())
                ? inferredPkg.substring(lastDot + 1)
                : inferredPkg;
        item.setFilterText(filterText);
        item.setSortText("00_000_" + inferredPkg);
        return List.of(item);
    }

    private List<CompletionItem> collectTopLevelScaffoldCompletions(
            URI normalizedUri,
            String source,
            int lineIdx,
            String beforeCursor,
            String prefix,
            Range identifierRange,
            String afterWordRest
    ) {
        List<CompletionItem> items = new ArrayList<>();
        String trimmedLine = beforeCursor.stripLeading();
        int indentLen = beforeCursor.length() - trimmedLine.length();
        boolean hasSemicolonAfter = afterWordRest != null && afterWordRest.stripLeading().startsWith(";");

        // 1. Top-of-file `package <inferred>;` shortcut when file has no package declaration yet
        if (extractPackageName(source).isEmpty()
                && !trimmedLine.contains(" ")
                && !trimmedLine.isEmpty()
                && "package".startsWith(trimmedLine.toLowerCase(Locale.ROOT))) {
            String inferredPkg = inferPackageNameForFile(normalizedUri);
            if (!inferredPkg.isEmpty()) {
                String insert = "package " + inferredPkg + (hasSemicolonAfter ? "" : ";");
                CompletionItem pkgItem = new CompletionItem("package " + inferredPkg + ";");
                pkgItem.setKind(CompletionItemKind.Snippet);
                pkgItem.setDetail("Declare inferred package");
                pkgItem.setInsertText(insert);
                Range replaceRange = identifierRange != null
                        ? identifierRange
                        : new Range(new Position(lineIdx, indentLen), new Position(lineIdx, beforeCursor.length()));
                pkgItem.setTextEdit(Either.forLeft(new TextEdit(replaceRange, insert)));
                pkgItem.setFilterText("package");
                pkgItem.setSortText("00_000_package");
                items.add(pkgItem);
            }
        }

        // 2. Top-level `public class <FileName>` shortcut when typing `public c...` and file has no class yet
        String expectedType = extractExpectedJavaFileTypeName(normalizedUri);
        boolean noTypeDeclaredYet = expectedType != null
                && !source.contains("class " + expectedType)
                && !source.contains("interface " + expectedType)
                && !source.contains("enum " + expectedType)
                && !source.contains("record " + expectedType);
        if (noTypeDeclaredYet && afterWordRest != null && !afterWordRest.contains("{")) {
            String lowerTrim = trimmedLine.toLowerCase(Locale.ROOT);
            if (lowerTrim.startsWith("public ") && !prefix.isEmpty() && "class".startsWith(prefix.toLowerCase(Locale.ROOT))) {
                String snippet = "class " + expectedType + " {\n    $0\n}";
                CompletionItem clsItem = new CompletionItem("class " + expectedType);
                clsItem.setKind(CompletionItemKind.Snippet);
                clsItem.setDetail("public class " + expectedType + " { ... }");
                clsItem.setInsertText(snippet);
                clsItem.setInsertTextFormat(InsertTextFormat.Snippet);
                if (identifierRange != null) {
                    clsItem.setTextEdit(Either.forLeft(new TextEdit(identifierRange, snippet)));
                }
                clsItem.setFilterText("class");
                clsItem.setSortText("00_000_class_" + expectedType);
                items.add(clsItem);
            }
        }
        return items;
    }

    private static boolean isTypeDeclarationNameContext(String beforePrefix) {
        return beforePrefix != null && TYPE_DECL_NAME_PREFIX.matcher(beforePrefix).matches();
    }

    private static String extractExpectedJavaFileTypeName(URI normalizedUri) {
        if (normalizedUri == null || !"file".equalsIgnoreCase(normalizedUri.getScheme())) {
            return null;
        }
        Path fileNamePath = Path.of(normalizedUri).getFileName();
        if (fileNamePath == null) {
            return null;
        }
        String fileName = fileNamePath.toString();
        if (!fileName.endsWith(".java") || "package-info.java".equals(fileName) || "module-info.java".equals(fileName)) {
            return null;
        }
        String expectedTypeName = fileName.substring(0, fileName.length() - ".java".length());
        return isValidJavaIdentifier(expectedTypeName) ? expectedTypeName : null;
    }

    private static List<CompletionItem> completeTypeDeclarationName(
            URI normalizedUri,
            String prefix,
            Range identifierRange,
            String afterWordRest
    ) {
        String expectedTypeName = extractExpectedJavaFileTypeName(normalizedUri);
        if (expectedTypeName == null || expectedTypeName.equals(prefix)) {
            return List.of();
        }
        if (!prefix.isEmpty() && !expectedTypeName.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT))) {
            return List.of();
        }
        List<CompletionItem> items = new ArrayList<>(2);
        CompletionItem item = new CompletionItem(expectedTypeName);
        item.setKind(CompletionItemKind.Class);
        item.setDetail("File type name");
        item.setInsertText(expectedTypeName);
        if (identifierRange != null) {
            item.setTextEdit(Either.forLeft(new TextEdit(identifierRange, expectedTypeName)));
        }
        item.setFilterText(expectedTypeName);
        item.setSortText("00_000_" + expectedTypeName);
        items.add(item);

        if (afterWordRest == null || !afterWordRest.contains("{")) {
            CompletionItem bodyItem = new CompletionItem(expectedTypeName + " { ... }");
            bodyItem.setKind(CompletionItemKind.Snippet);
            bodyItem.setDetail("Declare " + expectedTypeName + " with body");
            String snippet = expectedTypeName + " {\n    $0\n}";
            bodyItem.setInsertText(snippet);
            bodyItem.setInsertTextFormat(InsertTextFormat.Snippet);
            if (identifierRange != null) {
                bodyItem.setTextEdit(Either.forLeft(new TextEdit(identifierRange, snippet)));
            }
            bodyItem.setFilterText(expectedTypeName);
            bodyItem.setSortText("00_001_" + expectedTypeName);
            items.add(bodyItem);
        }
        return items;
    }

    private static boolean isEntryFromSameFile(GlobalClassIndex.ClassEntry entry, URI normalizedUri) {
        if (entry == null || normalizedUri == null || entry.locationUri() == null || entry.locationUri().isBlank()) {
            return false;
        }
        try {
            return normalizeUri(URI.create(entry.locationUri())).equals(normalizedUri);
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isKnownTypeForCompletion(URI normalizedUri, String sourceText, String coreType) {
        if (coreType == null || coreType.isBlank()) {
            return false;
        }
        int lastDot = coreType.lastIndexOf('.');
        String simpleName = lastDot >= 0 ? coreType.substring(lastDot + 1) : coreType;
        if (simpleName.isEmpty()) {
            return false;
        }

        // 1. Check types and generic type parameters declared in the current file
        Set<String> localTypes = collectDeclaredTypesAndTypeParams(normalizedUri, sourceText);
        if (localTypes.contains(simpleName)) {
            return true;
        }
        if (lastDot > 0) {
            String firstSegment = coreType.substring(0, coreType.indexOf('.'));
            if (localTypes.contains(firstSegment)) {
                return true;
            }
        }

        // 2. Check visible workspace classes, dependency JARs, and JDK classes
        if (globalClassIndex == null) {
            return true;
        }
        List<GlobalClassIndex.ClassEntry> matches = globalClassIndex.findExactBySimpleName(
                simpleName,
                visibleSourceRootsForFile(normalizedUri),
                visibleJarsForFile(normalizedUri)
        );
        if (matches.isEmpty()) {
            // Allow external nested types (e.g. Outer.Inner) when outer class is known.
            if (lastDot > 0) {
                String outerQualifier = coreType.substring(0, lastDot);
                return isKnownTypeForCompletion(normalizedUri, sourceText, outerQualifier);
            }
            return false;
        }
        if (lastDot < 0) {
            return true;
        }
        for (GlobalClassIndex.ClassEntry entry : matches) {
            if (coreType.equals(entry.fqn()) || entry.fqn().endsWith("." + coreType)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> collectDeclaredTypesAndTypeParams(URI normalizedUri, String sourceText) {
        Set<String> names = new java.util.HashSet<>();
        if (sourceText == null || sourceText.isBlank()) {
            return names;
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return names;
        }
        try {
            URI javaFileUri = isVirtualUri(normalizedUri) ? toSyntheticJavaUri(normalizedUri) : normalizedUri;
            JavaFileObject fileObj = new SimpleJavaFileObject(javaFileUri, JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return sourceText;
                }
            };
            JavacTask task = (JavacTask) compiler.getTask(null, null, d -> {}, List.of(), null, List.of(fileObj));
            for (CompilationUnitTree unit : task.parse()) {
                new TreePathScanner<Void, Void>() {
                    @Override
                    public Void visitClass(ClassTree node, Void unused) {
                        String n = node.getSimpleName().toString();
                        if (!n.isEmpty() && !n.contains("<")) {
                            names.add(n);
                        }
                        return super.visitClass(node, unused);
                    }

                    @Override
                    public Void visitTypeParameter(TypeParameterTree node, Void unused) {
                        if (node.getName() != null) {
                            names.add(node.getName().toString());
                        }
                        return super.visitTypeParameter(node, unused);
                    }
                }.scan(unit, null);
            }
        } catch (Exception ignored) {
        }
        return names;
    }

    private static Range computeDiagnosticRange(
            Diagnostic<? extends JavaFileObject> diag,
            CompilationUnitTree unit,
            String sourceText
    ) {
        if (unit != null && unit.getLineMap() != null) {
            long startPos = diag.getStartPosition();
            long endPos = diag.getEndPosition();
            if (startPos >= 0 && endPos > startPos) {
                LineMap lm = unit.getLineMap();
                Position s = offsetToPosition(lm, startPos);
                Position e = offsetToPosition(lm, endPos);
                if (e.getLine() > s.getLine() || e.getCharacter() > s.getCharacter()) {
                    return new Range(s, e);
                }
            }
        }
        int line = (int) Math.max(0, diag.getLineNumber() - 1);
        int col = (int) Math.max(0, diag.getColumnNumber() - 1);
        if (unit != null && unit.getLineMap() != null && diag.getPosition() >= 0) {
            Position pos = offsetToPosition(unit.getLineMap(), diag.getPosition());
            line = pos.getLine();
            col = pos.getCharacter();
        }
        int endCol = col + 1;
        if (sourceText != null) {
            String[] lines = sourceText.split("\n", -1);
            if (line < lines.length) {
                String lineText = lines[line];
                if (col < lineText.length()) {
                    // For member-access errors like `obj.setFoo(...)`, javac often points at `.`;
                    // advance onto the identifier so the full method/field name gets underlined.
                    if (lineText.charAt(col) == '.' && col + 1 < lineText.length()
                            && Character.isJavaIdentifierStart(lineText.charAt(col + 1))) {
                        col++;
                    }
                    int idx = col;
                    while (idx < lineText.length() && Character.isJavaIdentifierPart(lineText.charAt(idx))) {
                        idx++;
                    }
                    if (idx > col) {
                        endCol = idx;
                    } else {
                        endCol = Math.min(lineText.length(), col + 1);
                    }
                }
            }
        }
        return new Range(new Position(line, col), new Position(line, Math.max(col + 1, endCol)));
    }

    private static DiagnosticSeverity mapSeverity(Diagnostic.Kind kind) {
        return switch (kind) {
            case ERROR -> DiagnosticSeverity.Error;
            case WARNING, MANDATORY_WARNING -> DiagnosticSeverity.Warning;
            case NOTE -> DiagnosticSeverity.Information;
            default -> DiagnosticSeverity.Hint;
        };
    }

    private static URI normalizeUri(URI uri) {
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return Path.of(uri).toAbsolutePath().normalize().toUri();
        }
        return uri;
    }

    Optional<Location> resolveWorkspaceLocationPublic(AnalysisSession session, Element element) {
        return resolveWorkspaceSourceLocation(session, element);
    }

    List<String> resolveParameterNamesPublic(AnalysisSession session, ExecutableElement exec) {
        return resolveParameterNames(session, exec);
    }

    Optional<Location> resolveExternalLocationPublic(AnalysisSession session, Element element) throws IOException {
        return resolveExternalLocation(session, element);
    }

    static URI normalizeUriPublic(URI uri) {
        return normalizeUri(uri);
    }

    static CompilationUnitTree findUnitPublic(Iterable<? extends CompilationUnitTree> units, URI normalizedUri) {
        return findUnit(units, normalizedUri);
    }

    static long toOffsetPublic(CompilationUnitTree unit, Position position) {
        return toOffset(unit, position);
    }

    static TreePath findDeepestNodeAtOffsetPublic(CompilationUnitTree unit, SourcePositions positions, long offset) {
        return findDeepestNodeAtOffset(unit, positions, offset);
    }

    static Element resolveElementPublic(Trees trees, TreePath path) {
        return resolveElement(trees, path);
    }

    static Element findElementAtPublic(AnalysisSession session, URI normalizedUri, Position position) {
        return findElementAt(session, normalizedUri, position);
    }

    static Range toRangePublic(CompilationUnitTree unit, Tree tree, SourcePositions positions, LineMap lm) {
        return toRange(unit, tree, positions, lm);
    }

    static Range findMemberIdentifierRangePublic(
            CompilationUnitTree unit,
            MemberSelectTree node,
            SourcePositions positions,
            LineMap lm,
            String sourceText,
            String name
    ) {
        return findMemberIdentifierRange(unit, node, positions, lm, sourceText, name);
    }

    static Range findMemberReferenceNameRangePublic(
            CompilationUnitTree unit,
            MemberReferenceTree node,
            SourcePositions positions,
            LineMap lm,
            String sourceText
    ) {
        return findMemberReferenceNameRange(unit, node, positions, lm, sourceText);
    }

    private static Range findMemberReferenceNameRange(
            CompilationUnitTree unit,
            MemberReferenceTree node,
            SourcePositions positions,
            LineMap lm,
            String sourceText
    ) {
        String name = node.getMode() == MemberReferenceTree.ReferenceMode.NEW
                ? "new"
                : node.getName().toString();
        if (name.isEmpty()) {
            return null;
        }
        long exprEnd = positions.getEndPosition(unit, node.getQualifierExpression());
        long nodeEnd = positions.getEndPosition(unit, node);
        if (exprEnd >= 0 && nodeEnd >= exprEnd && sourceText != null) {
            int searchFrom = (int) Math.min(exprEnd, sourceText.length());
            int searchTo = (int) Math.min(nodeEnd, sourceText.length());
            int colons = sourceText.indexOf("::", searchFrom);
            int afterColons = (colons >= searchFrom && colons + 2 <= searchTo) ? colons + 2 : searchFrom;
            int idx = sourceText.indexOf(name, afterColons);
            if (idx >= afterColons && idx + name.length() <= searchTo) {
                return new Range(
                        offsetToPosition(lm, idx),
                        offsetToPosition(lm, idx + name.length())
                );
            }
        }
        return toRange(unit, node, positions, lm);
    }

    private static Element resolveMemberReferenceFallback(
            Trees trees,
            Elements elements,
            TreePath path,
            MemberReferenceTree mr
    ) {
        if (elements == null || mr.getQualifierExpression() == null) {
            return null;
        }
        TreePath qualifierPath = new TreePath(path, mr.getQualifierExpression());
        Element qEl = trees.getElement(qualifierPath);
        TypeElement owner = null;
        if (qEl instanceof TypeElement te) {
            owner = te;
        } else {
            TypeMirror qType = trees.getTypeMirror(qualifierPath);
            if (qType instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
                owner = te;
            }
        }
        if (owner == null) {
            return null;
        }
        if (mr.getMode() == MemberReferenceTree.ReferenceMode.NEW) {
            for (Element member : owner.getEnclosedElements()) {
                if (member.getKind() == ElementKind.CONSTRUCTOR) {
                    return member;
                }
            }
            return owner;
        }
        String targetName = mr.getName().toString();
        for (Element member : owner.getEnclosedElements()) {
            if (member.getKind() == ElementKind.METHOD && member.getSimpleName().toString().equals(targetName)) {
                return member;
            }
        }
        for (Element member : elements.getAllMembers(owner)) {
            if (member.getKind() == ElementKind.METHOD && member.getSimpleName().toString().equals(targetName)) {
                return member;
            }
        }
        return null;
    }

    private static int findMemberReferenceColonIndex(String beforeCursor) {
        int i = beforeCursor.length() - 1;
        while (i >= 0 && Character.isJavaIdentifierPart(beforeCursor.charAt(i))) {
            i--;
        }
        if (i >= 1 && beforeCursor.charAt(i) == ':' && beforeCursor.charAt(i - 1) == ':') {
            return i - 1;
        }
        return -1;
    }

    private List<CompletionItem> completeMethodReferences(
            URI normalizedUri,
            String source,
            int lineIdx,
            int colonIdx,
            String prefix
    ) {
        try {
            Path targetPath = Path.of(normalizedUri);
            WorkspaceContext workspace = workspaceIndex.findWorkspaceForFile(targetPath).orElse(null);
            try (ResolvedCompletionReceiver resolved = resolveCompletionReceiver(
                    normalizedUri, source, lineIdx, colonIdx, 2, prefix, workspace
            )) {
                if (resolved == null) {
                    return List.of();
                }
                AnalysisSession session = resolved.session();
                TreePath receiverPath = resolved.receiverPath();
                boolean isTypeQualifier = resolved.isTypeQualifier();
                TypeElement typeElement = resolved.typeElement();

                String lowerPrefix = prefix.toLowerCase(Locale.ROOT);
                Range replaceRange = new Range(
                        new Position(lineIdx, colonIdx + 2),
                        new Position(lineIdx, colonIdx + 2 + prefix.length())
                );
                List<CompletionItem> items = new ArrayList<>();
                Set<String> seen = new java.util.LinkedHashSet<>();

                if (isTypeQualifier && typeElement.getKind() == ElementKind.CLASS
                        && !typeElement.getModifiers().contains(Modifier.ABSTRACT)
                        && "new".startsWith(lowerPrefix)) {
                    CompletionItem newItem = new CompletionItem("new");
                    newItem.setKind(CompletionItemKind.Constructor);
                    newItem.setDetail(typeElement.getSimpleName().toString() + "::new");
                    newItem.setTextEdit(Either.forLeft(new TextEdit(replaceRange, "new")));
                    newItem.setSortText("0_new");
                    items.add(newItem);
                }

                boolean isThisQualifier = "this".equals(receiverPath.getLeaf().toString());
                TypeElement callSiteTopLevel = findTopLevelEnclosingType(session, receiverPath);
                List<Element> candidates = new ArrayList<>();
                if (isThisQualifier) {
                    candidates.addAll(typeElement.getEnclosedElements());
                }
                candidates.addAll(session.elements.getAllMembers(typeElement));
                for (Element member : candidates) {
                    if (member.getKind() != ElementKind.METHOD) {
                        continue;
                    }
                    if (!isThisQualifier && member.getModifiers().contains(Modifier.PRIVATE)
                            && !isSameTopLevelType(callSiteTopLevel, member)) {
                        continue;
                    }
                    String mName = member.getSimpleName().toString();
                    int score = CamelCaseMatcher.matchScore(mName, prefix);
                    if (score < 0) {
                        continue;
                    }
                    ExecutableElement exec = (ExecutableElement) member;
                    String dedupKey = mName + "(" + exec.getParameters().size() + ")";
                    if (!seen.add(dedupKey)) {
                        continue;
                    }
                    CompletionItem item = new CompletionItem(mName);
                    item.setKind(CompletionItemKind.Method);
                    item.setDetail(exec.getReturnType() + " " + mName + "(" + exec.getParameters().size() + ")");
                    item.setTextEdit(Either.forLeft(new TextEdit(replaceRange, mName)));
                    item.setFilterText(mName);
                    int originTier = memberOriginTier(member, typeElement);
                    int rankScore = combineMemberRankScore(score, originTier, prefix.isEmpty(), mName.length());
                    item.setSortText(String.format("1_%06d_%s", rankScore, mName));
                    items.add(item);
                }
                return items;
            }
        } catch (Exception e) {
            System.err.println("[kb-java-server] completeMethodReferences failed: " + e.getMessage());
            return List.of();
        }
    }

    static Range findDeclNameRangePublic(
            CompilationUnitTree unit,
            Tree node,
            SourcePositions positions,
            LineMap lm,
            String sourceText,
            String name
    ) {
        return findDeclNameRange(unit, node, positions, lm, sourceText, name);
    }

    record AnalysisSession(
            StandardJavaFileManager fileManager,
            DiagnosticCollector<JavaFileObject> diagnostics,
            Iterable<? extends CompilationUnitTree> units,
            Trees trees,
            Elements elements,
            Types types,
            Map<String, VirtualJavaStub> kotlinStubs,
            boolean parseErrorsPresent,
            boolean annotationProcessingFallback,
            java.util.concurrent.locks.ReentrantLock accessLock
    ) implements AutoCloseable {
        AnalysisSession(
                StandardJavaFileManager fileManager,
                DiagnosticCollector<JavaFileObject> diagnostics,
                Iterable<? extends CompilationUnitTree> units,
                Trees trees,
                Elements elements,
                Types types,
                Map<String, VirtualJavaStub> kotlinStubs,
                boolean parseErrorsPresent,
                boolean annotationProcessingFallback
        ) {
            this(
                    fileManager, diagnostics, units, trees, elements, types,
                    kotlinStubs, parseErrorsPresent, annotationProcessingFallback,
                    new java.util.concurrent.locks.ReentrantLock()
            );
        }

        AnalysisSession(
                StandardJavaFileManager fileManager,
                DiagnosticCollector<JavaFileObject> diagnostics,
                Iterable<? extends CompilationUnitTree> units,
                Trees trees,
                Elements elements,
                Types types
        ) {
            this(fileManager, diagnostics, units, trees, elements, types, Map.of(), false, false);
        }

        AnalysisSession acquire() {
            accessLock.lock();
            return this;
        }

        SourcePositions positions() {
            return trees.getSourcePositions();
        }

        @Override
        public void close() {
            // FileManager is cached per workspace for millisecond response; release per-session lock
            // so concurrent LSP requests never race on javac's non-thread-safe ClassFinder/Attr/Scope.
            if (accessLock.isHeldByCurrentThread()) {
                accessLock.unlock();
            }
        }
    }
}
