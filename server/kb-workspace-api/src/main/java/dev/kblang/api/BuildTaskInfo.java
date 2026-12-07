package dev.kblang.api;

import java.util.Objects;

/**
 * Represents a runnable build task or lifecycle goal (e.g. Gradle task or Maven lifecycle phase).
 */
public class BuildTaskInfo {
    private String name;
    private String path;
    private String group;
    private String description;
    
    public BuildTaskInfo() {
    }

    public BuildTaskInfo(String name, String path, String group, String description) {
        this.name = name;
        this.path = path;
        this.group = group;
        this.description = description;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public String getGroup() {
        return group;
    }

    public void setGroup(String group) {
        this.group = group;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof BuildTaskInfo that)) return false;
        return Objects.equals(name, that.name)
                && Objects.equals(path, that.path)
                && Objects.equals(group, that.group)
                && Objects.equals(description, that.description);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, path, group, description);
    }
}
