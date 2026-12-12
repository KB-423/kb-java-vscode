package dev.kblang.api.rpc;

import java.util.ArrayList;
import java.util.List;

/**
 * JSON-RPC response payload for {@code kb/analyzeGroovyScript}, produced by Apache Groovy
 * {@code Phases.CONVERSION} AST parsing (pure syntax, never executing script code).
 */
public class AnalyzeGroovyScriptResult {
    private List<ScriptDiagnostic> diagnostics = new ArrayList<>();
    private List<String> blockPath = new ArrayList<>();
    private List<ScriptSymbol> symbols = new ArrayList<>();
    private List<ScriptFoldingRange> foldingRanges = new ArrayList<>();
    private List<ScriptReference> references = new ArrayList<>();

    public AnalyzeGroovyScriptResult() {
    }

    public List<ScriptDiagnostic> getDiagnostics() {
        return diagnostics;
    }

    public void setDiagnostics(List<ScriptDiagnostic> diagnostics) {
        this.diagnostics = diagnostics != null ? diagnostics : new ArrayList<>();
    }

    public List<String> getBlockPath() {
        return blockPath;
    }

    public void setBlockPath(List<String> blockPath) {
        this.blockPath = blockPath != null ? blockPath : new ArrayList<>();
    }

    public List<ScriptSymbol> getSymbols() {
        return symbols;
    }

    public void setSymbols(List<ScriptSymbol> symbols) {
        this.symbols = symbols != null ? symbols : new ArrayList<>();
    }

    public List<ScriptFoldingRange> getFoldingRanges() {
        return foldingRanges;
    }

    public void setFoldingRanges(List<ScriptFoldingRange> foldingRanges) {
        this.foldingRanges = foldingRanges != null ? foldingRanges : new ArrayList<>();
    }

    public List<ScriptReference> getReferences() {
        return references;
    }

    public void setReferences(List<ScriptReference> references) {
        this.references = references != null ? references : new ArrayList<>();
    }

    public static class ScriptDiagnostic {
        private int startLine;
        private int startCharacter;
        private int endLine;
        private int endCharacter;
        private String severity;
        private String message;

        public ScriptDiagnostic() {
        }

        public ScriptDiagnostic(
                int startLine,
                int startCharacter,
                int endLine,
                int endCharacter,
                String severity,
                String message
        ) {
            this.startLine = startLine;
            this.startCharacter = startCharacter;
            this.endLine = endLine;
            this.endCharacter = endCharacter;
            this.severity = severity;
            this.message = message;
        }

        public int getStartLine() {
            return startLine;
        }

        public int getStartCharacter() {
            return startCharacter;
        }

        public int getEndLine() {
            return endLine;
        }

        public int getEndCharacter() {
            return endCharacter;
        }

        public String getSeverity() {
            return severity;
        }

        public String getMessage() {
            return message;
        }
    }

    public static class ScriptSymbol {
        private String name;
        private String detail;
        private String kind;
        private int startLine;
        private int startCharacter;
        private int endLine;
        private int endCharacter;
        private List<ScriptSymbol> children = new ArrayList<>();

        public ScriptSymbol() {
        }

        public ScriptSymbol(
                String name,
                String detail,
                String kind,
                int startLine,
                int startCharacter,
                int endLine,
                int endCharacter
        ) {
            this.name = name;
            this.detail = detail;
            this.kind = kind;
            this.startLine = startLine;
            this.startCharacter = startCharacter;
            this.endLine = endLine;
            this.endCharacter = endCharacter;
        }

        public String getName() {
            return name;
        }

        public String getDetail() {
            return detail;
        }

        public String getKind() {
            return kind;
        }

        public int getStartLine() {
            return startLine;
        }

        public int getStartCharacter() {
            return startCharacter;
        }

        public int getEndLine() {
            return endLine;
        }

        public int getEndCharacter() {
            return endCharacter;
        }

        public List<ScriptSymbol> getChildren() {
            return children;
        }

        public void setChildren(List<ScriptSymbol> children) {
            this.children = children != null ? children : new ArrayList<>();
        }
    }

    public static class ScriptFoldingRange {
        private int startLine;
        private int endLine;

        public ScriptFoldingRange() {
        }

        public ScriptFoldingRange(int startLine, int endLine) {
            this.startLine = startLine;
            this.endLine = endLine;
        }

        public int getStartLine() {
            return startLine;
        }

        public int getEndLine() {
            return endLine;
        }
    }

    public static class ScriptReference {
        private String kind; // "project" | "include" | "applyFrom" | "versionCatalog"
        private String target;
        private int startLine;
        private int startCharacter;
        private int endLine;
        private int endCharacter;

        public ScriptReference() {
        }

        public ScriptReference(
                String kind,
                String target,
                int startLine,
                int startCharacter,
                int endLine,
                int endCharacter
        ) {
            this.kind = kind;
            this.target = target;
            this.startLine = startLine;
            this.startCharacter = startCharacter;
            this.endLine = endLine;
            this.endCharacter = endCharacter;
        }

        public String getKind() {
            return kind;
        }

        public String getTarget() {
            return target;
        }

        public int getStartLine() {
            return startLine;
        }

        public int getStartCharacter() {
            return startCharacter;
        }

        public int getEndLine() {
            return endLine;
        }

        public int getEndCharacter() {
            return endCharacter;
        }
    }
}
