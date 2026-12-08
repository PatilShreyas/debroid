package dev.shreyaspatil.debroid.hotreload

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class HotReloadModelsTest {

    @Test
    fun `HotReloadEvent formats deterministic plain text lines`() {
        val watching = HotReloadEvent.Watching(
            appId = "com.example.app",
            pid = 14230,
            moduleCount = 42,
            intervalMs = 1000L
        )
        assertEquals(
            "[WATCHING] app=com.example.app pid=14230 modules=42 interval=1000ms",
            watching.formatPlainText()
        )

        val reloading = HotReloadEvent.Reloading(
            modules = listOf(":feature:home"),
            files = listOf("HomeScreen.kt")
        )
        assertEquals(
            "[RELOADING] modules=[:feature:home] files=[HomeScreen.kt]",
            reloading.formatPlainText()
        )

        val reloaded = HotReloadEvent.Reloaded(
            mode = ReloadMode.JVMTI_HOT_SWAP,
            redefinedCount = 2,
            newClassesCount = 1,
            uiRefresh = UiRefreshMode.COMPOSE_HOT_RELOAD,
            durationMs = 840L,
            recomposedCount = 1,
            stateResetCount = 0,
            staticsRerunCount = 0
        )
        assertEquals(
            "[RELOADED] mode=JVMTI_HOT_SWAP redefined=2 added=1 ui=COMPOSE_HOT_RELOAD " +
                "recomposed=1 state_reset=0 statics_rerun=0 duration=840ms",
            reloaded.formatPlainText()
        )

        val unchanged = HotReloadEvent.Unchanged(files = listOf("HomeScreen.kt"))
        assertEquals("[UNCHANGED] files=[HomeScreen.kt]", unchanged.formatPlainText())

        val compileError = HotReloadEvent.CompileError(
            module = ":feature:home",
            diagnostic = "HomeScreen.kt:42:17 Unresolved reference 'foo'"
        )
        assertEquals(
            "[COMPILE_ERROR] module=:feature:home HomeScreen.kt:42:17 Unresolved reference 'foo'",
            compileError.formatPlainText()
        )

        val runtimeError = HotReloadEvent.RuntimeError(
            error = "IllegalStateException: Boom (HomeScreen.kt:45)"
        )
        assertEquals(
            "[RUNTIME_ERROR] recovered IllegalStateException: Boom (HomeScreen.kt:45)",
            runtimeError.formatPlainText()
        )

        val crashedError = HotReloadEvent.RuntimeError(
            error = "NullPointerException: dead (HomeScreen.kt:99)",
            kind = RuntimeErrorKind.CRASHED,
            willReapplyOnRelaunch = true
        )
        assertEquals(
            "[RUNTIME_ERROR] crashed (watcher will reapply edits on relaunch) " +
                "NullPointerException: dead (HomeScreen.kt:99)",
            crashedError.formatPlainText()
        )

        val fallback = HotReloadEvent.FallbackReinstall(
            reason = "RESOURCE_CHANGE",
            files = listOf("activity_main.xml"),
            durationMs = 4120L
        )
        assertEquals(
            "[FALLBACK_REINSTALL] reason=RESOURCE_CHANGE files=[activity_main.xml] duration=4120ms",
            fallback.formatPlainText()
        )

        val error = HotReloadEvent.Error(
            code = "APP_NOT_RUNNING",
            message = "Process for com.example.app is not running"
        )
        assertEquals(
            "[ERROR] code=APP_NOT_RUNNING message=Process for com.example.app is not running",
            error.formatPlainText()
        )

        val stopped = HotReloadEvent.Stopped(appId = "com.example.app")
        assertEquals(
            "[STOPPED] app=com.example.app",
            stopped.formatPlainText()
        )

        val watchingWithTimings = HotReloadEvent.Watching(
            appId = "com.example.app",
            pid = 14230,
            moduleCount = 81,
            intervalMs = 300L,
            startupTimings = StartupPhaseTimings(scanMs = 120, snapshotMs = 45, warmupMs = 18)
        )
        assertEquals(
            "[WATCHING] app=com.example.app pid=14230 modules=81 interval=300ms scan=120 snapshot=45 warmup=18",
            watchingWithTimings.formatPlainText()
        )

        val reloadedWithPhases = HotReloadEvent.Reloaded(
            mode = ReloadMode.JVMTI_HOT_SWAP,
            redefinedCount = 1,
            newClassesCount = 0,
            uiRefresh = UiRefreshMode.COMPOSE_HOT_RELOAD,
            durationMs = 1840L,
            phaseTimings = ReloadPhaseTimings(
                compileMs = 620,
                dependentsMs = 0,
                diffMs = 40,
                dexMs = 310,
                pushMs = 380,
                applyMs = 490
            )
        )
        assertEquals(
            "[RELOADED] mode=JVMTI_HOT_SWAP redefined=1 added=0 ui=COMPOSE_HOT_RELOAD " +
                "recomposed=0 state_reset=0 statics_rerun=0 duration=1840ms " +
                "compile=620 dependents=0 diff=40 dex=310 push=380 apply=490",
            reloadedWithPhases.formatPlainText()
        )

        val compileErrTimed = HotReloadEvent.CompileError(
            module = ":app",
            diagnostic = "Main.kt:10:5 Unresolved reference 'x'",
            compileMs = 315L
        )
        assertEquals(
            "[COMPILE_ERROR] module=:app compile=315 Main.kt:10:5 Unresolved reference 'x'",
            compileErrTimed.formatPlainText()
        )

        val fallbackTimed = HotReloadEvent.FallbackReinstall(
            reason = "RESOURCE_CHANGE",
            files = listOf("strings.xml"),
            durationMs = 4120L,
            gradleInstallMs = 3890L
        )
        assertEquals(
            "[FALLBACK_REINSTALL] reason=RESOURCE_CHANGE files=[strings.xml] duration=4120ms gradle_install=3890",
            fallbackTimed.formatPlainText()
        )
    }

    @Test
    fun `DetectedChanges reports empty and non-empty states accurately`() {
        val empty = DetectedChanges(emptyMap(), emptyList())
        assertTrue(empty.isEmpty())

        val module = GradleModule(":app", File("/tmp/app"), ModuleType.ANDROID_APP)
        val nonEmpty = DetectedChanges(mapOf(module to listOf(File("/tmp/app/Main.kt"))), emptyList())
        assertFalse(nonEmpty.isEmpty())
    }
}
