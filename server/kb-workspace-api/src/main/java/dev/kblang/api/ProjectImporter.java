package dev.kblang.api;

import dev.kblang.api.rpc.ImportProjectParams;

import java.nio.file.Path;

/**
 * SPI contract for build tool importers (Gradle, Maven, etc.).
 */
public interface ProjectImporter {
    /**
     * @return build tool identifier, e.g. {@code "gradle"} or {@code "maven"}
     */
    String getBuildTool();

    /**
     * @return true if this importer recognizes the project at {@code rootDir}
     */
    boolean supports(Path rootDir);

    /**
     * Imports the project at {@code rootDir} and resolves source roots and classpath JARs.
     */
    WorkspaceContext importProject(Path rootDir) throws Exception;

    /**
     * Imports the project at {@code rootDir} using explicit configuration and environment options.
     */
    default WorkspaceContext importProject(Path rootDir, ImportProjectParams params) throws Exception {
        return importProject(rootDir);
    }
}
