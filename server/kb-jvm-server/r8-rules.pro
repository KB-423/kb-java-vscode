# R8 --classfile tree-shaking rules for kb-jvm-server.
# Pure shrinking only (no obfuscation, no bytecode optimization) to preserve
# stack traces, JDI debugging, Kotlin K2 reflection, and IntelliJ PSI behavior.

-dontobfuscate
-dontoptimize
-dontwarn **

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions,LineNumberTable,SourceFile,LocalVariableTable,LocalVariableTypeTable,MethodParameters,Record,PermittedSubclasses,NestHost,NestMembers

# Our own entry points, LSP/JSON-RPC services, and workspace API
-keep class dev.kblang.** { *; }

# LSP4J & Gson reflection DTOs / JSON-RPC proxies
-keep class org.eclipse.lsp4j.** { *; }
-keep class com.google.gson.** { *; }

# Microsoft java-debug-core DAP protocol & handlers
-keep class com.microsoft.java.debug.** { *; }

# Vineflower JAR decompiler
-keep class org.jetbrains.java.decompiler.** { *; }

# Palantir Java Format (loads JDK-version-specific AST visitors reflectively, e.g. Java21InputAstVisitor)
-keep class com.palantir.javaformat.** { *; }

# Kotlin runtime metadata & reflection
-keep class kotlin.Metadata { *; }
-keep class kotlin.jvm.internal.** { *; }
-keep class kotlin.reflect.** { *; }
-keep class kotlin.metadata.** { *; }
-keep class kotlin.coroutines.** { *; }
-keep class kotlin.script.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class kotlinx.serialization.** { *; }

# Kotlin K2 Analysis API diagnostic renderers & standalone/platform hooks
-keep class org.jetbrains.kotlin.diagnostics.** { *; }
-keep class org.jetbrains.kotlin.fir.analysis.diagnostics.** { *; }
-keep class org.jetbrains.kotlin.analysis.api.fir.diagnostics.** { *; }
-keep class org.jetbrains.kotlin.analysis.api.standalone.** { *; }
-keep class org.jetbrains.kotlin.analysis.api.platform.** { *; }
-keep class org.jetbrains.kotlin.scripting.** { *; }
-keep class org.jetbrains.kotlin.assignment.** { *; }
-keep class org.jetbrains.kotlin.cli.common.arguments.** { *; }

# IntelliJ Platform VFS / PSI / ResourceBundle core services instantiated dynamically
-keep class com.intellij.DynamicBundle { *; }
-keep class com.intellij.AbstractBundle { *; }
-keep class * extends com.intellij.AbstractBundle { *; }
-keep class com.intellij.platform.syntax.i18n.** { *; }
-keep class com.intellij.openapi.vfs.impl.** { *; }
-keep class com.intellij.openapi.application.impl.** { *; }
-keep class com.sun.jna.** { *; }

# Kotlin KDoc & IntelliJ PSI elements instantiated reflectively via getConstructor(ASTNode.class) / StubElement subtypes
-keep class org.jetbrains.kotlin.kdoc.** { *; }
-keepclassmembers class * implements com.intellij.psi.PsiElement {
    public <init>(...);
}

# Caffeine dynamically constructs cache/node class names via Class.forName (e.g. SSMS, PSA, etc.)
-keep class com.github.benmanes.caffeine.cache.** { *; }

# Standard Java serialization / enums / ServiceLoader
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
