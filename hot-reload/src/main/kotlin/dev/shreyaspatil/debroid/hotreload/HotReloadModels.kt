package dev.shreyaspatil.debroid.hotreload

import java.io.File

enum class ModuleType {
    ANDROID_APP,
    ANDROID_LIBRARY,
    KOTLIN_JVM
}

data class GradleModule(
    val gradlePath: String,
    val moduleDir: File,
    val type: ModuleType,
    val dependencies: Set<String> = emptySet(),
    val includedBuildRoot: File? = null,
    val localGradlePath: String = gradlePath
)

data class DetectedChanges(
    val codeChangesByModule: Map<GradleModule, List<File>>,
    val resourceFiles: List<File>
) {
    fun isEmpty(): Boolean = codeChangesByModule.isEmpty() && resourceFiles.isEmpty()
}

data class StaticFieldUpdate(
    val className: String,
    val fieldName: String,
    val descriptor: String,
    val value: String
)

data class ClassDexPayload(
    val className: String,
    val dexFile: File,
    val reinitClinit: Boolean = false,
    val resetScopeKeys: Set<Int> = emptySet(),
    val resetScope: Boolean = false,
    val changedScopeKeys: Set<Int> = emptySet(),
    val invalidateAllClassScopes: Boolean = true,
    val staticFieldUpdates: List<StaticFieldUpdate> = emptyList()
)

data class StartupPhaseTimings(
    val scanMs: Long = 0L,
    val snapshotMs: Long = 0L,
    val warmupMs: Long = 0L
)

data class ReloadPhaseTimings(
    val compileMs: Long = 0L,
    val dependentsMs: Long = 0L,
    val diffMs: Long = 0L,
    val dexMs: Long = 0L,
    val pushMs: Long = 0L,
    val applyMs: Long = 0L
) {
    fun formatSuffix(): String =
        " compile=$compileMs dependents=$dependentsMs diff=$diffMs dex=$dexMs push=$pushMs apply=$applyMs"
}

sealed class CompilationOutcome {
    data class Success(
        val classPayloads: List<ClassDexPayload>,
        val combinedDexFile: File?,
        val compileMs: Long = 0L,
        val dependentsMs: Long = 0L,
        val diffMs: Long = 0L,
        val dexMs: Long = 0L
    ) : CompilationOutcome()

    data class StructuralIncompatible(
        val reason: String,
        val compileMs: Long = 0L,
        val diffMs: Long = 0L
    ) : CompilationOutcome()

    data class Failure(
        val module: String,
        val diagnostic: String,
        val compileMs: Long = 0L
    ) : CompilationOutcome()
}

enum class ReloadMode {
    JVMTI_HOT_SWAP,
    JVMTI_STRUCTURAL_SWAP,
    FALLBACK_INSTALL
}

enum class UiRefreshMode {
    COMPOSE_HOT_RELOAD,
    ACTIVITY_RECREATE,
    APP_RESTART,
    NONE
}

sealed class AgentExecutionResult {
    data class Success(
        val mode: ReloadMode,
        val redefinedCount: Int,
        val newClassesCount: Int,
        val uiRefresh: UiRefreshMode,
        val runtimeError: String? = null,
        val pushMs: Long = 0L,
        val applyMs: Long = 0L
    ) : AgentExecutionResult()

    data class StructuralIncompatible(
        val reason: String,
        val pushMs: Long = 0L,
        val applyMs: Long = 0L
    ) : AgentExecutionResult()

    data class Error(
        val code: String,
        val message: String,
        val pushMs: Long = 0L,
        val applyMs: Long = 0L
    ) : AgentExecutionResult()
}

sealed class HotReloadEvent {
    abstract fun formatPlainText(): String

    data class Watching(
        val appId: String,
        val pid: Int,
        val moduleCount: Int,
        val intervalMs: Long,
        val startupTimings: StartupPhaseTimings? = null
    ) : HotReloadEvent() {
        override fun formatPlainText(): String {
            val base = "[WATCHING] app=$appId pid=$pid modules=$moduleCount interval=${intervalMs}ms"
            val st = startupTimings ?: return base
            return "$base scan=${st.scanMs} snapshot=${st.snapshotMs} warmup=${st.warmupMs}"
        }
    }

    data class Reloading(
        val modules: List<String>,
        val files: List<String>
    ) : HotReloadEvent() {
        override fun formatPlainText(): String =
            "[RELOADING] modules=[${modules.joinToString(", ")}] files=[${files.joinToString(", ")}]"
    }

    data class Reloaded(
        val mode: ReloadMode,
        val redefinedCount: Int,
        val newClassesCount: Int,
        val uiRefresh: UiRefreshMode,
        val durationMs: Long,
        val phaseTimings: ReloadPhaseTimings? = null
    ) : HotReloadEvent() {
        override fun formatPlainText(): String {
            val base = "[RELOADED] mode=${mode.name} classes=$redefinedCount new_classes=$newClassesCount " +
                "ui=${uiRefresh.name} duration=${durationMs}ms"
            return if (phaseTimings != null) base + phaseTimings.formatSuffix() else base
        }
    }

    data class CompileError(
        val module: String,
        val diagnostic: String,
        val compileMs: Long? = null
    ) : HotReloadEvent() {
        override fun formatPlainText(): String {
            val timingPart = if (compileMs != null) " compile=$compileMs" else ""
            return "[COMPILE_ERROR] module=$module$timingPart $diagnostic"
        }
    }

    data class RuntimeError(
        val error: String
    ) : HotReloadEvent() {
        override fun formatPlainText(): String =
            "[RUNTIME_ERROR] $error"
    }

    data class FallbackReinstall(
        val reason: String,
        val files: List<String>,
        val durationMs: Long,
        val gradleInstallMs: Long? = null
    ) : HotReloadEvent() {
        override fun formatPlainText(): String {
            val joinedFiles = files.joinToString(", ")
            val base = "[FALLBACK_REINSTALL] reason=$reason files=[$joinedFiles] duration=${durationMs}ms"
            return if (gradleInstallMs != null) "$base gradle_install=$gradleInstallMs" else base
        }
    }

    data class Error(
        val code: String,
        val message: String
    ) : HotReloadEvent() {
        override fun formatPlainText(): String =
            "[ERROR] code=$code message=$message"
    }

    data class Stopped(
        val appId: String
    ) : HotReloadEvent() {
        override fun formatPlainText(): String =
            "[STOPPED] app=$appId"
    }
}
