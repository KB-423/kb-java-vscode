package dev.kblang.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Represents a single module (or subproject) within a Java workspace.
 */
public class ModuleInfo {
    private String name;
    private String rootDir;
    private String groupId;
    private String version;
    private String packaging;
    private List<String> sourceRoots = new ArrayList<>();
    private List<String> testSourceRoots = new ArrayList<>();
    private List<String> generatedSourceRoots = new ArrayList<>();
    private List<String> testGeneratedSourceRoots = new ArrayList<>();
    private List<String> resourceRoots = new ArrayList<>();
    private List<String> classpath = new ArrayList<>();
    private List<String> runtimeClasspath = new ArrayList<>();
    private List<String> testClasspath = new ArrayList<>();
    private List<String> testRuntimeClasspath = new ArrayList<>();
    private List<String> sourceJars = new ArrayList<>();
    private List<String> annotationProcessorPath = new ArrayList<>();
    private List<String> classesDirs = new ArrayList<>();
    private List<String> testClassesDirs = new ArrayList<>();
    private String resourcesDir;
    private List<BuildTaskInfo> tasks = new ArrayList<>();
    private List<DependencyInfo> dependencies = new ArrayList<>();
    private List<PluginInfo> plugins = new ArrayList<>();
    private List<BuildDiagnosticInfo> diagnostics = new ArrayList<>();
    private String activeVariant;
    private List<String> availableVariants = new ArrayList<>();
    private List<String> languages = new ArrayList<>();
    private String outputDir;
    private GroovyDslMetadata groovyDsl;
    private String targetJavaVersion;
    private String sourceJavaVersion;
    private boolean enablePreview;
    private String kotlinLanguageVersion;
    private String kotlinJvmTarget;

    public ModuleInfo() {
    }

    public ModuleInfo(String name, String rootDir) {
        this.name = name;
        this.rootDir = rootDir;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getRootDir() {
        return rootDir;
    }

    public void setRootDir(String rootDir) {
        this.rootDir = rootDir;
    }

    public String getGroupId() {
        return groupId;
    }

    public void setGroupId(String groupId) {
        this.groupId = groupId;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public String getPackaging() {
        return packaging;
    }

    public void setPackaging(String packaging) {
        this.packaging = packaging;
    }

    public List<String> getSourceRoots() {
        return sourceRoots;
    }

    public void setSourceRoots(List<String> sourceRoots) {
        this.sourceRoots = sourceRoots != null ? sourceRoots : new ArrayList<>();
    }

    public List<String> getTestSourceRoots() {
        return testSourceRoots;
    }

    public void setTestSourceRoots(List<String> testSourceRoots) {
        this.testSourceRoots = testSourceRoots != null ? testSourceRoots : new ArrayList<>();
    }

    public List<String> getGeneratedSourceRoots() {
        return generatedSourceRoots;
    }

    public void setGeneratedSourceRoots(List<String> generatedSourceRoots) {
        this.generatedSourceRoots = generatedSourceRoots != null ? generatedSourceRoots : new ArrayList<>();
    }

    public List<String> getTestGeneratedSourceRoots() {
        return testGeneratedSourceRoots;
    }

    public void setTestGeneratedSourceRoots(List<String> testGeneratedSourceRoots) {
        this.testGeneratedSourceRoots =
                testGeneratedSourceRoots != null ? testGeneratedSourceRoots : new ArrayList<>();
    }

    public List<String> getResourceRoots() {
        return resourceRoots;
    }

    public void setResourceRoots(List<String> resourceRoots) {
        this.resourceRoots = resourceRoots != null ? resourceRoots : new ArrayList<>();
    }

    public List<String> getClasspath() {
        return classpath;
    }

    public void setClasspath(List<String> classpath) {
        this.classpath = classpath != null ? classpath : new ArrayList<>();
    }

    public List<String> getRuntimeClasspath() {
        return runtimeClasspath;
    }

    public void setRuntimeClasspath(List<String> runtimeClasspath) {
        this.runtimeClasspath = runtimeClasspath != null ? runtimeClasspath : new ArrayList<>();
    }

    public List<String> getTestClasspath() {
        return testClasspath;
    }

    public void setTestClasspath(List<String> testClasspath) {
        this.testClasspath = testClasspath != null ? testClasspath : new ArrayList<>();
    }

    public List<String> getTestRuntimeClasspath() {
        return testRuntimeClasspath;
    }

    public void setTestRuntimeClasspath(List<String> testRuntimeClasspath) {
        this.testRuntimeClasspath = testRuntimeClasspath != null ? testRuntimeClasspath : new ArrayList<>();
    }

    public List<String> getSourceJars() {
        return sourceJars;
    }

    public void setSourceJars(List<String> sourceJars) {
        this.sourceJars = sourceJars != null ? sourceJars : new ArrayList<>();
    }

    public List<String> getAnnotationProcessorPath() {
        return annotationProcessorPath;
    }

    public void setAnnotationProcessorPath(List<String> annotationProcessorPath) {
        this.annotationProcessorPath = annotationProcessorPath != null ? annotationProcessorPath : new ArrayList<>();
    }

    public List<String> getClassesDirs() {
        return classesDirs;
    }

    public void setClassesDirs(List<String> classesDirs) {
        this.classesDirs = classesDirs != null ? classesDirs : new ArrayList<>();
    }

    public List<String> getTestClassesDirs() {
        return testClassesDirs;
    }

    public void setTestClassesDirs(List<String> testClassesDirs) {
        this.testClassesDirs = testClassesDirs != null ? testClassesDirs : new ArrayList<>();
    }

    public String getResourcesDir() {
        return resourcesDir;
    }

    public void setResourcesDir(String resourcesDir) {
        this.resourcesDir = resourcesDir;
    }

    public List<BuildTaskInfo> getTasks() {
        return tasks;
    }

    public void setTasks(List<BuildTaskInfo> tasks) {
        this.tasks = tasks != null ? tasks : new ArrayList<>();
    }

    public List<DependencyInfo> getDependencies() {
        return dependencies;
    }

    public void setDependencies(List<DependencyInfo> dependencies) {
        this.dependencies = dependencies != null ? dependencies : new ArrayList<>();
    }

    public List<PluginInfo> getPlugins() {
        return plugins;
    }

    public void setPlugins(List<PluginInfo> plugins) {
        this.plugins = plugins != null ? plugins : new ArrayList<>();
    }

    public List<BuildDiagnosticInfo> getDiagnostics() {
        return diagnostics;
    }

    public void setDiagnostics(List<BuildDiagnosticInfo> diagnostics) {
        this.diagnostics = diagnostics != null ? diagnostics : new ArrayList<>();
    }

    public String getActiveVariant() {
        return activeVariant;
    }

    public void setActiveVariant(String activeVariant) {
        this.activeVariant = activeVariant;
    }

    public List<String> getAvailableVariants() {
        return availableVariants;
    }

    public void setAvailableVariants(List<String> availableVariants) {
        this.availableVariants = availableVariants != null ? availableVariants : new ArrayList<>();
    }

    public List<String> getLanguages() {
        return languages;
    }

    public void setLanguages(List<String> languages) {
        this.languages = languages != null ? languages : new ArrayList<>();
    }

    public String getOutputDir() {
        return outputDir;
    }

    public void setOutputDir(String outputDir) {
        this.outputDir = outputDir;
    }

    public GroovyDslMetadata getGroovyDsl() {
        return groovyDsl;
    }

    public void setGroovyDsl(GroovyDslMetadata groovyDsl) {
        this.groovyDsl = groovyDsl;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ModuleInfo that)) return false;
        return Objects.equals(name, that.name)
                && Objects.equals(rootDir, that.rootDir)
                && Objects.equals(groupId, that.groupId)
                && Objects.equals(version, that.version)
                && Objects.equals(packaging, that.packaging)
                && Objects.equals(sourceRoots, that.sourceRoots)
                && Objects.equals(testSourceRoots, that.testSourceRoots)
                && Objects.equals(generatedSourceRoots, that.generatedSourceRoots)
                && Objects.equals(testGeneratedSourceRoots, that.testGeneratedSourceRoots)
                && Objects.equals(resourceRoots, that.resourceRoots)
                && Objects.equals(classpath, that.classpath)
                && Objects.equals(runtimeClasspath, that.runtimeClasspath)
                && Objects.equals(testClasspath, that.testClasspath)
                && Objects.equals(testRuntimeClasspath, that.testRuntimeClasspath)
                && Objects.equals(sourceJars, that.sourceJars)
                && Objects.equals(classesDirs, that.classesDirs)
                && Objects.equals(testClassesDirs, that.testClassesDirs)
                && Objects.equals(resourcesDir, that.resourcesDir)
                && Objects.equals(annotationProcessorPath, that.annotationProcessorPath)
                && Objects.equals(tasks, that.tasks)
                && Objects.equals(dependencies, that.dependencies)
                && Objects.equals(plugins, that.plugins)
                && Objects.equals(diagnostics, that.diagnostics)
                && Objects.equals(activeVariant, that.activeVariant)
                && Objects.equals(availableVariants, that.availableVariants)
                && Objects.equals(languages, that.languages)
                && Objects.equals(outputDir, that.outputDir)
                && Objects.equals(groovyDsl, that.groovyDsl)
                && Objects.equals(targetJavaVersion, that.targetJavaVersion)
                && Objects.equals(sourceJavaVersion, that.sourceJavaVersion)
                && enablePreview == that.enablePreview
                && Objects.equals(kotlinLanguageVersion, that.kotlinLanguageVersion)
                && Objects.equals(kotlinJvmTarget, that.kotlinJvmTarget);
    }

    public String getTargetJavaVersion() {
        return targetJavaVersion;
    }

    public void setTargetJavaVersion(String targetJavaVersion) {
        this.targetJavaVersion = targetJavaVersion;
    }

    public String getSourceJavaVersion() {
        return sourceJavaVersion;
    }

    public void setSourceJavaVersion(String sourceJavaVersion) {
        this.sourceJavaVersion = sourceJavaVersion;
    }

    public boolean isEnablePreview() {
        return enablePreview;
    }

    public void setEnablePreview(boolean enablePreview) {
        this.enablePreview = enablePreview;
    }

    public String getKotlinLanguageVersion() {
        return kotlinLanguageVersion;
    }

    public void setKotlinLanguageVersion(String kotlinLanguageVersion) {
        this.kotlinLanguageVersion = kotlinLanguageVersion;
    }

    public String getKotlinJvmTarget() {
        return kotlinJvmTarget;
    }

    public void setKotlinJvmTarget(String kotlinJvmTarget) {
        this.kotlinJvmTarget = kotlinJvmTarget;
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                name,
                rootDir,
                groupId,
                version,
                packaging,
                sourceRoots,
                testSourceRoots,
                generatedSourceRoots,
                testGeneratedSourceRoots,
                resourceRoots,
                classpath,
                runtimeClasspath,
                testClasspath,
                testRuntimeClasspath,
                sourceJars,
                classesDirs,
                testClassesDirs,
                resourcesDir,
                annotationProcessorPath,
                tasks,
                dependencies,
                plugins,
                diagnostics,
                activeVariant,
                availableVariants,
                languages,
                outputDir,
                groovyDsl,
                targetJavaVersion,
                sourceJavaVersion,
                enablePreview,
                kotlinLanguageVersion,
                kotlinJvmTarget
        );
    }
}
