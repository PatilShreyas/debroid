package dev.shreyaspatil.debroid.hotreload

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.AnnotationVisibility
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.immutable.ImmutableAnnotation
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File

class HotReloadPrecisionTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `classifyExecutableChange detects group-keys-only and restoreRunningComposeGroupKeys writes old keys`() {
        val v1 = buildComposableClass(groupKey = 111_222_333, literalTag = "Hello")
        val v2GroupKeyShifted = buildComposableClass(groupKey = 444_555_666, literalTag = "Hello")
        val v3LiteralAndKeyChanged = buildComposableClass(groupKey = 777_888_999, literalTag = "World")

        assertEquals(
            ClassBytecodeAnalyzer.ExecutableChangeKind.GROUP_KEYS_ONLY,
            ClassBytecodeAnalyzer.classifyExecutableChange(v1, v2GroupKeyShifted)
        )
        assertFalse(ClassBytecodeAnalyzer.hasExecutableBytecodeChange(v1, v2GroupKeyShifted))

        assertEquals(
            ClassBytecodeAnalyzer.ExecutableChangeKind.CHANGED,
            ClassBytecodeAnalyzer.classifyExecutableChange(v1, v3LiteralAndKeyChanged)
        )

        val restored = ClassBytecodeAnalyzer.restoreRunningComposeGroupKeys(v1, v3LiteralAndKeyChanged)
        // Restoring v1's group key into v3 makes its restart group key match v1 while keeping "World"
        val rememberDiff = ClassBytecodeAnalyzer.analyzeComposeRememberChanges(v1, restored)
        assertTrue(111_222_333 in rememberDiff.changedScopeKeys)
        assertFalse(777_888_999 in rememberDiff.changedScopeKeys)
    }

    @Test
    fun `DexSyntheticRewriter drops unchanged synthetics redefines same-shape and only adds brand new ones`() {
        val owner = "com.example.ListScreenKt"
        val runSynth0 = buildSynthClassDex(
            typeDesc = "Lcom/example/ListScreenKt\$\$ExternalSyntheticLambda0;",
            returnConst = 1,
            extraField = false
        )
        val runSynth1 = buildSynthClassDex(
            typeDesc = "Lcom/example/ListScreenKt\$\$ExternalSyntheticLambda1;",
            returnConst = 2,
            extraField = false
        )
        val runningProfiles = DexSyntheticRewriter.extractSyntheticProfilesFromDex(runSynth0, owner) +
            DexSyntheticRewriter.extractSyntheticProfilesFromDex(runSynth1, owner)

        // New patch:
        // - Lambda0 changed body (const 2 -> const 9), same shape -> should REDEFINE Lambda1 in place!
        // - Lambda1 has identical body to old Lambda0 (const 1) despite shifted number -> should DROP & remap to Lambda0!
        // - Lambda2 is brand-new with a captured field -> should be ADDED as Lambda2$hr5!
        val patchSynth0Changed = buildSynthClassDex(
            typeDesc = "Lcom/example/ListScreenKt\$\$ExternalSyntheticLambda0;",
            returnConst = 5,
            extraField = false
        )
        val patchSynth1UnchangedShifted = buildSynthClassDex(
            typeDesc = "Lcom/example/ListScreenKt\$\$ExternalSyntheticLambda1;",
            returnConst = 1,
            extraField = false
        )
        val patchSynth2BrandNew = buildSynthClassDex(
            typeDesc = "Lcom/example/ListScreenKt\$\$ExternalSyntheticLambda2;",
            returnConst = 3,
            extraField = true
        )
        val hostDex = buildHostReferencingSynthDex(
            hostDesc = "Lcom/example/ListScreenKt;",
            fieldTypeDesc = "Lcom/example/ListScreenKt\$\$ExternalSyntheticLambda1;"
        )

        val res = DexSyntheticRewriter.rewriteBatch(
            dexBytesByRawClass = mapOf(
                owner to hostDex,
                "$owner\$\$ExternalSyntheticLambda0" to patchSynth0Changed,
                "$owner\$\$ExternalSyntheticLambda1" to patchSynth1UnchangedShifted,
                "$owner\$\$ExternalSyntheticLambda2" to patchSynth2BrandNew
            ),
            generation = 5,
            runningSyntheticsProvider = { if (it == owner) runningProfiles else emptyList() }
        )

        // Lambda1 matched running Lambda0 by contentHash -> DROPPED!
        assertEquals(setOf("$owner\$\$ExternalSyntheticLambda1"), res.droppedSyntheticRawClasses)
        assertFalse("$owner\$\$ExternalSyntheticLambda1" in res.rewrittenDexByRawClass)

        // Host reference to Lambda1 was rewritten to running Lambda0!
        val rewrittenHost = DexSyntheticRewriter.parseDexOrNull(res.rewrittenDexByRawClass[owner]!!)!!
        assertEquals(
            "Lcom/example/ListScreenKt\$\$ExternalSyntheticLambda0;",
            rewrittenHost.classes.single().staticFields.single().type
        )

        // Lambda0 matched unclaimed running Lambda1 by shapeSignature -> REDEFINED under Lambda1!
        assertEquals(setOf("$owner\$\$ExternalSyntheticLambda0"), res.redefinedSyntheticRawClasses)
        assertEquals(
            "$owner\$\$ExternalSyntheticLambda1",
            res.finalClassNameByRawClass["$owner\$\$ExternalSyntheticLambda0"]
        )

        // Only Lambda2 was brand new -> ADDED with $hr5!
        assertEquals(setOf("$owner\$\$ExternalSyntheticLambda2"), res.addedSyntheticRawClasses)
        assertEquals(
            "$owner\$\$ExternalSyntheticLambda2\$hr5",
            res.finalClassNameByRawClass["$owner\$\$ExternalSyntheticLambda2"]
        )
    }

    @Test
    fun `prepareStaticFieldUpdates skips clinit rerun for unchanged ComposableSingletons lambda segments`() {
        val v1 = buildComposableSingletonsClass(lambda1Target = "com/example/LambdaA", extraLambda2 = false)
        val v2RenamedTarget = buildComposableSingletonsClass(
            lambda1Target = "com/example/LambdaA\$hr3",
            extraLambda2 = false
        )
        val v3AddedLambda2 = buildComposableSingletonsClass(
            lambda1Target = "com/example/LambdaA",
            extraLambda2 = true
        )

        // Unchanged lambda-1 (even with $hr3 rename suffix) -> reinitClinit MUST be false!
        val unchanged = ClassBytecodeAnalyzer.prepareStaticFieldUpdates(v1, v2RenamedTarget)
        assertFalse(unchanged.reinitClinit)

        // Added lambda-2 -> reinitClinit MUST be true!
        val added = ClassBytecodeAnalyzer.prepareStaticFieldUpdates(v1, v3AddedLambda2)
        assertTrue(added.reinitClinit)
    }

    @Test
    fun `parseCrashLogForPid omits framework-only location instead of printing ComposableLambda`() {
        val session = HotReloadSession(
            config = HotReloadConfig(appId = "com.example.app", projectDir = tempDir, once = true),
            adbManager = mockk(relaxed = true),
            layout = GradleProjectLayout(tempDir, emptyList()),
            tracker = mockk(relaxed = true),
            compiler = mockk(relaxed = true),
            agentInstaller = mockk(relaxed = true)
        )

        val frameworkOnlyLogcat = """
            12-08 16:00:00.100 9999 9999 E ComposeInternal: Error was captured in composition
            12-08 16:00:00.100 9999 9999 E ComposeInternal: java.lang.IllegalStateException: Boom
            12-08 16:00:00.100 9999 9999 E ComposeInternal: 	at androidx.compose.runtime.internal.ComposableLambdaImpl.invoke(ComposableLambda.kt:130)
            12-08 16:00:00.100 9999 9999 E ComposeInternal: 	at androidx.compose.runtime.ComposerImpl.recomposeToGroupEnd(Composer.kt:3200)
        """.trimIndent()

        val parsed = session.parseCrashLogForPid(frameworkOnlyLogcat, pid = 9999, changedFileNames = setOf("Screen.kt"))
        assertEquals("IllegalStateException: Boom", parsed)
    }

    private fun buildSynthClassDex(
        typeDesc: String,
        returnConst: Int,
        extraField: Boolean
    ): ByteArray {
        val synthAnn = ImmutableAnnotation(
            AnnotationVisibility.BUILD,
            "Lcom/android/tools/r8/annotations/SynthesizedClassV2;",
            emptySet()
        )
        val fields = if (extraField) {
            listOf(
                ImmutableField(
                    typeDesc,
                    "f\$0",
                    "Ljava/lang/String;",
                    AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
                    null,
                    emptySet(),
                    null
                )
            )
        } else {
            emptyList()
        }
        val method = ImmutableMethod(
            typeDesc,
            "invoke",
            emptyList(),
            "I",
            AccessFlags.PUBLIC.value,
            emptySet(),
            null,
            ImmutableMethodImplementation(
                1,
                listOf(
                    ImmutableInstruction11n(Opcode.CONST_4, 0, returnConst),
                    ImmutableInstruction11x(Opcode.RETURN, 0)
                ),
                emptyList(),
                emptyList()
            )
        )
        val cls = ImmutableClassDef(
            typeDesc,
            AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
            "Ljava/lang/Object;",
            emptyList(),
            null,
            setOf(synthAnn),
            fields,
            listOf(method)
        )
        val dex = ImmutableDexFile(Opcodes.forApi(28), listOf(cls))
        val store = MemoryDataStore()
        DexPool.writeTo(store, dex)
        return store.data.copyOf(store.size)
    }

    private fun buildHostReferencingSynthDex(hostDesc: String, fieldTypeDesc: String): ByteArray {
        val field = ImmutableField(
            hostDesc,
            "ref",
            fieldTypeDesc,
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            null,
            emptySet(),
            null
        )
        val initMethod = ImmutableMethod(
            hostDesc,
            "<init>",
            emptyList(),
            "V",
            AccessFlags.PUBLIC.value or AccessFlags.CONSTRUCTOR.value,
            emptySet(),
            null,
            ImmutableMethodImplementation(
                1,
                listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                emptyList(),
                emptyList()
            )
        )
        val cls = ImmutableClassDef(
            hostDesc,
            AccessFlags.PUBLIC.value,
            "Ljava/lang/Object;",
            emptyList(),
            null,
            emptySet(),
            listOf(field),
            listOf(initMethod)
        )
        val dex = ImmutableDexFile(Opcodes.forApi(28), listOf(cls))
        val store = MemoryDataStore()
        DexPool.writeTo(store, dex)
        return store.data.copyOf(store.size)
    }

    private fun buildComposableClass(groupKey: Int, literalTag: String): ByteArray {
        val out = ByteArrayOutputStream()
        fun u2(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        fun u4(v: Int) {
            out.write((v ushr 24) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        val utf8s = listOf(
            "com/example/GreetingKt", // 1
            "java/lang/Object", // 2
            "androidx/compose/runtime/Composer", // 3
            "Code", // 4
            "Greeting", // 5
            "(Landroidx/compose/runtime/Composer;I)V", // 6
            "startRestartGroup", // 7
            "(I)Landroidx/compose/runtime/Composer;", // 8
            literalTag // 9
        )
        // 10: Class(1)
        // 11: Class(2)
        // 12: Class(3)
        // 13: NameAndType(7,8)
        // 14: InterfaceMethodref(12,13)
        // 15: Integer(groupKey)
        // 16: String(9)
        u4(0xCAFEBABE.toInt())
        u2(0)
        u2(52)
        u2(17)
        for (s in utf8s) {
            val b = s.toByteArray(Charsets.UTF_8)
            out.write(1)
            u2(b.size)
            out.write(b)
        }
        out.write(7)
        u2(1)
        out.write(7)
        u2(2)
        out.write(7)
        u2(3)
        out.write(12)
        u2(7)
        u2(8)
        out.write(11)
        u2(12)
        u2(13)
        out.write(3)
        u4(groupKey)
        out.write(8)
        u2(9)

        u2(0x0021)
        u2(10)
        u2(11)
        u2(0)
        u2(0)
        u2(1)
        u2(0x0009)
        u2(5)
        u2(6)
        u2(1)
        val code = byteArrayOf(
            0x2A, // aload_0
            0x12, 15, // ldc groupKey
            0xB9.toByte(), 0x00, 14, 0x02, 0x00, // invokeinterface startRestartGroup
            0x57, // pop
            0x12, 16, // ldc literalTag
            0x57, // pop
            0xB1.toByte() // return
        )
        u2(4)
        u4(12 + code.size)
        u2(3)
        u2(2)
        u4(code.size)
        out.write(code)
        u2(0)
        u2(0)
        u2(0)
        return out.toByteArray()
    }

    private fun buildComposableSingletonsClass(lambda1Target: String, extraLambda2: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        fun u2(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        fun u4(v: Int) {
            out.write((v ushr 24) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        val utf8s = listOf(
            "com/example/ComposableSingletons\$ScreenKt", // 1
            "java/lang/Object", // 2
            lambda1Target, // 3
            "Code", // 4
            "<clinit>", // 5
            "()V", // 6
            "lambda-1", // 7
            "Ljava/lang/Object;", // 8
            "lambda-2", // 9
            "INSTANCE", // 10
            "L$lambda1Target;" // 11
        )
        // 12: Class(1) this
        // 13: Class(2) Object
        // 14: Class(3) lambda1Target
        // 15: NameAndType(7, 8) lambda-1:Object
        // 16: Fieldref(12, 15) this.lambda-1
        // 17: NameAndType(9, 8) lambda-2:Object
        // 18: Fieldref(12, 17) this.lambda-2
        // 19: NameAndType(10, 11) INSTANCE:Llambda1Target;
        // 20: Fieldref(14, 19) lambda1Target.INSTANCE
        u4(0xCAFEBABE.toInt())
        u2(0)
        u2(52)
        u2(21)
        for (s in utf8s) {
            val b = s.toByteArray(Charsets.UTF_8)
            out.write(1)
            u2(b.size)
            out.write(b)
        }
        out.write(7)
        u2(1)
        out.write(7)
        u2(2)
        out.write(7)
        u2(3)
        out.write(12)
        u2(7)
        u2(8)
        out.write(9)
        u2(12)
        u2(15)
        out.write(12)
        u2(9)
        u2(8)
        out.write(9)
        u2(12)
        u2(17)
        out.write(12)
        u2(10)
        u2(11)
        out.write(9)
        u2(14)
        u2(19)

        u2(0x0021)
        u2(12)
        u2(13)
        u2(0)
        u2(if (extraLambda2) 2 else 1) // fields
        u2(0x0009)
        u2(7)
        u2(8)
        u2(0)
        if (extraLambda2) {
            u2(0x0009)
            u2(9)
            u2(8)
            u2(0)
        }

        u2(1) // 1 method: <clinit>
        u2(0x0008)
        u2(5)
        u2(6)
        u2(1)
        val clinitCode = if (extraLambda2) {
            byteArrayOf(
                0xB2.toByte(), 0x00, 20, // getstatic lambda1Target.INSTANCE
                0xB3.toByte(), 0x00, 16, // putstatic lambda-1
                0x01, // aconst_null
                0xB3.toByte(), 0x00, 18, // putstatic lambda-2
                0xB1.toByte()
            )
        } else {
            byteArrayOf(
                0xB2.toByte(),
                0x00,
                20, // getstatic lambda1Target.INSTANCE
                0xB3.toByte(),
                0x00,
                16, // putstatic lambda-1
                0xB1.toByte()
            )
        }
        u2(4)
        u4(12 + clinitCode.size)
        u2(2)
        u2(1)
        u4(clinitCode.size)
        out.write(clinitCode)
        u2(0)
        u2(0)
        u2(0)
        return out.toByteArray()
    }
}
