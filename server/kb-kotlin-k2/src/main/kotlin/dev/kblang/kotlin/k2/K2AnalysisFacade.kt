package dev.kblang.kotlin.k2

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.PsiType
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.LightVirtualFile
import dev.kblang.api.inlay.BytecodeParameterNameParser
import dev.kblang.api.inlay.ParameterHintPolicy
import dev.kblang.api.inlay.SourceParameterNameParser
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.projectStructure.KaLibraryModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.renderer.declarations.impl.KaDeclarationRendererForSource
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.standalone.StandaloneAnalysisAPISession
import org.jetbrains.kotlin.analysis.api.standalone.buildStandaloneAnalysisAPISession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaDeclarationSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaEnumEntrySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaKotlinPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaLocalVariableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPackageSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolLocation
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolVisibility
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.markers.KaNamedSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeArgumentWithVariance
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtLibraryModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtScriptModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtSdkModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtSourceModule
import org.jetbrains.kotlin.builtins.jvm.JavaToKotlinClassMap
import org.jetbrains.kotlin.idea.references.KtReference
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtImportList
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPrefixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReferenceExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtTypeParameter
import org.jetbrains.kotlin.types.Variance
import org.jetbrains.kotlin.scripting.compiler.plugin.definitions.CliScriptDefinitionProvider
import org.jetbrains.kotlin.scripting.definitions.ScriptDefinitionProvider
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional

/**
* Thin Kotlin facade wrapping Kotlin K2 Analysis API Standalone (2.5.0) and exposing
* clean, pure-Java DTOs for {@code kb-kotlin-core}.
*/
class K2AnalysisFacade private constructor(
    private val disposable: Disposable,
    private val session: StandaloneAnalysisAPISession,
    private val filesByPath: Map<Path, KtFile>,
    private val effectiveJdkHome: Path,
    private val sourceJars: List<Path>
) : AutoCloseable {

    private val sessionLock = Any()

    @Volatile
    private var closed = false
    private var activeCopyPath: Path? = null
    private var activeCopyFile: KtFile? = null
    private var cachedCopyPath: Path? = null
    private var cachedCopyContent: String? = null
    private var cachedCopyFile: KtFile? = null

    companion object {
        private val psiLock = Any()
        private var sharedPsiDisposable: Disposable? = null
        private var sharedPsiFactory: KtPsiFactory? = null
        private val jrtPackageModuleCache = java.util.concurrent.ConcurrentHashMap<String, String>()
        private val bytecodeParamNamesCache = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, List<String>>>()
        private val sourceLoadedParamClasses = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private const val MAX_BYTECODE_PARAM_CACHE = 2048

        private fun createPathBoundVirtualFile(path: Path, content: String): LightVirtualFile {
            val normalizedPath = path.toAbsolutePath().normalize().toString().replace('\\', '/')
            return object : LightVirtualFile(path.fileName?.toString() ?: "file.kt", content) {
                override fun getPath(): String = normalizedPath
            }
        }

        /**
         * Parses Kotlin/KTS source text into a lightweight PSI {@link KtFile} without K1 {@code KotlinCoreEnvironment}.
         */
        @JvmStatic
        fun parseFile(fileName: String, content: String): KtFile {
            synchronized(psiLock) {
                var factory = sharedPsiFactory
                if (factory == null) {
                    val disp = Disposer.newDisposable("kb-k2-light-psi")
                    val jvmPlatform = JvmPlatforms.defaultJvmPlatform
                    val lightSession = buildStandaloneAnalysisAPISession(projectDisposable = disp) {
                        buildKtModuleProvider {
                            platform = jvmPlatform
                        }
                    }
                    sharedPsiDisposable = disp
                    factory = KtPsiFactory(lightSession.project, markGenerated = false)
                    sharedPsiFactory = factory
                }
                return factory.createFile(fileName, content)
            }
        }

        @JvmStatic
        @OptIn(KaExperimentalApi::class)
        fun create(spec: K2WorkspaceSpec): K2AnalysisFacade {
            val disposable = Disposer.newDisposable("kb-k2-analysis-session")
            try {
                val jvmPlatform = JvmPlatforms.defaultJvmPlatform
                val scriptKtFiles = mutableMapOf<Path, KtFile>()
                val customScriptDefs = spec.scripts.mapNotNull { it.scriptDefinition }.distinct()
                val overrides: Map<Path, String> = spec.unsavedOverrides.entries.associate { (k, v) ->
                    k.toAbsolutePath().normalize() to v
                }

                val effectiveJdkHome = spec.jdkHome ?: Path.of(System.getProperty("java.home"))
                val session = buildStandaloneAnalysisAPISession(projectDisposable = disposable) {
                    if (spec.scripts.isNotEmpty()) {
                        val scriptProvider = CliScriptDefinitionProvider()
                        if (customScriptDefs.isNotEmpty()) {
                            scriptProvider.setScriptDefinitions(customScriptDefs)
                        }
                        registerProjectService(
                            ScriptDefinitionProvider::class.java,
                            scriptProvider
                        )
                    }
                    buildKtModuleProvider {
                        platform = jvmPlatform

                        val jdkHome = effectiveJdkHome
                        val jdkModule = addModule(buildKtSdkModule {
                            platform = jvmPlatform
                            libraryName = "JDK"
                            addBinaryRootsFromJdkHome(jdkHome, isJre = false)
                        })

                        val libraryCache = mutableMapOf<Path, KaLibraryModule>()
                        fun getOrAddLibrary(jarPath: Path): KaLibraryModule {
                            val norm = jarPath.toAbsolutePath().normalize()
                            return libraryCache.getOrPut(norm) {
                                addModule(buildKtLibraryModule {
                                    platform = jvmPlatform
                                    libraryName = norm.fileName?.toString() ?: norm.toString()
                                    addBinaryRoot(norm)
                                })
                            }
                        }

                        val moduleByName = spec.modules.associateBy { it.name }
                        val builtModules = mutableMapOf<String, KaSourceModule>()
                        val visiting = mutableSetOf<String>()

                        fun buildModule(name: String): KaSourceModule? {
                            builtModules[name]?.let { return it }
                            val modSpec = moduleByName[name] ?: return null
                            if (!visiting.add(name)) return null
                            val depModules = modSpec.moduleDependencies.mapNotNull { buildModule(it) }
                            val built = addModule(buildKtSourceModule {
                                platform = jvmPlatform
                                moduleName = modSpec.name
                                for (root in modSpec.sourceRoots) {
                                    val normRoot = root.toAbsolutePath().normalize()
                                    if (!Files.exists(normRoot)) {
                                        val ov = overrides[normRoot]
                                        if (ov != null) {
                                            addSourceVirtualFile(createPathBoundVirtualFile(normRoot, ov))
                                        }
                                        continue
                                    }
                                    val hasOverrideUnderRoot = overrides.keys.any { it.startsWith(normRoot) }
                                    if (!hasOverrideUnderRoot) {
                                        addSourceRoot(normRoot)
                                    } else if (Files.isRegularFile(normRoot)) {
                                        val ov = overrides[normRoot]
                                        if (ov != null) {
                                            addSourceVirtualFile(createPathBoundVirtualFile(normRoot, ov))
                                        } else {
                                            coreApplicationEnvironment.localFileSystem
                                                .findFileByNioFile(normRoot)
                                                ?.let { addSourceVirtualFile(it) }
                                        }
                                    } else if (Files.isDirectory(normRoot)) {
                                        val addedPaths = HashSet<Path>()
                                        Files.walk(normRoot).use { stream ->
                                            stream.filter { Files.isRegularFile(it) }.forEach { file ->
                                                val p = file.toAbsolutePath().normalize()
                                                val nameStr = p.fileName?.toString() ?: ""
                                                if (!nameStr.endsWith(".kt") && !nameStr.endsWith(".java")) return@forEach
                                                addedPaths.add(p)
                                                val ov = overrides[p]
                                                if (ov != null) {
                                                    addSourceVirtualFile(createPathBoundVirtualFile(p, ov))
                                                } else {
                                                    coreApplicationEnvironment.localFileSystem
                                                        .findFileByNioFile(p)
                                                        ?.let { addSourceVirtualFile(it) }
                                                }
                                            }
                                        }
                                        // Include brand-new unsaved .kt/.java files under normRoot not yet on disk
                                        for ((ovPath, ovContent) in overrides) {
                                            if (ovPath.startsWith(normRoot) && addedPaths.add(ovPath)) {
                                                val nameStr = ovPath.fileName?.toString() ?: ""
                                                if (nameStr.endsWith(".kt") || nameStr.endsWith(".java")) {
                                                    addSourceVirtualFile(createPathBoundVirtualFile(ovPath, ovContent))
                                                }
                                            }
                                        }
                                    }
                                }
                                val androidSdkJars = modSpec.binaryRoots.filter {
                                    Files.exists(it) && it.fileName?.toString() == "android.jar"
                                }
                                for (androidJar in androidSdkJars) {
                                    addRegularDependency(getOrAddLibrary(androidJar))
                                }
                                addRegularDependency(jdkModule)
                                for (bin in modSpec.binaryRoots) {
                                    if (Files.exists(bin) && bin.fileName?.toString() != "android.jar") {
                                        addRegularDependency(getOrAddLibrary(bin))
                                    }
                                }
                                for (dep in depModules) {
                                    addRegularDependency(dep)
                                }
                            })
                            builtModules[name] = built
                            return built
                        }

                        for (modSpec in spec.modules) {
                            buildModule(modSpec.name)
                        }

                        for (scriptSpec in spec.scripts) {
                            val normScript = scriptSpec.scriptFile.toAbsolutePath().normalize()
                            val ovScript = overrides[normScript]
                            val ktFile = if (ovScript != null) {
                                val vf = createPathBoundVirtualFile(normScript, ovScript)
                                PsiManager.getInstance(project).findFile(vf) as? KtFile
                            } else {
                                if (!Files.isRegularFile(normScript)) continue
                                val vf = coreApplicationEnvironment.localFileSystem
                                    .findFileByNioFile(normScript) ?: continue
                                PsiManager.getInstance(project).findFile(vf) as? KtFile
                            } ?: continue
                            scriptKtFiles[normScript] = ktFile
                            addModule(buildKtScriptModule {
                                platform = jvmPlatform
                                file = ktFile
                                addRegularDependency(jdkModule)
                                for (cp in scriptSpec.classpath) {
                                    if (Files.exists(cp)) {
                                        addRegularDependency(getOrAddLibrary(cp))
                                    }
                                }
                            })
                        }
                    }
                }

                val filesByPath = LinkedHashMap<Path, KtFile>()
                for (psiFiles in session.modulesWithFiles.values) {
                    for (psiFile in psiFiles) {
                        if (psiFile is KtFile) {
                            val vPath = psiFile.virtualFile?.path
                            if (vPath != null) {
                                filesByPath[Path.of(vPath).toAbsolutePath().normalize()] = psiFile
                            }
                        }
                    }
                }
                filesByPath.putAll(scriptKtFiles)

                return K2AnalysisFacade(disposable, session, filesByPath, effectiveJdkHome, spec.sourceJars)
            } catch (t: Throwable) {
                Disposer.dispose(disposable)
                throw t
            }
        }
    }

    fun getIndexedKotlinFiles(): Set<Path> = filesByPath.keys

    fun collectDiagnostics(filePath: Path): List<K2Diagnostic> =
    collectDiagnostics(filePath, null)

    fun collectDiagnostics(filePath: Path, unsavedContent: String?): List<K2Diagnostic> {
        return withAnalyzedFile(filePath, unsavedContent, emptyList()) { ktFile ->
            ktFile.collectDiagnostics(KaDiagnosticCheckerFilter.ONLY_COMMON_CHECKERS).map { diag ->
                val range = diag.psi.textRange
                K2Diagnostic(
                range?.startOffset ?: 0,
                range?.endOffset ?: 0,
                diag.severity.name,
                diag.factoryName,
                diag.defaultMessage
                )
            }
        }
    }

    fun resolveSymbolsAt(filePath: Path, offset: Int): List<K2ResolvedSymbol> =
    resolveSymbolsAt(filePath, null, offset)

    fun resolveSymbolsAt(filePath: Path, unsavedContent: String?, offset: Int): List<K2ResolvedSymbol> {
        return withAnalyzedFile(filePath, unsavedContent, emptyList()) { ktFile ->
            val target = findResolvableElement(ktFile, offset) ?: return@withAnalyzedFile emptyList()
            resolveElementSymbols(target).map { toResolvedSymbol(it) }
        }
    }

    fun resolveDefinitionAt(filePath: Path, unsavedContent: String?, offset: Int): Optional<K2DefinitionResult> {
        return withAnalyzedFile(filePath, unsavedContent, Optional.empty()) { ktFile ->
            val target = findResolvableElement(ktFile, offset) ?: return@withAnalyzedFile Optional.empty()
            val range = when (target) {
                is KtNamedDeclaration -> target.nameIdentifier?.textRange ?: target.textRange
                else -> target.textRange
            } ?: return@withAnalyzedFile Optional.empty()
            val resolved = resolveElementSymbols(target).map { toResolvedSymbol(it) }
            if (resolved.isEmpty()) {
                Optional.empty()
            } else {
                Optional.of(K2DefinitionResult(range.startOffset, range.endOffset, resolved))
            }
        }
    }

    fun hoverAt(filePath: Path, offset: Int): Optional<K2HoverInfo> =
    hoverAt(filePath, null, offset)

    fun hoverAt(filePath: Path, unsavedContent: String?, offset: Int): Optional<K2HoverInfo> {
        return withAnalyzedFile(filePath, unsavedContent, Optional.empty()) { ktFile ->
            val target = findResolvableElement(ktFile, offset) ?: return@withAnalyzedFile Optional.empty()
            val range = when (target) {
                is KtNamedDeclaration -> target.nameIdentifier?.textRange ?: target.textRange
                else -> target.textRange
            } ?: return@withAnalyzedFile Optional.empty()

            val signatures = resolveElementSymbols(target)
            .map { renderSignature(it) }
            .filter { it.isNotBlank() }
            .distinct()
            if (signatures.isEmpty()) {
                Optional.empty()
            } else {
                Optional.of(K2HoverInfo(range.startOffset, range.endOffset, signatures))
            }
        }
    }

    fun collectScopeCandidates(filePath: Path, offset: Int, prefix: String): List<K2ScopeCandidate> =
    collectScopeCandidates(filePath, null, offset, prefix)

    @OptIn(KaExperimentalApi::class)
    fun collectScopeCandidates(
    filePath: Path,
    unsavedContent: String?,
    offset: Int,
    prefix: String
    ): List<K2ScopeCandidate> {
        val lowerPrefix = prefix.lowercase()
        return withAnalyzedFile(filePath, unsavedContent, emptyList()) { ktFile ->
            val element = findContextKtElement(ktFile, offset) ?: return@withAnalyzedFile emptyList()
            val scopeContext = ktFile.scopeContext(element)
            val seen = LinkedHashSet<String>()
            val result = mutableListOf<K2ScopeCandidate>()

            for (scopeWithKind in scopeContext.scopes) {
                for (decl in scopeWithKind.scope.declarations) {
                    val name = (decl as? KaNamedSymbol)?.name?.asString() ?: continue
                    if (lowerPrefix.isNotEmpty() && !name.lowercase().startsWith(lowerPrefix)) {
                        continue
                    }
                    val kind = symbolKind(decl)
                    if (!seen.add("$kind::$name")) continue
                    val detail = renderSignature(decl)
                    result.add(K2ScopeCandidate(name, kind, detail))
                }
            }
            for (implicitReceiver in scopeContext.implicitReceivers) {
                val receiverType = implicitReceiver.type
                val receiverScopes = listOfNotNull(
                    receiverType.scope?.declarationScope,
                    receiverType.syntheticJavaPropertiesScope?.declarationScope
                )
                for (recScope in receiverScopes) {
                    for (decl in recScope.declarations) {
                        val name = (decl as? KaNamedSymbol)?.name?.asString() ?: continue
                        if (lowerPrefix.isNotEmpty() && !name.lowercase().startsWith(lowerPrefix)) {
                            continue
                        }
                        val kind = symbolKind(decl)
                        if (!seen.add("$kind::$name")) continue
                        val detail = renderSignature(decl)
                        result.add(K2ScopeCandidate(name, kind, detail))
                    }
                }
            }
            result
        }
    }

    /**
    * Completes member properties/functions after {@code .} or {@code ?.} using Dummy Identifier
    * injection so incomplete expressions like {@code user.} or {@code CoreUtil.} parse cleanly.
    */
    @OptIn(KaExperimentalApi::class)
    fun collectMemberCandidates(
    filePath: Path,
    unsavedContent: String?,
    offset: Int,
    prefix: String
    ): List<K2ScopeCandidate> {
        val baseText = synchronized(sessionLock) {
            if (closed) return emptyList()
            val original = findKtFile(filePath) ?: return emptyList()
            unsavedContent ?: original.text
        }
        val clamped = offset.coerceIn(0, baseText.length)
        val dummyText = baseText.substring(0, clamped) + "__kbDummy" + baseText.substring(clamped)
        val lowerPrefix = prefix.lowercase()

        return withAnalyzedFile(filePath, dummyText, emptyList(), cacheCopy = false) { ktFile ->
            val leaf = ktFile.findElementAt(clamped) ?: return@withAnalyzedFile emptyList()
            val qualified: KtQualifiedExpression =
            PsiTreeUtil.getParentOfType(leaf, KtDotQualifiedExpression::class.java, false)
            ?: PsiTreeUtil.getParentOfType(leaf, KtSafeQualifiedExpression::class.java, false)
            ?: return@withAnalyzedFile emptyList()

            val receiver = qualified.receiverExpression
            val seen = LinkedHashSet<String>()
            val result = mutableListOf<K2ScopeCandidate>()

            fun collectFromSymbols(symbols: Sequence<KaDeclarationSymbol>) {
                for (decl in symbols) {
                    val name = (decl as? KaNamedSymbol)?.name?.asString() ?: continue
                    if (name == "__kbDummy") continue
                    if (lowerPrefix.isNotEmpty() && !name.lowercase().startsWith(lowerPrefix)) continue
                    val kind = symbolKind(decl)
                    if (!seen.add("$kind::$name")) continue
                    result.add(K2ScopeCandidate(name, kind, renderSignature(decl)))
                }
            }

            // 1. Instance receiver type members (e.g. `str.` or `greeter.`)
            val receiverType = receiver.expressionType
            if (receiverType != null) {
                receiverType.scope?.declarationScope?.let { collectFromSymbols(it.declarations) }
                receiverType.syntheticJavaPropertiesScope?.declarationScope?.let { collectFromSymbols(it.declarations) }
            }

            // 2. Static / companion / class qualifier members (e.g. `CoreUtil.` or `JavaMathHelper.`)
            if (receiver is KtReferenceExpression) {
                val resolvedClasses = receiver.references
                .filterIsInstance<KtReference>()
                .flatMap { it.resolveToSymbols() }
                .filterIsInstance<KaClassSymbol>()
                for (cls in resolvedClasses) {
                    collectFromSymbols(cls.staticMemberScope.declarations)
                    if (cls is KaNamedClassSymbol) {
                        cls.companionObject?.let { comp ->
                            collectFromSymbols(comp.memberScope.declarations)
                        }
                    }
                }
            }

            result
        }
    }

    /**
     * Resolves the receiver type FQN and all of its supertype FQNs at a {@code .} or {@code ?.} completion offset
     * using Dummy Identifier injection, enabling auto-import extension function lookup.
     */
    @OptIn(KaExperimentalApi::class)
    fun resolveDotReceiverTypes(
        filePath: Path,
        unsavedContent: String?,
        offset: Int
    ): Set<String> {
        val baseText = synchronized(sessionLock) {
            if (closed) return emptySet()
            val original = findKtFile(filePath) ?: return emptySet()
            unsavedContent ?: original.text
        }
        val clamped = offset.coerceIn(0, baseText.length)
        val dummyText = baseText.substring(0, clamped) + "kbDummyIdent" + baseText.substring(clamped)

        return withAnalyzedFile(filePath, dummyText, emptySet(), cacheCopy = false) { ktFile ->
            val leaf = ktFile.findElementAt(clamped) ?: return@withAnalyzedFile emptySet()
            val qualified: KtQualifiedExpression =
                PsiTreeUtil.getParentOfType(leaf, KtDotQualifiedExpression::class.java, false)
                    ?: PsiTreeUtil.getParentOfType(leaf, KtSafeQualifiedExpression::class.java, false)
                    ?: return@withAnalyzedFile emptySet()

            val receiverType = qualified.receiverExpression.expressionType ?: return@withAnalyzedFile emptySet()
            val fqns = LinkedHashSet<String>()
            fun recordType(t: KaType) {
                val cls = t.expandedSymbol ?: return
                cls.classId?.asFqNameString()?.let { fqns.add(it) }
            }
            recordType(receiverType)
            for (sup in receiverType.allSupertypes) {
                recordType(sup)
            }
            fqns
        }
    }

    /**
     * Exports lightweight in-memory Java stubs directly from K2 FIR declarations in {@code filePath},
     * enabling {@code javac} to resolve uncompiled Kotlin classes, objects, companion objects,
     * constructors, methods, properties, and top-level {@code *Kt} facades.
     */
    @OptIn(KaExperimentalApi::class)
    fun exportJavaStubs(filePath: Path, unsavedContent: String?): List<K2JavaStub> {
        val normPath = filePath.toAbsolutePath().normalize()
        return withAnalyzedFile(normPath, unsavedContent, emptyList()) { ktFile ->
            val text = ktFile.text
            val pkg = ktFile.packageFqName.asString()
            val out = mutableListOf<K2JavaStub>()
            val topLevelMembers = mutableListOf<String>()
            val facadeLines = LinkedHashMap<String, Int>()

            fun lineOf(psi: PsiElement?): Int {
                val off = when (psi) {
                    is KtNamedDeclaration -> psi.nameIdentifier?.textOffset ?: psi.textOffset
                    else -> psi?.textOffset ?: 0
                }
                val clamped = off.coerceIn(0, text.length)
                var line = 0
                for (i in 0 until clamped) {
                    if (text[i] == '\n') line++
                }
                return line
            }

            fun isJvmVisible(vis: KaSymbolVisibility): Boolean =
                vis == KaSymbolVisibility.PUBLIC || vis == KaSymbolVisibility.PROTECTED || vis == KaSymbolVisibility.INTERNAL

            fun hasAnnotationFqn(sym: KaDeclarationSymbol, fqn: String): Boolean =
                sym.annotations.any { it.classId?.asFqNameString() == fqn }

            fun resolveFileJvmName(): String {
                for (entry in ktFile.fileAnnotationList?.annotationEntries.orEmpty()) {
                    val shortName = entry.shortName?.asString()
                    if (shortName == "JvmName") {
                        val arg = entry.valueArgumentList?.arguments?.firstOrNull()?.getArgumentExpression()?.text
                        if (arg != null && arg.length >= 2 && arg.startsWith("\"") && arg.endsWith("\"")) {
                            val custom = arg.substring(1, arg.length - 1).trim()
                            if (custom.isNotEmpty()) return custom
                        }
                    }
                }
                val fileName = normPath.fileName?.toString() ?: ktFile.name
                val base = if (fileName.endsWith(".kt")) fileName.substring(0, fileName.length - 3) else fileName
                val sanitized = base.replace(Regex("[^A-Za-z0-9_]"), "_")
                val cap = if (sanitized.isEmpty()) "File" else sanitized.replaceFirstChar { it.uppercaseChar() }
                return "${cap}Kt"
            }

            fun mapTypeToJava(type: KaType, boxed: Boolean): String {
                val expanded = runCatching { type.fullyExpandedType }.getOrDefault(type)
                if (expanded is KaTypeParameterType) {
                    return expanded.name.asString()
                }
                if (expanded is KaClassType) {
                    val nullable = expanded.isMarkedNullable || boxed
                    val fqn = expanded.classId.asFqNameString()
                    val primitiveOrMapped = when (fqn) {
                        "kotlin.Unit" -> if (boxed) "kotlin.Unit" else "void"
                        "kotlin.Nothing" -> if (boxed) "java.lang.Void" else "void"
                        "kotlin.Int" -> if (nullable) "java.lang.Integer" else "int"
                        "kotlin.Long" -> if (nullable) "java.lang.Long" else "long"
                        "kotlin.Double" -> if (nullable) "java.lang.Double" else "double"
                        "kotlin.Float" -> if (nullable) "java.lang.Float" else "float"
                        "kotlin.Boolean" -> if (nullable) "java.lang.Boolean" else "boolean"
                        "kotlin.Short" -> if (nullable) "java.lang.Short" else "short"
                        "kotlin.Byte" -> if (nullable) "java.lang.Byte" else "byte"
                        "kotlin.Char" -> if (nullable) "java.lang.Character" else "char"
                        "kotlin.Any" -> "java.lang.Object"
                        "kotlin.String" -> "java.lang.String"
                        "kotlin.CharSequence" -> "java.lang.CharSequence"
                        "kotlin.Number" -> "java.lang.Number"
                        "kotlin.Throwable" -> "java.lang.Throwable"
                        "kotlin.Comparable" -> "java.lang.Comparable"
                        "kotlin.collections.List", "kotlin.collections.MutableList" -> "java.util.List"
                        "kotlin.collections.Set", "kotlin.collections.MutableSet" -> "java.util.Set"
                        "kotlin.collections.Map", "kotlin.collections.MutableMap" -> "java.util.Map"
                        "kotlin.collections.Collection", "kotlin.collections.MutableCollection" -> "java.util.Collection"
                        "kotlin.collections.Iterable", "kotlin.collections.MutableIterable" -> "java.lang.Iterable"
                        "kotlin.IntArray" -> "int[]"
                        "kotlin.LongArray" -> "long[]"
                        "kotlin.DoubleArray" -> "double[]"
                        "kotlin.FloatArray" -> "float[]"
                        "kotlin.BooleanArray" -> "boolean[]"
                        "kotlin.ShortArray" -> "short[]"
                        "kotlin.ByteArray" -> "byte[]"
                        "kotlin.CharArray" -> "char[]"
                        "kotlin.Array" -> {
                            val arg = expanded.typeArguments.firstOrNull()?.type
                            return if (arg != null) "${mapTypeToJava(arg, true)}[]" else "java.lang.Object[]"
                        }
                        else -> fqn
                    }
                    if (primitiveOrMapped.endsWith("[]") || expanded.typeArguments.isEmpty() || (fqn.startsWith("kotlin.") && !primitiveOrMapped.contains('.'))) {
                        return primitiveOrMapped
                    }
                    if (expanded.typeArguments.isNotEmpty() && !primitiveOrMapped.endsWith("[]")) {
                        val args = expanded.typeArguments.joinToString(", ") { proj ->
                            when (proj) {
                                is KaTypeArgumentWithVariance -> mapTypeToJava(proj.type, true)
                                else -> "?"
                            }
                        }
                        return "$primitiveOrMapped<$args>"
                    }
                    return primitiveOrMapped
                }
                return "java.lang.Object"
            }

            fun renderTypeParams(params: List<KaTypeParameterSymbol>): String {
                if (params.isEmpty()) return ""
                return "<" + params.joinToString(", ") { tp ->
                    val name = tp.name.asString()
                    val bounds = tp.upperBounds
                        .map { mapTypeToJava(it, true) }
                        .filter { it != "java.lang.Object" && it != "Object" }
                        .distinct()
                    if (bounds.isEmpty()) name else "$name extends ${bounds.joinToString(" & ")}"
                } + ">"
            }

            fun renderMethod(
                fn: KaNamedFunctionSymbol,
                isStatic: Boolean,
                isInterface: Boolean,
                indent: String
            ): String {
                val fnName = fn.name.asString()
                val tp = renderTypeParams(fn.typeParameters)
                val tpPrefix = if (tp.isEmpty()) "" else "$tp "
                val retType = mapTypeToJava(fn.returnType, false)
                val params = fn.valueParameters.mapIndexed { idx, p ->
                    val pType = mapTypeToJava(p.returnType, false)
                    val pName = p.name.asString().ifBlank { "arg$idx" }
                    if (p.isVararg) "$pType... $pName" else "$pType $pName"
                }.joinToString(", ")
                return if (isInterface && !isStatic) {
                    "${indent}${tpPrefix}$retType $fnName($params);"
                } else {
                    val mod = if (isStatic) "public static " else "public "
                    "${indent}${mod}${tpPrefix}$retType $fnName($params) { throw new RuntimeException(\"Stub\"); }"
                }
            }

            fun propertyAccessorName(prefix: String, propName: String): String {
                if (propName.isEmpty()) return prefix
                return if (prefix == "get" && propName.startsWith("is") && propName.length > 2 && propName[2].isUpperCase()) {
                    propName
                } else {
                    prefix + propName.replaceFirstChar { it.uppercaseChar() }
                }
            }

            fun renderPropertyAccessors(
                prop: KaPropertySymbol,
                isStatic: Boolean,
                isInterface: Boolean,
                indent: String,
                linesOut: MutableMap<String, Int>,
                outList: MutableList<String>
            ) {
                val propName = prop.name.asString()
                val propLine = lineOf(prop.psi)
                val jType = mapTypeToJava(prop.returnType, false)
                linesOut.putIfAbsent(propName, propLine)
                val isConst = (prop as? KaKotlinPropertySymbol)?.isConst == true
                if (isConst || hasAnnotationFqn(prop, "kotlin.jvm.JvmField")) {
                    val staticMod = if (isStatic || isConst) "static " else ""
                    val finalMod = if (prop.isVal || isConst) "final " else ""
                    val initVal = if (prop.isVal || isConst) " = ${defaultJavaLiteral(jType)}" else ""
                    outList.add("${indent}public ${staticMod}${finalMod}$jType $propName$initVal;")
                    return
                }
                val getter = propertyAccessorName("get", propName)
                linesOut.putIfAbsent(getter, propLine)
                if (isInterface && !isStatic) {
                    outList.add("${indent}$jType $getter();")
                } else {
                    val mod = if (isStatic) "public static " else "public "
                    outList.add("${indent}${mod}$jType $getter() { throw new RuntimeException(\"Stub\"); }")
                }
                if (!prop.isVal) {
                    val setter = propertyAccessorName("set", propName)
                    linesOut.putIfAbsent(setter, propLine)
                    if (isInterface && !isStatic) {
                        outList.add("${indent}void $setter($jType value);")
                    } else {
                        val mod = if (isStatic) "public static " else "public "
                        outList.add("${indent}${mod}void $setter($jType value) { throw new RuntimeException(\"Stub\"); }")
                    }
                }
            }

            fun renderNestedType(
                nested: KtClassOrObject,
                indent: String,
                linesOut: MutableMap<String, Int>,
                outList: MutableList<String>
            ) {
                val nCls = nested.symbol as? KaNamedClassSymbol ?: return
                if (!isJvmVisible(nCls.visibility)) return
                val nName = nCls.name.asString()
                val nIsInterface = nCls.classKind == KaClassKind.INTERFACE
                val nIsEnum = nCls.classKind == KaClassKind.ENUM_CLASS
                val nIsObject = nCls.classKind == KaClassKind.OBJECT
                val nIsInner = nCls.isInner
                linesOut.putIfAbsent(nName, lineOf(nested))
                val kindKw = when {
                    nIsInterface -> "interface"
                    nIsEnum -> "enum"
                    else -> "class"
                }
                val staticMod = if (!nIsInner && !nIsInterface && !nIsEnum) "static " else ""
                val abstractMod = if (!nIsInterface && !nIsEnum && nCls.modality == KaSymbolModality.ABSTRACT) "abstract " else ""
                val nSb = StringBuilder()
                nSb.append("${indent}public ${staticMod}${abstractMod}$kindKw $nName${renderTypeParams(nCls.typeParameters)} {\n")
                if (nIsEnum) {
                    val entries = nCls.declaredMemberScope.callables
                        .filterIsInstance<KaEnumEntrySymbol>()
                        .map { it.name.asString() }
                        .toList()
                    nSb.append("${indent}    ").append(if (entries.isNotEmpty()) entries.joinToString(", ") else "").append(";\n")
                }
                if (nIsObject) {
                    nSb.append("${indent}    public static final $nName INSTANCE = new $nName();\n")
                }
                val nMembers = mutableListOf<String>()
                for (m in nCls.declaredMemberScope.callables) {
                    if (!isJvmVisible(m.visibility)) continue
                    val objStatic = nIsObject && hasAnnotationFqn(m, "kotlin.jvm.JvmStatic")
                    when (m) {
                        is KaNamedFunctionSymbol -> {
                            if (m.receiverParameter != null) continue
                            linesOut.putIfAbsent(m.name.asString(), lineOf(m.psi))
                            nMembers.add(renderMethod(m, objStatic, nIsInterface, "$indent    "))
                        }
                        is KaPropertySymbol -> {
                            if (m.receiverParameter != null) continue
                            renderPropertyAccessors(m, objStatic, nIsInterface, "$indent    ", linesOut, nMembers)
                        }
                        else -> {}
                    }
                }
                for (child in nested.declarations) {
                    if (child is KtClassOrObject && !(child is org.jetbrains.kotlin.psi.KtObjectDeclaration && child.isCompanion())) {
                        renderNestedType(child, "$indent    ", linesOut, nMembers)
                    }
                }
                for (m in nMembers) {
                    nSb.append(m).append("\n")
                }
                nSb.append("${indent}}")
                outList.add(nSb.toString())
            }

            for (decl in ktFile.declarations) {
                when (decl) {
                    is KtClassOrObject -> {
                        val cls = decl.symbol as? KaNamedClassSymbol ?: continue
                        if (!isJvmVisible(cls.visibility)) continue
                        val clsName = cls.name.asString()
                        val fqn = if (pkg.isEmpty()) clsName else "$pkg.$clsName"
                        val isInterface = cls.classKind == KaClassKind.INTERFACE
                        val isEnum = cls.classKind == KaClassKind.ENUM_CLASS
                        val isObject = cls.classKind == KaClassKind.OBJECT
                        val memberLines = LinkedHashMap<String, Int>()
                        memberLines[clsName] = lineOf(decl)

                        val sb = StringBuilder()
                        if (pkg.isNotEmpty()) sb.append("package ").append(pkg).append(";\n\n")
                        val tp = renderTypeParams(cls.typeParameters)
                        val kindKw = when {
                            isInterface -> "interface"
                            isEnum -> "enum"
                            else -> "class"
                        }
                        val abstractPrefix = if (!isInterface && !isEnum && cls.modality == KaSymbolModality.ABSTRACT) "abstract " else ""
                        sb.append("public ").append(abstractPrefix).append(kindKw).append(" ").append(clsName).append(tp)

                        val superInterfaces = mutableListOf<String>()
                        var superClass: String? = null
                        for (st in cls.superTypes) {
                            val stCls = st.expandedSymbol ?: continue
                            val stFqn = stCls.classId?.asFqNameString() ?: continue
                            if (stFqn == "kotlin.Any" || stFqn == "java.lang.Object" || stFqn == "kotlin.Enum") continue
                            val mapped = mapTypeToJava(st, true)
                            if (stCls.classKind == KaClassKind.INTERFACE) {
                                superInterfaces.add(mapped)
                            } else if (!isInterface && !isEnum && superClass == null) {
                                superClass = mapped
                            }
                        }
                        if (superClass != null) sb.append(" extends ").append(superClass)
                        if (superInterfaces.isNotEmpty()) {
                            sb.append(if (isInterface) " extends " else " implements ")
                                .append(superInterfaces.joinToString(", "))
                        }
                        sb.append(" {\n")

                        if (isEnum) {
                            val entries = cls.declaredMemberScope.callables
                                .filterIsInstance<KaEnumEntrySymbol>()
                                .map { it.name.asString() }
                                .toList()
                            if (entries.isNotEmpty()) {
                                sb.append("    ").append(entries.joinToString(", ")).append(";\n")
                            } else {
                                sb.append("    ;\n")
                            }
                        }
                        if (isObject) {
                            sb.append("    public static final ").append(clsName).append(" INSTANCE = new ").append(clsName).append("();\n")
                        }

                        if (!isInterface && !isEnum && !isObject) {
                            for (ctor in cls.declaredMemberScope.constructors) {
                                if (!isJvmVisible(ctor.visibility)) continue
                                val params = ctor.valueParameters.mapIndexed { idx, p ->
                                    val pType = mapTypeToJava(p.returnType, false)
                                    val pName = p.name.asString().ifBlank { "arg$idx" }
                                    if (p.isVararg) "$pType... $pName" else "$pType $pName"
                                }.joinToString(", ")
                                sb.append("    public ").append(clsName).append("(").append(params).append(") {}\n")
                            }
                        }

                        val renderedMembers = mutableListOf<String>()
                        for (member in cls.declaredMemberScope.callables) {
                            if (!isJvmVisible(member.visibility)) continue
                            val objectJvmStatic = isObject && hasAnnotationFqn(member, "kotlin.jvm.JvmStatic")
                            when (member) {
                                is KaNamedFunctionSymbol -> {
                                    if (member.receiverParameter != null) continue
                                    memberLines.putIfAbsent(member.name.asString(), lineOf(member.psi))
                                    renderedMembers.add(renderMethod(member, objectJvmStatic, isInterface, "    "))
                                }
                                is KaPropertySymbol -> {
                                    if (member.receiverParameter != null) continue
                                    renderPropertyAccessors(member, objectJvmStatic, isInterface, "    ", memberLines, renderedMembers)
                                }
                                else -> {}
                            }
                        }

                        cls.companionObject?.let { comp ->
                            if (isJvmVisible(comp.visibility)) {
                                val compName = comp.name.asString()
                                val compMembers = mutableListOf<String>()
                                for (cm in comp.declaredMemberScope.callables) {
                                    if (!isJvmVisible(cm.visibility)) continue
                                    val jvmStatic = hasAnnotationFqn(cm, "kotlin.jvm.JvmStatic")
                                    when (cm) {
                                        is KaNamedFunctionSymbol -> {
                                            if (cm.receiverParameter != null) continue
                                            memberLines.putIfAbsent(cm.name.asString(), lineOf(cm.psi))
                                            compMembers.add(renderMethod(cm, false, false, "        "))
                                            if (jvmStatic) {
                                                renderedMembers.add(renderMethod(cm, true, false, "    "))
                                            }
                                        }
                                        is KaPropertySymbol -> {
                                            if (cm.receiverParameter != null) continue
                                            renderPropertyAccessors(cm, false, false, "        ", memberLines, compMembers)
                                            if (jvmStatic) {
                                                renderPropertyAccessors(cm, true, false, "    ", memberLines, renderedMembers)
                                            }
                                        }
                                        else -> {}
                                    }
                                }
                                renderedMembers.add("    public static final $compName $compName = new $compName();")
                                val compSb = StringBuilder()
                                compSb.append("    public static final class ").append(compName).append(" {\n")
                                for (m in compMembers) compSb.append(m).append("\n")
                                compSb.append("    }")
                                renderedMembers.add(compSb.toString())
                            }
                        }

                        for (nestedDecl in decl.declarations) {
                            if (nestedDecl is KtClassOrObject && nestedDecl !is org.jetbrains.kotlin.psi.KtObjectDeclaration) {
                                renderNestedType(nestedDecl, "    ", memberLines, renderedMembers)
                            } else if (nestedDecl is org.jetbrains.kotlin.psi.KtObjectDeclaration && !nestedDecl.isCompanion()) {
                                renderNestedType(nestedDecl, "    ", memberLines, renderedMembers)
                            }
                        }

                        for (m in renderedMembers) {
                            sb.append(m).append("\n")
                        }
                        sb.append("}\n")
                        out.add(K2JavaStub(fqn, pkg, sb.toString(), memberLines))
                    }
                    is KtNamedFunction -> {
                        val fn = decl.symbol as? KaNamedFunctionSymbol ?: continue
                        if (!isJvmVisible(fn.visibility)) continue
                        if (fn.receiverParameter != null) continue
                        facadeLines.putIfAbsent(fn.name.asString(), lineOf(decl))
                        topLevelMembers.add(renderMethod(fn, true, false, "    "))
                    }
                    is KtProperty -> {
                        val prop = decl.symbol as? KaPropertySymbol ?: continue
                        if (!isJvmVisible(prop.visibility)) continue
                        if (prop.receiverParameter != null) continue
                        renderPropertyAccessors(prop, true, false, "    ", facadeLines, topLevelMembers)
                    }
                }
            }

            if (topLevelMembers.isNotEmpty()) {
                val facadeName = resolveFileJvmName()
                val fqn = if (pkg.isEmpty()) facadeName else "$pkg.$facadeName"
                val sb = StringBuilder()
                if (pkg.isNotEmpty()) sb.append("package ").append(pkg).append(";\n\n")
                sb.append("public final class ").append(facadeName).append(" {\n")
                for (m in topLevelMembers) {
                    sb.append(m).append("\n")
                }
                sb.append("}\n")
                out.add(K2JavaStub(fqn, pkg, sb.toString(), facadeLines))
            }
            out
        }
    }

    /**
     * Collects semantic tokens matching {@code KotlinCompilerEngine.SEMANTIC_LEGEND}.
     */
    fun collectSemanticTokens(filePath: Path, unsavedContent: String?): List<K2SemanticToken> {
        return withAnalyzedFile(filePath, unsavedContent, emptyList()) { ktFile ->
            val tokens = mutableListOf<K2SemanticToken>()
            ktFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    when (element) {
                        is KtAnnotationEntry -> {
                            val r = element.calleeExpression?.textRange
                            if (r != null) tokens.add(K2SemanticToken(r.startOffset, r.endOffset, 10, 0))
                        }
                        is KtClassOrObject -> {
                            val r = element.nameIdentifier?.textRange
                            if (r != null) {
                                val kind = when {
                                    element is KtClass && element.isInterface() -> 2
                                    element is KtClass && element.isEnum() -> 3
                                    else -> 1
                                }
                                tokens.add(K2SemanticToken(r.startOffset, r.endOffset, kind, 1))
                            }
                        }
                        is KtTypeParameter -> {
                            val r = element.nameIdentifier?.textRange
                            if (r != null) tokens.add(K2SemanticToken(r.startOffset, r.endOffset, 4, 1))
                        }
                        is KtNamedFunction -> {
                            val r = element.nameIdentifier?.textRange
                            if (r != null) {
                                val mods = if (element.isTopLevel) (1 or 2) else 1
                                tokens.add(K2SemanticToken(r.startOffset, r.endOffset, 5, mods))
                            }
                        }
                        is KtProperty -> {
                            val r = element.nameIdentifier?.textRange
                            if (r != null) {
                                val mods = 1 or (if (element.isVar) 0 else 4) or (if (element.isTopLevel) 2 else 0)
                                val kind = if (element.isLocal) 7 else 6
                                tokens.add(K2SemanticToken(r.startOffset, r.endOffset, kind, mods))
                            }
                        }
                        is KtParameter -> {
                            val r = element.nameIdentifier?.textRange
                            if (r != null) tokens.add(K2SemanticToken(r.startOffset, r.endOffset, 8, 1))
                        }
                        is KtNameReferenceExpression -> {
                            val r = element.textRange
                            val sym = element.references
                                .filterIsInstance<KtReference>()
                                .flatMap { it.resolveToSymbols() }
                                .firstOrNull()
                            if (sym != null && r != null) {
                                classifyReferenceToken(sym)?.let { (kind, mods) ->
                                    tokens.add(K2SemanticToken(r.startOffset, r.endOffset, kind, mods))
                                }
                            }
                        }
                    }
                    super.visitElement(element)
                }
            })
            tokens
        }
    }

    /**
     * Resolves signature help for the enclosing {@link KtCallExpression} at {@code offset}.
     */
    @OptIn(KaExperimentalApi::class)
    fun signatureHelpAt(filePath: Path, unsavedContent: String?, offset: Int): Optional<K2SignatureHelp> {
        return withAnalyzedFile(filePath, unsavedContent, Optional.empty()) { ktFile ->
            val clamped = (offset - 1).coerceIn(0, (ktFile.textLength - 1).coerceAtLeast(0))
            val leaf = ktFile.findElementAt(clamped) ?: return@withAnalyzedFile Optional.empty()
            val call = PsiTreeUtil.getParentOfType(leaf, KtCallExpression::class.java, false)
                ?: return@withAnalyzedFile Optional.empty()
            val callee = call.calleeExpression as? KtReferenceExpression
                ?: return@withAnalyzedFile Optional.empty()

            val functions = callee.references
                .filterIsInstance<KtReference>()
                .flatMap { it.resolveToSymbols() }
                .filterIsInstance<KaFunctionSymbol>()
            if (functions.isEmpty()) {
                return@withAnalyzedFile Optional.empty()
            }

            var activeParam = 0
            val argList = call.valueArgumentList
            if (argList != null) {
                for (arg in argList.arguments) {
                    if (arg.textRange.endOffset < offset) {
                        activeParam++
                    }
                }
            }

            val signatures = functions.map { fn ->
                val fnName = when (fn) {
                    is KaNamedFunctionSymbol -> fn.name.asString()
                    is KaConstructorSymbol -> fn.containingClassId?.shortClassName?.asString() ?: "<init>"
                    else -> "invoke"
                }
                val params = fn.valueParameters.map { p ->
                    val typeText = p.returnType.render(KaTypeRendererForSource.WITH_SHORT_NAMES, Variance.INVARIANT)
                    "${p.name.asString()}: $typeText"
                }
                val label = "$fnName(${params.joinToString(", ")})"
                K2SignatureHelp.Signature(label, params)
            }.distinctBy { it.label }

            val maxParams = functions.first().valueParameters.size
            val clampedParam = activeParam.coerceIn(0, (maxParams - 1).coerceAtLeast(0))
            Optional.of(K2SignatureHelp(signatures, clampedParam))
        }
    }

    /**
     * Collects parameter-name and inferred-type inlay hints for a Kotlin file using K2 Analysis API.
     */
    @OptIn(KaExperimentalApi::class)
    fun collectInlayHints(filePath: Path, unsavedContent: String?): List<K2InlayHint> {
        return collectInlayHints(filePath, unsavedContent, 0, Int.MAX_VALUE, ParameterHintPolicy.MODE_LITERALS)
    }

    @OptIn(KaExperimentalApi::class)
    fun collectInlayHints(
        filePath: Path,
        unsavedContent: String?,
        startOffset: Int,
        endOffset: Int
    ): List<K2InlayHint> {
        return collectInlayHints(filePath, unsavedContent, startOffset, endOffset, ParameterHintPolicy.MODE_LITERALS)
    }

    @OptIn(KaExperimentalApi::class)
    fun collectInlayHints(
        filePath: Path,
        unsavedContent: String?,
        startOffset: Int,
        endOffset: Int,
        parameterNamesMode: String?
    ): List<K2InlayHint> {
        val normalizedMode = ParameterHintPolicy.normalizeMode(parameterNamesMode)
        val parameterHintsEnabled = normalizedMode != ParameterHintPolicy.MODE_NONE
        val literalsOnly = normalizedMode == ParameterHintPolicy.MODE_LITERALS
        return withAnalyzedFile(filePath, unsavedContent, emptyList()) { ktFile ->
            val hints = mutableListOf<K2InlayHint>()
            val emittedParamOffsets = HashSet<Int>()
            ktFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    val tr = element.textRange
                    if (tr != null && (tr.endOffset < startOffset || tr.startOffset > endOffset)) {
                        return
                    }
                    if (element is KtCallExpression && parameterHintsEnabled) {
                        if (PsiTreeUtil.getParentOfType(element, KtAnnotationEntry::class.java, false) == null) {
                            collectCallParameterHints(element, normalizedMode, literalsOnly, emittedParamOffsets, hints)
                        }
                    } else if (element is KtProperty
                        && element.hasInitializer()
                        && element.typeReference == null
                        && element.nameIdentifier != null
                    ) {
                        val typeStr = element.returnType.render(
                            KaTypeRendererForSource.WITH_SHORT_NAMES,
                            Variance.INVARIANT
                        )
                        if (typeStr.isNotBlank() && !typeStr.contains("ERROR") && !typeStr.contains("Error")) {
                            hints.add(
                                K2InlayHint(
                                    element.nameIdentifier!!.textRange.endOffset,
                                    ": $typeStr",
                                    "TYPE"
                                )
                            )
                        }
                    }
                    super.visitElement(element)
                }
            })
            hints
        }
    }

    private fun KaSession.collectCallParameterHints(
        element: KtCallExpression,
        normalizedMode: String,
        literalsOnly: Boolean,
        emittedParamOffsets: MutableSet<Int>,
        hints: MutableList<K2InlayHint>
    ) {
        val argList = element.valueArgumentList ?: return
        val args = argList.arguments
        if (args.isEmpty()) return

        val resolvedCall = runCatching { element.resolveToCall()?.successfulFunctionCallOrNull() }.getOrNull()
        if (resolvedCall != null) {
            val fn = resolvedCall.signature.symbol
            val params = fn.valueParameters
            if (params.isEmpty()) return
            val isConstructor = fn is KaConstructorSymbol
            val methodName = (fn as? KaNamedFunctionSymbol)?.name?.asString() ?: ""
            val argMapping = resolvedCall.valueArgumentMapping
            var fallbackNamesLoaded = false
            var fallbackNames: List<String>? = null
            val seenVarargParams = HashSet<KaValueParameterSymbol>()

            for (arg in args) {
                if (arg.isNamed()) continue
                val argExpr = arg.getArgumentExpression() ?: continue
                if (literalsOnly && !isKotlinLiteralArgument(argExpr)) continue
                val paramSig = argMapping[argExpr] ?: continue
                val paramSym = paramSig.symbol
                if (paramSym.isVararg && !seenVarargParams.add(paramSym)) {
                    continue
                }
                var pName = paramSym.name.asString()
                if (ParameterHintPolicy.isSyntheticParameterName(pName)) {
                    if (!fallbackNamesLoaded) {
                        fallbackNames = resolveJavaParameterNames(fn, params.size)
                        fallbackNamesLoaded = true
                    }
                    val paramIdx = params.indexOf(paramSym)
                    if (paramIdx >= 0 && fallbackNames != null && paramIdx < fallbackNames.size) {
                        val recovered = fallbackNames[paramIdx]
                        if (!recovered.isNullOrBlank()) {
                            pName = recovered
                        }
                    }
                }
                if (ParameterHintPolicy.shouldSuppressForCall(normalizedMode, methodName, params.size, pName, isConstructor)) {
                    continue
                }
                if (ParameterHintPolicy.isSameNameArgument(extractKotlinArgumentIdentifier(argExpr), pName)) {
                    continue
                }
                val hintOffset = arg.textRange.startOffset
                if (emittedParamOffsets.add(hintOffset)) {
                    val label = if (paramSym.isVararg) "...$pName =" else "$pName ="
                    hints.add(K2InlayHint(hintOffset, label, "PARAMETER"))
                }
            }
            return
        }

        // Fallback for partially incomplete calls: only when no named arguments are mixed in
        if (args.any { it.isNamed() }) return
        val callee = element.calleeExpression as? KtReferenceExpression ?: return
        val fn = callee.references
            .filterIsInstance<KtReference>()
            .firstNotNullOfOrNull { it.resolveToSymbol() as? KaFunctionSymbol } ?: return
        val params = fn.valueParameters
        if (params.isEmpty()) return
        val isConstructor = fn is KaConstructorSymbol
        val methodName = (fn as? KaNamedFunctionSymbol)?.name?.asString() ?: ""
        var fallbackNamesLoaded = false
        var fallbackNames: List<String>? = null
        val count = minOf(params.size, args.size)
        for (i in 0 until count) {
            val arg = args[i]
            val argExpr = arg.getArgumentExpression() ?: continue
            if (literalsOnly && !isKotlinLiteralArgument(argExpr)) continue
            var pName = params[i].name.asString()
            if (ParameterHintPolicy.isSyntheticParameterName(pName)) {
                if (!fallbackNamesLoaded) {
                    fallbackNames = resolveJavaParameterNames(fn, params.size)
                    fallbackNamesLoaded = true
                }
                if (fallbackNames != null && i < fallbackNames.size) {
                    val recovered = fallbackNames[i]
                    if (!recovered.isNullOrBlank()) {
                        pName = recovered
                    }
                }
            }
            if (ParameterHintPolicy.shouldSuppressForCall(normalizedMode, methodName, params.size, pName, isConstructor)) {
                continue
            }
            if (ParameterHintPolicy.isSameNameArgument(extractKotlinArgumentIdentifier(argExpr), pName)) {
                continue
            }
            val hintOffset = arg.textRange.startOffset
            if (emittedParamOffsets.add(hintOffset)) {
                val label = if (params[i].isVararg) "...$pName =" else "$pName ="
                hints.add(K2InlayHint(hintOffset, label, "PARAMETER"))
            }
        }
    }

    private fun resolveJavaParameterNames(fn: KaFunctionSymbol, expectedCount: Int): List<String>? {
        val psiMethod = runCatching { fn.psi as? PsiMethod }.getOrNull() ?: return null
        val vFile = runCatching {
            psiMethod.containingClass?.containingFile?.virtualFile ?: psiMethod.containingFile?.virtualFile
        }.getOrNull()
        // Only trust PSI parameter names directly for real .java source files; compiled .class ClsParameterImpl
        // fabricates placeholder names (e.g. `p`, `var1`, `x0`) when bytecode has no debug info.
        if (vFile == null || !vFile.name.endsWith(".class")) {
            val psiParams = psiMethod.parameterList.parameters
            if (psiParams.size == expectedCount) {
                val direct = psiParams.map { it.name }
                if (direct.none { ParameterHintPolicy.isSyntheticParameterName(it) }) {
                    return direct
                }
            }
            return null
        }
        val cacheKey = vFile.path
        if (bytecodeParamNamesCache.size > MAX_BYTECODE_PARAM_CACHE) {
            bytecodeParamNamesCache.clear()
            sourceLoadedParamClasses.clear()
        }
        val parsed = bytecodeParamNamesCache.computeIfAbsent(cacheKey) {
            val map = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
            runCatching { BytecodeParameterNameParser.parse(vFile.contentsToByteArray()) }
                .onSuccess { map.putAll(it) }
                .onFailure { System.err.println("[kb-kotlin-k2] Bytecode parameter parse failed for $cacheKey: ${it.message}") }
            map
        }
        val methodName = if (psiMethod.isConstructor) "<init>" else psiMethod.name
        val paramDescPrefix = buildPsiMethodParamDescriptorPrefix(psiMethod)
        val fromBytecode = BytecodeParameterNameParser.lookup(parsed, methodName, paramDescPrefix, expectedCount)
        if (fromBytecode != null) {
            return fromBytecode
        }

        // Interface abstract methods have no LocalVariableTable even when default/static methods on the same
        // interface do: lazily load real -sources.jar / JDK src.zip (never decompile).
        val simpleName = if (psiMethod.isConstructor) {
            psiMethod.containingClass?.name ?: methodName
        } else {
            methodName
        }
        val typedSourceKey = buildPsiTypedSourceKey(simpleName, psiMethod)
        parsed[typedSourceKey]?.let { if (it.size == expectedCount) return it }
        parsed["$simpleName#$expectedCount"]?.let { if (it.size == expectedCount) return it }

        if (sourceLoadedParamClasses.add(cacheKey)) {
            val realSrc = readRealJavaSourceForVirtualClass(vFile.path)
            if (realSrc != null) {
                parsed.putAll(SourceParameterNameParser.parse(realSrc))
            }
            parsed[typedSourceKey]?.let { if (it.size == expectedCount) return it }
            parsed["$simpleName#$expectedCount"]?.let { if (it.size == expectedCount) return it }
        }
        return null
    }

    private fun buildPsiTypedSourceKey(simpleName: String, method: PsiMethod): String {
        val sb = StringBuilder(simpleName).append('(')
        val params = method.parameterList.parameters
        for (i in params.indices) {
            if (i > 0) sb.append(',')
            sb.append(SourceParameterNameParser.normalizeTypeName(params[i].type.presentableText))
        }
        sb.append(')')
        return sb.toString()
    }

    private fun readRealJavaSourceForVirtualClass(vPath: String): String? {
        val norm = vPath.replace('\\', '/')
        val bang = norm.indexOf("!/")
        if (bang <= 0) return null
        val entryPath = norm.substring(bang + 2)
        if (!entryPath.endsWith(".class")) return null

        // Case 1: JDK jrt image (e.g. `.../lib/modules!/modules/java.base/java/util/List.class`)
        val modulesMarker = "modules/"
        if (entryPath.startsWith(modulesMarker)) {
            val rest = entryPath.substring(modulesMarker.length)
            val slash = rest.indexOf('/')
            if (slash > 0) {
                val modName = rest.substring(0, slash)
                val relClass = rest.substring(slash + 1)
                val relJava = toOuterJavaEntryPath(relClass)
                val srcZip = listOf(
                    effectiveJdkHome.resolve("lib/src.zip"),
                    effectiveJdkHome.resolve("src.zip")
                ).firstOrNull { Files.isRegularFile(it) } ?: return null
                return readTextFromZip(srcZip, "$modName/$relJava") ?: readTextFromZip(srcZip, relJava)
            }
            return null
        }

        // Case 2: External JAR (`.../foo-1.0.jar!/com/example/Box.class`)
        val jarPathStr = norm.substring(0, bang).removePrefix("jar://").removePrefix("file://")
        val jarPath = runCatching { Path.of(jarPathStr).toAbsolutePath().normalize() }.getOrNull() ?: return null
        val relJava = toOuterJavaEntryPath(entryPath)

        // 2a. Companion `<name>-sources.jar` next to binary JAR
        val fileName = jarPath.fileName?.toString()
        if (fileName != null && fileName.endsWith(".jar")) {
            val companion = jarPath.resolveSibling(fileName.removeSuffix(".jar") + "-sources.jar")
            if (Files.isRegularFile(companion)) {
                readTextFromZip(companion, relJava)?.let { return it }
            }
        }
        // 2b. Attached workspace source JARs (e.g. Gradle cache hash directories)
        for (sj in sourceJars) {
            readTextFromZip(sj, relJava)?.let { return it }
        }
        return null
    }

    private fun toOuterJavaEntryPath(classEntryPath: String): String {
        val withoutExt = classEntryPath.removeSuffix(".class")
        val slash = withoutExt.lastIndexOf('/')
        val dollar = withoutExt.indexOf('$', startIndex = (slash + 1).coerceAtLeast(0))
        val outer = if (dollar > 0) withoutExt.substring(0, dollar) else withoutExt
        return "$outer.java"
    }

    private fun readTextFromZip(zipPath: Path, entryPath: String): String? {
        if (!Files.isRegularFile(zipPath)) return null
        return runCatching {
            java.util.jar.JarFile(zipPath.toFile()).use { jar ->
                val entry = jar.getJarEntry(entryPath) ?: return@use null
                jar.getInputStream(entry).use { it.readAllBytes().toString(java.nio.charset.StandardCharsets.UTF_8) }
            }
        }.onFailure {
            System.err.println("[kb-kotlin-k2] Failed to read $entryPath from $zipPath: ${it.message}")
        }.getOrNull()
    }

    private fun buildPsiMethodParamDescriptorPrefix(method: PsiMethod): String? {
        val sb = StringBuilder("(")
        for (p in method.parameterList.parameters) {
            val desc = psiTypeToJvmDescriptor(p.type) ?: return null
            sb.append(desc)
        }
        sb.append(')')
        return sb.toString()
    }

    private fun psiTypeToJvmDescriptor(type: PsiType): String? {
        return when (type) {
            is PsiPrimitiveType -> when (type.canonicalText) {
                "boolean" -> "Z"
                "byte" -> "B"
                "char" -> "C"
                "short" -> "S"
                "int" -> "I"
                "long" -> "J"
                "float" -> "F"
                "double" -> "D"
                "void" -> "V"
                else -> null
            }
            is PsiArrayType -> {
                val comp = psiTypeToJvmDescriptor(type.componentType) ?: return null
                "[$comp"
            }
            is PsiClassType -> {
                val resolved = runCatching { type.resolve() }.getOrNull()
                if (resolved != null) {
                    val binary = buildBinaryClassName(resolved) ?: return null
                    "L${binary.replace('.', '/')};"
                } else {
                    val raw = type.rawType().canonicalText
                    if (raw.isBlank() || raw.contains('<') || !raw.contains('.')) return null
                    "L${raw.replace('.', '/')};"
                }
            }
            else -> null
        }
    }

    private fun buildBinaryClassName(cls: PsiClass): String? {
        val containing = cls.containingClass
        if (containing != null) {
            val parent = buildBinaryClassName(containing) ?: return null
            val name = cls.name ?: return null
            return "$parent$$name"
        }
        return cls.qualifiedName
    }

    private fun isKotlinLiteralArgument(expr: KtExpression): Boolean {
        val unwrapped = unwrapKotlinParens(expr)
        if (unwrapped is KtConstantExpression) {
            return true
        }
        if (unwrapped is KtStringTemplateExpression) {
            return !unwrapped.hasInterpolation()
        }
        if (unwrapped is KtPrefixExpression) {
            val base = unwrapped.baseExpression ?: return false
            return isKotlinLiteralArgument(base)
        }
        if (unwrapped is KtClassLiteralExpression) {
            return true
        }
        if (unwrapped is KtDotQualifiedExpression
            && unwrapped.receiverExpression is KtClassLiteralExpression
            && (unwrapped.selectorExpression as? KtNameReferenceExpression)?.getReferencedName() == "java"
        ) {
            return true
        }
        return false
    }

    private fun extractKotlinArgumentIdentifier(expr: KtExpression): String? {
        val unwrapped = unwrapKotlinParens(expr)
        if (unwrapped is KtNameReferenceExpression) {
            return unwrapped.getReferencedName()
        }
        if (unwrapped is KtQualifiedExpression && unwrapped.receiverExpression !is KtClassLiteralExpression) {
            return (unwrapped.selectorExpression as? KtNameReferenceExpression)?.getReferencedName()
        }
        return null
    }

    private fun unwrapKotlinParens(expr: KtExpression): KtExpression {
        var cur = expr
        while (cur is KtParenthesizedExpression) {
            cur = cur.expression ?: break
        }
        return cur
    }

    private fun classifyReferenceToken(sym: KaSymbol): Pair<Int, Int>? = when (sym) {
        is KaPackageSymbol -> 0 to 0
        is KaEnumEntrySymbol -> 9 to 0
        is KaTypeParameterSymbol -> 4 to 0
        is KaClassSymbol -> {
            val kind = when (sym.classKind) {
                KaClassKind.INTERFACE -> 2
                KaClassKind.ENUM_CLASS -> 3
                KaClassKind.ANNOTATION_CLASS -> 10
                else -> 1
            }
            kind to 0
        }
        is KaTypeAliasSymbol -> 1 to 0
        is KaNamedFunctionSymbol -> {
            val mods = if (sym.location == KaSymbolLocation.TOP_LEVEL) 2 else 0
            5 to mods
        }
        is KaConstructorSymbol -> 1 to 0
        is KaPropertySymbol -> {
            val mods = (if (sym.isVal) 4 else 0) or (if (sym.location == KaSymbolLocation.TOP_LEVEL) 2 else 0)
            6 to mods
        }
        is KaValueParameterSymbol -> 8 to 0
        is KaLocalVariableSymbol -> 7 to (if (sym.isVal) 4 else 0)
        is KaVariableSymbol -> 7 to (if (sym.isVal) 4 else 0)
        else -> null
    }

    /**
     * Highlights all occurrences of the symbol at {@code offset} within the same Kotlin file.
     */
    fun documentHighlightsAt(filePath: Path, unsavedContent: String?, offset: Int): List<K2TextSpan> {
        val normPath = filePath.toAbsolutePath().normalize()
        return withAnalyzedFile(normPath, unsavedContent, emptyList()) { ktFile ->
            val target = findResolvableElement(ktFile, offset) ?: return@withAnalyzedFile emptyList()
            val targetKeys = resolveElementSymbols(target)
                .map { symbolMatchKey(it) }
                .filter { it.isNotEmpty() }
                .toSet()
            if (targetKeys.isEmpty()) return@withAnalyzedFile emptyList()

            val spans = mutableListOf<K2TextSpan>()
            collectMatchingSpansInFile(ktFile, normPath, targetKeys, true, spans)
            spans
        }
    }

    /**
     * Finds all references (and optionally declarations) across all indexed Kotlin files in the workspace.
     */
    @Suppress("DEPRECATION")
    fun findReferencesAt(
        filePath: Path,
        unsavedContent: String?,
        offset: Int,
        includeDeclaration: Boolean
    ): List<K2TextSpan> {
        val normPath = filePath.toAbsolutePath().normalize()
        synchronized(sessionLock) {
            if (closed) return emptyList()
            val targetKeys = withAnalyzedFile(normPath, unsavedContent, emptySet()) { ktFile ->
                val target = findResolvableElement(ktFile, offset) ?: return@withAnalyzedFile emptySet()
                resolveElementSymbols(target)
                    .map { symbolMatchKey(it) }
                    .filter { it.isNotEmpty() }
                    .toSet()
            }
            if (targetKeys.isEmpty()) return emptyList()

            val results = mutableListOf<K2TextSpan>()
            for ((path, indexedFile) in filesByPath) {
                if (path == normPath && unsavedContent != null) {
                    withAnalyzedFile(normPath, unsavedContent, Unit) { copyFile ->
                        collectMatchingSpansInFile(copyFile, path, targetKeys, includeDeclaration, results)
                    }
                } else {
                    analyze(indexedFile) {
                        collectMatchingSpansInFile(indexedFile, path, targetKeys, includeDeclaration, results)
                    }
                }
            }
            return results
        }
    }

    /**
     * Finds subclasses (for classes/interfaces) or overriding methods (for functions) across all indexed Kotlin files.
     */
    @Suppress("DEPRECATION")
    fun findImplementationsAt(filePath: Path, unsavedContent: String?, offset: Int): List<K2TextSpan> {
        val normPath = filePath.toAbsolutePath().normalize()
        synchronized(sessionLock) {
            if (closed) return emptyList()
            val targetInfo = withAnalyzedFile(normPath, unsavedContent, null) { ktFile ->
                val target = findResolvableElement(ktFile, offset) ?: return@withAnalyzedFile null
                val sym = resolveElementSymbols(target).firstOrNull() ?: return@withAnalyzedFile null
                when (sym) {
                    is KaClassSymbol -> Triple("CLASS", sym.classId, symbolMatchKey(sym))
                    is KaCallableSymbol -> Triple("CALLABLE", null, symbolMatchKey(sym))
                    else -> null
                }
            } ?: return emptyList()

            val (kind, targetClassId, targetKey) = targetInfo
            val results = mutableListOf<K2TextSpan>()

            for ((path, indexedFile) in filesByPath) {
                val targetUnsaved = if (path == normPath) unsavedContent else null
                withAnalyzedFile(path, targetUnsaved, Unit) { ktFile ->
                    if (kind == "CLASS" && targetClassId != null) {
                        val targetCls = findClass(targetClassId) ?: return@withAnalyzedFile
                        ktFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                            override fun visitElement(element: PsiElement) {
                                if (element is KtClassOrObject && element.nameIdentifier != null) {
                                    val cand = element.symbol as? KaClassSymbol
                                    if (cand != null && cand.classId != targetClassId && cand.isSubClassOf(targetCls)) {
                                        val r = element.nameIdentifier!!.textRange
                                        results.add(K2TextSpan(path, r.startOffset, r.endOffset, true))
                                    }
                                }
                                super.visitElement(element)
                            }
                        })
                    } else if (kind == "CALLABLE") {
                        ktFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                            override fun visitElement(element: PsiElement) {
                                if (element is KtNamedFunction && element.nameIdentifier != null) {
                                    val cand = element.symbol as? KaCallableSymbol
                                    if (cand != null && symbolMatchKey(cand) != targetKey) {
                                        val overrides = cand.allOverriddenSymbols.any { symbolMatchKey(it) == targetKey }
                                        if (overrides) {
                                            val r = element.nameIdentifier!!.textRange
                                            results.add(K2TextSpan(path, r.startOffset, r.endOffset, true))
                                        }
                                    }
                                }
                                super.visitElement(element)
                            }
                        })
                    }
                }
            }
            return results
        }
    }

    /**
     * Resolves the type declaration of the expression or declaration at {@code offset}.
     */
    fun typeDefinitionAt(filePath: Path, unsavedContent: String?, offset: Int): Optional<K2ResolvedSymbol> {
        val normPath = filePath.toAbsolutePath().normalize()
        return withAnalyzedFile(normPath, unsavedContent, Optional.empty()) { ktFile ->
            val textLen = ktFile.textLength
            if (textLen == 0) return@withAnalyzedFile Optional.empty()
            val clamped = offset.coerceIn(0, textLen - 1)
            val leaf = ktFile.findElementAt(clamped) ?: return@withAnalyzedFile Optional.empty()

            val expr = PsiTreeUtil.getParentOfType(leaf, KtExpression::class.java, false)
            var kaType = if (expr != null && expr !is KtDeclaration) expr.expressionType else null
            if (kaType == null) {
                val decl = (expr as? KtDeclaration)
                    ?: PsiTreeUtil.getParentOfType(leaf, KtDeclaration::class.java, false)
                if (decl != null) {
                    val sym = decl.symbol
                    if (sym is KaCallableSymbol) {
                        kaType = sym.returnType
                    }
                }
            }
            val classSym = kaType?.expandedSymbol ?: return@withAnalyzedFile Optional.empty()
            Optional.of(toResolvedSymbol(classSym))
        }
    }

    /**
     * Returns the exact identifier span if the cursor is on a renameable reference or declaration name.
     */
    fun prepareRenameAt(filePath: Path, unsavedContent: String?, offset: Int): Optional<K2TextSpan> {
        val normPath = filePath.toAbsolutePath().normalize()
        return withAnalyzedFile(normPath, unsavedContent, Optional.empty()) { ktFile ->
            val target = findResolvableElement(ktFile, offset) ?: return@withAnalyzedFile Optional.empty()
            val range = when (target) {
                is KtNamedDeclaration -> target.nameIdentifier?.textRange
                is KtReferenceExpression -> target.textRange
                else -> null
            } ?: return@withAnalyzedFile Optional.empty()
            Optional.of(K2TextSpan(normPath, range.startOffset, range.endOffset, target is KtNamedDeclaration))
        }
    }

    /**
     * Completes subpackages, package-level declarations, and class static/companion/nested members
     * after a qualified {@code import foo.bar.} prefix using K2 Analysis API.
     */
    @OptIn(KaExperimentalApi::class)
    fun completeImportQualifier(
        filePath: Path,
        unsavedContent: String?,
        qualifier: String,
        prefix: String
    ): List<K2ScopeCandidate> {
        val normPath = filePath.toAbsolutePath().normalize()
        val lowerPrefix = prefix.lowercase()
        val qualFq = runCatching { FqName(qualifier) }.getOrNull() ?: return emptyList()

        return withAnalyzedFile(normPath, unsavedContent, emptyList()) { _ ->
            val seen = LinkedHashSet<String>()
            val out = mutableListOf<K2ScopeCandidate>()

            fun addDecl(decl: KaDeclarationSymbol) {
                val name = (decl as? KaNamedSymbol)?.name?.asString() ?: return
                if (name.startsWith("<")) return
                if (lowerPrefix.isNotEmpty() && !name.lowercase().startsWith(lowerPrefix)) return
                if (!seen.add("SYM:$name")) return
                out.add(K2ScopeCandidate(name, symbolKind(decl), "$qualifier.$name"))
            }

            findPackage(qualFq)?.let { pkg ->
                val scope = pkg.packageScope
                for (subPkg in scope.getPackageSymbols { n ->
                    val s = n.asString()
                    !s.startsWith("<") && (lowerPrefix.isEmpty() || s.lowercase().startsWith(lowerPrefix))
                }) {
                    val shortName = subPkg.fqName.shortName().asString()
                    if (seen.add("PKG:$shortName")) {
                        out.add(K2ScopeCandidate(shortName, "PACKAGE", subPkg.fqName.asString()))
                    }
                }
                for (decl in scope.declarations) {
                    addDecl(decl)
                }
            }

            findClass(ClassId.topLevel(qualFq))?.let { cls ->
                for (decl in cls.staticMemberScope.declarations) addDecl(decl)
                if (cls.classKind == KaClassKind.OBJECT || cls.classKind == KaClassKind.ENUM_CLASS) {
                    for (decl in cls.memberScope.declarations) addDecl(decl)
                }
                if (cls is KaNamedClassSymbol) {
                    cls.companionObject?.let { comp ->
                        for (decl in comp.memberScope.declarations) addDecl(decl)
                    }
                }
            }

            out
        }
    }

    /**
     * Finds unimplemented abstract members on the enclosing {@link KtClassOrObject} at {@code offset}.
     */
    @OptIn(KaExperimentalApi::class)
    fun findMissingAbstractMembers(
        filePath: Path,
        unsavedContent: String?,
        offset: Int
    ): Optional<K2AbstractMembersResult> {
        val normPath = filePath.toAbsolutePath().normalize()
        return withAnalyzedFile(normPath, unsavedContent, Optional.empty()) { ktFile ->
            val textLen = ktFile.textLength
            if (textLen == 0) return@withAnalyzedFile Optional.empty()
            val clamped = offset.coerceIn(0, textLen - 1)
            val leaf = ktFile.findElementAt(clamped) ?: return@withAnalyzedFile Optional.empty()
            val targetClass = PsiTreeUtil.getParentOfType(leaf, KtClassOrObject::class.java, false)
                ?: return@withAnalyzedFile Optional.empty()
            val clsSym = targetClass.symbol as? KaClassSymbol ?: return@withAnalyzedFile Optional.empty()

            val implementedFunctions = targetClass.declarations
                .filterIsInstance<KtNamedFunction>()
                .mapNotNull { fn -> fn.name?.let { it to fn.valueParameters.size } }
                .toSet()
            val implementedProperties = targetClass.declarations
                .filterIsInstance<KtProperty>()
                .mapNotNull { it.name }
                .toSet()

            val stubs = StringBuilder()
            var count = 0
            for (member in clsSym.memberScope.callables) {
                if (member.modality != KaSymbolModality.ABSTRACT) continue
                val name = (member as? KaNamedSymbol)?.name?.asString() ?: continue
                when (member) {
                    is KaNamedFunctionSymbol -> {
                        if ((name to member.valueParameters.size) in implementedFunctions) continue
                        stubs.append("\n    override fun ").append(name).append("(")
                        val params = member.valueParameters
                        for (i in params.indices) {
                            if (i > 0) stubs.append(", ")
                            val p = params[i]
                            val pType = p.returnType.render(KaTypeRendererForSource.WITH_SHORT_NAMES, Variance.INVARIANT)
                            stubs.append(p.name.asString()).append(": ").append(pType)
                        }
                        stubs.append(")")
                        val ret = member.returnType.render(KaTypeRendererForSource.WITH_SHORT_NAMES, Variance.INVARIANT)
                        if (ret != "Unit") {
                            stubs.append(": ").append(ret)
                        }
                        stubs.append(" {\n        TODO(\"Not yet implemented\")\n    }\n")
                        count++
                    }
                    is KaPropertySymbol -> {
                        if (name in implementedProperties) continue
                        val pType = member.returnType.render(KaTypeRendererForSource.WITH_SHORT_NAMES, Variance.INVARIANT)
                        stubs.append("\n    override ")
                            .append(if (member.isVal) "val " else "var ")
                            .append(name).append(": ").append(pType)
                            .append("\n        get() = TODO(\"Not yet implemented\")\n")
                        if (!member.isVal) {
                            stubs.append("        set(value) = TODO(\"Not yet implemented\")\n")
                        }
                        count++
                    }
                }
            }
            if (count == 0) return@withAnalyzedFile Optional.empty()
            Optional.of(K2AbstractMembersResult(targetClass.textRange.endOffset, count, stubs.toString()))
        }
    }

    /**
     * Finds incoming callers of the {@link KtNamedFunction} at {@code offset} across all indexed Kotlin files.
     */
    @Suppress("DEPRECATION")
    fun findIncomingCallsAt(filePath: Path, unsavedContent: String?, offset: Int): List<K2CallHierarchyEdge> {
        val normPath = filePath.toAbsolutePath().normalize()
        synchronized(sessionLock) {
            if (closed) return emptyList()
            val targetKey = withAnalyzedFile(normPath, unsavedContent, null) { ktFile ->
                val clamped = offset.coerceIn(0, (ktFile.textLength - 1).coerceAtLeast(0))
                val leaf = ktFile.findElementAt(clamped) ?: return@withAnalyzedFile null
                val fn = PsiTreeUtil.getParentOfType(leaf, KtNamedFunction::class.java, false)
                    ?: return@withAnalyzedFile null
                symbolMatchKey(fn.symbol)
            } ?: return emptyList()
            if (targetKey.isEmpty()) return emptyList()

            val edges = mutableListOf<K2CallHierarchyEdge>()
            for ((path, _) in filesByPath) {
                val targetUnsaved = if (path == normPath) unsavedContent else null
                withAnalyzedFile(path, targetUnsaved, Unit) { ktFile ->
                    ktFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                        override fun visitElement(element: PsiElement) {
                            if (element is KtCallExpression) {
                                val callee = element.calleeExpression as? KtReferenceExpression
                                val matchesTarget = callee?.references
                                    ?.filterIsInstance<KtReference>()
                                    ?.flatMap { it.resolveToSymbols() }
                                    ?.any { symbolMatchKey(it) == targetKey } == true
                                if (matchesTarget) {
                                    val enclosing = PsiTreeUtil.getParentOfType(element, KtNamedFunction::class.java)
                                    val nameId = enclosing?.nameIdentifier
                                    if (enclosing != null && nameId != null) {
                                        edges.add(
                                            K2CallHierarchyEdge(
                                                "${enclosing.name}()",
                                                path,
                                                enclosing.textRange.startOffset,
                                                enclosing.textRange.endOffset,
                                                nameId.textRange.startOffset,
                                                nameId.textRange.endOffset,
                                                element.textRange.startOffset,
                                                element.textRange.endOffset
                                            )
                                        )
                                    }
                                }
                            }
                            super.visitElement(element)
                        }
                    })
                }
            }
            return edges
        }
    }

    /**
     * Finds outgoing callees invoked inside the {@link KtNamedFunction} at {@code offset}.
     */
    fun findOutgoingCallsAt(filePath: Path, unsavedContent: String?, offset: Int): List<K2CallHierarchyEdge> {
        val normPath = filePath.toAbsolutePath().normalize()
        return withAnalyzedFile(normPath, unsavedContent, emptyList()) { ktFile ->
            val clamped = offset.coerceIn(0, (ktFile.textLength - 1).coerceAtLeast(0))
            val leaf = ktFile.findElementAt(clamped) ?: return@withAnalyzedFile emptyList()
            val fn = PsiTreeUtil.getParentOfType(leaf, KtNamedFunction::class.java, false)
                ?: return@withAnalyzedFile emptyList()

            val edges = mutableListOf<K2CallHierarchyEdge>()
            fn.accept(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    if (element is KtCallExpression) {
                        val callee = element.calleeExpression as? KtReferenceExpression
                        val sym = callee?.references
                            ?.filterIsInstance<KtReference>()
                            ?.firstNotNullOfOrNull { it.resolveToSymbol() as? KaFunctionSymbol }
                        val declPsi = sym?.psi as? KtNamedFunction
                        val nameId = declPsi?.nameIdentifier
                        val declVPath = declPsi?.containingFile?.virtualFile?.path
                        if (declPsi != null && nameId != null && declVPath != null && !declVPath.contains("!/")) {
                            val targetPath = runCatching { Path.of(declVPath).toAbsolutePath().normalize() }.getOrNull()
                            if (targetPath != null) {
                                edges.add(
                                    K2CallHierarchyEdge(
                                        "${declPsi.name}()",
                                        targetPath,
                                        declPsi.textRange.startOffset,
                                        declPsi.textRange.endOffset,
                                        nameId.textRange.startOffset,
                                        nameId.textRange.endOffset,
                                        element.textRange.startOffset,
                                        element.textRange.endOffset
                                    )
                                )
                            }
                        }
                    }
                    super.visitElement(element)
                }
            })
            edges
        }
    }

    /**
     * Finds direct workspace supertypes of the {@link KtClassOrObject} at {@code offset}.
     */
    fun findSupertypesAt(filePath: Path, unsavedContent: String?, offset: Int): List<K2TypeHierarchyNode> {
        val normPath = filePath.toAbsolutePath().normalize()
        return withAnalyzedFile(normPath, unsavedContent, emptyList()) { ktFile ->
            val clamped = offset.coerceIn(0, (ktFile.textLength - 1).coerceAtLeast(0))
            val leaf = ktFile.findElementAt(clamped) ?: return@withAnalyzedFile emptyList()
            val co = PsiTreeUtil.getParentOfType(leaf, KtClassOrObject::class.java, false)
                ?: return@withAnalyzedFile emptyList()
            val cls = co.symbol as? KaClassSymbol ?: return@withAnalyzedFile emptyList()

            val parents = mutableListOf<K2TypeHierarchyNode>()
            for (st in cls.superTypes) {
                val parentSym = st.expandedSymbol ?: continue
                val pCo = parentSym.psi as? KtClassOrObject ?: continue
                val nameId = pCo.nameIdentifier ?: continue
                val vPath = resolvePsiFilePath(pCo.containingFile) ?: continue
                if (vPath.contains("!/")) continue
                val pPath = runCatching { Path.of(vPath).toAbsolutePath().normalize() }.getOrNull() ?: continue
                parents.add(
                    K2TypeHierarchyNode(
                        pCo.name ?: "",
                        pCo is KtClass && pCo.isInterface(),
                        pPath,
                        pCo.textRange.startOffset,
                        pCo.textRange.endOffset,
                        nameId.textRange.startOffset,
                        nameId.textRange.endOffset
                    )
                )
            }
            parents
        }
    }

    /**
     * Finds workspace subtypes of the {@link KtClassOrObject} at {@code offset} across all indexed Kotlin files.
     */
    @Suppress("DEPRECATION")
    fun findSubtypesAt(filePath: Path, unsavedContent: String?, offset: Int): List<K2TypeHierarchyNode> {
        val normPath = filePath.toAbsolutePath().normalize()
        synchronized(sessionLock) {
            if (closed) return emptyList()
            val targetClassId = withAnalyzedFile(normPath, unsavedContent, null) { ktFile ->
                val clamped = offset.coerceIn(0, (ktFile.textLength - 1).coerceAtLeast(0))
                val leaf = ktFile.findElementAt(clamped) ?: return@withAnalyzedFile null
                val co = PsiTreeUtil.getParentOfType(leaf, KtClassOrObject::class.java, false)
                    ?: return@withAnalyzedFile null
                (co.symbol as? KaClassSymbol)?.classId
            } ?: return emptyList()

            val subs = mutableListOf<K2TypeHierarchyNode>()
            for ((path, _) in filesByPath) {
                val targetUnsaved = if (path == normPath) unsavedContent else null
                withAnalyzedFile(path, targetUnsaved, Unit) { ktFile ->
                    val targetCls = findClass(targetClassId) ?: return@withAnalyzedFile
                    ktFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                        override fun visitElement(element: PsiElement) {
                            if (element is KtClassOrObject && element.nameIdentifier != null) {
                                val cand = element.symbol as? KaClassSymbol
                                if (cand != null && cand.classId != targetClassId && cand.isSubClassOf(targetCls)) {
                                    val nameId = element.nameIdentifier!!
                                    subs.add(
                                        K2TypeHierarchyNode(
                                            element.name ?: "",
                                            element is KtClass && element.isInterface(),
                                            path,
                                            element.textRange.startOffset,
                                            element.textRange.endOffset,
                                            nameId.textRange.startOffset,
                                            nameId.textRange.endOffset
                                        )
                                    )
                                }
                            }
                            super.visitElement(element)
                        }
                    })
                }
            }
            return subs
        }
    }

    /**
     * Organizes imports using K2 semantic resolution across all {@link KtReference}s (including operators,
     * infix calls, extension functions/properties, delegates, destructuring, constructors, aliases, and KDoc),
     * preserving only semantically used imports and sorting them deterministically.
     */
    fun organizeImports(filePath: Path, unsavedContent: String?): Optional<K2OrganizeImportsResult> {
        val normPath = filePath.toAbsolutePath().normalize()
        return withAnalyzedFile(normPath, unsavedContent, Optional.empty()) { ktFile ->
            val directives = ktFile.importDirectives
            if (directives.isEmpty()) {
                return@withAnalyzedFile Optional.empty()
            }

            val usedFqNames = HashSet<String>()
            val usedStarOwners = HashSet<String>()
            val usedSymbolKeys = HashSet<String>()
            val unresolvedRefNames = HashSet<String>()

            fun recordSymbol(sym: KaSymbol) {
                val key = symbolMatchKey(sym)
                if (key.isNotEmpty()) {
                    usedSymbolKeys.add(key)
                }
                when (sym) {
                    is KaConstructorSymbol -> {
                        val cid = sym.containingClassId
                        if (cid != null) {
                            usedFqNames.add(cid.asFqNameString())
                            usedStarOwners.add(cid.packageFqName.asString())
                            cid.outerClassId?.let { usedStarOwners.add(it.asFqNameString()) }
                        }
                    }
                    is KaClassLikeSymbol -> {
                        val cid = sym.classId
                        if (cid != null) {
                            usedFqNames.add(cid.asFqNameString())
                            usedStarOwners.add(cid.packageFqName.asString())
                            cid.outerClassId?.let { usedStarOwners.add(it.asFqNameString()) }
                        }
                    }
                    is KaCallableSymbol -> {
                        val cid = sym.callableId
                        if (cid != null) {
                            usedFqNames.add(cid.asSingleFqName().asString())
                            usedStarOwners.add(cid.packageName.asString())
                            cid.classId?.let { usedStarOwners.add(it.asFqNameString()) }
                        }
                        val fakeOrig = runCatching { sym.fakeOverrideOriginal }.getOrNull()
                        if (fakeOrig != null && fakeOrig !== sym) {
                            val origCid = fakeOrig.callableId
                            if (origCid != null) {
                                usedFqNames.add(origCid.asSingleFqName().asString())
                                usedStarOwners.add(origCid.packageName.asString())
                                origCid.classId?.let { usedStarOwners.add(it.asFqNameString()) }
                            }
                        }
                    }
                    is KaPackageSymbol -> {
                        usedFqNames.add(sym.fqName.asString())
                    }
                }
            }

            ktFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    if (element is KtImportList || element is KtImportDirective) {
                        return
                    }
                    val ktRefs = element.references.filterIsInstance<KtReference>()
                    if (ktRefs.isNotEmpty()) {
                        var resolvedAny = false
                        for (ref in ktRefs) {
                            val syms = runCatching { ref.resolveToSymbols() }.getOrDefault(emptyList())
                            if (syms.isNotEmpty()) {
                                resolvedAny = true
                                for (sym in syms) {
                                    recordSymbol(sym)
                                }
                            }
                        }
                        if (!resolvedAny && element is KtNameReferenceExpression) {
                            unresolvedRefNames.add(element.getReferencedName())
                        }
                    }
                    super.visitElement(element)
                }
            })

            val kept = java.util.TreeSet<String>()
            var firstOffset = Int.MAX_VALUE
            var lastOffset = -1
            for (imp in directives) {
                val range = imp.textRange
                firstOffset = minOf(firstOffset, range.startOffset)
                lastOffset = maxOf(lastOffset, range.endOffset)

                val fqName = imp.importedFqName?.asString() ?: continue
                if (imp.isAllUnder) {
                    if (fqName in usedStarOwners || unresolvedRefNames.isNotEmpty()) {
                        kept.add(imp.text.trim())
                    }
                    continue
                }

                var used = fqName in usedFqNames
                if (!used) {
                    val impRef = imp.importedReference
                    val refTarget = when (impRef) {
                        is KtDotQualifiedExpression -> impRef.selectorExpression as? KtReferenceExpression
                        is KtReferenceExpression -> impRef
                        else -> null
                    }
                    val impSymbols = refTarget?.references
                        ?.filterIsInstance<KtReference>()
                        ?.flatMap { runCatching { it.resolveToSymbols() }.getOrDefault(emptyList()) }
                        .orEmpty()
                    if (impSymbols.isNotEmpty()) {
                        used = impSymbols.any { symbolMatchKey(it) in usedSymbolKeys }
                    } else {
                        val effectiveName = imp.aliasName ?: imp.importedFqName?.shortName()?.asString()
                        if (effectiveName != null && effectiveName in unresolvedRefNames) {
                            used = true
                        }
                    }
                }
                if (used) {
                    kept.add(imp.text.trim())
                }
            }

            if (firstOffset == Int.MAX_VALUE || lastOffset < firstOffset) {
                return@withAnalyzedFile Optional.empty()
            }
            Optional.of(K2OrganizeImportsResult(firstOffset, lastOffset, kept.toList()))
        }
    }

    private fun KaSession.collectMatchingSpansInFile(
        ktFile: KtFile,
        path: Path,
        targetKeys: Set<String>,
        includeDeclaration: Boolean,
        out: MutableList<K2TextSpan>
    ) {
        ktFile.accept(object : PsiRecursiveElementWalkingVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element is KtReferenceExpression) {
                    val matched = element.references
                        .filterIsInstance<KtReference>()
                        .flatMap { it.resolveToSymbols() }
                        .any { symbolMatchKey(it) in targetKeys }
                    if (matched) {
                        val r = element.textRange
                        out.add(K2TextSpan(path, r.startOffset, r.endOffset, false))
                    }
                } else if (includeDeclaration && element is KtNamedDeclaration && element.nameIdentifier != null) {
                    val key = symbolMatchKey(element.symbol)
                    if (key in targetKeys) {
                        val r = element.nameIdentifier!!.textRange
                        out.add(K2TextSpan(path, r.startOffset, r.endOffset, true))
                    }
                }
                super.visitElement(element)
            }
        })
    }

    private fun KaSession.symbolMatchKey(symbol: KaSymbol): String {
        val canonical: KaSymbol = if (symbol is KaCallableSymbol) {
            runCatching { symbol.fakeOverrideOriginal }.getOrDefault(symbol)
        } else {
            symbol
        }
        val psi = runCatching { canonical.psi }.getOrNull()
        val vPath = runCatching { resolvePsiFilePath(psi?.containingFile) }.getOrNull()
        if (psi != null && vPath != null && !vPath.contains("!/")) {
            val nameOffset = runCatching {
                when (psi) {
                    is KtNamedDeclaration -> psi.nameIdentifier?.textOffset ?: psi.textOffset
                    is PsiNameIdentifierOwner -> psi.nameIdentifier?.textOffset ?: psi.textOffset
                    else -> psi.textOffset
                }
            }.getOrNull()
            if (nameOffset != null) {
                return "PSI:$vPath#$nameOffset"
            }
        }
        val fq = when (canonical) {
            is KaCallableSymbol -> canonical.callableId?.asSingleFqName()?.asString()
            is KaClassLikeSymbol -> canonical.classId?.asFqNameString()
            is KaPackageSymbol -> canonical.fqName.asString()
            else -> null
        } ?: return ""
        return "SYM:${symbolKind(canonical)}:$fq"
    }

    @Suppress("DEPRECATION")
    private fun <R> withAnalyzedFile(
        filePath: Path,
        unsavedContent: String?,
        defaultValue: R,
        cacheCopy: Boolean = true,
        action: KaSession.(KtFile) -> R
    ): R {
        synchronized(sessionLock) {
            if (closed) return defaultValue
            val normPath = filePath.toAbsolutePath().normalize()
            val original = findKtFile(normPath) ?: return defaultValue
            // Fast path: when unmodified (same text as indexed file on disk), analyze `original`
            // directly so K2 reuses its persistent FIR & symbol caches across all LSP requests.
            if (unsavedContent == null || unsavedContent == original.text) {
                return analyze(original) { action(original) }
            }
            // Reuse the dangling copy for repeated requests against the same unsaved buffer so
            // K2 doesn't re-parse and discard FIR caches on every scroll/hover/semanticTokens call.
            val copy = if (cacheCopy && cachedCopyPath == normPath && cachedCopyContent == unsavedContent && cachedCopyFile != null) {
                cachedCopyFile!!
            } else {
                val created = KtPsiFactory.contextual(original).createFile(original.name, unsavedContent)
                if (cacheCopy) {
                    cachedCopyPath = normPath
                    cachedCopyContent = unsavedContent
                    cachedCopyFile = created
                }
                created
            }
            activeCopyPath = normPath
            activeCopyFile = copy
            try {
                return analyze(copy) {
                    action(copy)
                }
            } finally {
                activeCopyPath = null
                activeCopyFile = null
            }
        }
    }

    private fun resolvePsiFilePath(psiFile: PsiFile?): String? {
        if (psiFile == null) return null
        if (psiFile === activeCopyFile && activeCopyPath != null) {
            return activeCopyPath.toString()
        }
        return psiFile.virtualFile?.path
    }

    override fun close() {
        synchronized(sessionLock) {
            if (!closed) {
                closed = true
                cachedCopyPath = null
                cachedCopyContent = null
                cachedCopyFile = null
                Disposer.dispose(disposable)
            }
        }
    }

    private fun findKtFile(filePath: Path): KtFile? =
    filesByPath[filePath.toAbsolutePath().normalize()]

    private fun findContextKtElement(ktFile: KtFile, offset: Int): KtElement? {
        val clamped = offset.coerceIn(0, (ktFile.textLength - 1).coerceAtLeast(0))
        val leaf = ktFile.findElementAt(clamped)
        ?: if (clamped > 0) ktFile.findElementAt(clamped - 1) else null
        return PsiTreeUtil.getParentOfType(leaf, KtElement::class.java, false) ?: ktFile
    }

    private fun findResolvableElement(ktFile: KtFile, offset: Int): KtElement? {
        val textLen = ktFile.textLength
        if (textLen == 0) return null
        val candidates = listOf(offset, offset - 1)
        .filter { it in 0 until textLen }
        .mapNotNull { ktFile.findElementAt(it) }

        for (leaf in candidates) {
            val refExpr = PsiTreeUtil.getParentOfType(leaf, KtNameReferenceExpression::class.java, false)
            ?: PsiTreeUtil.getParentOfType(leaf, KtReferenceExpression::class.java, false)
            if (refExpr != null) {
                return refExpr
            }
            val decl = PsiTreeUtil.getParentOfType(leaf, KtNamedDeclaration::class.java, false)
            if (decl != null && decl.nameIdentifier != null && decl.nameIdentifier!!.textRange.containsOffset(offset)) {
                return decl
            }
        }
        return null
    }

    private fun KaSession.resolveElementSymbols(element: KtElement): List<KaSymbol> {
        if (element is KtReferenceExpression) {
            val resolved = element.references
            .filterIsInstance<KtReference>()
            .flatMap { it.resolveToSymbols() }
            if (resolved.isNotEmpty()) {
                return resolved
            }
        }
        if (element is KtDeclaration) {
            return listOf(element.symbol)
        }
        return emptyList()
    }

    @OptIn(KaExperimentalApi::class)
    private fun KaSession.renderSignature(symbol: KaSymbol): String = when (symbol) {
        is KaDeclarationSymbol -> symbol.render(KaDeclarationRendererForSource.WITH_SHORT_NAMES)
        is KaPackageSymbol -> "package ${symbol.fqName.asString()}"
        else -> symbol.toString()
    }

    private fun KaSession.toResolvedSymbol(symbol: KaSymbol): K2ResolvedSymbol {
        val kind = symbolKind(symbol)
        val name = when (symbol) {
            is KaNamedSymbol -> symbol.name.asString()
            is KaConstructorSymbol -> symbol.containingClassId?.shortClassName?.asString() ?: "<init>"
            is KaPackageSymbol -> symbol.fqName.shortName().asString()
            else -> ""
        }
        val fqName = when (symbol) {
            is KaCallableSymbol -> symbol.callableId?.asSingleFqName()?.asString() ?: name
            is KaClassLikeSymbol -> symbol.classId?.asFqNameString() ?: name
            is KaPackageSymbol -> symbol.fqName.asString()
            else -> name
        }
        val signature = renderSignature(symbol)
        val psi: PsiElement? = runCatching { symbol.psi }.getOrNull()
        val vPath = resolvePsiFilePath(psi?.containingFile)
        val isJarEntry = vPath != null && vPath.contains("!/")
        val targetPath = if (vPath != null && !isJarEntry) {
            runCatching { Path.of(vPath).toAbsolutePath().normalize() }.getOrNull()
        } else {
            null
        }
        val jarEntryUri = when {
            isJarEntry -> {
                val normalizedJar = vPath.replace('\\', '/')
                val modulesIdx = normalizedJar.indexOf("!/modules/")
                if (modulesIdx >= 0) {
                    val afterModules = normalizedJar.substring(modulesIdx + "!/modules/".length)
                    "kb-kt-jar://jrt/$afterModules"
                } else if (normalizedJar.startsWith("/")) {
                    "kb-kt-jar://$normalizedJar"
                } else {
                    "kb-kt-jar:///$normalizedJar"
                }
            }
            targetPath == null -> resolveBinaryJarEntryUri(symbol)
            else -> null
        }
        val nameRange = if (targetPath != null && psi != null) {
            runCatching {
                when (psi) {
                    is KtNamedDeclaration -> psi.nameIdentifier?.textRange
                    is PsiNameIdentifierOwner -> psi.nameIdentifier?.textRange
                    else -> null
                }
            }.getOrNull()
        } else {
            null
        }
        val targetOffset = nameRange?.startOffset
            ?: if (targetPath != null) runCatching { psi?.textOffset }.getOrNull() ?: 0 else 0
        val targetEndOffset = nameRange?.endOffset ?: (targetOffset + name.length)
        val isJava = psi is PsiMethod || psi is PsiClass || psi is PsiField
            || (runCatching { psi?.containingFile?.name?.endsWith(".java") == true }.getOrDefault(false))

        return K2ResolvedSymbol(kind, name, fqName, signature, targetPath, targetOffset, targetEndOffset, isJava, jarEntryUri)
    }

    @OptIn(KaExperimentalApi::class, KaPlatformInterface::class)
    private fun KaSession.resolveBinaryJarEntryUri(symbol: KaSymbol): String? {
        val effective: KaSymbol = when (symbol) {
            is KaCallableSymbol -> runCatching { symbol.fakeOverrideOriginal }.getOrDefault(symbol)
            else -> symbol
        }
        val kotlinClassId: ClassId? = when (effective) {
            is KaConstructorSymbol -> effective.containingClassId
                ?: (runCatching { effective.returnType.expandedSymbol }.getOrNull() as? KaClassLikeSymbol)?.classId
            is KaCallableSymbol -> effective.callableId?.classId
            is KaClassLikeSymbol -> effective.classId
            else -> null
        }
        val jvmClassName: String? = when (effective) {
            is KaConstructorSymbol -> kotlinClassId?.asFqNameString()
            is KaCallableSymbol -> runCatching { effective.containingJvmClassName }.getOrNull()
                ?: kotlinClassId?.asFqNameString()
            is KaClassLikeSymbol -> kotlinClassId?.asFqNameString()
            else -> null
        }

        val mappedJavaClassId: ClassId? = kotlinClassId?.let {
            JavaToKotlinClassMap.mapKotlinToJava(it.asSingleFqName().toUnsafe())
        }

        val internalPath = when {
            kotlinClassId != null && jvmClassName == kotlinClassId.asFqNameString() -> toInternalClassPath(kotlinClassId)
            jvmClassName != null -> jvmClassName.replace('.', '/') + ".class"
            else -> null
        }
        val mod = runCatching { effective.containingModule }.getOrNull() as? KaLibraryModule
        if (mod != null && internalPath != null) {
            if (mod.isSdk) {
                val jrtMod = resolveJrtModuleForClass(internalPath)
                return "kb-kt-jar://jrt/$jrtMod/$internalPath"
            }
            val candidatePaths = buildList {
                add(internalPath)
                if (mappedJavaClassId != null) {
                    val mappedPath = toInternalClassPath(mappedJavaClassId)
                    if (mappedPath != internalPath) add(mappedPath)
                }
            }
            for (root in mod.binaryRoots) {
                if (Files.isRegularFile(root) && root.toString().endsWith(".jar")) {
                    val matchedPath = runCatching {
                        java.util.jar.JarFile(root.toFile()).use { jar ->
                            candidatePaths.firstOrNull { jar.getJarEntry(it) != null }
                        }
                    }.getOrNull()
                    if (matchedPath != null) {
                        val normJar = root.toAbsolutePath().normalize().toString().replace('\\', '/')
                        return if (normJar.startsWith("/")) "kb-kt-jar://$normJar!/$matchedPath"
                        else "kb-kt-jar:///$normJar!/$matchedPath"
                    }
                }
            }
        }

        if (mappedJavaClassId != null) {
            val pkg = mappedJavaClassId.packageFqName.asString()
            if (pkg == "java" || pkg.startsWith("java.") || pkg == "javax" || pkg.startsWith("javax.")) {
                val mappedPath = toInternalClassPath(mappedJavaClassId)
                return "kb-kt-jar://jrt/${resolveJrtModuleForClass(mappedPath)}/$mappedPath"
            }
        }

        if (effective is KaTypeAliasSymbol) {
            val expanded = runCatching { effective.expandedType.expandedSymbol }.getOrNull()
            if (expanded != null && expanded != effective) {
                return resolveBinaryJarEntryUri(expanded)
            }
        }

        if (effective is KaConstructorSymbol) {
            val expanded = runCatching { effective.returnType.expandedSymbol }.getOrNull()
            if (expanded != null && expanded != effective) {
                return resolveBinaryJarEntryUri(expanded)
            }
        }

        if (jvmClassName != null && internalPath != null
            && (jvmClassName.startsWith("java.") || jvmClassName.startsWith("javax."))) {
            return "kb-kt-jar://jrt/${resolveJrtModuleForClass(internalPath)}/$internalPath"
        }
        return null
    }

    private fun defaultJavaLiteral(javaType: String): String = when (javaType) {
        "boolean" -> "false"
        "byte", "short", "int", "long", "char" -> "0"
        "float" -> "0.0f"
        "double" -> "0.0d"
        else -> "null"
    }

    private fun resolveJrtModuleForClass(internalPath: String): String {
        val lastSlash = internalPath.lastIndexOf('/')
        val pkgDir = if (lastSlash > 0) internalPath.substring(0, lastSlash) else ""
        jrtPackageModuleCache[pkgDir]?.let { cached ->
            return cached
        }
        return runCatching {
            val jrtFs = java.nio.file.FileSystems.getFileSystem(java.net.URI.create("jrt:/"))
            if (Files.exists(jrtFs.getPath("modules", "java.base", internalPath))) {
                jrtPackageModuleCache[pkgDir] = "java.base"
                return@runCatching "java.base"
            }
            val modulesRoot = jrtFs.getPath("modules")
            Files.list(modulesRoot).use { stream ->
                val found = stream
                    .filter { Files.isDirectory(it) && it.fileName?.toString() != "java.base" }
                    .filter { Files.exists(it.resolve(internalPath)) }
                    .map { it.fileName.toString() }
                    .findFirst()
                    .orElse("java.base")
                jrtPackageModuleCache[pkgDir] = found
                found
            }
        }.getOrDefault("java.base")
    }

    private fun toInternalClassPath(classId: ClassId): String {
        val pkg = classId.packageFqName.asString().replace('.', '/')
        val cls = classId.relativeClassName.asString().replace('.', '$')
        return if (pkg.isEmpty()) "$cls.class" else "$pkg/$cls.class"
    }

    private fun symbolKind(symbol: KaSymbol): String = when (symbol) {
        is KaNamedFunctionSymbol -> "FUNCTION"
        is KaConstructorSymbol -> "CONSTRUCTOR"
        is KaPropertySymbol -> "PROPERTY"
        is KaVariableSymbol -> "VARIABLE"
        is KaClassSymbol -> "CLASS"
        is KaTypeAliasSymbol -> "TYPEALIAS"
        is KaPackageSymbol -> "PACKAGE"
        else -> symbol.javaClass.simpleName
    }
}
