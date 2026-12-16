package dev.kblang.semantic;

import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionContext;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PrepareRenameDefaultBehavior;
import org.eclipse.lsp4j.PrepareRenameParams;
import org.eclipse.lsp4j.PrepareRenameResult;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.RenameParams;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureHelpParams;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentEdit;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import org.eclipse.lsp4j.services.TextDocumentService;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reusable VS Code LSP client simulator for Layer-1 interaction contract tests.
 * <p>
 * Mirrors real VS Code editor semantics rather than asserting raw server payloads:
 * <ul>
 *   <li>Maintains client-side text buffers and sends incremental {@code didChange} events with {@link Range}.</li>
 *   <li>Applies VS Code's local completion filtering ({@code filterText} fallback to {@code label}, subsequence matching)
 *       and {@code sortText} ordering, including stale-list survival on subsequent keystrokes.</li>
 *   <li>Applies {@code textEdit}, {@code insertText} snippet expansion, and {@code additionalTextEdits} (auto-import)
 *       and synchronizes the resulting buffer back to the server.</li>
 *   <li>Applies {@link WorkspaceEdit} (Quick Fix, Rename) back into client/server state.</li>
 * </ul>
 */
public final class VsCodeEditorHarness {

    private static final long TIMEOUT_SEC = 15;
    private static final Pattern SNIPPET_PLACEHOLDER = Pattern.compile("\\$\\{\\d+:([^}]*)\\}|\\$\\d+");

    private final TextDocumentService service;
    private final Map<URI, String> buffers = new HashMap<>();
    private final Map<URI, Integer> versions = new HashMap<>();

    public VsCodeEditorHarness(TextDocumentService service) {
        this.service = service;
    }

    public record MarkedDocument(String text, Position cursor) {
        public static MarkedDocument parse(String marked) {
            int idx = marked.indexOf("$0");
            assertTrue(idx >= 0, "Expected $0 cursor marker");
            String before = marked.substring(0, idx);
            String clean = before + marked.substring(idx + 2);
            return new MarkedDocument(clean, offsetToPosition(clean, idx));
        }
    }

    public record TypingStepResult(
            String typedSoFar,
            Position cursor,
            CompletionList rawResponse,
            List<CompletionItem> vscodeVisibleItems
    ) {
    }

    public void open(URI uri, String languageId, String initialText) {
        URI norm = normalize(uri);
        buffers.put(norm, initialText);
        versions.put(norm, 1);
        service.didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(norm.toString(), languageId, 1, initialText)
        ));
    }

    public String getText(URI uri) {
        return buffers.get(normalize(uri));
    }

    public void replaceAll(URI uri, String newText) {
        URI norm = normalize(uri);
        int nextVer = versions.getOrDefault(norm, 0) + 1;
        buffers.put(norm, newText);
        versions.put(norm, nextVer);
        service.didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(norm.toString(), nextVer),
                List.of(new TextDocumentContentChangeEvent(newText))
        ));
    }

    /**
     * Applies a real LSP incremental edit with a {@link Range} and sends {@code textDocument/didChange}.
     */
    public Position applyIncrementalEdit(URI uri, Range range, String insertedText) {
        URI norm = normalize(uri);
        String current = buffers.getOrDefault(norm, "");
        int startOff = positionToOffset(current, range.getStart());
        int endOff = positionToOffset(current, range.getEnd());
        String updated = current.substring(0, startOff) + insertedText + current.substring(endOff);
        int nextVer = versions.getOrDefault(norm, 0) + 1;
        buffers.put(norm, updated);
        versions.put(norm, nextVer);
        service.didChange(new DidChangeTextDocumentParams(
                new VersionedTextDocumentIdentifier(norm.toString(), nextVer),
                List.of(new TextDocumentContentChangeEvent(range, insertedText))
        ));
        return offsetToPosition(updated, startOff + insertedText.length());
    }

    public Position insertAt(URI uri, Position pos, String text) {
        return applyIncrementalEdit(uri, new Range(pos, pos), text);
    }

    public CompletionList complete(URI uri, Position pos) throws Exception {
        Either<List<CompletionItem>, CompletionList> res = completeAsync(uri, pos)
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        return res.isRight() ? res.getRight() : new CompletionList(false, res.getLeft());
    }

    public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completeAsync(URI uri, Position pos) {
        URI norm = normalize(uri);
        return service.completion(new CompletionParams(new TextDocumentIdentifier(norm.toString()), pos));
    }

    /**
     * Types {@code textToType} character-by-character using incremental {@code didChange}.
     * When {@code fireConcurrently} is true, launches each completion request without waiting for the previous one,
     * mimicking rapid real-world typing in VS Code.
     */
    public List<TypingStepResult> typeAndComplete(
            URI uri,
            Position startPos,
            String textToType,
            boolean fireConcurrently
    ) throws Exception {
        URI norm = normalize(uri);
        Position cursor = startPos;
        List<String> prefixes = new ArrayList<>();
        List<Position> positions = new ArrayList<>();
        List<CompletableFuture<Either<List<CompletionItem>, CompletionList>>> futures = new ArrayList<>();
        StringBuilder typed = new StringBuilder();

        for (int i = 0; i < textToType.length(); i++) {
            String ch = String.valueOf(textToType.charAt(i));
            cursor = insertAt(norm, cursor, ch);
            typed.append(ch);
            String prefix = extractTrailingIdentifier(getText(norm), cursor);
            prefixes.add(prefix);
            positions.add(cursor);
            CompletableFuture<Either<List<CompletionItem>, CompletionList>> fut = completeAsync(norm, cursor);
            futures.add(fut);
            if (!fireConcurrently) {
                fut.get(TIMEOUT_SEC, TimeUnit.SECONDS);
            }
        }

        List<TypingStepResult> results = new ArrayList<>(futures.size());
        for (int i = 0; i < futures.size(); i++) {
            Either<List<CompletionItem>, CompletionList> res = futures.get(i).get(TIMEOUT_SEC, TimeUnit.SECONDS);
            CompletionList list = res.isRight() ? res.getRight() : new CompletionList(false, res.getLeft());
            List<CompletionItem> visible = filterAndSortLikeVsCode(list.getItems(), prefixes.get(i));
            results.add(new TypingStepResult(prefixes.get(i), positions.get(i), list, visible));
        }
        return results;
    }

    /**
     * Mirrors VS Code's client-side completion filtering and sorting:
     * <ul>
     *   <li>Uses {@code filterText} when present, otherwise {@code label}.</li>
     *   <li>Requires {@code typedPrefix} to match {@code filterText} as a case-insensitive subsequence.</li>
     *   <li>Orders surviving items by {@code sortText} (fallback {@code label}).</li>
     * </ul>
     */
    public static List<CompletionItem> filterAndSortLikeVsCode(List<CompletionItem> items, String typedPrefix) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        String query = typedPrefix == null ? "" : typedPrefix.toLowerCase(Locale.ROOT);
        List<CompletionItem> matched = new ArrayList<>();
        for (CompletionItem item : items) {
            String filterText = item.getFilterText() != null ? item.getFilterText() : item.getLabel();
            if (filterText == null) {
                continue;
            }
            if (query.isEmpty() || isCaseInsensitiveSubsequence(filterText.toLowerCase(Locale.ROOT), query)) {
                matched.add(item);
            }
        }
        matched.sort(Comparator
                .comparingInt((CompletionItem item) -> vsCodeMatchRank(item, query))
                .thenComparing(item -> {
                    String sort = item.getSortText();
                    return sort != null ? sort : (item.getLabel() != null ? item.getLabel() : "");
                }));
        return matched;
    }

    /**
     * Approximates VS Code's suggest widget primary match tiering before {@code sortText} tie-breaking:
     * exact {@code filterText} match (0) &gt; prefix match (1) &gt; substring match (2) &gt; subsequence match (3).
     */
    private static int vsCodeMatchRank(CompletionItem item, String lowerQuery) {
        if (lowerQuery == null || lowerQuery.isEmpty()) {
            return 0;
        }
        String raw = item.getFilterText() != null ? item.getFilterText() : item.getLabel();
        String lower = raw != null ? raw.toLowerCase(Locale.ROOT) : "";
        if (lower.equals(lowerQuery)) {
            return 0;
        }
        if (lower.startsWith(lowerQuery)) {
            return 1;
        }
        if (lower.contains(lowerQuery)) {
            return 2;
        }
        return 3;
    }

    /**
     * Applies a chosen {@link CompletionItem} (primary {@code textEdit} or default word replacement +
     * {@code additionalTextEdits}) to the client buffer and sends {@code didChange} to the server.
     */
    public String applyCompletion(URI uri, Position cursorPos, CompletionItem item) {
        URI norm = normalize(uri);
        String current = buffers.getOrDefault(norm, "");
        List<TextEdit> edits = new ArrayList<>();

        if (item.getTextEdit() != null) {
            TextEdit primary = item.getTextEdit().isLeft()
                    ? item.getTextEdit().getLeft()
                    : new TextEdit(item.getTextEdit().getRight().getReplace(), item.getTextEdit().getRight().getNewText());
            edits.add(new TextEdit(primary.getRange(), expandSnippet(primary.getNewText(), item.getInsertTextFormat())));
        } else {
            Range defaultRange = computeDefaultWordReplaceRange(current, cursorPos);
            String rawInsert = item.getInsertText() != null ? item.getInsertText() : item.getLabel();
            edits.add(new TextEdit(defaultRange, expandSnippet(rawInsert, item.getInsertTextFormat())));
        }

        if (item.getAdditionalTextEdits() != null) {
            edits.addAll(item.getAdditionalTextEdits());
        }

        String updated = applyTextEditsDescending(current, edits);
        replaceAll(norm, updated);
        return updated;
    }

    public void applyWorkspaceEdit(WorkspaceEdit workspaceEdit) {
        if (workspaceEdit == null) {
            return;
        }
        if (workspaceEdit.getChanges() != null) {
            for (Map.Entry<String, List<TextEdit>> entry : workspaceEdit.getChanges().entrySet()) {
                URI uri = normalize(URI.create(entry.getKey()));
                String current = buffers.getOrDefault(uri, "");
                String updated = applyTextEditsDescending(current, entry.getValue());
                replaceAll(uri, updated);
            }
        }
        if (workspaceEdit.getDocumentChanges() != null) {
            for (var change : workspaceEdit.getDocumentChanges()) {
                if (change.isLeft()) {
                    TextDocumentEdit tde = change.getLeft();
                    URI uri = normalize(URI.create(tde.getTextDocument().getUri()));
                    String current = buffers.getOrDefault(uri, "");
                    String updated = applyTextEditsDescending(current, tde.getEdits());
                    replaceAll(uri, updated);
                }
            }
        }
    }

    public Hover hover(URI uri, Position pos) throws Exception {
        return service.hover(new HoverParams(new TextDocumentIdentifier(normalize(uri).toString()), pos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
    }

    public List<? extends LocationLink> definitionLinks(URI uri, Position pos) throws Exception {
        Either<List<? extends Location>, List<? extends LocationLink>> res = service.definition(
                new DefinitionParams(new TextDocumentIdentifier(normalize(uri).toString()), pos)
        ).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        if (res.isRight()) {
            return res.getRight();
        }
        List<LocationLink> converted = new ArrayList<>();
        for (Location loc : res.getLeft()) {
            converted.add(new LocationLink(loc.getUri(), loc.getRange(), loc.getRange()));
        }
        return converted;
    }

    public SignatureHelp signatureHelp(URI uri, Position pos) throws Exception {
        return service.signatureHelp(new SignatureHelpParams(new TextDocumentIdentifier(normalize(uri).toString()), pos))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
    }

    public List<Either<Command, CodeAction>> codeActions(URI uri, Range range, List<Diagnostic> diagnostics) throws Exception {
        return service.codeAction(new CodeActionParams(
                new TextDocumentIdentifier(normalize(uri).toString()),
                range,
                new CodeActionContext(diagnostics)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
    }

    public Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior> prepareRename(URI uri, Position pos) throws Exception {
        return service.prepareRename(new PrepareRenameParams(
                new TextDocumentIdentifier(normalize(uri).toString()), pos
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
    }

    public WorkspaceEdit rename(URI uri, Position pos, String newName) throws Exception {
        return service.rename(new RenameParams(
                new TextDocumentIdentifier(normalize(uri).toString()), pos, newName
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
    }

    public static String expandSnippet(String text, InsertTextFormat format) {
        if (text == null) {
            return "";
        }
        if (format != InsertTextFormat.Snippet) {
            return text;
        }
        Matcher m = SNIPPET_PLACEHOLDER.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String defaultText = m.group(1);
            m.appendReplacement(sb, Matcher.quoteReplacement(defaultText != null ? defaultText : ""));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    public static String applyTextEditsDescending(String text, List<TextEdit> edits) {
        record IndexedEdit(int start, int end, String replacement) {
        }
        List<IndexedEdit> indexed = new ArrayList<>(edits.size());
        for (TextEdit edit : edits) {
            int s = positionToOffset(text, edit.getRange().getStart());
            int e = positionToOffset(text, edit.getRange().getEnd());
            indexed.add(new IndexedEdit(s, e, edit.getNewText() != null ? edit.getNewText() : ""));
        }
        indexed.sort(Comparator.comparingInt(IndexedEdit::start).reversed()
                .thenComparing(Comparator.comparingInt(IndexedEdit::end).reversed()));
        String cur = text;
        for (IndexedEdit ie : indexed) {
            cur = cur.substring(0, ie.start()) + ie.replacement() + cur.substring(ie.end());
        }
        return cur;
    }

    public static int positionToOffset(String text, Position pos) {
        int line = 0;
        int idx = 0;
        int len = text.length();
        while (line < pos.getLine() && idx < len) {
            if (text.charAt(idx++) == '\n') {
                line++;
            }
        }
        int lineEnd = idx;
        while (lineEnd < len) {
            char c = text.charAt(lineEnd);
            if (c == '\n' || c == '\r') {
                break;
            }
            lineEnd++;
        }
        return Math.min(lineEnd, idx + pos.getCharacter());
    }

    public static Position offsetToPosition(String text, int offset) {
        int clamped = Math.max(0, Math.min(offset, text.length()));
        int line = 0;
        int lastNewline = -1;
        for (int i = 0; i < clamped; i++) {
            if (text.charAt(i) == '\n') {
                line++;
                lastNewline = i;
            }
        }
        return new Position(line, clamped - lastNewline - 1);
    }

    private static Range computeDefaultWordReplaceRange(String text, Position cursorPos) {
        int offset = positionToOffset(text, cursorPos);
        int start = offset;
        while (start > 0 && Character.isJavaIdentifierPart(text.charAt(start - 1))) {
            start--;
        }
        return new Range(offsetToPosition(text, start), cursorPos);
    }

    private static String extractTrailingIdentifier(String text, Position cursorPos) {
        int offset = positionToOffset(text, cursorPos);
        int start = offset;
        while (start > 0 && Character.isJavaIdentifierPart(text.charAt(start - 1))) {
            start--;
        }
        return text.substring(start, offset);
    }

    private static boolean isCaseInsensitiveSubsequence(String candidateLower, String queryLower) {
        int qi = 0;
        int qLen = queryLower.length();
        for (int ci = 0; ci < candidateLower.length() && qi < qLen; ci++) {
            if (candidateLower.charAt(ci) == queryLower.charAt(qi)) {
                qi++;
            }
        }
        return qi == qLen;
    }

    private static URI normalize(URI uri) {
        return uri.normalize();
    }
}
