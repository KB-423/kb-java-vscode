package dev.kblang.jvm;

import dev.kblang.api.WorkspaceContext;
import dev.kblang.api.plugin.CrossLanguageBridge;
import dev.kblang.api.plugin.DiskBackedSharedJarIndex;
import dev.kblang.api.plugin.HostServices;
import dev.kblang.api.plugin.LanguagePlugin;
import dev.kblang.api.plugin.SharedDocumentStore;
import dev.kblang.api.plugin.SharedDecompiler;
import dev.kblang.api.plugin.SharedJarIndex;
import dev.kblang.api.plugin.VineflowerSharedDecompiler;
import dev.kblang.api.plugin.VirtualJavaStub;
import dev.kblang.api.rpc.RegisterLanguagePluginParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageClientAware;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Manages built-in Java &amp; Kotlin language modules (with lazy in-process initialization),
 * workspace replay, and {@link CrossLanguageBridge} coordination in {@code kb-jvm-server}.
 */
public final class PluginRegistry implements HostServices, CrossLanguageBridge {

    private static final class RegisteredPlugin {
        final String id;
        final Path pluginDir;
        final String mainClass;
        final Set<String> languages;
        final Set<String> extensions;
        final Set<String> uriSchemes;
        final Supplier<LanguagePlugin> factory;
        volatile PluginClassLoader classLoader;
        volatile LanguagePlugin instance;

        RegisteredPlugin(
                String id,
                Path pluginDir,
                String mainClass,
                Set<String> languages,
                Set<String> extensions,
                Set<String> uriSchemes,
                Supplier<LanguagePlugin> factory,
                LanguagePlugin preloaded
        ) {
            this.id = id;
            this.pluginDir = pluginDir;
            this.mainClass = mainClass;
            this.languages = languages;
            this.extensions = extensions;
            this.uriSchemes = uriSchemes;
            this.factory = factory;
            this.instance = preloaded;
        }
    }

    private final InMemoryDocumentStore documentStore;
    private final DiskBackedSharedJarIndex sharedJarIndex;
    private final VineflowerSharedDecompiler sharedDecompiler;
    private final Map<String, WorkspaceContext> workspaces = new ConcurrentHashMap<>();
    private final Map<String, RegisteredPlugin> plugins = new ConcurrentHashMap<>();
    private final Map<String, ExecutorService> executors = new ConcurrentHashMap<>();
    private volatile LanguageClient client;
    private volatile boolean syncInProgress = false;
    private volatile InitializeParams lastInitializeParams;

    public PluginRegistry(InMemoryDocumentStore documentStore) {
        this(documentStore, DiskBackedSharedJarIndex.defaultInstance(), VineflowerSharedDecompiler.defaultInstance());
    }

    public PluginRegistry(InMemoryDocumentStore documentStore, DiskBackedSharedJarIndex sharedJarIndex) {
        this(documentStore, sharedJarIndex, VineflowerSharedDecompiler.defaultInstance());
    }

    public PluginRegistry(
            InMemoryDocumentStore documentStore,
            DiskBackedSharedJarIndex sharedJarIndex,
            VineflowerSharedDecompiler sharedDecompiler
    ) {
        this.documentStore = documentStore;
        this.sharedJarIndex = sharedJarIndex != null ? sharedJarIndex : DiskBackedSharedJarIndex.defaultInstance();
        this.sharedDecompiler = sharedDecompiler != null ? sharedDecompiler : VineflowerSharedDecompiler.defaultInstance();
    }

    public void setClient(LanguageClient client) {
        this.client = client;
        for (RegisteredPlugin rp : plugins.values()) {
            LanguagePlugin inst = rp.instance;
            if (inst != null && inst.languageServer() instanceof LanguageClientAware aware) {
                aware.connect(client);
            }
        }
    }

    public void setInitializeParams(InitializeParams params) {
        this.lastInitializeParams = params;
    }

    public void registerInProcess(LanguagePlugin plugin) {
        RegisteredPlugin rp = new RegisteredPlugin(
                plugin.id(),
                null,
                plugin.getClass().getName(),
                new LinkedHashSet<>(plugin.supportedLanguageIds()),
                new LinkedHashSet<>(plugin.supportedExtensions()),
                new LinkedHashSet<>(plugin.supportedUriSchemes()),
                null,
                plugin
        );
        RegisteredPlugin previous = plugins.put(plugin.id(), rp);
        closePreviousPlugin(previous);
        initializeLoadedPlugin(plugin);
    }

    private void closePreviousPlugin(RegisteredPlugin previous) {
        if (previous == null) {
            return;
        }
        LanguagePlugin inst = previous.instance;
        if (inst != null) {
            try {
                java.util.concurrent.CompletableFuture<Object> sf = inst.languageServer().shutdown();
                if (sf != null) {
                    sf.get(2, java.util.concurrent.TimeUnit.SECONDS);
                }
            } catch (Exception ignored) {
            }
            try {
                inst.close();
            } catch (Exception ignored) {
            }
        }
        if (previous.classLoader != null) {
            try {
                previous.classLoader.close();
            } catch (IOException ignored) {
            }
        }
    }

    public void registerBuiltin(
            String id,
            Set<String> languages,
            Set<String> extensions,
            Set<String> uriSchemes,
            Supplier<LanguagePlugin> factory,
            boolean lazy
    ) {
        Set<String> langs = new LinkedHashSet<>();
        for (String l : languages) {
            if (l != null && !l.isBlank()) langs.add(l.toLowerCase(Locale.ROOT));
        }
        Set<String> exts = new LinkedHashSet<>();
        for (String e : extensions) {
            if (e != null && !e.isBlank()) exts.add(e.toLowerCase(Locale.ROOT));
        }
        Set<String> schemes = new LinkedHashSet<>();
        for (String s : uriSchemes) {
            if (s != null && !s.isBlank()) schemes.add(s.toLowerCase(Locale.ROOT));
        }
        RegisteredPlugin rp = new RegisteredPlugin(id, null, null, langs, exts, schemes, factory, null);
        RegisteredPlugin previous = plugins.put(id, rp);
        closePreviousPlugin(previous);
        if (!lazy) {
            ensureLoaded(rp);
        }
    }

    public void register(RegisterLanguagePluginParams params) {
        if (params == null || params.getPluginId() == null || params.getPluginId().isBlank()) {
            throw new IllegalArgumentException("pluginId is required");
        }
        Path dir = params.getPluginDir() != null && !params.getPluginDir().isBlank()
                ? Path.of(params.getPluginDir()).toAbsolutePath().normalize()
                : null;
        Set<String> langs = new LinkedHashSet<>();
        for (String l : params.getLanguages()) {
            if (l != null && !l.isBlank()) langs.add(l.toLowerCase(Locale.ROOT));
        }
        Set<String> exts = new LinkedHashSet<>();
        for (String e : params.getExtensions()) {
            if (e != null && !e.isBlank()) exts.add(e.toLowerCase(Locale.ROOT));
        }
        Set<String> schemes = new LinkedHashSet<>();
        for (String s : params.getUriSchemes()) {
            if (s != null && !s.isBlank()) schemes.add(s.toLowerCase(Locale.ROOT));
        }
        RegisteredPlugin rp = new RegisteredPlugin(
                params.getPluginId(), dir, params.getMainClass(), langs, exts, schemes, null, null
        );
        RegisteredPlugin previous = plugins.put(rp.id, rp);
        closePreviousPlugin(previous);
        System.err.println("[kb-jvm-server] Registered plugin '" + rp.id + "' (lazy=" + params.isLazy()
                + ", langs=" + langs + ", exts=" + exts + ")");
        if (!params.isLazy()) {
            ensureLoaded(rp);
        }
    }

    public boolean isPluginLoaded(String pluginId) {
        RegisteredPlugin rp = plugins.get(pluginId);
        return rp != null && rp.instance != null;
    }

    public Optional<LanguagePlugin> resolveById(String pluginId) {
        if (pluginId == null || pluginId.isBlank()) {
            return Optional.empty();
        }
        RegisteredPlugin rp = plugins.get(pluginId);
        return rp != null ? Optional.ofNullable(ensureLoaded(rp)) : Optional.empty();
    }

    public Optional<LanguagePlugin> resolveForUri(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            return Optional.empty();
        }
        String lower = rawUri.toLowerCase(Locale.ROOT);
        int colon = lower.indexOf(':');
        String scheme = colon > 0 ? lower.substring(0, colon) : "";
        if (!"file".equals(scheme) && !scheme.isEmpty()) {
            for (RegisteredPlugin rp : plugins.values()) {
                if (rp.uriSchemes.contains(scheme)) {
                    return Optional.ofNullable(ensureLoaded(rp));
                }
            }
        }
        try {
            Optional<String> langId = documentStore.getLanguageId(URI.create(rawUri));
            if (langId.isPresent()) {
                Optional<LanguagePlugin> byLang = resolveForLanguageId(langId.get());
                if (byLang.isPresent()) {
                    return byLang;
                }
            }
        } catch (IllegalArgumentException ignored) {
        }
        for (RegisteredPlugin rp : plugins.values()) {
            for (String ext : rp.extensions) {
                if (lower.endsWith(ext)) {
                    return Optional.ofNullable(ensureLoaded(rp));
                }
            }
        }
        return Optional.empty();
    }

    public Optional<LanguagePlugin> resolveForLanguageId(String languageId) {
        if (languageId == null || languageId.isBlank()) {
            return Optional.empty();
        }
        String lower = languageId.toLowerCase(Locale.ROOT);
        for (RegisteredPlugin rp : plugins.values()) {
            if (rp.languages.contains(lower)) {
                return Optional.ofNullable(ensureLoaded(rp));
            }
        }
        return Optional.empty();
    }

    public List<LanguagePlugin> loadedPlugins() {
        List<LanguagePlugin> out = new ArrayList<>();
        for (RegisteredPlugin rp : plugins.values()) {
            if (rp.instance != null) {
                out.add(rp.instance);
            }
        }
        return out;
    }

    public void updateWorkspace(WorkspaceContext context) {
        if (context == null || context.getWorkspaceId() == null) {
            return;
        }
        syncInProgress = false;
        workspaces.put(context.getWorkspaceId(), context);
        for (LanguagePlugin plugin : loadedPlugins()) {
            try {
                plugin.onWorkspaceUpdated(context);
            } catch (Exception e) {
                System.err.println("[kb-jvm-server] updateWorkspace failed for " + plugin.id() + ": " + e.getMessage());
            }
        }
    }

    public void removeWorkspace(String workspaceId) {
        if (workspaceId == null) {
            return;
        }
        workspaces.remove(workspaceId);
        for (LanguagePlugin plugin : loadedPlugins()) {
            try {
                plugin.onWorkspaceRemoved(workspaceId);
            } catch (Exception e) {
                System.err.println("[kb-jvm-server] removeWorkspace failed for " + plugin.id() + ": " + e.getMessage());
            }
        }
    }

    public void setSyncStatus(boolean syncing) {
        this.syncInProgress = syncing;
        for (LanguagePlugin plugin : loadedPlugins()) {
            try {
                plugin.onSyncStatusChanged(syncing);
            } catch (Exception e) {
                System.err.println("[kb-jvm-server] syncStatus failed for " + plugin.id() + ": " + e.getMessage());
            }
        }
    }

    public void recheckWorkspace() {
        for (LanguagePlugin plugin : loadedPlugins()) {
            try {
                plugin.onRecheckWorkspace();
            } catch (Exception e) {
                System.err.println("[kb-jvm-server] recheckWorkspace failed for " + plugin.id() + ": " + e.getMessage());
            }
        }
    }

    public void shutdownAll() {
        for (RegisteredPlugin rp : plugins.values()) {
            LanguagePlugin inst = rp.instance;
            if (inst != null) {
                try {
                    java.util.concurrent.CompletableFuture<Object> shutdownFuture = inst.languageServer().shutdown();
                    if (shutdownFuture != null) {
                        shutdownFuture.get(2, java.util.concurrent.TimeUnit.SECONDS);
                    }
                } catch (Exception e) {
                    System.err.println("[kb-jvm-server] shutdown error for " + rp.id + ": " + e.getMessage());
                }
                try {
                    inst.close();
                } catch (Exception e) {
                    System.err.println("[kb-jvm-server] close error for " + rp.id + ": " + e.getMessage());
                }
            }
            if (rp.classLoader != null) {
                try {
                    rp.classLoader.close();
                } catch (IOException ignored) {
                }
            }
        }
        for (ExecutorService exec : executors.values()) {
            exec.shutdownNow();
        }
        executors.clear();
        sharedJarIndex.trimMemory();
    }

    private LanguagePlugin ensureLoaded(RegisteredPlugin rp) {
        LanguagePlugin existing = rp.instance;
        if (existing != null) {
            return existing;
        }
        synchronized (rp) {
            if (rp.instance != null) {
                return rp.instance;
            }
            PluginClassLoader loader = null;
            LanguagePlugin loaded = null;
            try {
                long t0 = System.nanoTime();
                if (rp.factory != null) {
                    loaded = rp.factory.get();
                    initializeLoadedPlugin(loaded);
                    rp.instance = loaded;
                    long ms = (System.nanoTime() - t0) / 1_000_000;
                    System.err.println("[kb-jvm-server] Initialized built-in module '" + rp.id + "' in " + ms + "ms");
                    return loaded;
                }
                URL[] urls = collectJarUrls(rp.pluginDir);
                loader = new PluginClassLoader(
                        "kb-plugin-" + rp.id, urls, PluginRegistry.class.getClassLoader()
                );
                loaded = instantiatePlugin(loader, rp.mainClass);
                initializeLoadedPlugin(loaded);
                rp.classLoader = loader;
                rp.instance = loaded;
                long ms = (System.nanoTime() - t0) / 1_000_000;
                System.err.println("[kb-jvm-server] Loaded plugin '" + rp.id + "' in " + ms + "ms (" + urls.length + " JARs)");
                return loaded;
            } catch (Exception e) {
                System.err.println("[kb-jvm-server] Failed to load plugin '" + rp.id + "': " + e.getMessage());
                e.printStackTrace(System.err);
                if (loaded != null) {
                    try {
                        loaded.close();
                    } catch (Exception ignored) {
                    }
                }
                if (loader != null) {
                    try {
                        loader.close();
                    } catch (IOException ignored) {
                    }
                }
                return null;
            }
        }
    }

    private void initializeLoadedPlugin(LanguagePlugin plugin) {
        plugin.initialize(this);
        if (client != null && plugin.languageServer() instanceof LanguageClientAware aware) {
            aware.connect(client);
        }
        InitializeParams initParams = lastInitializeParams != null ? lastInitializeParams : new InitializeParams();
        plugin.languageServer().initialize(initParams);
        plugin.onSyncStatusChanged(syncInProgress);
        for (WorkspaceContext ws : workspaces.values()) {
            plugin.onWorkspaceUpdated(ws);
        }
        for (Map.Entry<URI, String> entry : documentStore.snapshotOpenDocuments().entrySet()) {
            String uriStr = entry.getKey().toString();
            String lower = uriStr.toLowerCase(Locale.ROOT);
            Optional<String> storedLangId = documentStore.getLanguageId(entry.getKey());
            boolean matchesLang = storedLangId.isPresent()
                    && plugin.supportedLanguageIds().stream().anyMatch(id -> id.equalsIgnoreCase(storedLangId.get()));
            boolean matchesExt = plugin.supportedExtensions().stream().anyMatch(lower::endsWith);
            if (matchesLang || matchesExt) {
                String langId = storedLangId
                        .orElseGet(() -> plugin.supportedLanguageIds().stream().findFirst().orElse(""));
                plugin.languageServer().getTextDocumentService().didOpen(
                        new DidOpenTextDocumentParams(new TextDocumentItem(uriStr, langId, 1, entry.getValue()))
                );
            }
        }
    }

    private static URL[] collectJarUrls(Path pluginDir) throws IOException {
        if (pluginDir == null || !Files.isDirectory(pluginDir)) {
            throw new IOException("Plugin directory not found: " + pluginDir);
        }
        Path libDir = Files.isDirectory(pluginDir.resolve("lib")) ? pluginDir.resolve("lib") : pluginDir;
        try (Stream<Path> stream = Files.list(libDir)) {
            List<URL> urls = new ArrayList<>();
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .forEach(p -> {
                        try {
                            urls.add(p.toUri().toURL());
                        } catch (Exception ignored) {
                        }
                    });
            return urls.toArray(URL[]::new);
        }
    }

    private static LanguagePlugin instantiatePlugin(ClassLoader loader, String explicitClass) throws Exception {
        if (explicitClass != null && !explicitClass.isBlank()) {
            Class<?> clazz = Class.forName(explicitClass, true, loader);
            return (LanguagePlugin) clazz.getDeclaredConstructor().newInstance();
        }
        ServiceLoader<LanguagePlugin> sl = ServiceLoader.load(LanguagePlugin.class, loader);
        return sl.findFirst().orElseThrow(
                () -> new IllegalStateException("No LanguagePlugin provider found via ServiceLoader")
        );
    }

    @Override
    public SharedDocumentStore documents() {
        return documentStore;
    }

    @Override
    public SharedJarIndex jarIndex() {
        return sharedJarIndex;
    }

    @Override
    public SharedDecompiler decompiler() {
        return sharedDecompiler;
    }

    @Override
    public Collection<WorkspaceContext> workspaces() {
        return List.copyOf(workspaces.values());
    }

    @Override
    public CrossLanguageBridge bridge() {
        return this;
    }

    @Override
    public LanguageClient client() {
        return client;
    }

    @Override
    public ExecutorService pluginExecutor(String pluginId) {
        return executors.computeIfAbsent(pluginId, id -> Executors.newFixedThreadPool(
                Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors())),
                r -> {
                    Thread t = new Thread(r, "kb-plugin-" + id + "-worker");
                    t.setDaemon(true);
                    return t;
                }
        ));
    }

    @Override
    public List<VirtualJavaStub> getKotlinJavaStubs(String workspaceId, String moduleName) {
        RegisteredPlugin kotlinPlugin = plugins.get("kotlin");
        if (kotlinPlugin == null) {
            return List.of();
        }
        LanguagePlugin loaded = ensureLoaded(kotlinPlugin);
        return loaded != null ? loaded.provideJavaStubs(workspaceId, moduleName) : List.of();
    }

    @Override
    public void notifyStubsInvalidated(String workspaceId, String moduleName, Set<String> affectedFqns) {
        RegisteredPlugin javaPlugin = plugins.get("java");
        if (javaPlugin != null && javaPlugin.instance != null) {
            WorkspaceContext ws = workspaces.get(workspaceId);
            if (ws != null) {
                javaPlugin.instance.onWorkspaceUpdated(ws);
            }
        }
    }

    public boolean hasMixedLanguageWorkspace() {
        for (WorkspaceContext ws : workspaces.values()) {
            boolean hasJava = false;
            boolean hasKotlin = false;
            if (ws.getModules() != null) {
                for (var mod : ws.getModules()) {
                    if (mod.getLanguages() != null) {
                        for (String lang : mod.getLanguages()) {
                            if ("java".equalsIgnoreCase(lang)) hasJava = true;
                            if ("kotlin".equalsIgnoreCase(lang)) hasKotlin = true;
                        }
                    }
                }
            }
            if (hasJava && hasKotlin) {
                return true;
            }
        }
        return loadedPlugins().size() > 1;
    }

    @Override
    public List<Location> findCrossLanguageReferences(
            String originPluginId,
            String symbolFqn,
            String memberName,
            boolean includeDeclaration
    ) {
        if (symbolFqn == null || symbolFqn.isBlank() || !hasMixedLanguageWorkspace()) {
            return List.of();
        }
        List<Location> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (RegisteredPlugin rp : plugins.values()) {
            if (rp.id.equals(originPluginId)) {
                continue;
            }
            LanguagePlugin target = ensureLoaded(rp);
            if (target == null) {
                continue;
            }
            try {
                for (Location loc : target.findReferencesBySymbol(symbolFqn, memberName, includeDeclaration)) {
                    if (loc != null && loc.getUri() != null && loc.getRange() != null) {
                        String key = locationDedupKey(loc);
                        if (seen.add(key)) {
                            out.add(loc);
                        }
                    }
                }
            } catch (Exception e) {
                System.err.println("[kb-jvm-server] Cross-language references failed for " + rp.id + ": " + e.getMessage());
            }
        }
        return out;
    }

    @Override
    public List<Location> findCrossLanguageImplementations(
            String originPluginId,
            String symbolFqn,
            String memberName
    ) {
        if (symbolFqn == null || symbolFqn.isBlank() || !hasMixedLanguageWorkspace()) {
            return List.of();
        }
        List<Location> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (RegisteredPlugin rp : plugins.values()) {
            if (rp.id.equals(originPluginId)) {
                continue;
            }
            LanguagePlugin target = ensureLoaded(rp);
            if (target == null) {
                continue;
            }
            try {
                for (Location loc : target.findImplementationsBySymbol(symbolFqn, memberName)) {
                    if (loc != null && loc.getUri() != null && loc.getRange() != null) {
                        String key = locationDedupKey(loc);
                        if (seen.add(key)) {
                            out.add(loc);
                        }
                    }
                }
            } catch (Exception e) {
                System.err.println("[kb-jvm-server] Cross-language implementations failed for " + rp.id + ": " + e.getMessage());
            }
        }
        return out;
    }

    private static String locationDedupKey(Location loc) {
        return loc.getUri() + ":" + loc.getRange().getStart().getLine() + ":" + loc.getRange().getStart().getCharacter();
    }
}
