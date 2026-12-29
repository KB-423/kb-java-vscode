package dev.kblang.semantic;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.RenameFilesParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.WorkspaceService;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public class KbJavaWorkspaceService implements WorkspaceService {
    private final JavaCompilerEngine compilerEngine;
    private final KbJavaTextDocumentService textDocumentService;

    public KbJavaWorkspaceService(
            JavaCompilerEngine compilerEngine,
            KbJavaTextDocumentService textDocumentService
    ) {
        this.compilerEngine = compilerEngine;
        this.textDocumentService = textDocumentService;
    }

    @Override
    public CompletableFuture<Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>>> symbol(
            WorkspaceSymbolParams params
    ) {
        return CompletableFuture.supplyAsync(() -> {
            String query = params != null ? params.getQuery() : "";
            return Either.forLeft(compilerEngine.workspaceSymbols(query));
        });
    }

    @Override
    public void didChangeConfiguration(DidChangeConfigurationParams params) {
        if (params == null || params.getSettings() == null) {
            return;
        }
        Map<String, Object> formatMap = extractFormatConfig(params.getSettings());
        if (formatMap != null && !formatMap.isEmpty()) {
            JavaCodeFormatter.updateFromConfigurationMap(formatMap);
        }
        String javaHome = extractJavaHomeConfig(params.getSettings());
        boolean shouldRecheck = javaHome != null && compilerEngine.setConfiguredJavaHome(javaHome);
        List<String> referencedLibraries = extractReferencedLibrariesConfig(params.getSettings());
        if (referencedLibraries != null && compilerEngine.setReferencedLibraries(referencedLibraries)) {
            shouldRecheck = true;
        }
        String paramNamesMode = extractInlayHintsParameterNames(params.getSettings());
        if (paramNamesMode != null && compilerEngine.setInlayHintsParameterNames(paramNamesMode)) {
            shouldRecheck = true;
        }
        if (shouldRecheck) {
            textDocumentService.recheckOpenDocuments();
        }
    }

    private static List<String> extractReferencedLibrariesConfig(Object settings) {
        if (settings instanceof JsonObject root) {
            JsonObject cur = root;
            if (cur.has("kb") && cur.get("kb").isJsonObject()) cur = cur.getAsJsonObject("kb");
            if (cur.has("java") && cur.get("java").isJsonObject()) cur = cur.getAsJsonObject("java");
            if (cur.has("referencedLibraries") && cur.get("referencedLibraries").isJsonArray()) {
                java.util.ArrayList<String> libs = new java.util.ArrayList<>();
                for (JsonElement el : cur.getAsJsonArray("referencedLibraries")) {
                    if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
                        libs.add(el.getAsString());
                    }
                }
                return libs;
            }
        } else if (settings instanceof Map<?, ?> map) {
            Object cur = map;
            if (cur instanceof Map<?, ?> m && m.get("kb") instanceof Map<?, ?> kb) cur = kb;
            if (cur instanceof Map<?, ?> m && m.get("java") instanceof Map<?, ?> java) cur = java;
            if (cur instanceof Map<?, ?> m && m.get("referencedLibraries") instanceof List<?> rawList) {
                java.util.ArrayList<String> libs = new java.util.ArrayList<>();
                for (Object item : rawList) {
                    if (item instanceof String s) {
                        libs.add(s);
                    }
                }
                return libs;
            }
        }
        return null;
    }

    private static String extractInlayHintsParameterNames(Object settings) {
        if (settings instanceof JsonObject root) {
            JsonObject cur = root;
            if (cur.has("kb") && cur.get("kb").isJsonObject()) cur = cur.getAsJsonObject("kb");
            if (cur.has("java") && cur.get("java").isJsonObject()) cur = cur.getAsJsonObject("java");
            if (cur.has("inlayHints") && cur.get("inlayHints").isJsonObject()) {
                JsonObject hints = cur.getAsJsonObject("inlayHints");
                if (hints.has("parameterNames") && hints.get("parameterNames").isJsonPrimitive()) {
                    return hints.get("parameterNames").getAsString();
                }
            }
        } else if (settings instanceof Map<?, ?> map) {
            Object cur = map;
            if (cur instanceof Map<?, ?> m && m.get("kb") instanceof Map<?, ?> kb) cur = kb;
            if (cur instanceof Map<?, ?> m && m.get("java") instanceof Map<?, ?> java) cur = java;
            if (cur instanceof Map<?, ?> m && m.get("inlayHints") instanceof Map<?, ?> hints
                    && hints.get("parameterNames") instanceof String s) {
                return s;
            }
        }
        return null;
    }

    private static String extractJavaHomeConfig(Object settings) {
        if (settings instanceof JsonObject root) {
            JsonObject cur = root;
            if (cur.has("kb") && cur.get("kb").isJsonObject()) cur = cur.getAsJsonObject("kb");
            if (cur.has("java") && cur.get("java").isJsonObject()) cur = cur.getAsJsonObject("java");
            if (cur.has("javaHome") && cur.get("javaHome").isJsonPrimitive()) {
                return cur.get("javaHome").getAsString();
            }
        } else if (settings instanceof Map<?, ?> map) {
            Object cur = map;
            if (cur instanceof Map<?, ?> m && m.get("kb") instanceof Map<?, ?> kb) cur = kb;
            if (cur instanceof Map<?, ?> m && m.get("java") instanceof Map<?, ?> java) cur = java;
            if (cur instanceof Map<?, ?> m && m.get("javaHome") instanceof String s) {
                return s;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractFormatConfig(Object settings) {
        if (settings instanceof JsonObject root) {
            JsonObject formatObj = unwrapJsonFormat(root);
            if (formatObj == null) return null;
            Map<String, Object> map = new HashMap<>();
            for (Map.Entry<String, JsonElement> e : formatObj.entrySet()) {
                JsonElement v = e.getValue();
                if (v != null && v.isJsonPrimitive()) {
                    var prim = v.getAsJsonPrimitive();
                    if (prim.isBoolean()) map.put(e.getKey(), prim.getAsBoolean());
                    else if (prim.isNumber()) map.put(e.getKey(), prim.getAsInt());
                    else if (prim.isString()) map.put(e.getKey(), prim.getAsString());
                }
            }
            return map;
        }
        if (settings instanceof Map<?, ?> map) {
            Object cur = map;
            if (cur instanceof Map<?, ?> m && m.get("kb") instanceof Map<?, ?> kb) cur = kb;
            if (cur instanceof Map<?, ?> m && m.get("java") instanceof Map<?, ?> java) cur = java;
            if (cur instanceof Map<?, ?> m && m.get("format") instanceof Map<?, ?> fmt) {
                return (Map<String, Object>) fmt;
            }
        }
        return null;
    }

    private static JsonObject unwrapJsonFormat(JsonObject root) {
        JsonObject cur = root;
        if (cur.has("kb") && cur.get("kb").isJsonObject()) cur = cur.getAsJsonObject("kb");
        if (cur.has("java") && cur.get("java").isJsonObject()) cur = cur.getAsJsonObject("java");
        if (cur.has("format") && cur.get("format").isJsonObject()) return cur.getAsJsonObject("format");
        return cur.has("style") ? cur : null;
    }

    @Override
    public CompletableFuture<WorkspaceEdit> willRenameFiles(RenameFilesParams params) {
        return CompletableFuture.supplyAsync(() -> JavaMoveRefactor.computeWillRenameEdits(compilerEngine, params));
    }

    @Override
    public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
        if (params != null && params.getChanges() != null && !params.getChanges().isEmpty()) {
            for (org.eclipse.lsp4j.FileEvent change : params.getChanges()) {
                if (change != null && change.getType() == org.eclipse.lsp4j.FileChangeType.Deleted) {
                    textDocumentService.handleFileDeleted(change.getUri());
                }
            }
            compilerEngine.invalidateSessionCache();
            compilerEngine.getGlobalClassIndex().reindexWorkspaceAsync(compilerEngine.getWorkspaceIndex());
            textDocumentService.recheckOpenDocuments();
        }
    }
}
