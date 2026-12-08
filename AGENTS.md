# AI Agent Contributor Guide 🤖

Welcome, fellow AI Agent! This document contains the context, architecture, and contributor invariants you need to work on the **Debroid** repository effectively.

## 🎯 Intention & Motivation
Debroid bridges the gap between AI coding assistants and live Android environments. Traditional Android debugging and iterative UI development rely heavily on the Android Studio GUI and slow full-APK Gradle rebuilds.

Debroid provides two headless CLI workflows over Standard I/O:
1. **Live Code & Compose Hot Reload (`debroid hot-reload`)**: Sub-second to few-second live Kotlin/Java & Jetpack Compose UI hot-reloading via an in-process warm Kotlin compiler, the app's own `D8`, and an on-device JVMTI native agent.
2. **JDWP Runtime Debugger (`debroid attach`/`launch`/`break`/`poll`/`inspect`/`eval`)**: Persistent daemon-backed JDWP debugging emitting strict compact JSON.

## 🏗️ Architecture & Layers
This project is structured into three Gradle modules:

### 1. The `core` Layer (JDI & ADB Orchestration)
**Path:** `core/src/main/kotlin/dev/shreyaspatil/debroid/`
- **`AdbManager`**: Automates `adb` interactions (PID lookup, device serial, package `lastUpdateTime`, JDWP port forwarding, suspended launch, shell/file staging).
- **`JdiSession` & `JdiSessionManager`**: Manages long-lived Java Debug Interface (JDI) connections, breakpoints/watchpoints/exception traps, stepping, memory inspection, and expression evaluation (`JdiExpressionEvaluator`).

*Invariant for `core`: Keep `core` completely isolated from the CLI; return plain Kotlin data classes without serialization annotations.*

### 2. The `hot-reload` Layer (Warm Compiler, Precision Diff, DEX Rewriter & Native JVMTI Agent)
**Paths:** `hot-reload/src/main/kotlin/dev/shreyaspatil/debroid/hotreload/` & `hot-reload/src/main/cpp/hotreload_agent.cpp`

- **Discovery & Reachability (`GradleProjectScanner`, `GradleJvmResolver`)**:
  - Discovers single-module, multi-module, Isolated Projects, and composite `includeBuild` layouts via a lightweight `settingsEvaluated` + `projectsLoaded` init script (cached on disk, invalidated by `--refresh` or settings/build-script changes).
  - Auto-resolves a compatible project JDK (`org.gradle.java.home`, `.java-version`, `.sdkmanrc`, wrapper compatibility) and filters watching strictly to modules reachable by `<app_id>` (`filterReachableForApp`, including composite `group:artifact` substitutions).
- **Session, File Watching & Sync (`HotReloadSession`, `SourceChangeTracker`, `HotReloadSyncCoordinator`, `HotReloadVerboseLogger`)**:
  - Watches reachable source sets and build/version-catalog files via `WatchService` + fallback polling; coalesces multi-file saves; auto-reapplies session edits if the target PID restarts; handles `--once` synchronous barrier coordination over a loopback TCP socket (and auto-stops duplicate watchers for the same `(app_id, projectDir)`).
  - Always writes detailed per-phase diagnostics to `~/.debroid/hotreload/verbose-*.log` (and mirrors `[VERBOSE]` to `stderr` when `--verbose` is passed).
- **Warm In-Process Compilation & Dependent Discovery (`WarmKotlinCompiler`, `BytecodeDependentFinder`, `InProcessGradleRunner`, `CoreLibraryDesugarResolver`)**:
  - `KotlinCompileArgsRecorder` invokes Gradle lazily at most once per module (`<task> --rerun -Pkotlin.internal.compiler.arguments.log.level=warning`), backing up and restoring `.class` output dirs and caching flags in `~/.debroid/hotreload/compile-args/`.
  - `WarmKotlinCompiler` resolves the module's exact `kotlin-compiler-embeddable` + runtime dependencies from `~/.gradle/caches/modules-2/files-2.1` into an isolated platform-parented `URLClassLoader` and compiles only saved `.kt` files into ordered session patch directories (falling back to Gradle only for `.java`, deleted files, or KSP skeleton changes).
  - `BytecodeDependentFinder` scans fresh bytecode, SMAP `$i$f$` markers, and `const val` references to recompile only affected caller files via the warm compiler—no full Gradle dependent module builds.
- **Precision Bytecode Diff, Additive Merging & Single-Pass App D8 (`IncrementalDexCompiler`, `ClassBytecodeAnalyzer`, `AdditiveClassMerger`, `AppD8Resolver`, `DexSyntheticRewriter`, `DevicePatchStore`)**:
  - `ClassBytecodeAnalyzer` (pure JVM bytecode parser, no ASM dependency) classifies executable changes (`LINES_ONLY` / `GROUP_KEYS_ONLY` dropped), restores running Compose group keys (`restoreRunningComposeGroupKeys`), pairs renumbered Compose/anonymous lambdas 1-to-1 by normalized content (`computeRenamableClassContentKey`), detects `LazyListScope`/`LazyGridScope`/`LazyStaggeredGridScope` builder changes via `invokedynamic` bootstrap arg #2, and computes selective `<clinit>` segments.
  - `AdditiveClassMerger` preserves removed methods/fields as stubs so ART's additive-only structural redefinition succeeds across edits, and provides fast descriptor-only DEX indexing (`extractDexClassNames`).
  - `AppD8Resolver` parses `~~D8{...}` from the app's DEX/APK and locates the matching `builder-*.jar`/`r8-*.jar` (reading `r8-version.properties` first). `IncrementalDexCompiler` runs a **single** warm in-process `D8 --debug --file-per-class` call with universal flags (never `--verbose-synthetic-names`; `--classpath` only below API 24).
  - `DexSyntheticRewriter` (`com.android.tools.smali:smali-dexlib2`) matches `@SynthesizedClass*` helpers per owner against running synthetics: identical code is dropped (host refs rewritten to the running class), changed same-shape synthetics under their own unclaimed D8 name are redefined in place, and only genuinely new/shape-changed synthetics are renamed to `<name>$hr<gen>` as added classes.
  - `DevicePatchStore` persists applied `.class`, `.dex`, and synthetic baselines per `(deviceSerial, appId)` under `~/.debroid/hotreload/patches/` tied to `dumpsys package <app_id>` `lastUpdateTime` (cleared automatically on reinstall, immune to unrelated `assembleDebug` mtimes).
- **Native JVMTI Agent (`JvmtiAgentInstaller`, `hotreload_agent.cpp`)**:
  - Stages per-class `.dex` files and `manifest.txt` into `/data/data/<app_id>/code_cache/debroid_hr`, attaches `libdebroid_hotreload.so` via `cmd activity attach-agent`, executes JVMTI `RedefineClasses` / ART `structurally_redefine_classes`, loads added classes via `BaseDexClassLoader.addDexPath`, re-runs `<clinit>` **only** for host-listed `reinit_clinit=` classes, triggers scoped Compose `SlotTable` invalidation (`COMPOSE_HOT_RELOAD`) or `ActivityThread.scheduleRelaunchActivity` (`ACTIVITY_RECREATE`), and captures Compose recomposition errors across full `getCause()` + `getSuppressed()` chains.

### 3. The `cli` Layer (Daemon & Client)
**Path:** `cli/src/main/kotlin/dev/shreyaspatil/debroid/cli/`
- **Daemon Server (`DaemonServer.kt`)**: Persistent background socket server holding live JDWP connections open.
- **CLI Commands (`CliRunner.kt`)**: `Clikt`-based commands (`attach`, `launch`, `break`, `poll`, `inspect`, `eval`, `hot-reload`, etc.).
- **Output Contracts**: Standard JDWP commands emit strict compact JSON (`CliModels.kt`, guarded by Golden Schema tests), while `debroid hot-reload` streams single-line plain-text `[STATUS]` events formatted in `HotReloadModels.kt` (`HotReloadEvent.formatPlainText()`).
- **Skill Extraction (`SkillExtractor.kt`)**: Embeds `skills/debroid-cli/SKILL.md`, `references/hot-reload.md`, and `references/reporting-feedback.md` into the CLI JAR and auto-syncs them to `~/.debroid/skills/debroid-cli/`.

## ⚠️ Critical Hot-Reload Contributor Invariants
1. **Prebuilt Native Agent Binaries**: Whenever `hotreload_agent.cpp` is modified, recompile and strip **both** `arm64-v8a` (`aarch64-linux-android26-clang++`) and `x86_64` (`x86_64-linux-android26-clang++`) into `hot-reload/src/main/resources/native/<abi>/libdebroid_hotreload.so` using the Android NDK toolchain (`-std=c++17 -O2 -fPIC -shared -static-libstdc++ -llog` + `llvm-strip --strip-unneeded`).
2. **D8 Flag & Version Safety**: Never pass `--verbose-synthetic-names` (rejected by AGP 8.13 D8). Always dex with the app's resolved D8 JAR and handle synthetic renaming post-D8 via `DexSyntheticRewriter`.
3. **One Terminal Line & Clear Error Separation**: Every save must end in exactly one terminal status line (`[RELOADED]`, `[UNCHANGED]`, `[COMPILE_ERROR]`, `[RUNTIME_ERROR]`, `[FALLBACK_REINSTALL]`, or `[ERROR]`). Reserve `[COMPILE_ERROR]` strictly for `kotlinc`/`javac` user errors; report D8/diff/push/agent failures as `[ERROR] code=<CODE> message=<single-line>` and keep watching.
4. **No Stale Runtime Errors**: Always capture device time with milliseconds before push (`date '+%m-%d %H:%M:%S.%3N'`) and scope logcat checks to `logcat -T '<timestamp>'` so fixed runtime errors are never re-reported on subsequent clean reloads.
5. **Keep Hot-Reload Skill Reference in Sync**: Whenever hot-reload flags, `[STATUS]` event formats, counters, or error codes change, update `skills/debroid-cli/references/hot-reload.md` alongside `skills/debroid-cli/SKILL.md`, `README.md`, and `CHANGELOG.md`.

## 🧪 Local Maintainer Testing (`sample-app`)
```bash
# Build, run detekt + all unit tests, and install ~/.local/bin/debroid from local source
./gradlew build && ./install.sh --local

# Install and launch the included sample-app
./gradlew -p sample-app :app:installDebug
adb shell am start -n com.example.sampledebugapp/.MainActivity

# Run the locally built CLI against sample-app
debroid hot-reload com.example.sampledebugapp -d sample-app
```

## 🛠️ How to Work on This Project & Critical Rules
All contribution guidelines, schema contract golden-test rules, and instructions for keeping `SKILL.md`, `README.md`, and `CHANGELOG.md` up to date live in [`CONTRIBUTING.md`](./CONTRIBUTING.md).

**You MUST read and follow the guidelines in [`CONTRIBUTING.md`](./CONTRIBUTING.md) before making any changes.**
