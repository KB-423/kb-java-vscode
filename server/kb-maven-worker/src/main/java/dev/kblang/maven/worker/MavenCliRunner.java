package dev.kblang.maven.worker;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class MavenCliRunner {
    private MavenCliRunner() {
    }

    static void generateEffectivePom(
            Path mavenHome,
            Path projectRoot,
            WorkerArguments arguments,
            Path output
    ) throws Exception {
        List<URL> urls = new ArrayList<>();
        for (String directory : List.of("boot", "lib")) {
            Path jarDirectory = mavenHome.resolve(directory);
            if (!Files.isDirectory(jarDirectory)) {
                continue;
            }
            try (var files = Files.list(jarDirectory)) {
                files.filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().endsWith(".jar"))
                        .sorted(Comparator.comparing(Path::toString))
                        .forEach(path -> {
                            try {
                                urls.add(path.toUri().toURL());
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                        });
            }
        }

        String previousMavenHome = System.getProperty("maven.home");
        String previousProjectRoot = System.getProperty("maven.multiModuleProjectDirectory");
        ClassLoader previousContext = Thread.currentThread().getContextClassLoader();
        PrintStream previousOut = System.out;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        try (URLClassLoader loader = new URLClassLoader(
                urls.toArray(URL[]::new),
                ClassLoader.getPlatformClassLoader()
        )) {
            PrintStream capturedOut = new PrintStream(stdout, true, StandardCharsets.UTF_8);
            PrintStream capturedErr = new PrintStream(stderr, true, StandardCharsets.UTF_8);
            // Redirect System.out during in-process MavenCli execution so plugin/extension prints never corrupt JSON stdout.
            System.setOut(capturedOut);
            System.setProperty("maven.home", mavenHome.toString());
            System.setProperty("maven.multiModuleProjectDirectory", projectRoot.toString());
            Thread.currentThread().setContextClassLoader(loader);

            Class<?> cliClass = Class.forName("org.apache.maven.cli.MavenCli", true, loader);
            Object cli = cliClass.getConstructor().newInstance();
            Method doMain = cliClass.getMethod(
                    "doMain",
                    String[].class,
                    String.class,
                    PrintStream.class,
                    PrintStream.class
            );
            int exitCode = (Integer) doMain.invoke(
                    cli,
                    mavenArguments(arguments, output),
                    projectRoot.toString(),
                    capturedOut,
                    capturedErr
            );
            String log = stderr.toString(StandardCharsets.UTF_8);
            if (!log.isBlank()) {
                System.err.print(log);
            }
            if (exitCode != 0) {
                throw new IllegalStateException(
                        "Maven effective POM generation failed with exit code " + exitCode
                );
            }
            if (!Files.isRegularFile(output)) {
                throw new IllegalStateException(
                        "Maven did not create the effective POM at " + output
                );
            }
        } finally {
            System.setOut(previousOut);
            Thread.currentThread().setContextClassLoader(previousContext);
            restoreProperty("maven.home", previousMavenHome);
            restoreProperty("maven.multiModuleProjectDirectory", previousProjectRoot);
        }
    }

    private static String[] mavenArguments(WorkerArguments arguments, Path output) {
        List<String> result = new ArrayList<>(List.of(
                "-B",
                "-q",
                "help:effective-pom",
                "-Doutput=" + output
        ));
        if (arguments.settingsFile != null && !arguments.settingsFile.isBlank()) {
            result.add("-s");
            result.add(arguments.settingsFile);
        }
        if (arguments.localRepository != null && !arguments.localRepository.isBlank()) {
            result.add("-Dmaven.repo.local=" + arguments.localRepository);
        }
        if (!arguments.profiles.isEmpty()) {
            result.add("-P");
            result.add(String.join(",", arguments.profiles));
        }
        if (arguments.offline) {
            result.add("-o");
        }
        return result.toArray(String[]::new);
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
