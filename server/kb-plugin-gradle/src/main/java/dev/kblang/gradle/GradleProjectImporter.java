package dev.kblang.gradle;

import com.google.gson.Gson;
import dev.kblang.api.BuildDiagnosticInfo;
import dev.kblang.api.BuildTaskInfo;
import dev.kblang.api.DependencyInfo;
import dev.kblang.api.KotlinDslScriptInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.ProjectImporter;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.cache.WorkspaceSnapshotCache;
import dev.kblang.api.rpc.ImportProjectParams;
import org.gradle.tooling.BuildActionExecuter;
import org.gradle.tooling.GradleConnector;
import org.gradle.tooling.ModelBuilder;
import org.gradle.tooling.ProjectConnection;
import org.gradle.tooling.model.GradleTask;
import org.gradle.tooling.model.idea.IdeaContentRoot;
import org.gradle.tooling.model.idea.IdeaDependency;
import org.gradle.tooling.model.idea.IdeaModule;
import org.gradle.tooling.model.idea.IdeaProject;
import org.gradle.tooling.model.idea.IdeaSingleEntryLibraryDependency;
import org.gradle.tooling.model.idea.IdeaSourceDirectory;
import org.gradle.tooling.model.kotlin.dsl.KotlinDslScriptModel;
import org.gradle.tooling.model.kotlin.dsl.KotlinDslScriptsModel;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Imports Gradle JVM and Android modules from authoritative Tooling API models.
 */
public class GradleProjectImporter implements ProjectImporter {
    private static final String INIT_SCRIPT_RESOURCE = "/init/kb-init.gradle";
    private static final String DIAGNOSTIC_OUTPUT = "UNRESOLVED_OUTPUT_DIR";
    private static final String DIAGNOSTIC_DEPENDENCY = "UNRESOLVED_DEPENDENCY";
    private static final String DIAGNOSTIC_SCOPE = "UNRESOLVED_DEPENDENCY_SCOPE";

    @Override
    public String getBuildTool() {
        return "gradle";
    }

    @Override
    public boolean supports(Path rootDir) {
        return rootDir != null
                && Files.isDirectory(rootDir)
                && (Files.exists(rootDir.resolve("build.gradle"))
                || Files.exists(rootDir.resolve("build.gradle.kts"))
                || Files.exists(rootDir.resolve("settings.gradle"))
                || Files.exists(rootDir.resolve("settings.gradle.kts")));
    }

    @Override
    public WorkspaceContext importProject(Path rootDir) {
        return importProject(rootDir, new ImportProjectParams(rootDir.toString()));
    }

    @Override
    public WorkspaceContext importProject(Path rootDir, ImportProjectParams params) {
        long startMs = System.currentTimeMillis();
        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        logImportConfiguration(normalizedRoot, params);

        Optional<WorkspaceContext> cached = WorkspaceSnapshotCache.tryLoad(
                getBuildTool(), normalizedRoot, params
        );
        if (cached.isPresent() && isCachedContextUsable(cached.get())) {
            WorkspaceContext context = cached.get();
            context.setImportDurationMs(System.currentTimeMillis() - startMs);
            System.err.println("[kb-gradle-server] Snapshot cache hit for " + normalizedRoot
                    + " in " + context.getImportDurationMs() + "ms");
            return context;
        }
        if (cached.isPresent()) {
            System.err.println("[kb-gradle-server] Snapshot cache is stale; reloading Gradle model");
        }

        WorkspaceContext context = new WorkspaceContext(
                normalizedRoot.toString(), normalizedRoot.toString(), getBuildTool()
        );
        GradleConnector connector = GradleConnector.newConnector()
                .forProjectDirectory(normalizedRoot.toFile());
        if (params != null && params.getGradleHome() != null && !params.getGradleHome().isBlank()) {
            Path gradleHome = Path.of(params.getGradleHome().trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(gradleHome)) {
                connector.useInstallation(gradleHome.toFile());
            }
        }
        if (params != null && params.getGradleUserHome() != null
                && !params.getGradleUserHome().isBlank()) {
            connector.useGradleUserHomeDir(Path.of(params.getGradleUserHome().trim())
                    .toAbsolutePath().normalize().toFile());
        }

        try (ProjectConnection connection = connector.connect()) {
            try {
                KbImportBuildAction.Result result = runBuildAction(
                        connection, normalizedRoot, params
                );
                if (result.configurationErrors != null && !result.configurationErrors.isEmpty()) {
                    throw new RuntimeException(result.configurationErrors.get(0));
                }
                mapAuthoritativeResult(context, result, params);
                context.getScriptClasspath().addAll(result.scriptClasspath);
            } catch (Exception actionError) {
                System.err.println("[kb-gradle-server] Authoritative BuildAction failed: "
                        + actionError.getMessage());
                try {
                    importIdeaFallback(connection, context, params);
                } catch (Exception fallbackError) {
                    System.err.println("[kb-gradle-server] Idea fallback failed: "
                            + fallbackError.getMessage());
                    actionError.addSuppressed(fallbackError);
                    throw actionError;
                }
            }
            fetchKotlinDslScripts(connection, normalizedRoot, params, context);
        } catch (Exception importError) {
            String summary = extractRootCauseSummary(importError);
            Optional<WorkspaceContext> lastKnownGood = WorkspaceSnapshotCache.tryLoadLastKnownGood(
                    getBuildTool(), normalizedRoot
            );
            if (lastKnownGood.isPresent()) {
                WorkspaceContext fallback = lastKnownGood.get();
                fallback.setFromCache(true);
                fallback.setStale(true);
                fallback.setSyncError(summary);
                fallback.setImportDurationMs(System.currentTimeMillis() - startMs);
                System.err.println("[kb-gradle-server] Sync failed for " + normalizedRoot
                        + " (" + summary + "); falling back to last-known-good snapshot ("
                        + fallback.getModules().size() + " module(s))");
                return fallback;
            }
            if (importError instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Gradle import failed: " + summary, importError);
        }

        context.getScriptClasspath().addAll(discoverGradleScriptClasspath(normalizedRoot, params));
        context.setStale(false);
        context.setSyncError(null);
        context.setLastSyncedAtEpochMs(System.currentTimeMillis());
        context.setImportDurationMs(System.currentTimeMillis() - startMs);
        WorkspaceSnapshotCache.save(getBuildTool(), normalizedRoot, params, context);
        System.err.println("[kb-gradle-server] Import complete: " + context.getModules().size()
                + " module(s), scriptClasspath=" + context.getScriptClasspath().size()
                + ", ktsModels=" + context.getKotlinDslScripts().size()
                + ", " + context.getImportDurationMs() + "ms");
        return context;
    }

    static String extractRootCauseSummary(Throwable error) {
        if (error == null) {
            return "Unknown Gradle sync error";
        }
        String best = null;
        Throwable cur = error;
        int depth = 0;
        while (cur != null && depth < 16) {
            String msg = cur.getMessage();
            if (msg != null && !msg.isBlank()) {
                String cleaned = msg.replace('\r', '\n').trim();
                if (cleaned.contains(".gradle") || cleaned.contains("ScriptCompilation") || cleaned.contains("line ")) {
                    best = firstRelevantLines(cleaned);
                } else if (best == null) {
                    best = firstRelevantLines(cleaned);
                } else {
                    // Prefer deeper non-wrapper cause messages when no script-specific error was found yet
                    if (!best.contains(".gradle")) {
                        best = firstRelevantLines(cleaned);
                    }
                }
            }
            cur = cur.getCause();
            depth++;
        }
        if (best == null || best.isBlank()) {
            best = error.getClass().getSimpleName();
        }
        return best.length() > 300 ? best.substring(0, 297) + "..." : best;
    }

    private static String firstRelevantLines(String text) {
        String[] lines = text.split("\n");
        StringBuilder sb = new StringBuilder();
        int added = 0;
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" | ");
            sb.append(t);
            if (++added >= 2) break;
        }
        return sb.toString();
    }

    private static boolean isCachedContextUsable(WorkspaceContext context) {
        for (ModuleInfo module : context.getModules()) {
            for (String sourceRoot : module.getSourceRoots()) {
                if (!Files.isDirectory(Path.of(sourceRoot))) {
                    return false;
                }
            }
            if (!module.getSourceRoots().isEmpty()
                    && !module.getClassesDirs().isEmpty()
                    && module.getClassesDirs().stream()
                    .map(Path::of)
                    .noneMatch(Files::exists)) {
                return false;
            }
            for (String entry : module.getClasspath()) {
                if (entry.endsWith(".jar") && !Files.isRegularFile(Path.of(entry))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static KbImportBuildAction.Result runBuildAction(
            ProjectConnection connection,
            Path rootDir,
            ImportProjectParams params
    ) throws Exception {
        Path initScript = materializeInitScript();
        BuildActionExecuter<KbImportBuildAction.Result> executer =
                connection.action(new KbImportBuildAction(Map.of()));
        List<String> arguments = new ArrayList<>(List.of(
                "--init-script", initScript.toString(),
                "--no-configuration-cache",
                "--console=plain"
        ));
        boolean offline = params != null
                ? params.isOffline() || !params.isForceRefresh()
                : true;
        if (offline) {
            arguments.add("--offline");
        }
        executer.withArguments(arguments);
        executer.setStandardOutput(System.err);
        executer.setStandardError(System.err);
        executer.setColorOutput(false);
        executer.addProgressListener((org.gradle.tooling.ProgressListener) progress -> {
            if (progress.getDescription() != null && !progress.getDescription().isBlank()) {
                System.err.println("[kb-gradle-server] Gradle progress: "
                        + progress.getDescription());
            }
        });
        if (params != null && params.getJavaHome() != null && !params.getJavaHome().isBlank()) {
            Path javaHome = Path.of(params.getJavaHome().trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(javaHome)) {
                executer.setJavaHome(javaHome.toFile());
            }
        }
        if (params != null && params.getVmOptions() != null && !params.getVmOptions().isBlank()) {
            List<String> jvmArgs = new ArrayList<>();
            for (String arg : params.getVmOptions().trim().split("\\s+")) {
                if (!arg.isBlank()) {
                    jvmArgs.add(arg);
                }
            }
            if (!jvmArgs.isEmpty()) {
                executer.setJvmArguments(jvmArgs);
            }
        }
        System.err.println("[kb-gradle-server] Querying authoritative Gradle model"
                + (offline ? " (offline)" : "") + " under " + rootDir);
        return executer.run();
    }

    private static void fetchKotlinDslScripts(
            ProjectConnection connection,
            Path rootDir,
            ImportProjectParams params,
            WorkspaceContext context
    ) {
        if (!hasKotlinDslScripts(rootDir)) {
            return;
        }
        try {
            ModelBuilder<KotlinDslScriptsModel> builder = connection.model(KotlinDslScriptsModel.class);
            builder.forTasks("prepareKotlinBuildScriptModel");
            List<String> args = new ArrayList<>(List.of(
                    "--no-configuration-cache",
                    "--console=plain"
            ));
            boolean offline = params != null && (params.isOffline() || !params.isForceRefresh());
            if (offline) {
                args.add("--offline");
            }
            builder.withArguments(args);
            builder.setStandardOutput(System.err);
            builder.setStandardError(System.err);
            builder.setColorOutput(false);

            if (params != null && params.getJavaHome() != null && !params.getJavaHome().isBlank()) {
                Path javaHome = Path.of(params.getJavaHome().trim()).toAbsolutePath().normalize();
                if (Files.isDirectory(javaHome)) {
                    builder.setJavaHome(javaHome.toFile());
                }
            }
            List<String> jvmArgs = new ArrayList<>();
            jvmArgs.add("-Dorg.gradle.kotlin.dsl.provider.mode=classpath");
            if (params != null && params.getVmOptions() != null && !params.getVmOptions().isBlank()) {
                for (String arg : params.getVmOptions().trim().split("\\s+")) {
                    if (!arg.isBlank() && !arg.startsWith("-Dorg.gradle.kotlin.dsl.provider.mode=")) {
                        jvmArgs.add(arg);
                    }
                }
            }
            builder.setJvmArguments(jvmArgs);

            KotlinDslScriptsModel model = builder.get();
            if (model == null || model.getScriptModels() == null) {
                return;
            }
            Set<String> mergedClasspath = new LinkedHashSet<>(context.getScriptClasspath());
            for (Map.Entry<File, KotlinDslScriptModel> entry : model.getScriptModels().entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                String scriptPath = entry.getKey().toPath().toAbsolutePath().normalize().toString();
                KotlinDslScriptModel raw = entry.getValue();
                KotlinDslScriptInfo info = new KotlinDslScriptInfo(scriptPath);
                if (raw.getClassPath() != null) {
                    for (File cpFile : raw.getClassPath()) {
                        if (cpFile != null && cpFile.exists()) {
                            String abs = cpFile.toPath().toAbsolutePath().normalize().toString();
                            info.getClassPath().add(abs);
                            mergedClasspath.add(abs);
                        }
                    }
                }
                if (raw.getSourcePath() != null) {
                    for (File srcFile : raw.getSourcePath()) {
                        if (srcFile != null && srcFile.exists()) {
                            info.getSourcePath().add(srcFile.toPath().toAbsolutePath().normalize().toString());
                        }
                    }
                }
                if (raw.getImplicitImports() != null) {
                    info.getImplicitImports().addAll(raw.getImplicitImports());
                }
                if (raw.getExceptions() != null) {
                    info.getExceptions().addAll(raw.getExceptions());
                }
                context.getKotlinDslScripts().put(scriptPath, info);
            }
            context.setScriptClasspath(new ArrayList<>(mergedClasspath));
            System.err.println("[kb-gradle-server] Loaded KotlinDslScriptsModel for "
                    + context.getKotlinDslScripts().size() + " script(s)");
        } catch (Exception e) {
            System.err.println("[kb-gradle-server] KotlinDslScriptsModel unavailable (falling back to generic script classpath): "
                    + e.getMessage());
        }
    }

    private static boolean hasKotlinDslScripts(Path rootDir) {
        try (var stream = Files.walk(rootDir, 4)) {
            return stream.filter(Files::isRegularFile)
                    .anyMatch(p -> p.getFileName().toString().endsWith(".gradle.kts"));
        } catch (Exception e) {
            return false;
        }
    }

    private static Path materializeInitScript() throws Exception {
        try (InputStream input = GradleProjectImporter.class.getResourceAsStream(
                INIT_SCRIPT_RESOURCE
        )) {
            if (input == null) {
                throw new IllegalStateException("Missing " + INIT_SCRIPT_RESOURCE);
            }
            byte[] bytes = input.readAllBytes();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hash = new StringBuilder();
            for (byte value : digest) {
                hash.append(String.format("%02x", value));
            }
            Path output = Path.of(
                    System.getProperty("java.io.tmpdir"),
                    "kb-gradle-init-" + hash.substring(0, 20) + ".gradle"
            );
            if (!Files.isRegularFile(output)) {
                Files.write(output, bytes);
            }
            return output;
        }
    }

    private static void mapAuthoritativeResult(
            WorkspaceContext context,
            KbImportBuildAction.Result result,
            ImportProjectParams params
    ) {
        if (result.idea != null && result.idea.targetJavaVersion != null) {
            context.setTargetJavaVersion(result.idea.targetJavaVersion);
        }
        result.androidByPath.entrySet().stream()
                .filter(entry -> entry.getValue().javaTargetVersion != null
                        && !entry.getValue().javaTargetVersion.isBlank())
                .sorted((left, right) -> {
                    if (":app".equals(left.getKey())) {
                        return -1;
                    }
                    if (":app".equals(right.getKey())) {
                        return 1;
                    }
                    return left.getKey().compareTo(right.getKey());
                })
                .findFirst()
                .ifPresent(entry -> context.setTargetJavaVersion(
                        entry.getValue().javaTargetVersion
                ));
        Map<String, ModuleInfo> modulesByProjectPath = new LinkedHashMap<>();
        Map<String, KbProjectJsonData> jvmDataByPath = new LinkedHashMap<>();
        Path gradleUserHome = resolveGradleUserHome(params);
        Path mavenRepository = Path.of(System.getProperty("user.home"), ".m2", "repository");
        LocalSourcesLocator sourcesLocator = new LocalSourcesLocator(
                gradleUserHome, mavenRepository
        );

        for (KbImportBuildAction.ProjectRaw project : result.projects.values()) {
            ModuleInfo module;
            KbImportBuildAction.AndroidRaw android = result.androidByPath.get(project.path);
            if (android != null) {
                module = buildAndroidModule(
                        project, android, result.projects, sourcesLocator
                );
            } else {
                String json = result.jvmJsonByPath.get(project.path);
                if (json != null) {
                    KbProjectJsonData data = new Gson().fromJson(json, KbProjectJsonData.class);
                    jvmDataByPath.put(project.path, data);
                    module = buildJvmModule(project, data, result.idea, sourcesLocator);
                } else {
                    module = buildEmptyModule(project);
                }
            }
            modulesByProjectPath.put(project.path, module);
            context.getModules().add(module);
        }

        linkProjectDependencies(modulesByProjectPath, jvmDataByPath, result.androidByPath);
    }

    private static ModuleInfo buildJvmModule(
            KbImportBuildAction.ProjectRaw project,
            KbProjectJsonData data,
            KbImportBuildAction.IdeaSnapshot idea,
            LocalSourcesLocator sourcesLocator
    ) {
        ModuleInfo module = new ModuleInfo(project.name, project.projectDir);
        addTasks(module, project);
        Set<String> sourceRoots = new LinkedHashSet<>();
        Set<String> testSourceRoots = new LinkedHashSet<>();
        Set<String> resourceRoots = new LinkedHashSet<>();
        Set<String> classesDirs = new LinkedHashSet<>();
        Set<String> testClassesDirs = new LinkedHashSet<>();
        Set<String> mainClassesDirs = new LinkedHashSet<>();
        Set<String> sourceJars = new LinkedHashSet<>();

        for (SourceSetData sourceSet : data.sourceSets) {
            boolean test = !"main".equals(sourceSet.name)
                    && sourceSet.name.toLowerCase(Locale.ROOT).contains("test");
            (test ? testSourceRoots : sourceRoots).addAll(sourceSet.sourceDirs);
            resourceRoots.addAll(sourceSet.resourceSrcDirs);
            (test ? testClassesDirs : classesDirs).addAll(sourceSet.classesDirs);
            if ("main".equals(sourceSet.name)) {
                mainClassesDirs.addAll(sourceSet.classesDirs);
                if (sourceSet.resourcesDir != null) {
                    module.setResourcesDir(sourceSet.resourcesDir);
                }
            }
        }
        module.getSourceRoots().addAll(sourceRoots);
        module.getTestSourceRoots().addAll(testSourceRoots);
        module.getResourceRoots().addAll(resourceRoots);
        module.getClassesDirs().addAll(classesDirs);
        module.getTestClassesDirs().addAll(testClassesDirs);
        Set<String> languages = new LinkedHashSet<>();
        Set<String> languageRoots = new LinkedHashSet<>(sourceRoots);
        languageRoots.addAll(testSourceRoots);
        for (String root : languageRoots) {
            String normalized = root.replace('\\', '/').toLowerCase(Locale.ROOT);
            if (containsSourceDir(normalized, "kotlin")) {
                languages.add("kotlin");
            } else if (containsSourceDir(normalized, "java")) {
                languages.add("java");
            }
        }
        module.getLanguages().addAll(languages.isEmpty() ? List.of("java") : languages);

        KbImportBuildAction.IdeaModuleRaw ideaModule = idea != null
                ? idea.modulesByProjectDir.get(project.projectDir)
                : null;
        for (ConfigurationData configuration : data.configurations) {
            addJvmConfiguration(
                    module, configuration, project.path, ideaModule, sourcesLocator
            );
        }
        module.getSourceJars().addAll(sourceJars);
        if (data.groovyDsl != null) {
            module.setGroovyDsl(data.groovyDsl);
        }
        if (!sourceRoots.isEmpty() && mainClassesDirs.isEmpty()) {
            module.getDiagnostics().add(diagnostic(
                    DIAGNOSTIC_OUTPUT,
                    "Output classes directories are unresolved for module " + project.name
            ));
        }
        return module;
    }

    private static void addJvmConfiguration(
            ModuleInfo module,
            ConfigurationData configuration,
            String projectPath,
            KbImportBuildAction.IdeaModuleRaw ideaModule,
            LocalSourcesLocator sourcesLocator
    ) {
        List<String> classpath = classpathTarget(
                module, configuration.sourceSet, configuration.role
        );
        Set<String> directKeys = new LinkedHashSet<>();
        for (ConfigurationEntry direct : configuration.direct) {
            directKeys.add((direct.group == null ? "" : direct.group) + ":"
                    + (direct.name == null ? "" : direct.name));
        }
        for (ConfigurationEntry entry : configuration.entries) {
            String key = (entry.group == null ? "" : entry.group) + ":"
                    + (entry.name == null ? "" : entry.name);
            if (entry.file != null && !entry.file.isBlank() && classpath != null) {
                classpath.add(entry.file);
            }
            String source = null;
            if (entry.file != null && ideaModule != null) {
                source = ideaModule.dependencySources.get(entry.file);
            }
            if (source == null && "MODULE".equals(entry.kind)) {
                source = sourcesLocator.find(entry.group, entry.name, entry.version)
                        .orElse(null);
                if (source != null) {
                    module.getSourceJars().add(source);
                }
            }
            DependencyInfo dependency = new DependencyInfo(
                    "PROJECT".equals(entry.kind) ? "project" : entry.group,
                    "PROJECT".equals(entry.kind)
                            ? projectDisplayName(entry.projectPath)
                            : entry.name,
                    entry.version,
                    configuration.role,
                    entry.file,
                    source
            );
            dependency.setConfigurationName(configuration.name);
            dependency.setType("PROJECT".equals(entry.kind)
                    ? "project"
                    : fileExtension(entry.file));
            dependency.setDirect(directKeys.contains(key));
            dependency.setDepth(dependency.isDirect() ? 0 : 1);
            module.getDependencies().add(dependency);
        }
        if (!configuration.resolved) {
            String reason = configuration.error != null
                    ? configuration.error
                    : configuration.unresolved.stream()
                    .map(entry -> entry.requested + ": " + entry.reason)
                    .reduce((left, right) -> left + "; " + right)
                    .orElse("configuration did not resolve");
            module.getDiagnostics().add(diagnostic(DIAGNOSTIC_DEPENDENCY, reason));
        }
        for (UnresolvedEntry unresolved : configuration.unresolved) {
            module.getDiagnostics().add(diagnostic(
                    DIAGNOSTIC_DEPENDENCY,
                    unresolved.requested + ": " + unresolved.reason
            ));
        }
    }

    private static ModuleInfo buildAndroidModule(
            KbImportBuildAction.ProjectRaw project,
            KbImportBuildAction.AndroidRaw android,
            Map<String, KbImportBuildAction.ProjectRaw> projectsByPath,
            LocalSourcesLocator sourcesLocator
    ) {
        ModuleInfo module = new ModuleInfo(project.name, project.projectDir);
        module.setPackaging("android");
        module.setActiveVariant(android.activeVariant);
        module.getAvailableVariants().addAll(android.availableVariants);
        addAllUnique(module.getSourceRoots(), android.mainSourceDirs);
        addAllUnique(module.getResourceRoots(), android.mainResourceDirs);
        addAllUnique(module.getTestSourceRoots(), android.testSourceDirs);
        addAllUnique(module.getResourceRoots(), android.testResourceDirs);
        addAllUnique(module.getClassesDirs(), android.classesDirs);
        addAllUnique(module.getTestClassesDirs(), android.testClassesDirs);
        addAllUnique(module.getResourceRoots(), android.testOutputResourceDirs);
        addAllUnique(module.getGeneratedSourceRoots(), android.generatedSourceDirs);
        addAllUnique(module.getTestGeneratedSourceRoots(), android.testGeneratedSourceDirs);
        Set<String> androidLanguages = new LinkedHashSet<>();
        for (String source : android.mainSourceDirs) {
            String normalized = source.replace('\\', '/').toLowerCase(Locale.ROOT);
            if (containsSourceDir(normalized, "kotlin")) {
                androidLanguages.add("kotlin");
            } else if (containsSourceDir(normalized, "java")) {
                androidLanguages.add("java");
            }
        }
        module.getLanguages().addAll(
                androidLanguages.isEmpty() ? List.of("java") : androidLanguages
        );
        if (!android.resourceDirs.isEmpty()) {
            module.setResourcesDir(android.resourceDirs.get(0));
        }
        addAllUnique(module.getClasspath(), android.bootClasspath);
        addAllUnique(module.getClasspath(), android.generatedClasspath);
        addTasks(module, project);

        for (KbImportBuildAction.AndroidDependencyRaw raw : android.dependencies) {
            if (raw.unresolvedReason != null && !raw.unresolvedReason.isBlank()) {
                module.getDiagnostics().add(diagnostic(
                        DIAGNOSTIC_DEPENDENCY,
                        (raw.name != null ? raw.name : "dependency") + ": " + raw.unresolvedReason
                ));
                continue;
            }
            if ("PROJECT".equals(raw.kind) && project.path.equals(raw.projectPath)) {
                continue;
            }
            List<String> compileFiles = raw.compileFiles;
            List<String> runtimeFiles = raw.runtimeFiles;
            boolean hasCompileMain = hasMainConfiguration(raw.compileConfigurations);
            boolean hasCompileTest = hasTestConfiguration(raw.compileConfigurations);
            boolean hasRuntimeMain = hasMainConfiguration(raw.runtimeConfigurations);
            boolean hasRuntimeTest = hasTestConfiguration(raw.runtimeConfigurations);
            if (hasCompileMain) {
                addAllUnique(module.getClasspath(), compileFiles);
            }
            if (hasCompileTest) {
                addAllUnique(module.getTestClasspath(), compileFiles);
            }
            if (hasRuntimeMain) {
                addAllUnique(module.getRuntimeClasspath(), runtimeFiles);
            }
            if (hasRuntimeTest) {
                addAllUnique(module.getTestRuntimeClasspath(), runtimeFiles);
            }
            String source = raw.sourceJar;
            if (source == null && raw.groupId != null) {
                source = sourcesLocator.find(raw.groupId, raw.artifactId, raw.version)
                        .orElse(null);
            }
            if (source != null) {
                module.getSourceJars().add(source);
            }
            String dependencyFile = !compileFiles.isEmpty()
                    ? compileFiles.get(0)
                    : runtimeFiles.isEmpty() ? null : runtimeFiles.get(0);
            addAllUnique(module.getSourceJars(), raw.sourceJars);
            KbImportBuildAction.ProjectRaw projectDependency =
                    "PROJECT".equals(raw.kind)
                            ? projectsByPath.get(raw.projectPath)
                            : null;
            DependencyInfo dependency = new DependencyInfo(
                    "PROJECT".equals(raw.kind) ? "project" : raw.groupId,
                    "PROJECT".equals(raw.kind) && projectDependency != null
                            ? projectDependency.name
                            : raw.artifactId,
                    raw.version,
                    hasCompileMain ? "COMPILE"
                            : hasRuntimeMain ? "RUNTIME"
                            : hasCompileTest ? "TEST_COMPILE" : "TEST_RUNTIME",
                    dependencyFile,
                    source
            );
            dependency.setConfigurationName(firstOrNull(
                    raw.compileConfigurations, raw.runtimeConfigurations
            ));
            dependency.setType("PROJECT".equals(raw.kind)
                    ? "project"
                    : "ANDROID_LIBRARY".equals(raw.kind) ? "aar" : "jar");
            dependency.setDirect(raw.direct);
            dependency.setDepth(raw.depth == Integer.MAX_VALUE ? 1 : raw.depth);
            module.getDependencies().add(dependency);
        }
        if (!android.mainSourceDirs.isEmpty() && android.classesDirs.isEmpty()) {
            module.getDiagnostics().add(diagnostic(
                    DIAGNOSTIC_OUTPUT,
                    "Android variant " + android.activeVariant
                            + " classes folders are unresolved"
            ));
        }
        return module;
    }

    private static ModuleInfo buildEmptyModule(KbImportBuildAction.ProjectRaw project) {
        ModuleInfo module = new ModuleInfo(project.name, project.projectDir);
        addTasks(module, project);
        return module;
    }

    private static void addTasks(
            ModuleInfo module,
            KbImportBuildAction.ProjectRaw project
    ) {
        for (KbImportBuildAction.TaskRaw task : project.tasks) {
            module.getTasks().add(new BuildTaskInfo(
                    task.name,
                    task.path,
                    task.group != null && !task.group.isBlank() ? task.group : "other",
                    task.description
            ));
        }
    }

    private static List<String> classpathTarget(
            ModuleInfo module,
            String sourceSet,
            String role
    ) {
        boolean test = sourceSet != null
                && !"main".equals(sourceSet)
                && sourceSet.toLowerCase(Locale.ROOT).contains("test");
        if ("COMPILE".equals(role)) {
            return test ? module.getTestClasspath() : module.getClasspath();
        }
        if ("RUNTIME".equals(role)) {
            return test ? module.getTestRuntimeClasspath() : module.getRuntimeClasspath();
        }
        if ("ANNOTATION_PROCESSOR".equals(role)) {
            return module.getAnnotationProcessorPath();
        }
        return null;
    }

    private static void linkProjectDependencies(
            Map<String, ModuleInfo> modulesByPath,
            Map<String, KbProjectJsonData> jvmDataByPath,
            Map<String, KbImportBuildAction.AndroidRaw> androidByPath
    ) {
        for (Map.Entry<String, KbProjectJsonData> entry : jvmDataByPath.entrySet()) {
            ModuleInfo module = modulesByPath.get(entry.getKey());
            if (module == null) {
                continue;
            }
            for (ConfigurationData configuration : entry.getValue().configurations) {
                List<String> target = classpathTarget(
                        module, configuration.sourceSet, configuration.role
                );
                if (target == null) {
                    continue;
                }
                for (ConfigurationEntry dependency : configuration.entries) {
                    if (!"PROJECT".equals(dependency.kind)) {
                        continue;
                    }
                    ModuleInfo dependencyModule = modulesByPath.get(dependency.projectPath);
                    if (dependencyModule != null) {
                        target.addAll(dependencyModule.getClassesDirs());
                        if (dependencyModule.getResourcesDir() != null) {
                            target.add(dependencyModule.getResourcesDir());
                        }
                    }
                }
            }
        }
        for (Map.Entry<String, KbImportBuildAction.AndroidRaw> entry : androidByPath.entrySet()) {
            ModuleInfo module = modulesByPath.get(entry.getKey());
            if (module == null) {
                continue;
            }
            for (KbImportBuildAction.AndroidDependencyRaw dependency : entry.getValue().dependencies) {
                if (!"PROJECT".equals(dependency.kind)) {
                    continue;
                }
                ModuleInfo dependencyModule = modulesByPath.get(dependency.projectPath);
                if (dependencyModule == null) {
                    continue;
                }
                if (!dependency.compileConfigurations.isEmpty()) {
                    if (hasMainConfiguration(dependency.compileConfigurations)) {
                        module.getClasspath().addAll(dependencyModule.getClassesDirs());
                        if (dependencyModule.getResourcesDir() != null) {
                            module.getClasspath().add(dependencyModule.getResourcesDir());
                        }
                    }
                    if (hasTestConfiguration(dependency.compileConfigurations)) {
                        module.getTestClasspath().addAll(dependencyModule.getClassesDirs());
                        module.getTestClasspath().addAll(dependencyModule.getTestClassesDirs());
                        if (dependencyModule.getResourcesDir() != null) {
                            module.getTestClasspath().add(dependencyModule.getResourcesDir());
                        }
                    }
                }
                if (!dependency.runtimeConfigurations.isEmpty()) {
                    if (hasMainConfiguration(dependency.runtimeConfigurations)) {
                        module.getRuntimeClasspath().addAll(dependencyModule.getClassesDirs());
                        if (dependencyModule.getResourcesDir() != null) {
                            module.getRuntimeClasspath().add(dependencyModule.getResourcesDir());
                        }
                    }
                    if (hasTestConfiguration(dependency.runtimeConfigurations)) {
                        module.getTestRuntimeClasspath().addAll(dependencyModule.getClassesDirs());
                        module.getTestRuntimeClasspath().addAll(dependencyModule.getTestClassesDirs());
                        if (dependencyModule.getResourcesDir() != null) {
                            module.getTestRuntimeClasspath().add(dependencyModule.getResourcesDir());
                        }
                    }
                }
            }
        }
    }

    private static String firstOrNull(Collection<String> first, Collection<String> second) {
        if (first != null && !first.isEmpty()) {
            return first.iterator().next();
        }
        if (second != null && !second.isEmpty()) {
            return second.iterator().next();
        }
        return null;
    }

    private static boolean hasMainConfiguration(Collection<String> configurations) {
        return configurations != null && configurations.stream().anyMatch(
                configuration -> !isTestConfiguration(configuration)
        );
    }

    private static boolean hasTestConfiguration(Collection<String> configurations) {
        return configurations != null && configurations.stream().anyMatch(
                GradleProjectImporter::isTestConfiguration
        );
    }

    private static boolean isTestConfiguration(String configuration) {
        if (configuration == null) {
            return false;
        }
        String normalized = configuration.toLowerCase(Locale.ROOT);
        return normalized.startsWith("test")
                || normalized.startsWith("unittest")
                || normalized.startsWith("androidtest");
    }

    private static String projectDisplayName(String projectPath) {
        if (projectPath == null || projectPath.isBlank() || ":".equals(projectPath)) {
            return "root";
        }
        int separator = projectPath.lastIndexOf(':');
        return separator >= 0 ? projectPath.substring(separator + 1) : projectPath;
    }

    private static boolean containsSourceDir(String normalizedPath, String directoryName) {
        return normalizedPath.contains("/" + directoryName + "/")
                || normalizedPath.endsWith("/" + directoryName);
    }

    private static String fileExtension(String file) {
        if (file == null) {
            return "jar";
        }
        int dot = file.lastIndexOf('.');
        return dot >= 0 ? file.substring(dot + 1) : "jar";
    }

    private static BuildDiagnosticInfo diagnostic(String code, String message) {
        return new BuildDiagnosticInfo(code, "WARNING", message);
    }

    private static void addAllUnique(List<String> target, Collection<String> values) {
        if (values == null) {
            return;
        }
        Set<String> existing = new LinkedHashSet<>(target);
        existing.addAll(values);
        target.clear();
        target.addAll(existing);
    }

    private static void importIdeaFallback(
            ProjectConnection connection,
            WorkspaceContext context,
            ImportProjectParams params
    ) throws Exception {
        ModelBuilder<IdeaProject> builder = connection.model(IdeaProject.class);
        builder.setStandardOutput(System.err);
        builder.setStandardError(System.err);
        if (params != null && params.getJavaHome() != null && !params.getJavaHome().isBlank()) {
            builder.setJavaHome(Path.of(params.getJavaHome().trim()).toFile());
        }
        if (params != null && params.isOffline()) {
            builder.withArguments("--offline");
        }
        IdeaProject project = builder.get();
        if (project.getJavaLanguageSettings() != null
                && project.getJavaLanguageSettings().getTargetBytecodeVersion() != null) {
            context.setTargetJavaVersion(
                    project.getJavaLanguageSettings().getTargetBytecodeVersion().toString()
            );
        }
        for (IdeaModule module : project.getModules()) {
            context.getModules().add(convertIdeaModule(module, Path.of(context.getProjectRoot())));
        }
    }

    private static ModuleInfo convertIdeaModule(IdeaModule ideaModule, Path fallbackRoot) {
        Path moduleRoot = fallbackRoot;
        if (ideaModule.getGradleProject() != null
                && ideaModule.getGradleProject().getProjectDirectory() != null) {
            moduleRoot = ideaModule.getGradleProject().getProjectDirectory().toPath();
        } else if (!ideaModule.getContentRoots().isEmpty()) {
            File directory = ideaModule.getContentRoots().iterator().next().getRootDirectory();
            if (directory != null) {
                moduleRoot = directory.toPath();
            }
        }
        moduleRoot = moduleRoot.toAbsolutePath().normalize();
        ModuleInfo module = new ModuleInfo(ideaModule.getName(), moduleRoot.toString());
        if (ideaModule.getGradleProject() != null) {
            for (GradleTask task : ideaModule.getGradleProject().getTasks()) {
                module.getTasks().add(new BuildTaskInfo(
                        task.getName(), task.getPath(),
                        task.getGroup() != null ? task.getGroup() : "other",
                        task.getDescription()
                ));
            }
        }
        for (IdeaContentRoot contentRoot : ideaModule.getContentRoots()) {
            for (IdeaSourceDirectory directory : contentRoot.getSourceDirectories()) {
                addExistingDir(module.getSourceRoots(), directory.getDirectory());
            }
            for (IdeaSourceDirectory directory : contentRoot.getTestDirectories()) {
                addExistingDir(module.getTestSourceRoots(), directory.getDirectory());
            }
            for (IdeaSourceDirectory directory : contentRoot.getResourceDirectories()) {
                addExistingDir(module.getResourceRoots(), directory.getDirectory());
            }
            for (IdeaSourceDirectory directory : contentRoot.getTestResourceDirectories()) {
                addExistingDir(module.getResourceRoots(), directory.getDirectory());
            }
        }
        if (ideaModule.getCompilerOutput() != null
                && ideaModule.getCompilerOutput().getOutputDir() != null) {
            module.getClassesDirs().add(ideaModule.getCompilerOutput().getOutputDir()
                    .toPath().toAbsolutePath().normalize().toString());
        }
        for (IdeaDependency dependency : ideaModule.getDependencies()) {
            if (!(dependency instanceof IdeaSingleEntryLibraryDependency library)) {
                continue;
            }
            String scope = library.getScope() != null && library.getScope().getScope() != null
                    ? library.getScope().getScope().toUpperCase(Locale.ROOT)
                    : null;
            if (scope == null) {
                module.getDiagnostics().add(diagnostic(
                        DIAGNOSTIC_SCOPE,
                        "Dependency scope missing for: " + absolute(library.getFile())
                ));
            }
            String binary = absolute(library.getFile());
            String source = absolute(library.getSource());
            String group = library.getGradleModuleVersion() != null
                    ? library.getGradleModuleVersion().getGroup() : "";
            String artifact = library.getGradleModuleVersion() != null
                    ? library.getGradleModuleVersion().getName()
                    : library.getFile() != null ? library.getFile().getName() : "";
            String version = library.getGradleModuleVersion() != null
                    ? library.getGradleModuleVersion().getVersion() : "";
            DependencyInfo info = new DependencyInfo(group, artifact, version, scope, binary, source);
            info.setConfigurationName(scope);
            module.getDependencies().add(info);
            if (binary != null && scope != null) {
                if ("COMPILE".equals(scope) || "PROVIDED".equals(scope)
                        || "TEST".equals(scope)) {
                    module.getClasspath().add(binary);
                }
                if ("COMPILE".equals(scope) || "RUNTIME".equals(scope)) {
                    module.getRuntimeClasspath().add(binary);
                }
            }
            if (source != null) {
                module.getSourceJars().add(source);
            }
        }
        if (!module.getSourceRoots().isEmpty() && module.getClassesDirs().isEmpty()) {
            module.getDiagnostics().add(diagnostic(
                    DIAGNOSTIC_OUTPUT,
                    "Output classes directories are unresolved for module " + ideaModule.getName()
            ));
        }
        return module;
    }

    private static String absolute(File file) {
        return file != null ? file.toPath().toAbsolutePath().normalize().toString() : null;
    }

    private static void addExistingDir(List<String> target, File directory) {
        if (directory != null && directory.exists()) {
            target.add(directory.toPath().toAbsolutePath().normalize().toString());
        }
    }

    private static Set<String> discoverGradleScriptClasspath(
            Path rootDir,
            ImportProjectParams params
    ) {
        Set<String> jars = new LinkedHashSet<>();
        if (params != null && params.getGradleHome() != null && !params.getGradleHome().isBlank()) {
            Path libDir = Path.of(params.getGradleHome().trim())
                    .toAbsolutePath().normalize().resolve("lib");
            if (Files.isDirectory(libDir)) {
                try (var stream = Files.walk(libDir, 2)) {
                    stream.filter(Files::isRegularFile)
                            .filter(path -> path.getFileName().toString().endsWith(".jar"))
                            .forEach(path -> jars.add(path.toAbsolutePath().normalize().toString()));
                } catch (Exception ignored) {
                }
            }
        }
        String gradleVersion = readWrapperGradleVersion(rootDir);
        Path gradleUserHome = resolveGradleUserHome(params);
        if (gradleVersion != null) {
            Path generatedApi = gradleUserHome.resolve("caches").resolve(gradleVersion)
                    .resolve("generated-gradle-jars")
                    .resolve("gradle-api-" + gradleVersion + ".jar");
            if (Files.isRegularFile(generatedApi)) {
                jars.add(generatedApi.toAbsolutePath().normalize().toString());
            }
            Path distributions = gradleUserHome.resolve("wrapper/dists");
            if (Files.isDirectory(distributions)) {
                try (var stream = Files.walk(distributions, 5)) {
                    stream.filter(Files::isRegularFile)
                            .filter(path -> path.toString().contains("gradle-" + gradleVersion))
                            .filter(path -> path.getFileName().toString().endsWith(".jar"))
                            .filter(path -> path.getParent() != null
                                    && "lib".equals(path.getParent().getFileName().toString()))
                            .forEach(path -> jars.add(path.toAbsolutePath().normalize().toString()));
                } catch (Exception ignored) {
                }
            }
        }
        return jars;
    }

    private static Path resolveGradleUserHome(ImportProjectParams params) {
        if (params != null && params.getGradleUserHome() != null
                && !params.getGradleUserHome().isBlank()) {
            return Path.of(params.getGradleUserHome().trim()).toAbsolutePath().normalize();
        }
        String environment = System.getenv("GRADLE_USER_HOME");
        if (environment != null && !environment.isBlank()) {
            return Path.of(environment.trim()).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("user.home"), ".gradle");
    }

    private static String readWrapperGradleVersion(Path rootDir) {
        Path properties = rootDir.resolve("gradle/wrapper/gradle-wrapper.properties");
        if (!Files.isRegularFile(properties)) {
            return null;
        }
        try {
            for (String line : Files.readString(properties).split("\\R")) {
                if (line.trim().startsWith("distributionUrl=")) {
                    int index = line.indexOf("gradle-");
                    if (index >= 0) {
                        String rest = line.substring(index + "gradle-".length());
                        int dash = rest.indexOf('-');
                        return dash > 0 ? rest.substring(0, dash) : null;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static void logImportConfiguration(Path rootDir, ImportProjectParams params) {
        System.err.println("[kb-gradle-server] Import request root=" + rootDir);
        if (params == null) {
            System.err.println("[kb-gradle-server] Import options: <defaults>");
            return;
        }
        System.err.println("[kb-gradle-server] Import options: javaHome=" + option(params.getJavaHome())
                + ", gradleHome=" + option(params.getGradleHome())
                + ", gradleUserHome=" + option(params.getGradleUserHome())
                + ", vmOptions=" + option(params.getVmOptions())
                + ", offline=" + params.isOffline()
                + ", forceRefresh=" + params.isForceRefresh());
    }

    private static String option(String value) {
        return value == null || value.isBlank() ? "<empty>" : value;
    }
}
