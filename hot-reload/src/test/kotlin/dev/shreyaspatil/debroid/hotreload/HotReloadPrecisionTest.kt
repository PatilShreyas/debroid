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
import java.io.PrintWriter
import java.io.StringWriter
import javax.tools.ToolProvider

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
    fun `prepareStaticFieldUpdates skips unchanged ComposableSingletons segments and reruns hr-renamed targets`() {
        val v1 = buildComposableSingletonsClass(lambda1Target = "com/example/LambdaA", extraLambda2 = false)
        val v1Same = buildComposableSingletonsClass(lambda1Target = "com/example/LambdaA", extraLambda2 = false)
        val v2RenamedTarget = buildComposableSingletonsClass(
            lambda1Target = "com/example/LambdaA\$hr3",
            extraLambda2 = false
        )
        val v3AddedLambda2 = buildComposableSingletonsClass(
            lambda1Target = "com/example/LambdaA",
            extraLambda2 = true
        )

        // Identical target class -> reinitClinit MUST be false!
        val unchanged = ClassBytecodeAnalyzer.prepareStaticFieldUpdates(v1, v1Same)
        assertFalse(unchanged.reinitClinit)

        // Target class changed to a brand-new $hr3 class -> reinitClinit MUST be true so the field updates!
        val renamed = ClassBytecodeAnalyzer.prepareStaticFieldUpdates(v1, v2RenamedTarget)
        assertTrue(renamed.reinitClinit)

        // Added lambda-2 with unchanged lambda-1 -> reinitClinit MUST be true, and only lambda-2 stays active!
        val added = ClassBytecodeAnalyzer.prepareStaticFieldUpdates(v1, v3AddedLambda2)
        assertTrue(added.reinitClinit)
        val activeAfterAdd = ClassBytecodeAnalyzer.extractActiveClinitFieldTargets(added.patchedClassBytes)
        assertFalse(("lambda-1" to "Ljava/lang/Object;") in activeAfterAdd)
        assertTrue(("lambda-2" to "Ljava/lang/Object;") in activeAfterAdd)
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

        val adbManager = mockk<AdbManager>(relaxed = true)
        every { adbManager.isAppDebuggable("com.example.app") } returns Result.success(true)
        every { adbManager.findPid("com.example.app") } returns Result.success(9999)
        every { adbManager.runShell("date '+%m-%d %H:%M:%S.%3N'") } returnsMany listOf(
            Result.success("12-08 16:38:00.050"),
            Result.success("12-08 16:38:00.400"),
            Result.success("12-08 16:38:00.700")
        )
        // The throw and fix are in the same device second. Only a millisecond cursor excludes the old error.
        every { adbManager.runShell("logcat", "-b", "main,crash", "-d", "-t", any()) } returns
            Result.success(staleComposeBlock)
        every { adbManager.runShell(match { it.startsWith("logcat -b main,crash -d -T ") }) } returns
            Result.success(staleComposeBlock)
        every { adbManager.runShell("logcat -b main,crash -d -T '12-08 16:38:00.400'") } returns Result.success("")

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
        compiler.commitAppliedPatchesToDeviceStore()
        val res2 = compiler.compileAndDex(mapOf(appMod to listOf(srcFile)), File(tempDir, "st2"))
        assertTrue(res2 is CompilationOutcome.Success)
        val classes2 = (res2 as CompilationOutcome.Success).classPayloads.map { it.className }
        assertEquals(listOf("com.example.ComposableSingletons\$ListScreenKt\$lambda-3\$1"), classes2)

        // Pass 3: Removing NEW_TOP shifts 1,2,3 back to identity -> 0 lambdas sent!
        compiler.commitAppliedPatchesToDeviceStore()
        val res3 = compiler.compileAndDex(mapOf(appMod to listOf(srcFile)), File(tempDir, "st3"))
        assertTrue(res3 is CompilationOutcome.Success)
        assertTrue((res3 as CompilationOutcome.Success).classPayloads.isEmpty())
    }

    @Test
    fun `prepareStaticFieldUpdates reruns clinit for hr-suffixed lambda and verifier catches skipped fields`() {
        val prevHolder = buildComposableSingletonsClass(
            lambda1Target = "com/example/ComposableSingletons\$ScreenKt\$lambda-1\$1",
            extraLambda2 = false
        )
        val currHolder = buildComposableSingletonsClass(
            lambda1Target = "com/example/ComposableSingletons\$ScreenKt\$lambda-1\$1\$hr1",
            extraLambda2 = false
        )

        val diff = ClassBytecodeAnalyzer.prepareStaticFieldUpdates(prevHolder, currHolder)
        assertTrue(
            diff.reinitClinit,
            "Changing lambda-1 initializer from lambda-1\$1 to lambda-1\$1\$hr1 must trigger <clinit> re-run"
        )
        val activeTargets = ClassBytecodeAnalyzer.extractActiveClinitFieldTargets(diff.patchedClassBytes)
        assertEquals(
            "CLASS:com/example/ComposableSingletons\$ScreenKt\$lambda-1\$1\$hr1",
            activeTargets["lambda-1" to "Ljava/lang/Object;"]
        )
        assertEquals(
            null,
            ClassBytecodeAnalyzer.verifyComposableSingletonsPatch(
                previousRunningBytes = prevHolder,
                expectedCurrentBytes = currHolder,
                patchedBytes = diff.patchedClassBytes,
                reinitClinit = diff.reinitClinit
            )
        )

        // Verifier must catch if reinitClinit were skipped (would leave stale lambda-1$1 in lambda-1).
        val mismatch = ClassBytecodeAnalyzer.verifyComposableSingletonsPatch(
            previousRunningBytes = prevHolder,
            expectedCurrentBytes = currHolder,
            patchedBytes = currHolder,
            reinitClinit = false
        )
        assertTrue(mismatch != null, "Expected verifier to detect stale lambda-1 field")
        assertEquals("lambda-1", mismatch!!.fieldName)
    }

    @Test
    fun `shifted invokedynamic singleton bodies keep their running slots across failed and applied patches`() {
        val app = File(tempDir, "indy-app").apply { mkdirs() }
        val classes = File(app, "build/tmp/kotlin-classes/debug").apply { mkdirs() }
        val source = File(app, "src/main/kotlin/com/example/Screen.kt").apply {
            parentFile.mkdirs()
            writeText("package com.example\n")
        }
        val holderName = "ComposableSingletons\$ScreenKt"
        val holderClass = File(classes, "com/example/$holderName.class")
        val holderSource = File(tempDir, "$holderName.java")
        fun compileHolder(vararg slots: Triple<Int, String, String>) {
            val declarations = slots.joinToString("\n") { (slot, method, literal) ->
                "static Supplier<String> lambda\$$slot = $holderName::$method; " +
                    "static String $method() { return \"$literal\"; }"
            }
            holderSource.writeText(
                """
                package com.example;
                import java.util.function.Supplier;
                public class $holderName {
                $declarations
                }
                """.trimIndent()
            )
            assertEquals(
                0,
                ToolProvider.getSystemJavaCompiler().run(
                    null,
                    null,
                    null,
                    "-d",
                    classes.absolutePath,
                    holderSource.absolutePath
                )
            )
        }

        compileHolder(Triple(10, "first", "Go"), Triple(11, "second", "Go"), Triple(12, "footer", "Footer"))
        val baseline = ClassBytecodeAnalyzer.extractActiveClinitFieldTargets(holderClass.readBytes())
        var patchedHolder = ByteArray(0)
        var rejectDex = true
        val runner = object : CommandRunner {
            override fun runCommand(command: List<String>, timeoutSeconds: Long): Result<String> {
                if (command.first() != "/mock/d8") {
                    compileHolder(
                        Triple(10, "newRow", "New row"),
                        Triple(20, "firstMoved", "Go"),
                        Triple(21, "secondMoved", "Go"),
                        Triple(22, "footerMoved", "Footer")
                    )
                    holderClass.setLastModified(holderClass.lastModified() + 5_000L)
                    return Result.success("BUILD SUCCESSFUL")
                }
                if (rejectDex) return Result.failure(IllegalStateException("D8 rejected fixture"))
                patchedHolder = File(command.single { it.endsWith(".class") }).readBytes()
                val outDir = File(command[command.indexOf("--output") + 1])
                File(outDir, "com/example/$holderName.dex").apply {
                    parentFile.mkdirs()
                    writeBytes(byteArrayOf(0x64, 0x65, 0x78))
                }
                return Result.success("")
            }
        }
        val module = GradleModule(":app", app, ModuleType.ANDROID_APP)
        val compiler = IncrementalDexCompiler(tempDir, "debug", runner, d8PathProvider = { "/mock/d8" })
        compiler.snapshotModuleClasses(listOf(module))

        val changes = mapOf(module to listOf(source))
        val rejected = compiler.compileAndDex(changes, File(tempDir, "indy-d8-failed"))
        assertEquals("DEX_FAILED", (rejected as CompilationOutcome.ToolError).code)
        rejectDex = false

        val prepared = compiler.compileAndDex(changes, File(tempDir, "indy-agent-failed"))
        assertTrue((prepared as CompilationOutcome.Success).classPayloads.single().reinitClinit)
        val rejectedFields = ClassBytecodeAnalyzer.extractActiveClinitFieldTargets(patchedHolder).keys
        compiler.discardPendingPatches()

        val patch = compiler.compileAndDex(changes, File(tempDir, "indy-staging")) as CompilationOutcome.Success
        assertTrue(patch.classPayloads.single().reinitClinit)
        val updates = ClassBytecodeAnalyzer.extractActiveClinitFieldTargets(patchedHolder)
        val (newField, target) = updates.entries.single()
        assertTrue(newField.first.startsWith("lambda\$10\$hr"))
        assertEquals("Ljava/util/function/Supplier;", newField.second)
        assertEquals("INDY:newRow:()Ljava/lang/String;", target)
        assertTrue(updates.keys.intersect(baseline.keys).isEmpty())
        assertTrue(updates.keys.intersect(rejectedFields).isEmpty())

        // D8 still needs the unchanged call sites to generate bridges used by running wrappers.
        val d8Input = File(tempDir, "patched-$holderName.class").apply { writeBytes(patchedHolder) }
        val disassembly = StringWriter()
        val output = PrintWriter(disassembly)
        val javap = java.util.spi.ToolProvider.findFirst("javap").orElseThrow()
        assertEquals(0, javap.run(output, output, "-c", "-p", d8Input.absolutePath))
        val callSites = Regex("""\d+:\s+invokedynamic\s""").findAll(disassembly.toString()).count()
        assertEquals(baseline.size + 1, callSites)

        compiler.commitAppliedPatchesToDeviceStore()
        val afterApply = compiler.compileAndDex(changes, File(tempDir, "indy-applied")) as CompilationOutcome.Success
        assertTrue(afterApply.classPayloads.isEmpty())
    }

    @Test
    fun `inserting lambda before unscoped and repeated dialog lambdas preserves exact holder field mapping`() {
        val root = File(tempDir, "dialog-list-proj").apply { mkdirs() }
        val appDir = File(root, "app").apply { mkdirs() }
        val srcFile = File(appDir, "src/main/kotlin/com/example/DialogList.kt").apply {
            parentFile.mkdirs()
            writeText("package com.example\n")
        }
        val clsDir = File(appDir, "build/tmp/kotlin-classes/debug/com/example").apply { mkdirs() }
        val appMod = GradleModule(":app", appDir, ModuleType.ANDROID_APP)

        val holderInternal = "com/example/ComposableSingletons\$DialogListKt"
        val f2 = "Lkotlin/jvm/functions/Function2;"
        val f3 = "Lkotlin/jvm/functions/Function3;"

        fun writeHolderAndCallers(
            slots: List<Triple<String, String, String>>,
            dialog1Calls: List<Pair<String, String>>,
            dialog2Calls: List<Pair<String, String>>,
            screenCalls: List<Pair<String, String>>,
            bumpMs: Long = 0L
        ) {
            val files = mutableListOf<File>()
            val holderFile = File(clsDir, "ComposableSingletons\$DialogListKt.class")
            holderFile.writeBytes(buildRichComposableSingletonsClass(holderInternal, slots))
            files.add(holderFile)

            val d1File = File(clsDir, "DialogListKt\$Dialog1\$1.class")
            d1File.writeBytes(
                buildSingletonCallerClass("com/example/DialogListKt\$Dialog1\$1", holderInternal, dialog1Calls)
            )
            files.add(d1File)

            val d2File = File(clsDir, "DialogListKt\$Dialog2\$1.class")
            d2File.writeBytes(
                buildSingletonCallerClass("com/example/DialogListKt\$Dialog2\$1", holderInternal, dialog2Calls)
            )
            files.add(d2File)

            val screenFile = File(clsDir, "DialogListKt.class")
            screenFile.writeBytes(
                buildSingletonCallerClass("com/example/DialogListKt", holderInternal, screenCalls)
            )
            files.add(screenFile)

            if (bumpMs > 0L) {
                files.forEach { it.setLastModified(it.lastModified() + bumpMs) }
            }
        }

        val l1 = File(clsDir, "ComposableSingletons\$DialogListKt\$lambda-1\$1.class")
        val l2 = File(clsDir, "ComposableSingletons\$DialogListKt\$lambda-2\$1.class")
        val l3 = File(clsDir, "ComposableSingletons\$DialogListKt\$lambda-3\$1.class")
        val l4 = File(clsDir, "ComposableSingletons\$DialogListKt\$lambda-4\$1.class")
        val l5 = File(clsDir, "ComposableSingletons\$DialogListKt\$lambda-5\$1.class")
        val l6 = File(clsDir, "ComposableSingletons\$DialogListKt\$lambda-6\$1.class")

        // Baseline: unscoped Header (F2), two identical "Go" buttons (F3), "Cancel" (F3), "Footer" (F3)
        l1.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-1\$1", 101, "Header"))
        l2.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-2\$1", 102, "Go"))
        l3.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-3\$1", 103, "Go"))
        l4.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-4\$1", 104, "Cancel"))
        l5.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-5\$1", 105, "Footer"))
        val baselineSlots = listOf(
            Triple("lambda-1", f2, "$holderInternal\$lambda-1\$1"),
            Triple("lambda-2", f3, "$holderInternal\$lambda-2\$1"),
            Triple("lambda-3", f3, "$holderInternal\$lambda-3\$1"),
            Triple("lambda-4", f3, "$holderInternal\$lambda-4\$1"),
            Triple("lambda-5", f3, "$holderInternal\$lambda-5\$1")
        )
        writeHolderAndCallers(
            slots = baselineSlots,
            dialog1Calls = listOf("getLambda-2\$app_debug" to "()$f3", "getLambda-4\$app_debug" to "()$f3"),
            dialog2Calls = listOf("getLambda-3\$app_debug" to "()$f3"),
            screenCalls = listOf("getLambda-1\$app_debug" to "()$f2", "getLambda-5\$app_debug" to "()$f3")
        )
        val baselineHolderTargets = ClassBytecodeAnalyzer.extractActiveClinitFieldTargets(
            File(clsDir, "ComposableSingletons\$DialogListKt.class").readBytes()
        )

        var pass = 0
        val d8InputBytesByPass = mutableMapOf<Int, Map<String, ByteArray>>()
        val runner = object : CommandRunner {
            override fun runCommand(command: List<String>, timeoutSeconds: Long): Result<String> {
                if (command.first() == "/mock/d8") {
                    val outDir = File(command[command.indexOf("--output") + 1]).apply { mkdirs() }
                    val captured = LinkedHashMap<String, ByteArray>()
                    for (arg in command.filter { it.endsWith(".class") }) {
                        val file = File(arg)
                        val fileName = file.name.removeSuffix(".class").replace(Regex("^\\d+_"), "")
                        captured["com.example.$fileName"] = file.readBytes()
                        File(outDir, "com/example/$fileName.dex").apply {
                            parentFile.mkdirs()
                            writeBytes(byteArrayOf(0x64, 0x65, 0x78))
                        }
                    }
                    d8InputBytesByPass[pass] = captured
                    return Result.success("")
                }
                pass++
                val bump = pass * 5_000L
                when (pass) {
                    1 -> {
                        // Insert NEW_TOP (F3) before Header (F2) + Go + Go + Cancel + Footer -> shifts 1..5 to 2..6
                        l1.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-1\$1", 201, "NEW_TOP"))
                        l2.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-2\$1", 202, "Header"))
                        l3.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-3\$1", 203, "Go"))
                        l4.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-4\$1", 204, "Go"))
                        l5.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-5\$1", 205, "Cancel"))
                        l6.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-6\$1", 206, "Footer"))
                        listOf(l1, l2, l3, l4, l5, l6).forEach { it.setLastModified(it.lastModified() + bump) }
                        writeHolderAndCallers(
                            slots = listOf(
                                Triple("lambda-1", f3, "$holderInternal\$lambda-1\$1"),
                                Triple("lambda-2", f2, "$holderInternal\$lambda-2\$1"),
                                Triple("lambda-3", f3, "$holderInternal\$lambda-3\$1"),
                                Triple("lambda-4", f3, "$holderInternal\$lambda-4\$1"),
                                Triple("lambda-5", f3, "$holderInternal\$lambda-5\$1"),
                                Triple("lambda-6", f3, "$holderInternal\$lambda-6\$1")
                            ),
                            dialog1Calls = listOf(
                                "getLambda-3\$app_debug" to "()$f3",
                                "getLambda-5\$app_debug" to "()$f3"
                            ),
                            dialog2Calls = listOf("getLambda-4\$app_debug" to "()$f3"),
                            screenCalls = listOf(
                                "getLambda-1\$app_debug" to "()$f3",
                                "getLambda-2\$app_debug" to "()$f2",
                                "getLambda-6\$app_debug" to "()$f3"
                            ),
                            bumpMs = bump
                        )
                    }
                    2 -> {
                        // Edit bottom Footer literal -> Footer_V2 (disk lambda-6$1 -> running lambda-5$1)
                        l6.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-6\$1", 206, "Footer_V2"))
                        l6.setLastModified(l6.lastModified() + bump)
                    }
                    3 -> {
                        // Remove NEW_TOP -> back to 1..5
                        l6.delete()
                        l1.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-1\$1", 301, "Header"))
                        l2.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-2\$1", 302, "Go"))
                        l3.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-3\$1", 303, "Go"))
                        l4.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-4\$1", 304, "Cancel"))
                        l5.writeBytes(buildComposableClassNamed("$holderInternal\$lambda-5\$1", 305, "Footer_V2"))
                        listOf(l1, l2, l3, l4, l5).forEach { it.setLastModified(it.lastModified() + bump) }
                        writeHolderAndCallers(
                            slots = baselineSlots,
                            dialog1Calls = listOf(
                                "getLambda-2\$app_debug" to "()$f3",
                                "getLambda-4\$app_debug" to "()$f3"
                            ),
                            dialog2Calls = listOf("getLambda-3\$app_debug" to "()$f3"),
                            screenCalls = listOf(
                                "getLambda-1\$app_debug" to "()$f2",
                                "getLambda-5\$app_debug" to "()$f3"
                            ),
                            bumpMs = bump
                        )
                    }
                }
                return Result.success("BUILD SUCCESSFUL")
            }
        }

        val compiler = IncrementalDexCompiler(
            projectRoot = root,
            variant = "debug",
            commandRunner = runner,
            d8PathProvider = { "/mock/d8" }
        )
        compiler.snapshotModuleClasses(listOf(appMod))

        // Pass 1: Insert NEW_TOP before unscoped Header + repeated Go/Cancel/Footer lambdas.
        val res1 = compiler.compileAndDex(mapOf(appMod to listOf(srcFile)), File(tempDir, "dl_st1"))
        assertTrue(res1 is CompilationOutcome.Success)
        val payloads1 = (res1 as CompilationOutcome.Success).classPayloads
        val classNames1 = payloads1.map { it.className }.toSet()
        // Both dialog callers AND all 5 existing singleton lambdas must be dropped!
        assertEquals(
            setOf(
                "com.example.DialogListKt",
                "com.example.ComposableSingletons\$DialogListKt",
                "com.example.ComposableSingletons\$DialogListKt\$lambda-1\$1\$hr1"
            ),
            classNames1
        )
        val holderPayload1 = payloads1.first { it.className == "com.example.ComposableSingletons\$DialogListKt" }
        assertTrue(holderPayload1.reinitClinit, "Holder must re-run <clinit> to initialize new slot")

        // Simulate running the patched holder's <clinit> on top of baseline static fields and verify EVERY field!
        val patchedHolderBytes1 = d8InputBytesByPass[1]!!["com.example.ComposableSingletons\$DialogListKt"]!!
        val activeClinit1 = ClassBytecodeAnalyzer.extractActiveClinitFieldTargets(patchedHolderBytes1)
        val simulatedFields1 = HashMap(baselineHolderTargets).apply { putAll(activeClinit1) }

        // All 5 original slots must still point to their own running lambda classes (and were not overwritten!)
        assertEquals("CLASS:$holderInternal\$lambda-1\$1", simulatedFields1["lambda-1" to f2])
        assertEquals("CLASS:$holderInternal\$lambda-2\$1", simulatedFields1["lambda-2" to f3])
        assertEquals("CLASS:$holderInternal\$lambda-3\$1", simulatedFields1["lambda-3" to f3])
        assertEquals("CLASS:$holderInternal\$lambda-4\$1", simulatedFields1["lambda-4" to f3])
        assertEquals("CLASS:$holderInternal\$lambda-5\$1", simulatedFields1["lambda-5" to f3])

        // The new slot must be actively initialized in <clinit> to lambda-1$1$hr1 (never stale lambda-1$1!)
        val newSlotEntries = activeClinit1.entries.filter { it.key.first.startsWith("lambda-1\$hr") }
        assertEquals(1, newSlotEntries.size, "Expected exactly 1 newly initialized \$hr slot, got $activeClinit1")
        assertEquals("CLASS:$holderInternal\$lambda-1\$1\$hr1", newSlotEntries.first().value)
        assertEquals(f3, newSlotEntries.first().key.second)

        // Pass 2: Edit Footer literal -> ONLY running lambda-5$1 redefined!
        compiler.commitAppliedPatchesToDeviceStore()
        val res2 = compiler.compileAndDex(mapOf(appMod to listOf(srcFile)), File(tempDir, "dl_st2"))
        assertTrue(res2 is CompilationOutcome.Success)
        val classes2 = (res2 as CompilationOutcome.Success).classPayloads.map { it.className }
        assertEquals(listOf("com.example.ComposableSingletons\$DialogListKt\$lambda-5\$1"), classes2)

        // Pass 3: Remove NEW_TOP -> no added $hr classes, dialog callers untouched!
        compiler.commitAppliedPatchesToDeviceStore()
        val res3 = compiler.compileAndDex(mapOf(appMod to listOf(srcFile)), File(tempDir, "dl_st3"))
        assertTrue(res3 is CompilationOutcome.Success)
        val classes3 = (res3 as CompilationOutcome.Success).classPayloads.map { it.className }
        assertTrue(classes3.none { it.contains("\$hr") }, "Expected no \$hr class added on revert, got $classes3")
        assertTrue("com.example.DialogListKt\$Dialog1\$1" !in classes3)
        assertTrue("com.example.DialogListKt\$Dialog2\$1" !in classes3)
        assertTrue("com.example.DialogListKt" in classes3)
    }

    @Test
    fun `inlined lambda gaining captured field and init param is renamed to hr class`() {
        val root = File(tempDir, "inlined-capture-proj").apply { mkdirs() }
        val uiDir = File(root, "core/ui").apply { mkdirs() }
        val srcFile = File(uiDir, "src/main/kotlin/com/example/NewsFeed.kt").apply {
            parentFile.mkdirs()
            writeText("package com.example\n")
        }
        val clsDir = File(uiDir, "build/tmp/kotlin-classes/debug/com/example").apply { mkdirs() }
        val uiMod = GradleModule(":core:ui", uiDir, ModuleType.ANDROID_LIBRARY)

        val inlinedName = "com/example/NewsFeedKt\$newsFeed\$\$inlined\$items\$default\$4"
        val inlinedFile = File(clsDir, "NewsFeedKt\$newsFeed\$\$inlined\$items\$default\$4.class")

        // Baseline: inlined lambda capturing 1 field ($items) with 1-arg <init>
        val baselineBytes = buildInlinedCaptureLambda(
            internalName = inlinedName,
            extraCompactField = false,
            bodyTag = "v1"
        )
        inlinedFile.writeBytes(baselineBytes)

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
                        // Pass 1: Add captured boolean $isCompact$inlined + 2-arg <init>
                        inlinedFile.writeBytes(
                            buildInlinedCaptureLambda(
                                internalName = inlinedName,
                                extraCompactField = true,
                                bodyTag = "v2"
                            )
                        )
                        inlinedFile.setLastModified(inlinedFile.lastModified() + bump)
                    }
                    2 -> {
                        // Pass 2: Body-only edit (same captured fields & <init>) -> must redefine $hr1 in place!
                        inlinedFile.writeBytes(
                            buildInlinedCaptureLambda(
                                internalName = inlinedName,
                                extraCompactField = true,
                                bodyTag = "v3"
                            )
                        )
                        inlinedFile.setLastModified(inlinedFile.lastModified() + bump)
                    }
                }
                return Result.success("BUILD SUCCESSFUL")
            }
        }

        val compiler = IncrementalDexCompiler(
            projectRoot = root,
            variant = "debug",
            commandRunner = runner,
            d8PathProvider = { "/mock/d8" }
        )
        compiler.snapshotModuleClasses(listOf(uiMod))

        // Pass 1: Captured field + <init> change -> renamed to ...$hr1 (added class, avoiding JVMTI_ERROR_62!)
        val res1 = compiler.compileAndDex(mapOf(uiMod to listOf(srcFile)), File(tempDir, "ic_st1"))
        assertTrue(res1 is CompilationOutcome.Success)
        val classes1 = (res1 as CompilationOutcome.Success).classPayloads.map { it.className }
        assertEquals(listOf("com.example.NewsFeedKt\$newsFeed\$\$inlined\$items\$default\$4\$hr1"), classes1)

        // Pass 2: Body-only edit -> redefines the existing ...$hr1 class in place (no $hr2!)
        compiler.commitAppliedPatchesToDeviceStore()
        val res2 = compiler.compileAndDex(mapOf(uiMod to listOf(srcFile)), File(tempDir, "ic_st2"))
        assertTrue(res2 is CompilationOutcome.Success)
        val classes2 = (res2 as CompilationOutcome.Success).classPayloads.map { it.className }
        assertEquals(listOf("com.example.NewsFeedKt\$newsFeed\$\$inlined\$items\$default\$4\$hr1"), classes2)
    }

    private fun buildInlinedCaptureLambda(
        internalName: String,
        extraCompactField: Boolean,
        bodyTag: String
    ): ByteArray {
        val cpEntries = mutableListOf<ByteArray>()
        val utf8Map = LinkedHashMap<String, Int>()
        val classMap = LinkedHashMap<String, Int>()

        fun addCp(bytes: ByteArray): Int {
            cpEntries.add(bytes)
            return cpEntries.size
        }
        fun u2Bytes(v: Int) = byteArrayOf(((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
        fun utf8(s: String): Int = utf8Map.getOrPut(s) {
            val b = s.toByteArray(Charsets.UTF_8)
            addCp(byteArrayOf(1) + u2Bytes(b.size) + b)
        }
        fun cls(internal: String): Int = classMap.getOrPut(internal) {
            addCp(byteArrayOf(7) + u2Bytes(utf8(internal)))
        }
        fun strConst(s: String): Int = addCp(byteArrayOf(8) + u2Bytes(utf8(s)))

        val thisCls = cls(internalName)
        val superCls = cls("kotlin/jvm/internal/Lambda")
        val codeUtf8 = utf8("Code")
        val initUtf8 = utf8("<init>")
        val initDescUtf8 = utf8(if (extraCompactField) "(Ljava/util/List;Z)V" else "(Ljava/util/List;)V")
        val invokeUtf8 = utf8("invoke")
        val invokeDescUtf8 = utf8("()Ljava/lang/String;")
        val itemsNameUtf8 = utf8("\$items")
        val itemsDescUtf8 = utf8("Ljava/util/List;")
        val compactNameUtf8 = if (extraCompactField) utf8("\$isCompact\$inlined") else 0
        val compactDescUtf8 = if (extraCompactField) utf8("Z") else 0
        val tagConstIdx = strConst(bodyTag)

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

        u4(0xCAFEBABE.toInt())
        u2(0)
        u2(52)
        u2(cpEntries.size + 1)
        cpEntries.forEach { out.write(it) }

        u2(0x0031) // public final super
        u2(thisCls)
        u2(superCls)
        u2(0)

        u2(if (extraCompactField) 2 else 1)
        u2(0x0012) // private final $items
        u2(itemsNameUtf8)
        u2(itemsDescUtf8)
        u2(0)
        if (extraCompactField) {
            u2(0x0012) // private final $isCompact$inlined
            u2(compactNameUtf8)
            u2(compactDescUtf8)
            u2(0)
        }

        u2(2) // <init> + invoke
        val initCode = byteArrayOf(0xB1.toByte())
        u2(0x0001)
        u2(initUtf8)
        u2(initDescUtf8)
        u2(1)
        u2(codeUtf8)
        u4(12 + initCode.size)
        u2(1)
        u2(3)
        u4(initCode.size)
        out.write(initCode)
        u2(0)
        u2(0)

        val invokeCode = byteArrayOf(0x12, tagConstIdx.toByte(), 0xB0.toByte())
        u2(0x0011)
        u2(invokeUtf8)
        u2(invokeDescUtf8)
        u2(1)
        u2(codeUtf8)
        u4(12 + invokeCode.size)
        u2(1)
        u2(1)
        u4(invokeCode.size)
        out.write(invokeCode)
        u2(0)
        u2(0)

        u2(0)
        return out.toByteArray()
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

    /**
     * Builds a Kotlin 2.1-style `ComposableSingletons$<File>Kt` class with:
     * - `public static final <holder> INSTANCE`
     * - static fields `(fieldName, fieldDesc)`
     * - instance getters `getLambda-N$app_debug() -> fieldDesc` doing `getstatic field; areturn`
     * - `<clinit>` initializing each field from `getstatic <targetLambda>.INSTANCE` + `putstatic field`
     */
    private fun buildRichComposableSingletonsClass(
        holderInternal: String,
        slots: List<Triple<String, String, String>>
    ): ByteArray {
        val cpEntries = mutableListOf<ByteArray>()
        val utf8Map = LinkedHashMap<String, Int>()
        val classMap = LinkedHashMap<String, Int>()
        val natMap = LinkedHashMap<Pair<Int, Int>, Int>()

        fun addCp(bytes: ByteArray): Int {
            cpEntries.add(bytes)
            return cpEntries.size
        }
        fun u2Bytes(v: Int) = byteArrayOf(((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
        fun utf8(s: String): Int = utf8Map.getOrPut(s) {
            val b = s.toByteArray(Charsets.UTF_8)
            addCp(byteArrayOf(1) + u2Bytes(b.size) + b)
        }
        fun cls(internal: String): Int = classMap.getOrPut(internal) {
            val idx = utf8(internal)
            addCp(byteArrayOf(7) + u2Bytes(idx))
        }
        fun nat(name: String, desc: String): Int {
            val key = utf8(name) to utf8(desc)
            return natMap.getOrPut(key) {
                addCp(byteArrayOf(12) + u2Bytes(key.first) + u2Bytes(key.second))
            }
        }
        fun fieldRef(owner: String, name: String, desc: String): Int =
            addCp(byteArrayOf(9) + u2Bytes(cls(owner)) + u2Bytes(nat(name, desc)))

        val thisCls = cls(holderInternal)
        val objCls = cls("java/lang/Object")
        val codeUtf8 = utf8("Code")
        val clinitUtf8 = utf8("<clinit>")
        val voidDescUtf8 = utf8("()V")
        val holderDesc = "L$holderInternal;"
        val instNameUtf8 = utf8("INSTANCE")
        val instDescUtf8 = utf8(holderDesc)

        data class BuiltSlot(
            val fieldNameIdx: Int,
            val fieldDescIdx: Int,
            val getterNameIdx: Int,
            val getterDescIdx: Int,
            val ownFieldRef: Int,
            val targetInstRef: Int
        )
        val builtSlots = slots.map { (fieldName, fieldDesc, targetLambda) ->
            val getterName = "get${fieldName.replaceFirstChar { it.uppercaseChar() }}\$app_debug"
            val getterDesc = "()$fieldDesc"
            BuiltSlot(
                fieldNameIdx = utf8(fieldName),
                fieldDescIdx = utf8(fieldDesc),
                getterNameIdx = utf8(getterName),
                getterDescIdx = utf8(getterDesc),
                ownFieldRef = fieldRef(holderInternal, fieldName, fieldDesc),
                targetInstRef = fieldRef(targetLambda, "INSTANCE", "L$targetLambda;")
            )
        }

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

        u4(0xCAFEBABE.toInt())
        u2(0)
        u2(52)
        u2(cpEntries.size + 1)
        cpEntries.forEach { out.write(it) }

        u2(0x0031) // public final super
        u2(thisCls)
        u2(objCls)
        u2(0) // interfaces

        // fields: INSTANCE + slots
        u2(1 + builtSlots.size)
        u2(0x0019) // public static final INSTANCE
        u2(instNameUtf8)
        u2(instDescUtf8)
        u2(0)
        for (s in builtSlots) {
            u2(0x0009) // public static
            u2(s.fieldNameIdx)
            u2(s.fieldDescIdx)
            u2(0)
        }

        // methods: <clinit> + getters
        u2(1 + builtSlots.size)
        val clinitCode = ByteArrayOutputStream()
        for (s in builtSlots) {
            clinitCode.write(0xB2) // getstatic target.INSTANCE
            clinitCode.write((s.targetInstRef ushr 8) and 0xFF)
            clinitCode.write(s.targetInstRef and 0xFF)
            clinitCode.write(0xB3) // putstatic this.lambda-N
            clinitCode.write((s.ownFieldRef ushr 8) and 0xFF)
            clinitCode.write(s.ownFieldRef and 0xFF)
        }
        clinitCode.write(0xB1) // return
        val clinitBytes = clinitCode.toByteArray()
        u2(0x0008) // static <clinit>
        u2(clinitUtf8)
        u2(voidDescUtf8)
        u2(1)
        u2(codeUtf8)
        u4(12 + clinitBytes.size)
        u2(2)
        u2(1)
        u4(clinitBytes.size)
        out.write(clinitBytes)
        u2(0)
        u2(0)

        for (s in builtSlots) {
            val getterCode = byteArrayOf(
                0xB2.toByte(),
                ((s.ownFieldRef ushr 8) and 0xFF).toByte(),
                (s.ownFieldRef and 0xFF).toByte(),
                0xB0.toByte() // areturn
            )
            u2(0x0011) // public final
            u2(s.getterNameIdx)
            u2(s.getterDescIdx)
            u2(1)
            u2(codeUtf8)
            u4(12 + getterCode.size)
            u2(2)
            u2(1)
            u4(getterCode.size)
            out.write(getterCode)
            u2(0)
            u2(0)
        }

        u2(0) // class attributes
        return out.toByteArray()
    }

    /**
     * Builds a class (either screen Kt or dialog inner lambda) that invokes `holderInternal.INSTANCE.<getter>()`.
     */
    private fun buildSingletonCallerClass(
        internalName: String,
        holderInternal: String,
        getterCalls: List<Pair<String, String>>
    ): ByteArray {
        val cpEntries = mutableListOf<ByteArray>()
        val utf8Map = LinkedHashMap<String, Int>()
        val classMap = LinkedHashMap<String, Int>()
        val natMap = LinkedHashMap<Pair<Int, Int>, Int>()

        fun addCp(bytes: ByteArray): Int {
            cpEntries.add(bytes)
            return cpEntries.size
        }
        fun u2Bytes(v: Int) = byteArrayOf(((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
        fun utf8(s: String): Int = utf8Map.getOrPut(s) {
            val b = s.toByteArray(Charsets.UTF_8)
            addCp(byteArrayOf(1) + u2Bytes(b.size) + b)
        }
        fun cls(internal: String): Int = classMap.getOrPut(internal) {
            val idx = utf8(internal)
            addCp(byteArrayOf(7) + u2Bytes(idx))
        }
        fun nat(name: String, desc: String): Int {
            val key = utf8(name) to utf8(desc)
            return natMap.getOrPut(key) {
                addCp(byteArrayOf(12) + u2Bytes(key.first) + u2Bytes(key.second))
            }
        }
        fun fieldRef(owner: String, name: String, desc: String): Int =
            addCp(byteArrayOf(9) + u2Bytes(cls(owner)) + u2Bytes(nat(name, desc)))
        fun methodRef(owner: String, name: String, desc: String): Int =
            addCp(byteArrayOf(10) + u2Bytes(cls(owner)) + u2Bytes(nat(name, desc)))

        val thisCls = cls(internalName)
        val objCls = cls("java/lang/Object")
        val codeUtf8 = utf8("Code")
        val invokeUtf8 = utf8("render")
        val voidDescUtf8 = utf8("()V")
        val holderInstRef = fieldRef(holderInternal, "INSTANCE", "L$holderInternal;")
        val callRefs = getterCalls.map { (name, desc) -> methodRef(holderInternal, name, desc) }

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

        u4(0xCAFEBABE.toInt())
        u2(0)
        u2(52)
        u2(cpEntries.size + 1)
        cpEntries.forEach { out.write(it) }

        u2(0x0021)
        u2(thisCls)
        u2(objCls)
        u2(0)
        u2(0) // fields
        u2(1) // 1 method: render()V
        val code = ByteArrayOutputStream()
        for (mRef in callRefs) {
            code.write(0xB2) // getstatic holder.INSTANCE
            code.write((holderInstRef ushr 8) and 0xFF)
            code.write(holderInstRef and 0xFF)
            code.write(0xB6) // invokevirtual holder.getLambda-N$app_debug()
            code.write((mRef ushr 8) and 0xFF)
            code.write(mRef and 0xFF)
            code.write(0x57) // pop
        }
        code.write(0xB1) // return
        val codeBytes = code.toByteArray()
        u2(0x0009)
        u2(invokeUtf8)
        u2(voidDescUtf8)
        u2(1)
        u2(codeUtf8)
        u4(12 + codeBytes.size)
        u2(2)
        u2(1)
        u4(codeBytes.size)
        out.write(codeBytes)
        u2(0)
        u2(0)
        u2(0)
        return out.toByteArray()
    }
}
