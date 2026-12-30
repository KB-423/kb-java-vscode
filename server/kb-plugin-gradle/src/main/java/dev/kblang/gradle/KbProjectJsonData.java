package dev.kblang.gradle;

import dev.kblang.api.GroovyDslMetadata;

import java.util.ArrayList;
import java.util.List;

final class KbProjectJsonData {
    String projectPath;
    String projectDir;
    String targetJavaVersion;
    String sourceJavaVersion;
    boolean enablePreview;
    String kotlinLanguageVersion;
    String kotlinJvmTarget;
    List<SourceSetData> sourceSets = new ArrayList<>();
    List<ConfigurationData> configurations = new ArrayList<>();
    GroovyDslMetadata groovyDsl;
}

final class SourceSetData {
    String name;
    List<String> sourceDirs = new ArrayList<>();
    List<String> resourceSrcDirs = new ArrayList<>();
    List<String> classesDirs = new ArrayList<>();
    String resourcesDir;
    String compileClasspathConfig;
    String runtimeClasspathConfig;
}

final class ConfigurationData {
    String name;
    String sourceSet;
    String role;
    boolean resolved;
    String error;
    List<ConfigurationEntry> entries = new ArrayList<>();
    List<ConfigurationEntry> direct = new ArrayList<>();
    List<UnresolvedEntry> unresolved = new ArrayList<>();
}

final class ConfigurationEntry {
    String kind;
    String buildPath;
    String projectPath;
    String group;
    String name;
    String version;
    String file;
}

final class UnresolvedEntry {
    String requested;
    String reason;
}
