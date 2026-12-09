package dev.kblang.maven.worker;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class LifecycleDescriptorReader {
    record Definition(
            List<LifecycleInfo> lifecycles,
            Map<String, List<DefaultBindingInfo>> defaultBindings,
            String mavenVersion
    ) {
    }

    private LifecycleDescriptorReader() {
    }

    static Definition read(Path mavenHome) throws Exception {
        Path lib = mavenHome.resolve("lib");
        Path coreJar;
        try (var files = Files.list(lib)) {
            coreJar = files
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().startsWith("maven-core-"))
                    .filter(path -> path.getFileName().toString().endsWith(".jar"))
                    .sorted(Comparator.comparing(Path::toString))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "No maven-core JAR found under " + lib
                    ));
        }
        String fileName = coreJar.getFileName().toString();
        String version = fileName.substring(
                "maven-core-".length(),
                fileName.length() - ".jar".length()
        );

        DocumentBuilderFactory factory = secureFactory();
        try (ZipFile zip = new ZipFile(coreJar.toFile())) {
            ZipEntry descriptor = zip.getEntry("META-INF/plexus/components.xml");
            if (descriptor == null) {
                throw new IllegalStateException("Maven Core components.xml not found in " + coreJar);
            }
            try (InputStream input = zip.getInputStream(descriptor)) {
                Document document = factory.newDocumentBuilder().parse(input);
                return new Definition(
                        parseLifecycles(document),
                        parseDefaultBindings(document),
                        version
                );
            }
        }
    }

    private static List<LifecycleInfo> parseLifecycles(Document document) {
        List<LifecycleInfo> result = new ArrayList<>();
        NodeList components = document.getElementsByTagName("component");
        for (int i = 0; i < components.getLength(); i++) {
            if (!(components.item(i) instanceof Element component)) {
                continue;
            }
            if (!"org.apache.maven.lifecycle.Lifecycle".equals(childText(component, "role"))) {
                continue;
            }
            Element configuration = firstChild(component, "configuration");
            if (configuration == null) {
                continue;
            }
            String id = childText(configuration, "id");
            Element phasesNode = firstChild(configuration, "phases");
            if (id == null || phasesNode == null) {
                continue;
            }
            LifecycleInfo lifecycle = new LifecycleInfo();
            lifecycle.id = id;
            NodeList phases = phasesNode.getChildNodes();
            for (int j = 0; j < phases.getLength(); j++) {
                if (phases.item(j) instanceof Element phase && "phase".equals(phase.getTagName())) {
                    String value = phase.getTextContent();
                    if (value != null && !value.isBlank()) {
                        lifecycle.phases.add(value.trim());
                    }
                }
            }
            if (!lifecycle.phases.isEmpty()) {
                result.add(lifecycle);
            }
        }
        return result;
    }

    private static Map<String, List<DefaultBindingInfo>> parseDefaultBindings(Document document) {
        Map<String, List<DefaultBindingInfo>> result = new LinkedHashMap<>();
        NodeList components = document.getElementsByTagName("component");
        for (int i = 0; i < components.getLength(); i++) {
            if (!(components.item(i) instanceof Element component)) {
                continue;
            }
            if (!"org.apache.maven.lifecycle.mapping.LifecycleMapping".equals(
                    childText(component, "role"))) {
                continue;
            }
            String packaging = childText(component, "role-hint");
            Element configuration = firstChild(component, "configuration");
            if (packaging == null || configuration == null) {
                continue;
            }
            Element lifecycles = firstChild(configuration, "lifecycles");
            if (lifecycles == null) {
                continue;
            }
            List<DefaultBindingInfo> bindings = result.computeIfAbsent(
                    packaging, ignored -> new ArrayList<>()
            );
            for (Element lifecycle : children(lifecycles, "lifecycle")) {
                if (!"default".equals(childText(lifecycle, "id"))) {
                    continue;
                }
                Element phases = firstChild(lifecycle, "phases");
                if (phases == null) {
                    continue;
                }
                NodeList phaseNodes = phases.getChildNodes();
                for (int j = 0; j < phaseNodes.getLength(); j++) {
                    if (!(phaseNodes.item(j) instanceof Element phase)) {
                        continue;
                    }
                    String raw = phase.getTextContent();
                    if (raw == null || raw.isBlank()) {
                        continue;
                    }
                    for (String coordinate : raw.trim().split("\\s*,\\s*")) {
                        String[] parts = coordinate.trim().split(":");
                        if (parts.length != 4) {
                            continue;
                        }
                        DefaultBindingInfo binding = new DefaultBindingInfo();
                        binding.phase = phase.getTagName();
                        binding.groupId = parts[0];
                        binding.artifactId = parts[1];
                        binding.version = parts[2];
                        binding.goal = parts[3];
                        bindings.add(binding);
                    }
                }
            }
        }
        return result;
    }

    private static DocumentBuilderFactory secureFactory() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory;
    }

    private static Element firstChild(Element parent, String name) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element element && name.equals(element.getTagName())) {
                return element;
            }
        }
        return null;
    }

    private static List<Element> children(Element parent, String name) {
        List<Element> result = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element element && name.equals(element.getTagName())) {
                result.add(element);
            }
        }
        return result;
    }

    private static String childText(Element parent, String name) {
        Element child = firstChild(parent, name);
        if (child == null || child.getTextContent() == null || child.getTextContent().isBlank()) {
            return null;
        }
        return child.getTextContent().trim();
    }
}
