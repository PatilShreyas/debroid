package dev.shreyaspatil.debroid.hotreload

import dev.shreyaspatil.debroid.adb.AdbManager
import java.io.File
import java.nio.file.Files

class JvmtiAgentInstaller(
    private val adbManager: AdbManager
) {
    private var cachedAbi: String? = null
    private val installedAgentApps = mutableSetOf<String>()

    companion object {
        private const val RESULT_POLL_ATTEMPTS = 160
        private const val RESULT_POLL_SLEEP_MS = 15L
        private const val AGENT_FILENAME = "libdebroid_hotreload.so"
        private const val SYNTHETIC_MARKER_PREFIX = "\$\$ExternalSynthetic"
        private const val DESUGAR_LIB_PREFIX = "j\$."
    }

    fun invalidateInstalledAgent(appId: String) {
        installedAgentApps.remove(appId)
    }

    fun applyHotReload(
        appId: String,
        classPayloads: List<ClassDexPayload>,
        combinedDexFile: File?
    ): AgentExecutionResult = applyHotReload(appId, classPayloads, combinedDexFile, 0)

    fun applyHotReload(
        appId: String,
        classPayloads: List<ClassDexPayload>,
        combinedDexFile: File?,
        addedSyntheticsCount: Int
    ): AgentExecutionResult {
        val abi = cachedAbi ?: detectDeviceAbi().also { detected ->
            if (isSupportedAbi(detected)) {
                cachedAbi = detected
            }
        }
        if (!isSupportedAbi(abi)) {
            return AgentExecutionResult.Error("UNSUPPORTED_ABI", "No bundled JVMTI agent for ABI $abi")
        }

        val firstAttempt = executeHotReloadAttempt(
            appId = appId,
            abi = abi,
            classPayloads = classPayloads,
            combinedDexFile = combinedDexFile,
            addedSyntheticsCount = addedSyntheticsCount,
            includeAgentBinary = appId !in installedAgentApps
        )
        if (shouldRetryWithAgentReinstall(firstAttempt, appId)) {
            installedAgentApps.remove(appId)
            return executeHotReloadAttempt(
                appId = appId,
                abi = abi,
                classPayloads = classPayloads,
                combinedDexFile = combinedDexFile,
                addedSyntheticsCount = addedSyntheticsCount,
                includeAgentBinary = true
            )
        }
        return firstAttempt
    }

    private fun shouldRetryWithAgentReinstall(result: AgentExecutionResult, appId: String): Boolean {
        if (appId !in installedAgentApps) return false
        val error = result as? AgentExecutionResult.Error ?: return false
        return error.code == "ATTACH_AGENT_FAILED" || error.code == "RUN_AS_COPY_FAILED"
    }

    @Suppress("LongParameterList")
    private fun executeHotReloadAttempt(
        appId: String,
        abi: String,
        classPayloads: List<ClassDexPayload>,
        combinedDexFile: File?,
        addedSyntheticsCount: Int,
        includeAgentBinary: Boolean
    ): AgentExecutionResult {
        val hostTempDir = Files.createTempDirectory("debroid_hr_stage").toFile()
        try {
            val pushStartMs = System.currentTimeMillis()
            if (includeAgentBinary && extractBundledAgent(abi, hostTempDir) == null) {
                return AgentExecutionResult.Error("UNSUPPORTED_ABI", "No bundled JVMTI agent for ABI $abi")
            }

            val appAgentDir = "/data/data/$appId/code_cache/debroid_hr"
            val stageError = stageAndCopyFilesToApp(
                appId = appId,
                hostTempDir = hostTempDir,
                classPayloads = classPayloads,
                combinedDexFile = combinedDexFile,
                addedSyntheticsCount = addedSyntheticsCount,
                includeAgentBinary = includeAgentBinary
            )
            val pushMs = System.currentTimeMillis() - pushStartMs
            if (stageError != null) return stageError.copy(pushMs = pushMs)

            val applyStartMs = System.currentTimeMillis()
            val attachSpec = "$appAgentDir/$AGENT_FILENAME=$appAgentDir/manifest.txt"
            val attachRes = adbManager.runShell("cmd", "activity", "attach-agent", appId, attachSpec)
            if (attachRes.isFailure) {
                val applyMs = System.currentTimeMillis() - applyStartMs
                return AgentExecutionResult.Error(
                    code = "ATTACH_AGENT_FAILED",
                    message = "cmd activity attach-agent failed: ${attachRes.exceptionOrNull()?.message}",
                    pushMs = pushMs,
                    applyMs = applyMs
                )
            }
            installedAgentApps.add(appId)

            val rawRes = pollAgentResult(appId, "$appAgentDir/result.txt")
            val applyMs = System.currentTimeMillis() - applyStartMs
            return when (rawRes) {
                is AgentExecutionResult.Success -> rawRes.copy(pushMs = pushMs, applyMs = applyMs)
                is AgentExecutionResult.StructuralIncompatible -> rawRes.copy(pushMs = pushMs, applyMs = applyMs)
                is AgentExecutionResult.Error -> rawRes.copy(pushMs = pushMs, applyMs = applyMs)
            }
        } finally {
            hostTempDir.deleteRecursively()
        }
    }

    @Suppress("SpreadOperator", "LongParameterList")
    private fun stageAndCopyFilesToApp(
        appId: String,
        hostTempDir: File,
        classPayloads: List<ClassDexPayload>,
        combinedDexFile: File?,
        addedSyntheticsCount: Int,
        includeAgentBinary: Boolean
    ): AgentExecutionResult.Error? {
        val remoteTmpDir = "/data/local/tmp/debroid_hr_$appId"
        val appAgentDir = "/data/data/$appId/code_cache/debroid_hr"
        val hasCombinedDex = combinedDexFile != null && combinedDexFile.exists()

        val reloadToken = System.nanoTime()
        val manifestLines = mutableListOf<String>()
        if (hasCombinedDex) {
            val combinedName = "new_classes_$reloadToken.dex"
            val stagedCombined = File(hostTempDir, combinedName)
            combinedDexFile.copyTo(stagedCombined, overwrite = true)
            manifestLines.add("combined_dex=$appAgentDir/$combinedName")
        }
        if (addedSyntheticsCount > 0) {
            manifestLines.add("added_synthetics=$addedSyntheticsCount")
        }

        var redefineFileIdx = 0
        for (payload in classPayloads) {
            val isNewSyntheticOrDesugarWrapper = payload.isD8Synthetic ||
                payload.className.contains(SYNTHETIC_MARKER_PREFIX) ||
                payload.className.startsWith(DESUGAR_LIB_PREFIX)
            val entryKey = if (payload.isD8Synthetic) "synth_class" else "class"
            if (hasCombinedDex && isNewSyntheticOrDesugarWrapper) {
                manifestLines.add("$entryKey=${payload.className}|")
            } else {
                val fileName = if (hasCombinedDex) {
                    "redefine_${redefineFileIdx++}.dex"
                } else {
                    "cls_${reloadToken}_${redefineFileIdx++}.dex"
                }
                payload.dexFile.copyTo(File(hostTempDir, fileName), overwrite = true)
                manifestLines.add("$entryKey=${payload.className}|$appAgentDir/$fileName")
            }
            appendPayloadMetadataManifestLines(payload, manifestLines)
        }

        val manifestFile = File(hostTempDir, "manifest.txt")
        manifestFile.writeText(manifestLines.joinToString("\n") + "\n")

        adbManager.runShell("rm -rf $remoteTmpDir && mkdir -p $remoteTmpDir")

        val filesToPush = hostTempDir.listFiles().orEmpty().sortedBy { it.name }
        val pushError = pushStagedFiles(hostTempDir, filesToPush, remoteTmpDir)
        if (pushError != null) return pushError

        val stageCommands = mutableListOf<String>()
        if (includeAgentBinary) {
            stageCommands.add("rm -rf $appAgentDir && mkdir -p $appAgentDir")
        } else {
            val rmTargets = buildList {
                add("$appAgentDir/result.txt")
                filesToPush.forEach { add("$appAgentDir/${it.name}") }
            }.joinToString(" ")
            stageCommands.add("rm -f $rmTargets")
        }

        val cpSources = filesToPush.joinToString(" ") { "$remoteTmpDir/${it.name}" }
        stageCommands.add("cp $cpSources $appAgentDir/")

        val dexTargets = filesToPush
            .filter { it.extension == "dex" }
            .joinToString(" ") { "$appAgentDir/${it.name}" }
        if (dexTargets.isNotEmpty()) {
            stageCommands.add("chmod 400 $dexTargets")
        }
        if (includeAgentBinary) {
            stageCommands.add("chmod 700 $appAgentDir/$AGENT_FILENAME")
        }

        val innerScript = stageCommands.joinToString(" && ")
        val stageRes = adbManager.runShell("chmod -R 755 $remoteTmpDir && run-as $appId sh -c '$innerScript'")
        if (stageRes.isFailure) {
            return AgentExecutionResult.Error(
                "RUN_AS_COPY_FAILED",
                "Failed to copy staged payload into app code_cache: ${stageRes.exceptionOrNull()?.message}"
            )
        }
        return null
    }

    private fun appendPayloadMetadataManifestLines(
        payload: ClassDexPayload,
        manifestLines: MutableList<String>
    ) {
        if (payload.className.contains(SYNTHETIC_MARKER_PREFIX)) return
        if (payload.reinitClinit) {
            manifestLines.add("reinit_clinit=${payload.className}")
        }
        for (scopeKey in payload.resetScopeKeys) {
            manifestLines.add("reset_scope_key=$scopeKey")
        }
        if (payload.resetScope) {
            manifestLines.add("reset_scope_class=${payload.className}")
        }
        for (changedKey in payload.changedScopeKeys) {
            manifestLines.add("changed_scope_key=$changedKey")
        }
        if (payload.invalidateAllClassScopes) {
            manifestLines.add("invalidate_all_scopes=${payload.className}")
        }
        for (update in payload.staticFieldUpdates) {
            manifestLines.add(
                "static_field=${update.className}|${update.fieldName}|${update.descriptor}|${update.value}"
            )
        }
    }

    private fun pushStagedFiles(
        hostTempDir: File,
        filesToPush: List<File>,
        remoteTmpDir: String
    ): AgentExecutionResult.Error? {
        if (filesToPush.isEmpty()) return null
        val pushRes = if (filesToPush.size == 1) {
            val single = filesToPush.first()
            adbManager.pushFile(single.absolutePath, "$remoteTmpDir/${single.name}")
        } else {
            adbManager.pushFile("${hostTempDir.absolutePath}/.", remoteTmpDir)
        }
        if (pushRes.isFailure) {
            return AgentExecutionResult.Error(
                "ADB_PUSH_FAILED",
                "Failed to push staged files: ${pushRes.exceptionOrNull()?.message}"
            )
        }
        return null
    }

    private fun pollAgentResult(appId: String, remoteResultPath: String): AgentExecutionResult {
        val waitScript = "i=0; while [ \$i -lt $RESULT_POLL_ATTEMPTS ]; do " +
            "if [ -s $remoteResultPath ]; then cat $remoteResultPath; exit 0; fi; " +
            "sleep 0.015; i=\$((i+1)); done; exit 0"
        val waitRes = adbManager.runShell("run-as $appId sh -c '$waitScript'")
        val waitedText = waitRes.getOrNull()?.trim().orEmpty()
        if (waitedText.isNotEmpty() && !waitedText.contains("No such file")) {
            return parseResultLine(waitedText)
        }
        return AgentExecutionResult.Error(
            "AGENT_TIMEOUT",
            "JVMTI agent did not write result.txt within ${RESULT_POLL_ATTEMPTS * RESULT_POLL_SLEEP_MS}ms"
        )
    }

    internal fun parseResultLine(text: String): AgentExecutionResult {
        val lines = text.lines()
        val props = lines
            .firstOrNull { it.startsWith("status=") }
            ?.split(" ")
            ?.mapNotNull { token ->
                val idx = token.indexOf('=')
                if (idx > 0) token.substring(0, idx) to token.substring(idx + 1) else null
            }
            ?.toMap()
            .orEmpty()
        val runtimeError = lines
            .firstOrNull { it.startsWith("runtime_error=") }
            ?.removePrefix("runtime_error=")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        return when (props["status"]) {
            "OK" -> {
                val mode = runCatching { ReloadMode.valueOf(props["mode"].orEmpty()) }
                    .getOrDefault(ReloadMode.JVMTI_HOT_SWAP)
                val ui = runCatching { UiRefreshMode.valueOf(props["ui"].orEmpty()) }
                    .getOrDefault(UiRefreshMode.COMPOSE_HOT_RELOAD)
                val added = props["added"]?.toIntOrNull() ?: props["new"]?.toIntOrNull() ?: 0
                AgentExecutionResult.Success(
                    mode = mode,
                    redefinedCount = props["redefined"]?.toIntOrNull() ?: 0,
                    newClassesCount = added,
                    uiRefresh = ui,
                    runtimeError = runtimeError,
                    recomposedCount = props["recomposed"]?.toIntOrNull() ?: 0,
                    stateResetCount = props["state_reset"]?.toIntOrNull() ?: 0,
                    staticsRerunCount = props["statics_rerun"]?.toIntOrNull() ?: 0
                )
            }
            "STRUCTURAL_INCOMPATIBLE" -> {
                AgentExecutionResult.StructuralIncompatible(props["reason"] ?: "STRUCTURAL_CHANGE")
            }
            else -> {
                AgentExecutionResult.Error(
                    code = props["code"] ?: "AGENT_ERROR",
                    message = props["msg"]?.replace('_', ' ') ?: text
                )
            }
        }
    }

    private fun isSupportedAbi(abi: String): Boolean {
        return JvmtiAgentInstaller::class.java.getResource("/native/$abi/$AGENT_FILENAME") != null
    }

    private fun detectDeviceAbi(): String {
        val abi = adbManager.runShell("getprop", "ro.product.cpu.abi")
            .getOrNull()
            ?.trim()
            .orEmpty()
        return when {
            abi.contains("arm64") -> "arm64-v8a"
            abi.contains("x86_64") -> "x86_64"
            abi.contains("x86") -> "x86"
            abi.contains("arm") -> "armeabi-v7a"
            else -> abi.ifEmpty { "unknown" }
        }
    }

    private fun extractBundledAgent(abi: String, targetDir: File): File? {
        val stream = JvmtiAgentInstaller::class.java.getResourceAsStream("/native/$abi/$AGENT_FILENAME")
            ?: return null
        val outFile = File(targetDir, AGENT_FILENAME)
        stream.use { input ->
            outFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        return outFile
    }
}
