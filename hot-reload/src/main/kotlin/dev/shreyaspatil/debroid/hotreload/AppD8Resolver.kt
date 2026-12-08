package dev.shreyaspatil.debroid.hotreload

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

@Suppress("MagicNumber", "CyclomaticComplexMethod")
internal object AppD8Resolver {
    data class ResolvedAppD8(
        val d8Jar: File,
        val d8Version: String?,
        val apkMinApi: Int?
    )

    internal data class ApkD8Marker(
        val version: String?,
        val minApi: Int?
    )

    private const val CLASS_MAGIC = 0xCAFEBABE.toInt()
    private const val CP_TAG_UTF8 = 1
    private const val CP_TAG_INTEGER = 3
    private const val CP_TAG_FLOAT = 4
    private const val CP_TAG_LONG = 5
    private const val CP_TAG_DOUBLE = 6
    private const val CP_TAG_CLASS = 7
    private const val CP_TAG_STRING = 8
    private const val CP_TAG_FIELDREF = 9
    private const val CP_TAG_METHODREF = 10
    private const val CP_TAG_INTERFACE_METHODREF = 11
    private const val CP_TAG_NAME_AND_TYPE = 12
    private const val CP_TAG_METHOD_HANDLE = 15
    private const val CP_TAG_METHOD_TYPE = 16
    private const val CP_TAG_DYNAMIC = 17
    private const val CP_TAG_INVOKE_DYNAMIC = 18
    private const val CP_TAG_MODULE = 19
    private const val CP_TAG_PACKAGE = 20
    private const val U16_MASK = 0xFFFF

    private val d8MarkerPrefix = "~~D8{".toByteArray(StandardCharsets.US_ASCII)
    private val versionJsonRegex = Regex(""""version"\s*:\s*"([^"]+)"""")
    private val minApiJsonRegex = Regex(""""min-api"\s*:\s*(\d+)""")
    private val r8VersionTokenRegex = Regex("""^\d+\.\d+\.\d+(?:-[A-Za-z0-9._-]+)?$""")

    fun resolve(
        modules: Collection<GradleModule>,
        resolveVariant: (GradleModule) -> String,
        fallbackD8Executable: String,
        gradleUserHome: File = defaultGradleUserHome(),
        deviceApkFallbackProvider: (() -> File?)? = null
    ): ResolvedAppD8? {
        val marker = extractD8MarkerFromProject(modules, resolveVariant)
            ?: extractD8MarkerFromDeviceApk(deviceApkFallbackProvider)
        val desiredVersion = marker?.version

        val candidateJars = collectCandidateD8Jars(gradleUserHome, fallbackD8Executable)
        if (candidateJars.isEmpty()) return null

        if (desiredVersion != null) {
            val withVersions = candidateJars.map { jar -> jar to readR8VersionFromJar(jar) }
            withVersions.firstOrNull { it.second == desiredVersion }?.let { (jar, ver) ->
                return ResolvedAppD8(jar, ver, marker.minApi)
            }
            val desiredMajorMinor = desiredVersion.split('.').take(2).joinToString(".")
            withVersions.firstOrNull { (_, ver) -> ver != null && ver.startsWith("$desiredMajorMinor.") }
                ?.let { (jar, ver) ->
                    return ResolvedAppD8(jar, ver, marker.minApi)
                }
        }

        val best = candidateJars.first()
        return ResolvedAppD8(best, readR8VersionFromJar(best), marker?.minApi)
    }

    private fun extractD8MarkerFromDeviceApk(deviceApkFallbackProvider: (() -> File?)?): ApkD8Marker? {
        val apk = runCatching { deviceApkFallbackProvider?.invoke() }.getOrNull() ?: return null
        if (!apk.isFile) return null
        val dexBytes = runCatching {
            ZipFile(apk).use { zip ->
                val entry = zip.getEntry("classes.dex") ?: return@use null
                zip.getInputStream(entry).use { it.readBytes() }
            }
        }.getOrNull()
        return parseD8MarkerFromDexBytes(dexBytes)
    }

    private fun extractD8MarkerFromProject(
        modules: Collection<GradleModule>,
        resolveVariant: (GradleModule) -> String
    ): ApkD8Marker? {
        for (app in modules.filter { it.type == ModuleType.ANDROID_APP }) {
            val variant = resolveVariant(app)
            val dexRoot = File(app.moduleDir, "build/intermediates/dex/$variant")
            if (dexRoot.isDirectory) {
                dexRoot.walkTopDown()
                    .filter { it.isFile && it.extension == "dex" }
                    .firstNotNullOfOrNull { dex ->
                        parseD8MarkerFromDexBytes(runCatching { dex.readBytes() }.getOrNull())
                    }
                    ?.let { return it }
            }
            val apkRoots = listOf(
                File(app.moduleDir, "build/outputs/apk"),
                File(app.moduleDir, "build/intermediates/apk")
            )
            for (apkRoot in apkRoots) {
                if (!apkRoot.isDirectory) continue
                val apk = apkRoot.walkTopDown()
                    .filter { it.isFile && it.extension == "apk" }
                    .maxByOrNull { it.lastModified() }
                    ?: continue
                val dexBytes = runCatching {
                    ZipFile(apk).use { zip ->
                        val entry = zip.getEntry("classes.dex") ?: return@use null
                        zip.getInputStream(entry).use { it.readBytes() }
                    }
                }.getOrNull()
                parseD8MarkerFromDexBytes(dexBytes)?.let { return it }
            }
        }
        return null
    }

    internal fun parseD8MarkerFromDexBytes(bytes: ByteArray?): ApkD8Marker? {
        if (bytes == null || bytes.size < d8MarkerPrefix.size + 8) return null
        val limit = bytes.size - d8MarkerPrefix.size
        for (i in 0..limit) {
            if (bytes[i] == d8MarkerPrefix[0] &&
                d8MarkerPrefix.indices.all { j -> bytes[i + j] == d8MarkerPrefix[j] }
            ) {
                var end = i + d8MarkerPrefix.size
                val maxEnd = minOf(bytes.size, i + 512)
                while (end < maxEnd && bytes[end] != 0.toByte() && bytes[end] != '}'.code.toByte()) {
                    end++
                }
                if (end < maxEnd && bytes[end] == '}'.code.toByte()) end++
                val json = String(bytes, i, end - i, StandardCharsets.UTF_8)
                val ver = versionJsonRegex.find(json)?.groupValues?.get(1)
                val minApi = minApiJsonRegex.find(json)?.groupValues?.get(1)?.toIntOrNull()
                if (ver != null || minApi != null) {
                    return ApkD8Marker(ver, minApi)
                }
            }
        }
        return null
    }

    private fun collectCandidateD8Jars(gradleUserHome: File, fallbackD8Executable: String): List<File> {
        val jars = LinkedHashSet<File>()
        val files21 = File(gradleUserHome, "caches/modules-2/files-2.1")
        val cacheDirs = listOf(
            File(files21, "com.android.tools/r8"),
            File(files21, "com.android.tools.build/builder")
        )
        for (dir in cacheDirs) {
            if (!dir.isDirectory) continue
            dir.listFiles()
                ?.filter { it.isDirectory }
                ?.sortedByDescending { it.name }
                ?.forEach { verDir ->
                    verDir.walkTopDown()
                        .filter { f ->
                            f.isFile &&
                                f.extension == "jar" &&
                                !f.name.endsWith("-sources.jar") &&
                                !f.name.endsWith("-javadoc.jar") &&
                                hasD8ClassEntry(f)
                        }
                        .forEach(jars::add)
                }
        }

        val d8File = File(fallbackD8Executable)
        d8File.parentFile?.let { parent ->
            File(parent, "lib/d8.jar").takeIf { it.isFile }?.let(jars::add)
            File(parent, "d8.jar").takeIf { it.isFile }?.let(jars::add)
        }
        return jars.toList()
    }

    private fun hasD8ClassEntry(jarFile: File): Boolean = runCatching {
        ZipFile(jarFile).use { zip -> zip.getEntry("com/android/tools/r8/D8.class") != null }
    }.getOrDefault(false)

    internal fun readR8VersionFromJar(jarFile: File): String? = runCatching {
        ZipFile(jarFile).use { zip ->
            zip.getEntry("r8-version.properties")?.let { propEntry ->
                val props = java.util.Properties()
                zip.getInputStream(propEntry).use(props::load)
                val raw = props.getProperty("version.version")?.trim()?.substringBefore(' ')
                if (!raw.isNullOrBlank()) return@use raw
            }
            val entry = zip.getEntry("com/android/tools/r8/Version.class") ?: return@use null
            val clsBytes = zip.getInputStream(entry).use { it.readBytes() }
            extractVersionUtf8FromClass(clsBytes)
        }
    }.getOrNull()

    private fun extractVersionUtf8FromClass(bytes: ByteArray): String? {
        if (bytes.size < 24) return null
        val buf = ByteBuffer.wrap(bytes)
        if (buf.int != CLASS_MAGIC) return null
        buf.short
        buf.short
        val cpCount = buf.short.toInt() and U16_MASK
        val candidates = mutableListOf<String>()
        var slot = 1
        while (slot < cpCount && buf.hasRemaining()) {
            when (buf.get().toInt() and 0xFF) {
                CP_TAG_UTF8 -> {
                    val len = buf.short.toInt() and U16_MASK
                    val raw = ByteArray(len)
                    buf.get(raw)
                    val s = String(raw, StandardCharsets.UTF_8).substringBefore(' ')
                    if (r8VersionTokenRegex.matches(s)) {
                        candidates.add(s)
                    }
                    slot += 1
                }
                CP_TAG_CLASS, CP_TAG_STRING, CP_TAG_METHOD_TYPE, CP_TAG_MODULE, CP_TAG_PACKAGE -> {
                    buf.position(buf.position() + 2)
                    slot += 1
                }
                CP_TAG_METHOD_HANDLE -> {
                    buf.position(buf.position() + 3)
                    slot += 1
                }
                CP_TAG_INTEGER, CP_TAG_FLOAT, CP_TAG_FIELDREF, CP_TAG_METHODREF,
                CP_TAG_INTERFACE_METHODREF, CP_TAG_NAME_AND_TYPE, CP_TAG_DYNAMIC, CP_TAG_INVOKE_DYNAMIC -> {
                    buf.position(buf.position() + 4)
                    slot += 1
                }
                CP_TAG_LONG, CP_TAG_DOUBLE -> {
                    buf.position(buf.position() + 8)
                    slot += 2
                }
                else -> return null
            }
        }
        return candidates.firstOrNull { !it.endsWith(".java") }
    }

    private fun defaultGradleUserHome(): File =
        System.getenv("GRADLE_USER_HOME")?.takeIf { it.isNotBlank() }?.let(::File)
            ?: File(System.getProperty("user.home"), ".gradle")
}
