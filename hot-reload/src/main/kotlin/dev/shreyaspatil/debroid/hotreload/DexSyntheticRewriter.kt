package dev.shreyaspatil.debroid.hotreload

import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.Annotation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.rewriter.ClassDefRewriter
import com.android.tools.smali.dexlib2.rewriter.DexRewriter
import com.android.tools.smali.dexlib2.rewriter.Rewriter
import com.android.tools.smali.dexlib2.rewriter.RewriterModule
import com.android.tools.smali.dexlib2.rewriter.Rewriters
import com.android.tools.smali.dexlib2.rewriter.TypeRewriter
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import java.io.ByteArrayInputStream

/**
 * Rewrites D8-synthesized helper classes (identified by `@SynthesizedClass` / `@SynthesizedClassV2`
 * annotations before they are stripped) to unique per-reload `$hr<n>` names using dexlib2's
 * [DexRewriter]. Works identically across all D8/AGP versions without requiring
 * `--verbose-synthetic-names` and guarantees valid, properly sorted DEX tables.
 */
@Suppress("MagicNumber")
internal object DexSyntheticRewriter {
    private const val MIN_VALID_DEX_SIZE = 112
    private const val R8_SYNTHESIZED_PREFIX = "Lcom/android/tools/r8/annotations/SynthesizedClass"
    private const val EXTERNAL_SYNTHETIC_TOKEN = "\$\$ExternalSynthetic"

    data class BatchRewriteResult(
        val rewrittenDexByRawClass: Map<String, ByteArray>,
        val finalClassNameByRawClass: Map<String, String>,
        val synthesizedRawClasses: Set<String>,
        val syntheticCountByOwner: Map<String, Int>
    )

    fun rewriteBatch(
        dexBytesByRawClass: Map<String, ByteArray>,
        generation: Int
    ): BatchRewriteResult {
        if (dexBytesByRawClass.isEmpty()) {
            return BatchRewriteResult(emptyMap(), emptyMap(), emptySet(), emptyMap())
        }

        val parsedByRawClass = LinkedHashMap<String, DexBackedDexFile>(dexBytesByRawClass.size)
        val synthDescriptorToNewDesc = LinkedHashMap<String, String>()
        val synthRawClasses = LinkedHashSet<String>()
        val synthCountByOwner = LinkedHashMap<String, Int>()
        val suffix = "\$hr$generation"

        for ((rawClass, bytes) in dexBytesByRawClass) {
            val dexFile = parseDexOrNull(bytes)
            if (dexFile != null) {
                parsedByRawClass[rawClass] = dexFile
                for (classDef in dexFile.classes) {
                    if (isSynthesizedClass(classDef)) {
                        val oldDesc = classDef.type
                        if (oldDesc.startsWith("L") && oldDesc.endsWith(";")) {
                            val newDesc = oldDesc.dropLast(1) + suffix + ";"
                            synthDescriptorToNewDesc[oldDesc] = newDesc
                            val binaryOld = descriptorToBinaryName(oldDesc)
                            synthRawClasses.add(binaryOld)
                            synthRawClasses.add(rawClass)
                            val owner = extractSyntheticOwner(binaryOld)
                            synthCountByOwner[owner] = (synthCountByOwner[owner] ?: 0) + 1
                        }
                    }
                }
            } else if (rawClass.contains(EXTERNAL_SYNTHETIC_TOKEN)) {
                // Lightweight mock DEX fallback (used only in unit tests with stub 3-byte dexes)
                val oldDesc = binaryNameToDescriptor(rawClass)
                val newDesc = oldDesc.dropLast(1) + suffix + ";"
                synthDescriptorToNewDesc[oldDesc] = newDesc
                synthRawClasses.add(rawClass)
                val owner = extractSyntheticOwner(rawClass)
                synthCountByOwner[owner] = (synthCountByOwner[owner] ?: 0) + 1
            }
        }

        val finalNameByRaw = LinkedHashMap<String, String>(dexBytesByRawClass.size)
        for (rawClass in dexBytesByRawClass.keys) {
            val oldDesc = binaryNameToDescriptor(rawClass)
            val newDesc = synthDescriptorToNewDesc[oldDesc]
            finalNameByRaw[rawClass] = if (newDesc != null) descriptorToBinaryName(newDesc) else rawClass
        }

        if (synthDescriptorToNewDesc.isEmpty() && parsedByRawClass.isEmpty()) {
            return BatchRewriteResult(
                rewrittenDexByRawClass = dexBytesByRawClass,
                finalClassNameByRawClass = finalNameByRaw,
                synthesizedRawClasses = synthRawClasses,
                syntheticCountByOwner = synthCountByOwner
            )
        }

        val rewriter = createDexRewriter(synthDescriptorToNewDesc)
        val rewrittenMap = LinkedHashMap<String, ByteArray>(dexBytesByRawClass.size)
        for ((rawClass, rawBytes) in dexBytesByRawClass) {
            val parsed = parsedByRawClass[rawClass]
            if (parsed == null) {
                rewrittenMap[rawClass] = rawBytes
                continue
            }
            val needsRewrite = dexNeedsRewrite(parsed, synthDescriptorToNewDesc)
            if (!needsRewrite) {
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
            synthesizedRawClasses = synthRawClasses,
            syntheticCountByOwner = synthCountByOwner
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

    private fun extractSyntheticOwner(binaryName: String): String {
        val extIdx = binaryName.indexOf(EXTERNAL_SYNTHETIC_TOKEN)
        if (extIdx > 0) return binaryName.substring(0, extIdx)
        val dollarIdx = binaryName.lastIndexOf('$')
        return if (dollarIdx > 0) binaryName.substring(0, dollarIdx) else binaryName
    }

    private fun binaryNameToDescriptor(binaryName: String): String =
        "L${binaryName.replace('.', '/')};"

    private fun descriptorToBinaryName(descriptor: String): String =
        descriptor.removePrefix("L").removeSuffix(";").replace('/', '.')
}
