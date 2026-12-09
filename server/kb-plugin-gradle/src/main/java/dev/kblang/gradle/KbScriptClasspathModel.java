package dev.kblang.gradle;

import java.util.List;

/**
 * Lightweight Tooling Model exposing the classpath that Gradle uses to load build plugins.
 */
public interface KbScriptClasspathModel {
    /**
     * Returns plugin code-source paths used by Kotlin script semantic analysis.
     *
     * @return absolute JAR or class-directory paths
     */
    List<String> getScriptClasspath();
}
