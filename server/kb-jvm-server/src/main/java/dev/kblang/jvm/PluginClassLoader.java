package dev.kblang.jvm;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;

/**
 * Parent-Last (Child-First) {@link URLClassLoader} isolating each {@code LanguagePlugin}'s
 * compiler dependencies ({@code javac}, Kotlin compiler / K2 Analysis API, IntelliJ Core)
 * while sharing JDK, {@code dev.kblang.api.*}, LSP4J, and Gson with {@code kb-jvm-server}.
 */
public final class PluginClassLoader extends URLClassLoader {

    private static final List<String> PARENT_FIRST_PREFIXES = List.of(
            "java.",
            "javax.",
            "jdk.",
            "sun.",
            "com.sun.source.",
            "com.sun.tools.javac.",
            "org.w3c.",
            "org.xml.",
            "org.ietf.",
            "dev.kblang.api.",
            "org.eclipse.lsp4j.",
            "com.google.gson."
    );

    public PluginClassLoader(String name, URL[] urls, ClassLoader parent) {
        super(name, urls, parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) {
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }

            if (isParentFirst(name)) {
                return super.loadClass(name, resolve);
            }

            try {
                Class<?> child = findClass(name);
                if (resolve) {
                    resolveClass(child);
                }
                return child;
            } catch (ClassNotFoundException ignored) {
                return super.loadClass(name, resolve);
            }
        }
    }

    @Override
    public URL getResource(String name) {
        URL child = findResource(name);
        return child != null ? child : super.getResource(name);
    }

    private static boolean isParentFirst(String className) {
        for (String prefix : PARENT_FIRST_PREFIXES) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void close() throws IOException {
        super.close();
    }
}
