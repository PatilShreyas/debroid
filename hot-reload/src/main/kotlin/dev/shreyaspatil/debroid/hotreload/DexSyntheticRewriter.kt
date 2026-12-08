package dev.shreyaspatil.debroid.hotreload

import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.Annotation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.DualReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.Reference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.rewriter.ClassDefRewriter
import com.android.tools.smali.dexlib2.rewriter.DexRewriter
import com.android.tools.smali.dexlib2.rewriter.Rewriter
import com.android.tools.smali.dexlib2.rewriter.RewriterModule
import com.android.tools.smali.dexlib2.rewriter.Rewriters
import com.android.tools.smali.dexlib2.rewriter.TypeRewriter
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Matches D8-synthesized helper classes (identified by `@SynthesizedClass` / `@SynthesizedClassV2`
 * annotations) against the synthetics already running in the target app per owner class:
 * - Same normalized code -> dropped from the patch; host references rewritten to the running class.
 * - Different code, same shape -> sent under the existing running name as an in-place redefinition.
 * - New or changed shape -> renamed to `<name>$hr<gen>` via dexlib2's [DexRewriter] as an added class.
 */
@Suppress("MagicNumber", "TooManyFunctions", "CyclomaticComplexMethod", "LongMethod")
internal object DexSyntheticRewriter {
    private const val MIN_VALID_DEX_SIZE = 112
    private const val R8_SYNTHESIZED_PREFIX = "Lcom/android/tools/r8/annotations/SynthesizedClass"
    private const val EXTERNAL_SYNTHETIC_TOKEN = "\$\$ExternalSynthetic"
    private const val COMPOSER_KT_DESC = "Landroidx/compose/runtime/ComposerKt;"
    private const val COMPOSER_DESC = "Landroidx/compose/runtime/Composer;"
    private const val COMPOSABLE_LAMBDA_KT_DESC = "Landroidx/compose/runtime/internal/ComposableLambdaKt;"
    private val hrSuffixRegex = Regex("\\\$hr\\d+")
    private val composeSourceInfoMethods = setOf(
        "sourceInformation",
        "sourceInformationMarkerStart",
        "traceEventStart"
    )
    private val composeGroupKeyMethods = setOf(
        "startRestartGroup",
        "startReplaceGroup",
        "startReplaceableGroup",
        "startMovableGroup",
        "rememberComposableLambda",
        "composableLambda",
        "composableLambdaInstance"
    )

    data class SyntheticProfile(
        val binaryName: String,
        val descriptor: String,
        val ownerBinaryName: String,
        val shapeSignature: String,
        val contentHash: String
    )

    data class BatchRewriteResult(
        val rewrittenDexByRawClass: Map<String, ByteArray>,
        val finalClassNameByRawClass: Map<String, String>,
        val synthesizedRawClasses: Set<String>,
        val addedSyntheticRawClasses: Set<String>,
        val redefinedSyntheticRawClasses: Set<String>,
        val droppedSyntheticRawClasses: Set<String>,
        val syntheticCountByOwner: Map<String, Int>,
        val updatedProfilesByOwner: Map<String, List<SyntheticProfile>>
    )

    private data class PatchSyntheticItem(
        val rawClass: String,
        val profile: SyntheticProfile
    )

    fun extractSyntheticProfilesFromDex(
        dexBytes: ByteArray,
        ownerFilter: String? = null
    ): List<SyntheticProfile> {
        val dexFile = parseDexOrNull(dexBytes) ?: return emptyList()
        val profiles = mutableListOf<SyntheticProfile>()
        for (classDef in dexFile.classes) {
            if (!isSynthesizedClass(classDef)) continue
            val desc = classDef.type
            if (!desc.startsWith("L") || !desc.endsWith(";")) continue
            val binaryName = descriptorToBinaryName(desc)
            val owner = extractSyntheticOwner(binaryName)
            if (ownerFilter != null && owner != ownerFilter) continue
            profiles.add(buildSyntheticProfile(classDef, binaryName, owner))
        }
        return profiles
    }

    fun rewriteBatch(
        dexBytesByRawClass: Map<String, ByteArray>,
        generation: Int,
        runningSyntheticsProvider: (ownerBinaryName: String) -> List<SyntheticProfile> = { emptyList() },
        logger: HotReloadVerboseLogger? = null
    ): BatchRewriteResult {
        if (dexBytesByRawClass.isEmpty()) {
            return BatchRewriteResult(
                rewrittenDexByRawClass = emptyMap(),
                finalClassNameByRawClass = emptyMap(),
                synthesizedRawClasses = emptySet(),
                addedSyntheticRawClasses = emptySet(),
                redefinedSyntheticRawClasses = emptySet(),
                droppedSyntheticRawClasses = emptySet(),
                syntheticCountByOwner = emptyMap(),
                updatedProfilesByOwner = emptyMap()
            )
        }

        val parsedByRawClass = LinkedHashMap<String, DexBackedDexFile>(dexBytesByRawClass.size)
        val patchSynthsByOwner = LinkedHashMap<String, MutableList<PatchSyntheticItem>>()
        val allSynthRawClasses = LinkedHashSet<String>()
        val synthCountByOwner = LinkedHashMap<String, Int>()
        val mockFallbackRenames = LinkedHashMap<String, String>()
        val suffix = "\$hr$generation"

        for ((rawClass, bytes) in dexBytesByRawClass) {
            val dexFile = parseDexOrNull(bytes)
            if (dexFile != null) {
                parsedByRawClass[rawClass] = dexFile
                for (classDef in dexFile.classes) {
                    if (!isSynthesizedClass(classDef)) continue
                    val oldDesc = classDef.type
                    if (!oldDesc.startsWith("L") || !oldDesc.endsWith(";")) continue
                    val binaryOld = descriptorToBinaryName(oldDesc)
                    val owner = extractSyntheticOwner(binaryOld)
                    val profile = buildSyntheticProfile(classDef, binaryOld, owner)
                    patchSynthsByOwner.getOrPut(owner) { mutableListOf() }.add(PatchSyntheticItem(rawClass, profile))
                    allSynthRawClasses.add(binaryOld)
                    allSynthRawClasses.add(rawClass)
                    synthCountByOwner[owner] = (synthCountByOwner[owner] ?: 0) + 1
                }
            } else if (rawClass.contains(EXTERNAL_SYNTHETIC_TOKEN)) {
                val oldDesc = binaryNameToDescriptor(rawClass)
                val newDesc = oldDesc.dropLast(1) + suffix + ";"
                mockFallbackRenames[oldDesc] = newDesc
                allSynthRawClasses.add(rawClass)
                val owner = extractSyntheticOwner(rawClass)
                synthCountByOwner[owner] = (synthCountByOwner[owner] ?: 0) + 1
            }
        }

        val typeRenameMap = LinkedHashMap<String, String>(mockFallbackRenames)
        val droppedSynthRaw = LinkedHashSet<String>()
        val redefinedSynthRaw = LinkedHashSet<String>()
        val addedSynthRaw = LinkedHashSet<String>()
        val updatedProfilesByOwner = LinkedHashMap<String, List<SyntheticProfile>>()

        if (mockFallbackRenames.isNotEmpty()) {
            addedSynthRaw.addAll(allSynthRawClasses)
        }

        for ((owner, patchItems) in patchSynthsByOwner) {
            val runningList = runningSyntheticsProvider(owner)
            val usedRunningDescs = HashSet<String>()
            val existingDescs = runningList.mapTo(HashSet()) { it.descriptor }
            val updatedForOwner = LinkedHashMap<String, SyntheticProfile>()
            runningList.forEach { updatedForOwner[it.descriptor] = it }

            val unmatchedAfterContent = mutableListOf<PatchSyntheticItem>()
            var droppedCount = 0
            var redefinedCount = 0
            var addedCount = 0

            // Pass 1: Match by exact normalized contentHash -> drop unchanged synthetics!
            for (item in patchItems) {
                val exactMatch = runningList.firstOrNull { rs ->
                    rs.descriptor == item.profile.descriptor &&
                        rs.descriptor !in usedRunningDescs &&
                        rs.contentHash == item.profile.contentHash
                } ?: runningList.firstOrNull { rs ->
                    rs.descriptor !in usedRunningDescs && rs.contentHash == item.profile.contentHash
                }

                if (exactMatch != null) {
                    usedRunningDescs.add(exactMatch.descriptor)
                    if (item.profile.descriptor != exactMatch.descriptor) {
                        typeRenameMap[item.profile.descriptor] = exactMatch.descriptor
                    }
                    droppedSynthRaw.add(item.rawClass)
                    droppedCount++
                } else {
                    unmatchedAfterContent.add(item)
                }
            }

            // Pass 2: Match remaining by identical shapeSignature -> redefine in place under existing name!
            val unmatchedAfterShape = mutableListOf<PatchSyntheticItem>()
            for (item in unmatchedAfterContent) {
                val shapeMatch = runningList.firstOrNull { rs ->
                    rs.descriptor == item.profile.descriptor &&
                        rs.descriptor !in usedRunningDescs &&
                        rs.shapeSignature == item.profile.shapeSignature
                } ?: runningList.firstOrNull { rs ->
                    rs.descriptor !in usedRunningDescs && rs.shapeSignature == item.profile.shapeSignature
                }

                if (shapeMatch != null) {
                    usedRunningDescs.add(shapeMatch.descriptor)
                    if (item.profile.descriptor != shapeMatch.descriptor) {
                        typeRenameMap[item.profile.descriptor] = shapeMatch.descriptor
                    }
                    redefinedSynthRaw.add(item.rawClass)
                    updatedForOwner[shapeMatch.descriptor] = item.profile.copy(
                        binaryName = shapeMatch.binaryName,
                        descriptor = shapeMatch.descriptor
                    )
                    redefinedCount++
                } else {
                    unmatchedAfterShape.add(item)
                }
            }

            // Pass 3: Brand-new or shape-changed synthetics -> rename to fresh $hr<gen> as added classes!
            var uniqueCounter = 0
            for (item in unmatchedAfterShape) {
                var newDesc = item.profile.descriptor.dropLast(1) + suffix + ";"
                while (newDesc in existingDescs || newDesc in typeRenameMap.values) {
                    uniqueCounter++
                    newDesc = item.profile.descriptor.dropLast(1) + "${suffix}_$uniqueCounter;"
                }
                existingDescs.add(newDesc)
                typeRenameMap[item.profile.descriptor] = newDesc
                addedSynthRaw.add(item.rawClass)
                val newBinary = descriptorToBinaryName(newDesc)
                updatedForOwner[newDesc] = item.profile.copy(binaryName = newBinary, descriptor = newDesc)
                addedCount++
            }

            updatedProfilesByOwner[owner] = updatedForOwner.values.toList()
            logger?.log(
                "synthetics for $owner: total=${patchItems.size} kept_running=$droppedCount " +
                    "redefined=$redefinedCount added=$addedCount"
            )
        }

        val finalNameByRaw = LinkedHashMap<String, String>(dexBytesByRawClass.size)
        for (rawClass in dexBytesByRawClass.keys) {
            if (rawClass in droppedSynthRaw) continue
            val oldDesc = binaryNameToDescriptor(rawClass)
            val newDesc = typeRenameMap[oldDesc]
            finalNameByRaw[rawClass] = if (newDesc != null) descriptorToBinaryName(newDesc) else rawClass
        }

        val rewriter = createDexRewriter(typeRenameMap)
        val rewrittenMap = LinkedHashMap<String, ByteArray>(dexBytesByRawClass.size)
        for ((rawClass, rawBytes) in dexBytesByRawClass) {
            if (rawClass in droppedSynthRaw) continue
            val parsed = parsedByRawClass[rawClass]
            if (parsed == null) {
                rewrittenMap[rawClass] = rawBytes
                continue
            }
            if (!dexNeedsRewrite(parsed, typeRenameMap)) {
                rewrittenMap[rawClass] = rawBytes
                continue
            }
            val rewrittenDex = rewriter.dexFileRewriter.rewrite(parsed)
            val store = MemoryDataStore()
            DexPool.writeTo(store, rewrittenDex)
            rewrittenMap[rawClass] = store.data.copyOf(store.size)
        }

        return BatchRewriteResult(
            rewrittenDexByRawClass = rewrittenMap,
            finalClassNameByRawClass = finalNameByRaw,
            synthesizedRawClasses = allSynthRawClasses,
            addedSyntheticRawClasses = addedSynthRaw,
            redefinedSyntheticRawClasses = redefinedSynthRaw,
            droppedSyntheticRawClasses = droppedSynthRaw,
            syntheticCountByOwner = synthCountByOwner,
            updatedProfilesByOwner = updatedProfilesByOwner
        )
    }

    internal fun parseDexOrNull(bytes: ByteArray): DexBackedDexFile? {
        if (bytes.size < MIN_VALID_DEX_SIZE) return null
        if (bytes[0] != 'd'.code.toByte() || bytes[1] != 'e'.code.toByte() || bytes[2] != 'x'.code.toByte()) {
            return null
        }
        return runCatching {
            val api = inferApiFromDexVersion(bytes)
            DexBackedDexFile.fromInputStream(Opcodes.forApi(api), ByteArrayInputStream(bytes))
        }.getOrNull()
    }

    private fun buildSyntheticProfile(
        classDef: ClassDef,
        binaryName: String,
        owner: String
    ): SyntheticProfile {
        val selfType = classDef.type
        val shapeSig = buildShapeSignature(classDef, selfType)
        val contentBuilder = StringBuilder(shapeSig)
        val sortedMethods = classDef.methods.sortedBy { "${it.name}:${it.parameterTypes}:${it.returnType}" }
        for (method in sortedMethods) {
            contentBuilder.append("|M:")
                .append(method.name)
                .append(':')
                .append(normalizeDexMethodBody(method, selfType))
        }
        val hash = sha256(contentBuilder.toString().toByteArray(StandardCharsets.UTF_8))
        return SyntheticProfile(
            binaryName = binaryName,
            descriptor = selfType,
            ownerBinaryName = owner,
            shapeSignature = shapeSig,
            contentHash = hash
        )
    }

    private fun buildShapeSignature(classDef: ClassDef, selfType: String): String {
        val sb = StringBuilder()
        sb.append("F=").append(classDef.accessFlags)
            .append("|S=").append(normalizeTypeForProfile(classDef.superclass.orEmpty(), selfType))
            .append(
                "|I="
            ).append(classDef.interfaces.sorted().joinToString(",") { normalizeTypeForProfile(it, selfType) })
        val fields = classDef.fields
            .map { "${it.accessFlags}:${it.name}:${normalizeTypeForProfile(it.type, selfType)}" }
            .sorted()
        val methods = classDef.methods
            .map { m ->
                val params = m.parameterTypes.joinToString("") { normalizeTypeForProfile(it.toString(), selfType) }
                val ret = normalizeTypeForProfile(m.returnType, selfType)
                "${m.accessFlags}:${m.name}:($params)$ret"
            }
            .sorted()
        sb.append("|FLDS=").append(fields.joinToString(";"))
        sb.append("|MTDS=").append(methods.joinToString(";"))
        return sb.toString()
    }

    private fun normalizeDexMethodBody(method: Method, selfType: String): String {
        val impl = method.implementation ?: return "NO_CODE"
        val insns = impl.instructions.toList()
        val composeIgnoredInsnIndices = findComposeMetaLiteralIndices(insns)
        val sb = StringBuilder()
        for ((idx, insn) in insns.withIndex()) {
            sb.append(insn.opcode.name)
            if (idx in composeIgnoredInsnIndices) {
                sb.append(":COMPOSE_META;")
                continue
            }
            if (insn is ReferenceInstruction) {
                sb.append(':').append(formatDexReference(insn.reference, selfType))
            }
            if (insn is DualReferenceInstruction) {
                sb.append(',').append(formatDexReference(insn.reference2, selfType))
            }
            if (insn is NarrowLiteralInstruction) {
                sb.append('#').append(insn.narrowLiteral)
            } else if (insn is WideLiteralInstruction) {
                sb.append('#').append(insn.wideLiteral)
            }
            if (insn is OffsetInstruction) {
                sb.append('@').append(insn.codeOffset)
            }
            sb.append(';')
        }
        val tries = impl.tryBlocks.joinToString(",") { tb ->
            val handlers = tb.exceptionHandlers.joinToString("|") { h ->
                "${normalizeTypeForProfile(h.exceptionType.orEmpty(), selfType)}@${h.handlerCodeAddress}"
            }
            "${tb.startCodeAddress}+${tb.codeUnitCount}[$handlers]"
        }
        if (tries.isNotEmpty()) {
            sb.append("|T:").append(tries)
        }
        return sb.toString()
    }

    private fun findComposeMetaLiteralIndices(insns: List<Instruction>): Set<Int> {
        val ignored = HashSet<Int>()
        for ((idx, insn) in insns.withIndex()) {
            if (insn !is ReferenceInstruction) continue
            val mRef = insn.reference as? MethodReference ?: continue
            val isSourceInfo = mRef.definingClass == COMPOSER_KT_DESC && mRef.name in composeSourceInfoMethods
            val isGroupKeyCall = (
                mRef.definingClass == COMPOSER_DESC ||
                    mRef.definingClass == COMPOSABLE_LAMBDA_KT_DESC
                ) && mRef.name in composeGroupKeyMethods
            if (!isSourceInfo && !isGroupKeyCall) continue

            val lookbackStart = maxOf(0, idx - 6)
            for (back in (idx - 1) downTo lookbackStart) {
                val prev = insns[back]
                if (isSourceInfo) {
                    if (prev is ReferenceInstruction && prev.reference is StringReference) {
                        ignored.add(back)
                    } else if (prev is NarrowLiteralInstruction && prev.opcode.name.startsWith("CONST")) {
                        ignored.add(back)
                    }
                } else if (isGroupKeyCall) {
                    if (prev is NarrowLiteralInstruction && prev.opcode.name.startsWith("CONST")) {
                        ignored.add(back)
                        break
                    }
                }
            }
        }
        return ignored
    }

    private fun formatDexReference(ref: Reference, selfType: String): String = when (ref) {
        is TypeReference -> normalizeTypeForProfile(ref.type, selfType)
        is FieldReference -> {
            val owner = normalizeTypeForProfile(ref.definingClass, selfType)
            val type = normalizeTypeForProfile(ref.type, selfType)
            "$owner->${ref.name}:$type"
        }
        is MethodReference -> {
            val owner = normalizeTypeForProfile(ref.definingClass, selfType)
            val params = ref.parameterTypes.joinToString("") { normalizeTypeForProfile(it.toString(), selfType) }
            val ret = normalizeTypeForProfile(ref.returnType, selfType)
            "$owner->${ref.name}($params)$ret"
        }
        is StringReference -> "STR:${ref.string}"
        else -> ref.toString()
    }

    private fun normalizeTypeForProfile(typeDesc: String, selfType: String): String {
        if (typeDesc == selfType) return "LSELF;"
        val stripped = if (typeDesc.contains("\$hr")) hrSuffixRegex.replace(typeDesc, "") else typeDesc
        val strippedSelf = if (selfType.contains("\$hr")) hrSuffixRegex.replace(selfType, "") else selfType
        return if (stripped == strippedSelf) "LSELF;" else stripped
    }

    private fun inferApiFromDexVersion(bytes: ByteArray): Int {
        if (bytes.size < 8) return 35
        val verStr = String(bytes, 4, 3, Charsets.US_ASCII)
        return when (verStr) {
            "035" -> 23
            "037" -> 24
            "038" -> 26
            "039" -> 28
            "040" -> 30
            "041" -> 35
            else -> 35
        }
    }

    private fun isSynthesizedClass(classDef: ClassDef): Boolean {
        if (classDef.annotations.any { it.type.startsWith(R8_SYNTHESIZED_PREFIX) }) {
            return true
        }
        return classDef.type.contains(EXTERNAL_SYNTHETIC_TOKEN)
    }

    private fun dexNeedsRewrite(
        dexFile: DexBackedDexFile,
        renameMap: Map<String, String>
    ): Boolean {
        val hasSynthAnn = dexFile.classes.any { cls ->
            cls.annotations.any { it.type.startsWith(R8_SYNTHESIZED_PREFIX) }
        }
        if (hasSynthAnn) return true
        if (renameMap.isEmpty()) return false
        for (i in 0 until dexFile.typeSection.size) {
            val typeDesc = dexFile.typeSection[i]
            if (rewriteDescriptor(typeDesc, renameMap) != typeDesc) return true
        }
        return false
    }

    private fun createDexRewriter(renameMap: Map<String, String>): DexRewriter {
        return DexRewriter(
            object : RewriterModule() {
                override fun getTypeRewriter(rewriters: Rewriters): Rewriter<String> {
                    return object : TypeRewriter() {
                        override fun rewrite(value: String): String = rewriteDescriptor(value, renameMap)
                    }
                }

                override fun getClassDefRewriter(rewriters: Rewriters): Rewriter<ClassDef> {
                    return object : ClassDefRewriter(rewriters) {
                        override fun rewrite(classDef: ClassDef): ClassDef {
                            return object : RewrittenClassDef(classDef) {
                                override fun getAnnotations(): Set<Annotation> {
                                    return super.getAnnotations()
                                        .filterNot { it.type.startsWith(R8_SYNTHESIZED_PREFIX) }
                                        .toSet()
                                }
                            }
                        }
                    }
                }
            }
        )
    }

    private fun rewriteDescriptor(desc: String, renameMap: Map<String, String>): String {
        renameMap[desc]?.let { return it }
        if (desc.startsWith("[")) {
            var dims = 0
            while (dims < desc.length && desc[dims] == '[') dims++
            val elem = desc.substring(dims)
            val mapped = renameMap[elem]
            if (mapped != null) {
                return desc.substring(0, dims) + mapped
            }
        }
        return desc
    }

    internal fun extractSyntheticOwner(binaryName: String): String {
        val clean = if (binaryName.contains("\$hr")) hrSuffixRegex.replace(binaryName, "") else binaryName
        val extIdx = clean.indexOf(EXTERNAL_SYNTHETIC_TOKEN)
        if (extIdx > 0) return clean.substring(0, extIdx)
        val dollarIdx = clean.lastIndexOf('$')
        return if (dollarIdx > 0) clean.substring(0, dollarIdx) else clean
    }

    private fun binaryNameToDescriptor(binaryName: String): String =
        "L${binaryName.replace('.', '/')};"

    private fun descriptorToBinaryName(descriptor: String): String =
        descriptor.removePrefix("L").removeSuffix(";").replace('/', '.')

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(Locale.US, it) }
}
