package dev.kblang.maven.worker;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class EffectivePomParser {
    private EffectivePomParser() {
    }

    static List<EffectiveProjectInfo> parse(Path effectivePom) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);

        Document document = factory.newDocumentBuilder().parse(effectivePom.toFile());
        Element root = document.getDocumentElement();
        List<EffectiveProjectInfo> result = new ArrayList<>();
        if (root != null) {
            if ("project".equals(root.getTagName())) {
                EffectiveProjectInfo info = parseProject(root);
                if (info != null) {
                    result.add(info);
                }
            } else {
                NodeList children = root.getChildNodes();
                for (int i = 0; i < children.getLength(); i++) {
                    if (children.item(i) instanceof Element child && "project".equals(child.getTagName())) {
                        EffectiveProjectInfo info = parseProject(child);
                        if (info != null) {
                            result.add(info);
                        }
                    }
                }
            }
        }
        return result;
    }

    private static EffectiveProjectInfo parseProject(Element project) {
        String artifactId = childText(project, "artifactId");
        if (artifactId == null) {
            return null;
        }
        EffectiveProjectInfo info = new EffectiveProjectInfo();
        info.groupId = childText(project, "groupId");
        info.artifactId = artifactId;
        info.version = childText(project, "version");
        String packaging = childText(project, "packaging");
        info.packaging = packaging != null ? packaging : "jar";

        Element build = firstChild(project, "build");
        if (build != null) {
            Element directory = firstChild(build, "directory");
            if (directory != null && directory.getTextContent() != null
                    && !directory.getTextContent().isBlank()) {
                Path buildDir = Path.of(directory.getTextContent().trim())
                        .toAbsolutePath().normalize();
                Path candidate = buildDir.getParent();
                Path foundRoot = candidate;
                for (int depth = 0; depth < 4 && candidate != null; depth++) {
                    if (java.nio.file.Files.isRegularFile(candidate.resolve("pom.xml"))) {
                        foundRoot = candidate;
                        break;
                    }
                    candidate = candidate.getParent();
                }
                info.moduleRoot = foundRoot != null ? foundRoot.toString() : null;
            }
            Element plugins = firstChild(build, "plugins");
            if (plugins != null) {
                for (Element plugin : children(plugins, "plugin")) {
                    EffectivePluginInfo pluginInfo = parsePlugin(plugin);
                    if (pluginInfo != null) {
                        info.plugins.add(pluginInfo);
                    }
                }
            }
        }
        return info;
    }

    private static EffectivePluginInfo parsePlugin(Element plugin) {
        String artifactId = childText(plugin, "artifactId");
        if (artifactId == null) {
            return null;
        }
        EffectivePluginInfo info = new EffectivePluginInfo();
        String groupId = childText(plugin, "groupId");
        info.groupId = groupId != null ? groupId : "org.apache.maven.plugins";
        info.artifactId = artifactId;
        info.version = childText(plugin, "version");
        Element executions = firstChild(plugin, "executions");
        if (executions != null) {
            for (Element execution : children(executions, "execution")) {
                EffectiveExecutionInfo executionInfo = new EffectiveExecutionInfo();
                executionInfo.id = childText(execution, "id");
                executionInfo.phase = childText(execution, "phase");
                Element goals = firstChild(execution, "goals");
                if (goals != null) {
                    for (Element goal : children(goals, "goal")) {
                        String value = goal.getTextContent();
                        if (value != null && !value.isBlank()) {
                            executionInfo.goals.add(value.trim());
                        }
                    }
                }
                if (!executionInfo.goals.isEmpty()) {
                    info.executions.add(executionInfo);
                }
            }
        }
        return info;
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

    private static Element firstChild(Element parent, String name) {
        List<Element> found = children(parent, name);
        return found.isEmpty() ? null : found.get(0);
    }

    private static String childText(Element parent, String name) {
        Element child = firstChild(parent, name);
        if (child == null || child.getTextContent() == null || child.getTextContent().isBlank()) {
            return null;
        }
        return child.getTextContent().trim();
    }
}
