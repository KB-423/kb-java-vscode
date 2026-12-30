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
import org.gradle.tooling.CancellationToken;
import org.gradle.tooling.ConfigurableLauncher;
import org.gradle.tooling.GradleConnector;
import org.gradle.tooling.ModelBuilder;
import org.gradle.tooling.ProjectConnection;
import org.gradle.tooling.model.GradleTask;
import org.gradle.tooling.model.idea.IdeaContentRoot;
import org.gradle.tooling.model.idea.IdeaDependency;
import org.gradle.tooling.model.idea.IdeaModule;
import org.gradle.tooling.model.idea.IdeaModuleDependency;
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
        return importProject(rootDir, params, null);
    }

    public WorkspaceContext importProject(Path rootDir, ImportProjectParams params, CancellationToken cancellationToken) {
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
                        connection, normalizedRoot, params, cancellationToken
                );
                if (result.configurationErrors != null && !result.configurationErrors.isEmpty()) {
                    throw new ConfigurationFailedException(result.configurationErrors.get(0));
                }
                mapAuthoritativeResult(context, result, params);
                context.getScriptClasspath().addAll(result.scriptClasspath);
            } catch (ConfigurationFailedException configError) {
                // Gradle configuration/script compilation already failed with the authoritative error;
                // running IdeaProject fallback would only fail identically and duplicate daemon traces.
                throw configError;
            } catch (Exception actionError) {
                System.err.println("[kb-gradle-server] Authoritative BuildAction failed:\n"
                        + extractRootCauseSummary(actionError));
                try {
                    importIdeaFallback(connection, context, params, cancellationToken);
                } catch (Exception fallbackError) {
                    System.err.println("[kb-gradle-server] Idea fallback failed:\n"
                            + extractRootCauseSummary(fallbackError));
                    actionError.addSuppressed(fallbackError);
                    throw actionError;
                }
            }
            fetchKotlinDslScripts(connection, normalizedRoot, params, context, cancellationToken);
            preservePreviousKotlinDslScriptsIfMissing(normalizedRoot, context);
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
                        + "; falling back to last-known-good snapshot ("
                        + fallback.getModules().size() + " module(s)).\n"
                        + summary);
                return fallback;
            }
            if (importError instanceof ConfigurationFailedException) {
                throw new RuntimeException("Gradle import failed:\n" + summary, importError);
            }
            if (importError instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Gradle import failed:\n" + summary, importError);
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

    private static final class ConfigurationFailedException extends RuntimeException {
        ConfigurationFailedException(String message) {
            super(message);
        }
    }

    static String extractRootCauseSummary(Throwable error) {
        return KbImportBuildAction.extractFullErrorMessage(error);
    }

    private static boolean isCachedContextUsable(WorkspaceContext context) {
        for (ModuleInfo module : context.getModules()) {
            boolean isAndroid = "android".equals(module.getPackaging());
            if (!isAndroid) {
                for (String sourceRoot : module.getSourceRoots()) {
                    if (!Files.isDirectory(Path.of(sourceRoot))) {
                        return false;
                    }
                }
            } else if (!module.getSourceRoots().isEmpty()
                    && module.getSourceRoots().stream().map(Path::of).noneMatch(Files::isDirectory)) {
                return false;
            }
            for (String entry : module.getClasspath()) {
                if (entry.endsWith(".jar") && !Files.isRegularFile(Path.of(entry))) {
                    // Android unbuilt modules may reference generated R.jar under build/ before first build
                    if (isAndroid && entry.replace('\\', '/').contains("/build/")) {
                        continue;
                    }
                    return false;
                }
            }
        }
        return true;
    }

    private static KbImportBuildAction.Result runBuildAction(
            ProjectConnection connection,
            Path rootDir,
            ImportProjectParams params,
            CancellationToken cancellationToken
    ) throws Exception {
        Path initScript = materializeInitScript();
        BuildActionExecuter<KbImportBuildAction.Result> executer =
                connection.action(new KbImportBuildAction(Map.of()));
        if (cancellationToken != null) {
            executer.withCancellationToken(cancellationToken);
        }
        List<String> arguments = new ArrayList<>(List.of(
                "--init-script", initScript.toString(),
                "--no-configuration-cache",
                "--console=plain"
        ));
        boolean offline = params != null && params.isOffline();
        if (offline) {
            arguments.add("--offline");
        }
        if (params != null && params.isDownloadSources()) {
            arguments.add("-Pkb.downloadSources=true");
        }
        appendGradleProperties(arguments, params);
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
        applyAndroidSdkEnvIfNeeded(executer, rootDir);
        System.err.println("[kb-gradle-server] Querying authoritative Gradle model"
                + (offline ? " (offline)" : "") + " under " + rootDir);
        return executer.run();
    }

    private static void fetchKotlinDslScripts(
            ProjectConnection connection,
            Path rootDir,
            ImportProjectParams params,
            WorkspaceContext context,
            CancellationToken cancellationToken
    ) {
        if (!hasKotlinDslScripts(rootDir)) {
            return;
        }
        try {
            ModelBuilder<KotlinDslScriptsModel> builder = connection.model(KotlinDslScriptsModel.class);
            if (cancellationToken != null) {
                builder.withCancellationToken(cancellationToken);
            }
            builder.forTasks("prepareKotlinBuildScriptModel");
            List<String> args = new ArrayList<>(List.of(
                    "--no-configuration-cache",
                    "--console=plain"
            ));
            boolean offline = params != null && params.isOffline();
            if (offline) {
                args.add("--offline");
            }
            appendGradleProperties(args, params);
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
            applyAndroidSdkEnvIfNeeded(builder, rootDir);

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
        Set<String> ignored = Set.of(".git", "build", ".gradle", "node_modules", "target", "out");
        boolean[] found = {false};
        try {
            Files.walkFileTree(rootDir, java.util.Collections.emptySet(), 4, new java.nio.file.SimpleFileVisitor<>() {
                @Override
                public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
                    if (!dir.equals(rootDir) && dir.getFileName() != null && ignored.contains(dir.getFileName().toString())) {
                        return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                    if (file.getFileName() != null && file.getFileName().toString().endsWith(".gradle.kts")) {
                        found[0] = true;
                        return java.nio.file.FileVisitResult.TERMINATE;
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFileFailed(Path file, java.io.IOException exc) {
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception ignoredEx) {
            return false;
        }
        return found[0];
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
            Path initDir = Path.of(System.getProperty("user.home", "."), ".cache", "kb-lang", "init");
            Files.createDirectories(initDir);
            Path output = initDir.resolve("kb-gradle-init-" + hash.substring(0, 20) + ".gradle");
            if (!Files.isRegularFile(output)) {
                Path tmp = Files.createTempFile(initDir, "kb-gradle-init-", ".tmp");
                try {
                    Files.write(tmp, bytes);
                    try {
                        Files.move(tmp, output, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                        Files.move(tmp, output, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (Exception ignored) {
                    }
                }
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
            String json = result.jvmJsonByPath.get(project.path);
            KbProjectJsonData jsonData = json != null
                    ? new Gson().fromJson(json, KbProjectJsonData.class)
                    : null;
            if (android != null) {
                module = buildAndroidModule(
                        project, android, jsonData, result.projects, sourcesLocator
                );
            } else if (jsonData != null) {
                jvmDataByPath.put(project.path, jsonData);
                module = buildJvmModule(project, jsonData, result.idea, sourcesLocator);
            } else {
                module = buildEmptyModule(project);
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
        if (data.targetJavaVersion != null && !data.targetJavaVersion.isBlank()) {
            module.setTargetJavaVersion(data.targetJavaVersion.trim());
        }
        if (data.sourceJavaVersion != null && !data.sourceJavaVersion.isBlank()) {
            module.setSourceJavaVersion(data.sourceJavaVersion.trim());
        }
        module.setEnablePreview(data.enablePreview);
        if (data.kotlinLanguageVersion != null && !data.kotlinLanguageVersion.isBlank()) {
            module.setKotlinLanguageVersion(data.kotlinLanguageVersion.trim());
        }
        if (data.kotlinJvmTarget != null && !data.kotlinJvmTarget.isBlank()) {
            module.setKotlinJvmTarget(data.kotlinJvmTarget.trim());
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
            }
            if (source != null) {
                module.getSourceJars().add(source);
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
            KbProjectJsonData supplementalJvmData,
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
        List<String> allDeclaredSources = new ArrayList<>(android.mainSourceDirs);
        allDeclaredSources.addAll(android.testSourceDirs);
        for (String source : allDeclaredSources) {
            if (!Files.isDirectory(Path.of(source))) {
                continue;
            }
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
        addAllUnique(module.getTestClasspath(), android.bootClasspath);
        addAllUnique(module.getTestClasspath(), android.generatedClasspath);
        addAllUnique(module.getTestClasspath(), android.testGeneratedClasspath);
        addAllUnique(module.getRuntimeClasspath(), android.bootClasspath);
        addAllUnique(module.getRuntimeClasspath(), android.generatedClasspath);
        if (supplementalJvmData != null) {
            if (supplementalJvmData.groovyDsl != null) {
                module.setGroovyDsl(supplementalJvmData.groovyDsl);
            }
            if (supplementalJvmData.configurations != null) {
                for (ConfigurationData cfg : supplementalJvmData.configurations) {
                    if ((cfg.role != null && "ANNOTATION_PROCESSOR".equals(cfg.role))
                            || (cfg.name != null && isAnnotationProcessorConfiguration(cfg.name))) {
                        for (ConfigurationEntry entry : cfg.entries) {
                            if (entry.file != null && !entry.file.isBlank()) {
                                addAllUnique(module.getAnnotationProcessorPath(), List.of(entry.file));
                            }
                        }
                    }
                }
            }
        }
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

    private static boolean isAnnotationProcessorConfiguration(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("annotationprocessor") || lower.equals("kapt") || lower.startsWith("kapt");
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
                    ModuleInfo dependencyModule = resolveProjectDependencyModule(modulesByPath, dependency.buildPath, dependency.projectPath);
                    if (dependencyModule != null) {
                        addAllUnique(target, dependencyModule.getClassesDirs());
                        if (dependencyModule.getResourcesDir() != null) {
                            addAllUnique(target, List.of(dependencyModule.getResourcesDir()));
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
                    KbImportBuildAction.AndroidRaw depAndroid = androidByPath.get(dependency.projectPath);
                    if (hasMainConfiguration(dependency.compileConfigurations)) {
                        addAllUnique(module.getClasspath(), dependencyModule.getClassesDirs());
                        if (depAndroid != null) {
                            addAllUnique(module.getClasspath(), depAndroid.generatedClasspath);
                        }
                        if (dependencyModule.getResourcesDir() != null) {
                            addAllUnique(module.getClasspath(), List.of(dependencyModule.getResourcesDir()));
                        }
                    }
                    if (hasTestConfiguration(dependency.compileConfigurations)) {
                        addAllUnique(module.getTestClasspath(), dependencyModule.getClassesDirs());
                        if (depAndroid != null) {
                            addAllUnique(module.getTestClasspath(), depAndroid.generatedClasspath);
                        }
                        if (dependencyModule.getResourcesDir() != null) {
                            addAllUnique(module.getTestClasspath(), List.of(dependencyModule.getResourcesDir()));
                        }
                    }
                }
                if (!dependency.runtimeConfigurations.isEmpty()) {
                    if (hasMainConfiguration(dependency.runtimeConfigurations)) {
                        addAllUnique(module.getRuntimeClasspath(), dependencyModule.getClassesDirs());
                        if (dependencyModule.getResourcesDir() != null) {
                            addAllUnique(module.getRuntimeClasspath(), List.of(dependencyModule.getResourcesDir()));
                        }
                    }
                    if (hasTestConfiguration(dependency.runtimeConfigurations)) {
                        addAllUnique(module.getTestRuntimeClasspath(), dependencyModule.getClassesDirs());
                        if (dependencyModule.getResourcesDir() != null) {
                            addAllUnique(module.getTestRuntimeClasspath(), List.of(dependencyModule.getResourcesDir()));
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

    private static ModuleInfo resolveProjectDependencyModule(
            Map<String, ModuleInfo> modulesByPath,
            String buildPath,
            String projectPath
    ) {
        if (projectPath == null) {
            return null;
        }
        if (buildPath != null && !buildPath.isBlank() && !":".equals(buildPath)) {
            String compositeKey = ":".equals(projectPath) ? buildPath : buildPath + projectPath;
            ModuleInfo composite = modulesByPath.get(compositeKey);
            if (composite != null) {
                return composite;
            }
        }
        return modulesByPath.get(projectPath);
    }

    private static void importIdeaFallback(
            ProjectConnection connection,
            WorkspaceContext context,
            ImportProjectParams params,
            CancellationToken cancellationToken
    ) throws Exception {
        ModelBuilder<IdeaProject> builder = connection.model(IdeaProject.class);
        if (cancellationToken != null) {
            builder.withCancellationToken(cancellationToken);
        }
        builder.setStandardOutput(System.err);
        builder.setStandardError(System.err);
        if (params != null && params.getJavaHome() != null && !params.getJavaHome().isBlank()) {
            builder.setJavaHome(Path.of(params.getJavaHome().trim()).toFile());
        }
        List<String> fallbackArgs = new ArrayList<>();
        if (params != null && params.isOffline()) {
            fallbackArgs.add("--offline");
        }
        appendGradleProperties(fallbackArgs, params);
        if (!fallbackArgs.isEmpty()) {
            builder.withArguments(fallbackArgs);
        }
        applyAndroidSdkEnvIfNeeded(builder, Path.of(context.getProjectRoot()));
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
        Map<String, ModuleInfo> byName = new LinkedHashMap<>();
        for (ModuleInfo m : context.getModules()) {
            byName.put(m.getName(), m);
        }
        for (ModuleInfo m : context.getModules()) {
            for (DependencyInfo dep : m.getDependencies()) {
                if ("project".equals(dep.getGroupId())) {
                    ModuleInfo target = byName.get(dep.getArtifactId());
                    if (target != null) {
                        String scope = dep.getScope() != null ? dep.getScope() : "COMPILE";
                        if ("COMPILE".equals(scope) || "PROVIDED".equals(scope)) {
                            addAllUnique(m.getClasspath(), target.getClassesDirs());
                            addAllUnique(m.getTestClasspath(), target.getClassesDirs());
                            addAllUnique(m.getTestRuntimeClasspath(), target.getClassesDirs());
                        }
                        if ("COMPILE".equals(scope) || "RUNTIME".equals(scope)) {
                            addAllUnique(m.getRuntimeClasspath(), target.getClassesDirs());
                            addAllUnique(m.getTestRuntimeClasspath(), target.getClassesDirs());
                        }
                        if ("TEST".equals(scope)) {
                            addAllUnique(m.getTestClasspath(), target.getClassesDirs());
                            addAllUnique(m.getTestRuntimeClasspath(), target.getClassesDirs());
                        }
                    }
                }
            }
        }
    }

    private static void appendGradleProperties(List<String> args, ImportProjectParams params) {
        if (params == null || params.getProperties() == null || params.getProperties().isEmpty()) {
            return;
        }
        List<String> keys = new ArrayList<>(params.getProperties().keySet());
        keys.sort(String::compareTo);
        for (String key : keys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            String value = params.getProperties().get(key);
            args.add("-P" + key.trim() + "=" + (value != null ? value : ""));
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
            if (dependency instanceof IdeaModuleDependency moduleDep) {
                String scope = moduleDep.getScope() != null && moduleDep.getScope().getScope() != null
                        ? moduleDep.getScope().getScope().toUpperCase(Locale.ROOT)
                        : "COMPILE";
                String targetName = moduleDep.getTargetModuleName();
                if (targetName != null && !targetName.isBlank()) {
                    DependencyInfo depInfo = new DependencyInfo("project", targetName, "", scope, null, null);
                    depInfo.setConfigurationName(scope);
                    module.getDependencies().add(depInfo);
                }
                continue;
            }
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
                if ("COMPILE".equals(scope) || "PROVIDED".equals(scope)) {
                    module.getClasspath().add(binary);
                    module.getTestClasspath().add(binary);
                    module.getTestRuntimeClasspath().add(binary);
                }
                if ("COMPILE".equals(scope) || "RUNTIME".equals(scope)) {
                    module.getRuntimeClasspath().add(binary);
                    module.getTestRuntimeClasspath().add(binary);
                }
                if ("TEST".equals(scope)) {
                    module.getTestClasspath().add(binary);
                    module.getTestRuntimeClasspath().add(binary);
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
                } catch (Exception e) {
                    System.err.println("[kb-gradle-server] Failed to scan Gradle lib dir " + libDir + ": " + e.getMessage());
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
                } catch (Exception e) {
                    System.err.println("[kb-gradle-server] Failed to scan Gradle wrapper dists " + distributions + ": " + e.getMessage());
                }
            }
        }
        return jars;
    }

    static boolean hasConfiguredAndroidSdk(Path projectRoot) {
        if (readLocalPropertiesSdkDir(projectRoot) != null) {
            return true;
        }
        for (String var : List.of("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            String value = System.getenv(var);
            if (value != null && !value.isBlank() && Files.isDirectory(Path.of(value.trim()))) {
                return true;
            }
        }
        return false;
    }

    static Path detectAndroidSdkHome(Path projectRoot) {
        if (hasConfiguredAndroidSdk(projectRoot)) {
            return null;
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isBlank()) {
            for (String entry : pathEnv.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
                if (entry == null || entry.isBlank()) {
                    continue;
                }
                try {
                    Path dir = Path.of(entry.trim()).toAbsolutePath().normalize();
                    Path fileName = dir.getFileName();
                    if (fileName != null && "platform-tools".equalsIgnoreCase(fileName.toString())) {
                        Path parent = dir.getParent();
                        if (isAndroidSdkDirectory(parent)) {
                            return parent;
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
        String userHome = System.getProperty("user.home", "");
        List<Path> candidates = new ArrayList<>();
        if (!userHome.isBlank()) {
            candidates.add(Path.of(userHome, "Android", "Sdk"));
            candidates.add(Path.of(userHome, "Android"));
            candidates.add(Path.of(userHome, "Library", "Android", "sdk"));
        }
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            candidates.add(Path.of(localAppData.trim(), "Android", "Sdk"));
        }
        for (Path candidate : candidates) {
            if (isAndroidSdkDirectory(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    private static boolean isAndroidSdkDirectory(Path dir) {
        return dir != null
                && Files.isDirectory(dir)
                && (Files.isDirectory(dir.resolve("platforms"))
                || Files.isDirectory(dir.resolve("platform-tools")));
    }

    private static Path readLocalPropertiesSdkDir(Path projectRoot) {
        if (projectRoot == null) {
            return null;
        }
        Path localProps = projectRoot.resolve("local.properties");
        if (!Files.isRegularFile(localProps)) {
            return null;
        }
        try (InputStream in = Files.newInputStream(localProps)) {
            java.util.Properties props = new java.util.Properties();
            props.load(in);
            String sdkDir = props.getProperty("sdk.dir");
            if (sdkDir != null && !sdkDir.isBlank()) {
                Path candidate = Path.of(sdkDir.trim()).toAbsolutePath().normalize();
                if (Files.isDirectory(candidate)) {
                    return candidate;
                }
            }
        } catch (Exception e) {
            System.err.println("[kb-gradle-server] Failed to read local.properties at " + localProps + ": " + e.getMessage());
        }
        return null;
    }

    private static void preservePreviousKotlinDslScriptsIfMissing(Path normalizedRoot, WorkspaceContext context) {
        if (!hasKotlinDslScripts(normalizedRoot)) {
            return;
        }
        Optional<WorkspaceContext> prevGood = WorkspaceSnapshotCache.tryLoadLastKnownGood("gradle", normalizedRoot);
        if (prevGood.isEmpty() || prevGood.get().getKotlinDslScripts().isEmpty()) {
            return;
        }
        Map<String, KotlinDslScriptInfo> prevScripts = prevGood.get().getKotlinDslScripts();
        Map<String, KotlinDslScriptInfo> currentScripts = context.getKotlinDslScripts();
        if (currentScripts.isEmpty()) {
            currentScripts.putAll(prevScripts);
            addAllUnique(context.getScriptClasspath(), prevGood.get().getScriptClasspath());
            System.err.println("[kb-gradle-server] Preserved " + prevScripts.size()
                    + " last-known-good KotlinDslScriptModel entry(s) after script model refresh failed");
            return;
        }
        int preserved = 0;
        for (Map.Entry<String, KotlinDslScriptInfo> entry : prevScripts.entrySet()) {
            KotlinDslScriptInfo prevInfo = entry.getValue();
            if (prevInfo == null || prevInfo.getClassPath().isEmpty()) {
                continue;
            }
            KotlinDslScriptInfo curInfo = currentScripts.get(entry.getKey());
            if (curInfo == null || curInfo.getClassPath().isEmpty()) {
                currentScripts.put(entry.getKey(), prevInfo);
                addAllUnique(context.getScriptClasspath(), prevInfo.getClassPath());
                preserved++;
            }
        }
        if (preserved > 0) {
            System.err.println("[kb-gradle-server] Preserved " + preserved
                    + " last-known-good KotlinDslScriptModel entry(s) with usable classpath");
        }
    }

    static boolean isLikelyAndroidProject(Path projectRoot) {
        if (projectRoot == null || !Files.isDirectory(projectRoot)) {
            return false;
        }
        Set<String> ignored = Set.of(".git", ".gradle", "build", "node_modules", "out", "target");
        Set<String> scriptNames = Set.of(
                "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts",
                "libs.versions.toml"
        );
        boolean[] found = {false};
        try {
            Files.walkFileTree(projectRoot, java.util.Collections.emptySet(), 3, new java.nio.file.SimpleFileVisitor<>() {
                @Override
                public java.nio.file.FileVisitResult preVisitDirectory(
                        Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
                    if (!dir.equals(projectRoot) && dir.getFileName() != null
                            && ignored.contains(dir.getFileName().toString())) {
                        return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFile(
                        Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                    Path namePath = file.getFileName();
                    if (namePath == null) {
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }
                    String name = namePath.toString();
                    if ("AndroidManifest.xml".equals(name)) {
                        found[0] = true;
                        return java.nio.file.FileVisitResult.TERMINATE;
                    }
                    if (scriptNames.contains(name)) {
                        try {
                            String content = Files.readString(file);
                            if (content.contains("com.android.")
                                    || content.contains("id(\"android\")")
                                    || content.contains("com.google.gms")) {
                                found[0] = true;
                                return java.nio.file.FileVisitResult.TERMINATE;
                            }
                        } catch (Exception ignoredEx) {
                        }
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFileFailed(Path file, java.io.IOException exc) {
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception ignoredEx) {
            return false;
        }
        return found[0];
    }

    private static void applyAndroidSdkEnvIfNeeded(ConfigurableLauncher<?> launcher, Path projectRoot) {
        if (!isLikelyAndroidProject(projectRoot)) {
            return;
        }
        Path detected = detectAndroidSdkHome(projectRoot);
        if (detected == null) {
            return;
        }
        Map<String, String> env = new LinkedHashMap<>(System.getenv());
        env.put("ANDROID_HOME", detected.toString());
        env.put("ANDROID_SDK_ROOT", detected.toString());
        System.err.println("[kb-gradle-server] Auto-detected Android SDK: " + detected);
        launcher.setEnvironmentVariables(env);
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

    private static final java.util.regex.Pattern WRAPPER_VERSION_PATTERN =
            java.util.regex.Pattern.compile("gradle-([0-9]+(?:\\.[0-9]+)+(?:-[A-Za-z0-9.]+)?)-(?:bin|all)\\.zip");

    private static String readWrapperGradleVersion(Path rootDir) {
        Path properties = rootDir.resolve("gradle/wrapper/gradle-wrapper.properties");
        if (!Files.isRegularFile(properties)) {
            return null;
        }
        try {
            for (String line : Files.readString(properties).split("\\R")) {
                if (line.trim().startsWith("distributionUrl=")) {
                    java.util.regex.Matcher matcher = WRAPPER_VERSION_PATTERN.matcher(line);
                    if (matcher.find()) {
                        return matcher.group(1);
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[kb-gradle-server] Failed to read gradle-wrapper.properties at " + properties + ": " + e.getMessage());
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
