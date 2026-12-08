package dev.kblang.api;

import java.util.Objects;

/**
 * Effective Maven repository shown in the Maven tool window.
 */
public class RepositoryInfo {
    private String id;
    private String url;
    private String layout = "default";
    private String type;
    private boolean releasesEnabled = true;
    private boolean snapshotsEnabled = true;

    public RepositoryInfo() {
    }

    public RepositoryInfo(
            String id,
            String url,
            String layout,
            String type,
            boolean releasesEnabled,
            boolean snapshotsEnabled
    ) {
        this.id = id;
        this.url = url;
        this.layout = layout;
        this.type = type;
        this.releasesEnabled = releasesEnabled;
        this.snapshotsEnabled = snapshotsEnabled;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getLayout() {
        return layout;
    }

    public void setLayout(String layout) {
        this.layout = layout;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public boolean isReleasesEnabled() {
        return releasesEnabled;
    }

    public void setReleasesEnabled(boolean releasesEnabled) {
        this.releasesEnabled = releasesEnabled;
    }

    public boolean isSnapshotsEnabled() {
        return snapshotsEnabled;
    }

    public void setSnapshotsEnabled(boolean snapshotsEnabled) {
        this.snapshotsEnabled = snapshotsEnabled;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof RepositoryInfo that)) return false;
        return releasesEnabled == that.releasesEnabled
                && snapshotsEnabled == that.snapshotsEnabled
                && Objects.equals(id, that.id)
                && Objects.equals(url, that.url)
                && Objects.equals(layout, that.layout)
                && Objects.equals(type, that.type);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, url, layout, type, releasesEnabled, snapshotsEnabled);
    }
}
