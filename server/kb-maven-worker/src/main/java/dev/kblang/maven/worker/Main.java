package dev.kblang.maven.worker;

import com.google.gson.GsonBuilder;

import java.nio.file.Files;
import java.nio.file.Path;

public final class Main {
    private Main() {
    }

    public static void main(String[] args) {
        WorkerResult result = new WorkerResult();
        try {
            WorkerArguments arguments = WorkerArguments.parse(args);
            Path projectRoot = arguments.projectRoot.toAbsolutePath().normalize();
            MavenHomeResolver.MavenDistribution distribution =
                    MavenHomeResolver.resolve(projectRoot, arguments.mavenHome);
            LifecycleDescriptorReader.Definition lifecycle =
                    LifecycleDescriptorReader.read(distribution.home());

            result.mavenHome = distribution.home().toString();
            result.mavenVersion = lifecycle.mavenVersion();
            result.source = distribution.source();
            result.lifecycles.addAll(lifecycle.lifecycles());
            result.defaultBindings.putAll(lifecycle.defaultBindings());
            result.resolved = true;

            Path output = Files.createTempFile("kb-maven-effective-", ".xml");
            try {
                MavenCliRunner.generateEffectivePom(
                        distribution.home(),
                        projectRoot,
                        arguments,
                        output
                );
                result.projects.addAll(EffectivePomParser.parse(output));
            } catch (Exception e) {
                result.warnings.add("Effective POM unavailable: " + e.getMessage());
                System.err.println("[maven-worker] Warning: " + e.getMessage());
            } finally {
                Files.deleteIfExists(output);
            }
        } catch (Exception e) {
            result.warnings.add(String.valueOf(e.getMessage()));
            System.err.println("[maven-worker] Failed to resolve Maven runtime: " + e.getMessage());
        }

        System.out.println(new GsonBuilder().serializeNulls().create().toJson(result));
    }
}
