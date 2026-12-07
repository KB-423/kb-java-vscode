package dev.kblang.api.rpc;

public class ImportProjectParams {
    private String rootDir;

    public ImportProjectParams() {
    }

    public ImportProjectParams(String rootDir) {
        this.rootDir = rootDir;
    }

    public String getRootDir() {
        return rootDir;
    }

    public void setRootDir(String rootDir) {
        this.rootDir = rootDir;
    }
}
