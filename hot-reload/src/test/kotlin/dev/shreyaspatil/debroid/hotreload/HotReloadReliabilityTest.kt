package dev.shreyaspatil.debroid.hotreload

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.AnnotationVisibility
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.immutable.ImmutableAnnotation
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import dev.shreyaspatil.debroid.adb.CommandRunner
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HotReloadReliabilityTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `DexSyntheticRewriter renames SynthesizedClassV2 classes updates references and strips annotation`() {
        val synthType = "Lcom/example/ScreenKt\$\$ExternalSyntheticLambda0;"
        val hostType = "Lcom/example/ScreenKt;"
        val synthAnn = ImmutableAnnotation(
            AnnotationVisibility.BUILD,
            "Lcom/android/tools/r8/annotations/SynthesizedClassV2;",
            emptySet()
        )
        val synthClass = ImmutableClassDef(
            synthType,
            AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
            "Ljava/lang/Object;",
            emptyList(),
            null,
            setOf(synthAnn),
            emptyList(),
            emptyList()
        )
        val hostField = ImmutableField(
            hostType,
            "cachedLambda",
            synthType,
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            null,
            emptySet(),
            null
        )
        val hostClass = ImmutableClassDef(
            hostType,
            AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
            "Ljava/lang/Object;",
            emptyList(),
            null,
            emptySet(),
            listOf(hostField),
            emptyList()
        )

        fun toDexBytes(cls: ImmutableClassDef): ByteArray {
            val dex = ImmutableDexFile(Opcodes.forApi(28), listOf(cls))
            val store = MemoryDataStore()
            DexPool.writeTo(store, dex)
            return store.data.copyOf(store.size)
        }

        val result = DexSyntheticRewriter.rewriteBatch(
            dexBytesByRawClass = mapOf(
                "com.example.ScreenKt" to toDexBytes(hostClass),
                "com.example.ScreenKt\$\$ExternalSyntheticLambda0" to toDexBytes(synthClass)
            ),
            generation = 7
        )

        val expectedNewName = "com.example.ScreenKt\$\$ExternalSyntheticLambda0\$hr7"
        val expectedNewDesc = "Lcom/example/ScreenKt\$\$ExternalSyntheticLambda0\$hr7;"
        assertEquals(
            expectedNewName,
            result.finalClassNameByRawClass["com.example.ScreenKt\$\$ExternalSyntheticLambda0"]
        )
        assertEquals("com.example.ScreenKt", result.finalClassNameByRawClass["com.example.ScreenKt"])
        assertEquals(mapOf("com.example.ScreenKt" to 1), result.syntheticCountByOwner)

        val rewrittenSynthDex = DexSyntheticRewriter.parseDexOrNull(
            result.rewrittenDexByRawClass["com.example.ScreenKt\$\$ExternalSyntheticLambda0"]!!
        )
        assertNotNull(rewrittenSynthDex)
        val rewrittenSynthCls = rewrittenSynthDex!!.classes.single()
        assertEquals(expectedNewDesc, rewrittenSynthCls.type)
        assertTrue(rewrittenSynthCls.annotations.isEmpty())

        val rewrittenHostDex = DexSyntheticRewriter.parseDexOrNull(
            result.rewrittenDexByRawClass["com.example.ScreenKt"]!!
        )
        assertNotNull(rewrittenHostDex)
        val rewrittenField = rewrittenHostDex!!.classes.single().staticFields.single()
        assertEquals(expectedNewDesc, rewrittenField.type)
    }

    @Test
    fun `AppD8Resolver reads r8-version properties before Version class`() {
        val jar = File(tempDir, "builder-8.13.2.jar")
        ZipOutputStream(jar.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("r8-version.properties"))
            zos.write("version.version=8.13.19 (build abc)\n".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        assertEquals("8.13.19", AppD8Resolver.readR8VersionFromJar(jar))
    }

    @Test
    fun `D8 failure returns ToolError DEX_FAILED with full multi-line message joined on one line`() {
        val root = File(tempDir, "d8-fail").apply { mkdirs() }
        val appDir = File(root, "app").apply { mkdirs() }
        val clsDir = File(appDir, "build/tmp/kotlin-classes/debug/com/example").apply { mkdirs() }
        val clsFile = File(clsDir, "ScreenKt.class").apply {
            writeBytes(buildMinimalClass("com/example/ScreenKt", 1))
        }
        val srcFile = File(appDir, "src/main/kotlin/com/example/Screen.kt").apply {
            parentFile.mkdirs()
            writeText("fun Screen() = 1")
        }
        val appMod = GradleModule(":app", appDir, ModuleType.ANDROID_APP)

        val d8SeenFlags = mutableListOf<List<String>>()
        val runner = object : CommandRunner {
            override fun runCommand(command: List<String>, timeoutSeconds: Long): Result<String> {
                return if (command.first() == "/mock/d8") {
                    d8SeenFlags.add(command)
                    Result.failure(RuntimeException("Error in :\nUnsupported dex input format"))
                } else {
                    clsFile.writeBytes(buildMinimalClass("com/example/ScreenKt", 2))
                    clsFile.setLastModified(clsFile.lastModified() + 5_000L)
                    Result.success("BUILD SUCCESSFUL")
                }
            }
        }

        val compiler = IncrementalDexCompiler(
            projectRoot = root,
            variant = "debug",
            commandRunner = runner,
            d8PathProvider = { "/mock/d8" }
        )
        compiler.snapshotModuleClasses(listOf(appMod))
        val outcome = compiler.compileAndDex(mapOf(appMod to listOf(srcFile)), File(tempDir, "stage"))

        assertTrue(outcome is CompilationOutcome.ToolError)
        val err = outcome as CompilationOutcome.ToolError
        assertEquals("DEX_FAILED", err.code)
        assertTrue(err.message.contains("Error in : | Unsupported dex input format"))
        assertFalse(err.message.contains('\n'))
        assertTrue("--verbose-synthetic-names" !in d8SeenFlags.single())
        assertTrue("--debug" in d8SeenFlags.single())
    }

    @Test
    fun `DevicePatchStore isolates per device and app survives build mtimes and clears when lastUpdateTime changes`() {
        val registry = File(tempDir, "hr-registry")
        val emuA = DevicePatchStore("emulator-5554", "com.example.app", registry)
        val emuB = DevicePatchStore("emulator-5556", "com.example.app", registry)

        val patchClassBytes = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(), 42)
        val patchDexBytes = byteArrayOf(0x64, 0x65, 0x78, 0x0A, 99)

        emuA.syncWithInstalledApp("2026-12-08 10:00:00")
        emuA.saveAppliedPatches(
            entries = listOf(
                DevicePatchStore.AppliedPatchEntry(
                    modulePath = ":app",
                    className = "com.example.MainKt",
                    classBytes = patchClassBytes,
                    dexBytes = patchDexBytes,
                    syntheticCount = 3
                )
            ),
            currentInstallTime = "2026-12-08 10:00:00"
        )

        // Same install time (even after unrelated assembleDebug) keeps patches on emuA; emuB stays isolated
        assertFalse(emuA.syncWithInstalledApp("2026-12-08 10:00:00"))
        val loadedA = emuA.loadModulePatches(":app")
        assertArrayEquals(patchClassBytes, loadedA.classBytesByName["com.example.MainKt"])
        assertArrayEquals(patchDexBytes, loadedA.dexBytesByName["com.example.MainKt"])
        assertEquals(3, loadedA.syntheticCountsByOwner["com.example.MainKt"])
        assertTrue(emuB.loadModulePatches(":app").classBytesByName.isEmpty())

        // New installDebug changes lastUpdateTime -> clears saved patches and logs
        val logFile = File(tempDir, "verbose.log")
        val logger = HotReloadVerboseLogger(verboseToStderr = false, logFile = logFile)
        assertTrue(emuA.syncWithInstalledApp("2026-12-08 10:05:00", logger))
        assertTrue(emuA.loadModulePatches(":app").classBytesByName.isEmpty())
        assertTrue(logFile.readText().contains("cleared saved patches"))
    }

    @Test
    fun `JvmtiAgentInstaller parses redefined added recomposed state_reset and statics_rerun`() {
        val installer = JvmtiAgentInstaller(dev.shreyaspatil.debroid.adb.AdbManager())
        val parsed = installer.parseResultLine(
            "status=OK mode=JVMTI_STRUCTURAL_SWAP redefined=1 added=2 ui=COMPOSE_HOT_RELOAD " +
                "recomposed=1 state_reset=3 statics_rerun=1"
        )
        assertTrue(parsed is AgentExecutionResult.Success)
        val ok = parsed as AgentExecutionResult.Success
        assertEquals(1, ok.redefinedCount)
        assertEquals(2, ok.newClassesCount)
        assertEquals(1, ok.recomposedCount)
        assertEquals(3, ok.stateResetCount)
        assertEquals(1, ok.staticsRerunCount)
    }

    @Test
    fun `ClassBytecodeAnalyzer resets composable group when LazyListScope builder lambda changes`() {
        val v1 = buildComposableWithLazyListBuilder(groupKey = 4242, builderReturnConst = 1)
        val v1Same = buildComposableWithLazyListBuilder(groupKey = 4242, builderReturnConst = 1)
        val v2ChangedLazy = buildComposableWithLazyListBuilder(groupKey = 4242, builderReturnConst = 2)

        val unchanged = ClassBytecodeAnalyzer.analyzeComposeRememberChanges(v1, v1Same)
        assertTrue(unchanged.resetScopeKeys.isEmpty())

        val changed = ClassBytecodeAnalyzer.analyzeComposeRememberChanges(v1, v2ChangedLazy)
        assertEquals(setOf(4242), changed.resetScopeKeys)
    }

    private fun buildMinimalClass(internalName: String, returnConst: Int): ByteArray {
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
        val utf8s = listOf(internalName, "java/lang/Object", "Code", "run", "()I")
        u4(0xCAFEBABE.toInt())
        u2(0)
        u2(52)
        u2(8)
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
        u2(0x0021)
        u2(6)
        u2(7)
        u2(0)
        u2(0)
        u2(1)
        u2(0x0009)
        u2(4)
        u2(5)
        u2(1)
        val code = byteArrayOf(0x10, returnConst.toByte(), 0xAC.toByte())
        u2(3)
        u4(12 + code.size)
        u2(1)
        u2(1)
        u4(code.size)
        out.write(code)
        u2(0)
        u2(0)
        u2(0)
        return out.toByteArray()
    }

    private fun buildComposableWithLazyListBuilder(groupKey: Int, builderReturnConst: Int): ByteArray {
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

        // Constant pool entries
        val utf8s = listOf(
            "com/example/FeedScreenKt", // 1
            "java/lang/Object", // 2
            "androidx/compose/runtime/Composer", // 3
            "Code", // 4
            "FeedScreen", // 5
            "(Landroidx/compose/runtime/Composer;I)V", // 6
            "startRestartGroup", // 7
            "(I)Landroidx/compose/runtime/Composer;", // 8
            "FeedScreen\$lambda\$0", // 9
            "(Landroidx/compose/foundation/lazy/LazyListScope;)Lkotlin/Unit;", // 10
            "invoke", // 11
            "()Lkotlin/jvm/functions/Function1;", // 12
            "java/lang/invoke/LambdaMetafactory", // 13
            "metafactory", // 14
            "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;" +
                "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)" +
                "Ljava/lang/invoke/CallSite;", // 15
            "(Ljava/lang/Object;)Ljava/lang/Object;", // 16
            "BootstrapMethods" // 17
        )
        // 1..17: Utf8
        // 18: Class(1) FeedScreenKt
        // 19: Class(2) Object
        // 20: Class(3) Composer
        // 21: Class(13) LambdaMetafactory
        // 22: NameAndType(7,8) startRestartGroup
        // 23: InterfaceMethodref(20,22) Composer.startRestartGroup
        // 24: NameAndType(9,10) FeedScreen$lambda$0
        // 25: Methodref(18,24) FeedScreenKt.FeedScreen$lambda$0
        // 26: MethodHandle(6=REF_invokeStatic, 25)
        // 27: NameAndType(14,15) metafactory
        // 28: Methodref(21,27) LambdaMetafactory.metafactory
        // 29: MethodHandle(6=REF_invokeStatic, 28)
        // 30: MethodType(16) samMethodType
        // 31: MethodType(10) instantiatedMethodType (3rd bootstrap arg!)
        // 32: NameAndType(11,12) invoke:()Lkotlin/jvm/functions/Function1;
        // 33: InvokeDynamic(bsmIdx=0, nat=32)
        // 34: Integer(groupKey)
        u4(0xCAFEBABE.toInt())
        u2(0)
        u2(55)
        u2(35)
        for (s in utf8s) {
            val b = s.toByteArray(Charsets.UTF_8)
            out.write(1)
            u2(b.size)
            out.write(b)
        }
        out.write(7)
        u2(1) // 18
        out.write(7)
        u2(2) // 19
        out.write(7)
        u2(3) // 20
        out.write(7)
        u2(13) // 21
        out.write(12)
        u2(7)
        u2(8) // 22
        out.write(11)
        u2(20)
        u2(22) // 23
        out.write(12)
        u2(9)
        u2(10) // 24
        out.write(10)
        u2(18)
        u2(24) // 25
        out.write(15)
        out.write(6)
        u2(25) // 26
        out.write(12)
        u2(14)
        u2(15) // 27
        out.write(10)
        u2(21)
        u2(27) // 28
        out.write(15)
        out.write(6)
        u2(28) // 29
        out.write(16)
        u2(16) // 30
        out.write(16)
        u2(10) // 31
        out.write(12)
        u2(11)
        u2(12) // 32
        out.write(18)
        u2(0)
        u2(32) // 33
        out.write(3)
        u4(groupKey) // 34

        u2(0x0021)
        u2(18)
        u2(19)
        u2(0)
        u2(0)
        u2(2) // 2 methods

        // Method 1: FeedScreen(Composer, int)
        u2(0x0009)
        u2(5)
        u2(6)
        u2(1)
        val feedCode = byteArrayOf(
            0x2A, // aload_0
            0x12, 34, // ldc groupKey
            0xB9.toByte(), 0x00, 23, 0x02, 0x00, // invokeinterface startRestartGroup
            0x57, // pop
            0xBA.toByte(), 0x00, 33, 0x00, 0x00, // invokedynamic LazyListScope lambda
            0x57, // pop
            0xB1.toByte() // return
        )
        u2(4)
        u4(12 + feedCode.size)
        u2(3)
        u2(2)
        u4(feedCode.size)
        out.write(feedCode)
        u2(0)
        u2(0)

        // Method 2: private static FeedScreen$lambda$0(LazyListScope) -> Unit
        u2(0x000A)
        u2(9)
        u2(10)
        u2(1)
        val lambdaCode = byteArrayOf(
            0x10,
            builderReturnConst.toByte(), // bipush
            0x57, // pop
            0x01, // aconst_null
            0xB0.toByte() // areturn
        )
        u2(4)
        u4(12 + lambdaCode.size)
        u2(2)
        u2(2)
        u4(lambdaCode.size)
        out.write(lambdaCode)
        u2(0)
        u2(0)

        // Class attribute: BootstrapMethods (1 entry with 3 args: sam=30, impl=26, inst=31)
        u2(1)
        u2(17)
        u4(12)
        u2(1) // num_bootstrap_methods
        u2(29) // bsm ref
        u2(3) // num_bootstrap_arguments
        u2(30) // arg 0: samMethodType
        u2(26) // arg 1: implMethod
        u2(31) // arg 2: instantiatedMethodType -> (LazyListScope)Unit
        return out.toByteArray()
    }
}
