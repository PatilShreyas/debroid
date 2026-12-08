package dev.shreyaspatil.debroid.hotreload

import dev.shreyaspatil.debroid.adb.CommandRunner
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.lang.reflect.Method
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal data class RecordedKotlinCompileConfig(
    val modulePath: String,
    val taskName: String,
    val kotlinVersion: String,
    val classpathEntries: List<String>,
    val friendPaths: List<String>,
    val compilerFlags: List<String>
)

@Suppress("TooManyFunctions", "CyclomaticComplexMethod", "LongParameterList", "MagicNumber")
internal object KotlinCompileArgsRecorder {
    private const val CACHE_FORMAT_VERSION = "v1"
    private const val RECORD_TIMEOUT_SECONDS = 120L
    private const val LOG_LEVEL_PROP = "-Pkotlin.internal.compiler.arguments.log.level=warning"
    private val inlineTaskLogRegex = Regex("""\[KOTLIN\]\s+(\S+)\s+Kotlin compiler args:\s+(.+)""")
    private val gradleTaskHeaderRegex = Regex("""^>\s+Task\s+(\S+)""")
    private val warningArgsPrefixRegex = Regex("""^(?:w:\s*)?Kotlin compiler args:\s+(.+)""")
    private val pluginKotlinVerRegex = Regex(
        """kotlin-[A-Za-z0-9_-]*compiler-plugin(?:-embeddable)?-([0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9._-]+)?)\.jar"""
    )
    private val stdlibVerRegex = Regex(
        """kotlin-stdlib(?:-(?:jdk7|jdk8|common))?-([0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9._-]+)?)\.jar"""
    )
    private val twoTokenFlags = setOf(
        "-classpath",
        "-cp",
        "-d",
        "-jdk-home",
        "-jvm-target",
        "-module-name",
        "-kotlin-home",
        "-language-version",
        "-api-version",
        "-P",
        "-script-templates"
    )

    fun compileArgsCacheDir(registryDir: File = HotReloadSyncCoordinator.defaultRegistryDir()): File =
        File(registryDir, "compile-args")

    fun clearProjectCache(
        projectRoot: File,
        registryDir: File = HotReloadSyncCoordinator.defaultRegistryDir()
    ) {
        val dir = compileArgsCacheDir(registryDir)
        if (!dir.isDirectory) return
        val projPrefix = projectHashPrefix(projectRoot)
        dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("$projPrefix-") }
            ?.forEach { runCatching { it.delete() } }
    }

    fun tryLoadCached(
        projectRoot: File,
        module: GradleModule,
        taskName: String,
        gradleConfig: GradleExecutionConfig,
        registryDir: File = HotReloadSyncCoordinator.defaultRegistryDir()
    ): RecordedKotlinCompileConfig? = runCatching {
        val cacheFile = cacheFileFor(projectRoot, module.gradlePath, taskName, gradleConfig, registryDir)
        if (!cacheFile.isFile) return null
        val lines = cacheFile.readLines(StandardCharsets.UTF_8)
        val map = lines.mapNotNull { line ->
            val idx = line.indexOf('=')
            if (idx > 0) line.substring(0, idx) to line.substring(idx + 1) else null
        }.toMap()

        val expectedFp = computeModuleBuildFingerprint(projectRoot, module, gradleConfig)
        if (map["fingerprint"] != expectedFp) return null
        val kotlinVer = map["kotlinVersion"]?.takeIf { it.isNotBlank() } ?: return null
        val cp = map["classpath"]?.split(File.pathSeparator)?.filter { it.isNotBlank() }.orEmpty()
        val friends = map["friends"]?.split(File.pathSeparator)?.filter { it.isNotBlank() }.orEmpty()
        val flags = lines
            .filter { it.startsWith("flag=") }
            .map { it.removePrefix("flag=") }

        val validArtifacts = flags
            .filter { it.startsWith("-Xplugin=") }
            .flatMap { it.removePrefix("-Xplugin=").split(',') }
            .all { File(it).isFile } &&
            cp.any { it.endsWith(".jar") && File(it).isFile }
        if (!validArtifacts) return null

        RecordedKotlinCompileConfig(
            modulePath = module.gradlePath,
            taskName = taskName,
            kotlinVersion = kotlinVer,
            classpathEntries = cp,
            friendPaths = friends,
            compilerFlags = flags
        )
    }.getOrNull()

    fun getOrRecord(
        projectRoot: File,
        module: GradleModule,
        modVariant: String,
        taskName: String,
        classOutputDirsToPreserve: List<File>,
        gradleBin: String,
        gradleConfig: GradleExecutionConfig,
        commandRunner: CommandRunner,
        logger: HotReloadVerboseLogger? = null,
        registryDir: File = HotReloadSyncCoordinator.defaultRegistryDir()
    ): RecordedKotlinCompileConfig? {
        tryLoadCached(projectRoot, module, taskName, gradleConfig, registryDir)?.let { cached ->
            logger?.log("compile-args cache hit for ${module.gradlePath}:$taskName (kotlin=${cached.kotlinVersion})")
            return cached
        }

        val startMs = System.currentTimeMillis()
        val backupRoot = Files.createTempDirectory("debroid_cls_backup").toFile()
        val existedBefore = LinkedHashMap<File, File>()
        val missingBefore = mutableListOf<File>()
        try {
            classOutputDirsToPreserve.forEachIndexed { idx, dir ->
                if (dir.isDirectory) {
                    val slot = File(backupRoot, "dir_$idx")
                    copyDirPreservingTimestamps(dir, slot)
                    existedBefore[dir] = slot
                } else {
                    missingBefore.add(dir)
                }
            }

            val output = runRecordGradleTask(
                projectRoot = projectRoot,
                module = module,
                modVariant = modVariant,
                taskName = taskName,
                gradleBin = gradleBin,
                gradleConfig = gradleConfig,
                commandRunner = commandRunner,
                logger = logger
            ) ?: return null

            val rawArgsLine = extractLoggedArgsForTask(output, module, taskName) ?: run {
                logger?.log("compile-args not found in Gradle output for ${module.gradlePath}:$taskName")
                return null
            }
            val parsed = parseRecordedCompilerArgs(module.gradlePath, taskName, rawArgsLine) ?: return null
            saveCached(projectRoot, module, taskName, gradleConfig, parsed, registryDir)
            val elapsed = System.currentTimeMillis() - startMs
            logger?.log(
                "recorded compile-args for ${module.gradlePath}:$taskName " +
                    "(kotlin=${parsed.kotlinVersion}, cp=${parsed.classpathEntries.size}) in ${elapsed}ms"
            )
            return parsed
        } finally {
            for (dir in missingBefore) {
                runCatching { if (dir.exists()) dir.deleteRecursively() }
            }
            for ((originalDir, backupSlot) in existedBefore) {
                runCatching {
                    originalDir.deleteRecursively()
                    copyDirPreservingTimestamps(backupSlot, originalDir)
                }
            }
            runCatching { backupRoot.deleteRecursively() }
        }
    }

    private fun runRecordGradleTask(
        projectRoot: File,
        module: GradleModule,
        modVariant: String,
        taskName: String,
        gradleBin: String,
        gradleConfig: GradleExecutionConfig,
        commandRunner: CommandRunner,
        logger: HotReloadVerboseLogger? = null
    ): String? {
        val prefix = if (module.gradlePath == ":") "" else module.gradlePath
        val fullTask = "$prefix:$taskName"
        val capVar = modVariant.replaceFirstChar { it.uppercaseChar() }
        val kspSkip = if (File(module.moduleDir, "build/generated/ksp/$modVariant").isDirectory) {
            listOf("-x", "$prefix:ksp${capVar}Kotlin")
        } else {
            emptyList()
        }
        val flags = listOf(LOG_LEVEL_PROP, "--console=plain", "-p", projectRoot.absolutePath) +
            gradleConfig.buildJvmAndExtraFlags() + kspSkip

        val primaryRes = executeGradleRecord(gradleBin, fullTask, flags, gradleConfig, commandRunner)
        if (primaryRes.isSuccess) return primaryRes.getOrNull()

        val ibRoot = module.includedBuildRoot ?: run {
            logger?.log("record task $fullTask failed: ${primaryRes.exceptionOrNull()?.message?.take(200)}")
            return null
        }
        val localPrefix = if (module.localGradlePath == ":") "" else module.localGradlePath
        val localTask = "$localPrefix:$taskName"
        val localFlags = listOf(LOG_LEVEL_PROP, "--console=plain", "-p", ibRoot.absolutePath) +
            gradleConfig.buildJvmAndExtraFlags()
        val fallbackRes = executeGradleRecord(gradleBin, localTask, localFlags, gradleConfig, commandRunner)
        if (fallbackRes.isFailure) {
            logger?.log("record fallback $localTask failed: ${fallbackRes.exceptionOrNull()?.message?.take(200)}")
        }
        return fallbackRes.getOrNull()
    }

    private fun executeGradleRecord(
        gradleBin: String,
        taskWithPath: String,
        flags: List<String>,
        gradleConfig: GradleExecutionConfig,
        commandRunner: CommandRunner
    ): Result<String> {
        val env = gradleConfig.buildEnvironment()
        // `--rerun` is a task-level option in Gradle and must immediately follow the task path.
        val cmd = listOf(gradleBin, taskWithPath, "--rerun") + flags
        return if (env.isEmpty()) {
            commandRunner.runCommand(cmd, RECORD_TIMEOUT_SECONDS)
        } else {
            commandRunner.runCommand(cmd, RECORD_TIMEOUT_SECONDS, env)
        }
    }

    internal fun extractLoggedArgsForTask(
        gradleOutput: String,
        module: GradleModule,
        taskName: String
    ): String? {
        val expectedFull = "${if (module.gradlePath == ":") "" else module.gradlePath}:$taskName"
        val expectedLocal = "${if (module.localGradlePath == ":") "" else module.localGradlePath}:$taskName"
        var currentHeaderTask = ""
        var fallbackArgs: String? = null

        for (rawLine in gradleOutput.lineSequence()) {
            val line = rawLine.trim()
            val headerMatch = gradleTaskHeaderRegex.find(line)
            if (headerMatch != null) {
                currentHeaderTask = headerMatch.groupValues[1]
                continue
            }
            val inlineMatch = inlineTaskLogRegex.find(line)
            if (inlineMatch != null) {
                val loggedTask = inlineMatch.groupValues[1]
                val argsText = inlineMatch.groupValues[2].trim()
                if (matchesTaskSpec(loggedTask, expectedFull, expectedLocal, taskName)) {
                    return argsText
                }
                fallbackArgs = argsText
                continue
            }
            val warnMatch = warningArgsPrefixRegex.find(line)
            if (warnMatch != null) {
                val argsText = warnMatch.groupValues[1].trim()
                if (currentHeaderTask.isEmpty() ||
                    matchesTaskSpec(currentHeaderTask, expectedFull, expectedLocal, taskName)
                ) {
                    return argsText
                }
                fallbackArgs = argsText
            }
        }
        return fallbackArgs
    }

    private fun matchesTaskSpec(
        loggedTask: String,
        expectedFull: String,
        expectedLocal: String,
        taskName: String
    ): Boolean {
        return loggedTask == expectedFull ||
            loggedTask == expectedLocal ||
            loggedTask.endsWith(expectedLocal) ||
            loggedTask == ":$taskName"
    }

    internal fun parseRecordedCompilerArgs(
        modulePath: String,
        taskName: String,
        rawArgsLine: String
    ): RecordedKotlinCompileConfig? {
        val rawTokens = expandArgFiles(GradleJvmResolver.parseGradleArgs(listOf(rawArgsLine)))
        if (rawTokens.isEmpty()) return null

        val cpEntries = LinkedHashSet<String>()
        val friendEntries = LinkedHashSet<String>()
        val keptFlags = mutableListOf<String>()

        var i = 0
        while (i < rawTokens.size) {
            val token = rawTokens[i]
            when {
                (token == "-classpath" || token == "-cp") && i + 1 < rawTokens.size -> {
                    rawTokens[i + 1].split(File.pathSeparator)
                        .filter { it.isNotBlank() }
                        .forEach(cpEntries::add)
                    i += 2
                }
                token == "-d" && i + 1 < rawTokens.size -> {
                    i += 2
                }
                token.startsWith("-d=") -> {
                    i += 1
                }
                token.startsWith("-Xfriend-paths=") -> {
                    token.removePrefix("-Xfriend-paths=")
                        .split(',', File.pathSeparatorChar)
                        .filter { it.isNotBlank() }
                        .forEach(friendEntries::add)
                    i += 1
                }
                token.startsWith("-Xbuild-file=") || token.startsWith("-Xoutput=") -> {
                    i += 1
                }
                token in twoTokenFlags && i + 1 < rawTokens.size -> {
                    keptFlags.add(token)
                    keptFlags.add(rawTokens[i + 1])
                    i += 2
                }
                token.startsWith("-") -> {
                    keptFlags.add(token)
                    i += 1
                }
                else -> {
                    // Positional source file (.kt, .kts, .java) or source root directory -> omit
                    i += 1
                }
            }
        }

        val kotlinVersion = detectKotlinVersion(keptFlags, cpEntries) ?: return null
        if ("-Xallow-no-source-files" !in keptFlags) {
            keptFlags.add(0, "-Xallow-no-source-files")
        }

        return RecordedKotlinCompileConfig(
            modulePath = modulePath,
            taskName = taskName,
            kotlinVersion = kotlinVersion,
            classpathEntries = cpEntries.toList(),
            friendPaths = friendEntries.toList(),
            compilerFlags = keptFlags
        )
    }

    private fun expandArgFiles(tokens: List<String>): List<String> {
        val result = ArrayList<String>(tokens.size)
        for (token in tokens) {
            if (token.startsWith("@") && token.length > 1) {
                val argFile = File(token.substring(1))
                if (argFile.isFile) {
                    result.addAll(GradleJvmResolver.parseGradleArgs(listOf(argFile.readText())))
                    continue
                }
            }
            result.add(token)
        }
        return result
    }

    private fun detectKotlinVersion(flags: List<String>, classpathEntries: Set<String>): String? {
        for (flag in flags) {
            pluginKotlinVerRegex.find(flag)?.groupValues?.get(1)?.let { return it }
        }
        for (cp in classpathEntries) {
            stdlibVerRegex.find(cp)?.groupValues?.get(1)?.let { return it }
        }
        return null
    }

    private fun saveCached(
        projectRoot: File,
        module: GradleModule,
        taskName: String,
        gradleConfig: GradleExecutionConfig,
        config: RecordedKotlinCompileConfig,
        registryDir: File
    ) {
        runCatching {
            val file = cacheFileFor(projectRoot, module.gradlePath, taskName, gradleConfig, registryDir)
            file.parentFile?.mkdirs()
            val fp = computeModuleBuildFingerprint(projectRoot, module, gradleConfig)
            val sb = StringBuilder()
            sb.append("fingerprint=").append(fp).append('\n')
            sb.append("kotlinVersion=").append(config.kotlinVersion).append('\n')
            sb.append("classpath=").append(config.classpathEntries.joinToString(File.pathSeparator)).append('\n')
            sb.append("friends=").append(config.friendPaths.joinToString(File.pathSeparator)).append('\n')
            for (flag in config.compilerFlags) {
                sb.append("flag=").append(flag).append('\n')
            }
            file.writeText(sb.toString(), StandardCharsets.UTF_8)
        }
    }

    private fun cacheFileFor(
        projectRoot: File,
        modulePath: String,
        taskName: String,
        gradleConfig: GradleExecutionConfig,
        registryDir: File
    ): File {
        val projPrefix = projectHashPrefix(projectRoot)
        val key = "${projectRoot.canonicalPath}|$modulePath|$taskName|${gradleConfig.cacheKeySuffix()}"
        val keyHash = sha256Hex(key).take(12)
        val safeMod = modulePath.trim(':').replace(':', '_').ifEmpty { "root" }
        return File(compileArgsCacheDir(registryDir), "$projPrefix-$safeMod-$taskName-$keyHash.args")
    }

    private fun projectHashPrefix(projectRoot: File): String =
        sha256Hex(runCatching { projectRoot.canonicalPath }.getOrElse { projectRoot.absolutePath }).take(8)

    private fun computeModuleBuildFingerprint(
        projectRoot: File,
        module: GradleModule,
        gradleConfig: GradleExecutionConfig
    ): String {
        val tracked = buildList {
            add(File(projectRoot, "settings.gradle.kts"))
            add(File(projectRoot, "settings.gradle"))
            add(File(projectRoot, "gradle.properties"))
            add(File(projectRoot, "build.gradle.kts"))
            add(File(projectRoot, "build.gradle"))
            add(File(projectRoot, "gradle/libs.versions.toml"))
            module.includedBuildRoot?.let { ib ->
                add(File(ib, "settings.gradle.kts"))
                add(File(ib, "settings.gradle"))
                add(File(ib, "gradle.properties"))
            }
            add(File(module.moduleDir, "build.gradle.kts"))
            add(File(module.moduleDir, "build.gradle"))
        }
        val sb = StringBuilder()
        sb.append(CACHE_FORMAT_VERSION).append('|').append(gradleConfig.cacheKeySuffix()).append('|')
        for (f in tracked) {
            if (f.isFile) {
                sb.append(f.path).append(':').append(f.lastModified()).append(':').append(f.length()).append(';')
            }
        }
        return sha256Hex(sb.toString())
    }

    private fun copyDirPreservingTimestamps(srcDir: File, dstDir: File) {
        if (!srcDir.isDirectory) return
        srcDir.walkTopDown().forEach { src ->
            val rel = src.relativeTo(srcDir).path
            val dst = if (rel.isEmpty()) dstDir else File(dstDir, rel)
            if (src.isDirectory) {
                dst.mkdirs()
            } else if (src.isFile) {
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = true)
                dst.setLastModified(src.lastModified())
            }
        }
    }

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.US, it) }
}

@Suppress("TooManyFunctions", "CyclomaticComplexMethod", "LongParameterList", "TooGenericExceptionCaught")
internal object WarmKotlinCompiler {
    private class LoadedCompiler(
        val lock: Any = Any(),
        val loader: URLClassLoader,
        val compilerInstance: Any,
        val execMethod: Method
    )

    private const val EXTRA_COMPILER_ARGS_CAPACITY = 8
    private val compilersByVersion = ConcurrentHashMap<String, LoadedCompiler>()
    private val warmedVersions = ConcurrentHashMap.newKeySet<String>()
    private val pomDepRegex = Regex("""<dependency>([\s\S]*?)</dependency>""")
    private val pomGroupRegex = Regex("""<groupId>\s*([^<\s]+)\s*</groupId>""")
    private val pomArtifactRegex = Regex("""<artifactId>\s*([^<\s]+)\s*</artifactId>""")
    private val pomVersionRegex = Regex("""<version>\s*([^<$\s]+)\s*</version>""")
    private val pomScopeRegex = Regex("""<scope>\s*([^<\s]+)\s*</scope>""")
    private val pomOptionalRegex = Regex("""<optional>\s*true\s*</optional>""", RegexOption.IGNORE_CASE)

    private val canonicalRuntimeArtifacts = listOf(
        "org.jetbrains.kotlin" to "kotlin-stdlib",
        "org.jetbrains.kotlin" to "kotlin-stdlib-jdk8",
        "org.jetbrains.kotlin" to "kotlin-stdlib-jdk7",
        "org.jetbrains" to "annotations",
        "org.jetbrains.kotlin" to "kotlin-reflect",
        "org.jetbrains.kotlin" to "kotlin-script-runtime",
        "org.jetbrains.kotlin" to "kotlin-daemon-embeddable",
        "org.jetbrains.intellij.deps" to "trove4j",
        "org.jetbrains.kotlinx" to "kotlinx-coroutines-core-jvm",
        "net.java.dev.jna" to "jna"
    )

    fun warmUpAsync(
        kotlinVersion: String,
        gradleUserHome: File = defaultGradleUserHome(),
        logger: HotReloadVerboseLogger? = null
    ) {
        if (!warmedVersions.add(kotlinVersion)) return
        Thread {
            runCatching {
                val t0 = System.currentTimeMillis()
                val loaded = getOrLoadCompiler(kotlinVersion, gradleUserHome) ?: return@Thread
                val tempDir = Files.createTempDirectory("debroid_k2_warmup").toFile()
                try {
                    val dummyKt = File(tempDir, "Warmup.kt").apply {
                        writeText("package debroid.warmup\nfun warm() = 1\n")
                    }
                    val outDir = File(tempDir, "out").apply { mkdirs() }
                    val stdlibJar = findArtifactJar(
                        File(gradleUserHome, "caches/modules-2/files-2.1"),
                        "org.jetbrains.kotlin",
                        "kotlin-stdlib",
                        kotlinVersion
                    )
                    val args = buildList {
                        add("-no-stdlib")
                        add("-no-reflect")
                        if (stdlibJar != null) {
                            add("-classpath")
                            add(stdlibJar.absolutePath)
                        }
                        add("-d")
                        add(outDir.absolutePath)
                        add(dummyKt.absolutePath)
                    }
                    val errBuf = ByteArrayOutputStream()
                    synchronized(loaded.lock) {
                        loaded.execMethod.invoke(
                            loaded.compilerInstance,
                            PrintStream(errBuf, true, StandardCharsets.UTF_8),
                            args.toTypedArray()
                        )
                    }
                    logger?.log(
                        "warmed K2JVMCompiler ($kotlinVersion) in ${System.currentTimeMillis() - t0}ms"
                    )
                } finally {
                    tempDir.deleteRecursively()
                }
            }
        }.apply {
            name = "debroid-kotlinc-warmup-$kotlinVersion"
            isDaemon = true
            start()
        }
    }

    fun compileFiles(
        recorded: RecordedKotlinCompileConfig,
        sourceFiles: List<File>,
        outputDir: File,
        priorPatchDirs: List<File>,
        moduleBaseClassDirs: List<File>,
        gradleUserHome: File = defaultGradleUserHome(),
        logger: HotReloadVerboseLogger? = null
    ): Result<Unit> {
        val existingSources = sourceFiles.filter { it.isFile }
        if (existingSources.isEmpty()) return Result.failure(IllegalArgumentException("No existing Kotlin files"))

        val loaded = getOrLoadCompiler(recorded.kotlinVersion, gradleUserHome)
            ?: return Result.failure(
                IllegalStateException("kotlin-compiler-embeddable-${recorded.kotlinVersion} not found in Gradle cache")
            )

        outputDir.deleteRecursively()
        outputDir.mkdirs()

        val activePatchDirs = priorPatchDirs.filter { it.isDirectory }.map { it.absolutePath }
        val baseDirPaths = moduleBaseClassDirs.filter { it.isDirectory }.map { it.absolutePath }

        val fullClasspath = LinkedHashSet<String>().apply {
            addAll(activePatchDirs)
            addAll(recorded.classpathEntries)
            addAll(baseDirPaths)
        }.joinToString(File.pathSeparator)

        val fullFriends = LinkedHashSet<String>().apply {
            addAll(activePatchDirs)
            addAll(recorded.friendPaths)
            addAll(baseDirPaths)
        }

        val args = ArrayList<String>(
            recorded.compilerFlags.size + existingSources.size + EXTRA_COMPILER_ARGS_CAPACITY
        )
        args.addAll(recorded.compilerFlags)
        args.add("-classpath")
        args.add(fullClasspath)
        if (fullFriends.isNotEmpty()) {
            args.add("-Xfriend-paths=${fullFriends.joinToString(",")}")
        }
        args.add("-d")
        args.add(outputDir.absolutePath)
        existingSources.forEach { args.add(it.absolutePath) }

        val errBytes = ByteArrayOutputStream()
        val startMs = System.currentTimeMillis()
        return synchronized(loaded.lock) {
            try {
                val exitObj = loaded.execMethod.invoke(
                    loaded.compilerInstance,
                    PrintStream(errBytes, true, StandardCharsets.UTF_8),
                    args.toTypedArray()
                )
                val exitName = (exitObj as? Enum<*>)?.name ?: exitObj?.toString().orEmpty()
                val outputText = errBytes.toString(StandardCharsets.UTF_8)
                val dt = System.currentTimeMillis() - startMs
                logger?.log(
                    "K2JVMCompiler (${recorded.kotlinVersion}) compiled " +
                        "${existingSources.map { it.name }} -> $exitName in ${dt}ms"
                )
                if (exitName == "OK") {
                    Result.success(Unit)
                } else {
                    Result.failure(RuntimeException(outputText.ifBlank { "Kotlin compilation failed ($exitName)" }))
                }
            } catch (e: Exception) {
                val outputText = errBytes.toString(StandardCharsets.UTF_8)
                Result.failure(RuntimeException(outputText.ifBlank { e.message ?: "K2JVMCompiler error" }, e))
            }
        }
    }

    private fun getOrLoadCompiler(kotlinVersion: String, gradleUserHome: File): LoadedCompiler? {
        compilersByVersion[kotlinVersion]?.let { return it }
        val files21 = File(gradleUserHome, "caches/modules-2/files-2.1")
        if (!files21.isDirectory) return null

        val compilerJar = findArtifactJar(
            files21 = files21,
            group = "org.jetbrains.kotlin",
            artifact = "kotlin-compiler-embeddable",
            preferredVersion = kotlinVersion,
            requireSameMajorMinor = true
        ) ?: return null

        val resolvedJars = LinkedHashSet<File>()
        resolvedJars.add(compilerJar)

        // 1. Walk POM files when present in files-2.1
        val visitedCoords = mutableSetOf<String>()
        val queue = ArrayDeque<Triple<String, String, String?>>()
        queue.addLast(Triple("org.jetbrains.kotlin", "kotlin-compiler-embeddable", kotlinVersion))
        while (queue.isNotEmpty()) {
            val (g, a, v) = queue.removeFirst()
            if (!visitedCoords.add("$g:$a")) continue
            val jar = findArtifactJar(files21, g, a, v) ?: continue
            resolvedJars.add(jar)
            val pom = findPomNextToJar(jar) ?: continue
            for ((depG, depA, depV) in parseRuntimeDepsFromPom(pom)) {
                if ("$depG:$depA" !in visitedCoords) {
                    queue.addLast(Triple(depG, depA, depV ?: kotlinVersion.takeIf { depG == "org.jetbrains.kotlin" }))
                }
            }
        }

        // 2. Ensure canonical runtime dependencies are included even when Gradle cached .module instead of .pom
        for ((group, artifact) in canonicalRuntimeArtifacts) {
            val preferred = kotlinVersion.takeIf { group == "org.jetbrains.kotlin" }
            findArtifactJar(files21, group, artifact, preferred)?.let(resolvedJars::add)
        }

        return runCatching {
            val urls = resolvedJars.map { it.toURI().toURL() }.toTypedArray()
            val loader = URLClassLoader(urls, ClassLoader.getPlatformClassLoader())
            val k2Cls = loader.loadClass("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
            val instance = k2Cls.getDeclaredConstructor().newInstance()
            val exec = k2Cls.getMethod("exec", PrintStream::class.java, Array<String>::class.java)
            val loaded = LoadedCompiler(
                loader = loader,
                compilerInstance = instance,
                execMethod = exec
            )
            compilersByVersion.putIfAbsent(kotlinVersion, loaded) ?: loaded
        }.getOrNull()
    }

    internal fun findArtifactJar(
        files21: File,
        group: String,
        artifact: String,
        preferredVersion: String? = null,
        requireSameMajorMinor: Boolean = false
    ): File? {
        val artifactDir = File(files21, "$group/$artifact")
        if (!artifactDir.isDirectory) return null
        val verDirs = artifactDir.listFiles()?.filter { it.isDirectory }.orEmpty()
        if (verDirs.isEmpty()) return null

        val preferredMajorMinor = preferredVersion?.split('.')?.take(2)?.joinToString(".")
        val ordered = buildList {
            if (preferredVersion != null) {
                verDirs.firstOrNull { it.name == preferredVersion }?.let(::add)
            }
            val remaining = verDirs
                .filter { it.name != preferredVersion }
                .filter {
                    !requireSameMajorMinor ||
                        preferredMajorMinor == null ||
                        it.name.startsWith("$preferredMajorMinor.")
                }
                .sortedWith(compareByDescending { semanticSortKey(it.name) })
            addAll(remaining)
        }

        for (verDir in ordered) {
            val jar = verDir.walkTopDown().firstOrNull { f ->
                f.isFile &&
                    f.extension == "jar" &&
                    !f.name.endsWith("-sources.jar") &&
                    !f.name.endsWith("-javadoc.jar")
            }
            if (jar != null) return jar
        }
        return null
    }

    private fun findPomNextToJar(jarFile: File): File? {
        val verDir = jarFile.parentFile?.parentFile ?: return null
        return verDir.walkTopDown().firstOrNull { it.isFile && it.extension == "pom" }
    }

    private fun parseRuntimeDepsFromPom(pomFile: File): List<Triple<String, String, String?>> {
        val text = runCatching { pomFile.readText() }.getOrDefault("")
        if (text.isEmpty()) return emptyList()
        val out = mutableListOf<Triple<String, String, String?>>()
        for (match in pomDepRegex.findAll(text)) {
            val block = match.groupValues[1]
            if (pomOptionalRegex.containsMatchIn(block)) continue
            val scope = pomScopeRegex.find(block)?.groupValues?.get(1).orEmpty()
            if (scope.isNotEmpty() && scope != "compile" && scope != "runtime") continue
            val g = pomGroupRegex.find(block)?.groupValues?.get(1) ?: continue
            val a = pomArtifactRegex.find(block)?.groupValues?.get(1) ?: continue
            val v = pomVersionRegex.find(block)?.groupValues?.get(1)
            out.add(Triple(g, a, v))
        }
        return out
    }

    private fun semanticSortKey(version: String): String =
        version.split('.', '-')
            .joinToString(".") { part -> part.toIntOrNull()?.let { "%06d".format(it) } ?: part }

    private fun defaultGradleUserHome(): File =
        System.getenv("GRADLE_USER_HOME")?.takeIf { it.isNotBlank() }?.let(::File)
            ?: File(System.getProperty("user.home"), ".gradle")
}
