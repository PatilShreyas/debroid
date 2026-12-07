package dev.shreyaspatil.debroid.hotreload

import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.Locale

class HotReloadVerboseLogger(
    private val verboseToStderr: Boolean = false,
    private val logFile: File? = null
) {
    fun log(message: String) {
        val singleLine = message.replace('\n', ' ').replace('\r', ' ').trim()
        if (singleLine.isEmpty()) return
        if (verboseToStderr) {
            System.err.println("[VERBOSE] $singleLine")
        }
        val target = logFile ?: return
        runCatching {
            target.parentFile?.mkdirs()
            val stamped = "${Instant.now()} $singleLine\n"
            FileOutputStream(target, true).use { fos ->
                fos.write(stamped.toByteArray(StandardCharsets.UTF_8))
            }
        }
    }

    companion object {
        private const val HASH_PREFIX_BYTES = 6
        private const val MAX_LOG_SIZE_BYTES = 2L * 1024L * 1024L

        fun createForSession(
            appId: String,
            projectDir: File,
            verbose: Boolean,
            registryDir: File = HotReloadSyncCoordinator.defaultRegistryDir()
        ): HotReloadVerboseLogger {
            val canonicalProject = runCatching { projectDir.canonicalPath }.getOrElse { projectDir.absolutePath }
            val hash = MessageDigest.getInstance("SHA-256")
                .digest("$appId|$canonicalProject".toByteArray(StandardCharsets.UTF_8))
                .take(HASH_PREFIX_BYTES)
                .joinToString("") { "%02x".format(Locale.US, it) }
            val safeApp = appId.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val file = File(registryDir, "verbose-$safeApp-$hash.log")
            runCatching {
                if (file.isFile && file.length() > MAX_LOG_SIZE_BYTES) {
                    file.delete()
                }
            }
            return HotReloadVerboseLogger(verboseToStderr = verbose, logFile = file)
        }
    }
}
