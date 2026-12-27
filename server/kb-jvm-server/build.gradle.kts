import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

plugins {
    application
}

val jvmServerCompilerOpens = listOf(
    "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.jvm=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.model=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED"
)

application {
    applicationName = "kb-jvm-server"
    mainClass.set("dev.kblang.jvm.Main")
    applicationDefaultJvmArgs = jvmServerCompilerOpens
}

tasks.withType<Test>().configureEach {
    jvmArgs(jvmServerCompilerOpens)
    systemProperty(
        "kb.fixture.dir",
        rootProject.layout.projectDirectory.dir("../test-fixtures/kb-ecosystem-fixture").asFile.absolutePath
    )
    systemProperty(
        "kb.fixtures.root",
        rootProject.layout.projectDirectory.dir("../test-fixtures").asFile.absolutePath
    )
    gradle.gradleHomeDir?.let { homeDir ->
        systemProperty("kb.gradle.test.home", homeDir.absolutePath)
    }
}

repositories {
    google()
}

val r8Tool = configurations.create("r8Tool")

dependencies {
    implementation(project(":kb-workspace-api"))
    implementation(project(":kb-semantic-core"))
    implementation(project(":kb-kotlin-core"))
    testImplementation(project(":kb-plugin-maven"))
    testImplementation(project(":kb-plugin-gradle"))
    r8Tool("com.android.tools:r8:9.6.3")
}

val r8WorkDir = layout.buildDirectory.dir("r8")
val r8PassthroughDir = r8WorkDir.map { it.dir("passthrough") }
val shrunkLibDir = layout.buildDirectory.dir("shrunk-lib")
val mergedInputJar = r8WorkDir.map { it.file("merged-input.jar") }
val generatedR8Rules = r8WorkDir.map { it.file("generated-rules.pro") }
val shrunkServerJar = shrunkLibDir.map { it.file("kb-jvm-server-shrunk.jar") }

val prepareR8Input = tasks.register("prepareR8Input") {
    dependsOn(tasks.named("installDist"))
    val installLibDir = layout.buildDirectory.dir("install/kb-jvm-server/lib")
    inputs.dir(installLibDir)
    outputs.file(mergedInputJar)
    outputs.file(generatedR8Rules)
    outputs.dir(r8PassthroughDir)

    doLast {
        val srcLib = installLibDir.get().asFile
        val passDir = r8PassthroughDir.get().asFile
        val workDir = r8WorkDir.get().asFile
        workDir.mkdirs()
        passDir.deleteRecursively()
        passDir.mkdirs()

        val allJars = srcLib.listFiles { f -> f.isFile && f.name.endsWith(".jar") }
            ?.sortedBy { it.name }
            ?: error("No JARs found in $srcLib")

        // Keep Lombok (ShadowClassLoader + .SCL.lombok) and kotlin-stdlib (host fallback stdlib for standalone Kotlin/KTS)
        // untouched outside R8.
        val passthroughPrefixes = listOf("lombok-", "kotlin-stdlib-")
        val passthroughJars = allJars.filter { jar -> passthroughPrefixes.any { jar.name.startsWith(it) } }
        val inputJars = allJars.filterNot { jar -> passthroughPrefixes.any { jar.name.startsWith(it) } }

        for (jar in passthroughJars) {
            jar.copyTo(passDir.resolve(jar.name), overwrite = true)
        }

        val excludedNativePrefixes = listOf(
            "com/sun/jna/aix-",
            "com/sun/jna/sunos-",
            "com/sun/jna/freebsd-",
            "com/sun/jna/openbsd-",
            "com/sun/jna/dragonflybsd-",
            "com/sun/jna/linux-riscv64/",
            "com/sun/jna/linux-ppc",
            "com/sun/jna/linux-s390x/",
            "com/sun/jna/linux-mips",
            "com/sun/jna/linux-armel/",
            "com/sun/jna/linux-loongarch"
        )

        val fqnRegex = Regex("""\b([a-z][a-z0-9_]*(?:\.[A-Za-z0-9_]+)+\.[A-Z][A-Za-z0-9_$]*)\b""")
        val serviceEntries = linkedMapOf<String, LinkedHashSet<String>>()
        val keepClasses = linkedSetOf<String>()
        val seenEntries = hashSetOf<String>()

        JarOutputStream(mergedInputJar.get().asFile.outputStream().buffered()).use { jos ->
            for (jar in inputJars) {
                JarFile(jar).use { jf ->
                    val entries = jf.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val name = entry.name
                        if (entry.isDirectory) continue
                        if (name == "META-INF/MANIFEST.MF" || name == "module-info.class" || name.endsWith("/module-info.class")) continue
                        if (name.startsWith("META-INF/") && (name.endsWith(".SF") || name.endsWith(".DSA") || name.endsWith(".RSA"))) continue
                        if (name.startsWith("META-INF/maven/")) continue
                        if (excludedNativePrefixes.any { name.startsWith(it) }) continue

                        if (name.startsWith("META-INF/services/") && name.length > "META-INF/services/".length) {
                            val lines = jf.getInputStream(entry).bufferedReader(Charsets.UTF_8).readLines()
                            val bucket = serviceEntries.computeIfAbsent(name) { linkedSetOf() }
                            for (raw in lines) {
                                val line = raw.substringBefore('#').trim()
                                if (line.isNotEmpty()) {
                                    bucket.add(line)
                                    keepClasses.add(line)
                                }
                            }
                            continue
                        }

                        if (name.endsWith(".xml")) {
                            val xmlText = jf.getInputStream(entry).bufferedReader(Charsets.UTF_8).readText()
                            for (m in fqnRegex.findAll(xmlText)) {
                                keepClasses.add(m.groupValues[1])
                            }
                        }

                        if (!seenEntries.add(name)) continue
                        jos.putNextEntry(JarEntry(name))
                        jf.getInputStream(entry).use { it.copyTo(jos) }
                        jos.closeEntry()
                    }
                }
            }

            // Write merged META-INF/services/* files
            for ((svcPath, impls) in serviceEntries) {
                if (impls.isEmpty()) continue
                jos.putNextEntry(JarEntry(svcPath))
                jos.write((impls.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8))
                jos.closeEntry()
            }
        }

        val rulesText = buildString {
            appendLine("# Auto-generated keep rules from META-INF/services/* and IntelliJ/Kotlin XML descriptors")
            for (cls in keepClasses.sorted()) {
                appendLine("-keep class $cls { *; }")
            }
        }
        generatedR8Rules.get().asFile.writeText(rulesText, Charsets.UTF_8)
        logger.lifecycle(
            "[r8] Merged ${inputJars.size} JARs -> ${mergedInputJar.get().asFile.length() / (1024 * 1024)} MB, " +
                "auto-generated ${keepClasses.size} keep rules, passthrough=${passthroughJars.map { it.name }}"
        )
    }
}

val shrinkRuntime = tasks.register<JavaExec>("shrinkRuntime") {
    dependsOn(prepareR8Input)
    inputs.file(mergedInputJar)
    inputs.file(generatedR8Rules)
    inputs.dir(r8PassthroughDir)
    inputs.file(layout.projectDirectory.file("r8-rules.pro"))
    outputs.dir(shrunkLibDir)

    classpath = r8Tool
    mainClass.set("com.android.tools.r8.R8")
    jvmArgs("-Xmx4g")

    doFirst {
        val outLib = shrunkLibDir.get().asFile
        outLib.deleteRecursively()
        outLib.mkdirs()
        val libArgs = mutableListOf("--lib", System.getProperty("java.home"))
        r8PassthroughDir.get().asFile.listFiles { f -> f.isFile && f.name.endsWith(".jar") }?.sortedBy { it.name }?.forEach { jar ->
            jar.copyTo(outLib.resolve(jar.name), overwrite = true)
            if (!jar.name.startsWith("lombok-")) {
                libArgs.add("--lib")
                libArgs.add(jar.absolutePath)
            }
        }
        args = buildList {
            add("--release")
            add("--pg-compat")
            add("--classfile")
            addAll(libArgs)
            add("--pg-conf")
            add(layout.projectDirectory.file("r8-rules.pro").asFile.absolutePath)
            add("--pg-conf")
            add(generatedR8Rules.get().asFile.absolutePath)
            add("--output")
            add(shrunkServerJar.get().asFile.absolutePath)
            add(mergedInputJar.get().asFile.absolutePath)
        }
    }

    doLast {
        val beforeBytes = layout.buildDirectory.dir("install/kb-jvm-server/lib").get().asFile
            .listFiles { f -> f.isFile && f.name.endsWith(".jar") }?.sumOf { it.length() } ?: 0L
        val afterBytes = shrunkLibDir.get().asFile
            .listFiles { f -> f.isFile && f.name.endsWith(".jar") }?.sumOf { it.length() } ?: 0L
        val savedPct = if (beforeBytes > 0) ((beforeBytes - afterBytes) * 100.0 / beforeBytes) else 0.0
        logger.lifecycle(
            String.format(
                "[r8] Shrunk kb-jvm-server runtime: %.2f MB -> %.2f MB (saved %.1f%%)",
                beforeBytes / (1024.0 * 1024.0),
                afterBytes / (1024.0 * 1024.0),
                savedPct
            )
        )
    }
}

tasks.register<Test>("testShrunkRuntime") {
    description = "Runs kb-jvm-server and kb-kotlin-k2 JUnit tests directly against the R8-shrunk runtime JARs."
    group = "verification"
    dependsOn(shrinkRuntime, tasks.named("testClasses"), project(":kb-kotlin-k2").tasks.named("testClasses"))
    testClassesDirs = files(
        sourceSets.test.get().output.classesDirs,
        project(":kb-kotlin-k2").extensions.getByType<SourceSetContainer>().getByName("test").output.classesDirs
    )
    classpath = files(
        sourceSets.test.get().output,
        project(":kb-kotlin-k2").extensions.getByType<SourceSetContainer>().getByName("test").output,
        fileTree(shrunkLibDir) { include("*.jar") },
        configurations.testRuntimeClasspath.get().minus(configurations.runtimeClasspath.get()),
        project(":kb-kotlin-k2").configurations.getByName("testRuntimeClasspath")
            .minus(project(":kb-kotlin-k2").configurations.getByName("runtimeClasspath"))
    )
}
