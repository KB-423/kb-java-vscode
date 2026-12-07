package dev.kblang.api.rpc;

public class HealthResponse {
    private String status;
    private String server;
    private String version;

    public HealthResponse() {
    }

    public HealthResponse(String status, String server, String version) {
        this.status = status;
        this.server = server;
        this.version = version;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getServer() {
        return server;
    }

    public void setServer(String server) {
        this.server = server;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }
}
