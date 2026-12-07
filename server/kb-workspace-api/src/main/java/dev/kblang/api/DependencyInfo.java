package dev.kblang.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Represents a resolved dependency node (direct or transitive) for a module.
 */
public class DependencyInfo {
    private String groupId;
    private String artifactId;
    private String version;
    private String scope;
    private String jarPath;
    private String sourceJarPath;
    private List<DependencyInfo> children = new ArrayList<>();

    public DependencyInfo() {
    }

    public DependencyInfo(
            String groupId,
            String artifactId,
            String version,
            String scope,
            String jarPath,
            String sourceJarPath
    ) {
        this.groupId = groupId;
        this.artifactId = artifactId;
        this.version = version;
        this.scope = scope;
        this.jarPath = jarPath;
        this.sourceJarPath = sourceJarPath;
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

    public String getScope() {
        return scope;
    }

    public void setScope(String scope) {
        this.scope = scope;
    }

    public String getJarPath() {
        return jarPath;
    }

    public void setJarPath(String jarPath) {
        this.jarPath = jarPath;
    }

    public String getSourceJarPath() {
        return sourceJarPath;
    }

    public void setSourceJarPath(String sourceJarPath) {
        this.sourceJarPath = sourceJarPath;
    }

    public List<DependencyInfo> getChildren() {
        return children;
    }

    public void setChildren(List<DependencyInfo> children) {
        this.children = children != null ? children : new ArrayList<>();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof DependencyInfo that)) return false;
        return Objects.equals(groupId, that.groupId)
                && Objects.equals(artifactId, that.artifactId)
                && Objects.equals(version, that.version)
                && Objects.equals(scope, that.scope)
                && Objects.equals(jarPath, that.jarPath);
    }

    @Override
    public int hashCode() {
        return Objects.hash(groupId, artifactId, version, scope, jarPath);
    }
}
