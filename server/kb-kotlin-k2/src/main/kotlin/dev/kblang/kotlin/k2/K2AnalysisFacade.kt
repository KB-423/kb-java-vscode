package dev.kblang.kotlin.k2

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.projectStructure.KaLibraryModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.renderer.declarations.impl.KaDeclarationRendererForSource
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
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
import org.jetbrains.kotlin.analysis.api.symbols.KaLocalVariableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPackageSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolLocation
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.markers.KaNamedSymbol
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtLibraryModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtScriptModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtSdkModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtSourceModule
import org.jetbrains.kotlin.idea.references.KtReference
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReferenceExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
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
    private val filesByPath: Map<Path, KtFile>
) : AutoCloseable {

    private val sessionLock = Any()

    @Volatile
    private var closed = false

    companion object {
        @JvmStatic
        @OptIn(KaExperimentalApi::class)
        fun create(spec: K2WorkspaceSpec): K2AnalysisFacade {
            val disposable = Disposer.newDisposable("kb-k2-analysis-session")
            try {
                val jvmPlatform = JvmPlatforms.defaultJvmPlatform
                val scriptKtFiles = mutableMapOf<Path, KtFile>()

                val session = buildStandaloneAnalysisAPISession(projectDisposable = disposable) {
                    if (spec.scripts.isNotEmpty()) {
                        registerProjectService(
                        ScriptDefinitionProvider::class.java,
                        CliScriptDefinitionProvider()
                        )
                    }
                    buildKtModuleProvider {
                        platform = jvmPlatform

                        val jdkHome = spec.jdkHome ?: Path.of(System.getProperty("java.home"))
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
                                    if (Files.exists(root)) {
                                        addSourceRoot(root.toAbsolutePath().normalize())
                                    }
                                }
                                addRegularDependency(jdkModule)
                                for (bin in modSpec.binaryRoots) {
                                    if (Files.exists(bin)) {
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
                            if (!Files.isRegularFile(normScript)) continue
                            val vf = coreApplicationEnvironment.localFileSystem
                            .findFileByNioFile(normScript) ?: continue
                            val ktFile = PsiManager.getInstance(project).findFile(vf) as? KtFile ?: continue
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

                return K2AnalysisFacade(disposable, session, filesByPath)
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
        val original = findKtFile(filePath) ?: return emptyList()
        val baseText = unsavedContent ?: original.text
        val clamped = offset.coerceIn(0, baseText.length)
        val dummyText = baseText.substring(0, clamped) + "__kbDummy" + baseText.substring(clamped)
        val lowerPrefix = prefix.lowercase()

        return withAnalyzedFile(filePath, dummyText, emptyList()) { ktFile ->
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
        return withAnalyzedFile(filePath, unsavedContent, emptyList()) { ktFile ->
            val hints = mutableListOf<K2InlayHint>()
            ktFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    if (element is KtCallExpression) {
                        val callee = element.calleeExpression as? KtReferenceExpression
                        val fn = callee?.references
                            ?.filterIsInstance<KtReference>()
                            ?.firstNotNullOfOrNull { it.resolveToSymbol() as? KaFunctionSymbol }
                        val argList = element.valueArgumentList
                        if (fn != null && argList != null) {
                            val params = fn.valueParameters
                            val args = argList.arguments
                            val count = minOf(params.size, args.size)
                            for (i in 0 until count) {
                                val arg = args[i]
                                if (arg.isNamed()) continue
                                val pName = params[i].name.asString()
                                if (pName.isEmpty() || (pName.startsWith("p") && pName.length <= 3)) continue
                                val argExpr = arg.getArgumentExpression()
                                if (argExpr is KtNameReferenceExpression && argExpr.getReferencedName() == pName) {
                                    continue
                                }
                                hints.add(K2InlayHint(arg.textRange.startOffset, "$pName =", "PARAMETER"))
                            }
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

    @Suppress("DEPRECATION")
    private fun <R> withAnalyzedFile(
        filePath: Path,
        unsavedContent: String?,
        defaultValue: R,
        action: KaSession.(KtFile) -> R
    ): R {
        synchronized(sessionLock) {
            if (closed) return defaultValue
            val original = findKtFile(filePath) ?: return defaultValue
            if (unsavedContent == null) {
                return analyze(original) { action(original) }
            }
            val factory = KtPsiFactory.contextual(original)
            val copy = factory.createFile(original.name, unsavedContent)
            return analyze(copy) {
                action(copy)
            }
        }
    }

    override fun close() {
        synchronized(sessionLock) {
            if (!closed) {
                closed = true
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
        val psi: PsiElement? = symbol.psi
        val vPath = psi?.containingFile?.virtualFile?.path
        val isJarEntry = vPath != null && vPath.contains("!/")
        val targetPath = if (vPath != null && !isJarEntry) {
            runCatching { Path.of(vPath).toAbsolutePath().normalize() }.getOrNull()
        } else {
            null
        }
        val jarEntryUri = if (isJarEntry) {
            val normalizedJar = vPath.replace('\\', '/')
            if (normalizedJar.startsWith("/")) "kb-kt-jar://$normalizedJar" else "kb-kt-jar:///$normalizedJar"
        } else {
            null
        }
        val nameRange = when (psi) {
            is KtNamedDeclaration -> psi.nameIdentifier?.textRange
            is PsiNameIdentifierOwner -> psi.nameIdentifier?.textRange
            else -> null
        }
        val targetOffset = nameRange?.startOffset ?: (psi?.textOffset ?: 0)
        val targetEndOffset = nameRange?.endOffset ?: (targetOffset + name.length)
        val isJava = psi is PsiMethod || psi is PsiClass || psi is PsiField
        || (psi?.containingFile?.name?.endsWith(".java") == true)

        return K2ResolvedSymbol(kind, name, fqName, signature, targetPath, targetOffset, targetEndOffset, isJava, jarEntryUri)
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
