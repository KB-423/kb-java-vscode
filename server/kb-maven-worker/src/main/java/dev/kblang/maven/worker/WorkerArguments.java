package dev.kblang.maven.worker;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class WorkerArguments {
    Path projectRoot;
    String mavenHome;
    String settingsFile;
    String localRepository;
    String javaHome;
    List<String> profiles = new ArrayList<>();
    boolean offline;

    static WorkerArguments parse(String[] args) {
        WorkerArguments result = new WorkerArguments();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--project" -> result.projectRoot = Path.of(requireValue(args, ++i, arg));
                case "--maven-home" -> result.mavenHome = requireValue(args, ++i, arg);
                case "--settings" -> result.settingsFile = requireValue(args, ++i, arg);
                case "--local-repository" -> result.localRepository = requireValue(args, ++i, arg);
                case "--java-home" -> result.javaHome = requireValue(args, ++i, arg);
                case "--profiles" -> {
                    for (String profile : requireValue(args, ++i, arg).split(",")) {
                        if (!profile.isBlank()) {
                            result.profiles.add(profile.trim());
                        }
                    }
                }
                case "--offline" -> result.offline = true;
                default -> throw new IllegalArgumentException("Unknown argument: " + arg);
            }
        }
        if (result.projectRoot == null) {
            throw new IllegalArgumentException("--project is required");
        }
        return result;
    }

    private static String requireValue(String[] args, int index, String option) {
        if (index >= args.length || args[index].isBlank()) {
            throw new IllegalArgumentException(option + " requires a value");
        }
        return args[index];
    }
}
