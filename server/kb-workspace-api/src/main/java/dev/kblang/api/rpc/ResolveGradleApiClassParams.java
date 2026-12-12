package dev.kblang.api.rpc;

import java.util.ArrayList;
import java.util.List;

/**
 * JSON-RPC parameters for {@code kb/resolveGradleApiClass}, resolving a Gradle API or extension
 * JVM FQN to a {@code kb-jar://} virtual URI backed by the project's Gradle distribution JARs.
 */
public class ResolveGradleApiClassParams {
    private String fqn;
    private List<String> scriptClasspath = new ArrayList<>();

    public ResolveGradleApiClassParams() {
    }

    public ResolveGradleApiClassParams(String fqn, List<String> scriptClasspath) {
        this.fqn = fqn;
        this.scriptClasspath = scriptClasspath != null ? scriptClasspath : new ArrayList<>();
    }

    public String getFqn() {
        return fqn;
    }

    public void setFqn(String fqn) {
        this.fqn = fqn;
    }

    public List<String> getScriptClasspath() {
        return scriptClasspath;
    }

    public void setScriptClasspath(List<String> scriptClasspath) {
        this.scriptClasspath = scriptClasspath != null ? scriptClasspath : new ArrayList<>();
    }
}
