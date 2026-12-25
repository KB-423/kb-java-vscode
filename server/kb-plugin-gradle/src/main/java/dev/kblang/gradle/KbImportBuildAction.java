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

        // GradleProject is a root-scoped hierarchical model: controller.findModel(subproject, GradleProject.class)
        // always returns the root project (:). Fetch it once and index every child project by path.
        Map<String, GradleProject> gradleProjectsByPath = new LinkedHashMap<>();
        try {
            GradleProject rootGradleProject = controller.findModel(GradleProject.class);
            indexGradleProjects(rootGradleProject, gradleProjectsByPath);
        } catch (Exception error) {
            System.err.println("[kb-gradle-server] Root GradleProject model lookup failed: " + error.getMessage());
            error.printStackTrace(System.err);
            String summary = extractErrorSummary(error);
            if (summary != null && !summary.isBlank() && !configurationErrors.contains(summary)) {
                configurationErrors.add(summary);
            }
        }

        for (BasicGradleProject project : build.getProjects()) {
            ProjectRaw projectRaw = new ProjectRaw();
            projectRaw.path = project.getPath();
            projectRaw.name = project.getName();
            projectRaw.projectDir = absolute(project.getProjectDirectory());
            GradleProject gradleProject = gradleProjectsByPath.get(project.getPath());
            if (gradleProject != null) {
                for (GradleTask task : gradleProject.getTasks()) {
                    TaskRaw taskRaw = new TaskRaw();
                    taskRaw.name = task.getName();
                    taskRaw.path = task.getPath();
                    taskRaw.group = task.getGroup();
                    taskRaw.description = task.getDescription();
                    projectRaw.tasks.add(taskRaw);
                }
            }
            projects.put(project.getPath(), projectRaw);

            KbScriptClasspathModel classpathModel = find(
                    controller, project, KbScriptClasspathModel.class, null
            );
            if (classpathModel != null && classpathModel.getScriptClasspath() != null) {
                scriptClasspath.addAll(classpathModel.getScriptClasspath());
            }
            AndroidRaw android = readAndroid(controller, project);
            if (android != null) {
                androidByPath.put(project.getPath(), android);
                continue;
            }
            KbProjectJsonModel jsonModel = find(controller, project, KbProjectJsonModel.class, configurationErrors);
            if (jsonModel != null && jsonModel.getJson() != null) {
                jvmJsonByPath.put(project.getPath(), jsonModel.getJson());
            }
        }

        // The IDEA model also carries the Java language level for pure Android builds.
        IdeaSnapshot idea = readIdea(controller);
        return new Result(projects, jvmJsonByPath, androidByPath, idea, scriptClasspath, configurationErrors);
    }

    private AndroidRaw readAndroid(BuildController controller, BasicGradleProject project) {
        BasicAndroidProject basic;
        try {
            basic = controller.findModel(project, BasicAndroidProject.class);
        } catch (Exception error) {
            System.err.println("[kb-gradle-server] AGP model lookup failed for "
                    + project.getPath() + ": " + error.getMessage());
            error.printStackTrace(System.err);
            return null;
        }
        if (basic == null) {
            return null;
        }
        AndroidProject android = find(controller, project, AndroidProject.class);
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
        addSourceProvider(raw.mainSourceDirs, raw.mainResourceDirs,
                basic.getMainSourceSet() != null ? basic.getMainSourceSet().getSourceProvider() : null);
        if (basic.getMainSourceSet() != null) {
            addSourceProvider(raw.testSourceDirs, raw.testResourceDirs,
                    basic.getMainSourceSet().getUnitTestSourceProvider());
            addSourceProvider(raw.testSourceDirs, raw.testResourceDirs,
                    basic.getMainSourceSet().getAndroidTestSourceProvider());
            basic.getMainSourceSet().getHostTestSourceProviders().values().forEach(provider ->
                    addSourceProvider(raw.testSourceDirs, raw.testResourceDirs, provider));
            basic.getMainSourceSet().getDeviceTestSourceProviders().values().forEach(provider ->
                    addSourceProvider(raw.testSourceDirs, raw.testResourceDirs, provider));
        }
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
            addJavaArtifact(
                    raw.testClassesDirs,
                    raw.testGeneratedSourceDirs,
                    raw.testGeneratedClasspath,
                    raw.testOutputResourceDirs,
                    variant.getUnitTestArtifact()
            );
            variant.getHostTestArtifacts().forEach((name, artifact) ->
                    addJavaArtifact(
                            raw.testClassesDirs,
                            raw.testGeneratedSourceDirs,
                            raw.testGeneratedClasspath,
                            raw.testOutputResourceDirs,
                            artifact
                    ));
            variant.getDeviceTestArtifacts().forEach((name, artifact) ->
                    addAndroidArtifact(
                            raw.testClassesDirs,
                            raw.testGeneratedSourceDirs,
                            raw.testGeneratedClasspath,
                            raw.testOutputResourceDirs,
                            artifact
                    ));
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

    private static void addMatchingSourceSets(
            AndroidRaw raw,
            BasicAndroidProject basic,
            BasicVariant variant
    ) {
        for (SourceSetContainer sourceSets : basic.getBuildTypeSourceSets()) {
            if (sourceSets.getSourceProvider() != null
                    && variant.getBuildType().equals(sourceSets.getSourceProvider().getName())) {
                addSourceProvider(raw.mainSourceDirs, raw.mainResourceDirs,
                        sourceSets.getSourceProvider());
            }
        }
        for (SourceSetContainer sourceSets : basic.getProductFlavorSourceSets()) {
            if (sourceSets.getSourceProvider() != null
                    && variant.getProductFlavors().contains(sourceSets.getSourceProvider().getName())) {
                addSourceProvider(raw.mainSourceDirs, raw.mainResourceDirs,
                        sourceSets.getSourceProvider());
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
                        parameter.setDontBuildRuntimeClasspath(false);
                        parameter.setDontBuildUnitTestRuntimeClasspath(false);
                        parameter.setDontBuildAndroidTestRuntimeClasspath(false);
                        parameter.setDontBuildScreenshotTestRuntimeClasspath(false);
                        parameter.setDontBuildTestFixtureRuntimeClasspath(false);
                        parameter.setDontBuildHostTestRuntimeClasspath(Map.of());
                        parameter.setAdditionalArtifactsInModel(false);
                    }
            );
        } catch (Exception error) {
            System.err.println("[kb-gradle-server] AGP dependency model lookup failed for "
                    + project.getPath() + " (" + variant + "): " + error.getMessage());
            error.printStackTrace(System.err);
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
        dependencies.getHostTestArtifacts().forEach((name, artifact) ->
                collectArtifactDependencies(
                        artifact, libraries, result, "testCompile:" + name, "testRuntime:" + name
                ));
        dependencies.getDeviceTestArtifacts().forEach((name, artifact) ->
                collectArtifactDependencies(
                        artifact, libraries, result, "androidTestCompile:" + name,
                        "androidTestRuntime:" + name
                ));
        collectArtifactDependencies(
                dependencies.getUnitTestArtifact(), libraries, result,
                "unitTestCompile", "unitTestRuntime"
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
        if (library.getSrcJar() != null) {
            raw.sourceJar = absolute(library.getSrcJar());
            raw.sourceJars.add(raw.sourceJar);
        }
        for (File sourceJar : library.getSrcJars()) {
            raw.sourceJars.add(absolute(sourceJar));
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
        } catch (Exception ignored) {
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
            System.err.println("[kb-gradle-server] Gradle model lookup failed for "
                    + project.getPath() + " / " + type.getSimpleName() + ": "
                    + error.getMessage());
            error.printStackTrace(System.err);
            if (configurationErrors != null) {
                String summary = extractErrorSummary(error);
                if (summary != null && !summary.isBlank() && !configurationErrors.contains(summary)) {
                    configurationErrors.add(summary);
                }
            }
            return null;
        }
    }

    private static String extractErrorSummary(Throwable error) {
        String best = null;
        Throwable cur = error;
        int depth = 0;
        while (cur != null && depth < 16) {
            String msg = cur.getMessage();
            if (msg != null && !msg.isBlank()) {
                String cleaned = msg.replace('\r', '\n').trim();
                if (cleaned.contains(".gradle") || cleaned.contains("ScriptCompilation") || cleaned.contains("line ")) {
                    best = firstLines(cleaned);
                } else if (best == null || !best.contains(".gradle")) {
                    best = firstLines(cleaned);
                }
            }
            cur = cur.getCause();
            depth++;
        }
        return best != null ? best : (error != null ? error.getClass().getSimpleName() : "Gradle configuration failed");
    }

    private static String firstLines(String text) {
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" | ");
            sb.append(t);
            if (++count >= 2) break;
        }
        return sb.toString();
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
