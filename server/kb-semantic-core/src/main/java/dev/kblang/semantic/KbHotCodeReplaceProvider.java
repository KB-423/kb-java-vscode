package dev.kblang.semantic;

import com.microsoft.java.debug.core.IDebugSession;
import com.microsoft.java.debug.core.adapter.HotCodeReplaceEvent;
import com.microsoft.java.debug.core.adapter.IDebugAdapterContext;
import com.microsoft.java.debug.core.adapter.IHotCodeReplaceProvider;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.VirtualMachine;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import io.reactivex.Observable;
import io.reactivex.subjects.PublishSubject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Per-debug-session JDWP Hot Code Replace (HCR) provider backed by {@link WorkspaceIndex}
 * output directories and standard {@link VirtualMachine#redefineClasses(Map)}.
 */
final class KbHotCodeReplaceProvider implements IHotCodeReplaceProvider {

    private record ClassSnapshot(long lastModifiedMs, long size, String sha256) {
    }

    private record ChangedClass(Path classFile, String binaryName, byte[] bytecode, ClassSnapshot snapshot) {
    }

    private final WorkspaceIndex workspaceIndex;
    private final Object redefineLock = new Object();
    private final PublishSubject<HotCodeReplaceEvent> eventHub = PublishSubject.create();
    private final List<Consumer<List<String>>> listeners = new CopyOnWriteArrayList<>();
    private final Map<Path, ClassSnapshot> baselineSnapshots = new ConcurrentHashMap<>();

    private volatile IDebugAdapterContext context;
    private volatile String projectName;
    private volatile boolean closed = false;

    KbHotCodeReplaceProvider(WorkspaceIndex workspaceIndex) {
        this.workspaceIndex = workspaceIndex;
    }

    @Override
    public void initialize(IDebugAdapterContext context, Map<String, Object> options) {
        this.context = context;
        this.closed = false;
        if (options != null && options.get("projectName") instanceof String pn && !pn.isBlank()) {
            this.projectName = pn.trim();
        } else {
            this.projectName = null;
        }
        synchronized (redefineLock) {
            baselineSnapshots.clear();
            captureBaselineSnapshots();
        }
    }

    @Override
    public void onClassRedefined(Consumer<List<String>> classNames) {
        if (classNames != null) {
            listeners.add(classNames);
        }
    }

    @Override
    public Observable<HotCodeReplaceEvent> getEventHub() {
        return eventHub;
    }

    @Override
    public CompletableFuture<List<String>> redefineClasses() {
        return CompletableFuture.supplyAsync(this::redefineClassesSync);
    }

    @Override
    public void close() {
        closed = true;
        synchronized (redefineLock) {
            baselineSnapshots.clear();
        }
        listeners.clear();
        if (!eventHub.hasComplete() && !eventHub.hasThrowable()) {
            eventHub.onComplete();
        }
    }

    private List<String> redefineClassesSync() {
        synchronized (redefineLock) {
            if (closed) {
                throw failHcr("Debug session is already closed.");
            }
            IDebugAdapterContext ctx = this.context;
            if (ctx == null || ctx.isVmTerminated()) {
                throw failHcr("No active debuggee JVM is connected.");
            }
            IDebugSession session = ctx.getDebugSession();
            VirtualMachine vm = session != null ? session.getVM() : null;
            if (vm == null) {
                throw failHcr("Debuggee VirtualMachine is not available.");
            }
            try {
                if (!vm.canRedefineClasses()) {
                    throw failHcr("Target JVM does not support Hot Code Replace (canRedefineClasses=false).");
                }
            } catch (VMDisconnectedException e) {
                throw failHcr("Debuggee JVM disconnected before Hot Code Replace could run.", e);
            }

            emitEvent(HotCodeReplaceEvent.EventType.STARTING, "Reloading changed classes...");

            List<ChangedClass> changed = detectChangedClasses();
            if (changed.isEmpty()) {
                emitEvent(HotCodeReplaceEvent.EventType.END, "No bytecode changes detected.");
                return List.of();
            }

            Map<ReferenceType, byte[]> redefineMap = new LinkedHashMap<>();
            List<ChangedClass> loadedEntries = new ArrayList<>();
            List<ChangedClass> unloadedEntries = new ArrayList<>();
            Set<String> redefinedNames = new LinkedHashSet<>();
            Set<String> unloadedNames = new LinkedHashSet<>();

            try {
                for (ChangedClass entry : changed) {
                    List<ReferenceType> loadedTypes = vm.classesByName(entry.binaryName());
                    boolean matchedPrepared = false;
                    if (loadedTypes != null) {
                        for (ReferenceType refType : loadedTypes) {
                            if (refType != null && refType.isPrepared()) {
                                redefineMap.put(refType, entry.bytecode());
                                matchedPrepared = true;
                            }
                        }
                    }
                    if (matchedPrepared) {
                        loadedEntries.add(entry);
                        redefinedNames.add(entry.binaryName());
                    } else {
                        unloadedEntries.add(entry);
                        unloadedNames.add(entry.binaryName());
                    }
                }

                if (!redefineMap.isEmpty()) {
                    vm.redefineClasses(redefineMap);
                }
            } catch (Throwable t) {
                // Keep baselineSnapshots untouched for loadedEntries so the next attempt still detects diffs.
                String reason = translateRedefineError(t, redefinedNames);
                throw failHcr(reason, t);
            }

            // Advance baseline snapshots only after VM redefinition succeeds.
            for (ChangedClass entry : loadedEntries) {
                baselineSnapshots.put(entry.classFile(), entry.snapshot());
            }
            for (ChangedClass entry : unloadedEntries) {
                baselineSnapshots.put(entry.classFile(), entry.snapshot());
            }

            List<String> resultNames = new ArrayList<>(redefinedNames);
            resultNames.sort(Comparator.naturalOrder());

            if (!resultNames.isEmpty()) {
                for (Consumer<List<String>> listener : listeners) {
                    try {
                        listener.accept(resultNames);
                    } catch (Exception e) {
                        System.err.println("[kb-java-debug] onClassRedefined listener failed: " + e.getMessage());
                    }
                }
                String msg = "Reloaded " + resultNames.size() + " class(es)"
                        + (!unloadedNames.isEmpty() ? " (" + unloadedNames.size() + " unloaded class(es) pending first load)" : "")
                        + ".";
                emitEvent(HotCodeReplaceEvent.EventType.END, msg);
            } else {
                String msg = "Compiled " + unloadedNames.size()
                        + " class(es) not yet loaded by the JVM; new bytecode will take effect on first load.";
                emitEvent(HotCodeReplaceEvent.EventType.END, msg);
            }
            return resultNames;
        }
    }

    private void captureBaselineSnapshots() {
        for (Path dir : collectOutputDirs()) {
            scanClassFiles(dir, (classFile, binaryName) -> {
                try {
                    long mtime = Files.getLastModifiedTime(classFile).toMillis();
                    byte[] bytes = Files.readAllBytes(classFile);
                    baselineSnapshots.put(classFile, new ClassSnapshot(mtime, bytes.length, sha256Hex(bytes)));
                } catch (IOException e) {
                    System.err.println("[kb-java-debug] Failed to snapshot class file " + classFile + ": " + e.getMessage());
                }
            });
        }
    }

    private List<ChangedClass> detectChangedClasses() {
        List<ChangedClass> changed = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        for (Path dir : collectOutputDirs()) {
            scanClassFiles(dir, (classFile, binaryName) -> {
                if (!seen.add(classFile)) {
                    return;
                }
                try {
                    long mtime = Files.getLastModifiedTime(classFile).toMillis();
                    long size = Files.size(classFile);
                    ClassSnapshot prev = baselineSnapshots.get(classFile);
                    if (prev != null && prev.lastModifiedMs() == mtime && prev.size() == size) {
                        return;
                    }
                    byte[] bytes = Files.readAllBytes(classFile);
                    String hash = sha256Hex(bytes);
                    ClassSnapshot current = new ClassSnapshot(mtime, bytes.length, hash);
                    if (prev != null && prev.sha256().equals(hash)) {
                        // Timestamp changed without bytecode change: update metadata and skip redefinition.
                        baselineSnapshots.put(classFile, current);
                        return;
                    }
                    changed.add(new ChangedClass(classFile, binaryName, bytes, current));
                } catch (IOException e) {
                    System.err.println("[kb-java-debug] Failed to read class file " + classFile + ": " + e.getMessage());
                }
            });
        }
        return changed;
    }

    private List<Path> collectOutputDirs() {
        Set<Path> dirs = new LinkedHashSet<>();
        if (workspaceIndex == null) {
            return List.of();
        }
        Collection<WorkspaceContext> workspaces = workspaceIndex.getWorkspaces();
        if (workspaces.isEmpty()) {
            return List.of();
        }
        WorkspaceContext matchedWs = null;
        if (projectName != null && !projectName.isBlank()) {
            for (WorkspaceContext ws : workspaces) {
                for (ModuleInfo mod : ws.getModules()) {
                    if (projectName.equals(mod.getName())) {
                        matchedWs = ws;
                        break;
                    }
                }
                if (matchedWs != null) {
                    break;
                }
            }
        }
        Collection<WorkspaceContext> targetWorkspaces = matchedWs != null ? List.of(matchedWs) : workspaces;
        for (WorkspaceContext ws : targetWorkspaces) {
            for (ModuleInfo mod : ws.getModules()) {
                addIfDir(dirs, mod.getOutputDir());
                for (String cd : mod.getClassesDirs()) {
                    addIfDir(dirs, cd);
                }
                for (String tcd : mod.getTestClassesDirs()) {
                    addIfDir(dirs, tcd);
                }
            }
        }
        return new ArrayList<>(dirs);
    }

    private static void addIfDir(Set<Path> dirs, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return;
        }
        try {
            Path p = Path.of(rawPath).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) {
                dirs.add(p);
            }
        } catch (Exception ignored) {
        }
    }

    @FunctionalInterface
    private interface ClassFileVisitor {
        void visit(Path classFile, String binaryName);
    }

    private static void scanClassFiles(Path outputDir, ClassFileVisitor visitor) {
        if (!Files.isDirectory(outputDir)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(outputDir)) {
            for (Path file : stream.filter(p -> Files.isRegularFile(p)
                    && p.getFileName().toString().endsWith(".class")).toList()) {
                Path normalized = file.toAbsolutePath().normalize();
                String rel = outputDir.relativize(normalized).toString().replace('\\', '/');
                if (rel.equals("module-info.class") || rel.endsWith("/module-info.class")
                        || rel.equals("package-info.class") || rel.endsWith("/package-info.class")) {
                    continue;
                }
                String binaryName = rel.substring(0, rel.length() - ".class".length()).replace('/', '.');
                visitor.visit(normalized, binaryName);
            }
        } catch (IOException e) {
            System.err.println("[kb-java-debug] Failed to scan output directory " + outputDir + ": " + e.getMessage());
        }
    }

    private RuntimeException failHcr(String message) {
        return failHcr(message, null);
    }

    private RuntimeException failHcr(String message, Throwable cause) {
        emitEvent(HotCodeReplaceEvent.EventType.ERROR, message);
        return cause != null ? new RuntimeException(message, cause) : new RuntimeException(message);
    }

    private void emitEvent(HotCodeReplaceEvent.EventType type, String message) {
        if (!eventHub.hasComplete() && !eventHub.hasThrowable()) {
            eventHub.onNext(new HotCodeReplaceEvent(type, message));
        }
    }

    static String translateRedefineError(Throwable t, Set<String> classNames) {
        String raw = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
        String lower = raw.toLowerCase(java.util.Locale.ROOT);
        String classesSuffix = classNames != null && !classNames.isEmpty()
                ? " [" + String.join(", ", classNames.stream().limit(3).toList())
                + (classNames.size() > 3 ? " ..." : "") + "]"
                : "";
        if (t instanceof VMDisconnectedException) {
            return "Hot Code Replace failed: target JVM disconnected.";
        }
        if (t instanceof UnsupportedOperationException) {
            if (lower.contains("schema")) {
                return "Hot Code Replace failed: field changes (schema change) are not supported by the target JVM"
                        + classesSuffix + ". Restart the debug session.";
            }
            if (lower.contains("add method") || lower.contains("delete method") || lower.contains("method")) {
                return "Hot Code Replace failed: adding, removing, or changing method signatures is not supported by the target JVM"
                        + classesSuffix + ". Restart the debug session.";
            }
            if (lower.contains("hierarchy")) {
                return "Hot Code Replace failed: class hierarchy changes are not supported by the target JVM"
                        + classesSuffix + ". Restart the debug session.";
            }
            if (lower.contains("modifier")) {
                return "Hot Code Replace failed: class modifier changes are not supported by the target JVM"
                        + classesSuffix + ". Restart the debug session.";
            }
            return "Hot Code Replace failed: structural class change is not supported by the target JVM (" + raw + ")"
                    + classesSuffix + ". Restart the debug session.";
        }
        if (t instanceof ClassFormatError || t instanceof VerifyError || t instanceof NoClassDefFoundError) {
            return "Hot Code Replace failed due to invalid bytecode (" + raw + ")" + classesSuffix + ".";
        }
        return "Hot Code Replace failed: " + raw + classesSuffix;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
