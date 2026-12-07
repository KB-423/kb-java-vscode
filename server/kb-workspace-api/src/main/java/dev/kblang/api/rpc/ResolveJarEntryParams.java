package dev.kblang.api.rpc;

public class ResolveJarEntryParams {
    private String uri;

    public ResolveJarEntryParams() {
    }

    public ResolveJarEntryParams(String uri) {
        this.uri = uri;
    }

    public String getUri() {
        return uri;
    }

    public void setUri(String uri) {
        this.uri = uri;
    }
}
