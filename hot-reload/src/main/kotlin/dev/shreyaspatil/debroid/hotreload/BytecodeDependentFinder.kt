package dev.shreyaspatil.debroid.hotreload

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

internal data class DependentSourceBatch(
    val module: GradleModule,
    val filesWithReasons: Map<File, Set<String>>
) {
    fun formatFileDescriptions(): List<String> =
        filesWithReasons.entries.map { (file, triggers) ->
            if (triggers.isEmpty()) {
                file.name
            } else {
                "${file.name} (uses what ${triggers.joinToString(", ")} changed)"
            }
        }
}

@Suppress("MagicNumber", "CyclomaticComplexMethod", "LongMethod", "LongParameterList", "TooManyFunctions")
internal object BytecodeDependentFinder {
    private const val CLASS_MAGIC = 0xCAFEBABE.toInt()
    private const val MIN_CLASS_BYTES = 24
    private const val U16_MASK = 0xFFFF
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

    private val ignoredSourceSets = setOf("test", "androidTest", "commonTest", "jvmTest", "desktopTest")

    data class TriggeredImpact(
        val triggerFileName: String,
        val impact: ClassBytecodeAnalyzer.OutboundBytecodeImpact
    )

    private class LightClassSummary(
        val thisInternalName: String,
        val sourceFileName: String?,
        val memberRefs: Set<Pair<String, String>>,
        val inlineMarkers: Set<String>,
        val smapHints: List<String>
    )

    fun findAffectedSourceFiles(
        impacts: List<TriggeredImpact>,
        watchedModules: Collection<GradleModule>,
        alreadyEditedFiles: Set<File>,
        classBytesForModule: (GradleModule) -> Map<String, ByteArray>
    ): List<DependentSourceBatch> {
        val activeImpacts = impacts.filter { !it.impact.isEmpty() }
        if (activeImpacts.isEmpty()) return emptyList()

        val memberTriggers = HashMap<Pair<String, String>, MutableSet<String>>()
        val inlineTriggers = HashMap<String, MutableList<Pair<String, String>>>()
        val constTriggers = HashMap<String, MutableSet<String>>()

        for (item in activeImpacts) {
            for (member in item.impact.changedMembers) {
                memberTriggers.getOrPut(member) { LinkedHashSet() }.add(item.triggerFileName)
            }
            for ((owner, inlineName) in item.impact.changedInlineFunctions) {
                inlineTriggers.getOrPut(inlineName) { mutableListOf() }.add(owner to item.triggerFileName)
            }
            for (constName in item.impact.changedConstNames) {
                constTriggers.getOrPut(constName) { LinkedHashSet() }.add(item.triggerFileName)
            }
        }

        val canonicalEdited = alreadyEditedFiles.mapTo(HashSet()) { file ->
            runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
        }
        val constRegexByName = constTriggers.keys.associateWith { name ->
            Regex("""\b${Regex.escape(name)}\b""")
        }

        val orderedModules = topologicalOrderModules(watchedModules)
        val batches = mutableListOf<DependentSourceBatch>()

        for (module in orderedModules) {
            val moduleSources = collectModuleSourceFiles(module)
            if (moduleSources.isEmpty()) continue
            val sourcesByName = moduleSources.groupBy { it.name }
            val matchedForModule = LinkedHashMap<File, LinkedHashSet<String>>()

            if (memberTriggers.isNotEmpty() || inlineTriggers.isNotEmpty()) {
                val classesMap = classBytesForModule(module)
                for ((_, classBytes) in classesMap) {
                    val summary = parseLightClassSummary(classBytes) ?: continue
                    val matchedTriggers = LinkedHashSet<String>()

                    if (memberTriggers.isNotEmpty()) {
                        for (ref in summary.memberRefs) {
                            memberTriggers[ref]?.let(matchedTriggers::addAll)
                        }
                    }
                    if (inlineTriggers.isNotEmpty() && summary.inlineMarkers.isNotEmpty()) {
                        for (markerFn in summary.inlineMarkers) {
                            val ownersAndFiles = inlineTriggers[markerFn] ?: continue
                            for ((owner, trigFile) in ownersAndFiles) {
                                val ownerMatchesSmap = summary.smapHints.isEmpty() ||
                                    summary.smapHints.any { it.contains(owner) || it.contains(trigFile) }
                                if (ownerMatchesSmap) {
                                    matchedTriggers.add(trigFile)
                                }
                            }
                        }
                    }

                    if (matchedTriggers.isEmpty()) continue
                    val resolvedFile = resolveSourceFileForClass(summary, sourcesByName) ?: continue
                    if (resolvedFile !in canonicalEdited) {
                        matchedForModule.getOrPut(resolvedFile) { LinkedHashSet() }.addAll(matchedTriggers)
                    }
                }
            }

            if (constRegexByName.isNotEmpty()) {
                for (srcFile in moduleSources) {
                    if (srcFile in canonicalEdited) continue
                    val text = runCatching { srcFile.readText() }.getOrDefault("")
                    if (text.isEmpty()) continue
                    for ((constName, regex) in constRegexByName) {
                        if (text.contains(constName) && regex.containsMatchIn(text)) {
                            val triggers = constTriggers[constName].orEmpty()
                            matchedForModule.getOrPut(srcFile) { LinkedHashSet() }.addAll(triggers)
                        }
                    }
                }
            }

            if (matchedForModule.isNotEmpty()) {
                batches.add(DependentSourceBatch(module, matchedForModule))
            }
        }

        return batches
    }

    private fun resolveSourceFileForClass(
        summary: LightClassSummary,
        sourcesByName: Map<String, List<File>>
    ): File? {
        val pkgRelPath = summary.thisInternalName.substringBeforeLast('/', "")
        val srcName = summary.sourceFileName
        if (srcName != null) {
            val candidates = sourcesByName[srcName].orEmpty()
            if (candidates.size == 1) return candidates.first()
            if (candidates.size > 1) {
                return candidates.firstOrNull { it.invariantSeparatorsPath.contains("/$pkgRelPath/") }
                    ?: candidates.first()
            }
        }
        val guessedBase = summary.thisInternalName.substringAfterLast('/')
            .substringBefore('$')
            .removeSuffix("Kt")
        return sourcesByName["$guessedBase.kt"]?.firstOrNull()
            ?: sourcesByName["$guessedBase.java"]?.firstOrNull()
    }

    private fun collectModuleSourceFiles(module: GradleModule): List<File> {
        val srcRoot = File(module.moduleDir, "src")
        if (!srcRoot.isDirectory) return emptyList()
        val out = mutableListOf<File>()
        val sourceSets = srcRoot.listFiles()?.filter { it.isDirectory && it.name !in ignoredSourceSets }.orEmpty()
        for (ss in sourceSets) {
            ss.walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .forEach { file ->
                    out.add(runCatching { file.canonicalFile }.getOrElse { file.absoluteFile })
                }
        }
        return out
    }

    private fun topologicalOrderModules(modules: Collection<GradleModule>): List<GradleModule> {
        val byPath = modules.associateBy { it.gradlePath }
        val ordered = mutableListOf<GradleModule>()
        val temp = mutableSetOf<String>()
        val perm = mutableSetOf<String>()

        fun visit(path: String) {
            if (path in perm) return
            val mod = byPath[path] ?: return
            if (!temp.add(path)) return
            for (dep in mod.dependencies) {
                visit(dep)
            }
            temp.remove(path)
            perm.add(path)
            ordered.add(mod)
        }

        for (mod in modules) {
            visit(mod.gradlePath)
        }
        return ordered
    }

    private fun parseLightClassSummary(bytes: ByteArray): LightClassSummary? = runCatching {
        if (bytes.size < MIN_CLASS_BYTES) return null
        val buf = ByteBuffer.wrap(bytes)
        if (buf.int != CLASS_MAGIC) return null
        buf.short
        buf.short
        val cpCount = buf.short.toInt() and U16_MASK

        val utf8Pool = HashMap<Int, String>(cpCount)
        val classNameIdx = HashMap<Int, Int>()
        val rawMemberRefs = ArrayList<Pair<Int, Int>>()
        val nameAndTypes = HashMap<Int, Int>()
        val inlineMarkers = HashSet<String>()
        val smapHints = ArrayList<String>(1)

        var slot = 1
        while (slot < cpCount) {
            when (buf.get().toInt() and 0xFF) {
                CP_TAG_UTF8 -> {
                    val len = buf.short.toInt() and U16_MASK
                    val strBytes = ByteArray(len)
                    buf.get(strBytes)
                    val s = String(strBytes, StandardCharsets.UTF_8)
                    utf8Pool[slot] = s
                    if (s.startsWith("\$i\$f\$") && s.length > 5) {
                        inlineMarkers.add(s.substring(5).substringBefore('$'))
                    } else if (s.startsWith("SMAP\n")) {
                        smapHints.add(s)
                    }
                    slot += 1
                }
                CP_TAG_CLASS -> {
                    classNameIdx[slot] = buf.short.toInt() and U16_MASK
                    slot += 1
                }
                CP_TAG_FIELDREF, CP_TAG_METHODREF, CP_TAG_INTERFACE_METHODREF -> {
                    val cIdx = buf.short.toInt() and U16_MASK
                    val natIdx = buf.short.toInt() and U16_MASK
                    rawMemberRefs.add(cIdx to natIdx)
                    slot += 1
                }
                CP_TAG_NAME_AND_TYPE -> {
                    val nIdx = buf.short.toInt() and U16_MASK
                    buf.short // descIdx
                    nameAndTypes[slot] = nIdx
                    slot += 1
                }
                CP_TAG_STRING, CP_TAG_METHOD_TYPE, CP_TAG_MODULE, CP_TAG_PACKAGE -> {
                    buf.position(buf.position() + 2)
                    slot += 1
                }
                CP_TAG_METHOD_HANDLE -> {
                    buf.position(buf.position() + 3)
                    slot += 1
                }
                CP_TAG_INTEGER, CP_TAG_FLOAT, CP_TAG_DYNAMIC, CP_TAG_INVOKE_DYNAMIC -> {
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

        buf.short // access_flags
        val thisClassCp = buf.short.toInt() and U16_MASK
        buf.short // super_class
        val thisInternalName = classNameIdx[thisClassCp]?.let { utf8Pool[it] }.orEmpty()

        val ifacesCount = buf.short.toInt() and U16_MASK
        buf.position(buf.position() + ifacesCount * 2)

        // Skip fields & methods to read class attributes (SourceFile)
        repeat(2) {
            val memberCount = buf.short.toInt() and U16_MASK
            repeat(memberCount) {
                buf.position(buf.position() + 6)
                val attrsCount = buf.short.toInt() and U16_MASK
                repeat(attrsCount) {
                    buf.short
                    val attrLen = buf.int
                    buf.position(buf.position() + attrLen)
                }
            }
        }

        var sourceFileName: String? = null
        val classAttrsCount = buf.short.toInt() and U16_MASK
        repeat(classAttrsCount) {
            val attrName = utf8Pool[buf.short.toInt() and U16_MASK].orEmpty()
            val attrLen = buf.int
            val attrEnd = buf.position() + attrLen
            if (attrName == "SourceFile" && attrLen == 2) {
                sourceFileName = utf8Pool[buf.short.toInt() and U16_MASK]
            } else if (attrName == "SourceDebugExtension" && attrLen > 0) {
                val smapBytes = ByteArray(attrLen)
                buf.get(smapBytes)
                smapHints.add(String(smapBytes, StandardCharsets.UTF_8))
            }
            buf.position(attrEnd)
        }

        val resolvedRefs = HashSet<Pair<String, String>>(rawMemberRefs.size)
        for ((cIdx, natIdx) in rawMemberRefs) {
            val owner = classNameIdx[cIdx]?.let { utf8Pool[it] } ?: continue
            val mName = nameAndTypes[natIdx]?.let { utf8Pool[it] } ?: continue
            resolvedRefs.add(owner to mName)
        }

        LightClassSummary(
            thisInternalName = thisInternalName,
            sourceFileName = sourceFileName,
            memberRefs = resolvedRefs,
            inlineMarkers = inlineMarkers,
            smapHints = smapHints
        )
    }.getOrNull()
}
