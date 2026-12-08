package dev.shreyaspatil.debroid.hotreload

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

class HotReloadPerformancePipelineTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `KotlinCompileArgsRecorder parses logged args and restores baseline class dirs`() {
        val projectRoot = File(tempDir, "proj").apply { mkdirs() }
        File(projectRoot, "settings.gradle.kts").writeText("include(\":app\")")
        val modDir = File(projectRoot, "feature-store/store").apply { mkdirs() }
        File(modDir, "build.gradle.kts").writeText("plugins { id(\"com.android.library\") }")

        val fakePluginJar = File(tempDir, "kotlin-compose-compiler-plugin-embeddable-2.3.20.jar").apply {
            writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
        }
        val fakeAndroidJar = File(tempDir, "android.jar").apply {
            writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
        }

        val classesDir = File(
            modDir,
            "build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"
        ).apply { mkdirs() }
        val existingClassFile = File(classesDir, "com/example/StoreScreenKt.class").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3, 4))
            setLastModified(1_700_000_000_000L)
        }

        val module = GradleModule(
            gradlePath = ":feature:store",
            moduleDir = modDir,
            type = ModuleType.ANDROID_LIBRARY,
            includedBuildRoot = File(projectRoot, "feature-store"),
            localGradlePath = ":store"
        )

        val runner = object : CommandRunner {
            override fun runCommand(command: List<String>, timeoutSeconds: Long): Result<String> {
                assertTrue(command.size >= 3 && command[2] == "--rerun")
                // Simulate Gradle --rerun overwriting StoreScreenKt.class and adding ExtraNew.class
                existingClassFile.writeBytes(byteArrayOf(9, 9, 9))
                File(classesDir, "com/example/ExtraNew.class").writeBytes(byteArrayOf(7, 7))
                val logOutput = """
                    > Task :store:compileDebugKotlin
                    w: Kotlin compiler args: -classpath ${fakeAndroidJar.absolutePath} -d ${classesDir.absolutePath} -jvm-target 17 -module-name store -no-stdlib -Xplugin=${fakePluginJar.absolutePath} -P plugin:androidx.compose.compiler.plugins.kotlin:sourceInformation=true -Xfriend-paths=/tmp/friendA,/tmp/friendB /src/StoreScreen.kt /src/Gen.java
                """.trimIndent()
                return Result.success(logOutput)
            }
        }

        val registryDir = File(tempDir, "registry")
        val recorded = KotlinCompileArgsRecorder.getOrRecord(
            projectRoot = projectRoot,
            module = module,
            modVariant = "debug",
            taskName = "compileDebugKotlin",
            classOutputDirsToPreserve = listOf(classesDir),
            gradleBin = "gradlew",
            gradleConfig = GradleExecutionConfig(),
            commandRunner = runner,
            registryDir = registryDir
        )

        assertNotNull(recorded)
        assertEquals("2.3.20", recorded!!.kotlinVersion)
        assertEquals(listOf(fakeAndroidJar.absolutePath), recorded.classpathEntries)
        assertEquals(listOf("/tmp/friendA", "/tmp/friendB"), recorded.friendPaths)
        assertTrue(recorded.compilerFlags.contains("-jvm-target"))
        assertTrue(recorded.compilerFlags.contains("17"))
        assertTrue(recorded.compilerFlags.none { it.endsWith(".kt") || it.endsWith(".java") })
        assertFalse("-d" in recorded.compilerFlags)

        // Verify baseline class directory was restored byte-for-byte and ExtraNew.class removed!
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), existingClassFile.readBytes())
        assertEquals(1_700_000_000_000L, existingClassFile.lastModified())
        assertFalse(File(classesDir, "com/example/ExtraNew.class").exists())

        // Verify disk cache hit works without invoking Gradle again
        val cached = KotlinCompileArgsRecorder.tryLoadCached(
            projectRoot = projectRoot,
            module = module,
            taskName = "compileDebugKotlin",
            gradleConfig = GradleExecutionConfig(),
            registryDir = registryDir
        )
        assertNotNull(cached)
        assertEquals("2.3.20", cached!!.kotlinVersion)

        KotlinCompileArgsRecorder.clearProjectCache(projectRoot, registryDir)
        val afterClear = KotlinCompileArgsRecorder.tryLoadCached(
            projectRoot = projectRoot,
            module = module,
            taskName = "compileDebugKotlin",
            gradleConfig = GradleExecutionConfig(),
            registryDir = registryDir
        )
        assertEquals(null, afterClear)
    }

    @Test
    fun `BytecodeDependentFinder skips body-only edits and pinpoints callers on signature or const changes`() {
        val coreDir = File(tempDir, "core").apply { mkdirs() }
        val appDir = File(tempDir, "app").apply { mkdirs() }
        val cardKt = File(coreDir, "src/main/kotlin/com/example/core/Card.kt").apply {
            parentFile.mkdirs()
            writeText("package com.example.core\nconst val BADGE = \"V1\"\nfun Card(title: String) = title")
        }
        val callerKt = File(appDir, "src/main/kotlin/com/example/app/HomeScreen.kt").apply {
            parentFile.mkdirs()
            writeText("package com.example.app\nfun Home() = com.example.core.Card(\"hi\")")
        }
        val constCallerKt = File(appDir, "src/main/kotlin/com/example/app/Banner.kt").apply {
            parentFile.mkdirs()
            writeText("package com.example.app\nfun Banner() = com.example.core.BADGE")
        }
        val unrelatedKt = File(appDir, "src/main/kotlin/com/example/app/Settings.kt").apply {
            parentFile.mkdirs()
            writeText("package com.example.app\nfun Settings() = 123")
        }
        assertTrue(unrelatedKt.isFile)

        val coreMod = GradleModule(":core", coreDir, ModuleType.ANDROID_LIBRARY)
        val appMod = GradleModule(":app", appDir, ModuleType.ANDROID_APP, dependencies = setOf(":core"))

        val cardV1 = buildSimpleMethodClass("com/example/core/CardKt", "Card", "(Ljava/lang/String;)I", "Card.kt", 1)
        val cardV1BodyEdit = buildSimpleMethodClass(
            "com/example/core/CardKt",
            "Card",
            "(Ljava/lang/String;)I",
            "Card.kt",
            2
        )
        val cardV2NewParam = buildSimpleMethodClass(
            "com/example/core/CardKt",
            "Card",
            "(Ljava/lang/String;I)I",
            "Card.kt",
            2
        )

        // 1. Body-only edit -> outbound impact is EMPTY!
        val bodyImpact = ClassBytecodeAnalyzer.extractOutboundImpact(cardV1, cardV1BodyEdit)
        assertTrue(bodyImpact.isEmpty())

        // 2. Signature change -> outbound impact contains ("com/example/core/CardKt", "Card")
        val sigImpact = ClassBytecodeAnalyzer.extractOutboundImpact(cardV1, cardV2NewParam)
        assertFalse(sigImpact.isEmpty())
        assertTrue(("com/example/core/CardKt" to "Card") in sigImpact.changedMembers)

        val homeCallerClass = buildCallerClass(
            thisInternal = "com/example/app/HomeScreenKt",
            sourceFile = "HomeScreen.kt",
            calleeOwner = "com/example/core/CardKt",
            calleeName = "Card",
            calleeDesc = "(Ljava/lang/String;)I"
        )
        val settingsClass = buildSimpleMethodClass(
            "com/example/app/SettingsKt",
            "Settings",
            "()I",
            "Settings.kt",
            1
        )

        val combinedImpact = sigImpact.copy(changedConstNames = setOf("BADGE"))
        val batches = BytecodeDependentFinder.findAffectedSourceFiles(
            impacts = listOf(BytecodeDependentFinder.TriggeredImpact("Card.kt", combinedImpact)),
            watchedModules = listOf(coreMod, appMod),
            alreadyEditedFiles = setOf(cardKt),
            classBytesForModule = { mod ->
                if (mod.gradlePath == ":app") {
                    mapOf(
                        "com.example.app.HomeScreenKt" to homeCallerClass,
                        "com.example.app.SettingsKt" to settingsClass
                    )
                } else {
                    emptyMap()
                }
            }
        )

        assertEquals(1, batches.size)
        val appBatch = batches.single()
        assertEquals(":app", appBatch.module.gradlePath)
        assertEquals(
            setOf(callerKt.canonicalFile, constCallerKt.canonicalFile),
            appBatch.filesWithReasons.keys
        )
        assertTrue(appBatch.formatFileDescriptions().contains("HomeScreen.kt (uses what Card.kt changed)"))
        assertTrue(appBatch.formatFileDescriptions().contains("Banner.kt (uses what Card.kt changed)"))
    }

    @Test
    fun `filterReachableForApp prunes sibling apps benchmarks and unreachable test modules`() {
        val root = File(tempDir, "multi").apply { mkdirs() }
        val appMod = GradleModule(
            gradlePath = ":app",
            moduleDir = File(root, "app").apply { mkdirs() },
            type = ModuleType.ANDROID_APP,
            dependencies = setOf(":feature:feed")
        )
        val catalogAppMod = GradleModule(
            gradlePath = ":app-catalog",
            moduleDir = File(root, "app-catalog").apply { mkdirs() },
            type = ModuleType.ANDROID_APP,
            dependencies = setOf(":core:ui")
        )
        val feedMod = GradleModule(
            gradlePath = ":feature:feed",
            moduleDir = File(root, "feature/feed").apply { mkdirs() },
            type = ModuleType.ANDROID_LIBRARY,
            dependencies = setOf(":core:model")
        )
        val modelMod = GradleModule(
            gradlePath = ":core:model",
            moduleDir = File(root, "core/model").apply { mkdirs() },
            type = ModuleType.KOTLIN_JVM
        )
        val uiMod = GradleModule(
            gradlePath = ":core:ui",
            moduleDir = File(root, "core/ui").apply { mkdirs() },
            type = ModuleType.ANDROID_LIBRARY
        )
        val unusedBenchMod = GradleModule(
            gradlePath = ":benchmarks",
            moduleDir = File(root, "benchmarks").apply { mkdirs() },
            type = ModuleType.ANDROID_LIBRARY
        )

        val fullLayout = GradleProjectLayout(
            rootDir = root,
            modules = listOf(appMod, catalogAppMod, feedMod, modelMod, uiMod, unusedBenchMod)
        )
        val cpEntryFromConventionPlugin = File(
            uiMod.moduleDir,
            "build/intermediates/compile_library_classes_jar/debug/classes.jar"
        ).absolutePath

        val reachable = fullLayout.filterReachableForApp(
            appId = "com.example.app",
            appClasspathEntries = listOf(cpEntryFromConventionPlugin)
        )
        assertEquals(
            setOf(":app", ":feature:feed", ":core:model", ":core:ui"),
            reachable.modules.map { it.gradlePath }.toSet()
        )
    }

    @Test
    fun `AppD8Resolver parses D8 marker from dex and matches Version class inside R8 or builder jar`() {
        val sampleDex = "dex\n039\u0000...~~D8{\"backend\":\"dex\",\"min-api\":24,\"version\":\"8.13.19\"}..."
            .toByteArray(Charsets.US_ASCII)
        val marker = AppD8Resolver.parseD8MarkerFromDexBytes(sampleDex)
        assertNotNull(marker)

        val fakeGradleHome = File(tempDir, "gradle-home")
        val builderJar = File(
            fakeGradleHome,
            "caches/modules-2/files-2.1/com.android.tools.build/builder/8.13.0/hash/builder-8.13.0.jar"
        ).apply { parentFile.mkdirs() }
        ZipOutputStream(builderJar.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("com/android/tools/r8/D8.class"))
            zos.write(buildSimpleMethodClass("com/android/tools/r8/D8", "main", "()I", "D8.java", 0))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("com/android/tools/r8/Version.class"))
            zos.write(buildVersionClassWithLabel("8.13.19"))
            zos.closeEntry()
        }
        assertEquals("8.13.19", AppD8Resolver.readR8VersionFromJar(builderJar))

        val appDir = File(tempDir, "d8-app").apply { mkdirs() }
        File(appDir, "build/intermediates/dex/debug/mergeProjectDexDebug/0").apply {
            mkdirs()
            File(this, "classes.dex").writeBytes(sampleDex)
        }
        val appMod = GradleModule(":app", appDir, ModuleType.ANDROID_APP)
        val resolved = AppD8Resolver.resolve(
            modules = listOf(appMod),
            resolveVariant = { "debug" },
            fallbackD8Executable = "/nonexistent/d8",
            gradleUserHome = fakeGradleHome
        )
        assertNotNull(resolved)
        assertEquals(builderJar, resolved!!.d8Jar)
        assertEquals("8.13.19", resolved.d8Version)
        assertEquals(24, resolved.apkMinApi)
    }

    @Test
    fun `synthetic lambda and backport markers preserve DEX string_ids lexicographical ordering`() {
        for (token in listOf("000", "9ZZ", "A01", "ZZZ")) {
            val backport5 = "${token}AZ"
            val sortedBefore = listOf(
                "Lcom/example/Foo\$\$ExternalSyntheticBackport0;",
                "Lcom/example/Foo\$\$ExternalSyntheticLambda0;",
                "Lcom/example/Foo\$\$ExternalSyntheticOutline0;",
                "Lcom/android/tools/r8/annotations/SynthesizedClass"
            ).sorted()
            val transformed = sortedBefore.map { s ->
                s.replace("\$\$ExternalSyntheticLambda", "\$\$ExternalSyntheticLam$token")
                    .replace("\$\$ExternalSyntheticBackport", "\$\$ExternalSyntheticBac$backport5")
                    .replace(
                        "Lcom/android/tools/r8/annotations/SynthesizedClass",
                        "Lcom/android/tools/r8/annotations/SynthesizedClas_"
                    )
            }
            assertEquals(transformed.sorted(), transformed, "DEX string_ids order broken for token=$token")
            for (i in sortedBefore.indices) {
                assertEquals(sortedBefore[i].length, transformed[i].length)
            }
        }
    }

    @Test
    fun `composite includeBuild Maven coordinates and mid-session build config edits are tracked`() {
        val root = File(tempDir, "composite-track").apply { mkdirs() }
        File(root, "settings.gradle.kts").writeText(
            """
            include(":app")
            includeBuild("feature-catalog") { name = "catalog-ui" }
            includeBuild("core-domain")
            """.trimIndent()
        )
        val versionsToml = File(root, "gradle/libs.versions.toml").apply {
            parentFile.mkdirs()
            writeText("[versions]\nkotlin = \"2.3.20\"\n")
        }
        val appDir = File(root, "app").apply { mkdirs() }
        File(appDir, "build.gradle.kts").writeText(
            """
            plugins { id("com.android.application") }
            android { defaultConfig { applicationId = "com.example.composite" } }
            dependencies { implementation("com.example.feature:catalog") }
            """.trimIndent()
        )
        val catRoot = File(root, "feature-catalog").apply { mkdirs() }
        File(catRoot, "settings.gradle.kts").writeText("include(\":catalog\")")
        val catDir = File(catRoot, "catalog").apply { mkdirs() }
        File(catDir, "build.gradle.kts").writeText(
            """
            plugins { id("com.android.library") }
            group = "com.example.feature"
            dependencies { implementation("com.example.core:pricing") }
            """.trimIndent()
        )
        val coreRoot = File(root, "core-domain").apply { mkdirs() }
        File(coreRoot, "settings.gradle.kts").writeText("include(\":pricing\", \":unused\")")
        val pricingDir = File(coreRoot, "pricing").apply { mkdirs() }
        File(pricingDir, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\ngroup = \"com.example.core\"")
        val unusedDir = File(coreRoot, "unused").apply { mkdirs() }
        File(unusedDir, "build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\ngroup = \"com.example.core\"")

        val fullLayout = GradleProjectScanner.scan(root)
        val reachable = fullLayout.filterReachableForApp("com.example.composite")
        assertEquals(
            setOf(":app", ":catalog-ui:catalog", ":core-domain:pricing"),
            reachable.modules.map { it.gradlePath }.toSet()
        )

        SourceChangeTracker(reachable).use { tracker ->
            tracker.initializeBaseline()
            versionsToml.writeText("[versions]\nkotlin = \"2.3.21\"\n")
            versionsToml.setLastModified(versionsToml.lastModified() + 5_000L)
            val detected = tracker.pollChanges()
            assertTrue(detected.resourceFiles.any { SourceChangeTracker.isBuildConfigurationFile(it) })
        }
    }

    private fun buildVersionClassWithLabel(versionLabel: String): ByteArray {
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
        val utf8s = listOf("com/android/tools/r8/Version", "java/lang/Object", versionLabel)
        u4(0xCAFEBABE.toInt())
        u2(0)
        u2(52)
        u2(6)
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
        u2(4)
        u2(5)
        u2(0)
        u2(0)
        u2(0)
        u2(0)
        return out.toByteArray()
    }

    private fun buildSimpleMethodClass(
        internalName: String,
        methodName: String,
        methodDesc: String,
        sourceFile: String,
        returnConst: Int
    ): ByteArray {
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
        val utf8s = listOf(internalName, "java/lang/Object", "Code", methodName, methodDesc, "SourceFile", sourceFile)
        u4(0xCAFEBABE.toInt())
        u2(0)
        u2(52)
        u2(10)
        for (s in utf8s) {
            val b = s.toByteArray(Charsets.UTF_8)
            out.write(1)
            u2(b.size)
            out.write(b)
        }
        out.write(7)
        u2(1) // #8 this
        out.write(7)
        u2(2) // #9 super
        u2(0x0021)
        u2(8)
        u2(9)
        u2(0)
        u2(0)
        u2(1)
        u2(0x0009)
        u2(4)
        u2(5)
        u2(1)
        val codeBytes = byteArrayOf(0x10, returnConst.toByte(), 0xAC.toByte())
        u2(3)
        u4(12 + codeBytes.size)
        u2(1)
        u2(2)
        u4(codeBytes.size)
        out.write(codeBytes)
        u2(0)
        u2(0)
        u2(1) // 1 class attribute: SourceFile
        u2(6)
        u4(2)
        u2(7)
        return out.toByteArray()
    }

    @Suppress("LongParameterList")
    private fun buildCallerClass(
        thisInternal: String,
        sourceFile: String,
        calleeOwner: String,
        calleeName: String,
        calleeDesc: String
    ): ByteArray {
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
            thisInternal, // 1
            "java/lang/Object", // 2
            calleeOwner, // 3
            "Code", // 4
            "call", // 5
            "()V", // 6
            calleeName, // 7
            calleeDesc, // 8
            "SourceFile", // 9
            sourceFile // 10
        )
        u4(0xCAFEBABE.toInt())
        u2(0)
        u2(52)
        u2(16)
        for (s in utf8s) {
            val b = s.toByteArray(Charsets.UTF_8)
            out.write(1)
            u2(b.size)
            out.write(b)
        }
        out.write(7)
        u2(1) // #11 this
        out.write(7)
        u2(2) // #12 Object
        out.write(7)
        u2(3) // #13 calleeOwner
        out.write(12)
        u2(7)
        u2(8) // #14 NameAndType
        out.write(10)
        u2(13)
        u2(14) // #15 Methodref
        u2(0x0021)
        u2(11)
        u2(12)
        u2(0)
        u2(0)
        u2(1)
        u2(0x0009)
        u2(5)
        u2(6)
        u2(1)
        val codeBytes = byteArrayOf(0x01, 0xB8.toByte(), 0x00, 15, 0x57, 0xB1.toByte())
        u2(4)
        u4(12 + codeBytes.size)
        u2(2)
        u2(1)
        u4(codeBytes.size)
        out.write(codeBytes)
        u2(0)
        u2(0)
        u2(1)
        u2(9)
        u4(2)
        u2(10)
        return out.toByteArray()
    }
}
