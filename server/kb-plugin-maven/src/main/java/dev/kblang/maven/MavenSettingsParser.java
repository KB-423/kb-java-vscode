package dev.kblang.maven;

import org.eclipse.aether.repository.RemoteRepository;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Lightweight parser for Maven {@code settings.xml} extracting localRepository,
 * offline flag, mirrors, default activeProfiles, and profile properties.
 */
final class MavenSettingsParser {

    static final class ProfileConfig {
        final String id;
        final boolean activeByDefault;
        final Map<String, String> properties = new LinkedHashMap<>();

        ProfileConfig(String id, boolean activeByDefault) {
            this.id = id;
            this.activeByDefault = activeByDefault;
        }
    }

    static final class MirrorConfig {
        final String id;
        final String url;
        final String mirrorOf;

        MirrorConfig(String id, String url, String mirrorOf) {
            this.id = id;
            this.url = url;
            this.mirrorOf = mirrorOf;
        }

        boolean matches(String repoId) {
            if (mirrorOf == null || mirrorOf.isBlank()) {
                return false;
            }
            for (String token : mirrorOf.split(",")) {
                String t = token.trim();
                if ("*".equals(t) || "external:*".equals(t) || t.equals(repoId)) {
                    return true;
                }
            }
            return false;
        }
    }

    static final class ParsedSettings {
        String localRepository;
        boolean offline;
        final List<MirrorConfig> mirrors = new ArrayList<>();
        final List<String> activeProfiles = new ArrayList<>();
        final List<ProfileConfig> profiles = new ArrayList<>();

        Properties activeProperties(List<String> requestedActiveProfiles) {
            Properties props = new Properties();
            List<String> effectiveActive = (requestedActiveProfiles != null && !requestedActiveProfiles.isEmpty())
                    ? requestedActiveProfiles
                    : activeProfiles;
            for (ProfileConfig profile : profiles) {
                boolean enabled = profile.activeByDefault
                        || (profile.id != null && effectiveActive.contains(profile.id));
                if (enabled) {
                    for (Map.Entry<String, String> entry : profile.properties.entrySet()) {
                        props.setProperty(entry.getKey(), entry.getValue());
                    }
                }
            }
            return props;
        }
    }

    private MavenSettingsParser() {
    }

    static ParsedSettings parse(Path settingsFile) {
        ParsedSettings result = new ParsedSettings();
        if (settingsFile == null || !Files.isRegularFile(settingsFile)) {
            return result;
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Document doc = factory.newDocumentBuilder().parse(settingsFile.toFile());
            Element root = doc.getDocumentElement();
            if (root == null) {
                return result;
            }

            String localRepo = childText(root, "localRepository");
            if (localRepo != null && !localRepo.isBlank()) {
                result.localRepository = expandUserHome(localRepo.trim());
            }
            String offlineText = childText(root, "offline");
            if (offlineText != null) {
                result.offline = Boolean.parseBoolean(offlineText.trim());
            }

            Element mirrorsEl = firstChildElement(root, "mirrors");
            if (mirrorsEl != null) {
                NodeList children = mirrorsEl.getChildNodes();
                for (int i = 0; i < children.getLength(); i++) {
                    if (children.item(i) instanceof Element mirrorEl && "mirror".equals(mirrorEl.getTagName())) {
                        String id = childText(mirrorEl, "id");
                        String url = childText(mirrorEl, "url");
                        String mirrorOf = childText(mirrorEl, "mirrorOf");
                        if (url != null && !url.isBlank()) {
                            result.mirrors.add(new MirrorConfig(
                                    id != null && !id.isBlank() ? id.trim() : "mirror",
                                    url.trim(),
                                    mirrorOf != null ? mirrorOf.trim() : "*"
                            ));
                        }
                    }
                }
            }

            Element activeProfilesEl = firstChildElement(root, "activeProfiles");
            if (activeProfilesEl != null) {
                NodeList children = activeProfilesEl.getChildNodes();
                for (int i = 0; i < children.getLength(); i++) {
                    if (children.item(i) instanceof Element apEl && "activeProfile".equals(apEl.getTagName())) {
                        String profile = apEl.getTextContent();
                        if (profile != null && !profile.isBlank()) {
                            result.activeProfiles.add(profile.trim());
                        }
                    }
                }
            }

            Element profilesEl = firstChildElement(root, "profiles");
            if (profilesEl != null) {
                NodeList children = profilesEl.getChildNodes();
                for (int i = 0; i < children.getLength(); i++) {
                    if (children.item(i) instanceof Element profileEl && "profile".equals(profileEl.getTagName())) {
                        String id = childText(profileEl, "id");
                        Element activationEl = firstChildElement(profileEl, "activation");
                        boolean activeByDefault = activationEl != null
                                && Boolean.parseBoolean(String.valueOf(childText(activationEl, "activeByDefault")).trim());
                        ProfileConfig profile = new ProfileConfig(
                                id != null ? id.trim() : "",
                                activeByDefault
                        );
                        Element propsEl = firstChildElement(profileEl, "properties");
                        if (propsEl != null) {
                            NodeList propNodes = propsEl.getChildNodes();
                            for (int j = 0; j < propNodes.getLength(); j++) {
                                if (propNodes.item(j) instanceof Element propEl) {
                                    String key = propEl.getTagName();
                                    String val = propEl.getTextContent();
                                    if (key != null && !key.isBlank() && val != null) {
                                        profile.properties.put(key.trim(), val.trim());
                                    }
                                }
                            }
                        }
                        result.profiles.add(profile);
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[kb-maven-server] Warning: failed to parse settings.xml (" + settingsFile + "): " + e.getMessage());
            e.printStackTrace(System.err);
        }
        return result;
    }

    static List<RemoteRepository> applyMirrors(List<RemoteRepository> repos, ParsedSettings settings) {
        if (settings == null || settings.mirrors.isEmpty()) {
            return repos;
        }
        List<RemoteRepository> result = new ArrayList<>(repos.size());
        for (RemoteRepository repo : repos) {
            RemoteRepository effective = repo;
            for (MirrorConfig mirror : settings.mirrors) {
                if (mirror.matches(repo.getId())) {
                    effective = new RemoteRepository.Builder(mirror.id, "default", mirror.url)
                            .setMirroredRepositories(List.of(repo))
                            .build();
                    break;
                }
            }
            result.add(effective);
        }
        return result;
    }

    private static String expandUserHome(String path) {
        if (path.startsWith("${user.home}")) {
            return System.getProperty("user.home") + path.substring("${user.home}".length());
        }
        if (path.startsWith("~/")) {
            return System.getProperty("user.home") + path.substring(1);
        }
        return path;
    }

    private static Element firstChildElement(Element parent, String tagName) {
        NodeList list = parent.getChildNodes();
        for (int i = 0; i < list.getLength(); i++) {
            Node n = list.item(i);
            if (n instanceof Element el && tagName.equals(el.getTagName())) {
                return el;
            }
        }
        return null;
    }

    private static String childText(Element parent, String tagName) {
        Element el = firstChildElement(parent, tagName);
        return el != null ? el.getTextContent() : null;
    }
}
