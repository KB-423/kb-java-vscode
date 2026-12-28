package dev.kblang.gradle;

import com.android.builder.model.v2.ide.AndroidArtifact;
import com.android.builder.model.v2.ide.AndroidLibraryData;
import com.android.builder.model.v2.ide.ArtifactDependencies;
import com.android.builder.model.v2.ide.BasicVariant;
import com.android.builder.model.v2.ide.GraphItem;
import com.android.builder.model.v2.ide.JavaArtifact;
import com.android.builder.model.v2.ide.Library;
import com.android.builder.model.v2.ide.LibraryType;
import com.android.builder.model.v2.ide.SourceProvider;
import com.android.builder.model.v2.ide.SourceSetContainer;
import com.android.builder.model.v2.ide.UnresolvedDependency;
import com.android.builder.model.v2.ide.Variant;
import com.android.builder.model.v2.models.AndroidProject;
import com.android.builder.model.v2.models.BasicAndroidProject;
import com.android.builder.model.v2.models.ModelBuilderParameter;
import com.android.builder.model.v2.models.VariantDependencies;
import org.gradle.tooling.BuildAction;
import org.gradle.tooling.BuildController;
import org.gradle.tooling.model.GradleProject;
import org.gradle.tooling.model.GradleTask;
import org.gradle.tooling.model.gradle.BasicGradleProject;
import org.gradle.tooling.model.gradle.GradleBuild;
import org.gradle.tooling.model.idea.IdeaDependency;
import org.gradle.tooling.model.idea.IdeaModule;
import org.gradle.tooling.model.idea.IdeaProject;
import org.gradle.tooling.model.idea.IdeaSingleEntryLibraryDependency;

import java.io.File;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Fetches authoritative JVM and Android build models in one Gradle daemon session.
 */
public final class KbImportBuildAction implements BuildAction<KbImportBuildAction.Result>, Serializable {
    private final Map<String, String> selectedVariants;

    public KbImportBuildAction(Map<String, String> selectedVariants) {
        this.selectedVariants = selectedVariants != null
                ? new LinkedHashMap<>(selectedVariants)
                : Map.of();
    }

    @Override
    public Result execute(BuildController controller) {
        GradleBuild build = controller.getBuildModel();
        Map<String, ProjectRaw> projects = new LinkedHashMap<>();
        Map<String, String> jvmJsonByPath = new LinkedHashMap<>();
        Map<String, AndroidRaw> androidByPath = new LinkedHashMap<>();
        Set<String> scriptClasspath = new LinkedHashSet<>();
        List<String> configurationErrors = new ArrayList<>();

        Set<String> visitedBuildDirs = new LinkedHashSet<>();
        collectBuild(
                controller, build, "", visitedBuildDirs,
                projects, jvmJsonByPath, androidByPath, scriptClasspath, configurationErrors
        );

        // The IDEA model also carries the Java language level for pure Android builds.
        IdeaSnapshot idea = readIdea(controller);
        return new Result(projects, jvmJsonByPath, androidByPath, idea, scriptClasspath, configurationErrors);
    }

    private void collectBuild(
            BuildController controller,
            GradleBuild build,
            String buildPrefix,
            Set<String> visitedBuildDirs,
            Map<String, ProjectRaw> projects,
            Map<String, String> jvmJsonByPath,
            Map<String, AndroidRaw> androidByPath,
            Set<String> scriptClasspath,
            List<String> configurationErrors
    ) {
        if (build == null || build.getBuildIdentifier() == null
                || build.getBuildIdentifier().getRootDir() == null) {
            return;
        }
        String rootDirKey = absolute(build.getBuildIdentifier().getRootDir());
        if (!visitedBuildDirs.add(rootDirKey)) {
            return;
        }

        // GradleProject is a root-scoped hierarchical model per build.
        Map<String, GradleProject> gradleProjectsByPath = new LinkedHashMap<>();
        try {
            GradleProject rootGradleProject = buildPrefix.isEmpty()
                    ? controller.findModel(GradleProject.class)
                    : controller.findModel(build.getRootProject(), GradleProject.class);
            indexGradleProjects(rootGradleProject, gradleProjectsByPath);
        } catch (Exception error) {
            String fullError = extractFullErrorMessage(error);
            System.err.println("[kb-gradle-server] Root GradleProject model lookup failed ("
                    + (buildPrefix.isEmpty() ? ":" : buildPrefix) + "):\n" + fullError);
            if (fullError != null && !fullError.isBlank() && !configurationErrors.contains(fullError)) {
                configurationErrors.add(fullError);
            }
            // Project configuration itself failed; skip per-subproject model lookups to avoid
            // triggering redundant doomed calls and flooding stderr with duplicate daemon traces.
            return;
        }

        for (BasicGradleProject project : build.getProjects()) {
            String key = buildPrefix.isEmpty()
                    ? project.getPath()
                    : (":".equals(project.getPath()) ? buildPrefix : buildPrefix + project.getPath());
            ProjectRaw projectRaw = new ProjectRaw();
            projectRaw.path = key;
            projectRaw.name = buildPrefix.isEmpty()
                    ? project.getName()
                    : (buildPrefix.substring(1) + ":" + project.getName());
            projectRaw.projectDir = absolute(project.getProjectDirectory());
            GradleProject gradleProject = gradleProjectsByPath.get(project.getPath());
            if (gradleProject != null) {
                for (GradleTask task : gradleProject.getTasks()) {
                    TaskRaw taskRaw = new TaskRaw();
                    taskRaw.name = task.getName();
                    taskRaw.path = buildPrefix.isEmpty() ? task.getPath() : buildPrefix + task.getPath();
                    taskRaw.group = task.getGroup();
                    taskRaw.description = task.getDescription();
                    projectRaw.tasks.add(taskRaw);
                }
            }
            projects.put(key, projectRaw);

            KbScriptClasspathModel classpathModel = find(
                    controller, project, KbScriptClasspathModel.class, null
            );
            if (classpathModel != null && classpathModel.getScriptClasspath() != null) {
                scriptClasspath.addAll(classpathModel.getScriptClasspath());
            }
            AndroidRaw android = readAndroid(controller, project, configurationErrors);
            if (android != null) {
                android.projectPath = key;
                androidByPath.put(key, android);
            }
            KbProjectJsonModel jsonModel = find(
                    controller, project, KbProjectJsonModel.class,
                    android != null ? null : configurationErrors
            );
            if (jsonModel != null && jsonModel.getJson() != null) {
                jvmJsonByPath.put(key, jsonModel.getJson());
            }
        }

        // Recursively collect composite included builds (`includeBuild(...)`)
        Collection<? extends GradleBuild> includedBuilds = safeCall(build::getIncludedBuilds, List.of());
        if (includedBuilds != null) {
            for (GradleBuild included : includedBuilds) {
                if (included == null || included.getRootProject() == null) {
                    continue;
                }
                String includedName = included.getRootProject().getName();
                String nextPrefix = (includedName != null && !includedName.isBlank())
                        ? (buildPrefix + ":" + includedName)
                        : buildPrefix;
                collectBuild(
                        controller, included, nextPrefix, visitedBuildDirs,
                        projects, jvmJsonByPath, androidByPath, scriptClasspath, configurationErrors
                );
            }
        }
    }

    private AndroidRaw readAndroid(
            BuildController controller,
            BasicGradleProject project,
            List<String> configurationErrors
    ) {
        BasicAndroidProject basic;
        try {
            basic = controller.findModel(project, BasicAndroidProject.class);
        } catch (Exception error) {
            System.err.println("[kb-gradle-server] AGP model lookup failed for "
                    + project.getPath() + ": " + extractFullErrorMessage(error));
            return null;
        }
        if (basic == null) {
            return null;
        }
        AndroidProject android = find(controller, project, AndroidProject.class, configurationErrors);
        AndroidRaw raw = new AndroidRaw();
        raw.projectPath = project.getPath();
        raw.projectDir = absolute(project.getProjectDirectory());
        raw.buildFolder = absolute(basic.getBuildFolder());
        for (File file : basic.getBootClasspath()) {
            raw.bootClasspath.add(absolute(file));
        }

        String activeVariant = pickVariant(project.getPath(), android);
        raw.activeVariant = activeVariant;
        if (android != null && android.getJavaCompileOptions() != null) {
            raw.javaTargetVersion = android.getJavaCompileOptions().getTargetCompatibility();
        }
        Variant variant = findVariant(android, activeVariant);
        BasicVariant basicVariant = findBasicVariant(basic, activeVariant);
        if (android != null) {
            android.getVariants().forEach(candidate -> raw.availableVariants.add(candidate.getName()));
        }
        addSourceSetContainer(raw, basic.getMainSourceSet());
        if (basicVariant != null) {
            addMatchingSourceSets(raw, basic, basicVariant);
        }

        if (variant != null) {
            addAndroidArtifact(
                    raw.classesDirs,
                    raw.generatedSourceDirs,
                    raw.generatedClasspath,
                    raw.resourceDirs,
                    variant.getMainArtifact()
            );
            Map<String, JavaArtifact> hostTestArtifacts = safeCall(variant::getHostTestArtifacts, Map.of());
            if (hostTestArtifacts != null && !hostTestArtifacts.isEmpty()) {
                hostTestArtifacts.forEach((name, artifact) ->
                        addJavaArtifact(
                                raw.testClassesDirs,
                                raw.testGeneratedSourceDirs,
                                raw.testGeneratedClasspath,
                                raw.testOutputResourceDirs,
                                artifact
                        ));
            } else {
                JavaArtifact unitTestArtifact = safeCall(variant::getUnitTestArtifact, null);
                addJavaArtifact(
                        raw.testClassesDirs,
                        raw.testGeneratedSourceDirs,
                        raw.testGeneratedClasspath,
                        raw.testOutputResourceDirs,
                        unitTestArtifact
                );
            }
            Map<String, AndroidArtifact> deviceTestArtifacts = safeCall(variant::getDeviceTestArtifacts, Map.of());
            if (deviceTestArtifacts != null && !deviceTestArtifacts.isEmpty()) {
                deviceTestArtifacts.forEach((name, artifact) ->
                        addAndroidArtifact(
                                raw.testClassesDirs,
                                raw.testGeneratedSourceDirs,
                                raw.testGeneratedClasspath,
                                raw.testOutputResourceDirs,
                                artifact
                        ));
            } else {
                AndroidArtifact androidTestArtifact = safeCall(variant::getAndroidTestArtifact, null);
                addAndroidArtifact(
                        raw.testClassesDirs,
                        raw.testGeneratedSourceDirs,
                        raw.testGeneratedClasspath,
                        raw.testOutputResourceDirs,
                        androidTestArtifact
                );
            }
        }

        if (variant != null) {
            VariantDependencies dependencies = findVariantDependencies(
                    controller, project, activeVariant
            );
            if (dependencies != null) {
                raw.dependencies.addAll(readVariantDependencies(dependencies));
            }
        }
        return raw;
    }

    private static void addSourceSetContainer(AndroidRaw raw, SourceSetContainer container) {
        if (container == null) {
            return;
        }
        addSourceProvider(raw.mainSourceDirs, raw.mainResourceDirs, container.getSourceProvider());
        addSourceProvider(raw.testSourceDirs, raw.testResourceDirs,
                safeCall(container::getUnitTestSourceProvider, null));
        addSourceProvider(raw.testSourceDirs, raw.testResourceDirs,
                safeCall(container::getAndroidTestSourceProvider, null));
        Map<String, SourceProvider> hostProviders = safeCall(container::getHostTestSourceProviders, Map.of());
        if (hostProviders != null) {
            hostProviders.values().forEach(provider ->
                    addSourceProvider(raw.testSourceDirs, raw.testResourceDirs, provider));
        }
        Map<String, SourceProvider> deviceProviders = safeCall(container::getDeviceTestSourceProviders, Map.of());
        if (deviceProviders != null) {
            deviceProviders.values().forEach(provider ->
                    addSourceProvider(raw.testSourceDirs, raw.testResourceDirs, provider));
        }
    }

    private static void addMatchingSourceSets(
            AndroidRaw raw,
            BasicAndroidProject basic,
            BasicVariant variant
    ) {
        String buildType = variant.getBuildType();
        if (buildType != null) {
            for (SourceSetContainer sourceSets : basic.getBuildTypeSourceSets()) {
                if (sourceSets.getSourceProvider() != null
                        && buildType.equals(sourceSets.getSourceProvider().getName())) {
                    addSourceSetContainer(raw, sourceSets);
                }
            }
        }
        for (SourceSetContainer sourceSets : basic.getProductFlavorSourceSets()) {
            if (sourceSets.getSourceProvider() != null
                    && variant.getProductFlavors().contains(sourceSets.getSourceProvider().getName())) {
                addSourceSetContainer(raw, sourceSets);
            }
        }
    }

    private static void addSourceProvider(
            List<String> sources,
            List<String> resources,
            SourceProvider provider
    ) {
        if (provider == null) {
            return;
        }
        for (File file : provider.getJavaDirectories()) {
            sources.add(absolute(file));
        }
        for (File file : provider.getKotlinDirectories()) {
            sources.add(absolute(file));
        }
        for (File file : provider.getResourcesDirectories()) {
            resources.add(absolute(file));
        }
    }

    private static void addAndroidArtifact(
            List<String> classesDirs,
            List<String> generatedSourceDirs,
            List<String> generatedClasspath,
            List<String> resourceDirs,
            AndroidArtifact artifact
    ) {
        if (artifact == null) {
            return;
        }
        for (File file : artifact.getClassesFolders()) {
            classesDirs.add(absolute(file));
        }
        for (File file : artifact.getGeneratedSourceFolders()) {
            generatedSourceDirs.add(absolute(file));
        }
        for (File file : artifact.getGeneratedClassPaths().values()) {
            generatedClasspath.add(absolute(file));
        }
    }

    private static void addJavaArtifact(
            List<String> classesDirs,
            List<String> generatedSourceDirs,
            List<String> generatedClasspath,
            List<String> resourceDirs,
            JavaArtifact artifact
    ) {
        if (artifact == null) {
            return;
        }
        for (File file : artifact.getClassesFolders()) {
            classesDirs.add(absolute(file));
        }
        for (File file : artifact.getGeneratedSourceFolders()) {
            generatedSourceDirs.add(absolute(file));
        }
        for (File file : artifact.getGeneratedClassPaths().values()) {
            generatedClasspath.add(absolute(file));
        }
        if (artifact.getRuntimeResourceFolder() != null) {
            resourceDirs.add(absolute(artifact.getRuntimeResourceFolder()));
        }
    }

    private static VariantDependencies findVariantDependencies(
            BuildController controller,
            BasicGradleProject project,
            String variant
    ) {
        if (variant == null) {
            return null;
        }
        try {
            return controller.findModel(
                    project,
                    VariantDependencies.class,
                    ModelBuilderParameter.class,
                    parameter -> {
                        parameter.setVariantName(variant);
                        safeRun(() -> parameter.setDontBuildRuntimeClasspath(false));
                        safeRun(() -> parameter.setDontBuildUnitTestRuntimeClasspath(false));
                        safeRun(() -> parameter.setDontBuildAndroidTestRuntimeClasspath(false));
                        safeRun(() -> parameter.setDontBuildScreenshotTestRuntimeClasspath(false));
                        safeRun(() -> parameter.setDontBuildTestFixtureRuntimeClasspath(false));
                        safeRun(() -> parameter.setDontBuildHostTestRuntimeClasspath(Map.of()));
                        safeRun(() -> parameter.setAdditionalArtifactsInModel(false));
                    }
            );
        } catch (Exception error) {
            System.err.println("[kb-gradle-server] AGP dependency model lookup failed for "
                    + project.getPath() + " (" + variant + "): " + extractFullErrorMessage(error));
            return null;
        }
    }

    private static List<AndroidDependencyRaw> readVariantDependencies(
            VariantDependencies dependencies
    ) {
        Map<String, AndroidDependencyRaw> result = new LinkedHashMap<>();
        Map<String, Library> libraries = dependencies.getLibraries();
        collectArtifactDependencies(
                dependencies.getMainArtifact(), libraries, result, "compile", "runtime"
        );
        Map<String, ArtifactDependencies> hostTests = safeCall(dependencies::getHostTestArtifacts, Map.of());
        if (hostTests != null) {
            hostTests.forEach((name, artifact) ->
                    collectArtifactDependencies(
                            artifact, libraries, result, "testCompile:" + name, "testRuntime:" + name
                    ));
        }
        Map<String, ArtifactDependencies> deviceTests = safeCall(dependencies::getDeviceTestArtifacts, Map.of());
        if (deviceTests != null) {
            deviceTests.forEach((name, artifact) ->
                    collectArtifactDependencies(
                            artifact, libraries, result, "androidTestCompile:" + name,
                            "androidTestRuntime:" + name
                    ));
        }
        collectArtifactDependencies(
                safeCall(dependencies::getUnitTestArtifact, null), libraries, result,
                "unitTestCompile", "unitTestRuntime"
        );
        collectArtifactDependencies(
                safeCall(dependencies::getAndroidTestArtifact, null), libraries, result,
                "androidTestCompile", "androidTestRuntime"
        );
        return new ArrayList<>(result.values());
    }

    private static void collectArtifactDependencies(
            ArtifactDependencies dependencies,
            Map<String, Library> libraries,
            Map<String, AndroidDependencyRaw> result,
            String compileConfiguration,
            String runtimeConfiguration
    ) {
        if (dependencies == null) {
            return;
        }
        Set<String> compileVisited = new LinkedHashSet<>();
        Set<String> runtimeVisited = new LinkedHashSet<>();
        walkGraph(dependencies.getCompileDependencies(), libraries, result,
                compileVisited, compileConfiguration, 0, true);
        walkGraph(dependencies.getRuntimeDependencies(), libraries, result,
                runtimeVisited, runtimeConfiguration, 0, false);
        for (UnresolvedDependency unresolved : dependencies.getUnresolvedDependencies()) {
            AndroidDependencyRaw raw = new AndroidDependencyRaw();
            raw.name = unresolved.getName();
            raw.unresolvedReason = unresolved.getCause();
            raw.configurationName = compileConfiguration;
            result.put("unresolved:" + unresolved.getName(), raw);
        }
    }

    private static void walkGraph(
            Collection<GraphItem> roots,
            Map<String, Library> libraries,
            Map<String, AndroidDependencyRaw> result,
            Set<String> visited,
            String configurationName,
            int depth,
            boolean compile
    ) {
        for (GraphItem item : roots) {
            if (item == null || !visited.add(item.getKey())) {
                continue;
            }
            Library library = libraries.get(item.getKey());
            if (library != null) {
                AndroidDependencyRaw raw = result.computeIfAbsent(
                        dependencyIdentity(library),
                        ignored -> toDependency(library)
                );
                raw.direct = raw.direct || depth == 0;
                raw.depth = Math.min(raw.depth, depth);
                if (compile) {
                    raw.compileConfigurations.add(configurationName);
                } else {
                    raw.runtimeConfigurations.add(configurationName);
                }
            }
            walkGraph(item.getDependencies(), libraries, result, visited,
                    configurationName, depth + 1, compile);
        }
    }

    private static String dependencyIdentity(Library library) {
        if (library.getProjectInfo() != null) {
            return "project:" + library.getProjectInfo().getProjectPath();
        }
        if (library.getLibraryInfo() != null) {
            var info = library.getLibraryInfo();
            return "module:" + info.getGroup() + ":" + info.getName() + ":" + info.getVersion();
        }
        if (library.getArtifact() != null) {
            return "file:" + absolute(library.getArtifact());
        }
        return "library:" + library.getKey();
    }

    private static AndroidDependencyRaw toDependency(Library library) {
        AndroidDependencyRaw raw = new AndroidDependencyRaw();
        raw.libraryKey = library.getKey();
        raw.depth = Integer.MAX_VALUE;
        if (library.getLibraryInfo() != null) {
            raw.groupId = library.getLibraryInfo().getGroup();
            raw.artifactId = library.getLibraryInfo().getName();
            raw.version = library.getLibraryInfo().getVersion();
        }
        File singleSrcJar = safeCall(library::getSrcJar, null);
        if (singleSrcJar != null) {
            raw.sourceJar = absolute(singleSrcJar);
            raw.sourceJars.add(raw.sourceJar);
        }
        Collection<File> multiSrcJars = safeCall(library::getSrcJars, List.of());
        if (multiSrcJars != null) {
            for (File sourceJar : multiSrcJars) {
                raw.sourceJars.add(absolute(sourceJar));
            }
        }
        if (library.getProjectInfo() != null) {
            raw.kind = "PROJECT";
            raw.projectPath = library.getProjectInfo().getProjectPath();
            return raw;
        }
        if (library.getType() == LibraryType.ANDROID_LIBRARY
                && library.getAndroidLibraryData() != null) {
            raw.kind = "ANDROID_LIBRARY";
            AndroidLibraryData data = library.getAndroidLibraryData();
            for (File file : data.getCompileJarFiles()) {
                raw.compileFiles.add(absolute(file));
            }
            for (File file : data.getRuntimeJarFiles()) {
                raw.runtimeFiles.add(absolute(file));
            }
        } else if (library.getType() == LibraryType.JAVA_LIBRARY
                || library.getArtifact() != null) {
            raw.kind = "JAVA_LIBRARY";
            if (library.getArtifact() != null) {
                String artifact = absolute(library.getArtifact());
                raw.compileFiles.add(artifact);
                raw.runtimeFiles.add(artifact);
            }
        } else {
            raw.kind = library.getType() != null ? library.getType().name() : "UNKNOWN";
        }
        return raw;
    }

    private IdeaSnapshot readIdea(BuildController controller) {
        IdeaProject ideaProject;
        try {
            ideaProject = controller.findModel(IdeaProject.class);
        } catch (Exception e) {
            System.err.println("[kb-gradle-server] IdeaProject model unavailable: " + e.getMessage());
            return null;
        }
        if (ideaProject == null) {
            return null;
        }
        IdeaSnapshot snapshot = new IdeaSnapshot();
        if (ideaProject.getJavaLanguageSettings() != null
                && ideaProject.getJavaLanguageSettings().getTargetBytecodeVersion() != null) {
            snapshot.targetJavaVersion = ideaProject.getJavaLanguageSettings()
                    .getTargetBytecodeVersion().toString();
        }
        for (IdeaModule module : ideaProject.getModules()) {
            String projectDir = null;
            if (module.getGradleProject() != null
                    && module.getGradleProject().getProjectDirectory() != null) {
                projectDir = absolute(module.getGradleProject().getProjectDirectory());
            }
            if (projectDir == null) {
                continue;
            }
            IdeaModuleRaw raw = new IdeaModuleRaw();
            if (module.getCompilerOutput() != null) {
                raw.outputDir = absolute(module.getCompilerOutput().getOutputDir());
                raw.testOutputDir = absolute(module.getCompilerOutput().getTestOutputDir());
            }
            for (IdeaDependency dependency : module.getDependencies()) {
                if (dependency instanceof IdeaSingleEntryLibraryDependency library) {
                    String binary = absolute(library.getFile());
                    if (binary != null) {
                        raw.dependencySources.put(binary, absolute(library.getSource()));
                    }
                }
            }
            snapshot.modulesByProjectDir.put(projectDir, raw);
        }
        return snapshot;
    }

    private String pickVariant(String projectPath, AndroidProject project) {
        if (project == null || project.getVariants().isEmpty()) {
            return null;
        }
        String requested = selectedVariants.get(projectPath);
        if (requested != null) {
            for (Variant variant : project.getVariants()) {
                if (requested.equals(variant.getName())) {
                    return requested;
                }
            }
        }
        for (Variant variant : project.getVariants()) {
            if ("debug".equals(variant.getName())) {
                return "debug";
            }
        }
        return project.getVariants().iterator().next().getName();
    }

    private static Variant findVariant(AndroidProject project, String name) {
        if (project == null || name == null) {
            return null;
        }
        for (Variant variant : project.getVariants()) {
            if (name.equals(variant.getName())) {
                return variant;
            }
        }
        return null;
    }

    private static BasicVariant findBasicVariant(BasicAndroidProject project, String name) {
        if (project == null || name == null) {
            return null;
        }
        for (BasicVariant variant : project.getVariants()) {
            if (name.equals(variant.getName())) {
                return variant;
            }
        }
        return null;
    }

    private static void indexGradleProjects(
            GradleProject gradleProject,
            Map<String, GradleProject> byPath
    ) {
        if (gradleProject == null) {
            return;
        }
        String path = gradleProject.getPath();
        if (path != null) {
            byPath.put(path, gradleProject);
        }
        for (GradleProject child : gradleProject.getChildren()) {
            indexGradleProjects(child, byPath);
        }
    }

    private static <T> T find(
            BuildController controller,
            BasicGradleProject project,
            Class<T> type
    ) {
        return find(controller, project, type, null);
    }

    private static <T> T find(
            BuildController controller,
            BasicGradleProject project,
            Class<T> type,
            List<String> configurationErrors
    ) {
        try {
            return controller.findModel(project, type);
        } catch (Exception error) {
            String fullError = extractFullErrorMessage(error);
            System.err.println("[kb-gradle-server] Gradle model lookup failed for "
                    + project.getPath() + " / " + type.getSimpleName() + ":\n" + fullError);
            if (configurationErrors != null) {
                if (fullError != null && !fullError.isBlank() && !configurationErrors.contains(fullError)) {
                    configurationErrors.add(fullError);
                }
            }
            return null;
        }
    }

    private static final int MAX_ERROR_MESSAGE_LENGTH = 8_000;

    static String extractFullErrorMessage(Throwable error) {
        if (error == null) {
            return "Gradle configuration failed";
        }
        String best = null;
        int bestScore = Integer.MIN_VALUE;
        String locationHeader = null;
        Throwable cur = error;
        int depth = 0;
        while (cur != null && depth < 20) {
            String msg = cur.getMessage();
            if (msg != null && !msg.isBlank()) {
                String cleaned = msg.replace("\r\n", "\n").replace('\r', '\n').trim();
                if (locationHeader == null) {
                    for (String line : cleaned.split("\n")) {
                        String t = line.trim();
                        if (t.startsWith("Build file '")
                                || t.startsWith("Settings file '")
                                || t.startsWith("Script '")
                                || t.startsWith("build file '")) {
                            locationHeader = t;
                            break;
                        }
                    }
                }
                int score = scoreErrorMessage(cleaned, cur.getClass().getSimpleName(), depth);
                if (score >= bestScore) {
                    best = cleaned;
                    bestScore = score;
                }
            }
            cur = cur.getCause();
            depth++;
        }
        if (best == null || best.isBlank()) {
            best = error.getClass().getSimpleName();
        }
        if (locationHeader != null && !best.contains(locationHeader)
                && !best.contains("Build file '")
                && !best.contains("Settings file '")
                && !best.contains("build file '")) {
            best = locationHeader + "\n" + best;
        }
        if (best.length() > MAX_ERROR_MESSAGE_LENGTH) {
            return best.substring(0, MAX_ERROR_MESSAGE_LENGTH - 3) + "...";
        }
        return best;
    }

    private static int scoreErrorMessage(String msg, String className, int depth) {
        int score = depth;
        if (msg.contains("Script compilation error")
                || msg.contains("Unresolved reference")
                || msg.contains("e: file:")
                || msg.contains("startup failed")
                || msg.contains("UnknownPluginException")
                || msg.contains("Could not resolve")
                || msg.contains("Plugin [id:")) {
            score += 100;
        } else if (msg.contains(".gradle") || msg.contains("line:") || msg.contains("line ")) {
            score += 50;
        }
        if (msg.contains("\n")) {
            score += 10;
        }
        if (msg.startsWith("Could not fetch model of type")
                || msg.startsWith("Could not run build action")
                || msg.startsWith("A problem occurred configuring project")
                || msg.startsWith("A problem occurred evaluating")) {
            score -= 20;
        }
        if (className != null && className.contains("ScriptCompilation")) {
            score += 20;
        }
        return score;
    }

    private static String absolute(File file) {
        return file != null ? file.toPath().toAbsolutePath().normalize().toString() : null;
    }

    public static final class Result implements Serializable {
        public final Map<String, ProjectRaw> projects;
        public final Map<String, String> jvmJsonByPath;
        public final Map<String, AndroidRaw> androidByPath;
        public final IdeaSnapshot idea;
        public final Set<String> scriptClasspath;
        public final List<String> configurationErrors;

        Result(
                Map<String, ProjectRaw> projects,
                Map<String, String> jvmJsonByPath,
                Map<String, AndroidRaw> androidByPath,
                IdeaSnapshot idea,
                Set<String> scriptClasspath,
                List<String> configurationErrors
        ) {
            this.projects = projects;
            this.jvmJsonByPath = jvmJsonByPath;
            this.androidByPath = androidByPath;
            this.idea = idea;
            this.scriptClasspath = scriptClasspath;
            this.configurationErrors = configurationErrors != null ? configurationErrors : new ArrayList<>();
        }
    }

    public static final class ProjectRaw implements Serializable {
        public String path;
        public String name;
        public String projectDir;
        public List<TaskRaw> tasks = new ArrayList<>();
    }

    public static final class TaskRaw implements Serializable {
        public String name;
        public String path;
        public String group;
        public String description;
    }

    public static final class IdeaSnapshot implements Serializable {
        public String targetJavaVersion;
        public Map<String, IdeaModuleRaw> modulesByProjectDir = new LinkedHashMap<>();
    }

    public static final class IdeaModuleRaw implements Serializable {
        public String outputDir;
        public String testOutputDir;
        public Map<String, String> dependencySources = new LinkedHashMap<>();
    }

    public static final class AndroidRaw implements Serializable {
        public String projectPath;
        public String projectDir;
        public String buildFolder;
        public String activeVariant;
        public String javaTargetVersion;
        public List<String> availableVariants = new ArrayList<>();
        public List<String> bootClasspath = new ArrayList<>();
        public List<String> mainSourceDirs = new ArrayList<>();
        public List<String> mainResourceDirs = new ArrayList<>();
        public List<String> testSourceDirs = new ArrayList<>();
        public List<String> testResourceDirs = new ArrayList<>();
        public List<String> classesDirs = new ArrayList<>();
        public List<String> testClassesDirs = new ArrayList<>();
        public List<String> resourceDirs = new ArrayList<>();
        public List<String> testOutputResourceDirs = new ArrayList<>();
        public List<String> generatedClasspath = new ArrayList<>();
        public List<String> testGeneratedClasspath = new ArrayList<>();
        public List<String> generatedSourceDirs = new ArrayList<>();
        public List<String> testGeneratedSourceDirs = new ArrayList<>();
        public List<AndroidDependencyRaw> dependencies = new ArrayList<>();
    }

    private static <T> T safeCall(java.util.function.Supplier<T> call, T fallback) {
        try {
            return call.get();
        } catch (UnsupportedOperationException ignored) {
            return fallback;
        }
    }

    private static void safeRun(Runnable call) {
        try {
            call.run();
        } catch (UnsupportedOperationException ignored) {
        }
    }

    public static final class AndroidDependencyRaw implements Serializable {
        public String libraryKey;
        public String kind;
        public String groupId;
        public String artifactId;
        public String version;
        public String projectPath;
        public String sourceJar;
        public List<String> sourceJars = new ArrayList<>();
        public String configurationName;
        public String unresolvedReason;
        public String name;
        public boolean direct;
        public int depth = Integer.MAX_VALUE;
        public List<String> compileFiles = new ArrayList<>();
        public List<String> runtimeFiles = new ArrayList<>();
        public Set<String> compileConfigurations = new LinkedHashSet<>();
        public Set<String> runtimeConfigurations = new LinkedHashSet<>();
    }
}
