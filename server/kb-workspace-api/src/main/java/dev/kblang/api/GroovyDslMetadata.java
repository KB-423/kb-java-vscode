package dev.kblang.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Runtime Gradle Groovy DSL metadata collected from the live Gradle project model
 * (configurations, registered plugin extensions, and {@code ext} properties).
 */
public class GroovyDslMetadata {
    private List<String> configurations = new ArrayList<>();
    private List<ExtensionInfo> extensions = new ArrayList<>();
    private List<String> extraProperties = new ArrayList<>();

    public GroovyDslMetadata() {
    }

    public List<String> getConfigurations() {
        return configurations;
    }

    public void setConfigurations(List<String> configurations) {
        this.configurations = configurations != null ? configurations : new ArrayList<>();
    }

    public List<ExtensionInfo> getExtensions() {
        return extensions;
    }

    public void setExtensions(List<ExtensionInfo> extensions) {
        this.extensions = extensions != null ? extensions : new ArrayList<>();
    }

    public List<String> getExtraProperties() {
        return extraProperties;
    }

    public void setExtraProperties(List<String> extraProperties) {
        this.extraProperties = extraProperties != null ? extraProperties : new ArrayList<>();
    }

    public static class ExtensionInfo {
        private String name;
        private String typeFqn;
        private List<String> properties = new ArrayList<>();
        private List<String> methods = new ArrayList<>();

        public ExtensionInfo() {
        }

        public ExtensionInfo(String name, String typeFqn, List<String> properties, List<String> methods) {
            this.name = name;
            this.typeFqn = typeFqn;
            this.properties = properties != null ? properties : new ArrayList<>();
            this.methods = methods != null ? methods : new ArrayList<>();
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getTypeFqn() {
            return typeFqn;
        }

        public void setTypeFqn(String typeFqn) {
            this.typeFqn = typeFqn;
        }

        public List<String> getProperties() {
            return properties;
        }

        public void setProperties(List<String> properties) {
            this.properties = properties != null ? properties : new ArrayList<>();
        }

        public List<String> getMethods() {
            return methods;
        }

        public void setMethods(List<String> methods) {
            this.methods = methods != null ? methods : new ArrayList<>();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ExtensionInfo that)) return false;
            return Objects.equals(name, that.name)
                    && Objects.equals(typeFqn, that.typeFqn)
                    && Objects.equals(properties, that.properties)
                    && Objects.equals(methods, that.methods);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, typeFqn, properties, methods);
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof GroovyDslMetadata that)) return false;
        return Objects.equals(configurations, that.configurations)
                && Objects.equals(extensions, that.extensions)
                && Objects.equals(extraProperties, that.extraProperties);
    }

    @Override
    public int hashCode() {
        return Objects.hash(configurations, extensions, extraProperties);
    }
}
