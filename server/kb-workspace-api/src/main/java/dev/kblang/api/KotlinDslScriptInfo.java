package dev.kblang.api;

import java.util.ArrayList;
import java.util.List;

/**
 * Per-script Kotlin DSL classpath, source path, and implicit imports fetched from
 * Gradle's {@code KotlinDslScriptsModel}.
 */
public class KotlinDslScriptInfo {
    private String scriptFile;
    private List<String> classPath = new ArrayList<>();
    private List<String> sourcePath = new ArrayList<>();
    private List<String> implicitImports = new ArrayList<>();
    private List<String> exceptions = new ArrayList<>();

    public KotlinDslScriptInfo() {
    }

    public KotlinDslScriptInfo(String scriptFile) {
        this.scriptFile = scriptFile;
    }

    public String getScriptFile() {
        return scriptFile;
    }

    public void setScriptFile(String scriptFile) {
        this.scriptFile = scriptFile;
    }

    public List<String> getClassPath() {
        return classPath;
    }

    public void setClassPath(List<String> classPath) {
        this.classPath = classPath != null ? classPath : new ArrayList<>();
    }

    public List<String> getSourcePath() {
        return sourcePath;
    }

    public void setSourcePath(List<String> sourcePath) {
        this.sourcePath = sourcePath != null ? sourcePath : new ArrayList<>();
    }

    public List<String> getImplicitImports() {
        return implicitImports;
    }

    public void setImplicitImports(List<String> implicitImports) {
        this.implicitImports = implicitImports != null ? implicitImports : new ArrayList<>();
    }

    public List<String> getExceptions() {
        return exceptions;
    }

    public void setExceptions(List<String> exceptions) {
        this.exceptions = exceptions != null ? exceptions : new ArrayList<>();
    }
}
