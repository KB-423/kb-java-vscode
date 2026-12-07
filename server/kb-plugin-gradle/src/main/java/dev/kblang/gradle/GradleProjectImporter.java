package dev.kblang.gradle;

import dev.kblang.api.BuildTaskInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.ProjectImporter;
import dev.kblang.api.WorkspaceContext;
import org.gradle.tooling.GradleConnector;
import org.gradle.tooling.ProjectConnection;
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
import java.util.LinkedHashSet;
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
        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        WorkspaceContext context = new WorkspaceContext(
                normalizedRoot.toString(),
                normalizedRoot.toString(),
                getBuildTool()
        );

        GradleConnector connector = GradleConnector.newConnector()
                .forProjectDirectory(normalizedRoot.toFile());

        try (ProjectConnection connection = connector.connect()) {
            IdeaProject ideaProject = connection.model(IdeaProject.class).get();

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

        context.getScriptClasspath().addAll(discoverGradleScriptClasspath(normalizedRoot));
        return context;
    }

    private static Set<String> discoverGradleScriptClasspath(Path rootDir) {
        Set<String> jars = new LinkedHashSet<>();
        String gradleVersion = readWrapperGradleVersion(rootDir);
        Path gradleHome = Path.of(System.getProperty("user.home"), ".gradle");

        // 1. Generated Gradle API JAR (contains Project, JavaCompile, Kotlin DSL extensions, etc.)
        if (gradleVersion != null) {
            Path genApi = gradleHome.resolve("caches").resolve(gradleVersion)
                    .resolve("generated-gradle-jars").resolve("gradle-api-" + gradleVersion + ".jar");
            if (Files.isRegularFile(genApi)) {
                jars.add(genApi.toAbsolutePath().normalize().toString());
            }
            // 2. Gradle distribution lib/*.jar (gradle-kotlin-dsl, gradle-core-api, kotlin-stdlib, etc.)
            Path distsDir = gradleHome.resolve("wrapper/dists");
            if (Files.isDirectory(distsDir)) {
                try (var stream = Files.walk(distsDir, 5)) {
                    stream.filter(Files::isRegularFile)
                            .filter(p -> p.toString().contains("gradle-" + gradleVersion))
                            .filter(p -> p.getFileName().toString().endsWith(".jar"))
                            .filter(p -> p.getParent() != null && "lib".equals(p.getParent().getFileName().toString()))
                            .forEach(p -> jars.add(p.toAbsolutePath().normalize().toString()));
                } catch (Exception ignored) {
                }
            }
        }
        return jars;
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
        } catch (Exception ignored) {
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

        Set<String> sourceRoots = new LinkedHashSet<>();
        Set<String> testSourceRoots = new LinkedHashSet<>();
        Set<String> resourceRoots = new LinkedHashSet<>();
        Set<String> classpath = new LinkedHashSet<>();
        Set<String> sourceJars = new LinkedHashSet<>();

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

        for (IdeaDependency dep : ideaModule.getDependencies()) {
            if (dep instanceof IdeaSingleEntryLibraryDependency libDep) {
                File bin = libDep.getFile();
                if (bin != null && bin.exists()) {
                    classpath.add(bin.toPath().toAbsolutePath().normalize().toString());
                }
                File src = libDep.getSource();
                if (src != null && src.exists()) {
                    sourceJars.add(src.toPath().toAbsolutePath().normalize().toString());
                }
            }
        }

        if (ideaModule.getCompilerOutput() != null && ideaModule.getCompilerOutput().getOutputDir() != null) {
            moduleInfo.setOutputDir(
                    ideaModule.getCompilerOutput().getOutputDir().toPath().toAbsolutePath().normalize().toString()
            );
        }

        moduleInfo.getSourceRoots().addAll(sourceRoots);
        moduleInfo.getTestSourceRoots().addAll(testSourceRoots);
        moduleInfo.getResourceRoots().addAll(resourceRoots);
        moduleInfo.getClasspath().addAll(classpath);
        moduleInfo.getSourceJars().addAll(sourceJars);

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

    private static void addExistingOrDeclaredDir(Set<String> target, File dir) {
        if (dir != null && dir.exists()) {
            target.add(dir.toPath().toAbsolutePath().normalize().toString());
        }
    }
}
