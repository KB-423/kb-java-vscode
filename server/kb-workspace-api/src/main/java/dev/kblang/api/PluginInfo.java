package dev.kblang.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Effective build plugin visible in the tool window.
 */
public class PluginInfo {
    private String groupId;
    private String artifactId;
    private String version;
    private boolean lifecycleBinding;
    private List<PluginExecutionInfo> executions = new ArrayList<>();
    private List<PluginGoalInfo> goals = new ArrayList<>();

    public PluginInfo() {
    }

    public PluginInfo(
            String groupId,
            String artifactId,
            String version,
            boolean lifecycleBinding
    ) {
        this.groupId = groupId;
        this.artifactId = artifactId;
        this.version = version;
        this.lifecycleBinding = lifecycleBinding;
    }

    public String getGroupId() {
        return groupId;
    }

    public void setGroupId(String groupId) {
        this.groupId = groupId;
    }

    public String getArtifactId() {
        return artifactId;
    }

    public void setArtifactId(String artifactId) {
        this.artifactId = artifactId;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public boolean isLifecycleBinding() {
        return lifecycleBinding;
    }

    public void setLifecycleBinding(boolean lifecycleBinding) {
        this.lifecycleBinding = lifecycleBinding;
    }

    public List<PluginExecutionInfo> getExecutions() {
        return executions;
    }

    public void setExecutions(List<PluginExecutionInfo> executions) {
        this.executions = executions != null ? executions : new ArrayList<>();
    }

    public List<PluginGoalInfo> getGoals() {
        return goals;
    }

    public void setGoals(List<PluginGoalInfo> goals) {
        this.goals = goals != null ? goals : new ArrayList<>();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PluginInfo that)) return false;
        return lifecycleBinding == that.lifecycleBinding
                && Objects.equals(groupId, that.groupId)
                && Objects.equals(artifactId, that.artifactId)
                && Objects.equals(version, that.version)
                && Objects.equals(executions, that.executions)
                && Objects.equals(goals, that.goals);
    }

    @Override
    public int hashCode() {
        return Objects.hash(groupId, artifactId, version, lifecycleBinding, executions, goals);
    }
}
