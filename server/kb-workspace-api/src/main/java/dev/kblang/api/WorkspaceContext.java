package dev.kblang.api;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Canonical workspace context exchanged between build analyzers, VS Code extensions,
 * and {@code kb-java-server}.
 */
public class WorkspaceContext {
    private String workspaceId;
    private String projectRoot;
    private String buildTool;
    private String targetJavaVersion;
    private List<ModuleInfo> modules = new ArrayList<>();
    private List<String> scriptClasspath = new ArrayList<>();
    private Map<String, KotlinDslScriptInfo> kotlinDslScripts = new LinkedHashMap<>();
    private List<String> availableProfiles = new ArrayList<>();
    private List<String> activeProfiles = new ArrayList<>();
    private String effectiveLocalRepository;
    private List<RepositoryInfo> repositories = new ArrayList<>();
    private boolean fromCache;
    private long importDurationMs;
    private boolean stale;
    private String syncError;
    private long lastSyncedAtEpochMs;

    public WorkspaceContext() {
    }

    public WorkspaceContext(String workspaceId, String projectRoot, String buildTool) {
        this.workspaceId = workspaceId;
        this.projectRoot = projectRoot;
        this.buildTool = buildTool;
    }

    public String getWorkspaceId() {
        return workspaceId;
    }

    public void setWorkspaceId(String workspaceId) {
        this.workspaceId = workspaceId;
    }

    public String getProjectRoot() {
        return projectRoot;
    }

    public void setProjectRoot(String projectRoot) {
        this.projectRoot = projectRoot;
    }

    public String getBuildTool() {
        return buildTool;
    }

    public void setBuildTool(String buildTool) {
        this.buildTool = buildTool;
    }

    public String getTargetJavaVersion() {
        return targetJavaVersion;
    }

    public void setTargetJavaVersion(String targetJavaVersion) {
        this.targetJavaVersion = targetJavaVersion;
    }

    public List<ModuleInfo> getModules() {
        return modules;
    }

    public void setModules(List<ModuleInfo> modules) {
        this.modules = modules != null ? modules : new ArrayList<>();
    }

    public List<String> getScriptClasspath() {
        return scriptClasspath;
    }

    public void setScriptClasspath(List<String> scriptClasspath) {
        this.scriptClasspath = scriptClasspath != null ? scriptClasspath : new ArrayList<>();
    }

    public Map<String, KotlinDslScriptInfo> getKotlinDslScripts() {
        return kotlinDslScripts;
    }

    public void setKotlinDslScripts(Map<String, KotlinDslScriptInfo> kotlinDslScripts) {
        this.kotlinDslScripts = kotlinDslScripts != null ? kotlinDslScripts : new LinkedHashMap<>();
    }

    public List<String> getAvailableProfiles() {
        return availableProfiles;
    }

    public void setAvailableProfiles(List<String> availableProfiles) {
        this.availableProfiles = availableProfiles != null ? availableProfiles : new ArrayList<>();
    }

    public List<String> getActiveProfiles() {
        return activeProfiles;
    }

    public void setActiveProfiles(List<String> activeProfiles) {
        this.activeProfiles = activeProfiles != null ? activeProfiles : new ArrayList<>();
    }

    public String getEffectiveLocalRepository() {
        return effectiveLocalRepository;
    }

    public void setEffectiveLocalRepository(String effectiveLocalRepository) {
        this.effectiveLocalRepository = effectiveLocalRepository;
    }

    public List<RepositoryInfo> getRepositories() {
        return repositories;
    }

    public void setRepositories(List<RepositoryInfo> repositories) {
        this.repositories = repositories != null ? repositories : new ArrayList<>();
    }

    public boolean isFromCache() {
        return fromCache;
    }

    public void setFromCache(boolean fromCache) {
        this.fromCache = fromCache;
    }

    public long getImportDurationMs() {
        return importDurationMs;
    }

    public void setImportDurationMs(long importDurationMs) {
        this.importDurationMs = importDurationMs;
    }

    public boolean isStale() {
        return stale;
    }

    public void setStale(boolean stale) {
        this.stale = stale;
    }

    public String getSyncError() {
        return syncError;
    }

    public void setSyncError(String syncError) {
        this.syncError = syncError;
    }

    public long getLastSyncedAtEpochMs() {
        return lastSyncedAtEpochMs;
    }

    public void setLastSyncedAtEpochMs(long lastSyncedAtEpochMs) {
        this.lastSyncedAtEpochMs = lastSyncedAtEpochMs;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof WorkspaceContext that)) return false;
        return Objects.equals(workspaceId, that.workspaceId)
                && Objects.equals(projectRoot, that.projectRoot)
                && Objects.equals(buildTool, that.buildTool)
                && Objects.equals(targetJavaVersion, that.targetJavaVersion)
                && Objects.equals(modules, that.modules)
                && Objects.equals(availableProfiles, that.availableProfiles)
                && Objects.equals(activeProfiles, that.activeProfiles)
                && Objects.equals(effectiveLocalRepository, that.effectiveLocalRepository)
                && Objects.equals(repositories, that.repositories)
                && Objects.equals(scriptClasspath, that.scriptClasspath)
                && Objects.equals(kotlinDslScripts, that.kotlinDslScripts);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                workspaceId,
                projectRoot,
                buildTool,
                targetJavaVersion,
                modules,
                availableProfiles,
                activeProfiles,
                effectiveLocalRepository,
                repositories,
                scriptClasspath,
                kotlinDslScripts
        );
    }
}
