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
    private String configurationName;
    private String type;
    private String classifier;
    private boolean optional;
    private boolean direct;
    private int depth;
    private String jarPath;
    private String sourceJarPath;
    private List<String> exclusions = new ArrayList<>();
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

    public String getConfigurationName() {
        return configurationName;
    }

    public void setConfigurationName(String configurationName) {
        this.configurationName = configurationName;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getClassifier() {
        return classifier;
    }

    public void setClassifier(String classifier) {
        this.classifier = classifier;
    }

    public boolean isOptional() {
        return optional;
    }

    public void setOptional(boolean optional) {
        this.optional = optional;
    }

    public boolean isDirect() {
        return direct;
    }

    public void setDirect(boolean direct) {
        this.direct = direct;
    }

    public int getDepth() {
        return depth;
    }

    public void setDepth(int depth) {
        this.depth = depth;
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

    public List<String> getExclusions() {
        return exclusions;
    }

    public void setExclusions(List<String> exclusions) {
        this.exclusions = exclusions != null ? exclusions : new ArrayList<>();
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
                && Objects.equals(configurationName, that.configurationName)
                && Objects.equals(type, that.type)
                && Objects.equals(classifier, that.classifier)
                && optional == that.optional
                && direct == that.direct
                && depth == that.depth
                && Objects.equals(exclusions, that.exclusions)
                && Objects.equals(jarPath, that.jarPath);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                groupId,
                artifactId,
                version,
                scope,
                configurationName,
                type,
                classifier,
                optional,
                direct,
                depth,
                exclusions,
                jarPath
        );
    }
}
