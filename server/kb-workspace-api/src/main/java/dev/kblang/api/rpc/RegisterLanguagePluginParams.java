package dev.kblang.api.rpc;

import java.util.ArrayList;
import java.util.List;

/**
 * Parameters for {@code kb/registerLanguagePlugin} sent by VS Code extensions to {@code kb-lsp-host}.
 */
public class RegisterLanguagePluginParams {
    private String pluginId;
    private String pluginDir;
    private String mainClass;
    private List<String> languages = new ArrayList<>();
    private List<String> extensions = new ArrayList<>();
    private List<String> uriSchemes = new ArrayList<>();
    private boolean lazy = true;

    public RegisterLanguagePluginParams() {
    }

    public String getPluginId() {
        return pluginId;
    }

    public void setPluginId(String pluginId) {
        this.pluginId = pluginId;
    }

    public String getPluginDir() {
        return pluginDir;
    }

    public void setPluginDir(String pluginDir) {
        this.pluginDir = pluginDir;
    }

    public String getMainClass() {
        return mainClass;
    }

    public void setMainClass(String mainClass) {
        this.mainClass = mainClass;
    }

    public List<String> getLanguages() {
        return languages;
    }

    public void setLanguages(List<String> languages) {
        this.languages = languages != null ? new ArrayList<>(languages) : new ArrayList<>();
    }

    public List<String> getExtensions() {
        return extensions;
    }

    public void setExtensions(List<String> extensions) {
        this.extensions = extensions != null ? new ArrayList<>(extensions) : new ArrayList<>();
    }

    public List<String> getUriSchemes() {
        return uriSchemes;
    }

    public void setUriSchemes(List<String> uriSchemes) {
        this.uriSchemes = uriSchemes != null ? new ArrayList<>(uriSchemes) : new ArrayList<>();
    }

    public boolean isLazy() {
        return lazy;
    }

    public void setLazy(boolean lazy) {
        this.lazy = lazy;
    }
}
