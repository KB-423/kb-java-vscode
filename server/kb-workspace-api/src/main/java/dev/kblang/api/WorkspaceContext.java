package dev.kblang.api;

import java.util.ArrayList;
import java.util.List;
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

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof WorkspaceContext that)) return false;
        return Objects.equals(workspaceId, that.workspaceId)
                && Objects.equals(projectRoot, that.projectRoot)
                && Objects.equals(buildTool, that.buildTool)
                && Objects.equals(targetJavaVersion, that.targetJavaVersion)
                && Objects.equals(modules, that.modules);
    }

    @Override
    public int hashCode() {
        return Objects.hash(workspaceId, projectRoot, buildTool, targetJavaVersion, modules);
    }
}
