package dev.kblang.maven;

import dev.kblang.api.rpc.ImportProjectParams;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

final class TestMavenLifecycleProvider implements MavenLifecycleProvider {
    @Override
    public MavenWorkerModel inspect(
            Path projectRoot,
            ImportProjectParams params,
            Path settingsFile,
            Path localRepository
    ) {
        MavenWorkerModel model = new MavenWorkerModel();
        model.resolved = true;
        model.mavenVersion = "test";
        model.mavenHome = "test";
        model.source = "test";

        WorkerLifecycle clean = new WorkerLifecycle();
        clean.id = "clean";
        clean.phases.addAll(List.of("pre-clean", "clean", "post-clean"));
        WorkerLifecycle defaults = new WorkerLifecycle();
        defaults.id = "default";
        defaults.phases.addAll(List.of(
                "validate", "initialize", "generate-sources", "process-sources",
                "generate-resources", "process-resources", "compile", "process-classes",
                "generate-test-sources", "process-test-sources", "generate-test-resources",
                "process-test-resources", "test-compile", "process-test-classes", "test",
                "prepare-package", "package", "pre-integration-test", "integration-test",
                "post-integration-test", "verify", "install", "deploy"
        ));
        WorkerLifecycle site = new WorkerLifecycle();
        site.id = "site";
        site.phases.addAll(List.of("pre-site", "site", "post-site", "site-deploy"));
        model.lifecycles.addAll(List.of(clean, defaults, site));

        try (var files = Files.walk(projectRoot, 2)) {
            for (Path pom : files
                    .filter(path -> "pom.xml".equals(path.getFileName().toString()))
                    .toList()) {
                WorkerProject project = parseProject(pom);
                if (project != null) {
                    model.projects.add(project);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return model;
    }

    private static WorkerProject parseProject(Path pom) throws Exception {
        Document document = DocumentBuilderFactory.newInstance()
                .newDocumentBuilder()
                .parse(pom.toFile());
        Element root = document.getDocumentElement();
        String artifactId = childText(root, "artifactId");
        if (artifactId == null) {
            return null;
        }
        WorkerProject project = new WorkerProject();
        project.groupId = childText(root, "groupId");
        project.artifactId = artifactId;
        project.version = childText(root, "version");
        String packaging = childText(root, "packaging");
        project.packaging = packaging != null ? packaging : "jar";
        project.moduleRoot = pom.getParent().toAbsolutePath().normalize().toString();

        addPlugin(project, "maven-clean-plugin", "3.2.0",
                "default-clean", "clean", "clean");
        addPlugin(project, "maven-install-plugin", "3.1.2",
                "default-install", "install", "install");
        addPlugin(project, "maven-deploy-plugin", "3.1.2",
                "default-deploy", "deploy", "deploy");
        addPlugin(project, "maven-site-plugin", "3.12.1",
                "default-site", "site", "site");
        if (!"pom".equals(project.packaging)) {
            addPlugin(project, "maven-resources-plugin", "3.3.1",
                    "default-resources", "process-resources", "resources");
            addPlugin(project, "maven-resources-plugin", "3.3.1",
                    "default-testResources", "process-test-resources", "testResources");
            addPlugin(project, "maven-compiler-plugin", "3.13.0",
                    "default-compile", "compile", "compile");
            addPlugin(project, "maven-compiler-plugin", "3.13.0",
                    "default-testCompile", "test-compile", "testCompile");
            addPlugin(project, "maven-surefire-plugin", "3.2.5",
                    "default-test", "test", "test");
            addPlugin(project, "maven-jar-plugin", "3.4.1",
                    "default-jar", "package", "jar");
        }
        return project;
    }

    private static void addPlugin(
            WorkerProject project,
            String artifactId,
            String version,
            String executionId,
            String phase,
            String goal
    ) {
        WorkerPlugin plugin = project.plugins.stream()
                .filter(existing -> artifactId.equals(existing.artifactId))
                .findFirst()
                .orElseGet(() -> {
                    WorkerPlugin created = new WorkerPlugin();
                    created.groupId = "org.apache.maven.plugins";
                    created.artifactId = artifactId;
                    created.version = version;
                    project.plugins.add(created);
                    return created;
                });
        WorkerExecution execution = new WorkerExecution();
        execution.id = executionId;
        execution.phase = phase;
        execution.goals.add(goal);
        plugin.executions.add(execution);
    }

    private static String childText(Element parent, String name) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element element && name.equals(element.getTagName())) {
                String value = element.getTextContent();
                return value == null || value.isBlank() ? null : value.trim();
            }
        }
        return null;
    }
}
