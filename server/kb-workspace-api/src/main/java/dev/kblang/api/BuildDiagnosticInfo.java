package dev.kblang.api;

import java.util.Objects;

/**
 * A non-fatal diagnostic emitted while importing a build model.
 */
public class BuildDiagnosticInfo {
    private String code;
    private String severity;
    private String message;

    public BuildDiagnosticInfo() {
    }

    public BuildDiagnosticInfo(String code, String severity, String message) {
        this.code = code;
        this.severity = severity;
        this.message = message;
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public String getSeverity() {
        return severity;
    }

    public void setSeverity(String severity) {
        this.severity = severity;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof BuildDiagnosticInfo that)) return false;
        return Objects.equals(code, that.code)
                && Objects.equals(severity, that.severity)
                && Objects.equals(message, that.message);
    }

    @Override
    public int hashCode() {
        return Objects.hash(code, severity, message);
    }
}
