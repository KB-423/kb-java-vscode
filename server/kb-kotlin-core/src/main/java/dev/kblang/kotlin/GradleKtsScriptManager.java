package dev.kblang.kotlin;

import dev.kblang.api.KotlinDslScriptInfo;
import dev.kblang.api.WorkspaceContext;
import kotlin.Unit;
import kotlin.jvm.JvmClassMappingKt;
import kotlin.reflect.KClass;
import kotlin.script.experimental.api.KotlinType;
import kotlin.script.experimental.api.ResultWithDiagnostics;
import kotlin.script.experimental.api.ScriptCompilationConfiguration;
import kotlin.script.experimental.api.ScriptCompilationKt;
import kotlin.script.experimental.api.SourceCode;
import kotlin.script.experimental.host.ConfigurationFromTemplateKt;
import kotlin.script.experimental.host.GetScriptingClass;
import kotlin.script.experimental.host.HostConfigurationKt;
import kotlin.script.experimental.host.ScriptingHostConfiguration;
import kotlin.script.experimental.jvm.JvmDependency;
import kotlin.script.experimental.jvm.JvmScriptingHostConfigurationKt;
import org.jetbrains.kotlin.scripting.definitions.ScriptDefinition;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Manages real Gradle Kotlin DSL {@link ScriptDefinition} instances loaded from Gradle's
 * {@code KotlinDslScriptsModel} classpath and caches their {@link URLClassLoader}s cleanly.
 */
final class GradleKtsScriptManager {

    private static final String[] PROJECT_TEMPLATES = {
            "org.gradle.kotlin.dsl.KotlinProjectScriptTemplate",
            "org.gradle.kotlin.dsl.KotlinBuildScript"
    };
    private static final String[] SETTINGS_TEMPLATES = {
            "org.gradle.kotlin.dsl.KotlinSettingsScriptTemplate",
            "org.gradle.kotlin.dsl.KotlinSettingsScript"
    };
    private static final String[] INIT_TEMPLATES = {
            "org.gradle.kotlin.dsl.KotlinInitScriptTemplate",
            "org.gradle.kotlin.dsl.KotlinInitScript"
    };

    record ResolvedScriptDef(ScriptDefinition definition, boolean gradleBacked) {
    }

    private record CachedScriptDef(
            String key,
            URLClassLoader classLoader,
            ScriptDefinition definition,
            boolean gradleBacked
    ) {
        void closeQuietly() {
            try {
                classLoader.close();
            } catch (IOException ignored) {
            }
        }
    }

    private final Map<String, CachedScriptDef> cache = new LinkedHashMap<>();

    static boolean isGradleKts(URI uri) {
        if (uri == null || uri.getPath() == null) {
            return false;
        }
        return uri.getPath().endsWith(".gradle.kts");
    }

    static boolean isKts(URI uri) {
        return uri != null && uri.getPath() != null && uri.getPath().endsWith(".kts");
    }

    /**
     * Resolves the per-script {@link KotlinDslScriptInfo} for {@code targetUri} from {@code ws},
     * or returns {@code null} if unavailable.
     */
    static KotlinDslScriptInfo findScriptInfo(WorkspaceContext ws, URI targetUri) {
        if (ws == null || targetUri == null || ws.getKotlinDslScripts() == null
                || ws.getKotlinDslScripts().isEmpty()) {
            return null;
        }
        String normalized = Path.of(targetUri).toAbsolutePath().normalize().toString();
        KotlinDslScriptInfo exact = ws.getKotlinDslScripts().get(normalized);
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<String, KotlinDslScriptInfo> entry : ws.getKotlinDslScripts().entrySet()) {
            if (entry.getKey() != null
                    && Path.of(entry.getKey()).toAbsolutePath().normalize().toString().equals(normalized)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * Resolves or creates a cached {@link ScriptDefinition} for {@code targetUri}.
     * Returns {@code null} if no Gradle template class can be loaded from {@code classpath}.
     */
    synchronized ResolvedScriptDef resolveDefinition(
            URI targetUri,
            List<File> classpath,
            List<String> implicitImports
    ) {
        String[] candidates = templateCandidates(targetUri);
        List<File> safeClasspath = classpath != null ? classpath : List.of();
        String cacheKey = buildCacheKey(candidates[0], safeClasspath, implicitImports);
        CachedScriptDef cached = cache.get(cacheKey);
        if (cached != null) {
            return new ResolvedScriptDef(cached.definition(), cached.gradleBacked());
        }

        URLClassLoader classLoader = null;
        try {
            List<URL> urls = new ArrayList<>(safeClasspath.size());
            for (File f : safeClasspath) {
                if (f != null && f.exists()) {
                    urls.add(f.toURI().toURL());
                }
            }

            classLoader = new URLClassLoader(
                    urls.toArray(URL[]::new),
                    ScriptDefinition.class.getClassLoader()
            );
            final URLClassLoader activeClassLoader = classLoader;
            Class<?> templateClass = urls.isEmpty() ? null : loadFirstAvailable(activeClassLoader, candidates);
            boolean gradleBacked = templateClass != null;
            if (templateClass == null) {
                templateClass = kotlin.script.templates.standard.ScriptTemplateWithArgs.class;
            }

            ScriptingHostConfiguration baseHost =
                    JvmScriptingHostConfigurationKt.getDefaultJvmScriptingHostConfiguration();
            GetScriptingClass fallbackGetter = baseHost.get(
                    HostConfigurationKt.getGetScriptingClass(ScriptingHostConfiguration.Companion)
            );
            GetScriptingClass customGetter = (type, contextClass, hc) -> {
                if (type.getFromClass() != null) {
                    return type.getFromClass();
                }
                try {
                    Class<?> loaded = activeClassLoader.loadClass(type.getTypeName());
                    return JvmClassMappingKt.getKotlinClass(loaded);
                } catch (ClassNotFoundException e) {
                    if (fallbackGetter != null) {
                        return fallbackGetter.invoke(type, contextClass, hc);
                    }
                    throw new RuntimeException(e);
                }
            };
            ScriptingHostConfiguration hostConfig = new ScriptingHostConfiguration(
                    new ScriptingHostConfiguration[]{baseHost},
                    builder -> {
                        var jvm = JvmScriptingHostConfigurationKt.getJvm(builder);
                        jvm.put(JvmScriptingHostConfigurationKt.getBaseClassLoader(jvm), activeClassLoader);
                        builder.put(HostConfigurationKt.getGetScriptingClass(builder), customGetter);
                        return Unit.INSTANCE;
                    }
            );
            KClass<?> hostDefClass = JvmClassMappingKt.getKotlinClass(
                    kotlin.script.experimental.host.ScriptDefinition.class
            );

            kotlin.script.experimental.host.ScriptDefinition baseDef;
            try {
                KClass<?> templateKClass = JvmClassMappingKt.getKotlinClass(templateClass);
                baseDef = ConfigurationFromTemplateKt.createScriptDefinitionFromTemplate(
                        new KotlinType(templateKClass),
                        hostConfig,
                        templateKClass,
                        builder -> Unit.INSTANCE,
                        builder -> Unit.INSTANCE
                );
            } catch (Exception templateErr) {
                gradleBacked = false;
                System.err.println("[kb-kotlin-server] Template " + templateClass.getName()
                        + " failed (" + templateErr.getMessage() + "), falling back to ScriptTemplateWithArgs");
                KClass<?> fallbackKClass = JvmClassMappingKt.getKotlinClass(
                        kotlin.script.templates.standard.ScriptTemplateWithArgs.class
                );
                baseDef = ConfigurationFromTemplateKt.createScriptDefinitionFromTemplate(
                        new KotlinType(fallbackKClass),
                        baseHost,
                        hostDefClass,
                        builder -> Unit.INSTANCE,
                        builder -> Unit.INSTANCE
                );
            }

            List<String> safeImports = implicitImports != null ? implicitImports : List.of();
            ScriptCompilationConfiguration refinedConfig = ScriptCompilationKt.with(
                    baseDef.getCompilationConfiguration(),
                    builder -> {
                        builder.put(ScriptCompilationKt.getHostConfiguration(builder), hostConfig);
                        if (!safeImports.isEmpty()) {
                            var importsKey = ScriptCompilationKt.getDefaultImports(builder);
                            List<String> existingImports = builder.get(importsKey);
                            List<String> mergedImports = new ArrayList<>();
                            if (existingImports != null) {
                                mergedImports.addAll(existingImports);
                            }
                            mergedImports.addAll(safeImports);
                            builder.put(importsKey, mergedImports);
                        }
                        if (!safeClasspath.isEmpty()) {
                            var depsKey = ScriptCompilationKt.getDependencies(builder);
                            var existingDeps = builder.get(depsKey);
                            List<kotlin.script.experimental.api.ScriptDependency> mergedDeps = new ArrayList<>();
                            if (existingDeps != null) {
                                mergedDeps.addAll(existingDeps);
                            }
                            mergedDeps.add(new JvmDependency(safeClasspath));
                            builder.put(depsKey, mergedDeps);
                        }
                        return Unit.INSTANCE;
                    }
            );

            final boolean isSettingsDef = candidates == SETTINGS_TEMPLATES;
            final boolean isInitDef = candidates == INIT_TEMPLATES;
            ScriptDefinition def = new ScriptDefinition.FromConfigurations(
                    hostConfig,
                    refinedConfig,
                    baseDef.getEvaluationConfiguration()
            ) {
                @Override
                public boolean isScript(SourceCode file) {
                    String name = file != null ? file.getName() : null;
                    if (name == null || !name.endsWith(".gradle.kts")) {
                        return false;
                    }
                    String fileName = name.contains("/") ? name.substring(name.lastIndexOf('/') + 1) : name;
                    if (isSettingsDef) {
                        return "settings.gradle.kts".equals(fileName) || fileName.endsWith(".settings.gradle.kts");
                    }
                    if (isInitDef) {
                        return "init.gradle.kts".equals(fileName) || fileName.endsWith(".init.gradle.kts");
                    }
                    return !"settings.gradle.kts".equals(fileName)
                            && !fileName.endsWith(".settings.gradle.kts")
                            && !"init.gradle.kts".equals(fileName)
                            && !fileName.endsWith(".init.gradle.kts");
                }

                @Override
                public ClassLoader getContextClassLoader() {
                    return activeClassLoader;
                }

                @Override
                public List<String> getAnnotationsForSamWithReceivers() {
                    List<String> list = new ArrayList<>();
                    List<String> base = super.getAnnotationsForSamWithReceivers();
                    if (base != null) {
                        list.addAll(base);
                    }
                    if (!list.contains("org.gradle.api.HasImplicitReceiver")) {
                        list.add("org.gradle.api.HasImplicitReceiver");
                    }
                    return list;
                }

                @Override
                public Iterable<String> getCompilerOptions() {
                    List<String> opts = new ArrayList<>();
                    Iterable<String> base = super.getCompilerOptions();
                    if (base != null) {
                        for (String opt : base) {
                            opts.add(opt);
                        }
                    }
                    String assignOpt = "plugin:org.jetbrains.kotlin.assignment:annotation=org.gradle.api.SupportsKotlinAssignmentOverloading";
                    if (!opts.contains(assignOpt)) {
                        opts.add("-P");
                        opts.add(assignOpt);
                    }
                    return opts;
                }
            };

            cache.put(cacheKey, new CachedScriptDef(cacheKey, activeClassLoader, def, gradleBacked));
            return new ResolvedScriptDef(def, gradleBacked);
        } catch (Throwable e) {
            if (e instanceof Error && !(e instanceof LinkageError)) {
                throw (Error) e;
            }
            if (classLoader != null) {
                try {
                    classLoader.close();
                } catch (IOException ignored) {
                }
            }
            System.err.println("[kb-kotlin-server] Failed to build Gradle ScriptDefinition for "
                    + targetUri + ": " + e.getMessage());
            return null;
        }
    }

    synchronized void clear() {
        for (CachedScriptDef entry : cache.values()) {
            entry.closeQuietly();
        }
        cache.clear();
    }

    private static String[] templateCandidates(URI uri) {
        String path = uri != null && uri.getPath() != null ? uri.getPath() : "";
        String fileName = path.contains("/") ? path.substring(path.lastIndexOf('/') + 1) : path;
        if ("settings.gradle.kts".equals(fileName) || fileName.endsWith(".settings.gradle.kts")) {
            return SETTINGS_TEMPLATES;
        }
        if ("init.gradle.kts".equals(fileName) || fileName.endsWith(".init.gradle.kts")) {
            return INIT_TEMPLATES;
        }
        return PROJECT_TEMPLATES;
    }

    private static Class<?> loadFirstAvailable(ClassLoader loader, String[] names) {
        for (String name : names) {
            try {
                return loader.loadClass(name);
            } catch (ClassNotFoundException | LinkageError ignored) {
            }
        }
        return null;
    }

    private static String buildCacheKey(
            String primaryTemplate,
            List<File> classpath,
            List<String> implicitImports
    ) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (File f : classpath) {
                md.update(f.getAbsolutePath().getBytes(StandardCharsets.UTF_8));
                md.update((byte) ':');
                md.update(Long.toString(f.length()).getBytes(StandardCharsets.UTF_8));
                md.update((byte) ':');
                md.update(Long.toString(f.lastModified()).getBytes(StandardCharsets.UTF_8));
                md.update((byte) '|');
            }
            if (implicitImports != null) {
                for (String imp : implicitImports) {
                    md.update(imp.getBytes(StandardCharsets.UTF_8));
                    md.update((byte) ';');
                }
            }
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder(primaryTemplate).append('|');
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return primaryTemplate + "|" + classpath.size() + "|"
                    + (implicitImports != null ? implicitImports.size() : 0);
        }
    }
}
