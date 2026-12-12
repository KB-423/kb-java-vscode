package dev.kblang.api.rpc;

/**
 * JSON-RPC request parameters for {@code kb/analyzeGroovyScript}.
 */
public class AnalyzeGroovyScriptParams {
    private String uri;
    private String content;
    private Integer line;
    private Integer character;

    public AnalyzeGroovyScriptParams() {
    }

    public AnalyzeGroovyScriptParams(String uri, String content, Integer line, Integer character) {
        this.uri = uri;
        this.content = content;
        this.line = line;
        this.character = character;
    }

    public String getUri() {
        return uri;
    }

    public void setUri(String uri) {
        this.uri = uri;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public Integer getLine() {
        return line;
    }

    public void setLine(Integer line) {
        this.line = line;
    }

    public Integer getCharacter() {
        return character;
    }

    public void setCharacter(Integer character) {
        this.character = character;
    }
}
