package dev.kblang.maven;

import dev.kblang.api.BuildTaskInfo;
import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.PluginExecutionInfo;
import dev.kblang.api.PluginGoalInfo;
import dev.kblang.api.PluginInfo;
import dev.kblang.api.ProjectImporter;
import dev.kblang.api.RepositoryInfo;
import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.cache.WorkspaceSnapshotCache;
import dev.kblang.api.rpc.ImportProjectParams;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Model;
import org.apache.maven.model.Parent;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.model.Profile;
import org.apache.maven.model.Repository;
import org.apache.maven.model.RepositoryPolicy;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.apache.maven.model.building.DefaultModelBuilder;
import org.apache.maven.model.building.DefaultModelBuilderFactory;
import org.apache.maven.model.building.DefaultModelBuildingRequest;
import org.apache.maven.model.building.FileModelSource;
import org.apache.maven.model.building.ModelBuildingRequest;
import org.apache.maven.model.building.ModelBuildingResult;
import org.apache.maven.model.building.ModelSource;
import org.apache.maven.model.resolution.ModelResolver;
import org.apache.maven.model.resolution.UnresolvableModelException;
import org.apache.maven.repository.internal.MavenRepositorySystemUtils;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.ArtifactProperties;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.DependencyFilter;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.graph.Exclusion;
import org.eclipse.aether.internal.impl.SimpleLocalRepositoryManagerFactory;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.WorkspaceReader;
import org.eclipse.aether.repository.WorkspaceRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResolutionException;
import org.eclipse.aether.resolution.DependencyResult;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.transfer.AbstractTransferListener;
import org.eclipse.aether.transfer.TransferEvent;
import org.eclipse.aether.util.artifact.JavaScopes;
import org.eclipse.aether.util.filter.DependencyFilterUtils;

import java.io.File;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Extracts {@link WorkspaceContext} from Maven projects using {@code maven-model-builder}
 * and {@code Maven Resolver (Aether)}. Authoritative lifecycle data comes from the
 * isolated {@code maven-worker}, which loads the project's selected Maven distribution.
 */
public class MavenProjectImporter implements ProjectImporter {

    private static final RemoteRepository MAVEN_CENTRAL = new RemoteRepository.Builder(
            "central", "default", "https://repo.maven.apache.org/maven2/"
    ).build();
    private static final Pattern PROPERTY_REF_PATTERN = Pattern.compile("\\$\\{([^${}]+)}");
    private final ConcurrentMap<String, List<PluginGoalInfo>> pluginGoalCache = new ConcurrentHashMap<>();
    private final MavenLifecycleProvider lifecycleProvider;

    public MavenProjectImporter() {
        this(new MavenWorkerClient());
    }

    MavenProjectImporter(MavenLifecycleProvider lifecycleProvider) {
        this.lifecycleProvider = lifecycleProvider;
    }

    @Override
    public String getBuildTool() {
        return "maven";
    }

    @Override
    public boolean supports(Path rootDir) {
        return rootDir != null && Files.isDirectory(rootDir) && Files.exists(rootDir.resolve("pom.xml"));
    }

    @Override
    public WorkspaceContext importProject(Path rootDir) throws Exception {
        return importProject(rootDir, new ImportProjectParams(rootDir.toString()));
    }

    @Override
    public WorkspaceContext importProject(Path rootDir, ImportProjectParams params) throws Exception {
        long startMs = System.currentTimeMillis();
        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        logImportConfiguration(normalizedRoot, params);

        Optional<WorkspaceContext> cached = WorkspaceSnapshotCache.tryLoad(getBuildTool(), normalizedRoot, params);
        if (cached.isPresent()) {
            WorkspaceContext ctx = cached.get();
            ctx.setImportDurationMs(System.currentTimeMillis() - startMs);
            System.err.println("[kb-maven-server] Snapshot cache hit for " + normalizedRoot
                    + " in " + ctx.getImportDurationMs() + "ms");
            return ctx;
        }
        System.err.println("[kb-maven-server] Snapshot cache miss; resolving Maven model and dependencies");

        WorkspaceContext context = new WorkspaceContext(
                normalizedRoot.toString(),
                normalizedRoot.toString(),
                getBuildTool()
        );

        try {
            Path settingsPath = resolveSettingsPath(params);
            MavenSettingsParser.ParsedSettings settings = MavenSettingsParser.parse(settingsPath);
            System.err.println("[kb-maven-server] settings.xml=" + (settingsPath != null ? settingsPath : "<default>")
                    + ", localRepository=" + settings.localRepository
                    + ", mirrors=" + settings.mirrors.size()
                    + ", settingsOffline=" + settings.offline);

            RepositorySystem repoSystem = new RepositorySystemSupplier().get();
            DefaultRepositorySystemSession session = MavenRepositorySystemUtils.newSession();
            // Aether's DefaultArtifactDescriptorReader needs system properties (especially java.version)
            // to evaluate <jdk> profile activators in parent/BOM POMs (e.g. spring-boot, apache, jboss, flowable).
            session.setSystemProperties(System.getProperties());
            session.setTransferListener(new StderrTransferListener());
            boolean offline = (params != null && params.isOffline()) || settings.offline;
            session.setOffline(offline);

            Path localRepoDir = resolveLocalRepoDir(params, settings);
            context.setEffectiveLocalRepository(localRepoDir.toString());
            // Use SimpleLocalRepositoryManager (like mvn -llr / IDEA) so artifacts already cached in ~/.m2/repository
            // are always trusted regardless of which mirror/repository ID recorded in _remote.repositories downloaded them.
            session.setLocalRepositoryManager(
                    new SimpleLocalRepositoryManagerFactory().newInstance(session, new LocalRepository(localRepoDir.toFile()))
            );

            List<String> activeProfiles = (params != null && params.getProfiles() != null && !params.getProfiles().isEmpty())
                    ? new ArrayList<>(params.getProfiles())
                    : new ArrayList<>(settings.activeProfiles);
            Properties settingsProperties = settings.activeProperties(activeProfiles);
            MavenWorkerModel workerModel = lifecycleProvider.inspect(
                    normalizedRoot,
                    params,
                    settingsPath,
                    localRepoDir
            );

            DefaultModelBuilder modelBuilder = new DefaultModelBuilderFactory().newInstance();
            Set<Path> visitedPoms = new LinkedHashSet<>();
            Map<Path, Model> resolvedModels = new LinkedHashMap<>();
            Set<String> availableProfiles = new LinkedHashSet<>();

            List<RemoteRepository> initialRepos = new ArrayList<>(settings.activeRepositories(activeProfiles));
            if (initialRepos.stream().noneMatch(r -> "central".equals(r.getId()))) {
                initialRepos.add(MAVEN_CENTRAL);
            }
            List<RemoteRepository> baseRemoteRepos = MavenSettingsParser.applyMirrors(initialRepos, settings);
            System.err.println("[kb-maven-server] Remote repositories: " + baseRemoteRepos.stream()
                    .map(repo -> repo.getId() + " -> " + safeRepositoryUrl(repo.getUrl()))
                    .toList());
            collectModuleModels(
                    normalizedRoot.resolve("pom.xml"),
                    repoSystem,
                    session,
                    modelBuilder,
                    baseRemoteRepos,
                    activeProfiles,
                    settingsProperties,
                    availableProfiles,
                    visitedPoms,
                    resolvedModels
            );

            for (MavenSettingsParser.ProfileConfig settingsProfile : settings.profiles) {
                if (settingsProfile.id != null && !settingsProfile.id.isBlank()) {
                    availableProfiles.add(settingsProfile.id);
                }
            }

            context.getAvailableProfiles().addAll(availableProfiles);
            for (String activeId : activeProfiles) {
                if (availableProfiles.contains(activeId)) {
                    context.getActiveProfiles().add(activeId);
                }
            }

            // Register multi-module reactor WorkspaceReader so Aether resolves sibling modules
            // and all of their transitive third-party dependencies directly from workspace POMs.
            session.setWorkspaceReader(new ReactorWorkspaceReader(resolvedModels));

            boolean downloadSources = params != null && params.isDownloadSources();

            for (Map.Entry<Path, Model> entry : resolvedModels.entrySet()) {
                Path moduleDir = entry.getKey().getParent();
                Model model = entry.getValue();

                if (context.getTargetJavaVersion() == null) {
                    context.setTargetJavaVersion(extractJavaVersion(model, moduleDir, settingsProperties));
                }

                // Keep root POM (even if packaging=pom) so the Maven panel can expose root-level global lifecycle goals.
                boolean isRootPom = entry.getKey().equals(normalizedRoot.resolve("pom.xml"));
                boolean hasSources = Files.isDirectory(moduleDir.resolve("src/main/java"))
                        || Files.isDirectory(moduleDir.resolve("src/test/java"));
                if (!isRootPom && "pom".equals(model.getPackaging()) && !hasSources) {
                    continue;
                }

                ModuleInfo moduleInfo = buildModuleInfo(
                        moduleDir,
                        model,
                        repoSystem,
                        session,
                        settings,
                        settingsProperties,
                        resolvedModels,
                        downloadSources,
                        workerModel
                );
                String modTargetJava = extractJavaVersion(model, moduleDir, settingsProperties);
                String modSourceJava = extractSourceJavaVersion(model, moduleDir, settingsProperties);
                moduleInfo.setTargetJavaVersion(modTargetJava);
                moduleInfo.setSourceJavaVersion(modSourceJava != null ? modSourceJava : modTargetJava);
                moduleInfo.setEnablePreview(extractEnablePreview(model, moduleDir, settingsProperties));
                if (context.getTargetJavaVersion() == null && modTargetJava != null) {
                    context.setTargetJavaVersion(modTargetJava);
                }
                mergeRepositories(context, model, settings, localRepoDir);
                context.getModules().add(moduleInfo);
            }
        } catch (Exception importError) {
            String summary = extractRootCauseSummary(importError);
            Optional<WorkspaceContext> lastKnownGood = WorkspaceSnapshotCache.tryLoadLastKnownGood(
                    getBuildTool(), normalizedRoot
            );
            if (lastKnownGood.isPresent()) {
                WorkspaceContext fallback = lastKnownGood.get();
                fallback.setFromCache(true);
                fallback.setStale(true);
                fallback.setSyncError(summary);
                fallback.setImportDurationMs(System.currentTimeMillis() - startMs);
                System.err.println("[kb-maven-server] Sync failed for " + normalizedRoot
                        + " (" + summary + "); falling back to last-known-good snapshot ("
                        + fallback.getModules().size() + " module(s))");
                return fallback;
            }
            throw importError;
        }

        context.setStale(false);
        context.setSyncError(null);
        context.setLastSyncedAtEpochMs(System.currentTimeMillis());
        context.setImportDurationMs(System.currentTimeMillis() - startMs);
        WorkspaceSnapshotCache.save(getBuildTool(), normalizedRoot, params, context);
        System.err.println("[kb-maven-server] Import complete: " + context.getModules().size()
                + " module(s), " + context.getImportDurationMs() + "ms");
        return context;
    }

    private static void logImportConfiguration(Path rootDir, ImportProjectParams params) {
        System.err.println("[kb-maven-server] Import request root=" + rootDir);
        if (params == null) {
            System.err.println("[kb-maven-server] Import options: <defaults>");
            return;
        }
        System.err.println("[kb-maven-server] Import options: javaHome=" + option(params.getJavaHome())
                + ", mavenHome=" + option(params.getMavenHome())
                + ", userSettingsFile=" + option(params.getUserSettingsFile())
                + ", localRepository=" + option(params.getLocalRepository())
                + ", profiles=" + params.getProfiles()
                + ", offline=" + params.isOffline()
                + ", downloadSources=" + params.isDownloadSources()
                + ", forceRefresh=" + params.isForceRefresh());
    }

    private static String option(String value) {
        return value == null || value.isBlank() ? "<empty>" : value;
    }

    private static String safeRepositoryUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "<empty>";
        }
        try {
            URI uri = URI.create(rawUrl);
            if (uri.getUserInfo() == null) {
                return rawUrl;
            }
            return new URI(
                    uri.getScheme(),
                    null,
                    uri.getHost(),
                    uri.getPort(),
                    uri.getPath(),
                    uri.getQuery(),
                    uri.getFragment()
            ).toString();
        } catch (Exception ignored) {
            return "<invalid-url>";
        }
    }

    private static final class StderrTransferListener extends AbstractTransferListener {
        @Override
        public void transferInitiated(TransferEvent event) {
            var resource = event.getResource();
            System.err.println("[kb-maven-server] Fetching dependency: "
                    + resource.getRepositoryId() + " " + safeRepositoryUrl(resource.getRepositoryUrl())
                    + " -> " + resource.getResourceName());
        }

        @Override
        public void transferSucceeded(TransferEvent event) {
            var resource = event.getResource();
            System.err.println("[kb-maven-server] Fetched dependency: "
                    + resource.getResourceName() + " (" + event.getTransferredBytes() + " bytes)");
        }

        @Override
        public void transferCorrupted(TransferEvent event) {
            var resource = event.getResource();
            System.err.println("[kb-maven-server] Corrupted dependency transfer: "
                    + resource.getResourceName() + ": " + event.getException());
        }

        @Override
        public void transferFailed(TransferEvent event) {
            var resource = event.getResource();
            System.err.println("[kb-maven-server] Dependency transfer failed: "
                    + resource.getRepositoryId() + " " + resource.getResourceName()
                    + ": " + event.getException());
        }
    }

    private void collectModuleModels(
            Path pomPath,
            RepositorySystem repoSystem,
            DefaultRepositorySystemSession session,
            DefaultModelBuilder modelBuilder,
            List<RemoteRepository> baseRemoteRepos,
            List<String> activeProfiles,
            Properties settingsProperties,
            Set<String> availableProfiles,
            Set<Path> visitedPoms,
            Map<Path, Model> resolvedModels
    ) throws Exception {
        Path normalizedPom = pomPath.toAbsolutePath().normalize();
        if (!Files.exists(normalizedPom) || !visitedPoms.add(normalizedPom)) {
            return;
        }

        DefaultModelBuildingRequest request = new DefaultModelBuildingRequest();
        request.setPomFile(normalizedPom.toFile());
        request.setValidationLevel(ModelBuildingRequest.VALIDATION_LEVEL_MINIMAL);
        request.setProcessPlugins(false);
        request.setTwoPhaseBuilding(false);
        request.setSystemProperties(System.getProperties());
        if (settingsProperties != null && !settingsProperties.isEmpty()) {
            request.setUserProperties(settingsProperties);
        }
        if (!activeProfiles.isEmpty()) {
            request.setActiveProfileIds(activeProfiles);
        }
        request.setModelResolver(new AetherModelResolver(repoSystem, session, baseRemoteRepos));

        ModelBuildingResult result = modelBuilder.build(request);
        Model rawModel = result.getRawModel();
        if (rawModel != null && rawModel.getProfiles() != null) {
            for (Profile p : rawModel.getProfiles()) {
                if (p.getId() != null && !p.getId().isBlank()) {
                    availableProfiles.add(p.getId().trim());
                }
            }
        }
        Model effectiveModel = result.getEffectiveModel();
        if (effectiveModel.getProfiles() != null) {
            for (Profile p : effectiveModel.getProfiles()) {
                if (p.getId() != null && !p.getId().isBlank()) {
                    availableProfiles.add(p.getId().trim());
                }
            }
        }
        resolvedModels.put(normalizedPom, effectiveModel);

        for (String subModule : effectiveModel.getModules()) {
            if (subModule == null) {
                continue;
            }
            String trimmedSub = subModule.trim();
            if (trimmedSub.isEmpty()) {
                continue;
            }
            Path candidate = normalizedPom.getParent().resolve(trimmedSub);
            Path subPom = (trimmedSub.endsWith(".xml") || Files.isRegularFile(candidate))
                    ? candidate
                    : candidate.resolve("pom.xml");
            collectModuleModels(
                    subPom,
                    repoSystem,
                    session,
                    modelBuilder,
                    baseRemoteRepos,
                    activeProfiles,
                    settingsProperties,
                    availableProfiles,
                    visitedPoms,
                    resolvedModels
            );
        }
    }

    private ModuleInfo buildModuleInfo(
            Path moduleDir,
            Model model,
            RepositorySystem repoSystem,
            DefaultRepositorySystemSession session,
            MavenSettingsParser.ParsedSettings settings,
            Properties settingsProperties,
            Map<Path, Model> reactorModels,
            boolean downloadSources,
            MavenWorkerModel workerModel
    ) {
        String name = model.getArtifactId() != null ? model.getArtifactId() : moduleDir.getFileName().toString();
        ModuleInfo info = new ModuleInfo(name, moduleDir.toString());
        info.setGroupId(model.getGroupId());
        info.setVersion(model.getVersion());
        info.setPackaging(model.getPackaging());
        info.getLanguages().add("java");

        Set<String> sourceRoots = new LinkedHashSet<>();
        Set<String> testSourceRoots = new LinkedHashSet<>();
        Set<String> resourceRoots = new LinkedHashSet<>();

        addIfExists(sourceRoots, moduleDir.resolve("src/main/java"));
        addIfExists(testSourceRoots, moduleDir.resolve("src/test/java"));
        addIfExists(resourceRoots, moduleDir.resolve("src/main/resources"));
        addIfExists(resourceRoots, moduleDir.resolve("src/test/resources"));

        if (model.getBuild() != null) {
            if (model.getBuild().getSourceDirectory() != null) {
                addIfExists(sourceRoots, resolvePath(moduleDir, model.getBuild().getSourceDirectory()));
            }
            if (model.getBuild().getTestSourceDirectory() != null) {
                addIfExists(testSourceRoots, resolvePath(moduleDir, model.getBuild().getTestSourceDirectory()));
            }
            if (model.getBuild().getResources() != null) {
                for (var res : model.getBuild().getResources()) {
                    if (res != null && res.getDirectory() != null) {
                        addIfExists(resourceRoots, resolvePath(moduleDir, res.getDirectory()));
                    }
                }
            }
            if (model.getBuild().getTestResources() != null) {
                for (var res : model.getBuild().getTestResources()) {
                    if (res != null && res.getDirectory() != null) {
                        addIfExists(resourceRoots, resolvePath(moduleDir, res.getDirectory()));
                    }
                }
            }
            if (model.getBuild().getOutputDirectory() != null) {
                info.setOutputDir(resolvePath(moduleDir, model.getBuild().getOutputDirectory()).toString());
            }
            if (model.getBuild().getTestOutputDirectory() != null) {
                Path testOut = resolvePath(moduleDir, model.getBuild().getTestOutputDirectory());
                if (Files.exists(testOut)) {
                    info.getTestClassesDirs().add(testOut.toString());
                }
            }
        }
        if (info.getOutputDir() == null) {
            info.setOutputDir(moduleDir.resolve("target/classes").toString());
        }

        List<RemoteRepository> remoteRepos = MavenSettingsParser.applyMirrors(
                buildRemoteRepositories(model, settings), settings
        );
        Set<String> reactorCoords = new LinkedHashSet<>();
        for (Model reactorModel : reactorModels.values()) {
            reactorCoords.add(reactorModel.getGroupId() + ":" + reactorModel.getArtifactId());
        }

        List<org.eclipse.aether.graph.Dependency> aetherDeps = new ArrayList<>();
        for (Dependency dep : model.getDependencies()) {
            org.eclipse.aether.graph.Dependency aetherDep = toAetherDependency(dep, model, moduleDir, settingsProperties);
            if (aetherDep != null) {
                aetherDeps.add(aetherDep);
            }
        }

        List<org.eclipse.aether.graph.Dependency> managedDeps = new ArrayList<>();
        if (model.getDependencyManagement() != null && model.getDependencyManagement().getDependencies() != null) {
            for (Dependency dep : model.getDependencyManagement().getDependencies()) {
                org.eclipse.aether.graph.Dependency aetherDep = toAetherDependency(dep, model, moduleDir, settingsProperties);
                if (aetherDep != null) {
                    managedDeps.add(aetherDep);
                }
            }
        }

        Set<String> classpath = new LinkedHashSet<>();
        Set<String> runtimeClasspath = new LinkedHashSet<>();
        Set<String> testClasspath = new LinkedHashSet<>();
        Set<String> testRuntimeClasspath = new LinkedHashSet<>();
        Set<String> sourceJars = new LinkedHashSet<>();
        Map<String, String> resolvedSourceMap = new HashMap<>();

        if (!aetherDeps.isEmpty()) {
            System.err.println("[kb-maven-server] Resolving dependencies for module " + name
                    + " (direct=" + aetherDeps.size()
                    + ", managed=" + managedDeps.size()
                    + ", repositories=" + remoteRepos.stream().map(RemoteRepository::getId).toList()
                    + ", offline=" + session.isOffline() + ")");
            CollectRequest collectRequest = new CollectRequest();
            collectRequest.setDependencies(aetherDeps);
            if (!managedDeps.isEmpty()) {
                collectRequest.setManagedDependencies(managedDeps);
            }
            collectRequest.setRepositories(remoteRepos);

            DependencyFilter filter = DependencyFilterUtils.classpathFilter(
                    JavaScopes.COMPILE, JavaScopes.PROVIDED, JavaScopes.RUNTIME, JavaScopes.TEST
            );
            DependencyRequest depRequest = new DependencyRequest(collectRequest, filter);
            DependencyResult depResult = null;
            try {
                depResult = repoSystem.resolveDependencies(session, depRequest);
            } catch (DependencyResolutionException e) {
                // Salvage all successfully resolved artifacts instead of dropping the entire module classpath.
                depResult = e.getResult();
                System.err.println("[kb-maven-server] Warning: partial dependency resolution for "
                        + name + ": " + e.getMessage());
                e.printStackTrace(System.err);
            } catch (Exception e) {
                System.err.println("[kb-maven-server] Warning: dependency resolution failed for "
                        + name + ": " + e.getMessage());
                e.printStackTrace(System.err);
            }

            if (depResult != null) {
                Map<String, Set<String>> scopesByJar = new LinkedHashMap<>();
                if (depResult.getRoot() != null) {
                    collectScopesByJar(depResult.getRoot(), reactorCoords, scopesByJar);
                }

                int resolvedCount = 0;
                for (ArtifactResult artifactResult : depResult.getArtifactResults()) {
                    Artifact resolved = artifactResult.getArtifact();
                    if (resolved == null || resolved.getFile() == null || !resolved.getFile().exists()) {
                        continue;
                    }
                    // Skip reactor sibling artifacts (their .java sources are compiled directly) and POM descriptors
                    if (reactorCoords.contains(resolved.getGroupId() + ":" + resolved.getArtifactId())) {
                        continue;
                    }
                    if ("pom".equalsIgnoreCase(resolved.getExtension())) {
                        continue;
                    }
                    String jarPath = resolved.getFile().toPath().toAbsolutePath().normalize().toString();
                    Set<String> scopes = scopesByJar.getOrDefault(jarPath, Set.of(JavaScopes.COMPILE));
                    bucketJarByScopes(jarPath, scopes, classpath, runtimeClasspath, testClasspath, testRuntimeClasspath);
                    resolvedCount++;
                    System.err.println("[kb-maven-server] Resolved " + artifactCoordinate(resolved)
                            + " -> " + jarPath + " (scopes=" + scopes + ")");
                    Optional<String> srcOpt = resolveSourcesJar(
                            repoSystem, session, remoteRepos, resolved, downloadSources
                    );
                    if (srcOpt.isPresent()) {
                        sourceJars.add(srcOpt.get());
                        resolvedSourceMap.put(jarPath, srcOpt.get());
                    }
                }

                if (depResult.getRoot() != null) {
                    for (DependencyNode child : depResult.getRoot().getChildren()) {
                        DependencyInfo depInfo = convertDependencyNode(child, resolvedSourceMap, 0);
                        if (depInfo != null) {
                            info.getDependencies().add(depInfo);
                        }
                    }
                }
                System.err.println("[kb-maven-server] Dependency resolution complete for " + name
                        + ": compile=" + classpath.size()
                        + ", runtime=" + runtimeClasspath.size()
                        + ", testCompile=" + testClasspath.size()
                        + ", testRuntime=" + testRuntimeClasspath.size()
                        + ", totalResolved=" + resolvedCount
                        + ", sourceJars=" + sourceJars.size());
            }
        }

        info.getSourceRoots().addAll(sourceRoots);
        info.getTestSourceRoots().addAll(testSourceRoots);
        info.getResourceRoots().addAll(resourceRoots);
        info.getClasspath().addAll(classpath);
        info.getRuntimeClasspath().addAll(runtimeClasspath);
        info.getTestClasspath().addAll(testClasspath);
        info.getTestRuntimeClasspath().addAll(testRuntimeClasspath);
        info.getSourceJars().addAll(sourceJars);

        // Extract maven-compiler-plugin <annotationProcessorPaths> and <generatedSourcesDirectory>
        CompilerPluginAptConfig aptConfig = extractCompilerPluginAptConfig(model, moduleDir, managedDeps, settingsProperties);
        info.getGeneratedSourceRoots().addAll(aptConfig.generatedSourceRoots());
        if (!aptConfig.processorDeps().isEmpty()) {
            Set<String> resolvedAptJars = resolveAnnotationProcessorJars(
                    repoSystem, session, remoteRepos, aptConfig.processorDeps(), managedDeps, name
            );
            info.getAnnotationProcessorPath().addAll(resolvedAptJars);
        }

        info.getTasks().addAll(lifecycleTasks(workerModel));
        info.getPlugins().addAll(extractPlugins(
                model,
                moduleDir,
                repoSystem,
                session,
                pluginRepositories(model, settings, remoteRepos),
                workerModel
        ));
        System.err.println("[kb-maven-server] Module ready: " + name
                + " (sources=" + sourceRoots.size()
                + ", testSources=" + testSourceRoots.size()
                + ", classpath=" + classpath.size()
                + ", plugins=" + info.getPlugins().size()
                + ", annotationProcessors=" + info.getAnnotationProcessorPath().size() + ")");
        return info;
    }

    private static void collectScopesByJar(
            DependencyNode node,
            Set<String> reactorCoords,
            Map<String, Set<String>> out
    ) {
        collectScopesByJar(node, reactorCoords, out, java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));
    }

    private static void collectScopesByJar(
            DependencyNode node,
            Set<String> reactorCoords,
            Map<String, Set<String>> out,
            Set<DependencyNode> visited
    ) {
        if (node == null || !visited.add(node)) {
            return;
        }
        if (node.getDependency() != null && node.getDependency().getArtifact() != null) {
            Artifact a = node.getDependency().getArtifact();
            if (a.getFile() != null && a.getFile().exists()
                    && !"pom".equalsIgnoreCase(a.getExtension())
                    && !reactorCoords.contains(a.getGroupId() + ":" + a.getArtifactId())) {
                String jarPath = a.getFile().toPath().toAbsolutePath().normalize().toString();
                String rawScope = node.getDependency().getScope();
                String scope = (rawScope == null || rawScope.isBlank())
                        ? JavaScopes.COMPILE
                        : rawScope.trim().toLowerCase(java.util.Locale.ROOT);
                out.computeIfAbsent(jarPath, k -> new LinkedHashSet<>()).add(scope);
            }
        }
        for (DependencyNode child : node.getChildren()) {
            collectScopesByJar(child, reactorCoords, out, visited);
        }
    }

    private static void bucketJarByScopes(
            String jarPath,
            Set<String> scopes,
            Set<String> compileCp,
            Set<String> runtimeCp,
            Set<String> testCompileCp,
            Set<String> testRuntimeCp
    ) {
        for (String scope : scopes) {
            switch (scope) {
                case JavaScopes.PROVIDED -> {
                    compileCp.add(jarPath);
                    testCompileCp.add(jarPath);
                    testRuntimeCp.add(jarPath);
                }
                case JavaScopes.RUNTIME -> {
                    runtimeCp.add(jarPath);
                    testRuntimeCp.add(jarPath);
                }
                case JavaScopes.TEST -> {
                    testCompileCp.add(jarPath);
                    testRuntimeCp.add(jarPath);
                }
                default -> { // compile, system
                    compileCp.add(jarPath);
                    runtimeCp.add(jarPath);
                    testCompileCp.add(jarPath);
                    testRuntimeCp.add(jarPath);
                }
            }
        }
    }

    private static String artifactCoordinate(Artifact artifact) {
        StringBuilder coordinate = new StringBuilder()
                .append(artifact.getGroupId()).append(':')
                .append(artifact.getArtifactId()).append(':')
                .append(artifact.getExtension());
        if (artifact.getClassifier() != null && !artifact.getClassifier().isBlank()) {
            coordinate.append(':').append(artifact.getClassifier());
        }
        return coordinate.append(':').append(artifact.getVersion()).toString();
    }

    private record CompilerPluginAptConfig(
            List<org.eclipse.aether.graph.Dependency> processorDeps,
            Set<String> generatedSourceRoots
    ) {
    }

    private static CompilerPluginAptConfig extractCompilerPluginAptConfig(
            Model model,
            Path moduleDir,
            List<org.eclipse.aether.graph.Dependency> managedDeps,
            Properties extraProps
    ) {
        Map<String, String> managedVersions = new HashMap<>();
        for (org.eclipse.aether.graph.Dependency md : managedDeps) {
            Artifact a = md.getArtifact();
            if (a != null && a.getGroupId() != null && a.getArtifactId() != null && a.getVersion() != null) {
                managedVersions.putIfAbsent(a.getGroupId() + ":" + a.getArtifactId(), a.getVersion());
            }
        }
        // Also index direct dependency versions as fallback when <annotationProcessorPaths> omits <version>
        for (Dependency d : model.getDependencies()) {
            if (d.getGroupId() != null && d.getArtifactId() != null && d.getVersion() != null) {
                String g = interpolateProperties(d.getGroupId(), model, moduleDir, extraProps);
                String a = interpolateProperties(d.getArtifactId(), model, moduleDir, extraProps);
                String v = interpolateProperties(d.getVersion(), model, moduleDir, extraProps);
                if (g != null && a != null && v != null) {
                    managedVersions.putIfAbsent(g + ":" + a, v);
                }
            }
        }

        List<Plugin> compilerPlugins = new ArrayList<>();
        if (model.getBuild() != null) {
            if (model.getBuild().getPlugins() != null) {
                for (Plugin p : model.getBuild().getPlugins()) {
                    if ("maven-compiler-plugin".equals(p.getArtifactId())) {
                        compilerPlugins.add(p);
                    }
                }
            }
            if (model.getBuild().getPluginManagement() != null
                    && model.getBuild().getPluginManagement().getPlugins() != null) {
                for (Plugin p : model.getBuild().getPluginManagement().getPlugins()) {
                    if ("maven-compiler-plugin".equals(p.getArtifactId())) {
                        compilerPlugins.add(p);
                    }
                }
            }
        }

        Map<String, org.eclipse.aether.graph.Dependency> aptDeps = new LinkedHashMap<>();
        Path generatedMain = moduleDir.resolve("target/generated-sources/annotations").toAbsolutePath().normalize();
        Path generatedTest = moduleDir.resolve("target/generated-test-sources/test-annotations").toAbsolutePath().normalize();
        boolean customMainFound = false;
        boolean customTestFound = false;

        for (Plugin plugin : compilerPlugins) {
            if (!(plugin.getConfiguration() instanceof Xpp3Dom config)) {
                continue;
            }
            if (!customMainFound) {
                Xpp3Dom genMain = config.getChild("generatedSourcesDirectory");
                if (genMain != null && genMain.getValue() != null && !genMain.getValue().isBlank()) {
                    String resolvedMain = interpolateProperties(genMain.getValue().trim(), model, moduleDir, extraProps);
                    if (resolvedMain != null && !resolvedMain.isBlank()) {
                        generatedMain = resolvePath(moduleDir, resolvedMain).toAbsolutePath().normalize();
                        customMainFound = true;
                    }
                }
            }
            if (!customTestFound) {
                Xpp3Dom genTest = config.getChild("generatedTestSourcesDirectory");
                if (genTest != null && genTest.getValue() != null && !genTest.getValue().isBlank()) {
                    String resolvedTest = interpolateProperties(genTest.getValue().trim(), model, moduleDir, extraProps);
                    if (resolvedTest != null && !resolvedTest.isBlank()) {
                        generatedTest = resolvePath(moduleDir, resolvedTest).toAbsolutePath().normalize();
                        customTestFound = true;
                    }
                }
            }
            Xpp3Dom pathsNode = config.getChild("annotationProcessorPaths");
            if (pathsNode != null) {
                for (Xpp3Dom child : pathsNode.getChildren()) {
                    String g = interpolateProperties(childText(child, "groupId"), model, moduleDir, extraProps);
                    String a = interpolateProperties(childText(child, "artifactId"), model, moduleDir, extraProps);
                    if (g == null || a == null) {
                        continue;
                    }
                    String v = interpolateProperties(childText(child, "version"), model, moduleDir, extraProps);
                    if (v == null) {
                        v = managedVersions.get(g + ":" + a);
                    }
                    if (v == null || v.isBlank()) {
                        continue;
                    }
                    String classifier = interpolateProperties(childText(child, "classifier"), model, moduleDir, extraProps);
                    String type = interpolateProperties(childText(child, "type"), model, moduleDir, extraProps);
                    String coordKey = g + ":" + a + ":" + (classifier != null ? classifier : "");
                    if (!aptDeps.containsKey(coordKey)) {
                        Artifact art = new DefaultArtifact(
                                g, a, classifier != null ? classifier : "", type != null ? type : "jar", v
                        );
                        aptDeps.put(coordKey, new org.eclipse.aether.graph.Dependency(art, JavaScopes.COMPILE));
                    }
                }
            }
        }

        Set<String> genRoots = new LinkedHashSet<>();
        genRoots.add(generatedMain.toString());
        genRoots.add(generatedTest.toString());
        return new CompilerPluginAptConfig(new ArrayList<>(aptDeps.values()), genRoots);
    }

    private static String childText(Xpp3Dom parent, String childName) {
        Xpp3Dom child = parent.getChild(childName);
        if (child == null || child.getValue() == null || child.getValue().isBlank()) {
            return null;
        }
        return child.getValue().trim();
    }

    private static Set<String> resolveAnnotationProcessorJars(
            RepositorySystem repoSystem,
            DefaultRepositorySystemSession session,
            List<RemoteRepository> remoteRepos,
            List<org.eclipse.aether.graph.Dependency> processorDeps,
            List<org.eclipse.aether.graph.Dependency> managedDeps,
            String moduleName
    ) {
        Set<String> jars = new LinkedHashSet<>();
        CollectRequest collectRequest = new CollectRequest();
        collectRequest.setDependencies(processorDeps);
        if (!managedDeps.isEmpty()) {
            collectRequest.setManagedDependencies(managedDeps);
        }
        collectRequest.setRepositories(remoteRepos);

        DependencyFilter filter = DependencyFilterUtils.classpathFilter(JavaScopes.COMPILE, JavaScopes.RUNTIME);
        DependencyRequest depRequest = new DependencyRequest(collectRequest, filter);
        DependencyResult depResult = null;
        System.err.println("[kb-maven-server] Resolving annotation processors for " + moduleName
                + " (count=" + processorDeps.size() + ", offline=" + session.isOffline() + ")");
        try {
            depResult = repoSystem.resolveDependencies(session, depRequest);
        } catch (DependencyResolutionException e) {
            depResult = e.getResult();
            System.err.println("[kb-maven-server] Warning: partial annotationProcessorPath resolution for "
                    + moduleName + ": " + e.getMessage());
            e.printStackTrace(System.err);
        } catch (Exception e) {
            System.err.println("[kb-maven-server] Warning: annotationProcessorPath resolution failed for "
                    + moduleName + ": " + e.getMessage());
            e.printStackTrace(System.err);
        }
        if (depResult != null) {
            for (ArtifactResult ar : depResult.getArtifactResults()) {
                Artifact resolved = ar.getArtifact();
                if (resolved != null && resolved.getFile() != null && resolved.getFile().exists()
                        && !"pom".equalsIgnoreCase(resolved.getExtension())
                        && !resolved.getFile().getName().endsWith(".xml")) {
                    jars.add(resolved.getFile().toPath().toAbsolutePath().normalize().toString());
                }
            }
        }
        System.err.println("[kb-maven-server] Annotation processor resolution complete for " + moduleName
                + ": jars=" + jars.size());
        return jars;
    }

    private static DependencyInfo convertDependencyNode(
            DependencyNode node,
            Map<String, String> resolvedSourceMap,
            int depth
    ) {
        if (node == null || node.getDependency() == null || node.getDependency().getArtifact() == null) {
            return null;
        }
        Artifact a = node.getDependency().getArtifact();
        String jarPath = (a.getFile() != null && a.getFile().exists())
                ? a.getFile().toPath().toAbsolutePath().normalize().toString()
                : null;
        String srcPath = jarPath != null ? resolvedSourceMap.get(jarPath) : null;

        DependencyInfo info = new DependencyInfo(
                a.getGroupId(),
                a.getArtifactId(),
                a.getVersion(),
                node.getDependency().getScope(),
                jarPath,
                srcPath
        );
        info.setType(a.getExtension());
        info.setClassifier(a.getClassifier());
        info.setOptional(node.getDependency().isOptional());
        info.setDirect(depth == 0);
        info.setDepth(depth);
        info.setExclusions(node.getDependency().getExclusions().stream()
                .map(exclusion -> exclusion.getGroupId() + ":" + exclusion.getArtifactId())
                .sorted()
                .toList());

        // Limit recursive tree depth to avoid cyclic or oversized JSON payloads
        if (depth < 4) {
            for (DependencyNode child : node.getChildren()) {
                DependencyInfo childInfo = convertDependencyNode(child, resolvedSourceMap, depth + 1);
                if (childInfo != null) {
                    info.getChildren().add(childInfo);
                }
            }
        }
        return info;
    }

    private static List<BuildTaskInfo> lifecycleTasks(MavenWorkerModel workerModel) {
        List<BuildTaskInfo> tasks = new ArrayList<>();
        List<WorkerLifecycle> lifecycles = new ArrayList<>(workerModel.lifecycles);
        lifecycles.sort((left, right) -> {
            List<String> order = List.of("clean", "default", "site");
            int leftIndex = order.indexOf(left.id);
            int rightIndex = order.indexOf(right.id);
            return Integer.compare(
                    leftIndex < 0 ? order.size() : leftIndex,
                    rightIndex < 0 ? order.size() : rightIndex
            );
        });
        for (WorkerLifecycle lifecycle : lifecycles) {
            for (String phase : lifecycle.phases) {
                tasks.add(new BuildTaskInfo(
                        phase,
                        phase,
                        lifecycle.id,
                        "Maven " + lifecycle.id + " lifecycle phase"
                ));
            }
        }
        return tasks;
    }

    private List<PluginInfo> extractPlugins(
            Model model,
            Path moduleDir,
            RepositorySystem repoSystem,
            DefaultRepositorySystemSession session,
            List<RemoteRepository> remoteRepos,
            MavenWorkerModel workerModel
    ) {
        Map<String, PluginInfo> plugins = new LinkedHashMap<>();
        Map<String, Plugin> managed = new LinkedHashMap<>();
        if (model.getBuild() != null && model.getBuild().getPluginManagement() != null) {
            for (Plugin plugin : model.getBuild().getPluginManagement().getPlugins()) {
                managed.put(pluginKey(plugin), plugin);
            }
        }

        String packaging = model.getPackaging() == null || model.getPackaging().isBlank()
                ? "jar"
                : model.getPackaging().trim().toLowerCase(java.util.Locale.ROOT);
        for (WorkerDefaultBinding binding : workerModel.defaultBindings.getOrDefault(
                packaging, List.of())) {
            addWorkerDefaultBinding(plugins, binding);
        }

        WorkerProject effectiveProject = workerModel.projectFor(
                moduleDir,
                model.getGroupId(),
                model.getArtifactId(),
                model.getVersion()
        );
        if (effectiveProject != null) {
            for (WorkerPlugin plugin : effectiveProject.plugins) {
                addWorkerPlugin(plugins, plugin);
            }
        }
        if (model.getBuild() != null) {
            for (Plugin plugin : model.getBuild().getPlugins()) {
                addMavenPlugin(plugins, plugin, false);
            }
        }

        for (PluginInfo plugin : plugins.values()) {
            Plugin managedPlugin = managed.get(pluginKey(plugin));
            if (managedPlugin == null) {
                continue;
            }
            if ((plugin.getVersion() == null || plugin.getVersion().isBlank())
                    && managedPlugin.getVersion() != null) {
                plugin.setVersion(managedPlugin.getVersion());
            }
            for (PluginExecution execution : managedPlugin.getExecutions()) {
                mergePluginExecution(plugin, execution);
            }
        }
        for (PluginInfo plugin : plugins.values()) {
            plugin.getGoals().addAll(discoverPluginGoals(
                    plugin, repoSystem, session, remoteRepos
            ));
        }
        return new ArrayList<>(plugins.values());
    }

    private static void addWorkerDefaultBinding(
            Map<String, PluginInfo> plugins,
            WorkerDefaultBinding binding
    ) {
        if (binding.artifactId == null || binding.artifactId.isBlank()
                || binding.goal == null || binding.goal.isBlank()) {
            return;
        }
        String groupId = binding.groupId == null || binding.groupId.isBlank()
                ? "org.apache.maven.plugins"
                : binding.groupId;
        PluginInfo plugin = plugins.computeIfAbsent(
                pluginKey(groupId, binding.artifactId),
                ignored -> new PluginInfo(groupId, binding.artifactId, binding.version, true)
        );
        if (plugin.getVersion() == null || plugin.getVersion().isBlank()) {
            plugin.setVersion(binding.version);
        }
        mergePluginExecution(
                plugin,
                new PluginExecutionInfo(
                        "default-" + binding.goal,
                        binding.phase,
                        List.of(binding.goal),
                        true
                )
        );
    }

    private List<PluginGoalInfo> discoverPluginGoals(
            PluginInfo plugin,
            RepositorySystem repoSystem,
            DefaultRepositorySystemSession session,
            List<RemoteRepository> remoteRepos
    ) {
        if (plugin.getVersion() == null || plugin.getVersion().isBlank()) {
            System.err.println("[kb-maven-server] Plugin goals unavailable for "
                    + pluginKey(plugin) + ": effective plugin version is unresolved");
            return List.of();
        }
        String key = pluginKey(plugin) + ":" + plugin.getVersion();
        boolean isSnapshot = plugin.getVersion().endsWith("-SNAPSHOT");
        if (!isSnapshot) {
            List<PluginGoalInfo> cached = pluginGoalCache.get(key);
            if (cached != null) {
                return cached;
            }
        }

        List<PluginGoalInfo> discovered = List.of();
        try {
            Artifact pluginArtifact = new DefaultArtifact(
                    plugin.getGroupId(),
                    plugin.getArtifactId(),
                    "",
                    "jar",
                    plugin.getVersion()
            );
            ArtifactRequest request = new ArtifactRequest(pluginArtifact, remoteRepos, "plugin-goals");
            ArtifactResult result = repoSystem.resolveArtifact(session, request);
            File pluginJar = result.getArtifact().getFile();
            discovered = readPluginGoals(pluginJar);
        } catch (Exception e) {
            System.err.println("[kb-maven-server] Warning: plugin goal discovery failed for "
                    + pluginKey(plugin) + ":" + plugin.getVersion() + ": " + e.getMessage());
        }

        if (discovered.isEmpty()) {
            System.err.println("[kb-maven-server] Plugin goals unavailable for "
                    + pluginKey(plugin) + ":" + plugin.getVersion()
                    + ": META-INF/maven/plugin.xml was not readable");
            return List.of();
        }
        if (!isSnapshot) {
            if (pluginGoalCache.size() >= 512) {
                pluginGoalCache.clear();
            }
            pluginGoalCache.put(key, discovered);
        }
        return discovered;
    }

    private static List<PluginGoalInfo> readPluginGoals(File pluginJar) throws Exception {
        if (pluginJar == null || !pluginJar.isFile()) {
            return List.of();
        }
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);

        try (ZipFile zip = new ZipFile(pluginJar)) {
            ZipEntry descriptor = zip.getEntry("META-INF/maven/plugin.xml");
            if (descriptor == null) {
                return List.of();
            }
            try (InputStream input = zip.getInputStream(descriptor)) {
                var document = factory.newDocumentBuilder().parse(input);
                var mojos = document.getElementsByTagName("mojo");
                List<PluginGoalInfo> goals = new ArrayList<>();
                for (int i = 0; i < mojos.getLength(); i++) {
                    var mojo = mojos.item(i);
                    String goal = directChildText(mojo, "goal");
                    if (goal == null) {
                        continue;
                    }
                    goals.add(new PluginGoalInfo(
                            goal,
                            normalizeDescription(directChildText(mojo, "description")),
                            directChildText(mojo, "phase")
                    ));
                }
                return List.copyOf(goals);
            }
        }
    }

    private static String directChildText(org.w3c.dom.Node parent, String name) {
        var children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            var child = children.item(i);
            if (child.getNodeType() == org.w3c.dom.Node.ELEMENT_NODE
                    && name.equals(child.getNodeName())) {
                String value = child.getTextContent();
                return value == null || value.isBlank() ? null : value.trim();
            }
        }
        return null;
    }

    private static String normalizeDescription(String description) {
        if (description == null) {
            return null;
        }
        String normalized = description.replaceAll("\\s+", " ").trim();
        return normalized.length() <= 500 ? normalized : normalized.substring(0, 497) + "...";
    }

    private static void addWorkerPlugin(
            Map<String, PluginInfo> plugins,
            WorkerPlugin workerPlugin
    ) {
        String groupId = workerPlugin.groupId == null || workerPlugin.groupId.isBlank()
                ? "org.apache.maven.plugins"
                : workerPlugin.groupId;
        if (workerPlugin.artifactId == null || workerPlugin.artifactId.isBlank()) {
            return;
        }
        PluginInfo plugin = plugins.computeIfAbsent(
                pluginKey(groupId, workerPlugin.artifactId),
                ignored -> new PluginInfo(groupId, workerPlugin.artifactId, null, true)
        );
        plugin.setLifecycleBinding(true);
        if (workerPlugin.version != null && !workerPlugin.version.isBlank()) {
            plugin.setVersion(workerPlugin.version);
        }
        for (WorkerExecution execution : workerPlugin.executions) {
            mergePluginExecution(plugin, new PluginExecutionInfo(
                    execution.id,
                    execution.phase,
                    new ArrayList<>(execution.goals),
                    true
            ));
        }
    }

    private static void addMavenPlugin(
            Map<String, PluginInfo> plugins,
            Plugin plugin,
            boolean lifecycleBinding
    ) {
        String groupId = plugin.getGroupId() == null || plugin.getGroupId().isBlank()
                ? "org.apache.maven.plugins"
                : plugin.getGroupId();
        String artifactId = plugin.getArtifactId();
        if (artifactId == null || artifactId.isBlank()) {
            return;
        }
        PluginInfo info = plugins.computeIfAbsent(
                pluginKey(groupId, artifactId),
                ignored -> new PluginInfo(groupId, artifactId, null, lifecycleBinding)
        );
        if (!lifecycleBinding) {
            info.setLifecycleBinding(false);
        }
        if (plugin.getVersion() != null && !plugin.getVersion().isBlank()) {
            info.setVersion(plugin.getVersion());
        }
        for (PluginExecution execution : plugin.getExecutions()) {
            mergePluginExecution(info, execution);
        }
    }

    private static void mergePluginExecution(PluginInfo plugin, PluginExecution execution) {
        mergePluginExecution(
                plugin,
                new PluginExecutionInfo(
                        execution.getId(),
                        execution.getPhase(),
                        new ArrayList<>(execution.getGoals()),
                        execution.isInherited()
                )
        );
    }

    private static void mergePluginExecution(PluginInfo plugin, PluginExecutionInfo execution) {
        String id = execution.getId();
        String phase = execution.getPhase();
        List<String> goals = execution.getGoals();
        String key = (id == null || id.isBlank() ? phase : id)
                + "|" + (phase == null ? "" : phase)
                + "|" + String.join(",", goals == null ? List.of() : goals);
        for (PluginExecutionInfo current : plugin.getExecutions()) {
            String currentKey = (current.getId() == null || current.getId().isBlank()
                    ? current.getPhase()
                    : current.getId())
                    + "|" + (current.getPhase() == null ? "" : current.getPhase())
                    + "|" + String.join(",", current.getGoals() == null
                    ? List.of()
                    : current.getGoals());
            if (key.equals(currentKey)) {
                return;
            }
        }
        plugin.getExecutions().add(execution);
    }

    private static String pluginKey(Plugin plugin) {
        return pluginKey(
                plugin.getGroupId() == null || plugin.getGroupId().isBlank()
                        ? "org.apache.maven.plugins"
                        : plugin.getGroupId(),
                plugin.getArtifactId()
        );
    }

    private static String pluginKey(PluginInfo plugin) {
        return pluginKey(plugin.getGroupId(), plugin.getArtifactId());
    }

    private static String pluginKey(String groupId, String artifactId) {
        return (groupId == null || groupId.isBlank()
                ? "org.apache.maven.plugins"
                : groupId) + ":" + artifactId;
    }

    private static void mergeRepositories(
            WorkspaceContext context,
            Model model,
            MavenSettingsParser.ParsedSettings settings,
            Path localRepoDir
    ) {
        addRepository(context, new RepositoryInfo(
                "local",
                localRepoDir.toString(),
                "default",
                "local",
                true,
                true
        ));

        List<Repository> projectRepositories = model.getRepositories();
        if (projectRepositories != null) {
            for (Repository repository : projectRepositories) {
                addEffectiveRepository(context, repository, settings, "central".equals(repository.getId())
                        ? "central"
                        : "remote");
            }
        }
        List<Repository> pluginRepositories = model.getPluginRepositories();
        if (pluginRepositories != null) {
            for (Repository repository : pluginRepositories) {
                addEffectiveRepository(context, repository, settings, "plugin");
            }
        }
        if (context.getRepositories().stream()
                .noneMatch(repository -> "central".equals(repository.getType()))) {
            Repository central = new Repository();
            central.setId("central");
            central.setUrl(MAVEN_CENTRAL.getUrl());
            addEffectiveRepository(context, central, settings, "central");
        }
    }

    private static void addEffectiveRepository(
            WorkspaceContext context,
            Repository repository,
            MavenSettingsParser.ParsedSettings settings,
            String type
    ) {
        if (repository.getUrl() == null || repository.getUrl().isBlank()) {
            return;
        }
        String id = repository.getId() == null || repository.getId().isBlank()
                ? "repository"
                : repository.getId().trim();
        RemoteRepository raw = new RemoteRepository.Builder(
                id,
                repository.getLayout() == null ? "default" : repository.getLayout(),
                repository.getUrl().trim()
        ).build();
        RemoteRepository effective = MavenSettingsParser.applyMirrors(List.of(raw), settings).get(0);
        RepositoryPolicy releases = repository.getReleases();
        RepositoryPolicy snapshots = repository.getSnapshots();
        addRepository(context, new RepositoryInfo(
                effective.getId(),
                effective.getUrl(),
                effective.getContentType(),
                type,
                releases == null || releases.isEnabled(),
                snapshots == null || snapshots.isEnabled()
        ));
    }

    private static void addRepository(WorkspaceContext context, RepositoryInfo repository) {
        for (RepositoryInfo current : context.getRepositories()) {
            if (java.util.Objects.equals(current.getId(), repository.getId())
                    && java.util.Objects.equals(current.getUrl(), repository.getUrl())) {
                return;
            }
        }
        context.getRepositories().add(repository);
    }

    private Optional<String> resolveSourcesJar(
            RepositorySystem repoSystem,
            DefaultRepositorySystemSession session,
            List<RemoteRepository> remoteRepos,
            Artifact binArtifact,
            boolean downloadRemote
    ) {
        // Fast local check alongside the binary JAR first.
        File binFile = binArtifact.getFile();
        if (binFile != null) {
            String binName = binFile.getName();
            if (binName.endsWith(".jar")) {
                File siblingSources = new File(binFile.getParentFile(),
                        binName.substring(0, binName.length() - 4) + "-sources.jar");
                if (siblingSources.exists()) {
                    System.err.println("[kb-maven-server] Sources jar found: "
                            + siblingSources.getAbsolutePath());
                    return Optional.of(siblingSources.toPath().toAbsolutePath().normalize().toString());
                }
            }
        }
        if (!downloadRemote || session.isOffline()) {
            return Optional.empty();
        }
        try {
            Artifact sourcesArtifact = new DefaultArtifact(
                    binArtifact.getGroupId(),
                    binArtifact.getArtifactId(),
                    "sources",
                    "jar",
                    binArtifact.getVersion()
            );
            ArtifactRequest req = new ArtifactRequest(sourcesArtifact, remoteRepos, null);
            ArtifactResult res = repoSystem.resolveArtifact(session, req);
            if (res.isResolved() && res.getArtifact().getFile() != null && res.getArtifact().getFile().exists()) {
                return Optional.of(res.getArtifact().getFile().toPath().toAbsolutePath().normalize().toString());
            }
        } catch (Exception e) {
            // Missing sources.jar is normal; Vineflower handles fallback decompilation.
            System.err.println("[kb-maven-server] Sources unavailable for "
                    + artifactCoordinate(binArtifact) + ": " + e.getMessage());
        }
        return Optional.empty();
    }

    private static List<RemoteRepository> buildRemoteRepositories(
            Model model,
            MavenSettingsParser.ParsedSettings settings
    ) {
        List<RemoteRepository> repos = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();
        if (model.getRepositories() != null) {
            for (Repository repo : model.getRepositories()) {
                if (repo.getUrl() != null && !repo.getUrl().isBlank()) {
                    String id = repo.getId() != null ? repo.getId() : "custom";
                    seenIds.add(id);
                    repos.add(new RemoteRepository.Builder(
                            id,
                            repo.getLayout() != null ? repo.getLayout() : "default",
                            repo.getUrl()
                    ).build());
                }
            }
        }
        if (settings != null) {
            for (RemoteRepository sr : settings.activeRepositories(null)) {
                if (seenIds.add(sr.getId())) {
                    repos.add(sr);
                }
            }
        }
        if (!seenIds.contains("central")) {
            repos.add(MAVEN_CENTRAL);
        }
        return repos;
    }

    private static List<RemoteRepository> pluginRepositories(
            Model model,
            MavenSettingsParser.ParsedSettings settings,
            List<RemoteRepository> fallback
    ) {
        List<RemoteRepository> repositories = new ArrayList<>(fallback);
        if (model.getPluginRepositories() != null) {
            List<RemoteRepository> declared = new ArrayList<>();
            for (Repository repository : model.getPluginRepositories()) {
                if (repository.getUrl() == null || repository.getUrl().isBlank()) {
                    continue;
                }
                declared.add(new RemoteRepository.Builder(
                        repository.getId() != null ? repository.getId() : "plugin-repository",
                        repository.getLayout() != null ? repository.getLayout() : "default",
                        repository.getUrl().trim()
                ).build());
            }
            for (RemoteRepository repository : MavenSettingsParser.applyMirrors(declared, settings)) {
                boolean duplicate = repositories.stream().anyMatch(existing ->
                        existing.getId().equals(repository.getId())
                                && existing.getUrl().equals(repository.getUrl())
                );
                if (!duplicate) {
                    repositories.add(repository);
                }
            }
        }
        return repositories;
    }

    private static String extractJavaVersion(Model model, Path moduleDir, Properties extraProps) {
        String fromPlugin = extractCompilerPluginTag(model, moduleDir, extraProps, List.of("release", "target", "source"));
        if (fromPlugin != null) {
            return fromPlugin;
        }
        Properties props = model.getProperties();
        if (props != null) {
            for (String propKey : List.of("maven.compiler.release", "maven.compiler.target", "maven.compiler.source", "java.version")) {
                String val = interpolateProperties(props.getProperty(propKey), model, moduleDir, extraProps);
                if (val != null && !val.isBlank()) {
                    return val.trim();
                }
            }
        }
        return null;
    }

    private static String extractSourceJavaVersion(Model model, Path moduleDir, Properties extraProps) {
        String fromPlugin = extractCompilerPluginTag(model, moduleDir, extraProps, List.of("release", "source"));
        if (fromPlugin != null) {
            return fromPlugin;
        }
        Properties props = model.getProperties();
        if (props != null) {
            for (String propKey : List.of("maven.compiler.release", "maven.compiler.source", "java.version")) {
                String val = interpolateProperties(props.getProperty(propKey), model, moduleDir, extraProps);
                if (val != null && !val.isBlank()) {
                    return val.trim();
                }
            }
        }
        return null;
    }

    private static String extractCompilerPluginTag(
            Model model,
            Path moduleDir,
            Properties extraProps,
            List<String> tags
    ) {
        if (model.getBuild() == null || model.getBuild().getPlugins() == null) {
            return null;
        }
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"maven-compiler-plugin".equals(plugin.getArtifactId())) {
                continue;
            }
            if (plugin.getConfiguration() instanceof org.codehaus.plexus.util.xml.Xpp3Dom dom) {
                for (String tag : tags) {
                    org.codehaus.plexus.util.xml.Xpp3Dom child = dom.getChild(tag);
                    if (child != null && child.getValue() != null && !child.getValue().isBlank()) {
                        String val = interpolateProperties(child.getValue().trim(), model, moduleDir, extraProps);
                        if (val != null && !val.isBlank()) {
                            return val.trim();
                        }
                    }
                }
            }
        }
        return null;
    }

    private static boolean extractEnablePreview(Model model, Path moduleDir, Properties extraProps) {
        if (model.getBuild() == null || model.getBuild().getPlugins() == null) {
            return false;
        }
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"maven-compiler-plugin".equals(plugin.getArtifactId())) {
                continue;
            }
            if (plugin.getConfiguration() instanceof org.codehaus.plexus.util.xml.Xpp3Dom dom) {
                org.codehaus.plexus.util.xml.Xpp3Dom singleArg = dom.getChild("compilerArgument");
                if (singleArg != null && singleArg.getValue() != null) {
                    String val = interpolateProperties(singleArg.getValue(), model, moduleDir, extraProps);
                    if (val != null && val.contains("--enable-preview")) {
                        return true;
                    }
                }
                org.codehaus.plexus.util.xml.Xpp3Dom argsNode = dom.getChild("compilerArgs");
                if (argsNode != null) {
                    for (org.codehaus.plexus.util.xml.Xpp3Dom child : argsNode.getChildren()) {
                        if (child.getValue() != null) {
                            String val = interpolateProperties(child.getValue(), model, moduleDir, extraProps);
                            if (val != null && val.contains("--enable-preview")) {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        return false;
    }

    static String interpolateProperties(String raw, Model model, Path moduleDir, Properties extraProps) {
        if (raw == null || !raw.contains("${")) {
            return raw;
        }
        String current = raw;
        for (int depth = 0; depth < 8 && current.contains("${"); depth++) {
            Matcher matcher = PROPERTY_REF_PATTERN.matcher(current);
            StringBuilder sb = new StringBuilder();
            boolean replacedAny = false;
            while (matcher.find()) {
                String key = matcher.group(1).trim();
                String resolved = resolvePropertyValue(key, model, moduleDir, extraProps);
                if (resolved != null) {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(resolved));
                    replacedAny = true;
                } else {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
                }
            }
            matcher.appendTail(sb);
            current = sb.toString();
            if (!replacedAny) {
                break;
            }
        }
        return current;
    }

    private static String resolvePropertyValue(String key, Model model, Path moduleDir, Properties extraProps) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        if (extraProps != null) {
            String fromSettings = extraProps.getProperty(key);
            if (fromSettings != null) {
                return fromSettings;
            }
        }
        if (model != null && model.getProperties() != null) {
            String fromModel = model.getProperties().getProperty(key);
            if (fromModel != null) {
                return fromModel;
            }
        }
        if (model != null) {
            switch (key) {
                case "project.version", "pom.version", "version" -> {
                    if (model.getVersion() != null) return model.getVersion();
                    if (model.getParent() != null) return model.getParent().getVersion();
                }
                case "project.groupId", "pom.groupId", "groupId" -> {
                    if (model.getGroupId() != null) return model.getGroupId();
                    if (model.getParent() != null) return model.getParent().getGroupId();
                }
                case "project.artifactId", "pom.artifactId", "artifactId" -> {
                    return model.getArtifactId();
                }
                case "project.packaging", "pom.packaging" -> {
                    return model.getPackaging();
                }
                case "project.parent.version" -> {
                    return model.getParent() != null ? model.getParent().getVersion() : null;
                }
                case "project.parent.groupId" -> {
                    return model.getParent() != null ? model.getParent().getGroupId() : null;
                }
                case "project.parent.artifactId" -> {
                    return model.getParent() != null ? model.getParent().getArtifactId() : null;
                }
                case "project.basedir", "pom.basedir", "basedir" -> {
                    return moduleDir != null ? moduleDir.toAbsolutePath().normalize().toString() : null;
                }
                default -> {}
            }
        }
        return System.getProperty(key);
    }

    static String extractRootCauseSummary(Throwable error) {
        if (error == null) {
            return "Unknown Maven import error";
        }
        String best = null;
        Throwable cur = error;
        int depth = 0;
        while (cur != null && depth < 16) {
            String msg = cur.getMessage();
            if (msg != null && !msg.isBlank()) {
                best = msg.trim();
            }
            cur = cur.getCause();
            depth++;
        }
        return best != null ? best : error.getClass().getSimpleName();
    }

    private static Path resolveSettingsPath(ImportProjectParams params) {
        if (params != null && params.getUserSettingsFile() != null && !params.getUserSettingsFile().isBlank()) {
            return Path.of(params.getUserSettingsFile().trim()).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("user.home"), ".m2", "settings.xml").toAbsolutePath().normalize();
    }

    private static Path resolveLocalRepoDir(
            ImportProjectParams params,
            MavenSettingsParser.ParsedSettings settings
    ) {
        if (params != null && params.getLocalRepository() != null && !params.getLocalRepository().isBlank()) {
            return Path.of(params.getLocalRepository().trim()).toAbsolutePath().normalize();
        }
        if (settings != null && settings.localRepository != null && !settings.localRepository.isBlank()) {
            return Path.of(settings.localRepository).toAbsolutePath().normalize();
        }
        String custom = System.getProperty("maven.repo.local");
        if (custom != null && !custom.isBlank()) {
            return Path.of(custom).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("user.home"), ".m2", "repository").toAbsolutePath().normalize();
    }

    private static Path resolvePath(Path baseDir, String rawPath) {
        Path p = Path.of(rawPath);
        return p.isAbsolute() ? p.normalize() : baseDir.resolve(p).normalize();
    }

    private static void addIfExists(Set<String> target, Path dir) {
        if (dir != null && Files.isDirectory(dir)) {
            target.add(dir.toAbsolutePath().normalize().toString());
        }
    }

    /**
     * Minimal Aether-backed {@link ModelResolver} for resolving parent POMs and imported BOMs.
     */
    private static final class AetherModelResolver implements ModelResolver {
        private final RepositorySystem repoSystem;
        private final DefaultRepositorySystemSession session;
        private final List<RemoteRepository> repositories;

        AetherModelResolver(
                RepositorySystem repoSystem,
                DefaultRepositorySystemSession session,
                List<RemoteRepository> repositories
        ) {
            this.repoSystem = repoSystem;
            this.session = session;
            this.repositories = new ArrayList<>(repositories);
        }

        @Override
        public ModelSource resolveModel(String groupId, String artifactId, String version)
                throws UnresolvableModelException {
            Artifact pomArtifact = new DefaultArtifact(groupId, artifactId, "", "pom", version);
            try {
                ArtifactRequest request = new ArtifactRequest(pomArtifact, repositories, null);
                ArtifactResult result = repoSystem.resolveArtifact(session, request);
                return new FileModelSource(result.getArtifact().getFile());
            } catch (Exception e) {
                throw new UnresolvableModelException(e.getMessage(), groupId, artifactId, version, e);
            }
        }

        @Override
        public ModelSource resolveModel(Parent parent) throws UnresolvableModelException {
            return resolveModel(parent.getGroupId(), parent.getArtifactId(), parent.getVersion());
        }

        @Override
        public ModelSource resolveModel(Dependency dependency) throws UnresolvableModelException {
            return resolveModel(dependency.getGroupId(), dependency.getArtifactId(), dependency.getVersion());
        }

        @Override
        public void addRepository(Repository repository) {
            addRepository(repository, false);
        }

        @Override
        public void addRepository(Repository repository, boolean replace) {
            if (repository.getUrl() == null) {
                return;
            }
            if (replace) {
                repositories.removeIf(r -> r.getId().equals(repository.getId()));
            }
            repositories.add(new RemoteRepository.Builder(
                    repository.getId() != null ? repository.getId() : "repo",
                    repository.getLayout() != null ? repository.getLayout() : "default",
                    repository.getUrl()
            ).build());
        }

        @Override
        public ModelResolver newCopy() {
            return new AetherModelResolver(repoSystem, session, repositories);
        }
    }

    private static org.eclipse.aether.graph.Dependency toAetherDependency(
            Dependency dep,
            Model model,
            Path moduleDir,
            Properties extraProps
    ) {
        if (dep == null) {
            return null;
        }
        String groupId = interpolateProperties(dep.getGroupId(), model, moduleDir, extraProps);
        String artifactId = interpolateProperties(dep.getArtifactId(), model, moduleDir, extraProps);
        String version = interpolateProperties(dep.getVersion(), model, moduleDir, extraProps);
        if (groupId == null || artifactId == null || version == null) {
            return null;
        }
        String rawScope = interpolateProperties(dep.getScope(), model, moduleDir, extraProps);
        String scope = rawScope != null ? rawScope : JavaScopes.COMPILE;
        String rawType = interpolateProperties(dep.getType(), model, moduleDir, extraProps);
        String type = rawType != null ? rawType : "jar";
        String classifier = interpolateProperties(dep.getClassifier(), model, moduleDir, extraProps);
        Map<String, String> artifactProps = null;
        if (JavaScopes.SYSTEM.equalsIgnoreCase(scope)
                && dep.getSystemPath() != null
                && !dep.getSystemPath().isBlank()) {
            String interpolatedSystemPath = interpolateProperties(
                    dep.getSystemPath().trim(), model, moduleDir, extraProps
            );
            if (interpolatedSystemPath != null && !interpolatedSystemPath.isBlank()) {
                Path resolvedSystemPath = resolvePath(moduleDir, interpolatedSystemPath)
                        .toAbsolutePath()
                        .normalize();
                artifactProps = Map.of(ArtifactProperties.LOCAL_PATH, resolvedSystemPath.toString());
            }
        }
        Artifact artifact = new DefaultArtifact(
                groupId,
                artifactId,
                classifier != null ? classifier : "",
                type,
                version,
                artifactProps,
                (File) null
        );
        List<Exclusion> exclusions = new ArrayList<>();
        if (dep.getExclusions() != null) {
            for (org.apache.maven.model.Exclusion ex : dep.getExclusions()) {
                String exG = interpolateProperties(ex.getGroupId(), model, moduleDir, extraProps);
                String exA = interpolateProperties(ex.getArtifactId(), model, moduleDir, extraProps);
                if (exG != null && exA != null) {
                    exclusions.add(new Exclusion(exG, exA, "*", "*"));
                }
            }
        }
        return new org.eclipse.aether.graph.Dependency(artifact, scope, dep.isOptional(), exclusions);
    }

    /**
     * Aether {@link WorkspaceReader} exposing all reactor modules in a multi-module Maven workspace
     * so transitive dependencies of sibling modules resolve directly from workspace POMs without requiring
     * {@code mvn install}.
     */
    private static final class ReactorWorkspaceReader implements WorkspaceReader {
        private final WorkspaceRepository repository = new WorkspaceRepository("kb-maven-reactor");
        private final Map<String, Path> coordToPom = new HashMap<>();
        private final Map<String, String> coordToVersion = new HashMap<>();

        ReactorWorkspaceReader(Map<Path, Model> reactorModels) {
            for (Map.Entry<Path, Model> entry : reactorModels.entrySet()) {
                Model m = entry.getValue();
                if (m.getGroupId() != null && m.getArtifactId() != null) {
                    String key = m.getGroupId() + ":" + m.getArtifactId();
                    coordToPom.put(key, entry.getKey());
                    if (m.getVersion() != null) {
                        coordToVersion.put(key, m.getVersion());
                    }
                }
            }
        }

        @Override
        public WorkspaceRepository getRepository() {
            return repository;
        }

        @Override
        public File findArtifact(Artifact artifact) {
            if (artifact == null) {
                return null;
            }
            if (artifact.getClassifier() != null && !artifact.getClassifier().isBlank()) {
                return null;
            }
            String key = artifact.getGroupId() + ":" + artifact.getArtifactId();
            Path pomPath = coordToPom.get(key);
            if (pomPath == null) {
                return null;
            }
            String reactorVersion = coordToVersion.get(key);
            if (reactorVersion != null && artifact.getVersion() != null && !artifact.getVersion().isBlank()
                    && !reactorVersion.equals(artifact.getVersion())) {
                return null;
            }
            // For both POM descriptors and reactor JAR artifacts, return the local pom.xml so Aether
            // reads transitive dependencies from the reactor without failing on uninstalled sibling JARs.
            // Reactor artifacts are filtered out of the binary classpath because their .java sources are compiled directly.
            return pomPath.toFile();
        }

        @Override
        public List<String> findVersions(Artifact artifact) {
            if (artifact == null) {
                return List.of();
            }
            String v = coordToVersion.get(artifact.getGroupId() + ":" + artifact.getArtifactId());
            return v != null ? List.of(v) : List.of();
        }
    }
}
