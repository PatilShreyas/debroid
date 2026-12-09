package dev.shreyaspatil.debroid.hotreload

import dev.shreyaspatil.debroid.adb.CommandRunner
import dev.shreyaspatil.debroid.adb.DefaultCommandRunner
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.PrintStream
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

@Suppress("TooManyFunctions", "LongParameterList", "LargeClass")
class IncrementalDexCompiler(
    private val projectRoot: File,
    private val variant: String = "debug",
    private val commandRunner: CommandRunner = DefaultCommandRunner(),
    private val d8PathProvider: () -> String = { findD8Executable() },
    gradleConfig: GradleExecutionConfig = GradleExecutionConfig(),
    private val deviceApkFallbackProvider: (() -> File?)? = null,
    private val verboseLogger: HotReloadVerboseLogger? = null,
    private val devicePatchStore: DevicePatchStore? = null,
    private val appInstallTimeProvider: (() -> String?)? = null
) {
    private var activeGradleConfig: GradleExecutionConfig = gradleConfig
    var dependentReloadingListener: ((HotReloadEvent.Reloading) -> Unit)? = null
    private val snapshotLock = Any()
    private val recordingLocksByModule = ConcurrentHashMap<String, Any>()
    private data class ClassFileMeta(
        val lastModified: Long,
        val length: Long,
        val sha256: String
    )

    private data class ClassBaseline(
        val meta: MutableMap<String, MutableMap<String, ClassFileMeta>> = mutableMapOf(),
        val bytes: MutableMap<String, MutableMap<String, ByteArray>> = mutableMapOf(),
        val dex: MutableMap<String, MutableMap<String, ByteArray>> = mutableMapOf(),
        val stubs: MutableMap<String, MutableMap<String, AdditiveClassMerger.DexClassMembers>> = mutableMapOf(),
        val redirectedInterfaces: MutableMap<String, MutableMap<String, List<Pair<String, String>>>> = mutableMapOf(),
        val classRenames: MutableMap<String, MutableMap<String, String>> = mutableMapOf(),
        val fieldRenames: MutableMap<String, MutableMap<ClassBytecodeAnalyzer.MemberKey, String>> = mutableMapOf(),
        val methodRenames: MutableMap<String, MutableMap<ClassBytecodeAnalyzer.MemberKey, String>> = mutableMapOf(),
        val runningGroupKeys: MutableMap<String, ByteArray> = mutableMapOf()
    ) {
        fun fork() = ClassBaseline(
            meta = meta.toMutableMap(),
            bytes = bytes.toMutableMap(),
            dex = dex.mapValuesTo(mutableMapOf()) { it.value.toMutableMap() },
            stubs = stubs.mapValuesTo(mutableMapOf()) { it.value.toMutableMap() },
            redirectedInterfaces = redirectedInterfaces.toMutableMap(),
            classRenames = classRenames.toMutableMap(),
            fieldRenames = fieldRenames.toMutableMap(),
            methodRenames = methodRenames.toMutableMap(),
            runningGroupKeys = runningGroupKeys.toMutableMap()
        )
    }

    private var classBaseline = ClassBaseline()
    private var pendingClassBaseline: ClassBaseline? = null
    private val classMetaByModule get() = classBaseline.meta
    private val classBytesByModule get() = classBaseline.bytes
    private val dexBytesByModule get() = classBaseline.dex
    private val cumulativeStubsByModule get() = classBaseline.stubs
    private val redirectedInterfacesByModule get() = classBaseline.redirectedInterfaces
    private val activeClassRenamesByModule get() = classBaseline.classRenames
    private val activeFieldRenamesByModule get() = classBaseline.fieldRenames
    private val activeMethodRenamesByModule get() = classBaseline.methodRenames
    private val runningGroupKeyBytesByClass get() = classBaseline.runningGroupKeys
    private val apkBaselineMetaByModule = mutableMapOf<String, Map<String, ClassFileMeta>>()
    private val apkBaselineBytesByModule = mutableMapOf<String, Map<String, ByteArray>>()
    private val sessionPatchDirsByModule = mutableMapOf<String, MutableList<File>>()
    private var lastFreshPatchDirsByModule: Map<String, File> = emptyMap()
    private val baselineDexFilesByModule = mutableMapOf<String, Map<String, File>>()
    private val baselineDexMembersByClassName = mutableMapOf<String, AdditiveClassMerger.DexClassMembers>()
    private val appMergedDexFiles = mutableListOf<File>()
    private val appClassToDexFile = mutableMapOf<String, File>()
    private val localApkFiles = mutableListOf<File>()
    private val negativeBaselineLookups = mutableSetOf<String>()
    private var appDexDescriptorsIndexed = false
    private var deviceBaseApkIndexed = false
    private val moduleDirsByPath = mutableMapOf<String, File>()
    private val knownModulesByPath = LinkedHashMap<String, GradleModule>()
    private val runningSyntheticsByOwner = mutableMapOf<String, List<DexSyntheticRewriter.SyntheticProfile>>()
    private val pendingUpdatedSyntheticsByOwner = LinkedHashMap<String, List<DexSyntheticRewriter.SyntheticProfile>>()
    private val syntheticCountByOwnerClass = mutableMapOf<String, Int>()
    private val pendingDevicePatchEntries = mutableListOf<DevicePatchStore.AppliedPatchEntry>()
    private val rejectedD8Flags = mutableSetOf<String>()
    private val kspChangeDetector = KspChangeDetector()
    private var desugarD8Config: CoreLibraryDesugarResolver.DesugarD8Config? = null
    private var resolvedAppD8: AppD8Resolver.ResolvedAppD8? = null
    private var appMergedDexIndexed = false
    private var reloadGeneration = 0
    private var patchDirCounter = 0
    private var classRenameCounter = 0

    companion object {
        private const val COMPILE_TIMEOUT_SECONDS = 120L
        private const val D8_TIMEOUT_SECONDS = 30L
        private const val DEFAULT_MIN_API = 26
        private const val MIN_NO_CLASSPATH_API = 24
        private val kotlincErrorRegex = Regex("""^\s*e:\s*(?:file://)?([^\s:]+):(\d+):(\d+)\s*(.+)""")
        private val unknownD8OptionRegex = Regex("""Unknown option:\s*(\S+)""", RegexOption.IGNORE_CASE)
        private val taskNotFoundRegex = Regex(
            """Task\s+'([^']+)'\s+not found in (?:project|root project)\s+'([^']+)'""",
            RegexOption.IGNORE_CASE
        )
        private val candidateTaskRegex = Regex("""'((?:compile)[A-Za-z0-9_]*)'""")

        fun findD8Executable(): String {
            val sdkRoot = System.getenv("ANDROID_HOME")
                ?: System.getenv("ANDROID_SDK_ROOT")
                ?: File(System.getProperty("user.home"), "Library/Android/sdk").takeIf { it.exists() }?.absolutePath
                ?: File(System.getProperty("user.home"), "Android/Sdk").takeIf { it.exists() }?.absolutePath

            if (sdkRoot != null) {
                val buildToolsDir = File(sdkRoot, "build-tools")
                val latestD8 = buildToolsDir.listFiles()
                    ?.filter { it.isDirectory }
                    ?.sortedByDescending { it.name }
                    ?.firstNotNullOfOrNull { dir ->
                        val isWin = System.getProperty("os.name").lowercase().contains("win")
                        val d8File = File(dir, if (isWin) "d8.bat" else "d8")
                        d8File.takeIf { it.exists() }
                    }
                if (latestD8 != null) return latestD8.absolutePath
            }
            return "d8"
        }
    }

    fun close() {
        if (commandRunner is DefaultCommandRunner) {
            InProcessGradleRunner.closeProject(projectRoot)
        }
    }

    fun snapshotModuleClasses(modules: Collection<GradleModule>) {
        classMetaByModule.clear()
        classBytesByModule.clear()
        apkBaselineMetaByModule.clear()
        apkBaselineBytesByModule.clear()
        dexBytesByModule.clear()
        baselineDexFilesByModule.clear()
        baselineDexMembersByClassName.clear()
        appMergedDexFiles.clear()
        appClassToDexFile.clear()
        localApkFiles.clear()
        negativeBaselineLookups.clear()
        appDexDescriptorsIndexed = false
        deviceBaseApkIndexed = false
        cumulativeStubsByModule.clear()
        knownModulesByPath.clear()
        redirectedInterfacesByModule.clear()
        activeClassRenamesByModule.clear()
        activeFieldRenamesByModule.clear()
        activeMethodRenamesByModule.clear()
        runningGroupKeyBytesByClass.clear()
        runningSyntheticsByOwner.clear()
        syntheticCountByOwnerClass.clear()
        discardPendingPatches()
        lastFreshPatchDirsByModule = emptyMap()
        clearSessionPatchDirectories(modules)
        appMergedDexIndexed = false

        devicePatchStore?.syncWithInstalledApp(appInstallTimeProvider?.invoke(), verboseLogger)

        for (module in modules) {
            knownModulesByPath[module.gradlePath] = module
            moduleDirsByPath[module.gradlePath] = module.moduleDir
        }
        if (activeGradleConfig.javaHome == null) {
            activeGradleConfig = GradleJvmResolver.resolveForProject(
                projectRoot = projectRoot,
                explicitJavaHome = null,
                extraGradleArgs = activeGradleConfig.extraGradleArgs
            )
        }
        val d8Path = d8PathProvider()
        desugarD8Config = CoreLibraryDesugarResolver.resolve(projectRoot, modules, ::resolveModuleVariant)
        resolvedAppD8 = if (commandRunner is DefaultCommandRunner) {
            AppD8Resolver.resolve(
                modules = modules,
                resolveVariant = ::resolveModuleVariant,
                fallbackD8Executable = d8Path,
                deviceApkFallbackProvider = deviceApkFallbackProvider
            )
        } else {
            null
        }
        resolvedAppD8?.let { appD8 ->
            verboseLogger?.log(
                "resolved app D8 jar=${appD8.d8Jar.name} version=${appD8.d8Version} minApi=${appD8.apkMinApi}"
            )
        }
        kspChangeDetector.snapshotModules(modules, ::resolveModuleVariant)

        InProcessD8Runner.warmUpAsync(resolvedAppD8?.d8Jar, d8Path, d8BaseFlags())
        if (commandRunner is DefaultCommandRunner && hasGradleWrapper()) {
            warmUpAppKotlinCompilerAsync(modules)
        }
    }

    fun commitAppliedPatchesToDeviceStore() {
        pendingClassBaseline?.let { classBaseline = it }
        pendingClassBaseline = null
        if (pendingUpdatedSyntheticsByOwner.isNotEmpty()) {
            runningSyntheticsByOwner.putAll(pendingUpdatedSyntheticsByOwner)
            pendingUpdatedSyntheticsByOwner.clear()
        }
        val entries = pendingDevicePatchEntries.toList()
        pendingDevicePatchEntries.clear()
        if (entries.isEmpty()) return
        devicePatchStore?.saveAppliedPatches(entries, appInstallTimeProvider?.invoke())
    }

    internal fun discardPendingPatches() {
        pendingClassBaseline = null
        pendingUpdatedSyntheticsByOwner.clear()
        pendingDevicePatchEntries.clear()
    }

    private inline fun stageClassBaseline(prepare: () -> CompilationOutcome): CompilationOutcome {
        discardPendingPatches()
        val running = classBaseline
        classBaseline = running.fork()
        val outcome = try {
            prepare().also {
                if (it is CompilationOutcome.Success) pendingClassBaseline = classBaseline
            }
        } finally {
            classBaseline = running
            if (pendingClassBaseline == null) discardPendingPatches()
        }
        if (outcome is CompilationOutcome.Success && outcome.classPayloads.isEmpty()) {
            commitAppliedPatchesToDeviceStore()
        }
        return outcome
    }

    private fun hasGradleWrapper(): Boolean =
        File(projectRoot, "gradlew").isFile || File(projectRoot, "gradlew.bat").isFile

    private fun moduleRecordLock(modulePath: String): Any =
        recordingLocksByModule.computeIfAbsent(modulePath) { Any() }

    fun tryLoadCachedAppClasspath(appModule: GradleModule): List<String> {
        val modVar = resolveModuleVariant(appModule)
        val capVar = modVar.replaceFirstChar { it.uppercaseChar() }
        val task = resolveKotlinCompileTask(appModule, modVar, capVar)
        return KotlinCompileArgsRecorder.tryLoadCached(projectRoot, appModule, task, activeGradleConfig)
            ?.classpathEntries
            .orEmpty()
    }

    private fun warmUpAppKotlinCompilerAsync(modules: Collection<GradleModule>) {
        val appModule = modules.firstOrNull { it.type == ModuleType.ANDROID_APP } ?: return
        val modVar = resolveModuleVariant(appModule)
        val capVar = modVar.replaceFirstChar { it.uppercaseChar() }
        val task = resolveKotlinCompileTask(appModule, modVar, capVar)
        val cached = KotlinCompileArgsRecorder.tryLoadCached(projectRoot, appModule, task, activeGradleConfig)
        if (cached != null) {
            WarmKotlinCompiler.warmUpAsync(cached.kotlinVersion, logger = verboseLogger)
            return
        }
        Thread {
            runCatching {
                synchronized(snapshotLock) {
                    if (appModule.gradlePath !in classMetaByModule) {
                        snapshotSingleModule(appModule)
                    }
                }
                val recorded = synchronized(moduleRecordLock(appModule.gradlePath)) {
                    KotlinCompileArgsRecorder.getOrRecord(
                        projectRoot = projectRoot,
                        module = appModule,
                        modVariant = modVar,
                        taskName = task,
                        classOutputDirsToPreserve = candidateClassDirs(appModule, modVar),
                        gradleBin = resolveGradleWrapper(),
                        gradleConfig = activeGradleConfig,
                        commandRunner = commandRunner,
                        logger = verboseLogger
                    )
                }
                if (recorded != null) {
                    WarmKotlinCompiler.warmUpAsync(recorded.kotlinVersion, logger = verboseLogger)
                }
            }
        }.apply {
            name = "debroid-record-app-compile-args"
            isDaemon = true
            start()
        }
    }

    private fun clearSessionPatchDirectories(modules: Collection<GradleModule>) {
        sessionPatchDirsByModule.clear()
        for (mod in modules) {
            runCatching { File(mod.moduleDir, "build/tmp/debroid-hotreload/patches").deleteRecursively() }
        }
    }

    private fun snapshotSingleModule(module: GradleModule) {
        val t0 = System.currentTimeMillis()
        knownModulesByPath[module.gradlePath] = module
        moduleDirsByPath[module.gradlePath] = module.moduleDir
        val files = scanModuleClassFiles(module)
        val metaMap = mutableMapOf<String, ClassFileMeta>()
        val bytesMap = mutableMapOf<String, ByteArray>()
        for ((className, file) in files) {
            val bytes = file.readBytes()
            metaMap[className] = ClassFileMeta(
                lastModified = file.lastModified(),
                length = bytes.size.toLong(),
                sha256 = sha256(bytes)
            )
            bytesMap[className] = bytes
        }
        if (module.gradlePath !in apkBaselineMetaByModule) {
            apkBaselineMetaByModule[module.gradlePath] = metaMap.toMap()
            apkBaselineBytesByModule[module.gradlePath] = bytesMap.toMap()
        }

        val rawDexFiles = scanModuleDexFiles(module)
        baselineDexFilesByModule[module.gradlePath] = rawDexFiles

        val persistedDexMap = mutableMapOf<String, ByteArray>()
        val loadedFromDeviceStore = devicePatchStore?.loadModulePatches(module.gradlePath)
        if (loadedFromDeviceStore != null) {
            for ((className, clsBytes) in loadedFromDeviceStore.classBytesByName) {
                bytesMap[className] = clsBytes
                metaMap[className] = ClassFileMeta(
                    lastModified = -1L,
                    length = clsBytes.size.toLong(),
                    sha256 = sha256(clsBytes)
                )
            }
            for ((className, dexBytes) in loadedFromDeviceStore.dexBytesByName) {
                persistedDexMap[className] = dexBytes
                AdditiveClassMerger.parseDexMembers(dexBytes, className)?.let { parsed ->
                    recordCumulativeStubs(module.gradlePath, className, parsed)
                }
            }
            syntheticCountByOwnerClass.putAll(loadedFromDeviceStore.syntheticCountsByOwner)
            if (loadedFromDeviceStore.classBytesByName.isNotEmpty() ||
                loadedFromDeviceStore.dexBytesByName.isNotEmpty()
            ) {
                verboseLogger?.log(
                    "restored saved device patches for ${module.gradlePath}: " +
                        "classes=${loadedFromDeviceStore.classBytesByName.size} " +
                        "dex=${loadedFromDeviceStore.dexBytesByName.size}"
                )
            }
        }
        classMetaByModule[module.gradlePath] = metaMap
        classBytesByModule[module.gradlePath] = bytesMap
        dexBytesByModule[module.gradlePath] = persistedDexMap
        verboseLogger?.log(
            "baseline snapshot for ${module.gradlePath}: classes=${files.size} " +
                "dex_archive=${rawDexFiles.size} in ${System.currentTimeMillis() - t0}ms"
        )
    }

    fun resetToApkBaseline() {
        classMetaByModule.clear()
        for ((mod, meta) in apkBaselineMetaByModule) {
            classMetaByModule[mod] = meta.toMutableMap()
        }
        classBytesByModule.clear()
        for ((mod, bytes) in apkBaselineBytesByModule) {
            classBytesByModule[mod] = bytes.toMutableMap()
        }
        dexBytesByModule.clear()
        cumulativeStubsByModule.clear()
        redirectedInterfacesByModule.clear()
        activeClassRenamesByModule.clear()
        activeFieldRenamesByModule.clear()
        activeMethodRenamesByModule.clear()
        runningGroupKeyBytesByClass.clear()
        runningSyntheticsByOwner.clear()
        syntheticCountByOwnerClass.clear()
        discardPendingPatches()
        lastFreshPatchDirsByModule = emptyMap()
        devicePatchStore?.clearAll(appInstallTimeProvider?.invoke())
    }

    fun reapplyFromApkBaseline(
        editedModulesAndFiles: Map<GradleModule, List<File>>,
        stagingDir: File
    ): CompilationOutcome {
        for (module in editedModulesAndFiles.keys) {
            if (module.gradlePath !in apkBaselineMetaByModule) {
                snapshotSingleModule(module)
            }
        }
        resetToApkBaseline()
        return stageClassBaseline { packageSessionEdits(editedModulesAndFiles, stagingDir) }
    }

    private fun packageSessionEdits(
        editedModulesAndFiles: Map<GradleModule, List<File>>,
        stagingDir: File
    ): CompilationOutcome {
        val diffStartMs = System.currentTimeMillis()
        val allTargetModules = LinkedHashMap<GradleModule, List<File>>()
        allTargetModules.putAll(editedModulesAndFiles)
        for (modulePath in apkBaselineMetaByModule.keys) {
            val mod = knownModulesByPath[modulePath] ?: continue
            if (mod !in allTargetModules) {
                allTargetModules[mod] = emptyList()
            }
        }

        val collected = when (val res = collectModifiedClassesSafe(allTargetModules)) {
            is ClassCollectionResult.Incompatible -> {
                return CompilationOutcome.StructuralIncompatible(
                    reason = res.reason,
                    diffMs = System.currentTimeMillis() - diffStartMs
                )
            }
            is ClassCollectionResult.Failed -> {
                return CompilationOutcome.ToolError(
                    code = "DIFF_FAILED",
                    message = res.message,
                    diffMs = System.currentTimeMillis() - diffStartMs
                )
            }
            is ClassCollectionResult.Collected -> res.entries
        }
        val diffMs = System.currentTimeMillis() - diffStartMs
        if (collected.isEmpty()) {
            return CompilationOutcome.Success(emptyList(), null, diffMs = diffMs)
        }
        val dexStartMs = System.currentTimeMillis()
        val packaged = packageDexPayloads(collected, stagingDir)
        val dexMs = System.currentTimeMillis() - dexStartMs
        return when (packaged) {
            is CompilationOutcome.Success -> packaged.copy(diffMs = diffMs, dexMs = dexMs)
            else -> packaged
        }
    }

    private fun ensureAppMergedDexIndexed() {
        if (appMergedDexIndexed) return
        appMergedDexIndexed = true
        for (module in knownModulesByPath.values) {
            if (module.type == ModuleType.ANDROID_APP) {
                indexAppMergedDexFiles(module, resolveModuleVariant(module))
            }
        }
    }

    private fun indexAppMergedDexFiles(appModule: GradleModule, modVariant: String) {
        val apkRoots = listOf(
            File(appModule.moduleDir, "build/outputs/apk"),
            File(appModule.moduleDir, "build/intermediates/apk")
        )
        for (apkRoot in apkRoots) {
            if (!apkRoot.isDirectory) continue
            apkRoot.walkTopDown()
                .filter { it.isFile && it.extension == "apk" }
                .sortedByDescending { it.lastModified() }
                .forEach { localApkFiles.add(it) }
        }

        val dexRoot = File(appModule.moduleDir, "build/intermediates/dex/$modVariant")
        if (!dexRoot.isDirectory) return
        val allDirs = dexRoot.listFiles()?.filter { it.isDirectory }.orEmpty()
        for (dir in allDirs) {
            // Skip mergeExtDex (third-party libraries); only collect project/library merged dex paths lazily.
            if (dir.name.startsWith("mergeExtDex")) continue
            dir.walkTopDown()
                .filter { it.isFile && it.extension == "dex" }
                .forEach { appMergedDexFiles.add(it) }
        }
    }

    private fun ensureAppDexDescriptorsIndexed() {
        if (appDexDescriptorsIndexed) return
        appDexDescriptorsIndexed = true
        if (appMergedDexFiles.isEmpty()) return
        val t0 = System.currentTimeMillis()
        for (dexFile in appMergedDexFiles) {
            val names = runCatching {
                AdditiveClassMerger.extractDexClassNames(dexFile.readBytes())
            }.getOrNull().orEmpty()
            for (clsName in names) {
                appClassToDexFile.putIfAbsent(clsName, dexFile)
            }
        }
        verboseLogger?.log(
            "indexed ${appClassToDexFile.size} dex class descriptors from ${appMergedDexFiles.size} file(s) " +
                "in ${System.currentTimeMillis() - t0}ms"
        )
    }

    private fun lookupInstalledDexMembers(
        className: String,
        allowSlowApkFallback: Boolean = false
    ): AdditiveClassMerger.DexClassMembers? {
        ensureAppMergedDexIndexed()
        baselineDexMembersByClassName[className]?.let { return it }
        if (className in negativeBaselineLookups) return null

        ensureAppDexDescriptorsIndexed()
        var found = appClassToDexFile[className]?.let { targetDex ->
            runCatching { AdditiveClassMerger.parseSingleDexClass(targetDex.readBytes(), className) }.getOrNull()
        }

        // Only scan local APKs / device base.apk when no merged project/lib dexes exist locally.
        if (found == null && (appMergedDexFiles.isEmpty() || allowSlowApkFallback)) {
            found = localApkFiles.firstNotNullOfOrNull { apkFile ->
                searchSingleClassInApkZip(apkFile, className)
            } ?: if (appMergedDexFiles.isEmpty()) lookupFromDeviceBaseApkIfNeeded(className) else null
        }

        if (found != null) {
            baselineDexMembersByClassName[className] = found
        } else {
            negativeBaselineLookups.add(className)
        }
        return found
    }

    private fun lookupFromDeviceBaseApkIfNeeded(className: String): AdditiveClassMerger.DexClassMembers? {
        if (deviceBaseApkIndexed || deviceApkFallbackProvider == null) return null
        deviceBaseApkIndexed = true
        val pulledApk = runCatching { deviceApkFallbackProvider?.invoke() }.getOrNull()
        if (pulledApk != null && pulledApk.isFile) {
            indexAllDexClassesFromApkZip(pulledApk)
        }
        return baselineDexMembersByClassName[className]
    }

    private fun searchSingleClassInApkZip(apkFile: File, className: String): AdditiveClassMerger.DexClassMembers? =
        runCatching {
            ZipFile(apkFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && entry.name.startsWith("classes") && entry.name.endsWith(".dex")) {
                        val dexBytes = zip.getInputStream(entry).use { it.readBytes() }
                        AdditiveClassMerger.parseSingleDexClass(dexBytes, className)?.let { return@runCatching it }
                    }
                }
                null
            }
        }.getOrNull()

    private fun indexAllDexClassesFromApkZip(apkFile: File) {
        runCatching {
            ZipFile(apkFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && entry.name.startsWith("classes") && entry.name.endsWith(".dex")) {
                        val dexBytes = zip.getInputStream(entry).use { it.readBytes() }
                        val parsedMap = AdditiveClassMerger.parseAllDexClasses(dexBytes)
                        for ((clsName, members) in parsedMap) {
                            val existing = baselineDexMembersByClassName[clsName]
                            baselineDexMembersByClassName[clsName] = if (existing == null) {
                                members
                            } else {
                                mergeDexMembers(existing, members)
                            }
                        }
                    }
                }
            }
        }
    }

    fun buildGradleTasksForModules(changesByModule: Map<GradleModule, List<File>>): List<String> {
        val tasks = mutableListOf<String>()

        for ((module, files) in changesByModule) {
            val modVariant = resolveModuleVariant(module)
            val capVariant = modVariant.replaceFirstChar { it.uppercaseChar() }
            val hasJava = files.any { it.extension.equals("java", ignoreCase = true) }
            val kotlinTask = resolveKotlinCompileTask(module, modVariant, capVariant)
            val prefix = if (module.gradlePath == ":") "" else module.gradlePath
            tasks.add("$prefix:$kotlinTask")
            if (hasJava) {
                val javaTask = if (kotlinTask == "compileKotlin") {
                    "compileJava"
                } else {
                    "compile${capVariant}JavaWithJavac"
                }
                tasks.add("$prefix:$javaTask")
            }
        }
        return tasks.distinct()
    }

    private fun resolveKotlinCompileTask(
        module: GradleModule,
        modVariant: String,
        capVariant: String
    ): String {
        val dir = module.moduleDir
        if (File(dir, "build/classes/kotlin/android/main").isDirectory) {
            return "compileAndroidMain"
        }
        if (File(dir, "build/classes/kotlin/android/$modVariant").isDirectory) {
            return "compile${capVariant}KotlinAndroid"
        }
        return when (module.type) {
            ModuleType.ANDROID_APP, ModuleType.ANDROID_LIBRARY -> "compile${capVariant}Kotlin"
            ModuleType.KOTLIN_JVM -> {
                if (hasAndroidVariantIntermediates(dir, modVariant)) {
                    "compile${capVariant}Kotlin"
                } else {
                    "compileKotlin"
                }
            }
        }
    }

    private fun hasAndroidVariantIntermediates(moduleDir: File, modVariant: String): Boolean {
        return File(moduleDir, "build/intermediates/built_in_kotlinc/$modVariant").isDirectory ||
            File(moduleDir, "build/tmp/kotlin-classes/$modVariant").isDirectory ||
            File(moduleDir, "build/intermediates/kotlin-classes/$modVariant").isDirectory
    }

    fun compileAndDex(
        changesByModule: Map<GradleModule, List<File>>,
        stagingDir: File
    ): CompilationOutcome {
        synchronized(snapshotLock) {
            for (module in changesByModule.keys) {
                if (module.gradlePath !in classMetaByModule) {
                    snapshotSingleModule(module)
                }
            }
        }
        return stageClassBaseline { compilePatch(changesByModule, stagingDir) }
    }

    @Suppress("ReturnCount")
    private fun compilePatch(
        changesByModule: Map<GradleModule, List<File>>,
        stagingDir: File
    ): CompilationOutcome {
        val compileStartMs = System.currentTimeMillis()
        lastFreshPatchDirsByModule = emptyMap()
        val primaryCompileRes = compilePrimaryModules(changesByModule)
        val compileMs = System.currentTimeMillis() - compileStartMs
        if (primaryCompileRes.isFailure) {
            val rawError = primaryCompileRes.exceptionOrNull()?.message.orEmpty()
            val firstModule = changesByModule.keys.firstOrNull()?.gradlePath ?: ":app"
            return CompilationOutcome.Failure(
                module = firstModule,
                diagnostic = extractDiagnostic(rawError),
                compileMs = compileMs
            )
        }
        kspChangeDetector.recordSuccessfulCompile(changesByModule.values.flatten())

        val diffStartMs = System.currentTimeMillis()
        val primaryClasses = when (val res = collectModifiedClassesSafe(changesByModule, lastFreshPatchDirsByModule)) {
            is ClassCollectionResult.Incompatible -> {
                val diffMs = System.currentTimeMillis() - diffStartMs
                return CompilationOutcome.StructuralIncompatible(res.reason, compileMs = compileMs, diffMs = diffMs)
            }
            is ClassCollectionResult.Failed -> {
                val diffMs = System.currentTimeMillis() - diffStartMs
                return CompilationOutcome.ToolError(
                    code = "DIFF_FAILED",
                    message = res.message,
                    compileMs = compileMs,
                    diffMs = diffMs
                )
            }
            is ClassCollectionResult.Collected -> res.entries
        }
        var diffMs = System.currentTimeMillis() - diffStartMs

        val combinedClasses = LinkedHashMap<String, ModifiedClassEntry>()
        for (entry in primaryClasses) {
            combinedClasses[entry.className] = entry
        }

        val depOutcome = compileAffectedDependentsIfNeeded(
            changesByModule = changesByModule,
            primaryClasses = primaryClasses,
            combinedClasses = combinedClasses,
            onDependentReloading = dependentReloadingListener
        )
        if (depOutcome.incompatibleReason != null) {
            return CompilationOutcome.StructuralIncompatible(
                reason = depOutcome.incompatibleReason,
                compileMs = compileMs,
                diffMs = diffMs + depOutcome.extraDiffMs
            )
        }
        if (depOutcome.toolErrorMessage != null) {
            return CompilationOutcome.ToolError(
                code = "DIFF_FAILED",
                message = depOutcome.toolErrorMessage,
                compileMs = compileMs,
                diffMs = diffMs + depOutcome.extraDiffMs
            )
        }
        val dependentsMs = depOutcome.dependentsCompileMs
        diffMs += depOutcome.extraDiffMs

        val modifiedClassFiles = combinedClasses.values.toList()
        if (modifiedClassFiles.isEmpty()) {
            return CompilationOutcome.Success(
                classPayloads = emptyList(),
                combinedDexFile = null,
                compileMs = compileMs,
                dependentsMs = dependentsMs,
                diffMs = diffMs,
                dexMs = 0L
            )
        }

        val dexStartMs = System.currentTimeMillis()
        val packaged = packageDexPayloads(modifiedClassFiles, stagingDir)
        val dexMs = System.currentTimeMillis() - dexStartMs
        verboseLogger?.log(
            "pass complete: classes=${modifiedClassFiles.size} compile=${compileMs}ms " +
                "dependents=${dependentsMs}ms diff=${diffMs}ms dex=${dexMs}ms"
        )
        return when (packaged) {
            is CompilationOutcome.Success -> packaged.copy(
                compileMs = compileMs,
                dependentsMs = dependentsMs,
                diffMs = diffMs,
                dexMs = dexMs
            )
            is CompilationOutcome.Failure -> packaged.copy(compileMs = compileMs)
            is CompilationOutcome.ToolError -> packaged.copy(
                compileMs = compileMs,
                diffMs = diffMs,
                dexMs = dexMs
            )
            is CompilationOutcome.StructuralIncompatible -> packaged.copy(compileMs = compileMs, diffMs = diffMs)
        }
    }

    private data class DependentCompileStats(
        val dependentsCompileMs: Long = 0L,
        val extraDiffMs: Long = 0L,
        val incompatibleReason: String? = null,
        val toolErrorMessage: String? = null
    )

    private fun compilePrimaryModules(changesByModule: Map<GradleModule, List<File>>): Result<Unit> {
        if (commandRunner is DefaultCommandRunner && canAttemptWarmKotlinCompile(changesByModule)) {
            val warmRes = tryCompileModulesWithWarmKotlinc(changesByModule)
            if (warmRes != null) {
                return warmRes
            }
        }
        return compileModulesViaGradle(changesByModule).map { }
    }

    private fun canAttemptWarmKotlinCompile(changesByModule: Map<GradleModule, List<File>>): Boolean {
        if (!hasGradleWrapper() || changesByModule.isEmpty()) return false
        val allFiles = changesByModule.values.flatten()
        if (allFiles.isEmpty()) return false
        val allExistingKotlin = allFiles.all { f ->
            f.isFile && (f.extension.equals("kt", ignoreCase = true) || f.extension.equals("kts", ignoreCase = true))
        }
        if (!allExistingKotlin) return false

        val kspExclusions = kspChangeDetector.buildKspExclusionFlags(changesByModule, ::resolveModuleVariant)
        for (module in changesByModule.keys) {
            val modVar = resolveModuleVariant(module)
            val hasKspGenerated = File(module.moduleDir, "build/generated/ksp/$modVar").isDirectory
            if (hasKspGenerated) {
                val capVar = modVar.replaceFirstChar { it.uppercaseChar() }
                val expectedSkipSpec = "${module.gradlePath}:ksp${capVar}Kotlin"
                if (expectedSkipSpec !in kspExclusions) {
                    verboseLogger?.log("KSP skeleton changed in ${module.gradlePath}; falling back to Gradle compile")
                    return false
                }
            }
        }
        return true
    }

    private fun tryCompileModulesWithWarmKotlinc(
        changesByModule: Map<GradleModule, List<File>>
    ): Result<Unit>? {
        val orderedEntries = changesByModule.entries.toList()
        val stagedPatches = mutableListOf<Pair<String, File>>()

        for ((module, files) in orderedEntries) {
            val modVar = resolveModuleVariant(module)
            val capVar = modVar.replaceFirstChar { it.uppercaseChar() }
            val task = resolveKotlinCompileTask(module, modVar, capVar)
            val baseDirs = candidateClassDirs(module, modVar)
            val recorded = synchronized(moduleRecordLock(module.gradlePath)) {
                KotlinCompileArgsRecorder.getOrRecord(
                    projectRoot = projectRoot,
                    module = module,
                    modVariant = modVar,
                    taskName = task,
                    classOutputDirsToPreserve = baseDirs,
                    gradleBin = resolveGradleWrapper(),
                    gradleConfig = activeGradleConfig,
                    commandRunner = commandRunner,
                    logger = verboseLogger
                )
            } ?: return null

            val priorPatches = collectPriorPatchDirsForModule(module)
            val patchDir = File(
                module.moduleDir,
                "build/tmp/debroid-hotreload/patches/$modVar/patch_${++patchDirCounter}"
            )
            val compileRes = WarmKotlinCompiler.compileFiles(
                recorded = recorded,
                sourceFiles = files,
                outputDir = patchDir,
                priorPatchDirs = priorPatches,
                moduleBaseClassDirs = baseDirs,
                logger = verboseLogger
            )
            if (compileRes.isFailure) {
                patchDir.deleteRecursively()
                val errText = compileRes.exceptionOrNull()?.message.orEmpty()
                val hasRealKotlincError = errText.lineSequence().any { kotlincErrorRegex.containsMatchIn(it) } ||
                    errText.contains("error:", ignoreCase = true)
                return if (hasRealKotlincError) {
                    compileRes
                } else {
                    verboseLogger?.log("Warm kotlinc unavailable/failed ($errText); falling back to Gradle")
                    null
                }
            }
            stagedPatches.add(module.gradlePath to patchDir)
            sessionPatchDirsByModule.getOrPut(module.gradlePath) { mutableListOf() }.add(patchDir)
        }
        lastFreshPatchDirsByModule = stagedPatches.toMap()
        return Result.success(Unit)
    }

    private fun collectPriorPatchDirsForModule(module: GradleModule): List<File> {
        val result = ArrayList<File>()
        sessionPatchDirsByModule[module.gradlePath]?.asReversed()?.let(result::addAll)
        for (depPath in module.dependencies) {
            sessionPatchDirsByModule[depPath]?.asReversed()?.let(result::addAll)
        }
        for ((path, dirs) in sessionPatchDirsByModule) {
            if (path != module.gradlePath && path !in module.dependencies) {
                result.addAll(dirs.asReversed())
            }
        }
        return result
    }

    private fun compileModulesViaGradle(changesByModule: Map<GradleModule, List<File>>): Result<String> {
        val tasks = buildGradleTasksForModules(changesByModule)
        val gradlew = resolveGradleWrapper()
        val gradleFlags = listOf("--console=plain", "-p", projectRoot.absolutePath) +
            activeGradleConfig.buildJvmAndExtraFlags()
        val kspFlags = kspChangeDetector.buildKspExclusionFlags(changesByModule, ::resolveModuleVariant)

        val t0 = System.currentTimeMillis()
        var compileResult = executeGradleCompile(gradlew, tasks, gradleFlags + kspFlags, changesByModule)
        if (compileResult.isFailure && kspFlags.isNotEmpty()) {
            val errText = compileResult.exceptionOrNull()?.message.orEmpty()
            if (shouldRetryWithoutKspSkip(errText)) {
                compileResult = executeGradleCompile(gradlew, tasks, gradleFlags, changesByModule)
            }
        }
        if (compileResult.isSuccess) {
            for (mod in changesByModule.keys) {
                sessionPatchDirsByModule.remove(mod.gradlePath)?.forEach { dir ->
                    runCatching { dir.deleteRecursively() }
                }
            }
        }
        verboseLogger?.log(
            "Gradle compile tasks=$tasks completed=${compileResult.isSuccess} in ${System.currentTimeMillis() - t0}ms"
        )
        return compileResult
    }

    private fun compileAffectedDependentsIfNeeded(
        changesByModule: Map<GradleModule, List<File>>,
        primaryClasses: List<ModifiedClassEntry>,
        combinedClasses: LinkedHashMap<String, ModifiedClassEntry>,
        onDependentReloading: ((HotReloadEvent.Reloading) -> Unit)?
    ): DependentCompileStats {
        if (primaryClasses.none { it.hasCrossModuleChange }) {
            return DependentCompileStats()
        }
        return if (commandRunner is DefaultCommandRunner) {
            compileDependentsFromBytecode(changesByModule, primaryClasses, combinedClasses, onDependentReloading)
        } else {
            compileDependentsViaMockGradle(changesByModule, primaryClasses, combinedClasses)
        }
    }

    private fun compileDependentsFromBytecode(
        changesByModule: Map<GradleModule, List<File>>,
        primaryClasses: List<ModifiedClassEntry>,
        combinedClasses: LinkedHashMap<String, ModifiedClassEntry>,
        onDependentReloading: ((HotReloadEvent.Reloading) -> Unit)?
    ): DependentCompileStats {
        val depStartMs = System.currentTimeMillis()
        val allEditedFiles = changesByModule.values.flatten().toSet()
        val defaultTrigger = allEditedFiles.firstOrNull()?.name ?: "edited file"
        val impacts = primaryClasses.map { entry ->
            val triggerName = changesByModule[knownModulesByPath[entry.modulePath]]
                ?.firstOrNull { entry.className.substringAfterLast('.').startsWith(it.nameWithoutExtension) }
                ?.name
                ?: defaultTrigger
            BytecodeDependentFinder.TriggeredImpact(
                triggerFileName = triggerName,
                impact = ClassBytecodeAnalyzer.extractOutboundImpact(
                    entry.previousClassBytes,
                    entry.unpatchedCurrentBytes
                )
            )
        }
        val noImpacts = impacts.all { it.impact.isEmpty() } &&
            redirectedInterfacesByModule.values.all { it.isEmpty() }
        if (noImpacts) {
            return DependentCompileStats()
        }

        val batches = BytecodeDependentFinder.findAffectedSourceFiles(
            impacts = impacts,
            watchedModules = knownModulesByPath.values,
            alreadyEditedFiles = allEditedFiles,
            classBytesForModule = ::getOrLoadModuleClassBytesForScan
        )
        var extraDiffMs = 0L
        for (batch in batches) {
            synchronized(snapshotLock) {
                if (batch.module.gradlePath !in classMetaByModule) {
                    snapshotSingleModule(batch.module)
                }
            }
            onDependentReloading?.invoke(
                HotReloadEvent.Reloading(
                    modules = listOf(batch.module.gradlePath),
                    files = batch.formatFileDescriptions()
                )
            )
            val batchMap = mapOf(batch.module to batch.filesWithReasons.keys.toList())
            lastFreshPatchDirsByModule = emptyMap()
            if (compilePrimaryModules(batchMap).isSuccess) {
                val d0 = System.currentTimeMillis()
                when (val depRes = collectModifiedClassesSafe(batchMap, lastFreshPatchDirsByModule)) {
                    is ClassCollectionResult.Incompatible -> {
                        return DependentCompileStats(
                            dependentsCompileMs = System.currentTimeMillis() - depStartMs,
                            extraDiffMs = extraDiffMs + (System.currentTimeMillis() - d0),
                            incompatibleReason = depRes.reason
                        )
                    }
                    is ClassCollectionResult.Failed -> {
                        return DependentCompileStats(
                            dependentsCompileMs = System.currentTimeMillis() - depStartMs,
                            extraDiffMs = extraDiffMs + (System.currentTimeMillis() - d0),
                            toolErrorMessage = depRes.message
                        )
                    }
                    is ClassCollectionResult.Collected -> {
                        extraDiffMs += (System.currentTimeMillis() - d0)
                        depRes.entries.forEach { combinedClasses[it.className] = it }
                    }
                }
            }
        }
        val totalDepCompileMs = (System.currentTimeMillis() - depStartMs - extraDiffMs).coerceAtLeast(0L)
        return DependentCompileStats(dependentsCompileMs = totalDepCompileMs, extraDiffMs = extraDiffMs)
    }

    private fun compileDependentsViaMockGradle(
        changesByModule: Map<GradleModule, List<File>>,
        primaryClasses: List<ModifiedClassEntry>,
        combinedClasses: LinkedHashMap<String, ModifiedClassEntry>
    ): DependentCompileStats {
        val crossModuleChangedModules = primaryClasses.asSequence()
            .filter { it.hasCrossModuleChange }
            .mapNotNull { knownModulesByPath[it.modulePath] }
            .toSet()
        val dependentModules = if (crossModuleChangedModules.isNotEmpty() && knownModulesByPath.size > 1) {
            GradleProjectLayout.findTransitiveDependents(
                changedModules = crossModuleChangedModules,
                allModules = knownModulesByPath.values
            ).filter { it !in changesByModule.keys }
        } else {
            emptyList()
        }
        for (depModule in dependentModules) {
            if (depModule.gradlePath !in classMetaByModule) {
                snapshotSingleModule(depModule)
            }
        }
        val activeDependents = dependentModules.filter { dep ->
            classMetaByModule[dep.gradlePath]?.isNotEmpty() == true
        }
        if (activeDependents.isEmpty()) return DependentCompileStats()

        val depStartMs = System.currentTimeMillis()
        val depChanges = activeDependents.associateWith { emptyList<File>() }
        val depTasks = buildGradleTasksForModules(depChanges)
        val depKspFlags = activeDependents.mapNotNull { dep ->
            val modVar = resolveModuleVariant(dep)
            val capVar = modVar.replaceFirstChar { it.uppercaseChar() }
            val kspDir = File(dep.moduleDir, "build/generated/ksp/$modVar")
            if (kspDir.isDirectory) listOf("-x", "${dep.gradlePath}:ksp${capVar}Kotlin") else null
        }.flatten()
        val gradlew = resolveGradleWrapper()
        val depFlags = listOf("--console=plain", "-p", projectRoot.absolutePath) +
            activeGradleConfig.buildJvmAndExtraFlags() + depKspFlags
        val depResult = executeGradleCompile(gradlew, depTasks, depFlags, depChanges)
        val depCompileMs = System.currentTimeMillis() - depStartMs
        var extraDiff = 0L
        if (depResult.isSuccess) {
            val d0 = System.currentTimeMillis()
            when (val depRes = collectModifiedClassesSafe(depChanges)) {
                is ClassCollectionResult.Incompatible -> {
                    return DependentCompileStats(
                        dependentsCompileMs = depCompileMs,
                        extraDiffMs = System.currentTimeMillis() - d0,
                        incompatibleReason = depRes.reason
                    )
                }
                is ClassCollectionResult.Failed -> {
                    return DependentCompileStats(
                        dependentsCompileMs = depCompileMs,
                        extraDiffMs = System.currentTimeMillis() - d0,
                        toolErrorMessage = depRes.message
                    )
                }
                is ClassCollectionResult.Collected -> {
                    extraDiff = System.currentTimeMillis() - d0
                    depRes.entries.forEach { combinedClasses[it.className] = it }
                }
            }
        }
        return DependentCompileStats(dependentsCompileMs = depCompileMs, extraDiffMs = extraDiff)
    }

    private fun getOrLoadModuleClassBytesForScan(module: GradleModule): Map<String, ByteArray> {
        classBytesByModule[module.gradlePath]?.takeIf { it.isNotEmpty() }?.let { return it }
        val files = scanModuleClassFiles(module)
        if (files.isEmpty()) return emptyMap()
        val loaded = LinkedHashMap<String, ByteArray>(files.size)
        for ((clsName, file) in files) {
            runCatching { file.readBytes() }.getOrNull()?.let { loaded[clsName] = it }
        }
        return loaded
    }

    private fun executeGradleCompile(
        gradlew: String,
        tasks: List<String>,
        gradleFlags: List<String>,
        changesByModule: Map<GradleModule, List<File>> = emptyMap()
    ): Result<String> {
        var compileResult = runGradleTasks(projectRoot, gradlew, tasks, gradleFlags)
        if (compileResult.isFailure) {
            val firstErr = compileResult.exceptionOrNull()?.message.orEmpty()
            val fallbackJdk = GradleJvmResolver.findFallbackJavaHomeForError(firstErr, activeGradleConfig.javaHome)
            if (fallbackJdk != null) {
                activeGradleConfig = activeGradleConfig.copy(javaHome = fallbackJdk)
                val updatedFlags = gradleFlags.filterNot { it.startsWith("-Dorg.gradle.java.home=") } +
                    activeGradleConfig.buildJvmAndExtraFlags().filter { it.startsWith("-Dorg.gradle.java.home=") }
                compileResult = runGradleTasks(projectRoot, gradlew, tasks, updatedFlags)
            }
        }
        if (compileResult.isFailure) {
            val rawError = compileResult.exceptionOrNull()?.message.orEmpty()
            val retryTasks = resolveFallbackTasksOnTaskNotFound(tasks, rawError)
            if (retryTasks != null) {
                compileResult = runGradleTasks(projectRoot, gradlew, retryTasks, gradleFlags)
            } else if (shouldRetryPerIncludedBuild(rawError, changesByModule)) {
                compileResult = compilePerBuildRoot(gradlew, changesByModule)
            }
        }
        return compileResult
    }

    private fun shouldRetryPerIncludedBuild(
        rawError: String,
        changesByModule: Map<GradleModule, List<File>>
    ): Boolean {
        if (changesByModule.keys.none { it.includedBuildRoot != null }) return false
        return rawError.contains("not found in root project", ignoreCase = true) ||
            rawError.contains("not found in project", ignoreCase = true) ||
            rawError.contains("Included build", ignoreCase = true)
    }

    private fun compilePerBuildRoot(
        defaultGradlew: String,
        changesByModule: Map<GradleModule, List<File>>
    ): Result<String> {
        val grouped = changesByModule.entries.groupBy { it.key.includedBuildRoot ?: projectRoot }
        for ((targetRoot, entries) in grouped) {
            val localMap = entries.associate { (mod, files) ->
                val effectivePath = if (targetRoot != projectRoot) mod.localGradlePath else mod.gradlePath
                mod.copy(gradlePath = effectivePath) to files
            }
            val rawTasks = buildGradleTasksForModules(localMap).map { spec ->
                if (spec.startsWith("::")) spec.removePrefix(":") else spec
            }
            val bin = resolveGradleWrapperForDir(targetRoot) ?: defaultGradlew
            val flags = listOf("--console=plain", "-p", targetRoot.absolutePath) +
                activeGradleConfig.buildJvmAndExtraFlags()
            val res = runGradleTasks(targetRoot, bin, rawTasks, flags)
            if (res.isFailure) return res
        }
        return Result.success("")
    }

    private fun runGradleTasks(
        targetProjectRoot: File,
        gradlew: String,
        tasks: List<String>,
        gradleFlags: List<String>
    ): Result<String> {
        if (commandRunner is DefaultCommandRunner) {
            val inProcessRes = InProcessGradleRunner.tryRunTasks(
                projectRoot = targetProjectRoot,
                tasks = tasks,
                gradleFlags = gradleFlags,
                javaHome = activeGradleConfig.javaHome
            )
            if (inProcessRes != null) {
                return inProcessRes
            }
        }
        val env = activeGradleConfig.buildEnvironment()
        val cmd = listOf(gradlew) + tasks + gradleFlags
        return if (env.isEmpty()) {
            commandRunner.runCommand(cmd, COMPILE_TIMEOUT_SECONDS)
        } else {
            commandRunner.runCommand(cmd, COMPILE_TIMEOUT_SECONDS, env)
        }
    }

    private fun shouldRetryWithoutKspSkip(rawError: String): Boolean {
        if (rawError.contains("not found in project", ignoreCase = true)) return true
        val hasDirectKotlincError = rawError.lineSequence().any { kotlincErrorRegex.containsMatchIn(it) }
        if (!hasDirectKotlincError) return true
        return rawError.contains("Hilt_") || rawError.contains("_Factory") || rawError.contains("_Impl")
    }

    internal fun resolveFallbackTasksOnTaskNotFound(
        originalTasks: List<String>,
        rawError: String
    ): List<String>? {
        val match = taskNotFoundRegex.find(rawError) ?: return null
        val missingTask = match.groupValues[1]
        val projectPath = match.groupValues[2]
        val candidatesLine = rawError.lines().firstOrNull { it.contains("Some candidates are:") }.orEmpty()
        val candidateTasks = candidateTaskRegex.findAll(candidatesLine)
            .map { it.groupValues[1] }
            .filter { it != missingTask && (it.contains("Kotlin") || it == "compileAndroidMain") }
            .toList()
        val replacementTask = candidateTasks.firstOrNull { it.endsWith("DebugKotlin") }
            ?: candidateTasks.firstOrNull()
            ?: if (missingTask != "compileDebugKotlin" && missingTask.endsWith("DebugKotlin")) {
                "compileDebugKotlin"
            } else {
                null
            } ?: return null

        val targetSpec = "$projectPath:$missingTask"
        val updated = originalTasks.map { if (it == targetSpec) "$projectPath:$replacementTask" else it }
        return updated.takeIf { it != originalTasks }
    }

    private data class ModifiedClassEntry(
        val modulePath: String,
        val className: String,
        val originalFile: File,
        val previousClassBytes: ByteArray?,
        val unpatchedCurrentBytes: ByteArray,
        val mergedBytes: ByteArray,
        val hasCrossModuleChange: Boolean = false,
        val reinitClinit: Boolean = false,
        val resetScopeKeys: Set<Int> = emptySet(),
        val resetScope: Boolean = false,
        val changedScopeKeys: Set<Int> = emptySet(),
        val invalidateAllClassScopes: Boolean = true,
        val staticFieldUpdates: List<StaticFieldUpdate> = emptyList()
    )

    private data class D8BatchContext(
        val d8Path: String,
        val baseFlags: List<String>,
        val stagingDir: File,
        val mergedInputsDir: File,
        val perClassOutDir: File
    )

    private sealed class ClassCollectionResult {
        data class Collected(val entries: List<ModifiedClassEntry>) : ClassCollectionResult()
        data class Incompatible(val reason: String) : ClassCollectionResult()
        data class Failed(val message: String) : ClassCollectionResult()
    }

    private inner class ModuleCollectState(
        val module: GradleModule,
        val previousMeta: Map<String, ClassFileMeta>,
        val previousBytesMap: Map<String, ByteArray>,
        val candidateClasses: Map<String, File>,
        val fullClassesProvider: () -> Map<String, File>,
        val editedBaseNames: Set<String>,
        val redirectedIfaces: MutableMap<String, List<Pair<String, String>>>
    ) {
        val currentClasses: Map<String, File> by lazy(fullClassesProvider)
        val updatedMeta = previousMeta.toMutableMap()
        val updatedBytesMap = previousBytesMap.toMutableMap()
        val activeRenames = activeClassRenamesByModule[module.gradlePath]
            ?.let { LinkedHashMap(it) }
            ?: LinkedHashMap()
        val activeFieldRenames = activeFieldRenamesByModule[module.gradlePath]
            ?.let { LinkedHashMap(it) }
            ?: LinkedHashMap()
        val activeMethodRenames = activeMethodRenamesByModule[module.gradlePath]
            ?.let { LinkedHashMap(it) }
            ?: LinkedHashMap()
        val newlyRenamedClasses = LinkedHashMap<String, String>()
        val newlyRenamedFields = LinkedHashMap<ClassBytecodeAnalyzer.MemberKey, String>()
        val newlyRenamedMethods = LinkedHashMap<ClassBytecodeAnalyzer.MemberKey, String>()
        private val pairedSingletonHolders = HashSet<String>()
        val newlyRedirectedIfaces = LinkedHashMap<String, List<Pair<String, String>>>()
        val synthesizedDefaultImplsByClass = LinkedHashMap<String, Pair<File, ByteArray>>()
        val interfaceStaticFieldUpdates = mutableListOf<StaticFieldUpdate>()
        var anyInterfaceCrossModuleChange = false
        var structuralIncompatibleReason: String? = null
        val modifiedRawBytesByClass = LinkedHashMap<String, Pair<File, ByteArray>>()

        fun resolveClassBytes(internalName: String): ByteArray? {
            val dotName = internalName.replace('/', '.')
            updatedBytesMap[dotName]?.let { return it }
            val file = candidateClasses[dotName] ?: currentClasses[dotName] ?: return null
            if (!file.exists()) return null
            return file.readBytes().also { updatedBytesMap[dotName] = it }
        }

        fun scanModifiedCandidates() {
            for ((className, classFile) in candidateClasses) {
                val prevMeta = previousMeta[className]
                val curLastModified = classFile.lastModified()
                val curLength = classFile.length()

                if (isUnchangedClassFile(prevMeta, curLastModified, curLength)) {
                    updatedMeta[className] = prevMeta!!
                    continue
                }

                val currentBytes = classFile.readBytes()
                val hash = sha256(currentBytes)
                updatedMeta[className] = ClassFileMeta(curLastModified, currentBytes.size.toLong(), hash)

                val simpleName = className.substringAfterLast('.')
                val matchesEditedSource = editedBaseNames.any { base -> matchesEditedSourceName(simpleName, base) }
                val isModified = isClassModified(
                    prevHash = prevMeta?.sha256,
                    currentHash = hash,
                    hasNoPreviousHashes = previousMeta.isEmpty(),
                    matchesEditedSource = matchesEditedSource
                )
                if (!isModified) continue

                if (!tryHandleNonStructuralInterfaceChange(className, simpleName, classFile, currentBytes)) {
                    modifiedRawBytesByClass[className] = classFile to currentBytes
                }
            }
            ensureRedirectedDefaultImplsSynthesized()
        }

        private fun tryHandleNonStructuralInterfaceChange(
            className: String,
            simpleName: String,
            classFile: File,
            currentBytes: ByteArray
        ): Boolean {
            val isKnownInterface = if (ClassBytecodeAnalyzer.isInterfaceClass(currentBytes)) {
                className in previousMeta || lookupInstalledDexMembers(className) != null
            } else {
                false
            }
            if (!isKnownInterface) return false

            val internalIface = className.replace('.', '/')
            val prevBytes = previousBytesMap[className]
            if (prevBytes != null && !ClassBytecodeAnalyzer.hasExecutableBytecodeChange(prevBytes, currentBytes)) {
                updatedBytesMap[className] = currentBytes
                if (internalIface in redirectedIfaces) {
                    recordSynthesizedDefaultImpls(className, simpleName, classFile, currentBytes)
                }
                return true
            }
            if (ClassBytecodeAnalyzer.hasInterfaceStructureChange(prevBytes, currentBytes)) {
                structuralIncompatibleReason = "INTERFACE_STRUCTURE_CHANGED:$simpleName"
                return true
            }

            updatedBytesMap[className] = currentBytes
            if (previousMeta.isNotEmpty() &&
                ClassBytecodeAnalyzer.hasCrossModuleVisibleChange(prevBytes, currentBytes)
            ) {
                anyInterfaceCrossModuleChange = true
            }
            val staticDiff = ClassBytecodeAnalyzer.prepareStaticFieldUpdates(prevBytes, currentBytes)
            interfaceStaticFieldUpdates.addAll(staticDiff.constantFieldUpdates)
            if (recordSynthesizedDefaultImpls(className, simpleName, classFile, currentBytes)) {
                val defaults = ClassBytecodeAnalyzer.extractInterfaceDefaultMethods(currentBytes)
                redirectedIfaces[internalIface] = defaults
                newlyRedirectedIfaces[internalIface] = defaults
            }
            return true
        }

        private fun recordSynthesizedDefaultImpls(
            className: String,
            simpleName: String,
            classFile: File,
            interfaceBytes: ByteArray
        ): Boolean {
            val synthesized = ClassBytecodeAnalyzer.synthesizeDefaultImplsFromInterface(interfaceBytes) ?: return false
            val defaultImplsName = "$className\$DefaultImpls"
            val defaultImplsFile = currentClasses[defaultImplsName]
                ?: File(classFile.parentFile, "$simpleName\$DefaultImpls.class")
            synthesizedDefaultImplsByClass[defaultImplsName] = defaultImplsFile to synthesized
            return true
        }

        private fun ensureRedirectedDefaultImplsSynthesized() {
            for (className in modifiedRawBytesByClass.keys.toList()) {
                if (!className.endsWith("\$DefaultImpls") || className in synthesizedDefaultImplsByClass) continue
                val ifaceName = className.removeSuffix("\$DefaultImpls")
                if (ifaceName.replace('.', '/') !in redirectedIfaces) continue
                val ifaceFile = currentClasses[ifaceName] ?: continue
                val ifaceBytes = updatedBytesMap[ifaceName] ?: ifaceFile.takeIf { it.exists() }?.readBytes() ?: continue
                recordSynthesizedDefaultImpls(ifaceName, ifaceName.substringAfterLast('.'), ifaceFile, ifaceBytes)
            }
        }

        fun collectNewlyRedirectedInterfaceCallers() {
            if (newlyRedirectedIfaces.isEmpty()) return
            for ((className, classFile) in currentClasses) {
                if (className in modifiedRawBytesByClass || className in synthesizedDefaultImplsByClass) {
                    continue
                }
                val rawBytes = classFile.readBytes()
                val bridged = ClassBytecodeAnalyzer.injectMissingInterfaceDefaultBridges(
                    classBytes = rawBytes,
                    defaultMethodsByIface = newlyRedirectedIfaces,
                    classBytesLookup = ::resolveClassBytes
                )
                val rewritten = ClassBytecodeAnalyzer.rewriteInterfaceSpecialCallsToDefaultImpls(
                    classBytes = bridged,
                    interfaceInternalNames = newlyRedirectedIfaces.keys
                )
                if (!rewritten.contentEquals(rawBytes)) {
                    modifiedRawBytesByClass[className] = classFile to rawBytes
                }
            }
        }

        @Suppress("CyclomaticComplexMethod", "LongMethod")
        fun detectAndRegisterAnonymousClassRenames() {
            // Pair first, then drop: pull ALL renamable disk classes of any touched owner into
            // pairing before any unchanged-class / namesake check can drop a shifted sibling.
            val touchedOwners = HashSet<String>()
            for ((diskClassName, fileAndBytes) in modifiedRawBytesByClass) {
                val diskInt = diskClassName.replace('.', '/')
                if (ClassBytecodeAnalyzer.isRenamableSyntheticOrAnonymousClass(fileAndBytes.second)) {
                    touchedOwners.add(ClassBytecodeAnalyzer.extractRenamableOwnerInternalName(diskInt))
                } else {
                    touchedOwners.add(diskInt)
                }
            }
            if (touchedOwners.isEmpty()) return

            for ((diskClassName, classFile) in candidateClasses) {
                if (diskClassName in modifiedRawBytesByClass) continue
                val diskInt = diskClassName.replace('.', '/')
                if (!ClassBytecodeAnalyzer.isRenamableClassName(diskInt)) continue
                val owner = ClassBytecodeAnalyzer.extractRenamableOwnerInternalName(diskInt)
                if (owner !in touchedOwners) continue
                if (!classFile.exists()) continue
                val bytes = classFile.readBytes()
                if (ClassBytecodeAnalyzer.isRenamableSyntheticOrAnonymousClass(bytes)) {
                    modifiedRawBytesByClass[diskClassName] = classFile to bytes
                }
            }

            val renamableModified = modifiedRawBytesByClass.entries
                .filter { (_, fileAndBytes) ->
                    ClassBytecodeAnalyzer.isRenamableSyntheticOrAnonymousClass(fileAndBytes.second)
                }
            if (renamableModified.isEmpty()) return

            val previousActiveRenames = activeRenames.toMap()
            val byOwner = renamableModified.groupBy { (diskClassName, _) ->
                ClassBytecodeAnalyzer.extractRenamableOwnerInternalName(diskClassName.replace('.', '/'))
            }
            val orderedOwners = byOwner.keys.sortedWith(
                compareBy<String>({ if (it.contains("ComposableSingletons\$")) 0 else 1 }, { it })
            )

            for (ownerInternal in orderedOwners) {
                val diskItems = byOwner[ownerInternal].orEmpty()
                    .sortedWith { a, b -> ClassBytecodeAnalyzer.compareNaturalClassNames(a.key, b.key) }

                // Drop stale rename rules for disk classes of this owner that no longer exist in the new compile
                val existingDiskInternalsForOwner = candidateClasses.keys
                    .map { it.replace('.', '/') }
                    .filter { ClassBytecodeAnalyzer.extractRenamableOwnerInternalName(it) == ownerInternal }
                    .toSet()
                val staleKeys = activeRenames.keys.filter { diskInt ->
                    ClassBytecodeAnalyzer.extractRenamableOwnerInternalName(diskInt) == ownerInternal &&
                        diskInt !in existingDiskInternalsForOwner
                }
                staleKeys.forEach { activeRenames.remove(it) }

                // Reserve running targets still held by unmodified disk classes of this owner
                val claimedRunning = HashSet<String>()
                for (diskClass in candidateClasses.keys) {
                    if (diskClass in modifiedRawBytesByClass) continue
                    val diskInt = diskClass.replace('.', '/')
                    if (ClassBytecodeAnalyzer.extractRenamableOwnerInternalName(diskInt) != ownerInternal) continue
                    val targetInt = previousActiveRenames[diskInt] ?: diskInt
                    claimedRunning.add(targetInt)
                }

                // Collect available running classes for this owner in natural file order
                data class RunningCandidate(
                    val internalName: String,
                    val bytes: ByteArray,
                    val contentKey: String?
                )
                val runningPool = previousBytesMap.entries
                    .mapNotNull { (runClassName, runBytes) ->
                        val runInt = runClassName.replace('.', '/')
                        if (!ClassBytecodeAnalyzer.isRenamableClassName(runInt)) return@mapNotNull null
                        if (ClassBytecodeAnalyzer.extractRenamableOwnerInternalName(runInt) != ownerInternal) {
                            return@mapNotNull null
                        }
                        if (runInt in claimedRunning) return@mapNotNull null
                        RunningCandidate(
                            internalName = runInt,
                            bytes = runBytes,
                            contentKey = ClassBytecodeAnalyzer.computeRenamableClassContentKey(runBytes, ownerInternal)
                        )
                    }
                    .sortedWith { a, b ->
                        ClassBytecodeAnalyzer.compareNaturalClassNames(a.internalName, b.internalName)
                    }

                // Pass 1: Pair renumbered lambdas & anonymous classes by normalized content (1-to-1 in file order).
                // When duplicate lambdas share a contentKey, pair strictly in natural file order so shifting
                // never collides or swaps two identical lambdas (e.g., repeated dialog "Go" / "Cancel" buttons).
                val unmatched = mutableListOf<Map.Entry<String, Pair<File, ByteArray>>>()
                val diskWithKeys = diskItems.map { entry ->
                    val diskInternal = entry.key.replace('.', '/')
                    val keySourceBytes = if (activeFieldRenames.isNotEmpty() || activeMethodRenames.isNotEmpty()) {
                        ClassBytecodeAnalyzer.remapClassMemberNames(
                            entry.value.second,
                            activeFieldRenames,
                            activeMethodRenames
                        )
                    } else {
                        entry.value.second
                    }
                    val diskKey = ClassBytecodeAnalyzer.computeRenamableClassContentKey(
                        keySourceBytes,
                        ownerInternal
                    )
                    Triple(entry, diskInternal, diskKey)
                }
                val runningByKey = runningPool
                    .filter { it.contentKey != null }
                    .groupBy { it.contentKey!! }
                val diskByKey = diskWithKeys
                    .filter { it.third != null }
                    .groupBy { it.third!! }
                val matchedTargetByDiskInternal = HashMap<String, String>()

                for ((contentKey, diskGroup) in diskByKey) {
                    val runGroup = runningByKey[contentKey].orEmpty()
                    if (runGroup.isEmpty()) continue
                    val runByInternal = runGroup.associateBy { it.internalName }
                    val prevTargets = diskGroup.map { (_, dInt, _) -> previousActiveRenames[dInt] ?: dInt }
                    val allStayAtPrevious = prevTargets.toSet().size == diskGroup.size &&
                        prevTargets.all { it in runByInternal && it !in claimedRunning }
                    if (allStayAtPrevious && diskGroup.size == runGroup.size) {
                        for (i in diskGroup.indices) {
                            val dInt = diskGroup[i].second
                            val prevTarget = prevTargets[i]
                            if (claimedRunning.add(prevTarget)) {
                                matchedTargetByDiskInternal[dInt] = prevTarget
                            }
                        }
                    } else {
                        val availRuns = runGroup.filter { it.internalName !in claimedRunning }
                        val pairCount = minOf(diskGroup.size, availRuns.size)
                        for (i in 0..<pairCount) {
                            val dInt = diskGroup[i].second
                            val rInt = availRuns[i].internalName
                            if (claimedRunning.add(rInt)) {
                                matchedTargetByDiskInternal[dInt] = rInt
                            }
                        }
                    }
                }

                for ((entry, diskInternal, _) in diskWithKeys) {
                    val matchedInternal = matchedTargetByDiskInternal[diskInternal]
                    if (matchedInternal != null) {
                        if (matchedInternal == diskInternal) {
                            activeRenames.remove(diskInternal)
                        } else {
                            activeRenames[diskInternal] = matchedInternal
                            if (previousActiveRenames[diskInternal] != matchedInternal) {
                                newlyRenamedClasses[diskInternal] = matchedInternal
                            }
                            verboseLogger?.log(
                                "paired by content: ${diskInternal.substringAfterLast('/')} -> " +
                                    matchedInternal.substringAfterLast('/')
                            )
                        }
                    } else {
                        unmatched.add(entry)
                    }
                }

                // Pass 2: Pair remaining unmatched classes by prior target / same name; assign $hr<n> only on
                // claimed collisions or hierarchy changes.
                for (entry in unmatched.sortedBy { it.key.length }) {
                    val diskInternal = entry.key.replace('.', '/')
                    val rawBytes = entry.value.second
                    val preferredTarget = previousActiveRenames[diskInternal]
                        ?: ClassBytecodeAnalyzer.remapSingleInternalClassName(diskInternal, activeRenames)

                    if (preferredTarget in claimedRunning) {
                        val renamedInternal = "${diskInternal}\$hr${++classRenameCounter}"
                        activeRenames[diskInternal] = renamedInternal
                        newlyRenamedClasses[diskInternal] = renamedInternal
                        claimedRunning.add(renamedInternal)
                        continue
                    }

                    val prevLoadedBytes = previousBytesMap[preferredTarget.replace('/', '.')]
                    if (prevLoadedBytes == null) {
                        claimedRunning.add(preferredTarget)
                        if (preferredTarget != diskInternal) {
                            activeRenames[diskInternal] = preferredTarget
                        } else {
                            activeRenames.remove(diskInternal)
                        }
                        continue
                    }

                    val provisionalBytes = ClassBytecodeAnalyzer.remapInternalClassNames(rawBytes, activeRenames)
                    if (ClassBytecodeAnalyzer.hasRenamableSchemaChange(prevLoadedBytes, provisionalBytes)) {
                        val renamedInternal = "${diskInternal}\$hr${++classRenameCounter}"
                        activeRenames[diskInternal] = renamedInternal
                        newlyRenamedClasses[diskInternal] = renamedInternal
                        claimedRunning.add(renamedInternal)
                    } else {
                        claimedRunning.add(preferredTarget)
                        if (preferredTarget != diskInternal) {
                            activeRenames[diskInternal] = preferredTarget
                            if (previousActiveRenames[diskInternal] != preferredTarget) {
                                newlyRenamedClasses[diskInternal] = preferredTarget
                            }
                        } else {
                            activeRenames.remove(diskInternal)
                        }
                    }
                }
                if (ownerInternal.substringAfterLast('/').startsWith("ComposableSingletons\$")) {
                    detectComposableSingletonSlotRenames(ownerInternal)
                }
            }
        }

        fun detectComposableSingletonSlotRenames() {
            for (name in modifiedRawBytesByClass.keys) {
                if (name.substringAfterLast('.').startsWith("ComposableSingletons\$")) {
                    detectComposableSingletonSlotRenames(name.replace('.', '/'))
                }
            }
        }

        private fun matchSingletonIndyMethods(
            runningHolder: ByteArray,
            diskHolder: ByteArray,
            previousRenames: Map<ClassBytecodeAnalyzer.MemberKey, String>,
            reservedNames: Set<String>
        ): Map<ClassBytecodeAnalyzer.MemberKey, String> {
            val diskBodies = ClassBytecodeAnalyzer.extractComposableSingletonIndyBodies(diskHolder)
            if (diskBodies.isEmpty()) return emptyMap()
            val runningBodies = ClassBytecodeAnalyzer.extractComposableSingletonIndyBodies(runningHolder)
            val runningByBody = runningBodies.entries.groupBy({ it.value }, { it.key })
            val matched = LinkedHashMap<ClassBytecodeAnalyzer.MemberKey, String>()
            val claimed = HashSet<ClassBytecodeAnalyzer.MemberKey>()
            for ((key, body) in diskBodies) {
                val candidate = runningByBody[body]?.firstOrNull { it !in claimed } ?: continue
                claimed.add(candidate)
                matched[key] = candidate.name
            }
            val diskNames = diskBodies.keys.mapTo(HashSet()) { it.name }
            for (key in diskBodies.keys - matched.keys) {
                val preferred = key.copy(name = previousRenames[key] ?: key.name)
                if ((preferred in runningBodies || preferred.name !in reservedNames) && claimed.add(preferred)) {
                    matched[key] = preferred.name
                    continue
                }
                var fresh: ClassBytecodeAnalyzer.MemberKey
                do {
                    fresh = key.copy(name = "${key.name}\$hr${++classRenameCounter}")
                } while (fresh.name in reservedNames || fresh.name in diskNames || !claimed.add(fresh))
                matched[key] = fresh.name
            }
            return matched.filter { (key, target) -> key.name != target }
        }

        @Suppress("CyclomaticComplexMethod", "LongMethod")
        private fun detectComposableSingletonSlotRenames(holderInternal: String) {
            if (!pairedSingletonHolders.add(holderInternal)) return
            val holderDot = holderInternal.replace('/', '.')
            val runningHolderBytes = previousBytesMap[holderDot] ?: return
            val diskHolderFileAndBytes = modifiedRawBytesByClass[holderDot]
                ?: candidateClasses[holderDot]?.takeIf { it.exists() }?.let { it to it.readBytes() }
                ?: return

            val runningSlots = ClassBytecodeAnalyzer.extractComposableSingletonSlots(runningHolderBytes)
            if (runningSlots.isEmpty()) return

            val diskWithClassRenames = ClassBytecodeAnalyzer.remapInternalClassNames(
                diskHolderFileAndBytes.second,
                activeRenames
            )
            val prevFieldRenames = activeFieldRenames.filterKeys { it.ownerInternal == holderInternal }
            val prevMethodRenames = activeMethodRenames.filterKeys { it.ownerInternal == holderInternal }
            activeFieldRenames.keys.removeAll { it.ownerInternal == holderInternal }
            activeMethodRenames.keys.removeAll { it.ownerInternal == holderInternal }

            val runningSlotByLambda = HashMap<String, ClassBytecodeAnalyzer.ComposableSingletonSlot>()
            val duplicateLambdaTargets = HashSet<String>()
            for (slot in runningSlots) {
                if (runningSlotByLambda.containsKey(slot.targetLambdaInternal)) {
                    duplicateLambdaTargets.add(slot.targetLambdaInternal)
                } else {
                    runningSlotByLambda[slot.targetLambdaInternal] = slot
                }
            }
            duplicateLambdaTargets.forEach { runningSlotByLambda.remove(it) }

            val (runningFieldNames, runningMethodNames) =
                ClassBytecodeAnalyzer.extractDeclaredMemberNames(runningHolderBytes)
            val stubMembers = cumulativeStubsByModule[module.gradlePath]?.get(holderDot)
            val reservedFieldNames = HashSet<String>(runningFieldNames).apply {
                stubMembers?.fields?.forEach { add(it.name) }
            }
            val reservedMethodNames = HashSet<String>(runningMethodNames).apply {
                stubMembers?.methods?.forEach { add(it.name) }
            }

            // Kotlin can put singleton lambda bodies in the holder itself. Stabilize their bootstrap
            // method handles before pairing fields so D8 can reuse the running Function2/3 wrappers.
            val indyMethodRenames = matchSingletonIndyMethods(
                runningHolderBytes,
                diskWithClassRenames,
                prevMethodRenames,
                reservedMethodNames
            )
            activeMethodRenames.putAll(indyMethodRenames)
            newlyRenamedMethods.putAll(indyMethodRenames.filter { (key, name) -> prevMethodRenames[key] != name })
            val normalizedHolder = ClassBytecodeAnalyzer.remapClassMemberNames(
                diskWithClassRenames,
                emptyMap(),
                indyMethodRenames
            )
            val diskSlots = ClassBytecodeAnalyzer.extractComposableSingletonSlots(normalizedHolder)

            val claimedRunningFields = HashSet<String>()
            val claimedRunningMethods = HashSet<String>()
            val unmatchedDiskSlots = mutableListOf<ClassBytecodeAnalyzer.ComposableSingletonSlot>()

            // Pass 1: Keep paired lambdas in their exact running holder field & getter slot.
            for (diskSlot in diskSlots) {
                val runSlot = runningSlotByLambda[diskSlot.targetLambdaInternal]
                val canReuseSlot = runSlot != null &&
                    runSlot.fieldDesc == diskSlot.fieldDesc &&
                    runSlot.getterDesc == diskSlot.getterDesc
                val slotUnclaimed = runSlot != null &&
                    runSlot.fieldName !in claimedRunningFields &&
                    (runSlot.getterName == null || runSlot.getterName !in claimedRunningMethods)
                if (canReuseSlot && slotUnclaimed) {
                    val targetSlot = runSlot!!
                    claimedRunningFields.add(targetSlot.fieldName)
                    targetSlot.getterName?.let { claimedRunningMethods.add(it) }
                    if (diskSlot.fieldName != targetSlot.fieldName) {
                        val key = ClassBytecodeAnalyzer.MemberKey(
                            holderInternal,
                            diskSlot.fieldName,
                            diskSlot.fieldDesc
                        )
                        activeFieldRenames[key] = targetSlot.fieldName
                        if (prevFieldRenames[key] != targetSlot.fieldName) {
                            newlyRenamedFields[key] = targetSlot.fieldName
                        }
                    }
                    val diskGetter = diskSlot.getterName
                    val diskGetterDesc = diskSlot.getterDesc
                    val runGetter = targetSlot.getterName
                    val hasChangedGetter = diskGetter != null &&
                        diskGetterDesc != null &&
                        runGetter != null &&
                        diskGetter != runGetter
                    if (hasChangedGetter) {
                        val key = ClassBytecodeAnalyzer.MemberKey(holderInternal, diskGetter!!, diskGetterDesc!!)
                        activeMethodRenames[key] = runGetter!!
                        if (prevMethodRenames[key] != runGetter) {
                            newlyRenamedMethods[key] = runGetter
                        }
                    }
                } else {
                    unmatchedDiskSlots.add(diskSlot)
                }
            }

            // Pass 2: Assign fresh non-colliding $hr<n> slot names for new/shifted-in singleton lambdas.
            for (diskSlot in unmatchedDiskSlots) {
                val fieldFree = diskSlot.fieldName !in reservedFieldNames && diskSlot.fieldName !in claimedRunningFields
                val getterFree = diskSlot.getterName == null ||
                    (diskSlot.getterName !in reservedMethodNames && diskSlot.getterName !in claimedRunningMethods)
                if (fieldFree && getterFree) {
                    claimedRunningFields.add(diskSlot.fieldName)
                    diskSlot.getterName?.let { claimedRunningMethods.add(it) }
                    continue
                }
                var suffix: String
                var freshField: String
                do {
                    suffix = "\$hr${++classRenameCounter}"
                    freshField = "${diskSlot.fieldName}$suffix"
                } while (freshField in reservedFieldNames || freshField in claimedRunningFields)
                claimedRunningFields.add(freshField)

                val fieldKey = ClassBytecodeAnalyzer.MemberKey(holderInternal, diskSlot.fieldName, diskSlot.fieldDesc)
                activeFieldRenames[fieldKey] = freshField
                if (prevFieldRenames[fieldKey] != freshField) {
                    newlyRenamedFields[fieldKey] = freshField
                }

                if (diskSlot.getterName != null && diskSlot.getterDesc != null) {
                    val freshGetter = allocateFreshSingletonGetterName(
                        diskGetterName = diskSlot.getterName,
                        suffix = suffix,
                        usedMethodNames = reservedMethodNames + claimedRunningMethods
                    )
                    claimedRunningMethods.add(freshGetter)
                    val methodKey = ClassBytecodeAnalyzer.MemberKey(
                        holderInternal,
                        diskSlot.getterName,
                        diskSlot.getterDesc
                    )
                    activeMethodRenames[methodKey] = freshGetter
                    if (prevMethodRenames[methodKey] != freshGetter) {
                        newlyRenamedMethods[methodKey] = freshGetter
                    }
                }
            }
        }

        private fun allocateFreshSingletonGetterName(
            diskGetterName: String,
            suffix: String,
            usedMethodNames: Set<String>
        ): String {
            val dollarIdx = diskGetterName.indexOf('$')
            fun buildName(tag: String): String = if (dollarIdx > 0) {
                diskGetterName.substring(0, dollarIdx) + tag + diskGetterName.substring(dollarIdx)
            } else {
                diskGetterName + tag
            }
            val primary = buildName(suffix)
            if (primary !in usedMethodNames) return primary
            var bump = 1
            while (true) {
                val alt = buildName("${suffix}_$bump")
                if (alt !in usedMethodNames) return alt
                bump++
            }
        }

        fun collectNewlyRenamedClassCallers() {
            if (newlyRenamedClasses.isEmpty() && newlyRenamedFields.isEmpty() && newlyRenamedMethods.isEmpty()) return
            for ((className, classFile) in currentClasses) {
                if (className in modifiedRawBytesByClass || className in synthesizedDefaultImplsByClass) {
                    continue
                }
                val rawBytes = classFile.readBytes()
                var rewritten = ClassBytecodeAnalyzer.remapInternalClassNames(rawBytes, newlyRenamedClasses)
                rewritten = ClassBytecodeAnalyzer.remapClassMemberNames(
                    rewritten,
                    newlyRenamedFields,
                    newlyRenamedMethods
                )
                if (rewritten !== rawBytes && !rewritten.contentEquals(rawBytes)) {
                    modifiedRawBytesByClass[className] = classFile to rawBytes
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun collectModifiedClassesSafe(
        changesByModule: Map<GradleModule, List<File>>,
        freshPatchDirsByModule: Map<String, File> = emptyMap()
    ): ClassCollectionResult {
        return try {
            collectModifiedClasses(changesByModule, freshPatchDirsByModule)
        } catch (e: Exception) {
            ClassCollectionResult.Failed(
                formatSingleLineErrorMessage("Class diff failed: ${e.javaClass.simpleName}: ${e.message}")
            )
        }
    }

    private fun collectModifiedClasses(
        changesByModule: Map<GradleModule, List<File>>,
        freshPatchDirsByModule: Map<String, File> = emptyMap()
    ): ClassCollectionResult {
        val totalStartMs = System.currentTimeMillis()
        var classReadMs = 0L
        var analysisMs = 0L
        var scannedCount = 0
        val changedClasses = LinkedHashMap<String, ModifiedClassEntry>()
        val completedStates = mutableListOf<ModuleCollectState>()
        for ((module, sourceFiles) in changesByModule) {
            val readStart = System.currentTimeMillis()
            val freshPatchDir = freshPatchDirsByModule[module.gradlePath]
            val candidateClasses = if (freshPatchDir != null && freshPatchDir.isDirectory) {
                scanDirectoryClassFiles(freshPatchDir)
            } else {
                scanModuleClassFiles(module)
            }
            scannedCount += candidateClasses.size
            val state = ModuleCollectState(
                module = module,
                previousMeta = classMetaByModule[module.gradlePath].orEmpty(),
                previousBytesMap = classBytesByModule[module.gradlePath].orEmpty(),
                candidateClasses = candidateClasses,
                fullClassesProvider = { scanModuleClassFiles(module) },
                editedBaseNames = sourceFiles.map { it.nameWithoutExtension }.toSet(),
                redirectedIfaces = redirectedInterfacesByModule[module.gradlePath]
                    ?.let { LinkedHashMap(it) }
                    ?: LinkedHashMap()
            )

            state.scanModifiedCandidates()
            classReadMs += System.currentTimeMillis() - readStart
            state.structuralIncompatibleReason?.let { return ClassCollectionResult.Incompatible(it) }

            val analyzeStart = System.currentTimeMillis()
            state.collectNewlyRedirectedInterfaceCallers()
            state.detectAndRegisterAnonymousClassRenames()
            state.detectComposableSingletonSlotRenames()
            state.collectNewlyRenamedClassCallers()
            val hasActiveRenames = state.activeRenames.isNotEmpty() ||
                state.activeFieldRenames.isNotEmpty() ||
                state.activeMethodRenames.isNotEmpty()
            if (hasActiveRenames && state.synthesizedDefaultImplsByClass.isNotEmpty()) {
                for ((defaultImplsName, fileAndBytes) in state.synthesizedDefaultImplsByClass.entries.toList()) {
                    val remappedClasses = ClassBytecodeAnalyzer.remapInternalClassNames(
                        fileAndBytes.second,
                        state.activeRenames
                    )
                    val remapped = ClassBytecodeAnalyzer.remapClassMemberNames(
                        remappedClasses,
                        state.activeFieldRenames,
                        state.activeMethodRenames
                    )
                    state.synthesizedDefaultImplsByClass[defaultImplsName] = fileAndBytes.first to remapped
                }
            }
            state.modifiedRawBytesByClass.putAll(state.synthesizedDefaultImplsByClass)

            for ((diskClassName, fileAndBytes) in state.modifiedRawBytesByClass) {
                val remappedClassBytes = ClassBytecodeAnalyzer.remapInternalClassNames(
                    fileAndBytes.second,
                    state.activeRenames
                )
                val remappedBytes = ClassBytecodeAnalyzer.remapClassMemberNames(
                    remappedClassBytes,
                    state.activeFieldRenames,
                    state.activeMethodRenames
                )
                val effectiveClassName = ClassBytecodeAnalyzer.remapSingleInternalClassName(
                    diskClassName.replace('.', '/'),
                    state.activeRenames
                ).replace('/', '.')
                val effectiveFile = if (effectiveClassName == diskClassName) {
                    fileAndBytes.first
                } else {
                    File(fileAndBytes.first.parentFile, "${effectiveClassName.substringAfterLast('.')}.class")
                }
                val entry = buildModifiedClassEntry(state, effectiveClassName, effectiveFile, remappedBytes)
                state.structuralIncompatibleReason?.let { return ClassCollectionResult.Incompatible(it) }
                if (entry != null) {
                    changedClasses[effectiveClassName] = entry
                }
            }
            analysisMs += System.currentTimeMillis() - analyzeStart
            completedStates.add(state)
        }
        for (state in completedStates) {
            val modPath = state.module.gradlePath
            classMetaByModule[modPath] = state.updatedMeta
            classBytesByModule[modPath] = state.updatedBytesMap
            redirectedInterfacesByModule[modPath] = state.redirectedIfaces
            activeClassRenamesByModule[modPath] = state.activeRenames
            activeFieldRenamesByModule[modPath] = state.activeFieldRenames
            activeMethodRenamesByModule[modPath] = state.activeMethodRenames
        }
        val totalMs = System.currentTimeMillis() - totalStartMs
        verboseLogger?.log(
            "diff breakdown: class_read=${classReadMs}ms analysis=${analysisMs}ms total=${totalMs}ms " +
                "(scanned=$scannedCount modified=${changedClasses.size})"
        )
        return ClassCollectionResult.Collected(changedClasses.values.toList())
    }

    private fun buildModifiedClassEntry(
        state: ModuleCollectState,
        className: String,
        classFile: File,
        rawOrSynthesizedBytes: ByteArray
    ): ModifiedClassEntry? {
        val modulePath = state.module.gradlePath
        val prevBytes = state.previousBytesMap[className]
        val baselineSuper = resolveBaselineSuperClass(modulePath, className)
        val hiltSibling = hasHiltSibling(className, state.candidateClasses, state.previousMeta)
        val isSynthesizedDefaultImpls = className in state.synthesizedDefaultImplsByClass
        val hiltCurrentBytes = if (isSynthesizedDefaultImpls) {
            rawOrSynthesizedBytes
        } else {
            val transformed = ClassBytecodeAnalyzer.applyHiltTransformIfNeeded(
                classBytes = rawOrSynthesizedBytes,
                baselineSuperClass = baselineSuper,
                hasHiltSiblingClass = hiltSibling
            )
            val bridged = ClassBytecodeAnalyzer.injectMissingInterfaceDefaultBridges(
                classBytes = transformed,
                defaultMethodsByIface = state.redirectedIfaces,
                classBytesLookup = state::resolveClassBytes
            )
            ClassBytecodeAnalyzer.rewriteInterfaceSpecialCallsToDefaultImpls(bridged, state.redirectedIfaces.keys)
        }
        val hiltPrevBytes = prevBytes?.let {
            ClassBytecodeAnalyzer.applyHiltTransformIfNeeded(
                classBytes = it,
                baselineSuperClass = baselineSuper,
                hasHiltSiblingClass = hiltSibling
            )
        }
        if (!isSynthesizedDefaultImpls) {
            val dexHierarchyFallback = if (hiltPrevBytes == null) {
                resolveBaselineDexMembers(modulePath, className)
            } else {
                null
            }
            val unsupportedReason = ClassBytecodeAnalyzer.detectUnsupportedRedefinitionReason(
                previousBytes = hiltPrevBytes,
                currentBytes = hiltCurrentBytes,
                baselineDexMembers = dexHierarchyFallback
            )
            if (unsupportedReason != null) {
                state.structuralIncompatibleReason = unsupportedReason
                return null
            }
        }
        val isComposableSingletonsHolder = className.substringAfterLast('.').startsWith("ComposableSingletons\$") &&
            !ClassBytecodeAnalyzer.isRenamableClassName(className.replace('.', '/'))
        if (hiltPrevBytes != null) {
            val changeKind = ClassBytecodeAnalyzer.classifyExecutableChange(hiltPrevBytes, hiltCurrentBytes)
            val holderFieldMismatch = if (isComposableSingletonsHolder) {
                ClassBytecodeAnalyzer.verifyComposableSingletonsPatch(
                    previousRunningBytes = hiltPrevBytes,
                    expectedCurrentBytes = hiltCurrentBytes,
                    patchedBytes = hiltCurrentBytes,
                    reinitClinit = false
                )
            } else {
                null
            }
            if (changeKind != ClassBytecodeAnalyzer.ExecutableChangeKind.CHANGED && holderFieldMismatch == null) {
                state.updatedBytesMap[className] = hiltCurrentBytes
                if (changeKind == ClassBytecodeAnalyzer.ExecutableChangeKind.GROUP_KEYS_ONLY) {
                    runningGroupKeyBytesByClass.putIfAbsent(className, hiltPrevBytes)
                    verboseLogger?.log("dropped $className (group keys only)")
                } else if (changeKind == ClassBytecodeAnalyzer.ExecutableChangeKind.LINES_ONLY) {
                    verboseLogger?.log("dropped $className (lines only)")
                }
                return null
            }
        }

        val runningKeyBaseline = runningGroupKeyBytesByClass.remove(className) ?: hiltPrevBytes
        val effectiveCurrentBytes = if (runningKeyBaseline != null) {
            ClassBytecodeAnalyzer.restoreRunningComposeGroupKeys(runningKeyBaseline, hiltCurrentBytes)
        } else {
            hiltCurrentBytes
        }
        state.updatedBytesMap[className] = effectiveCurrentBytes

        val crossModuleChange = state.previousMeta.isNotEmpty() &&
            (
                state.anyInterfaceCrossModuleChange ||
                    ClassBytecodeAnalyzer.hasCrossModuleVisibleChange(hiltPrevBytes, effectiveCurrentBytes)
                )
        val rememberDiff = if (hiltPrevBytes != null) {
            ClassBytecodeAnalyzer.analyzeComposeRememberChanges(runningKeyBaseline, effectiveCurrentBytes)
        } else {
            ClassBytecodeAnalyzer.ComposeRememberDiff()
        }
        var staticDiff = ClassBytecodeAnalyzer.prepareStaticFieldUpdates(runningKeyBaseline, effectiveCurrentBytes)
        if (isComposableSingletonsHolder) {
            val mismatch = ClassBytecodeAnalyzer.verifyComposableSingletonsPatch(
                previousRunningBytes = runningKeyBaseline,
                expectedCurrentBytes = effectiveCurrentBytes,
                patchedBytes = staticDiff.patchedClassBytes,
                reinitClinit = staticDiff.reinitClinit
            )
            if (mismatch != null) {
                verboseLogger?.log(
                    "ComposableSingletons $className field ${mismatch.fieldName} mismatch " +
                        "(expected=${mismatch.expected}, actual=${mismatch.actual}); " +
                        "falling back to full <clinit> re-run"
                )
                staticDiff = staticDiff.copy(
                    patchedClassBytes = effectiveCurrentBytes,
                    reinitClinit = true
                )
            }
        }
        val preD8Baseline = resolvePreD8BaselineMembers(modulePath, className, hiltPrevBytes)
        val preMergedBytes = if (preD8Baseline != null) {
            val merged = AdditiveClassMerger.mergeWithKnownStubs(staticDiff.patchedClassBytes, preD8Baseline)
            if (!merged.contentEquals(staticDiff.patchedClassBytes)) {
                recordCumulativeStubs(modulePath, className, preD8Baseline)
            }
            merged
        } else {
            staticDiff.patchedClassBytes
        }
        val combinedStaticUpdates = if (state.interfaceStaticFieldUpdates.isNotEmpty()) {
            val list = staticDiff.constantFieldUpdates + state.interfaceStaticFieldUpdates
            state.interfaceStaticFieldUpdates.clear()
            list
        } else {
            staticDiff.constantFieldUpdates
        }
        return ModifiedClassEntry(
            modulePath = modulePath,
            className = className,
            originalFile = classFile,
            previousClassBytes = hiltPrevBytes,
            unpatchedCurrentBytes = effectiveCurrentBytes,
            mergedBytes = preMergedBytes,
            hasCrossModuleChange = crossModuleChange,
            reinitClinit = staticDiff.reinitClinit,
            resetScopeKeys = rememberDiff.resetScopeKeys,
            resetScope = rememberDiff.resetAllClassScopes,
            changedScopeKeys = rememberDiff.changedScopeKeys,
            invalidateAllClassScopes = if (hiltPrevBytes == null) false else rememberDiff.invalidateAllClassScopes,
            staticFieldUpdates = combinedStaticUpdates
        )
    }

    private fun resolvePreD8BaselineMembers(
        modulePath: String,
        className: String,
        previousClassBytes: ByteArray?
    ): AdditiveClassMerger.DexClassMembers? {
        var combined: AdditiveClassMerger.DexClassMembers? = cumulativeStubsByModule[modulePath]?.get(className)
        previousClassBytes?.let(AdditiveClassMerger::extractClassMembers)?.let { parsed ->
            combined = if (combined == null) parsed else mergeDexMembers(combined!!, parsed)
        }
        dexBytesByModule[modulePath]?.get(className)?.let { bytes ->
            AdditiveClassMerger.parseDexMembers(bytes, className)?.let { parsed ->
                combined = if (combined == null) parsed else mergeDexMembers(combined!!, parsed)
            }
        }
        resolveBaselineDexMembers(modulePath, className)?.let { parsed ->
            combined = if (combined == null) parsed else mergeDexMembers(combined!!, parsed)
        }
        return combined
    }

    private fun resolveBaselineDexMembers(
        modulePath: String,
        className: String
    ): AdditiveClassMerger.DexClassMembers? {
        baselineDexFilesByModule[modulePath]?.get(className)
            ?.takeIf { it.exists() }
            ?.readBytes()
            ?.let { AdditiveClassMerger.parseDexMembers(it, className) }
            ?.let { return it }
        return lookupInstalledDexMembers(className)
    }

    private fun resolveBaselineSuperClass(modulePath: String, className: String): String? {
        cumulativeStubsByModule[modulePath]?.get(className)?.superClassName?.let { return it }
        dexBytesByModule[modulePath]?.get(className)
            ?.let { AdditiveClassMerger.parseDexMembers(it, className)?.superClassName }
            ?.let { return it }
        baselineDexFilesByModule[modulePath]?.get(className)
            ?.takeIf { it.exists() }
            ?.readBytes()
            ?.let { AdditiveClassMerger.parseDexMembers(it, className)?.superClassName }
            ?.let { return it }
        return lookupInstalledDexMembers(className)?.superClassName
    }

    private fun hasHiltSibling(
        className: String,
        candidateClasses: Map<String, File>,
        previousMeta: Map<String, ClassFileMeta>
    ): Boolean {
        val pkg = className.substringBeforeLast('.', "")
        val simpleWithDollars = if (pkg.isEmpty()) className else className.substring(pkg.length + 1)
        if (simpleWithDollars.endsWith("Kt") || simpleWithDollars.contains('$')) return false
        val hiltSimple = "Hilt_${simpleWithDollars.replace('$', '_')}"
        val hiltClassName = if (pkg.isEmpty()) hiltSimple else "$pkg.$hiltSimple"
        if (hiltClassName in candidateClasses || hiltClassName in previousMeta) return true
        ensureAppMergedDexIndexed()
        ensureAppDexDescriptorsIndexed()
        return hiltClassName in appClassToDexFile
    }

    private fun isUnchangedClassFile(
        prevMeta: ClassFileMeta?,
        curLastModified: Long,
        curLength: Long
    ): Boolean {
        return prevMeta != null && prevMeta.lastModified == curLastModified && prevMeta.length == curLength
    }

    private fun isClassModified(
        prevHash: String?,
        currentHash: String,
        hasNoPreviousHashes: Boolean,
        matchesEditedSource: Boolean
    ): Boolean {
        if (prevHash == null || prevHash != currentHash) return true
        return hasNoPreviousHashes && matchesEditedSource
    }

    private fun matchesEditedSourceName(simpleName: String, base: String): Boolean {
        val exactMatches = listOf(base, "${base}Kt")
        if (simpleName in exactMatches) return true
        val prefixes = listOf("$base$", "${base}Kt$", "ComposableSingletons\$$base")
        return prefixes.any { simpleName.startsWith(it) }
    }

    @Suppress("TooGenericExceptionCaught", "LongMethod")
    private fun packageDexPayloads(
        modifiedClasses: List<ModifiedClassEntry>,
        stagingDir: File
    ): CompilationOutcome {
        stagingDir.deleteRecursively()
        stagingDir.mkdirs()
        pendingDevicePatchEntries.clear()
        pendingUpdatedSyntheticsByOwner.clear()

        val d8 = d8PathProvider()
        val baseFlags = d8BaseFlags()
        val generation = ++reloadGeneration
        val payloads = mutableListOf<ClassDexPayload>()
        val mergedInputsDir = File(stagingDir, "merged_inputs").apply { mkdirs() }
        val perClassOutDir = File(stagingDir, "per_class_out").apply { mkdirs() }
        val ctx = D8BatchContext(
            d8Path = d8,
            baseFlags = baseFlags,
            stagingDir = stagingDir,
            mergedInputsDir = mergedInputsDir,
            perClassOutDir = perClassOutDir
        )

        val initialInputFiles = modifiedClasses.mapIndexed { index, entry ->
            prepareInputClassFile(entry, mergedInputsDir, index)
        }

        val batchArgs = baseFlags + listOf("--file-per-class", "--output", perClassOutDir.absolutePath) +
            initialInputFiles.map { it.absolutePath }
        val d8StartMs = System.currentTimeMillis()
        val batchRes = executeD8(d8, batchArgs)
        val d8Label = resolvedAppD8?.let { "${it.d8Jar.name} v${it.d8Version ?: "unknown"}" } ?: File(d8).name
        verboseLogger?.log(
            "D8 ($d8Label) --file-per-class inputs=${initialInputFiles.size} ok=${batchRes.isSuccess} " +
                "in ${System.currentTimeMillis() - d8StartMs}ms"
        )
        if (batchRes.isFailure) {
            val rawErr = batchRes.exceptionOrNull()?.message.orEmpty()
            return CompilationOutcome.ToolError(
                code = "DEX_FAILED",
                message = formatSingleLineErrorMessage("d8 ($d8Label) failed: $rawErr")
            )
        }

        val (_, prevMembersByClass) = reconcileBatchWithPreviousDexIfNeeded(
            entries = modifiedClasses,
            initialFiles = initialInputFiles,
            ctx = ctx
        )

        val perClassDexFiles = perClassOutDir.walkTopDown()
            .filter { it.isFile && it.extension == "dex" && it.name != "classes.dex" }
            .sortedBy { it.invariantSeparatorsPath }
            .toList()

        var fallbackCombinedDex: File? = null
        val entryByClassName = modifiedClasses.associateBy { it.className }

        if (perClassDexFiles.isNotEmpty()) {
            val rawDexByClass = LinkedHashMap<String, ByteArray>(perClassDexFiles.size)
            for (dexFile in perClassDexFiles) {
                val rawDexClassName = dexFile.relativeTo(perClassOutDir)
                    .invariantSeparatorsPath
                    .removeSuffix(".dex")
                    .replace('/', '.')
                val matchingEntry = entryByClassName[rawDexClassName]
                var rawBytes = dexFile.readBytes()
                if (matchingEntry != null) {
                    prevMembersByClass[rawDexClassName]?.let { prevDex ->
                        rawBytes = AdditiveClassMerger.alignDexMethodAccessFlags(rawBytes, rawDexClassName, prevDex)
                    }
                    dexBytesByModule.getOrPut(matchingEntry.modulePath) { mutableMapOf() }[rawDexClassName] = rawBytes
                }
                rawDexByClass[rawDexClassName] = rawBytes
            }

            val rewriteResult = try {
                DexSyntheticRewriter.rewriteBatch(
                    dexBytesByRawClass = rawDexByClass,
                    generation = generation,
                    runningSyntheticsProvider = { owner ->
                        resolveRunningSyntheticsForOwner(owner, entryByClassName[owner]?.modulePath)
                    },
                    logger = verboseLogger
                )
            } catch (e: Exception) {
                return CompilationOutcome.ToolError(
                    code = "DEX_FAILED",
                    message = formatSingleLineErrorMessage(
                        "dex synthetic rewrite failed: ${e.javaClass.simpleName}: ${e.message}"
                    )
                )
            }

            pendingUpdatedSyntheticsByOwner.putAll(rewriteResult.updatedProfilesByOwner)
            syntheticCountByOwnerClass.putAll(rewriteResult.syntheticCountByOwner)

            for ((rawDexClassName, rewrittenBytes) in rewriteResult.rewrittenDexByRawClass) {
                val matchingEntry = entryByClassName[rawDexClassName]
                val finalClassName = rewriteResult.finalClassNameByRawClass[rawDexClassName] ?: rawDexClassName
                val isAddedSynth = rawDexClassName in rewriteResult.addedSyntheticRawClasses
                val isRedefinedSynth = rawDexClassName in rewriteResult.redefinedSyntheticRawClasses
                val targetDex = File(stagingDir, "redefine_${payloads.size}.dex")
                targetDex.writeBytes(rewrittenBytes)
                if (matchingEntry != null) {
                    pendingDevicePatchEntries.add(
                        DevicePatchStore.AppliedPatchEntry(
                            modulePath = matchingEntry.modulePath,
                            className = rawDexClassName,
                            classBytes = matchingEntry.unpatchedCurrentBytes,
                            dexBytes = rawDexByClass[rawDexClassName],
                            syntheticCount = rewriteResult.syntheticCountByOwner[rawDexClassName]
                        )
                    )
                } else if (isAddedSynth || isRedefinedSynth) {
                    val owner = DexSyntheticRewriter.extractSyntheticOwner(finalClassName)
                    val ownerModule = entryByClassName[owner]?.modulePath ?: ":app"
                    pendingDevicePatchEntries.add(
                        DevicePatchStore.AppliedPatchEntry(
                            modulePath = ownerModule,
                            className = finalClassName,
                            classBytes = null,
                            dexBytes = rewrittenBytes,
                            syntheticOwnerClassName = owner
                        )
                    )
                }
                payloads.add(
                    ClassDexPayload(
                        className = finalClassName,
                        dexFile = targetDex,
                        reinitClinit = matchingEntry?.reinitClinit ?: false,
                        resetScopeKeys = matchingEntry?.resetScopeKeys.orEmpty(),
                        resetScope = matchingEntry?.resetScope ?: false,
                        changedScopeKeys = matchingEntry?.changedScopeKeys.orEmpty(),
                        invalidateAllClassScopes = matchingEntry?.invalidateAllClassScopes ?: false,
                        staticFieldUpdates = matchingEntry?.staticFieldUpdates.orEmpty(),
                        isD8Synthetic = isAddedSynth
                    )
                )
            }
        } else {
            val fallbackDex = File(perClassOutDir, "classes.dex")
            if (!fallbackDex.exists()) {
                return CompilationOutcome.ToolError(code = "DEX_FAILED", message = "d8 produced no dex output")
            }
            val rawFallback = fallbackDex.readBytes()
            val rewriteFallback = try {
                DexSyntheticRewriter.rewriteBatch(mapOf("classes" to rawFallback), generation)
                    .rewrittenDexByRawClass["classes"] ?: rawFallback
            } catch (e: Exception) {
                return CompilationOutcome.ToolError(
                    code = "DEX_FAILED",
                    message = formatSingleLineErrorMessage(
                        "dex rewrite failed: ${e.javaClass.simpleName}: ${e.message}"
                    )
                )
            }
            for (entry in modifiedClasses) {
                val targetDex = File(stagingDir, "redefine_${payloads.size}.dex")
                targetDex.writeBytes(rewriteFallback)
                pendingDevicePatchEntries.add(
                    DevicePatchStore.AppliedPatchEntry(
                        modulePath = entry.modulePath,
                        className = entry.className,
                        classBytes = entry.unpatchedCurrentBytes,
                        dexBytes = rawFallback
                    )
                )
                payloads.add(
                    ClassDexPayload(
                        className = entry.className,
                        dexFile = targetDex,
                        reinitClinit = entry.reinitClinit,
                        resetScopeKeys = entry.resetScopeKeys,
                        resetScope = entry.resetScope,
                        changedScopeKeys = entry.changedScopeKeys,
                        invalidateAllClassScopes = entry.invalidateAllClassScopes,
                        staticFieldUpdates = entry.staticFieldUpdates
                    )
                )
            }
            val targetCombined = File(stagingDir, "new_classes.dex")
            targetCombined.writeBytes(rewriteFallback)
            fallbackCombinedDex = targetCombined
        }

        val orderedPayloads = payloads.sortedBy { payload ->
            if (payload.className.contains("ComposableSingletons\$") || payload.reinitClinit) 0 else 1
        }

        return CompilationOutcome.Success(
            classPayloads = orderedPayloads,
            combinedDexFile = fallbackCombinedDex,
            addedSyntheticsCount = 0
        )
    }

    private fun resolveRunningSyntheticsForOwner(
        ownerBinaryName: String,
        modulePath: String?
    ): List<DexSyntheticRewriter.SyntheticProfile> {
        runningSyntheticsByOwner[ownerBinaryName]?.let { return it }
        val byDesc = LinkedHashMap<String, DexSyntheticRewriter.SyntheticProfile>()
        val prefix = "$ownerBinaryName\$\$ExternalSynthetic"

        if (modulePath != null) {
            baselineDexFilesByModule[modulePath]?.forEach { (clsName, file) ->
                if (clsName.startsWith(prefix) && file.isFile) {
                    runCatching { file.readBytes() }.getOrNull()?.let { bytes ->
                        DexSyntheticRewriter.extractSyntheticProfilesFromDex(bytes, ownerBinaryName)
                            .forEach { byDesc[it.descriptor] = it }
                    }
                }
            }
        }

        if (byDesc.isEmpty()) {
            ensureAppMergedDexIndexed()
            ensureAppDexDescriptorsIndexed()
            val candidateDexFiles = LinkedHashSet<File>()
            for ((clsName, dexFile) in appClassToDexFile) {
                if (clsName.startsWith(prefix)) {
                    candidateDexFiles.add(dexFile)
                }
            }
            for (dexFile in candidateDexFiles) {
                runCatching { dexFile.readBytes() }.getOrNull()?.let { bytes ->
                    DexSyntheticRewriter.extractSyntheticProfilesFromDex(bytes, ownerBinaryName)
                        .forEach { byDesc[it.descriptor] = it }
                }
            }
        }

        devicePatchStore?.loadSyntheticDexBytesForOwner(ownerBinaryName)?.values?.forEach { bytes ->
            DexSyntheticRewriter.extractSyntheticProfilesFromDex(bytes, ownerBinaryName)
                .forEach { byDesc[it.descriptor] = it }
        }

        val list = byDesc.values.toList()
        runningSyntheticsByOwner[ownerBinaryName] = list
        return list
    }

    private fun prepareInputClassFile(entry: ModifiedClassEntry, mergedInputsDir: File, index: Int): File {
        val rawBytes = entry.originalFile.takeIf { it.exists() }?.readBytes()
        if (rawBytes != null && entry.mergedBytes.contentEquals(rawBytes)) {
            return entry.originalFile
        }
        val out = File(mergedInputsDir, "${index}_${entry.originalFile.name}")
        out.writeBytes(entry.mergedBytes)
        return out
    }

    private fun reconcileBatchWithPreviousDexIfNeeded(
        entries: List<ModifiedClassEntry>,
        initialFiles: List<File>,
        ctx: D8BatchContext
    ): Pair<List<File>, Map<String, AdditiveClassMerger.DexClassMembers>> {
        val updatedFiles = initialFiles.toMutableList()
        val reconciledFiles = mutableListOf<File>()
        val prevMembersByClass = LinkedHashMap<String, AdditiveClassMerger.DexClassMembers>()

        for ((index, entry) in entries.withIndex()) {
            val mainDexFile = File(ctx.perClassOutDir, "${entry.className.replace('.', '/')}.dex")
            if (!mainDexFile.exists()) {
                val fallbackFile = fallbackMergeClassOnly(entry, ctx.mergedInputsDir, index)
                if (fallbackFile != null) {
                    updatedFiles[index] = fallbackFile
                }
                continue
            }

            val prevMembers = resolvePreviousDexMembers(entry) ?: continue
            prevMembersByClass[entry.className] = prevMembers
            val currentDexBytes = mainDexFile.readBytes()
            val currMembers = AdditiveClassMerger.parseDexMembers(currentDexBytes, entry.className) ?: continue
            val reconciledClassBytes = AdditiveClassMerger.mergeWithPreviousDexMembers(
                prevDex = prevMembers,
                currDex = currMembers,
                currentClassBytes = entry.mergedBytes
            )
            if (reconciledClassBytes.contentEquals(entry.mergedBytes)) continue

            recordCumulativeStubs(entry.modulePath, entry.className, prevMembers)
            val outClassFile = File(ctx.mergedInputsDir, "reconciled_${index}_${entry.originalFile.name}")
            outClassFile.writeBytes(reconciledClassBytes)
            updatedFiles[index] = outClassFile
            reconciledFiles.add(outClassFile)
        }

        if (reconciledFiles.isNotEmpty()) {
            ctx.perClassOutDir.deleteRecursively()
            ctx.perClassOutDir.mkdirs()
            val rerunArgs = ctx.baseFlags + listOf("--file-per-class", "--output", ctx.perClassOutDir.absolutePath) +
                updatedFiles.map { it.absolutePath }
            executeD8(ctx.d8Path, rerunArgs)
        }

        return updatedFiles to prevMembersByClass
    }

    private fun mergeDexMembers(
        existing: AdditiveClassMerger.DexClassMembers,
        incoming: AdditiveClassMerger.DexClassMembers
    ): AdditiveClassMerger.DexClassMembers {
        val fieldMap = (existing.fields + incoming.fields).associateBy { it.name to it.descriptor }
        val methodMap = (existing.methods + incoming.methods).associateBy { it.name to it.descriptor }
        return AdditiveClassMerger.DexClassMembers(
            fields = fieldMap.values.toList(),
            methods = methodMap.values.toList(),
            superClassName = incoming.superClassName ?: existing.superClassName,
            interfaces = incoming.interfaces.ifEmpty { existing.interfaces },
            accessFlags = if (incoming.accessFlags != 0) incoming.accessFlags else existing.accessFlags
        )
    }

    private fun recordCumulativeStubs(
        modulePath: String,
        className: String,
        prevMembers: AdditiveClassMerger.DexClassMembers
    ) {
        val moduleStubs = cumulativeStubsByModule.getOrPut(modulePath) { mutableMapOf() }
        val existing = moduleStubs[className]
        moduleStubs[className] = if (existing == null) prevMembers else mergeDexMembers(existing, prevMembers)
    }

    private fun fallbackMergeClassOnly(entry: ModifiedClassEntry, mergedInputsDir: File, index: Int): File? {
        val prevClassBytes = entry.previousClassBytes ?: return null
        val merged = AdditiveClassMerger.mergePreservingRemovedMembers(prevClassBytes, entry.mergedBytes)
        return if (merged.contentEquals(entry.mergedBytes)) {
            null
        } else {
            AdditiveClassMerger.extractClassMembers(prevClassBytes)?.let {
                recordCumulativeStubs(entry.modulePath, entry.className, it)
            }
            File(mergedInputsDir, "${index}_${entry.originalFile.name}").apply { writeBytes(merged) }
        }
    }

    private fun resolvePreviousDexMembers(
        entry: ModifiedClassEntry
    ): AdditiveClassMerger.DexClassMembers? {
        var combined: AdditiveClassMerger.DexClassMembers? =
            cumulativeStubsByModule[entry.modulePath]?.get(entry.className)

        dexBytesByModule[entry.modulePath]?.get(entry.className)?.let { bytes ->
            AdditiveClassMerger.parseDexMembers(bytes, entry.className)?.let { parsed ->
                combined = if (combined == null) parsed else mergeDexMembers(combined!!, parsed)
            }
        }

        baselineDexFilesByModule[entry.modulePath]?.get(entry.className)
            ?.takeIf { it.exists() }
            ?.readBytes()
            ?.let { bytes ->
                dexBytesByModule.getOrPut(entry.modulePath) { mutableMapOf() }[entry.className] = bytes
                AdditiveClassMerger.parseDexMembers(bytes, entry.className)?.let { parsed ->
                    combined = if (combined == null) parsed else mergeDexMembers(combined!!, parsed)
                }
            }

        lookupInstalledDexMembers(entry.className)?.let { parsed ->
            combined = if (combined == null) parsed else mergeDexMembers(combined!!, parsed)
        }

        if (combined != null) return combined

        return entry.previousClassBytes?.let(AdditiveClassMerger::extractClassMembers)
    }

    private fun executeD8(d8Path: String, args: List<String>): Result<String> {
        val filteredArgs = stripRejectedD8Flags(args)
        val firstRes = invokeD8Once(d8Path, filteredArgs)
        if (firstRes.isSuccess) return firstRes

        val errMsg = firstRes.exceptionOrNull()?.message.orEmpty()
        val unknownOpt = unknownD8OptionRegex.find(errMsg)?.groupValues?.get(1)
        if (unknownOpt != null && unknownOpt.startsWith("--") && rejectedD8Flags.add(unknownOpt)) {
            verboseLogger?.log("D8 rejected option '$unknownOpt'; caching removal for session and retrying once")
            val retriedArgs = stripRejectedD8Flags(filteredArgs)
            if (retriedArgs != filteredArgs) {
                return invokeD8Once(d8Path, retriedArgs)
            }
        }
        return firstRes
    }

    private fun invokeD8Once(d8Path: String, args: List<String>): Result<String> {
        val explicitJar = if (commandRunner is DefaultCommandRunner) resolvedAppD8?.d8Jar else null
        val inProcessResult = InProcessD8Runner.tryRunInProcess(explicitJar, d8Path, args)
        if (inProcessResult != null) {
            return inProcessResult
        }
        return commandRunner.runCommand(listOf(d8Path) + args, D8_TIMEOUT_SECONDS)
    }

    private fun stripRejectedD8Flags(args: List<String>): List<String> {
        if (rejectedD8Flags.isEmpty()) return args
        return args.filter { it !in rejectedD8Flags }
    }

    private fun d8BaseFlags(): List<String> {
        val desugar = desugarD8Config
        val effectiveMinApi = desugar?.minApi ?: resolvedAppD8?.apkMinApi ?: DEFAULT_MIN_API
        val flags = mutableListOf("--debug", "--min-api", effectiveMinApi.toString())
        val androidJar = desugar?.androidJar ?: resolveProjectAndroidJar()
        if (androidJar != null && androidJar.isFile) {
            flags.add("--lib")
            flags.add(androidJar.absolutePath)
        }
        if (desugar != null) {
            flags.addAll(
                listOf(
                    "--desugared-lib",
                    desugar.desugarConfigJson.absolutePath
                )
            )
        }
        if (effectiveMinApi < MIN_NO_CLASSPATH_API && commandRunner is DefaultCommandRunner) {
            val appMod = knownModulesByPath.values.firstOrNull { it.type == ModuleType.ANDROID_APP }
            val cpEntries = appMod?.let(::tryLoadCachedAppClasspath).orEmpty()
            for (entry in cpEntries) {
                if (File(entry).exists()) {
                    flags.add("--classpath")
                    flags.add(entry)
                }
            }
        }
        return stripRejectedD8Flags(flags)
    }

    private fun resolveProjectAndroidJar(): File? {
        if (commandRunner !is DefaultCommandRunner) return null
        val appMod = knownModulesByPath.values.firstOrNull { it.type == ModuleType.ANDROID_APP }
        val cpAndroidJar = appMod?.let(::tryLoadCachedAppClasspath)
            ?.firstOrNull { it.endsWith("/android.jar") || it.endsWith("\\android.jar") }
            ?.let(::File)
            ?.takeIf { it.isFile }
        if (cpAndroidJar != null) return cpAndroidJar
        val sdkRoot = System.getenv("ANDROID_HOME")
            ?: System.getenv("ANDROID_SDK_ROOT")
            ?: File(System.getProperty("user.home"), "Library/Android/sdk").takeIf { it.isDirectory }?.absolutePath
            ?: File(System.getProperty("user.home"), "Android/Sdk").takeIf { it.isDirectory }?.absolutePath
            ?: return null
        val platformsDir = File(sdkRoot, "platforms")
        return platformsDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("android-") }
            ?.sortedByDescending { it.name.removePrefix("android-").toIntOrNull() ?: 0 }
            ?.firstNotNullOfOrNull { File(it, "android.jar").takeIf(File::isFile) }
    }

    internal fun resolveModuleVariant(module: GradleModule): String = resolveVariantForDir(module.moduleDir)

    private fun resolveVariantForDir(moduleDir: File): String {
        if (variant == "debug") return variant
        val probeParents = listOf(
            File(moduleDir, "build/intermediates/built_in_kotlinc"),
            File(moduleDir, "build/intermediates/javac"),
            File(moduleDir, "build/intermediates/compile_r_class_jar"),
            File(moduleDir, "build/intermediates/local_only_symbol_list"),
            File(moduleDir, "build/tmp/kotlin-classes"),
            File(moduleDir, "build/intermediates/kotlin-classes")
        )
        if (probeParents.any { File(it, variant).isDirectory }) {
            return variant
        }
        if (variant.endsWith("Debug", ignoreCase = true) && probeParents.any { File(it, "debug").isDirectory }) {
            return "debug"
        }
        return variant
    }

    private fun candidateClassDirs(module: GradleModule, moduleVariant: String): List<File> {
        val capVariant = moduleVariant.replaceFirstChar { it.uppercaseChar() }
        return listOf(
            File(
                module.moduleDir,
                "build/intermediates/built_in_kotlinc/$moduleVariant/compile${capVariant}Kotlin/classes"
            ),
            File(module.moduleDir, "build/intermediates/built_in_kotlinc/$moduleVariant/classes"),
            File(module.moduleDir, "build/tmp/kotlin-classes/$moduleVariant"),
            File(module.moduleDir, "build/intermediates/kotlin-classes/$moduleVariant"),
            File(
                module.moduleDir,
                "build/intermediates/javac/$moduleVariant/compile${capVariant}JavaWithJavac/classes"
            ),
            File(module.moduleDir, "build/intermediates/javac/$moduleVariant/classes"),
            File(module.moduleDir, "build/classes/kotlin/android/$moduleVariant"),
            File(module.moduleDir, "build/classes/kotlin/android/main"),
            File(module.moduleDir, "build/classes/kotlin/main"),
            File(module.moduleDir, "build/classes/java/main")
        )
    }

    private fun scanDirectoryClassFiles(root: File): Map<String, File> {
        if (!root.isDirectory) return emptyMap()
        val result = LinkedHashMap<String, File>()
        root.walkTopDown()
            .filter { it.isFile && it.extension == "class" && !it.name.contains("module-info") }
            .forEach { classFile ->
                val relPath = classFile.relativeTo(root).invariantSeparatorsPath
                if (!relPath.startsWith("META-INF/")) {
                    val className = relPath.removeSuffix(".class").replace('/', '.')
                    result.putIfAbsent(className, classFile)
                }
            }
        return result
    }

    private fun scanModuleClassFiles(module: GradleModule): Map<String, File> {
        val moduleVariant = resolveModuleVariant(module)
        val patchDirs = sessionPatchDirsByModule[module.gradlePath].orEmpty().asReversed()
        val searchDirs = patchDirs + candidateClassDirs(module, moduleVariant)

        val result = LinkedHashMap<String, File>()
        for (root in searchDirs) {
            if (!root.isDirectory) continue
            root.walkTopDown()
                .filter { it.isFile && it.extension == "class" && !it.name.contains("module-info") }
                .forEach { classFile ->
                    val relPath = classFile.relativeTo(root).invariantSeparatorsPath
                    if (!relPath.startsWith("META-INF/")) {
                        val className = relPath.removeSuffix(".class").replace('/', '.')
                        result.putIfAbsent(className, classFile)
                    }
                }
        }
        return result
    }

    private fun scanModuleDexFiles(module: GradleModule): Map<String, File> {
        val moduleVariant = resolveModuleVariant(module)
        val capVariant = moduleVariant.replaceFirstChar { it.uppercaseChar() }
        val candidateDirs = listOf(
            File(
                module.moduleDir,
                "build/intermediates/project_dex_archive/$moduleVariant/dexBuilder$capVariant/out"
            ),
            File(module.moduleDir, "build/intermediates/project_dex_archive/$moduleVariant/out")
        )

        val result = LinkedHashMap<String, File>()
        for (root in candidateDirs) {
            if (!root.isDirectory) continue
            root.walkTopDown()
                .filter { it.isFile && it.extension == "dex" && it.name != "classes.dex" }
                .forEach { dexFile ->
                    val relPath = dexFile.relativeTo(root).invariantSeparatorsPath
                    val className = relPath.removeSuffix(".dex").replace('/', '.')
                    result.putIfAbsent(className, dexFile)
                }
        }
        return result
    }

    private fun resolveGradleWrapper(): String {
        resolveGradleWrapperForDir(projectRoot)?.let { return it }
        for (mod in knownModulesByPath.values) {
            val ibRoot = mod.includedBuildRoot ?: continue
            resolveGradleWrapperForDir(ibRoot)?.let { return it }
        }
        return "gradle"
    }

    private fun resolveGradleWrapperForDir(dir: File): String? {
        val isWin = System.getProperty("os.name").lowercase(Locale.US).contains("win")
        val wrapper = File(dir, if (isWin) "gradlew.bat" else "gradlew")
        return wrapper.takeIf { it.isFile }?.absolutePath
    }

    internal fun extractDiagnostic(rawError: String): String {
        val lines = rawError.lines()
        for (line in lines) {
            val match = kotlincErrorRegex.find(line)
            if (match != null) {
                val fileName = File(match.groupValues[1]).name
                val lineNum = match.groupValues[2]
                val colNum = match.groupValues[3]
                val message = match.groupValues[4].trim()
                return "$fileName:$lineNum:$colNum $message"
            }
        }
        val whatWentWrongIdx = lines.indexOfFirst { it.trim() == "* What went wrong:" }
        if (whatWentWrongIdx >= 0) {
            val block = lines.drop(whatWentWrongIdx + 1)
                .map { it.trim() }
                .takeWhile { it.isNotEmpty() && !it.startsWith("* ") && !it.startsWith("BUILD FAILED") }
            if (block.isNotEmpty()) {
                return block.joinToString(" ")
            }
        }
        val firstFailure = lines
            .map { it.trim() }
            .firstOrNull { it.startsWith("e:") || it.contains("FAILED") || it.contains("error:") }
        return firstFailure ?: lines.lastOrNull { it.isNotBlank() }?.trim() ?: "Compilation failed"
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(Locale.US, it) }
    }
}

@Suppress("MagicNumber", "TooGenericExceptionCaught")
private object InProcessD8Runner {
    private const val CLASS_MAGIC = 0xCAFEBABE.toInt()
    private const val JAVA_8_MAJOR = 52
    private const val ACC_PUBLIC_SUPER = 0x0021
    private val classLoaders = ConcurrentHashMap<String, URLClassLoader>()
    private val warmedJars = ConcurrentHashMap.newKeySet<String>()

    fun resolveD8Jar(d8Path: String): File? {
        val d8File = File(d8Path)
        val parent = d8File.parentFile ?: return null
        val libJar = File(parent, "lib/d8.jar")
        if (libJar.isFile) return libJar
        val directJar = File(parent, "d8.jar")
        if (directJar.isFile) return directJar
        return null
    }

    fun tryRunInProcess(explicitD8Jar: File?, d8Path: String, args: List<String>): Result<String>? {
        val jarFile = explicitD8Jar?.takeIf { it.isFile } ?: resolveD8Jar(d8Path) ?: return null
        val errBytes = ByteArrayOutputStream()
        return synchronized(this) {
            val prevErr = System.err
            System.setErr(PrintStream(errBytes, true, Charsets.UTF_8))
            try {
                val loader = classLoaders.computeIfAbsent(jarFile.canonicalPath) {
                    URLClassLoader(arrayOf(jarFile.toURI().toURL()), ClassLoader.getPlatformClassLoader())
                }
                val originCls = loader.loadClass("com.android.tools.r8.origin.Origin")
                val rootOrigin = originCls.getMethod("root").invoke(null)
                val d8CommandCls = loader.loadClass("com.android.tools.r8.D8Command")
                val parseMethod = d8CommandCls.getMethod("parse", Array<String>::class.java, originCls)
                val builder = parseMethod.invoke(null, args.toTypedArray(), rootOrigin)
                val buildMethod = builder.javaClass.getMethod("build")
                val command = buildMethod.invoke(builder)
                val d8Cls = loader.loadClass("com.android.tools.r8.D8")
                val runMethod = d8Cls.getMethod("run", d8CommandCls)
                runMethod.invoke(null, command)
                Result.success("")
            } catch (e: InvocationTargetException) {
                val cause = e.targetException ?: e
                val detail = errBytes.toString(Charsets.UTF_8).trim().ifEmpty {
                    cause.message ?: "In-process D8 failed"
                }
                Result.failure(RuntimeException(detail, cause))
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                System.setErr(prevErr)
            }
        }
    }

    fun warmUpAsync(explicitD8Jar: File?, d8Path: String, baseFlags: List<String>) {
        val jarFile = explicitD8Jar?.takeIf { it.isFile } ?: resolveD8Jar(d8Path) ?: return
        val canonical = jarFile.canonicalPath
        if (!warmedJars.add(canonical)) return

        Thread {
            runCatching {
                val tempDir = Files.createTempDirectory("debroid_d8_warmup").toFile()
                try {
                    val dummyClass = File(tempDir, "Warmup.class")
                    dummyClass.writeBytes(buildMinimalClassBytes())
                    val outDir = File(tempDir, "out").apply { mkdirs() }
                    tryRunInProcess(
                        explicitD8Jar,
                        d8Path,
                        baseFlags + listOf("--output", outDir.absolutePath, dummyClass.absolutePath)
                    )
                } finally {
                    tempDir.deleteRecursively()
                }
            }
        }.apply {
            name = "debroid-d8-warmup"
            isDaemon = true
            start()
        }
    }

    private fun buildMinimalClassBytes(): ByteArray {
        val baos = ByteArrayOutputStream(64)
        DataOutputStream(baos).use { dos ->
            dos.writeInt(CLASS_MAGIC)
            dos.writeShort(0)
            dos.writeShort(JAVA_8_MAJOR)
            dos.writeShort(5) // constant_pool_count
            dos.writeByte(7) // CONSTANT_Class (#1 -> #2)
            dos.writeShort(2)
            dos.writeByte(1) // CONSTANT_Utf8 (#2 "Warmup")
            dos.writeUTF("Warmup")
            dos.writeByte(7) // CONSTANT_Class (#3 -> #4)
            dos.writeShort(4)
            dos.writeByte(1) // CONSTANT_Utf8 (#4 "java/lang/Object")
            dos.writeUTF("java/lang/Object")
            dos.writeShort(ACC_PUBLIC_SUPER)
            dos.writeShort(1) // this_class
            dos.writeShort(3) // super_class
            dos.writeShort(0) // interfaces_count
            dos.writeShort(0) // fields_count
            dos.writeShort(0) // methods_count
            dos.writeShort(0) // attributes_count
        }
        return baos.toByteArray()
    }
}
