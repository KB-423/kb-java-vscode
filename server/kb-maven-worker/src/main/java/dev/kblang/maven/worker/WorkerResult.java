package dev.kblang.maven.worker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class WorkerResult {
    String mavenHome;
    String mavenVersion;
    String source;
    boolean resolved;
    List<LifecycleInfo> lifecycles = new ArrayList<>();
    Map<String, List<DefaultBindingInfo>> defaultBindings = new LinkedHashMap<>();
    List<EffectiveProjectInfo> projects = new ArrayList<>();
    List<String> warnings = new ArrayList<>();
}

final class LifecycleInfo {
    String id;
    List<String> phases = new ArrayList<>();
}

final class DefaultBindingInfo {
    String phase;
    String groupId;
    String artifactId;
    String version;
    String goal;
}

final class EffectiveProjectInfo {
    String groupId;
    String artifactId;
    String version;
    String packaging;
    String moduleRoot;
    List<EffectivePluginInfo> plugins = new ArrayList<>();
}

final class EffectivePluginInfo {
    String groupId;
    String artifactId;
    String version;
    List<EffectiveExecutionInfo> executions = new ArrayList<>();
}

final class EffectiveExecutionInfo {
    String id;
    String phase;
    List<String> goals = new ArrayList<>();
}
