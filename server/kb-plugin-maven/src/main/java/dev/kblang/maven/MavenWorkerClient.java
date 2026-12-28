package dev.kblang.maven;

import com.google.gson.Gson;
import dev.kblang.api.rpc.ImportProjectParams;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

interface MavenLifecycleProvider {
    MavenWorkerModel inspect(
            Path projectRoot,
            ImportProjectParams params,
            Path settingsFile,
            Path localRepository
    );
}

final class MavenWorkerClient implements MavenLifecycleProvider {
    private static final long WORKER_TIMEOUT_SECONDS = 120;

    @Override
    public MavenWorkerModel inspect(
            Path projectRoot,
            ImportProjectParams params,
            Path settingsFile,
            Path localRepository
    ) {
        String classpath = resolveWorkerClasspath(params);
        if (classpath == null || classpath.isBlank()) {
            MavenWorkerModel unavailable = new MavenWorkerModel();
            unavailable.warnings.add("maven-worker runtime was not found");
            System.err.println("[kb-maven-server] maven-worker runtime was not found");
            return unavailable;
        }

        List<String> command = new ArrayList<>();
        command.add(javaExecutable(params));
        command.add("-cp");
        command.add(classpath);
        command.add("dev.kblang.maven.worker.Main");
        command.add("--project");
        command.add(projectRoot.toString());
        if (params != null && params.getMavenHome() != null && !params.getMavenHome().isBlank()) {
            command.add("--maven-home");
            command.add(params.getMavenHome().trim());
        }
        if (settingsFile != null && Files.isRegularFile(settingsFile)) {
            command.add("--settings");
            command.add(settingsFile.toString());
        }
        if (localRepository != null) {
            command.add("--local-repository");
            command.add(localRepository.toString());
        }
        if (params != null) {
            if (params.getJavaHome() != null && !params.getJavaHome().isBlank()) {
                command.add("--java-home");
                command.add(params.getJavaHome().trim());
            }
            if (params.getProfiles() != null && !params.getProfiles().isEmpty()) {
                command.add("--profiles");
                command.add(String.join(",", params.getProfiles()));
            }
            if (params.isOffline()) {
                command.add("--offline");
            }
        }

        Process process = null;
        CompletableFuture<byte[]> stdout = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectError(ProcessBuilder.Redirect.INHERIT);
            process = builder.start();
            Process startedProcess = process;
            stdout = CompletableFuture.supplyAsync(() -> {
                try (InputStream input = startedProcess.getInputStream()) {
                    return input.readAllBytes();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            boolean exited = process.waitFor(WORKER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!exited) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                stdout.cancel(true);
                throw new IllegalStateException("maven-worker timed out");
            }
            byte[] json = stdout.get(10, TimeUnit.SECONDS);
            if (process.exitValue() != 0) {
                throw new IllegalStateException(
                        "maven-worker exited with code " + process.exitValue()
                );
            }
            MavenWorkerModel model = new Gson().fromJson(
                    new String(json, StandardCharsets.UTF_8),
                    MavenWorkerModel.class
            );
            if (model == null) {
                throw new IllegalStateException("maven-worker returned no model");
            }
            System.err.println("[kb-maven-server] maven-worker: Maven="
                    + model.mavenVersion + " home=" + model.mavenHome
                    + " source=" + model.source
                    + " lifecycles=" + model.lifecycles.size()
                    + " projects=" + model.projects.size());
            for (String warning : model.warnings) {
                System.err.println("[kb-maven-server] maven-worker warning: " + warning);
            }
            return model;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            if (stdout != null) {
                stdout.cancel(true);
            }
            MavenWorkerModel unavailable = new MavenWorkerModel();
            unavailable.warnings.add("maven-worker interrupted");
            return unavailable;
        } catch (Exception e) {
            if (stdout != null) {
                stdout.cancel(true);
            }
            MavenWorkerModel unavailable = new MavenWorkerModel();
            unavailable.warnings.add(e.getMessage());
            System.err.println("[kb-maven-server] maven-worker failed: " + e.getMessage());
            return unavailable;
        }
    }

    private static String resolveWorkerClasspath(ImportProjectParams params) {
        if (params != null && params.getMavenWorkerClasspath() != null
                && !params.getMavenWorkerClasspath().isBlank()) {
            return params.getMavenWorkerClasspath().trim();
        }
        String configured = System.getenv("KB_MAVEN_WORKER_CLASSPATH");
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }

        try {
            Path location = Path.of(
                    MavenWorkerClient.class.getProtectionDomain()
                            .getCodeSource().getLocation().toURI()
            ).toAbsolutePath().normalize();
            Path directory = Files.isDirectory(location) ? location : location.getParent();
            for (Path current = directory; current != null; current = current.getParent()) {
                for (Path candidate : List.of(
                        current.resolve("server/maven-worker/lib"),
                        current.resolve("server/kb-maven-worker/build/install/maven-worker/lib"),
                        current.resolve("maven-worker/lib"),
                        current.resolve("kb-maven-worker/build/install/maven-worker/lib")
                )) {
                    if (containsJar(candidate)) {
                        return candidate.resolve("*").toString();
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[kb-maven-server] Failed to locate maven-worker classpath: " + e.getMessage());
        }
        return null;
    }

    private static boolean containsJar(Path directory) {
        if (!Files.isDirectory(directory)) {
            return false;
        }
        try (var files = Files.list(directory)) {
            return files.anyMatch(path -> Files.isRegularFile(path)
                    && path.getFileName().toString().endsWith(".jar"));
        } catch (Exception e) {
            System.err.println("[kb-maven-server] Failed to list directory " + directory + ": " + e.getMessage());
            return false;
        }
    }

    private static String javaExecutable(ImportProjectParams params) {
        String binName = System.getProperty("os.name", "").toLowerCase().contains("windows")
                ? "java.exe"
                : "java";
        if (params != null && params.getJavaHome() != null && !params.getJavaHome().isBlank()) {
            Path custom = Path.of(params.getJavaHome().trim(), "bin", binName);
            if (Files.isRegularFile(custom)) {
                return custom.toString();
            }
        }
        Path executable = Path.of(System.getProperty("java.home"), "bin", binName);
        return Files.isRegularFile(executable) ? executable.toString() : "java";
    }
}

final class MavenWorkerModel {
    String mavenHome;
    String mavenVersion;
    String source;
    boolean resolved;
    List<WorkerLifecycle> lifecycles = new ArrayList<>();
    Map<String, List<WorkerDefaultBinding>> defaultBindings = new LinkedHashMap<>();
    List<WorkerProject> projects = new ArrayList<>();
    List<String> warnings = new ArrayList<>();

    WorkerProject projectFor(Path moduleDir, String groupId, String artifactId, String version) {
        Path normalized = moduleDir.toAbsolutePath().normalize();
        for (WorkerProject project : projects) {
            if (project.moduleRoot != null) {
                try {
                    if (Path.of(project.moduleRoot).toAbsolutePath().normalize().equals(normalized)) {
                        return project;
                    }
                } catch (Exception e) {
                    System.err.println("[kb-maven-server] Invalid worker moduleRoot '" + project.moduleRoot + "': " + e.getMessage());
                }
            }
        }
        for (WorkerProject project : projects) {
            if (equalsNullable(groupId, project.groupId)
                    && equalsNullable(artifactId, project.artifactId)
                    && equalsNullable(version, project.version)) {
                return project;
            }
        }
        return null;
    }

    private static boolean equalsNullable(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }
}

final class WorkerLifecycle {
    String id;
    List<String> phases = new ArrayList<>();
}

final class WorkerDefaultBinding {
    String phase;
    String groupId;
    String artifactId;
    String version;
    String goal;
}

final class WorkerProject {
    String groupId;
    String artifactId;
    String version;
    String packaging;
    String moduleRoot;
    List<WorkerPlugin> plugins = new ArrayList<>();
}

final class WorkerPlugin {
    String groupId;
    String artifactId;
    String version;
    List<WorkerExecution> executions = new ArrayList<>();
}

final class WorkerExecution {
    String id;
    String phase;
    List<String> goals = new ArrayList<>();
}
