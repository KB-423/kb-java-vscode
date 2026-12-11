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
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment;
import com.intellij.mock.MockProject;
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.container.DslKt;
import org.jetbrains.kotlin.container.StorageComponentContainer;
import org.jetbrains.kotlin.descriptors.ClassDescriptor;
import org.jetbrains.kotlin.descriptors.ClassifierDescriptor;
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor;
import org.jetbrains.kotlin.descriptors.FunctionDescriptor;
import org.jetbrains.kotlin.descriptors.ModuleDescriptor;
import org.jetbrains.kotlin.descriptors.PropertyDescriptor;
import org.jetbrains.kotlin.descriptors.VariableDescriptor;
import org.jetbrains.kotlin.extensions.CompilerConfigurationExtension;
import org.jetbrains.kotlin.extensions.StorageComponentContainerContributor;
import org.jetbrains.kotlin.cli.FrontendConfigurationKeysKt;
import org.jetbrains.kotlin.name.FqName;
import org.jetbrains.kotlin.platform.TargetPlatform;
import org.jetbrains.kotlin.psi.Call;
import org.jetbrains.kotlin.psi.KtBinaryExpression;
import org.jetbrains.kotlin.psi.KtExpression;
import org.jetbrains.kotlin.psi.KtModifierListOwner;
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression;
import org.jetbrains.kotlin.resolve.BindingContext;
import org.jetbrains.kotlin.resolve.BindingContextUtils;
import org.jetbrains.kotlin.resolve.calls.context.TemporaryTraceAndCache;
import org.jetbrains.kotlin.resolve.calls.results.OverloadResolutionResults;
import org.jetbrains.kotlin.resolve.calls.results.OverloadResolutionResultsUtil;
import org.jetbrains.kotlin.resolve.calls.util.CallMaker;
import org.jetbrains.kotlin.resolve.extensions.AssignResolutionAltererExtension;
import org.jetbrains.kotlin.resolve.extensions.ExtraImportsProviderExtension;
import org.jetbrains.kotlin.resolve.extensions.SyntheticResolveExtension;
import org.jetbrains.kotlin.resolve.sam.SamWithReceiverResolver;
import org.jetbrains.kotlin.resolve.scopes.LexicalWritableScope;
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver;
import org.jetbrains.kotlin.types.TypeUtils;
import org.jetbrains.kotlin.types.expressions.ExpressionTypingComponents;
import org.jetbrains.kotlin.types.expressions.ExpressionTypingContext;
import org.jetbrains.kotlin.types.expressions.KotlinTypeInfo;
import org.jetbrains.kotlin.types.expressions.OperatorConventions;
import org.jetbrains.kotlin.types.typeUtil.TypeUtilsKt;
import org.jetbrains.kotlin.scripting.compiler.plugin.ScriptingCompilerConfigurationExtension;
import org.jetbrains.kotlin.scripting.compiler.plugin.definitions.CliScriptDefinitionProvider;
import org.jetbrains.kotlin.scripting.configuration.ScriptingConfigurationKeys;
import org.jetbrains.kotlin.scripting.definitions.ScriptConfigurationsProvider;
import org.jetbrains.kotlin.scripting.definitions.ScriptDefinition;
import org.jetbrains.kotlin.scripting.definitions.ScriptDefinitionProvider;
import org.jetbrains.kotlin.scripting.extensions.ScriptExtraImportsProviderExtension;
import org.jetbrains.kotlin.scripting.extensions.ScriptingResolveExtension;
import org.jetbrains.kotlin.scripting.resolve.ScriptCompilationConfigurationWrapper;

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

        // Evict stale entries for the same template family when classpath changes on re-sync
        cache.entrySet().removeIf(entry -> {
            if (entry.getKey().startsWith(candidates[0] + "|")) {
                entry.getValue().closeQuietly();
                return true;
            }
            return false;
        });

        try {
            List<URL> urls = new ArrayList<>(safeClasspath.size());
            for (File f : safeClasspath) {
                if (f != null && f.exists()) {
                    urls.add(f.toURI().toURL());
                }
            }

            URLClassLoader classLoader = new URLClassLoader(
                    urls.toArray(URL[]::new),
                    ScriptDefinition.class.getClassLoader()
            );
            Class<?> templateClass = urls.isEmpty() ? null : loadFirstAvailable(classLoader, candidates);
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
                    Class<?> loaded = classLoader.loadClass(type.getTypeName());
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
                        jvm.put(JvmScriptingHostConfigurationKt.getBaseClassLoader(jvm), classLoader);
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

            ScriptDefinition def = new ScriptDefinition.FromConfigurations(
                    hostConfig,
                    refinedConfig,
                    baseDef.getEvaluationConfiguration()
            ) {
                @Override
                public boolean isScript(SourceCode file) {
                    String name = file != null ? file.getName() : null;
                    return name != null && name.endsWith(".gradle.kts");
                }

                @Override
                public ClassLoader getContextClassLoader() {
                    return classLoader;
                }
            };

            cache.put(cacheKey, new CachedScriptDef(cacheKey, classLoader, def, gradleBacked));
            return new ResolvedScriptDef(def, gradleBacked);
        } catch (Exception e) {
            System.err.println("[kb-kotlin-server] Failed to build Gradle ScriptDefinition for "
                    + targetUri + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Registers Scripting configuration & resolve extensions on {@code env} when {@code scriptDef}
     * is present, enabling native {@code KtScript} compilation with implicit receiver and SAM-with-receiver.
     */
    static void configureEnvironment(
            CompilerConfiguration config,
            ScriptDefinition scriptDef
    ) {
        if (config == null || scriptDef == null) {
            return;
        }
        config.put(
                ScriptingConfigurationKeys.INSTANCE.getDISABLE_SCRIPT_DEFINITIONS_AUTOLOADING_OPTION(),
                true
        );
        config.add(ScriptingConfigurationKeys.INSTANCE.getSCRIPT_DEFINITIONS(), scriptDef);
        CompilerPluginRegistrar.ExtensionStorage storage =
                FrontendConfigurationKeysKt.getExtensionsStorage(config);
        if (storage != null) {
            CliScriptDefinitionProvider provider = new CliScriptDefinitionProvider();
            provider.setScriptDefinitions(List.of(scriptDef));
            storage.registerExtension(ScriptDefinitionProvider.Companion, provider);
            storage.registerExtension(
                    ScriptConfigurationsProvider.Companion,
                    new ScriptConfigurationsProvider(null) {
                        @Override
                        public ResultWithDiagnostics<ScriptCompilationConfigurationWrapper> getScriptCompilationConfiguration(
                                SourceCode script,
                                ScriptCompilationConfiguration providedConfiguration
                        ) {
                            ScriptCompilationConfiguration cfg = providedConfiguration != null
                                    ? providedConfiguration
                                    : scriptDef.getCompilationConfiguration();
                            return new ResultWithDiagnostics.Success<>(
                                    new ScriptCompilationConfigurationWrapper(script, cfg),
                                    List.of()
                            );
                        }
                    }
            );
            storage.registerExtension(
                    CompilerConfigurationExtension.Companion,
                    new ScriptingCompilerConfigurationExtension(scriptDef.getHostConfiguration(), provider)
            );
            storage.registerExtension(
                    SyntheticResolveExtension.Companion,
                    new ScriptingResolveExtension()
            );
            storage.registerExtension(
                    ExtraImportsProviderExtension.Companion,
                    new ScriptExtraImportsProviderExtension()
            );
            storage.registerExtension(
                    StorageComponentContainerContributor.Companion,
                    createSamWithReceiverContributor(scriptDef)
            );
            storage.registerExtension(
                    AssignResolutionAltererExtension.Companion,
                    createGradleAssignResolutionAlterer()
            );
        }
    }

    static void registerProjectExtensions(KotlinCoreEnvironment env, ScriptDefinition scriptDef) {
        if (env == null || scriptDef == null) {
            return;
        }
        CliScriptDefinitionProvider provider = new CliScriptDefinitionProvider();
        provider.setScriptDefinitions(List.of(scriptDef));
        if (!env.getProject().getExtensionArea().hasExtensionPoint(
                StorageComponentContainerContributor.Companion.getExtensionPointName().getName())) {
            StorageComponentContainerContributor.Companion.registerExtensionPoint(env.getProject());
        }
        StorageComponentContainerContributor.Companion.registerExtension(
                env.getProject(),
                createSamWithReceiverContributor(scriptDef)
        );
        if (!env.getProject().getExtensionArea().hasExtensionPoint(
                AssignResolutionAltererExtension.Companion.getExtensionPointName().getName())) {
            AssignResolutionAltererExtension.Companion.registerExtensionPoint(env.getProject());
        }
        AssignResolutionAltererExtension.Companion.registerExtension(
                env.getProject(),
                createGradleAssignResolutionAlterer()
        );
        if (env.getProject() instanceof MockProject mockProject) {
            if (ScriptDefinitionProvider.Companion.getServiceIfCreated(mockProject) == null) {
                mockProject.registerService(ScriptDefinitionProvider.class, provider);
            }
            if (mockProject.getServiceIfCreated(ScriptConfigurationsProvider.class) == null) {
                mockProject.registerService(
                        ScriptConfigurationsProvider.class,
                        new ScriptConfigurationsProvider(mockProject) {
                            @Override
                            public ResultWithDiagnostics<ScriptCompilationConfigurationWrapper> getScriptCompilationConfiguration(
                                    SourceCode script,
                                    ScriptCompilationConfiguration providedConfiguration
                            ) {
                                ScriptCompilationConfiguration cfg = providedConfiguration != null
                                        ? providedConfiguration
                                        : scriptDef.getCompilationConfiguration();
                                return new ResultWithDiagnostics.Success<>(
                                        new ScriptCompilationConfigurationWrapper(script, cfg),
                                        List.of()
                                );
                            }
                        }
                );
            }
        }
        // Apply scripting configuration immediately so implicit receivers & SAM-with-receiver are active
        new ScriptingCompilerConfigurationExtension(scriptDef.getHostConfiguration(), provider)
                .updateConfiguration(env.getProject(), env.getConfiguration());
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
            } catch (ClassNotFoundException ignored) {
            }
        }
        return null;
    }

    private static final FqName GRADLE_ASSIGNMENT_ANNOTATION =
            new FqName("org.gradle.api.SupportsKotlinAssignmentOverloading");

    private static AssignResolutionAltererExtension createGradleAssignResolutionAlterer() {
        List<String> annotations = List.of(GRADLE_ASSIGNMENT_ANNOTATION.asString());
        return new AssignResolutionAltererExtension() {
            @Override
            public List<String> getAnnotationFqNames(KtModifierListOwner modifierListOwner) {
                return annotations;
            }

            @Override
            public boolean needOverloadAssign(
                    KtBinaryExpression expression,
                    org.jetbrains.kotlin.types.KotlinType leftType,
                    BindingContext bindingContext
            ) {
                if (expression == null || leftType == null || bindingContext == null) {
                    return false;
                }
                VariableDescriptor varDesc = BindingContextUtils.extractVariableFromResolvedCall(
                        bindingContext, expression.getLeft()
                );
                if (!(varDesc instanceof PropertyDescriptor prop) || prop.isVar()) {
                    return false;
                }
                return supportsGradleAssignment(leftType);
            }

            @Override
            public KotlinTypeInfo resolveAssign(
                    BindingContext bindingContext,
                    KtBinaryExpression expression,
                    KtExpression leftOperand,
                    KtExpression left,
                    KotlinTypeInfo leftInfo,
                    ExpressionTypingContext context,
                    ExpressionTypingComponents components,
                    LexicalWritableScope scope
            ) {
                org.jetbrains.kotlin.types.KotlinType leftType = leftInfo != null ? leftInfo.getType() : null;
                if (leftType == null) {
                    return null;
                }
                if (leftOperand instanceof KtSafeQualifiedExpression) {
                    leftType = TypeUtilsKt.makeNotNullable(leftType);
                }
                ExpressionReceiver receiver = ExpressionReceiver.Companion.create(
                        left, leftType, context.trace.getBindingContext()
                );
                TemporaryTraceAndCache tempTrace = TemporaryTraceAndCache.create(
                        context, "trace to check assignment operation like '=' for", expression
                );
                ExpressionTypingContext newContext = (ExpressionTypingContext)
                        ((ExpressionTypingContext) context.replaceTraceAndCache(tempTrace)).replaceScope(scope);
                Call call = CallMaker.makeCallWithExpressions(
                        expression,
                        receiver,
                        null,
                        expression.getOperationReference(),
                        java.util.Collections.singletonList(expression.getRight())
                );
                OverloadResolutionResults<FunctionDescriptor> results =
                        components.callResolver.resolveCallWithGivenName(
                                newContext,
                                call,
                                expression.getOperationReference(),
                                OperatorConventions.ASSIGN_METHOD
                        );
                org.jetbrains.kotlin.types.KotlinType resultType = OverloadResolutionResultsUtil.getResultingType(results, context);
                if (results.isSuccess() && resultType != null) {
                    tempTrace.commit();
                    if (TypeUtilsKt.isUnit(resultType)) {
                        return leftInfo.replaceType(resultType);
                    }
                }
                return null;
            }
        };
    }

    private static boolean supportsGradleAssignment(org.jetbrains.kotlin.types.KotlinType type) {
        if (hasGradleAssignmentAnnotation(type)) {
            return true;
        }
        for (org.jetbrains.kotlin.types.KotlinType superType : TypeUtils.getAllSupertypes(type)) {
            if (hasGradleAssignmentAnnotation(superType)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasGradleAssignmentAnnotation(org.jetbrains.kotlin.types.KotlinType type) {
        if (type == null) return false;
        ClassifierDescriptor decl = type.getConstructor().getDeclarationDescriptor();
        if (decl == null) return false;
        return decl.getAnnotations().hasAnnotation(GRADLE_ASSIGNMENT_ANNOTATION);
    }

    private static StorageComponentContainerContributor createSamWithReceiverContributor(ScriptDefinition scriptDef) {
        List<FqName> samFqNames = new ArrayList<>();
        if (scriptDef.getAnnotationsForSamWithReceivers() != null) {
            for (String ann : scriptDef.getAnnotationsForSamWithReceivers()) {
                if (ann != null && !ann.isBlank()) {
                    samFqNames.add(new FqName(ann));
                }
            }
        }
        FqName gradleImplicit = new FqName("org.gradle.api.HasImplicitReceiver");
        if (!samFqNames.contains(gradleImplicit)) {
            samFqNames.add(gradleImplicit);
        }
        SamWithReceiverResolver resolver = functionDescriptor -> hasSamWithReceiverAnnotation(functionDescriptor, samFqNames);
        return new StorageComponentContainerContributor() {
            @Override
            public void registerModuleComponents(
                    StorageComponentContainer container,
                    TargetPlatform platform,
                    ModuleDescriptor moduleDescriptor
            ) {
                DslKt.useInstance(container, resolver);
            }
        };
    }

    private static boolean hasSamWithReceiverAnnotation(FunctionDescriptor fn, List<FqName> samFqNames) {
        if (fn == null) return false;
        DeclarationDescriptor owner = fn.getContainingDeclaration();
        if (owner instanceof ClassDescriptor cls) {
            for (FqName fqName : samFqNames) {
                if (cls.getAnnotations().hasAnnotation(fqName)) {
                    return true;
                }
            }
        }
        for (FqName fqName : samFqNames) {
            if (fn.getAnnotations().hasAnnotation(fqName)) {
                return true;
            }
        }
        return false;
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
