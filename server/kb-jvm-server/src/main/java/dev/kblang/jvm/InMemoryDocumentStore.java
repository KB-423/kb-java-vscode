package dev.kblang.jvm;

import dev.kblang.api.plugin.SharedDocumentStore;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe JVM-wide document buffer shared across Java and Kotlin plugins in {@code kb-jvm-server}.
 */
public final class InMemoryDocumentStore implements SharedDocumentStore {

    private final Map<URI, String> openDocuments = new ConcurrentHashMap<>();
    private final Map<URI, String> openLanguageIds = new ConcurrentHashMap<>();
    private final AtomicLong revision = new AtomicLong(1);

    public void open(URI rawUri, String languageId, String text) {
        URI uri = normalize(rawUri);
        if (text != null) {
            openDocuments.put(uri, text);
        }
        if (languageId != null) {
            openLanguageIds.put(uri, languageId);
        }
        revision.incrementAndGet();
    }

    public void applyChanges(URI rawUri, List<TextDocumentContentChangeEvent> changes) {
        if (changes == null || changes.isEmpty()) {
            return;
        }
        URI uri = normalize(rawUri);
        openDocuments.computeIfPresent(uri, (key, existing) -> {
            String text = existing;
            for (TextDocumentContentChangeEvent change : changes) {
                Range range = change.getRange();
                if (range == null) {
                    text = change.getText() != null ? change.getText() : "";
                } else {
                    int start = positionToOffset(text, range.getStart());
                    int end = positionToOffset(text, range.getEnd());
                    if (start >= 0 && end >= start && end <= text.length()) {
                        String replacement = change.getText() != null ? change.getText() : "";
                        text = text.substring(0, start) + replacement + text.substring(end);
                    }
                    // Ignore out-of-bounds incremental edits rather than clobbering the whole document.
                }
            }
            return text;
        });
        revision.incrementAndGet();
    }

    public void close(URI rawUri) {
        URI uri = normalize(rawUri);
        openDocuments.remove(uri);
        openLanguageIds.remove(uri);
        revision.incrementAndGet();
    }

    public Optional<String> getLanguageId(URI rawUri) {
        return Optional.ofNullable(openLanguageIds.get(normalize(rawUri)));
    }

    @Override
    public Optional<String> getOpenContent(URI rawUri) {
        return Optional.ofNullable(openDocuments.get(normalize(rawUri)));
    }

    @Override
    public String readCurrentContent(URI rawUri) {
        URI uri = normalize(rawUri);
        String open = openDocuments.get(uri);
        return open != null ? open : readDisk(uri);
    }

    @Override
    public Map<URI, String> snapshotOpenDocuments() {
        return new LinkedHashMap<>(openDocuments);
    }

    @Override
    public long revision() {
        return revision.get();
    }

    public static URI normalize(URI uri) {
        if (uri != null && "file".equalsIgnoreCase(uri.getScheme())) {
            return Path.of(uri).toAbsolutePath().normalize().toUri();
        }
        return uri;
    }

    private static String readDisk(URI uri) {
        if (uri == null || !"file".equalsIgnoreCase(uri.getScheme())) {
            return null;
        }
        try {
            return Files.readString(Path.of(uri), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static int positionToOffset(String text, Position pos) {
        if (pos == null || pos.getLine() < 0 || pos.getCharacter() < 0) {
            return -1;
        }
        int line = 0;
        int i = 0;
        int len = text.length();
        while (line < pos.getLine() && i < len) {
            if (text.charAt(i++) == '\n') {
                line++;
            }
        }
        if (line != pos.getLine()) {
            return -1;
        }
        int lineEnd = i;
        while (lineEnd < len) {
            char c = text.charAt(lineEnd);
            if (c == '\n' || c == '\r') {
                break;
            }
            lineEnd++;
        }
        return Math.min(lineEnd, i + pos.getCharacter());
    }
}
