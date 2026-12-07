package dev.kblang.maven;

import dev.kblang.api.BuildTaskInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.ProjectImporter;
import dev.kblang.api.WorkspaceContext;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Model;
import org.apache.maven.model.Parent;
import org.apache.maven.model.Repository;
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
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.DependencyFilter;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResult;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.util.artifact.JavaScopes;
import org.eclipse.aether.util.filter.DependencyFilterUtils;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Extracts {@link WorkspaceContext} from Maven projects using {@code maven-model-builder}
 * and {@code Maven Resolver (Aether)} without spawning external {@code mvn} processes.
 */
public class MavenProjectImporter implements ProjectImporter {

    private static final RemoteRepository MAVEN_CENTRAL = new RemoteRepository.Builder(
            "central", "default", "https://repo.maven.apache.org/maven2/"
    ).build();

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
        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        WorkspaceContext context = new WorkspaceContext(
                normalizedRoot.toString(),
                normalizedRoot.toString(),
                getBuildTool()
        );

        RepositorySystem repoSystem = new RepositorySystemSupplier().get();
        DefaultRepositorySystemSession session = MavenRepositorySystemUtils.newSession();
        Path localRepoDir = resolveLocalRepoDir();
        session.setLocalRepositoryManager(
                repoSystem.newLocalRepositoryManager(session, new LocalRepository(localRepoDir.toFile()))
        );

        DefaultModelBuilder modelBuilder = new DefaultModelBuilderFactory().newInstance();
        Set<Path> visitedPoms = new LinkedHashSet<>();
        Map<Path, Model> resolvedModels = new LinkedHashMap<>();

        collectModuleModels(normalizedRoot.resolve("pom.xml"), repoSystem, session, modelBuilder, visitedPoms, resolvedModels);

        for (Map.Entry<Path, Model> entry : resolvedModels.entrySet()) {
            Path moduleDir = entry.getKey().getParent();
            Model model = entry.getValue();

            if (context.getTargetJavaVersion() == null) {
                context.setTargetJavaVersion(extractJavaVersion(model));
            }

            // Keep root POM (even if packaging=pom) so the Maven panel can expose root-level global lifecycle goals.
            boolean isRootPom = entry.getKey().equals(normalizedRoot.resolve("pom.xml"));
            boolean hasSources = Files.isDirectory(moduleDir.resolve("src/main/java"))
                    || Files.isDirectory(moduleDir.resolve("src/test/java"));
            if (!isRootPom && "pom".equals(model.getPackaging()) && !hasSources) {
                continue;
            }

            ModuleInfo moduleInfo = buildModuleInfo(moduleDir, model, repoSystem, session, resolvedModels);
            context.getModules().add(moduleInfo);
        }

        return context;
    }

    private void collectModuleModels(
            Path pomPath,
            RepositorySystem repoSystem,
            DefaultRepositorySystemSession session,
            DefaultModelBuilder modelBuilder,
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
        request.setModelResolver(new AetherModelResolver(repoSystem, session, List.of(MAVEN_CENTRAL)));

        ModelBuildingResult result = modelBuilder.build(request);
        Model effectiveModel = result.getEffectiveModel();
        resolvedModels.put(normalizedPom, effectiveModel);

        for (String subModule : effectiveModel.getModules()) {
            Path subPom = normalizedPom.getParent().resolve(subModule).resolve("pom.xml");
            collectModuleModels(subPom, repoSystem, session, modelBuilder, visitedPoms, resolvedModels);
        }
    }

    private ModuleInfo buildModuleInfo(
            Path moduleDir,
            Model model,
            RepositorySystem repoSystem,
            DefaultRepositorySystemSession session,
            Map<Path, Model> reactorModels
    ) {
        String name = model.getArtifactId() != null ? model.getArtifactId() : moduleDir.getFileName().toString();
        ModuleInfo info = new ModuleInfo(name, moduleDir.toString());

        Set<String> sourceRoots = new LinkedHashSet<>();
        Set<String> testSourceRoots = new LinkedHashSet<>();
        Set<String> resourceRoots = new LinkedHashSet<>();

        addIfExists(sourceRoots, moduleDir.resolve("src/main/java"));
        addIfExists(testSourceRoots, moduleDir.resolve("src/test/java"));
        addIfExists(resourceRoots, moduleDir.resolve("src/main/resources"));

        if (model.getBuild() != null) {
            if (model.getBuild().getSourceDirectory() != null) {
                addIfExists(sourceRoots, resolvePath(moduleDir, model.getBuild().getSourceDirectory()));
            }
            if (model.getBuild().getTestSourceDirectory() != null) {
                addIfExists(testSourceRoots, resolvePath(moduleDir, model.getBuild().getTestSourceDirectory()));
            }
            if (model.getBuild().getOutputDirectory() != null) {
                info.setOutputDir(resolvePath(moduleDir, model.getBuild().getOutputDirectory()).toString());
            }
        }
        if (info.getOutputDir() == null) {
            info.setOutputDir(moduleDir.resolve("target/classes").toString());
        }

        List<RemoteRepository> remoteRepos = buildRemoteRepositories(model);
        Set<String> reactorCoords = new LinkedHashSet<>();
        for (Model reactorModel : reactorModels.values()) {
            reactorCoords.add(reactorModel.getGroupId() + ":" + reactorModel.getArtifactId());
        }

        List<org.eclipse.aether.graph.Dependency> aetherDeps = new ArrayList<>();
        for (Dependency dep : model.getDependencies()) {
            if (dep.getGroupId() == null || dep.getArtifactId() == null || dep.getVersion() == null) {
                continue;
            }
            if (reactorCoords.contains(dep.getGroupId() + ":" + dep.getArtifactId())) {
                // Reactor sibling sources are already indexed across workspace modules.
                continue;
            }
            String scope = dep.getScope() != null ? dep.getScope() : JavaScopes.COMPILE;
            String type = dep.getType() != null ? dep.getType() : "jar";
            Artifact artifact = new DefaultArtifact(
                    dep.getGroupId(),
                    dep.getArtifactId(),
                    dep.getClassifier() != null ? dep.getClassifier() : "",
                    type,
                    dep.getVersion()
            );
            aetherDeps.add(new org.eclipse.aether.graph.Dependency(artifact, scope));
        }

        Set<String> classpath = new LinkedHashSet<>();
        Set<String> sourceJars = new LinkedHashSet<>();

        if (!aetherDeps.isEmpty()) {
            try {
                CollectRequest collectRequest = new CollectRequest();
                collectRequest.setDependencies(aetherDeps);
                collectRequest.setRepositories(remoteRepos);

                DependencyFilter filter = DependencyFilterUtils.classpathFilter(
                        JavaScopes.COMPILE, JavaScopes.PROVIDED, JavaScopes.RUNTIME, JavaScopes.TEST
                );
                DependencyRequest depRequest = new DependencyRequest(collectRequest, filter);
                DependencyResult depResult = repoSystem.resolveDependencies(session, depRequest);

                for (ArtifactResult artifactResult : depResult.getArtifactResults()) {
                    Artifact resolved = artifactResult.getArtifact();
                    if (resolved != null && resolved.getFile() != null && resolved.getFile().exists()) {
                        classpath.add(resolved.getFile().toPath().toAbsolutePath().normalize().toString());
                        resolveSourcesJar(repoSystem, session, remoteRepos, resolved)
                                .ifPresent(sourceJars::add);
                    }
                }
            } catch (Exception e) {
                System.err.println("[kb-maven-server] Warning: partial dependency resolution for "
                        + name + ": " + e.getMessage());
            }
        }

        info.getSourceRoots().addAll(sourceRoots);
        info.getTestSourceRoots().addAll(testSourceRoots);
        info.getResourceRoots().addAll(resourceRoots);
        info.getClasspath().addAll(classpath);
        info.getSourceJars().addAll(sourceJars);
        info.getTasks().addAll(standardMavenLifecycle());
        return info;
    }

    private static List<BuildTaskInfo> standardMavenLifecycle() {
        return List.of(
                new BuildTaskInfo("clean", "clean", "lifecycle", "Remove files generated by the previous build"),
                new BuildTaskInfo("validate", "validate", "lifecycle", "Validate the project is correct"),
                new BuildTaskInfo("compile", "compile", "lifecycle", "Compile the source code of the project"),
                new BuildTaskInfo("test", "test", "lifecycle", "Test the compiled source code"),
                new BuildTaskInfo("package", "package", "lifecycle", "Package compiled code in its distributable format"),
                new BuildTaskInfo("verify", "verify", "lifecycle", "Run checks on results of integration tests"),
                new BuildTaskInfo("install", "install", "lifecycle", "Install the package into the local repository"),
                new BuildTaskInfo("site", "site", "lifecycle", "Generate the project's site documentation")
        );
    }

    private java.util.Optional<String> resolveSourcesJar(
            RepositorySystem repoSystem,
            DefaultRepositorySystemSession session,
            List<RemoteRepository> remoteRepos,
            Artifact binArtifact
    ) {
        // Fast local check in ~/.m2 alongside the binary JAR first.
        File binFile = binArtifact.getFile();
        if (binFile != null) {
            String binName = binFile.getName();
            if (binName.endsWith(".jar")) {
                File siblingSources = new File(binFile.getParentFile(),
                        binName.substring(0, binName.length() - 4) + "-sources.jar");
                if (siblingSources.exists()) {
                    return java.util.Optional.of(siblingSources.toPath().toAbsolutePath().normalize().toString());
                }
            }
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
                return java.util.Optional.of(res.getArtifact().getFile().toPath().toAbsolutePath().normalize().toString());
            }
        } catch (Exception ignored) {
            // Missing sources.jar is normal; Vineflower handles fallback decompilation.
        }
        return java.util.Optional.empty();
    }

    private static List<RemoteRepository> buildRemoteRepositories(Model model) {
        List<RemoteRepository> repos = new ArrayList<>();
        if (model.getRepositories() != null) {
            for (Repository repo : model.getRepositories()) {
                if (repo.getUrl() != null && !repo.getUrl().isBlank()) {
                    repos.add(new RemoteRepository.Builder(
                            repo.getId() != null ? repo.getId() : "custom",
                            repo.getLayout() != null ? repo.getLayout() : "default",
                            repo.getUrl()
                    ).build());
                }
            }
        }
        boolean hasCentral = repos.stream().anyMatch(r -> "central".equals(r.getId()));
        if (!hasCentral) {
            repos.add(MAVEN_CENTRAL);
        }
        return repos;
    }

    private static String extractJavaVersion(Model model) {
        Properties props = model.getProperties();
        if (props == null) {
            return null;
        }
        String release = props.getProperty("maven.compiler.release");
        if (release != null && !release.isBlank()) {
            return release.trim();
        }
        String target = props.getProperty("maven.compiler.target");
        if (target != null && !target.isBlank()) {
            return target.trim();
        }
        String source = props.getProperty("maven.compiler.source");
        if (source != null && !source.isBlank()) {
            return source.trim();
        }
        return null;
    }

    private static Path resolveLocalRepoDir() {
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
        if (Files.isDirectory(dir)) {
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
}
