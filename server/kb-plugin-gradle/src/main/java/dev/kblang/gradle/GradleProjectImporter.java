package dev.kblang.gradle;

import dev.kblang.api.BuildTaskInfo;
import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.ProjectImporter;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.cache.WorkspaceSnapshotCache;
import dev.kblang.api.rpc.ImportProjectParams;
import org.gradle.tooling.GradleConnector;
import org.gradle.tooling.ModelBuilder;
import org.gradle.tooling.ProjectConnection;
import org.gradle.tooling.model.UnsupportedMethodException;
import org.gradle.tooling.model.GradleTask;
import org.gradle.tooling.model.idea.IdeaContentRoot;
import org.gradle.tooling.model.idea.IdeaDependency;
import org.gradle.tooling.model.idea.IdeaModule;
import org.gradle.tooling.model.idea.IdeaProject;
import org.gradle.tooling.model.idea.IdeaSingleEntryLibraryDependency;
import org.gradle.tooling.model.idea.IdeaSourceDirectory;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Extracts {@link WorkspaceContext} from Gradle projects via the Gradle Tooling API.
 */
public class GradleProjectImporter implements ProjectImporter {

    @Override
    public String getBuildTool() {
        return "gradle";
    }

    @Override
    public boolean supports(Path rootDir) {
        if (rootDir == null || !Files.isDirectory(rootDir)) {
            return false;
        }
        return Files.exists(rootDir.resolve("build.gradle"))
                || Files.exists(rootDir.resolve("build.gradle.kts"))
                || Files.exists(rootDir.resolve("settings.gradle"))
                || Files.exists(rootDir.resolve("settings.gradle.kts"));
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

        Optional<WorkspaceContext> cached = WorkspaceSnapshotCache.tryLoad(getBuildTool(), normalizedRoot, params);
        if (cached.isPresent()) {
            WorkspaceContext ctx = cached.get();
            ctx.setImportDurationMs(System.currentTimeMillis() - startMs);
            System.err.println("[kb-gradle-server] Snapshot cache hit for " + normalizedRoot
                    + " in " + ctx.getImportDurationMs() + "ms");
            return ctx;
        }
        System.err.println("[kb-gradle-server] Snapshot cache miss; querying Gradle Tooling API");

        WorkspaceContext context = new WorkspaceContext(
                normalizedRoot.toString(),
                normalizedRoot.toString(),
                getBuildTool()
        );

        GradleConnector connector = GradleConnector.newConnector()
                .forProjectDirectory(normalizedRoot.toFile());

        if (params != null && params.getGradleHome() != null && !params.getGradleHome().isBlank()) {
            Path gradleHome = Path.of(params.getGradleHome().trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(gradleHome)) {
                connector.useInstallation(gradleHome.toFile());
            }
        }
        if (params != null && params.getGradleUserHome() != null && !params.getGradleUserHome().isBlank()) {
            Path gradleUserHome = Path.of(params.getGradleUserHome().trim()).toAbsolutePath().normalize();
            connector.useGradleUserHomeDir(gradleUserHome.toFile());
        }

        try (ProjectConnection connection = connector.connect()) {
            ModelBuilder<IdeaProject> modelBuilder = connection.model(IdeaProject.class);
            modelBuilder.setStandardOutput(System.err);
            modelBuilder.setStandardError(System.err);
            modelBuilder.setColorOutput(false);
            modelBuilder.addProgressListener((org.gradle.tooling.ProgressListener) progress -> {
                String description = progress.getDescription();
                if (description != null && !description.isBlank()) {
                    System.err.println("[kb-gradle-server] Gradle progress: " + description);
                }
            });
            modelBuilder.addProgressListener(
                    progress -> System.err.println(
                            "[kb-gradle-server] Gradle download: " + progress.getDisplayName()),
                    org.gradle.tooling.events.OperationType.FILE_DOWNLOAD
            );

            if (params != null && params.getJavaHome() != null && !params.getJavaHome().isBlank()) {
                Path javaHome = Path.of(params.getJavaHome().trim()).toAbsolutePath().normalize();
                if (Files.isDirectory(javaHome)) {
                    modelBuilder.setJavaHome(javaHome.toFile());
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
                    modelBuilder.setJvmArguments(jvmArgs);
                }
            }
            if (params != null && params.isOffline()) {
                modelBuilder.withArguments("--offline");
            }

            IdeaProject ideaProject = modelBuilder.get();
            System.err.println("[kb-gradle-server] Gradle model received: "
                    + ideaProject.getModules().size() + " module(s)");

            if (ideaProject.getJavaLanguageSettings() != null
                    && ideaProject.getJavaLanguageSettings().getTargetBytecodeVersion() != null) {
                context.setTargetJavaVersion(
                        ideaProject.getJavaLanguageSettings().getTargetBytecodeVersion().toString()
                );
            }

            for (IdeaModule ideaModule : ideaProject.getModules()) {
                ModuleInfo moduleInfo = convertModule(ideaModule, normalizedRoot);
                context.getModules().add(moduleInfo);
            }
        }

        context.getScriptClasspath().addAll(discoverGradleScriptClasspath(normalizedRoot, params));
        context.setImportDurationMs(System.currentTimeMillis() - startMs);
        WorkspaceSnapshotCache.save(getBuildTool(), normalizedRoot, params, context);
        System.err.println("[kb-gradle-server] Import complete: " + context.getModules().size()
                + " module(s), scriptClasspath=" + context.getScriptClasspath().size()
                + ", " + context.getImportDurationMs() + "ms");
        return context;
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

    private static Set<String> discoverGradleScriptClasspath(Path rootDir, ImportProjectParams params) {
        Set<String> jars = new LinkedHashSet<>();

        // If explicit gradleHome is configured, collect its lib/*.jar first
        if (params != null && params.getGradleHome() != null && !params.getGradleHome().isBlank()) {
            Path libDir = Path.of(params.getGradleHome().trim()).toAbsolutePath().normalize().resolve("lib");
            if (Files.isDirectory(libDir)) {
                try (var stream = Files.walk(libDir, 2)) {
                    stream.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().endsWith(".jar"))
                            .forEach(p -> jars.add(p.toAbsolutePath().normalize().toString()));
                } catch (Exception e) {
                    System.err.println("[kb-gradle-server] Warning: cannot scan configured Gradle lib directory "
                            + libDir + ": " + e.getMessage());
                }
            }
        }

        String gradleVersion = readWrapperGradleVersion(rootDir);
        Path gradleUserHome = resolveGradleUserHome(params);

        // 1. Generated Gradle API JAR (contains Project, JavaCompile, Kotlin DSL extensions, etc.)
        if (gradleVersion != null) {
            Path genApi = gradleUserHome.resolve("caches").resolve(gradleVersion)
                    .resolve("generated-gradle-jars").resolve("gradle-api-" + gradleVersion + ".jar");
            if (Files.isRegularFile(genApi)) {
                jars.add(genApi.toAbsolutePath().normalize().toString());
            }
            // 2. Gradle distribution lib/*.jar (gradle-kotlin-dsl, gradle-core-api, kotlin-stdlib, etc.)
            Path distsDir = gradleUserHome.resolve("wrapper/dists");
            if (Files.isDirectory(distsDir)) {
                try (var stream = Files.walk(distsDir, 5)) {
                    stream.filter(Files::isRegularFile)
                            .filter(p -> p.toString().contains("gradle-" + gradleVersion))
                            .filter(p -> p.getFileName().toString().endsWith(".jar"))
                            .filter(p -> p.getParent() != null && "lib".equals(p.getParent().getFileName().toString()))
                            .forEach(p -> jars.add(p.toAbsolutePath().normalize().toString()));
                } catch (Exception e) {
                    System.err.println("[kb-gradle-server] Warning: cannot scan Gradle wrapper distributions "
                            + distsDir + ": " + e.getMessage());
                }
            }
        }
        return jars;
    }

    private static Path resolveGradleUserHome(ImportProjectParams params) {
        if (params != null && params.getGradleUserHome() != null && !params.getGradleUserHome().isBlank()) {
            return Path.of(params.getGradleUserHome().trim()).toAbsolutePath().normalize();
        }
        String env = System.getenv("GRADLE_USER_HOME");
        if (env != null && !env.isBlank()) {
            return Path.of(env.trim()).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("user.home"), ".gradle");
    }

    private static String readWrapperGradleVersion(Path rootDir) {
        Path props = rootDir.resolve("gradle/wrapper/gradle-wrapper.properties");
        if (!Files.isRegularFile(props)) {
            return null;
        }
        try {
            String content = Files.readString(props);
            for (String line : content.split("\n")) {
                if (line.trim().startsWith("distributionUrl=")) {
                    int idx = line.indexOf("gradle-");
                    if (idx >= 0) {
                        String rest = line.substring(idx + "gradle-".length());
                        int dash = rest.indexOf('-');
                        if (dash > 0) {
                            return rest.substring(0, dash);
                        }
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[kb-gradle-server] Warning: cannot read " + props + ": " + e.getMessage());
        }
        return null;
    }

    private ModuleInfo convertModule(IdeaModule ideaModule, Path fallbackRoot) {
        String moduleRoot = fallbackRoot.toString();
        if (ideaModule.getGradleProject() != null
                && ideaModule.getGradleProject().getProjectDirectory() != null) {
            moduleRoot = ideaModule.getGradleProject().getProjectDirectory().toPath()
                    .toAbsolutePath().normalize().toString();
        } else if (!ideaModule.getContentRoots().isEmpty()) {
            File rootDir = ideaModule.getContentRoots().iterator().next().getRootDirectory();
            if (rootDir != null) {
                moduleRoot = rootDir.toPath().toAbsolutePath().normalize().toString();
            }
        }

        ModuleInfo moduleInfo = new ModuleInfo(ideaModule.getName(), moduleRoot);
        Path moduleRootPath = Path.of(moduleRoot);

        Set<String> sourceRoots = new LinkedHashSet<>();
        Set<String> testSourceRoots = new LinkedHashSet<>();
        Set<String> resourceRoots = new LinkedHashSet<>();
        Set<String> classpath = new LinkedHashSet<>();
        Set<String> runtimeClasspath = new LinkedHashSet<>();
        Set<String> sourceJars = new LinkedHashSet<>();
        List<DependencyInfo> dependencies = new ArrayList<>();
        Map<String, Set<String>> scopesByPath = new LinkedHashMap<>();

        for (IdeaContentRoot contentRoot : ideaModule.getContentRoots()) {
            for (IdeaSourceDirectory dir : contentRoot.getSourceDirectories()) {
                addExistingOrDeclaredDir(sourceRoots, dir.getDirectory());
            }
            for (IdeaSourceDirectory dir : contentRoot.getTestDirectories()) {
                addExistingOrDeclaredDir(testSourceRoots, dir.getDirectory());
            }
            for (IdeaSourceDirectory dir : contentRoot.getResourceDirectories()) {
                addExistingOrDeclaredDir(resourceRoots, dir.getDirectory());
            }
            for (IdeaSourceDirectory dir : contentRoot.getTestResourceDirectories()) {
                addExistingOrDeclaredDir(resourceRoots, dir.getDirectory());
            }
        }
        addExistingOrDeclaredDir(sourceRoots, moduleRootPath.resolve("src/main/java").toFile());
        addExistingOrDeclaredDir(sourceRoots, moduleRootPath.resolve("src/main/kotlin").toFile());
        addExistingOrDeclaredDir(testSourceRoots, moduleRootPath.resolve("src/test/java").toFile());
        addExistingOrDeclaredDir(testSourceRoots, moduleRootPath.resolve("src/test/kotlin").toFile());
        addExistingOrDeclaredDir(resourceRoots, moduleRootPath.resolve("src/main/resources").toFile());
        addExistingOrDeclaredDir(resourceRoots, moduleRootPath.resolve("src/test/resources").toFile());

        for (IdeaDependency dep : ideaModule.getDependencies()) {
            if (dep instanceof IdeaSingleEntryLibraryDependency libDep) {
                File bin = libDep.getFile();
                String binPath = null;
                String scope = libDep.getScope() != null
                        ? libDep.getScope().getScope().toUpperCase(java.util.Locale.ROOT)
                        : "COMPILE";
                if (bin != null && bin.exists()) {
                    binPath = bin.toPath().toAbsolutePath().normalize().toString();
                    scopesByPath.computeIfAbsent(binPath, ignored -> new LinkedHashSet<>()).add(scope);
                }
                File src = libDep.getSource();
                String srcPath = null;
                if (src != null && src.exists()) {
                    srcPath = src.toPath().toAbsolutePath().normalize().toString();
                    sourceJars.add(srcPath);
                }
                if (binPath != null) {
                    String group = libDep.getGradleModuleVersion() != null ? libDep.getGradleModuleVersion().getGroup() : "";
                    String artifact = libDep.getGradleModuleVersion() != null
                            ? libDep.getGradleModuleVersion().getName()
                            : bin.getName();
                    String version = libDep.getGradleModuleVersion() != null ? libDep.getGradleModuleVersion().getVersion() : "";
                    dependencies.add(new DependencyInfo(group, artifact, version, scope, binPath, srcPath));
                }
            }
        }

        for (Map.Entry<String, Set<String>> entry : scopesByPath.entrySet()) {
            Set<String> scopes = entry.getValue();
            boolean compileScoped = scopes.contains("COMPILE") || scopes.contains("PROVIDED");
            if (compileScoped || (scopes.contains("TEST") && !scopes.contains("RUNTIME"))) {
                classpath.add(entry.getKey());
            }
            if (scopes.contains("COMPILE") || scopes.contains("RUNTIME")) {
                runtimeClasspath.add(entry.getKey());
            }
        }

        moduleInfo.setOutputDir(resolveMainOutputDir(ideaModule, Path.of(moduleRoot)).toString());

        moduleInfo.getSourceRoots().addAll(sourceRoots);
        moduleInfo.getTestSourceRoots().addAll(testSourceRoots);
        moduleInfo.getGeneratedSourceRoots().add(
                moduleRootPath.resolve("build/generated/sources/annotationProcessor/java/main").toAbsolutePath().normalize().toString()
        );
        moduleInfo.getGeneratedSourceRoots().add(
                moduleRootPath.resolve("build/generated/sources/annotationProcessor/java/test").toAbsolutePath().normalize().toString()
        );
        moduleInfo.getResourceRoots().addAll(resourceRoots);
        moduleInfo.getClasspath().addAll(classpath);
        moduleInfo.getRuntimeClasspath().addAll(runtimeClasspath);
        moduleInfo.getSourceJars().addAll(sourceJars);
        moduleInfo.getDependencies().addAll(dependencies);

        if (ideaModule.getGradleProject() != null) {
            for (GradleTask task : ideaModule.getGradleProject().getTasks()) {
                String group = task.getGroup() != null && !task.getGroup().isBlank() ? task.getGroup() : "other";
                moduleInfo.getTasks().add(new BuildTaskInfo(
                        task.getName(),
                        task.getPath(),
                        group,
                        task.getDescription()
                ));
            }
        }
        return moduleInfo;
    }

    private static Path resolveMainOutputDir(IdeaModule ideaModule, Path moduleRoot) {
        if (ideaModule.getCompilerOutput() != null
                && ideaModule.getCompilerOutput().getOutputDir() != null) {
            return ideaModule.getCompilerOutput().getOutputDir().toPath()
                    .toAbsolutePath().normalize();
        }

        Path buildDir = moduleRoot.resolve("build");
        if (ideaModule.getGradleProject() != null) {
            try {
                File configuredBuildDir = ideaModule.getGradleProject().getBuildDirectory();
                if (configuredBuildDir != null) {
                    buildDir = configuredBuildDir.toPath().toAbsolutePath().normalize();
                }
            } catch (UnsupportedMethodException ignored) {
                // Older Gradle tooling models may not expose buildDirectory.
            }
        }
        return buildDir.resolve("classes/java/main");
    }

    private static void addExistingOrDeclaredDir(Set<String> target, File dir) {
        if (dir != null && dir.exists()) {
            target.add(dir.toPath().toAbsolutePath().normalize().toString());
        }
    }
}
