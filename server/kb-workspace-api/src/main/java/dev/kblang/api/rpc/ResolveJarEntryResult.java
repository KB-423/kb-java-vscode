package dev.kblang.api.rpc;

public class ResolveJarEntryResult {
    private String content;
    private boolean decompiled;
    private String sourceOrigin;

    public ResolveJarEntryResult() {
    }

    public ResolveJarEntryResult(String content, boolean decompiled, String sourceOrigin) {
        this.content = content;
        this.decompiled = decompiled;
        this.sourceOrigin = sourceOrigin;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public boolean isDecompiled() {
        return decompiled;
    }

    public void setDecompiled(boolean decompiled) {
        this.decompiled = decompiled;
    }

    public String getSourceOrigin() {
        return sourceOrigin;
    }

    public void setSourceOrigin(String sourceOrigin) {
        this.sourceOrigin = sourceOrigin;
    }
}
