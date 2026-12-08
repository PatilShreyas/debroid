package dev.shreyaspatil.debroid.hotreload

import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Persists applied hot-reload `.class` and `.dex` baselines per `(deviceSerial, appId)` tied to
 * the target app's installed `lastUpdateTime` from `dumpsys package <app_id>`.
 *
 * Unlike file-mtime heuristics in `build/tmp/`, patches survive watcher restarts and unrelated
 * `assembleDebug` builds without reinstalling, and are cleared immediately whenever the app is
 * reinstalled (`lastUpdateTime` changes).
 */
class DevicePatchStore(
    val deviceSerial: String,
    val appId: String,
    registryDir: File = HotReloadSyncCoordinator.defaultRegistryDir()
) {
    data class AppliedPatchEntry(
        val modulePath: String,
        val className: String,
        val classBytes: ByteArray?,
        val dexBytes: ByteArray?,
        val syntheticCount: Int? = null,
        val syntheticOwnerClassName: String? = null
    )

    data class LoadedModulePatches(
        val classBytesByName: Map<String, ByteArray>,
        val dexBytesByName: Map<String, ByteArray>,
        val syntheticCountsByOwner: Map<String, Int>
    )

    private val safeDevice = deviceSerial.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "default" }
    private val safeApp = appId.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "unknown" }
    internal val storeDir: File = File(File(File(registryDir, "patches"), safeDevice), safeApp)
    private val metaFile: File = File(storeDir, "install-meta.txt")

    fun syncWithInstalledApp(
        currentInstallTime: String?,
        logger: HotReloadVerboseLogger? = null
    ): Boolean {
        val storedInstallTime = readStoredInstallTime()
        if (currentInstallTime != null && storedInstallTime != null && storedInstallTime != currentInstallTime) {
            clearAll(currentInstallTime)
            logger?.log(
                "App install time changed ($storedInstallTime -> $currentInstallTime); " +
                    "cleared saved patches for $appId on $safeDevice"
            )
            return true
        }
        if (currentInstallTime != null && storedInstallTime == null && storeDir.isDirectory) {
            writeStoredInstallTime(currentInstallTime)
        }
        return false
    }

    fun loadModulePatches(modulePath: String): LoadedModulePatches {
        val modDir = moduleDirFor(modulePath)
        if (!modDir.isDirectory) {
            return LoadedModulePatches(emptyMap(), emptyMap(), emptyMap())
        }
        val classMap = LinkedHashMap<String, ByteArray>()
        val dexMap = LinkedHashMap<String, ByteArray>()
        val synthCounts = LinkedHashMap<String, Int>()

        val classesRoot = File(modDir, "classes")
        if (classesRoot.isDirectory) {
            classesRoot.walkTopDown()
                .filter { it.isFile && it.extension == "class" }
                .forEach { file ->
                    val clsName = file.relativeTo(classesRoot)
                        .invariantSeparatorsPath
                        .removeSuffix(".class")
                        .replace('/', '.')
                    runCatching { file.readBytes() }.getOrNull()?.let { classMap[clsName] = it }
                }
        }

        val dexRoot = File(modDir, "dex")
        if (dexRoot.isDirectory) {
            dexRoot.walkTopDown()
                .filter { it.isFile && it.extension == "dex" }
                .forEach { file ->
                    val clsName = file.relativeTo(dexRoot)
                        .invariantSeparatorsPath
                        .removeSuffix(".dex")
                        .replace('/', '.')
                    runCatching { file.readBytes() }.getOrNull()?.let { dexMap[clsName] = it }
                }
        }

        val synthFile = File(modDir, "synthetics.txt")
        if (synthFile.isFile) {
            runCatching {
                synthFile.readLines(StandardCharsets.UTF_8).forEach { line ->
                    val idx = line.indexOf('=')
                    if (idx > 0) {
                        val owner = line.substring(0, idx)
                        val count = line.substring(idx + 1).toIntOrNull()
                        if (count != null) synthCounts[owner] = count
                    }
                }
            }
        }

        return LoadedModulePatches(classMap, dexMap, synthCounts)
    }

    fun loadSyntheticDexBytesForOwner(ownerBinaryName: String): Map<String, ByteArray> {
        val ownerDir = syntheticOwnerDirFor(ownerBinaryName)
        if (!ownerDir.isDirectory) return emptyMap()
        val result = LinkedHashMap<String, ByteArray>()
        ownerDir.walkTopDown()
            .filter { it.isFile && it.extension == "dex" }
            .forEach { file ->
                val clsName = file.relativeTo(ownerDir)
                    .invariantSeparatorsPath
                    .removeSuffix(".dex")
                    .replace('/', '.')
                runCatching { file.readBytes() }.getOrNull()?.let { result[clsName] = it }
            }
        return result
    }

    fun saveAppliedPatches(
        entries: List<AppliedPatchEntry>,
        currentInstallTime: String?
    ) {
        if (entries.isEmpty()) return
        runCatching {
            storeDir.mkdirs()
            if (currentInstallTime != null) {
                writeStoredInstallTime(currentInstallTime)
            }
            val synthUpdatesByModule = LinkedHashMap<String, MutableMap<String, Int>>()
            for (entry in entries) {
                val relPath = entry.className.replace('.', '/')
                if (entry.syntheticOwnerClassName != null) {
                    entry.dexBytes?.let { bytes ->
                        val out = File(syntheticOwnerDirFor(entry.syntheticOwnerClassName), "$relPath.dex")
                        out.parentFile?.mkdirs()
                        out.writeBytes(bytes)
                    }
                    continue
                }
                val modDir = moduleDirFor(entry.modulePath)
                entry.classBytes?.let { bytes ->
                    val out = File(File(modDir, "classes"), "$relPath.class")
                    out.parentFile?.mkdirs()
                    out.writeBytes(bytes)
                }
                entry.dexBytes?.let { bytes ->
                    val out = File(File(modDir, "dex"), "$relPath.dex")
                    out.parentFile?.mkdirs()
                    out.writeBytes(bytes)
                }
                if (entry.syntheticCount != null) {
                    synthUpdatesByModule
                        .getOrPut(entry.modulePath) { LinkedHashMap() }[entry.className] = entry.syntheticCount
                }
            }
            for ((modPath, counts) in synthUpdatesByModule) {
                val modDir = moduleDirFor(modPath)
                val synthFile = File(modDir, "synthetics.txt")
                val existing = LinkedHashMap<String, Int>()
                if (synthFile.isFile) {
                    synthFile.readLines(StandardCharsets.UTF_8).forEach { line ->
                        val idx = line.indexOf('=')
                        if (idx > 0) {
                            line.substring(idx + 1).toIntOrNull()?.let { existing[line.substring(0, idx)] = it }
                        }
                    }
                }
                existing.putAll(counts)
                synthFile.parentFile?.mkdirs()
                synthFile.writeText(
                    existing.entries.joinToString("\n") { "${it.key}=${it.value}" } + "\n",
                    StandardCharsets.UTF_8
                )
            }
        }
    }

    fun clearAll(newInstallTime: String? = null) {
        runCatching {
            if (storeDir.exists()) {
                storeDir.deleteRecursively()
            }
            if (newInstallTime != null) {
                storeDir.mkdirs()
                writeStoredInstallTime(newInstallTime)
            }
        }
    }

    internal fun readStoredInstallTime(): String? = runCatching {
        if (!metaFile.isFile) return null
        metaFile.readLines(StandardCharsets.UTF_8)
            .firstOrNull { it.startsWith("lastUpdateTime=") }
            ?.removePrefix("lastUpdateTime=")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun writeStoredInstallTime(installTime: String) {
        storeDir.mkdirs()
        metaFile.writeText(
            "appId=$appId\ndevice=$safeDevice\nlastUpdateTime=$installTime\n",
            StandardCharsets.UTF_8
        )
    }

    private fun moduleDirFor(modulePath: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(modulePath.toByteArray(StandardCharsets.UTF_8))
            .take(MODULE_HASH_BYTES)
            .joinToString("") { "%02x".format(Locale.US, it) }
        return File(File(storeDir, "modules"), hash)
    }

    private fun syntheticOwnerDirFor(ownerBinaryName: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(ownerBinaryName.toByteArray(StandardCharsets.UTF_8))
            .take(MODULE_HASH_BYTES)
            .joinToString("") { "%02x".format(Locale.US, it) }
        return File(File(storeDir, "synthetics"), hash)
    }

    companion object {
        private const val MODULE_HASH_BYTES = 8
    }
}
