package dev.kblang.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Represents one execution declared by a build plugin.
 */
public class PluginExecutionInfo {
    private String id;
    private String phase;
    private List<String> goals = new ArrayList<>();
    private boolean inherited = true;

    public PluginExecutionInfo() {
    }

    public PluginExecutionInfo(String id, String phase, List<String> goals, boolean inherited) {
        this.id = id;
        this.phase = phase;
        this.goals = goals != null ? goals : new ArrayList<>();
        this.inherited = inherited;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getPhase() {
        return phase;
    }

    public void setPhase(String phase) {
        this.phase = phase;
    }

    public List<String> getGoals() {
        return goals;
    }

    public void setGoals(List<String> goals) {
        this.goals = goals != null ? goals : new ArrayList<>();
    }

    public boolean isInherited() {
        return inherited;
    }

    public void setInherited(boolean inherited) {
        this.inherited = inherited;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PluginExecutionInfo that)) return false;
        return inherited == that.inherited
                && Objects.equals(id, that.id)
                && Objects.equals(phase, that.phase)
                && Objects.equals(goals, that.goals);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, phase, goals, inherited);
    }
}
