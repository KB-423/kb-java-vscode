package dev.kblang.api;

import java.util.Objects;

/**
 * Describes one executable goal exposed by a Maven plugin descriptor.
 */
public class PluginGoalInfo {
    private String goal;
    private String description;
    private String phase;

    public PluginGoalInfo() {
    }

    public PluginGoalInfo(String goal, String description, String phase) {
        this.goal = goal;
        this.description = description;
        this.phase = phase;
    }

    public String getGoal() {
        return goal;
    }

    public void setGoal(String goal) {
        this.goal = goal;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getPhase() {
        return phase;
    }

    public void setPhase(String phase) {
        this.phase = phase;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PluginGoalInfo that)) return false;
        return Objects.equals(goal, that.goal)
                && Objects.equals(description, that.description)
                && Objects.equals(phase, that.phase);
    }

    @Override
    public int hashCode() {
        return Objects.hash(goal, description, phase);
    }
}
