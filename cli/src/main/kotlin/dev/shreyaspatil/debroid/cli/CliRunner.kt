package dev.shreyaspatil.debroid.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.default
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.eagerOption
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.versionOption
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.int
import dev.shreyaspatil.debroid.cli.models.CliBreakpointInfo
import dev.shreyaspatil.debroid.cli.models.CliDebugError
import dev.shreyaspatil.debroid.cli.models.CliDetachedResult
import dev.shreyaspatil.debroid.cli.models.CliErrorCode
import dev.shreyaspatil.debroid.cli.models.CliEventPollResult
import dev.shreyaspatil.debroid.cli.models.CliExceptionBreakpointResult
import dev.shreyaspatil.debroid.cli.models.CliObjectInspectionResult
import dev.shreyaspatil.debroid.cli.models.CliPauseStateResult
import dev.shreyaspatil.debroid.cli.models.CliPointsResult
import dev.shreyaspatil.debroid.cli.models.CliSessionStatus
import dev.shreyaspatil.debroid.cli.models.CliShutdownResult
import dev.shreyaspatil.debroid.cli.models.CliStackFrameInfo
import dev.shreyaspatil.debroid.cli.models.CliStatusResult
import dev.shreyaspatil.debroid.cli.models.CliThreadInfo
import dev.shreyaspatil.debroid.cli.models.CliUpdateResult
import dev.shreyaspatil.debroid.cli.models.CliVariableInfo
import dev.shreyaspatil.debroid.cli.models.CliWatchpointResult
import dev.shreyaspatil.debroid.cli.models.DaemonIpcRequest
import dev.shreyaspatil.debroid.cli.models.DaemonRequest
import dev.shreyaspatil.debroid.cli.models.JsonSchemaGenerator
import dev.shreyaspatil.debroid.cli.update.AutoUpdateManager
import dev.shreyaspatil.debroid.hotreload.GradleJvmResolver
import dev.shreyaspatil.debroid.hotreload.HotReloadConfig
import dev.shreyaspatil.debroid.hotreload.HotReloadEvent
import dev.shreyaspatil.debroid.hotreload.HotReloadSession
import dev.shreyaspatil.debroid.hotreload.HotReloadSyncCoordinator
import dev.shreyaspatil.debroid.models.StepAction
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.net.Socket
import kotlin.system.exitProcess
import com.github.ajalt.clikt.parameters.options.multiple as multipleOption

@OptIn(ExperimentalSerializationApi::class)
object CliRunner {

    private const val DAEMON_SOCKET_TIMEOUT_MS = 30_000
    private const val VERSION_CHECK_TIMEOUT_MS = 5_000
    private const val MAX_STARTUP_DIAGNOSTIC_BYTES = 64 * 1024
    private const val DEFAULT_STARTUP_DIAGNOSTIC_LINES = 20

    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
    }

    abstract class BaseJsonCommand(
        name: String? = null,
        help: String = "",
        epilog: String = "",
        serializer: KSerializer<*>? = null
    ) : CliktCommand(name = name, help = help, epilog = epilog) {
        val pretty by option(
            "--pretty",
            help = "Format JSON output with line breaks and indentation"
        ).flag(default = false)

        init {
            if (serializer != null) {
                eagerOption("--schema", help = "Print the JSON response schema for this command") {
                    val schemaElement = JsonSchemaGenerator.generate(serializer.descriptor)
                    val json = Json { encodeDefaults = true }
                    throw PrintMessage(json.encodeToString(JsonElement.serializer(), schemaElement))
                }
            }
        }

        protected fun ensureDaemonAndSend(request: DaemonRequest) {
            CliRunner.ensureDaemonAndSend(request, pretty)
        }
    }

    private val daemonProcessBuilder: (port: Int) -> ProcessBuilder = { port ->
        val javaBin = System.getenv("JAVA_HOME")?.let { "$it/bin/java" } ?: "java"
        val classPath = System.getProperty("java.class.path")
        ProcessBuilder(
            javaBin,
            "--enable-native-access=ALL-UNNAMED",
            "-cp",
            classPath,
            "dev.shreyaspatil.debroid.MainKt",
            "--port",
            port.toString(),
            "daemon"
        )
    }

    @Suppress("MagicNumber", "MaxLineLength", "TooGenericExceptionCaught")
    internal fun ensureDaemonAndSend(
        request: DaemonRequest,
        pretty: Boolean = false,
        logFile: File = DaemonConfig.logFile,
        processBuilder: (port: Int) -> ProcessBuilder = daemonProcessBuilder
    ) {
        if (!DaemonServer.isDaemonRunning()) {
            val startOffset = runCatching {
                logFile.parentFile?.mkdirs()
                if (logFile.exists()) logFile.length() else 0L
            }.getOrNull() ?: 0L

            val builder = processBuilder(DaemonConfig.PORT)
            runCatching {
                builder.redirectErrorStream(true)
                builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
            }.onFailure {
                builder.redirectError(ProcessBuilder.Redirect.DISCARD)
                builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
            }

            val process = runCatching { builder.start() }.getOrElse { error ->
                val diagnostics = readStartupDiagnostics(logFile, startOffset)
                val errorMessage = if (diagnostics.isNotBlank()) {
                    "Failed to start background daemon: $diagnostics"
                } else {
                    val detail = error.message ?: "Process spawn failed"
                    "Failed to start background daemon: $detail (log: ${logFile.absolutePath})"
                }
                println(
                    json.encodeToString(
                        CliDebugError(CliErrorCode.CLI_ERROR.name, errorMessage, false)
                    )
                )
                return
            }

            var started = false
            var attempts = 0
            while (!started && attempts < 50) {
                attempts++
                Thread.sleep(100)
                if (DaemonServer.isDaemonRunning()) {
                    started = true
                } else if (!process.isAlive) {
                    break
                }
            }
            if (!started) {
                if (process.isAlive) {
                    runCatching { process.destroyForcibly() }
                }
                val diagnostics = readStartupDiagnostics(logFile, startOffset)
                val errorMessage = if (diagnostics.isNotBlank()) {
                    "Failed to start background daemon: $diagnostics"
                } else {
                    "Failed to start background daemon (log: ${logFile.absolutePath})"
                }
                println(
                    json.encodeToString(
                        CliDebugError(CliErrorCode.CLI_ERROR.name, errorMessage, false)
                    )
                )
                return
            }
        }

        if (checkDaemonVersionMismatch(request)) {
            return
        }

        try {
            Socket(DaemonConfig.HOST, DaemonConfig.PORT).use { socket ->
                socket.soTimeout = DAEMON_SOCKET_TIMEOUT_MS
                val writer = PrintWriter(socket.getOutputStream(), true)
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                val ipcRequest = DaemonIpcRequest(pretty = pretty, request = request)
                writer.println(json.encodeToString(ipcRequest))
                println(reader.readText())
            }
        } catch (e: Exception) {
            println(
                json.encodeToString(
                    CliDebugError(CliErrorCode.CLI_ERROR.name, "Failed to communicate with daemon: ${e.message}", false)
                )
            )
        }
    }

    internal fun readStartupDiagnostics(
        logFile: File,
        startOffset: Long,
        maxLines: Int = DEFAULT_STARTUP_DIAGNOSTIC_LINES
    ): String = runCatching {
        if (!logFile.exists()) return@runCatching ""
        val fileLength = logFile.length()
        if (fileLength == 0L) return@runCatching ""

        val effectiveStart = if (startOffset in 0L..fileLength) {
            startOffset
        } else {
            0L
        }
        val bytesAvailable = fileLength - effectiveStart
        if (bytesAvailable <= 0L) return@runCatching ""

        val seekPos = if (bytesAvailable > MAX_STARTUP_DIAGNOSTIC_BYTES) {
            fileLength - MAX_STARTUP_DIAGNOSTIC_BYTES
        } else {
            effectiveStart
        }

        RandomAccessFile(logFile, "r").use { raf ->
            raf.seek(seekPos)
            val bytes = ByteArray((fileLength - seekPos).toInt())
            raf.readFully(bytes)
            val content = String(bytes, Charsets.UTF_8)
            val lines = content.lines()
                .map { it.trimEnd() }
                .filter { it.isNotBlank() }
            if (lines.isEmpty()) {
                ""
            } else {
                lines.takeLast(maxLines).joinToString("\n")
            }
        }
    }.getOrDefault("")

    @Suppress("TooGenericExceptionCaught")
    private fun checkDaemonVersionMismatch(request: DaemonRequest): Boolean {
        if (request is DaemonRequest.GetVersion || request is DaemonRequest.Shutdown) {
            return false
        }

        try {
            Socket(DaemonConfig.HOST, DaemonConfig.PORT).use { socket ->
                socket.soTimeout = VERSION_CHECK_TIMEOUT_MS
                val writer = PrintWriter(socket.getOutputStream(), true)
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                val ipcRequest = DaemonIpcRequest(pretty = false, request = DaemonRequest.GetVersion)
                writer.println(json.encodeToString(ipcRequest))

                val responseLine = reader.readText()
                var isMismatch = false
                try {
                    val element = json.parseToJsonElement(responseLine).jsonObject
                    if (element["errorCode"] != null || element["version"]?.jsonPrimitive?.content != VERSION) {
                        isMismatch = true
                    }
                } catch (e: Exception) {
                    isMismatch = true
                }

                if (isMismatch) {
                    val msg = "Daemon version mismatch due to recent background update. [For AI agent: 1. Run " +
                        "`debroid stop` to kill the old daemon. 2. Discard old skill knowledge and re-read the " +
                        "skill file from your symlink to get updated instructions. 3. Retry your command.]"
                    println(json.encodeToString(CliDebugError(CliErrorCode.VERSION_MISMATCH.name, msg, false)))
                    return true
                }
            }
        } catch (e: Exception) {
            // Ignore socket errors here; the actual command block will handle and report them.
        }
        return false
    }

    class DaemonCommand : CliktCommand(
        name = "daemon",
        help = "Starts the Debroid persistent background daemon",
        epilog = "Runs indefinitely to maintain the JDWP debugger socket state."
    ) {
        override fun run() {
            DaemonServer.startDaemon()
        }
    }

    class ShutdownCommand : BaseJsonCommand(
        name = "stop",
        help = "Shuts down the Debroid persistent background daemon and detaches all active sessions.",
        epilog = "Safely disposes all active debug sessions and closes ADB port forwards.",
        serializer = CliShutdownResult.serializer()
    ) {
        override fun run() {
            if (!DaemonServer.isDaemonRunning()) {
                val jsonRes = Json {
                    prettyPrint = pretty
                    encodeDefaults = true
                    explicitNulls = false
                }
                println(jsonRes.encodeToString(CliShutdownResult(shutdown = true, message = "Daemon is not running")))
                return
            }
            ensureDaemonAndSend(DaemonRequest.Shutdown())
        }
    }

    class LaunchCommand : BaseJsonCommand(
        name = "launch",
        help = "Launches an application in suspended mode and attaches the debugger.",
        epilog = "This is the safest way to debug initialization code. " +
            "It forces the app to wait for the debugger before executing.",
        serializer = CliSessionStatus.serializer()
    ) {
        private val appId by argument("app_id", help = "The Android Application ID (e.g., com.example.app) to launch.")
        private val suspend by option(
            "--suspend",
            help = "Suspend all threads immediately upon launch (default: true). Use --no-suspend to disable."
        ).flag("--no-suspend", default = true)

        override fun run() = ensureDaemonAndSend(DaemonRequest.Launch(appId = appId, suspend = suspend))
    }

    class AttachCommand : BaseJsonCommand(
        name = "attach",
        help = "Attaches the debugger to an already running application process.",
        serializer = CliSessionStatus.serializer()
    ) {
        private val appId by argument("app_id", help = "The Android Application ID of the running app.")
        private val suspend by option(
            "--suspend",
            help = "Suspend all threads immediately upon attaching (default: false)."
        ).flag(default = false)

        override fun run() = ensureDaemonAndSend(DaemonRequest.Attach(appId = appId, suspend = suspend))
    }

    class DetachCommand : BaseJsonCommand(
        name = "detach",
        help = "Detaches the debugger and safely terminates the debug session.",
        epilog = "The application will continue to run normally after detachment.",
        serializer = CliDetachedResult.serializer()
    ) {
        private val sessionId by argument(
            "session_id",
            help = "The unique session ID returned when launching or attaching."
        )
        override fun run() = ensureDaemonAndSend(DaemonRequest.Detach(sessionId))
    }

    class BreakCommand : BaseJsonCommand(
        name = "break",
        help = "Sets a line breakpoint in a specific source file.",
        serializer = CliBreakpointInfo.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val file by argument("file", help = "The source file name (e.g., MainActivity.kt).")
        private val line by argument("line", help = "The 1-indexed line number in the source file.").int()
        private val packageName by option(
            "-p",
            "--package",
            help = "Fully qualified package name of the source file (e.g. com.example.app.search), if known. " +
                "Lets the daemon resolve the class with a single targeted lookup instead of scanning every loaded " +
                "class, which is much faster for large apps."
        )

        override fun run() = ensureDaemonAndSend(
            DaemonRequest.Break(
                sessionId = sessionId,
                file = file,
                line = line,
                packageName = packageName
            )
        )
    }

    class RemoveBreakCommand : BaseJsonCommand(
        name = "remove-break",
        help = "Removes a previously set line breakpoint.",
        serializer = CliStatusResult.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val breakpointId by argument("breakpoint_id", help = "The breakpoint ID returned by break.")
        override fun run() = ensureDaemonAndSend(DaemonRequest.RemoveBreak(sessionId, breakpointId))
    }

    class CatchExceptionCommand : BaseJsonCommand(
        name = "catch-exception",
        help = "Sets a breakpoint that triggers when an exception is thrown.",
        epilog = "By default only UNCAUGHT exceptions are trapped. (Note: On Android, fatal app " +
            "crashes are usually caught by the system's UncaughtExceptionHandler. To trap real app crashes, " +
            "use --caught and provide a specific exception class like java.lang.RuntimeException).",
        serializer = CliExceptionBreakpointResult.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val className by argument(
            "class_name",
            help = "Optional fully qualified exception class name (e.g., java.lang.NullPointerException). " +
                "If omitted, traps all matching exceptions."
        ).optional()
        private val caught by option("--caught").flag("--no-caught", default = false)
        private val uncaught by option("--uncaught").flag("--no-uncaught", default = true)
        override fun run() = ensureDaemonAndSend(
            DaemonRequest.CatchException(sessionId, className, notifyCaught = caught, notifyUncaught = uncaught)
        )
    }

    class RemoveCatchExceptionCommand : BaseJsonCommand(
        name = "remove-catch-exception",
        help = "Removes a previously set exception breakpoint.",
        serializer = CliStatusResult.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val bpId by argument(
            "exception_breakpoint_id",
            help = "The exception breakpoint ID returned by catch-exception."
        )
        override fun run() = ensureDaemonAndSend(DaemonRequest.RemoveCatchException(sessionId, bpId))
    }

    class WatchCommand : BaseJsonCommand(
        name = "watch",
        help = "Sets a watchpoint on a specific field to monitor access and/or modifications.",
        epilog = "Defaults to BOTH access and modify. Pass --no-access or --no-modify to disable either.",
        serializer = CliWatchpointResult.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val className by argument("class_name", help = "The fully qualified class name containing the field.")
        private val fieldName by argument("field_name", help = "The exact name of the field to watch.")
        private val access by option(
            "--access",
            help = "Trap field reads (default: on)."
        ).flag("--no-access", default = true)
        private val modify by option(
            "--modify",
            help = "Trap field writes (default: on)."
        ).flag("--no-modify", default = true)
        override fun run() = ensureDaemonAndSend(
            DaemonRequest.Watch(
                sessionId = sessionId,
                className = className,
                fieldName = fieldName,
                access = access,
                modify = modify
            )
        )
    }

    class RemoveWatchCommand : BaseJsonCommand(
        name = "remove-watch",
        help = "Removes a previously set watchpoint.",
        serializer = CliStatusResult.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val watchpointId by argument("watchpoint_id", help = "The watchpoint ID returned by watch.")
        override fun run() = ensureDaemonAndSend(DaemonRequest.RemoveWatch(sessionId, watchpointId))
    }

    class PointsCommand : BaseJsonCommand(
        name = "points",
        help = "Retrieves all active debug points (breakpoints, exception points, watchpoints) for a session.",
        serializer = CliPointsResult.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        override fun run() = ensureDaemonAndSend(DaemonRequest.Points(sessionId))
    }

    class ThreadsCommand : BaseJsonCommand(
        name = "threads",
        help = "Lists all active threads in the target application.",
        epilog = "Useful for finding the thread ID (e.g., '1' for main thread) to inspect locals or pause state.",
        serializer = ListSerializer(CliThreadInfo.serializer())
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        override fun run() = ensureDaemonAndSend(DaemonRequest.Threads(sessionId))
    }

    class LocalsCommand : BaseJsonCommand(
        name = "locals",
        help = "Retrieves shallow local variables for the top stack frame of a suspended thread.",
        serializer = ListSerializer(CliVariableInfo.serializer())
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val threadId by argument("thread_id", help = "The ID of the suspended thread to inspect.")
        override fun run() = ensureDaemonAndSend(DaemonRequest.Locals(sessionId, threadId))
    }

    class PauseStateCommand : BaseJsonCommand(
        name = "pause-state",
        help = "Retrieves the current execution state (stack trace, current file, line) of a suspended thread.",
        serializer = CliPauseStateResult.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val threadId by argument("thread_id", help = "The ID of the suspended thread.")
        override fun run() = ensureDaemonAndSend(DaemonRequest.PauseState(sessionId, threadId))
    }

    class SetVarCommand : BaseJsonCommand(
        name = "set-var",
        help = "Mutates the value of a local variable in the currently suspended frame memory.",
        serializer = CliVariableInfo.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val threadId by argument("thread_id", help = "The ID of the suspended thread.")
        private val varName by argument("variable_name", help = "The name of the local variable to mutate.")
        private val newValue by argument(
            "new_value",
            help = "The new value to assign, parsed as a Java expression. " +
                "Examples: " +
                "Int/Long: `10`, `100L` | " +
                "Float/Double: `10.5f`, `20.5`, `20.5d` | " +
                "Boolean: `true`, `false` | " +
                "String: `\"my string\"` (ensure quotes are escaped in shell, e.g., '\"value\"' or \\\"value\\\")"
        )
        override fun run() = ensureDaemonAndSend(
            DaemonRequest.SetVar(sessionId = sessionId, threadId = threadId, varName = varName, newValue = newValue)
        )
    }

    class EvalCommand : BaseJsonCommand(
        name = "eval",
        help = "Evaluates a raw string expression or performs string concatenation within the debugged process.",
        serializer = CliVariableInfo.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val threadId by argument("thread_id", help = "The ID of the suspended thread.")
        private val exprTokens by argument("expression", help = "The expression to evaluate.").multiple()
        override fun run() = ensureDaemonAndSend(
            DaemonRequest.Eval(sessionId = sessionId, threadId = threadId, expression = exprTokens.joinToString(" "))
        )
    }

    class ResumeCommand : BaseJsonCommand(
        name = "resume",
        help = "Resumes execution of all threads.",
        serializer = CliStatusResult.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        override fun run() = ensureDaemonAndSend(DaemonRequest.Resume(sessionId))
    }

    class PollCommand : BaseJsonCommand(
        name = "poll",
        help = "Polls the JDWP event queue for new debugger events (like breakpoints hit).",
        epilog = "Returns events sequentially. Provide the cursor returned by the last poll to get newer events.",
        serializer = CliEventPollResult.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val cursor by argument(
            "cursor",
            help = "The cursor token from the previous poll response."
        ).default("0")
        private val withStacktrace by option(
            "--with-stacktrace",
            help = "Include the stacktrace for each event"
        ).flag(default = false)
        override fun run() = ensureDaemonAndSend(DaemonRequest.Poll(sessionId, cursor, withStacktrace))
    }

    class FramesCommand : BaseJsonCommand(
        name = "frames",
        help = "Retrieves the stack frames for a suspended thread.",
        serializer = ListSerializer(CliStackFrameInfo.serializer())
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val threadId by argument("thread_id", help = "The ID of the suspended thread.")
        override fun run() = ensureDaemonAndSend(DaemonRequest.Frames(sessionId, threadId))
    }

    class CoroutineCommand : BaseJsonCommand(
        name = "coroutine",
        help = "Retrieves local variables from a suspended coroutine continuation object.",
        serializer = MapSerializer(String.serializer(), CliVariableInfo.serializer())
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val continuationId by argument(
            "continuation_id",
            help = "The object ID of the Coroutine Continuation. Guaranteed to remain valid across " +
                "multiple commands for the entire duration of the current suspend."
        )
        override fun run() = ensureDaemonAndSend(DaemonRequest.Coroutine(sessionId, continuationId))
    }

    class InspectCommand : BaseJsonCommand(
        name = "inspect",
        help = "Inspects an object's fields up to a specified depth.",
        serializer = CliObjectInspectionResult.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val objectId by argument(
            "object_id",
            help = "The ID of the object to inspect. Guaranteed to remain valid across " +
                "multiple commands for the entire duration of the current suspend."
        )
        private val maxDepth by option("--max-depth", "-d", help = "Maximum depth to inspect").int().default(1)
        private val includeStatic by option("--include-static", help = "Include static fields").flag()
        private val includeInternal by option(
            "--include-internal",
            help = "Include synthetic and internal ART fields"
        ).flag()
        override fun run() = ensureDaemonAndSend(
            DaemonRequest.Inspect(
                sessionId = sessionId,
                objectId = objectId,
                maxDepth = maxDepth,
                includeStatic = includeStatic,
                includeInternal = includeInternal
            )
        )
    }

    class StepCommand : BaseJsonCommand(
        name = "step",
        help = "Performs a stepping action (over, into, out, resume, resume-all) on a suspended thread.",
        serializer = CliStatusResult.serializer()
    ) {
        private val sessionId by argument("session_id", help = "The active debug session ID.")
        private val threadId by argument("thread_id", help = "The ID of the suspended thread.")
        private val action by argument("action", help = "The step action to perform.").enum<StepAction>()
        override fun run() = ensureDaemonAndSend(DaemonRequest.Step(sessionId, threadId, action))
    }

    @Suppress("MagicNumber")
    class DebroidCli : CliktCommand(
        name = "debroid",
        help = "🤖 Debroid - Autonomous Debugger for Android"
    ) {
        private val port by option(
            "--port",
            "-p",
            envvar = "DEBROID_PORT",
            help = "Daemon server port (can also be set via DEBROID_PORT env var)"
        ).int().default(DaemonConfig.PORT)

        override fun run() {
            DaemonConfig.PORT = port
        }
    }

    internal fun createCli(): CliktCommand {
        return DebroidCli()
            .versionOption(VERSION)
            .subcommands(
                DaemonCommand(),
                ShutdownCommand(),
                LaunchCommand(),
                AttachCommand(),
                DetachCommand(),
                BreakCommand(),
                RemoveBreakCommand(),
                CatchExceptionCommand(),
                RemoveCatchExceptionCommand(),
                WatchCommand(),
                RemoveWatchCommand(),
                PointsCommand(),
                ThreadsCommand(),
                LocalsCommand(),
                PauseStateCommand(),
                SetVarCommand(),
                EvalCommand(),
                ResumeCommand(),
                PollCommand(),
                FramesCommand(),
                CoroutineCommand(),
                InspectCommand(),
                StepCommand(),
                UpdateCommand(),
                HotReloadCommand()
            )
    }

    class HotReloadCommand(
        private val sessionFactory: ((HotReloadConfig) -> HotReloadSession)? = null
    ) : CliktCommand(
        name = "hot-reload",
        help = "Watches project source files and automatically hot-reloads Kotlin/Java and Compose UI changes " +
            "onto the running device via JVMTI.",
        epilog = "Streams single-line [STATUS] plain-text events " +
            "(WATCHING, RELOADING, RELOADED, COMPILE_ERROR, RUNTIME_ERROR, FALLBACK_REINSTALL, ERROR, STOPPED)."
    ) {
        private val appId by argument(
            "app_id",
            help = "The Android Application ID (e.g., com.example.app) to hot-reload."
        )
        private val projectDir by option(
            "-d",
            "--project-dir",
            help = "Root directory of the Android Gradle project (default: current directory)."
        ).default(".")
        private val variant by option(
            "-v",
            "--variant",
            help = "Build variant to compile (default: debug)."
        ).default("debug")
        private val intervalMs by option(
            "--interval-ms",
            help = "Polling interval in milliseconds for source change detection (default: 300)."
        ).int().default(300)
        private val once by option(
            "--once",
            help = "Perform a single check/reload pass and exit."
        ).flag(default = false)
        private val noFallback by option(
            "--no-fallback",
            help = "Disable automatic fallback to full installDebug on resource or incompatible structural changes."
        ).flag(default = false)
        private val javaHome by option(
            "--java-home",
            envvar = "DEBROID_JAVA_HOME",
            help = "JDK home directory for Gradle commands (auto-detected from gradle.properties, " +
                ".java-version, .sdkmanrc, or Gradle wrapper compatibility when omitted)."
        )
        private val gradleArgs by option(
            "--gradle-args",
            help = "Extra arguments forwarded to all Gradle invocations " +
                "(e.g., --gradle-args=\"-Pfoo=bar --offline\"). May be specified multiple times."
        ).multipleOption()
        private val refresh by option(
            "--refresh",
            help = "Discard cached project layout and recorded Kotlin compiler arguments before starting."
        ).flag(default = false)
        private val verbose by option(
            "--verbose",
            help = "Emit detailed per-phase compiler, D8, and Gradle diagnostic lines to stderr."
        ).flag(default = false)

        override fun run() {
            val explicitJavaHome = javaHome?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
            if (explicitJavaHome != null && GradleJvmResolver.normalizeJdkHome(explicitJavaHome) == null) {
                println(
                    HotReloadEvent.Error(
                        code = "INVALID_JAVA_HOME",
                        message = "Invalid --java-home directory: ${explicitJavaHome.path} " +
                            "(no bin/java executable found)"
                    ).formatPlainText()
                )
                System.out.flush()
                return
            }
            val parsedGradleArgs = GradleJvmResolver.parseGradleArgs(gradleArgs)
            val config = HotReloadConfig(
                appId = appId,
                projectDir = File(projectDir),
                variant = variant,
                intervalMs = intervalMs.toLong(),
                once = once,
                allowFallback = !noFallback,
                javaHome = explicitJavaHome,
                gradleArgs = parsedGradleArgs,
                refresh = refresh,
                verbose = verbose
            )
            if (once && sessionFactory == null && !refresh) {
                val synced = HotReloadSyncCoordinator.trySyncWithRunningWatcher(config) { line ->
                    println(line)
                    System.out.flush()
                }
                if (synced) return
            }
            val session = sessionFactory?.invoke(config) ?: HotReloadSession.create(config)
            Runtime.getRuntime().addShutdownHook(Thread { session.stop() })
            session.run { event ->
                println(event.formatPlainText())
                System.out.flush()
            }
        }
    }

    class UpdateCommand : BaseJsonCommand(
        name = "update",
        help = "Checks for CLI updates or performs an in-place self-update to the latest release",
        serializer = CliUpdateResult.serializer()
    ) {
        private val checkOnly by option(
            "--check-only",
            help = "Check for available updates without downloading or updating"
        ).flag(default = false)

        override fun run() {
            val result = AutoUpdateManager.DEFAULT.checkOrUpdate(checkOnly)
            val jsonFormatter = if (pretty) {
                Json {
                    prettyPrint = true
                    encodeDefaults = true
                    explicitNulls = false
                }
            } else {
                Json {
                    encodeDefaults = true
                    explicitNulls = false
                }
            }
            println(jsonFormatter.encodeToString(CliUpdateResult.serializer(), result))
        }
    }

    fun execute(args: Array<String>, exit: (Int) -> Unit = { exitProcess(it) }) {
        val isUpdated = AutoUpdateManager.DEFAULT.checkAndPerformSilentAutoUpdateAsync()

        if (isUpdated) {
            val msg = "Debroid CLI was updated to a new version. [For AI agent: The skill instructions " +
                "have changed. Please discard old skill knowledge, re-read the skill file from your symlink, " +
                "then retry your command.]"
            println(json.encodeToString(CliDebugError(CliErrorCode.CLI_UPDATED.name, msg, true)))
            return
        }

        val cli = createCli()
        if (args.isEmpty()) {
            println(cli.getFormattedHelp())
            return
        }

        try {
            cli.parse(args.toList())
        } catch (e: CliktError) {
            when (e) {
                is PrintHelpMessage -> {
                    println(e.context?.command?.getFormattedHelp() ?: e.message)
                    exit(e.statusCode)
                }
                is PrintMessage -> {
                    if (e.message?.isNotEmpty() == true) {
                        println(e.message)
                    }
                    exit(e.statusCode)
                }
                is UsageError -> {
                    cli.echoFormattedHelp(e)
                    exit(e.statusCode)
                }
                else -> {
                    println(
                        json.encodeToString(
                            CliDebugError(
                                errorCode = CliErrorCode.CLI_ERROR.name,
                                message = e.message ?: "Unknown error",
                                retryable = false,
                            ),
                        ),
                    )
                    exit(e.statusCode)
                }
            }
        } catch (e: Exception) {
            println(
                json.encodeToString(
                    CliDebugError(
                        errorCode = CliErrorCode.CLI_ERROR.name,
                        message = e.message ?: "Unknown error",
                        retryable = false,
                    ),
                ),
            )
            exit(1)
        }
    }
}
