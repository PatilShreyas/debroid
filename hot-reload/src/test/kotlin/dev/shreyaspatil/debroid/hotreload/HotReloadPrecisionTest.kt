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
import dev.shreyaspatil.debroid.adb.AdbManager
import dev.shreyaspatil.debroid.adb.CommandRunner
import io.mockk.every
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
        // - Lambda0 changed body (const 1 -> const 5), same shape & own unclaimed name -> should REDEFINE Lambda0!
        // - Lambda1 has identical body to running Lambda1 (const 2) -> should DROP!
        // - Lambda2 has identical body to running Lambda0? No, let's test shifted unchanged Lambda2 -> running Lambda1
        //   while Lambda0 is changed in-place (own name), and Lambda3 is brand new!
        val patchSynth0ChangedOwnName = buildSynthClassDex(
            typeDesc = "Lcom/example/ListScreenKt\$\$ExternalSyntheticLambda0;",
            returnConst = 5,
            extraField = false
        )
        val patchSynth2UnchangedShifted = buildSynthClassDex(
            typeDesc = "Lcom/example/ListScreenKt\$\$ExternalSyntheticLambda2;",
            returnConst = 2,
            extraField = false
        )
        val patchSynth3BrandNew = buildSynthClassDex(
            typeDesc = "Lcom/example/ListScreenKt\$\$ExternalSyntheticLambda3;",
            returnConst = 3,
            extraField = true
        )
        val hostDex = buildHostReferencingSynthDex(
            hostDesc = "Lcom/example/ListScreenKt;",
            fieldTypeDesc = "Lcom/example/ListScreenKt\$\$ExternalSyntheticLambda2;"
        )

        val res = DexSyntheticRewriter.rewriteBatch(
            dexBytesByRawClass = mapOf(
                owner to hostDex,
                "$owner\$\$ExternalSyntheticLambda0" to patchSynth0ChangedOwnName,
                "$owner\$\$ExternalSyntheticLambda2" to patchSynth2UnchangedShifted,
                "$owner\$\$ExternalSyntheticLambda3" to patchSynth3BrandNew
            ),
            generation = 5,
            runningSyntheticsProvider = { if (it == owner) runningProfiles else emptyList() }
        )

        // Lambda2 matched running Lambda1 by contentHash -> DROPPED!
        assertEquals(setOf("$owner\$\$ExternalSyntheticLambda2"), res.droppedSyntheticRawClasses)
        assertFalse("$owner\$\$ExternalSyntheticLambda2" in res.rewrittenDexByRawClass)

        // Host reference to Lambda2 was rewritten to running Lambda1!
        val rewrittenHost = DexSyntheticRewriter.parseDexOrNull(res.rewrittenDexByRawClass[owner]!!)!!
        assertEquals(
            "Lcom/example/ListScreenKt\$\$ExternalSyntheticLambda1;",
            rewrittenHost.classes.single().staticFields.single().type
        )

        // Lambda0 matched its own unclaimed running Lambda0 by shapeSignature -> REDEFINED under Lambda0!
        assertEquals(setOf("$owner\$\$ExternalSyntheticLambda0"), res.redefinedSyntheticRawClasses)
        assertEquals(
            "$owner\$\$ExternalSyntheticLambda0",
            res.finalClassNameByRawClass["$owner\$\$ExternalSyntheticLambda0"]
        )

        // Only Lambda3 was brand new -> ADDED with $hr5!
        assertEquals(setOf("$owner\$\$ExternalSyntheticLambda3"), res.addedSyntheticRawClasses)
        assertEquals(
            "$owner\$\$ExternalSyntheticLambda3\$hr5",
            res.finalClassNameByRawClass["$owner\$\$ExternalSyntheticLambda3"]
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

    @Test
    fun `fixed runtime error is not re-reported from stale logcat and repeated throw is reported again`() {
        File(tempDir, "settings.gradle.kts").writeText("include(\":app\")")
        val appDir = File(tempDir, "app").apply { mkdirs() }
        File(appDir, "build.gradle.kts").writeText("plugins { id(\"com.android.application\") }")
        val screenKt = File(appDir, "src/main/kotlin/ListScreen.kt").apply {
            parentFile.mkdirs()
            writeText("fun ListScreen() = 0")
        }

        val staleComposeBlock = """
            12-08 16:38:00.100 9999 9999 E ComposeInternal: Error was captured in composition
            12-08 16:38:00.101 9999 9999 E ComposeInternal: java.lang.IllegalStateException: hr boom
            12-08 16:38:00.102 9999 9999 E ComposeInternal: 	at androidx.compose.runtime.internal.ComposableLambdaImpl.invoke(ComposableLambda.kt:130)
        """.trimIndent()

        var timeSeq = 0
        val adbManager = mockk<AdbManager>(relaxed = true)
        every { adbManager.isAppDebuggable("com.example.app") } returns Result.success(true)
        every { adbManager.findPid("com.example.app") } returns Result.success(9999)
        every { adbManager.runShell("date '+%m-%d %H:%M:%S.000'") } answers {
            timeSeq++
            Result.success("12-08 16:38:0$timeSeq.000")
        }
        // Logcat -t 150 still holds the stale ComposeInternal block from the earlier throw,
        // while logcat -T '<sinceTime>' returns empty for a clean reload!
        every { adbManager.runShell("logcat", "-b", "main,crash", "-d", "-t", any()) } returns
            Result.success(staleComposeBlock)
        every { adbManager.runShell(match { it.startsWith("logcat -b main,crash -d -T ") }) } returns
            Result.success("")

        val dexFile = File(tempDir, "redefine_0.dex").apply { writeBytes(byteArrayOf(1)) }
        val compiler = mockk<IncrementalDexCompiler>(relaxed = true)
        every { compiler.compileAndDex(any(), any()) } returns CompilationOutcome.Success(
            classPayloads = listOf(ClassDexPayload("ListScreenKt", dexFile)),
            combinedDexFile = null
        )

        var agentCall = 0
        val installer = mockk<JvmtiAgentInstaller>()
        every { installer.applyHotReload("com.example.app", any(), any()) } answers {
            agentCall++
            if (agentCall == 1 || agentCall == 3) {
                AgentExecutionResult.Success(
                    mode = ReloadMode.JVMTI_HOT_SWAP,
                    redefinedCount = 1,
                    newClassesCount = 0,
                    uiRefresh = UiRefreshMode.COMPOSE_HOT_RELOAD,
                    runtimeError = "IllegalStateException: hr boom (ListScreen.kt:352)"
                )
            } else {
                AgentExecutionResult.Success(
                    mode = ReloadMode.JVMTI_HOT_SWAP,
                    redefinedCount = 1,
                    newClassesCount = 0,
                    uiRefresh = UiRefreshMode.COMPOSE_HOT_RELOAD,
                    runtimeError = null
                )
            }
        }

        val layout = GradleProjectScanner.scan(tempDir)
        val tracker = SourceChangeTracker(layout).apply { initializeBaseline() }
        val session = HotReloadSession(
            config = HotReloadConfig(appId = "com.example.app", projectDir = tempDir, once = true),
            adbManager = adbManager,
            layout = layout,
            tracker = tracker,
            compiler = compiler,
            agentInstaller = installer
        )

        // Save 1: throw -> [RUNTIME_ERROR] recovered ...
        screenKt.writeText("fun ListScreen() { error(\"hr boom\") }")
        screenKt.setLastModified(screenKt.lastModified() + 2_000L)
        val events1 = mutableListOf<HotReloadEvent>()
        session.run { events1.add(it) }
        assertTrue(events1.last() is HotReloadEvent.RuntimeError)

        // Save 2: remove throw -> MUST emit [RELOADED], NOT stale [RUNTIME_ERROR]!
        screenKt.writeText("fun ListScreen() = 1")
        screenKt.setLastModified(screenKt.lastModified() + 4_000L)
        val events2 = mutableListOf<HotReloadEvent>()
        session.run { events2.add(it) }
        assertTrue(events2.last() is HotReloadEvent.Reloaded, "Expected [RELOADED], got ${events2.last()}")

        // Save 3: throw again -> MUST report [RUNTIME_ERROR] again!
        screenKt.writeText("fun ListScreen() { error(\"hr boom\") }")
        screenKt.setLastModified(screenKt.lastModified() + 6_000L)
        val events3 = mutableListOf<HotReloadEvent>()
        session.run { events3.add(it) }
        assertTrue(events3.last() is HotReloadEvent.RuntimeError)
    }

    @Test
    fun `content pairing avoids cascading redefinitions when Compose lambdas shift including duplicates`() {
        val root = File(tempDir, "lambda-shift").apply { mkdirs() }
        val appDir = File(root, "app").apply { mkdirs() }
        val clsDir = File(appDir, "build/tmp/kotlin-classes/debug/com/example").apply { mkdirs() }
        val srcFile = File(appDir, "src/main/kotlin/com/example/ListScreen.kt").apply {
            parentFile.mkdirs()
            writeText("fun ListScreen() = 1")
        }
        val appMod = GradleModule(":app", appDir, ModuleType.ANDROID_APP)

        // Initial baseline: two identical Divider lambdas (lambda-1$1, lambda-2$1) + Footer (lambda-3$1)
        val l1File = File(clsDir, "ComposableSingletons\$ListScreenKt\$lambda-1\$1.class").apply {
            writeBytes(
                buildComposableClassNamed("com/example/ComposableSingletons\$ListScreenKt\$lambda-1\$1", 101, "Divider")
            )
        }
        val l2File = File(clsDir, "ComposableSingletons\$ListScreenKt\$lambda-2\$1.class").apply {
            writeBytes(
                buildComposableClassNamed("com/example/ComposableSingletons\$ListScreenKt\$lambda-2\$1", 102, "Divider")
            )
        }
        val l3File = File(clsDir, "ComposableSingletons\$ListScreenKt\$lambda-3\$1.class").apply {
            writeBytes(
                buildComposableClassNamed("com/example/ComposableSingletons\$ListScreenKt\$lambda-3\$1", 103, "Footer")
            )
        }
        val l4File = File(clsDir, "ComposableSingletons\$ListScreenKt\$lambda-4\$1.class")

        var pass = 0
        val runner = object : CommandRunner {
            override fun runCommand(command: List<String>, timeoutSeconds: Long): Result<String> {
                if (command.first() == "/mock/d8") {
                    val outDir = File(command[command.indexOf("--output") + 1]).apply { mkdirs() }
                    for (arg in command.filter { it.endsWith(".class") }) {
                        val fileName = File(arg).name.removeSuffix(".class").replace(Regex("^\\d+_"), "")
                        File(outDir, "com/example/$fileName.dex").apply {
                            parentFile.mkdirs()
                            writeBytes(byteArrayOf(0x64, 0x65, 0x78))
                        }
                    }
                    return Result.success("")
                }
                pass++
                val bump = pass * 5_000L
                when (pass) {
                    1 -> {
                        // Edit 1: Insert "NEW_TOP" at index 1 -> shifts old 1,2,3 to 2,3,4!
                        l1File.writeBytes(
                            buildComposableClassNamed(
                                "com/example/ComposableSingletons\$ListScreenKt\$lambda-1\$1",
                                201,
                                "NEW_TOP"
                            )
                        )
                        l2File.writeBytes(
                            buildComposableClassNamed(
                                "com/example/ComposableSingletons\$ListScreenKt\$lambda-2\$1",
                                202,
                                "Divider"
                            )
                        )
                        l3File.writeBytes(
                            buildComposableClassNamed(
                                "com/example/ComposableSingletons\$ListScreenKt\$lambda-3\$1",
                                203,
                                "Divider"
                            )
                        )
                        l4File.writeBytes(
                            buildComposableClassNamed(
                                "com/example/ComposableSingletons\$ListScreenKt\$lambda-4\$1",
                                204,
                                "Footer"
                            )
                        )
                        listOf(l1File, l2File, l3File, l4File).forEach { it.setLastModified(it.lastModified() + bump) }
                    }
                    2 -> {
                        // Edit 2: Change literal inside bottom lambda (lambda-4$1 -> paired to running lambda-3$1!)
                        l4File.writeBytes(
                            buildComposableClassNamed(
                                "com/example/ComposableSingletons\$ListScreenKt\$lambda-4\$1",
                                204,
                                "Footer_V2"
                            )
                        )
                        l4File.setLastModified(l4File.lastModified() + bump)
                    }
                    3 -> {
                        // Edit 3: Remove "NEW_TOP" -> shifts 2,3,4 back to 1,2,3 (identical to running 1,2,3!)
                        l4File.delete()
                        l1File.writeBytes(
                            buildComposableClassNamed(
                                "com/example/ComposableSingletons\$ListScreenKt\$lambda-1\$1",
                                301,
                                "Divider"
                            )
                        )
                        l2File.writeBytes(
                            buildComposableClassNamed(
                                "com/example/ComposableSingletons\$ListScreenKt\$lambda-2\$1",
                                302,
                                "Divider"
                            )
                        )
                        l3File.writeBytes(
                            buildComposableClassNamed(
                                "com/example/ComposableSingletons\$ListScreenKt\$lambda-3\$1",
                                303,
                                "Footer_V2"
                            )
                        )
                        listOf(l1File, l2File, l3File).forEach { it.setLastModified(it.lastModified() + bump) }
                    }
                }
                return Result.success("BUILD SUCCESSFUL")
            }
        }

        val logFile = File(tempDir, "pairing.log")
        val compiler = IncrementalDexCompiler(
            projectRoot = root,
            variant = "debug",
            commandRunner = runner,
            d8PathProvider = { "/mock/d8" },
            verboseLogger = HotReloadVerboseLogger(verboseToStderr = false, logFile = logFile)
        )
        compiler.snapshotModuleClasses(listOf(appMod))

        // Pass 1: ONLY the 1 brand-new lambda (lambda-1$1$hr1) should be emitted!
        val res1 = compiler.compileAndDex(mapOf(appMod to listOf(srcFile)), File(tempDir, "st1"))
        assertTrue(res1 is CompilationOutcome.Success)
        val classes1 = (res1 as CompilationOutcome.Success).classPayloads.map { it.className }
        assertEquals(listOf("com.example.ComposableSingletons\$ListScreenKt\$lambda-1\$1\$hr1"), classes1)
        val logText = logFile.readText()
        assertTrue(
            logText.contains(
                "paired by content: ComposableSingletons\$ListScreenKt\$lambda-2\$1 -> " +
                    "ComposableSingletons\$ListScreenKt\$lambda-1\$1"
            )
        )
        assertTrue(
            logText.contains(
                "paired by content: ComposableSingletons\$ListScreenKt\$lambda-3\$1 -> " +
                    "ComposableSingletons\$ListScreenKt\$lambda-2\$1"
            )
        )
        assertTrue(
            logText.contains(
                "paired by content: ComposableSingletons\$ListScreenKt\$lambda-4\$1 -> " +
                    "ComposableSingletons\$ListScreenKt\$lambda-3\$1"
            )
        )

        // Pass 2: Editing bottom lambda (disk lambda-4$1) MUST redefine running lambda-3$1 in place!
        val res2 = compiler.compileAndDex(mapOf(appMod to listOf(srcFile)), File(tempDir, "st2"))
        assertTrue(res2 is CompilationOutcome.Success)
        val classes2 = (res2 as CompilationOutcome.Success).classPayloads.map { it.className }
        assertEquals(listOf("com.example.ComposableSingletons\$ListScreenKt\$lambda-3\$1"), classes2)

        // Pass 3: Removing NEW_TOP shifts 1,2,3 back to identity -> 0 lambdas sent!
        val res3 = compiler.compileAndDex(mapOf(appMod to listOf(srcFile)), File(tempDir, "st3"))
        assertTrue(res3 is CompilationOutcome.Success)
        assertTrue((res3 as CompilationOutcome.Success).classPayloads.isEmpty())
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

    private fun buildComposableClass(groupKey: Int, literalTag: String): ByteArray =
        buildComposableClassNamed("com/example/GreetingKt", groupKey, literalTag)

    private fun buildComposableClassNamed(internalName: String, groupKey: Int, literalTag: String): ByteArray {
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
            internalName, // 1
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
