package dev.kblang.api.rpc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class ImportProjectParams {
    private String rootDir;
    private boolean forceRefresh;
    private String javaHome;
    private String mavenHome;
    private String userSettingsFile;
    private String localRepository;
    private List<String> profiles = new ArrayList<>();
    private String gradleHome;
    private String gradleUserHome;
    private String mavenWorkerClasspath;
    private String vmOptions;
    private Map<String, String> properties = new LinkedHashMap<>();
    private boolean offline;
    private boolean downloadSources;

    public ImportProjectParams() {
    }

    public ImportProjectParams(String rootDir) {
        this.rootDir = rootDir;
    }

    public String getRootDir() {
        return rootDir;
    }

    public void setRootDir(String rootDir) {
        this.rootDir = rootDir;
    }

    public boolean isForceRefresh() {
        return forceRefresh;
    }

    public void setForceRefresh(boolean forceRefresh) {
        this.forceRefresh = forceRefresh;
    }

    public String getJavaHome() {
        return javaHome;
    }

    public void setJavaHome(String javaHome) {
        this.javaHome = javaHome;
    }

    public String getMavenHome() {
        return mavenHome;
    }

    public void setMavenHome(String mavenHome) {
        this.mavenHome = mavenHome;
    }

    public String getUserSettingsFile() {
        return userSettingsFile;
    }

    public void setUserSettingsFile(String userSettingsFile) {
        this.userSettingsFile = userSettingsFile;
    }

    public String getLocalRepository() {
        return localRepository;
    }

    public void setLocalRepository(String localRepository) {
        this.localRepository = localRepository;
    }

    public List<String> getProfiles() {
        return profiles;
    }

    public void setProfiles(List<String> profiles) {
        this.profiles = profiles != null ? profiles : new ArrayList<>();
    }

    public String getGradleHome() {
        return gradleHome;
    }

    public void setGradleHome(String gradleHome) {
        this.gradleHome = gradleHome;
    }

    public String getGradleUserHome() {
        return gradleUserHome;
    }

    public void setGradleUserHome(String gradleUserHome) {
        this.gradleUserHome = gradleUserHome;
    }

    public String getMavenWorkerClasspath() {
        return mavenWorkerClasspath;
    }

    public void setMavenWorkerClasspath(String mavenWorkerClasspath) {
        this.mavenWorkerClasspath = mavenWorkerClasspath;
    }

    public String getVmOptions() {
        return vmOptions;
    }

    public void setVmOptions(String vmOptions) {
        this.vmOptions = vmOptions;
    }

    public Map<String, String> getProperties() {
        return properties;
    }

    public void setProperties(Map<String, String> properties) {
        this.properties = properties != null ? new LinkedHashMap<>(properties) : new LinkedHashMap<>();
    }

    public boolean isOffline() {
        return offline;
    }

    public void setOffline(boolean offline) {
        this.offline = offline;
    }

    public boolean isDownloadSources() {
        return downloadSources;
    }

    public void setDownloadSources(boolean downloadSources) {
        this.downloadSources = downloadSources;
    }
}
