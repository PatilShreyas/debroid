# Live Code & Compose Hot Reload (`debroid hot-reload`)

Universal operational playbook for AI agents iterating on Android Kotlin/Java logic, Jetpack Compose UI, and `ViewModel`s on a live device or emulator—cutting edit-to-screen feedback from 30s–100s Gradle builds down to **~300ms–800ms** on small apps and **~1s–3s** on large multi-module / composite builds.

---

## 0. Quickstart (Happy Path)

- **If your agent has a native live-streaming monitor** (e.g., Claude Code's `Monitor` tool): run `debroid hot-reload <app_id> -d <project_dir>` directly in that monitor, wait for `[WATCHING]`, and just save edits—events stream automatically (**skip `--once`**).
- **For all other agents** (non-streaming background jobs or synchronous shells): use this exact 4-step loop:

```bash
# 1. Confirm single target device & discover running <app_id>
adb devices
adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp"

# 2. Start ONE detached watcher and wait deterministically for [WATCHING]
LOG="${TMPDIR:-/tmp}/debroid-hr.log"
nohup debroid hot-reload <app_id> -d <project_dir> > "$LOG" 2>&1 < /dev/null &
echo $! > "${TMPDIR:-/tmp}/debroid-hr.pid"
for i in $(seq 1 90); do grep -qE '^\[(WATCHING|ERROR)\]' "$LOG" && break; sleep 0.5; done; cat "$LOG"

# 3. After each batch of source edits, block synchronously until the reload finishes:
debroid hot-reload <app_id> -d <project_dir> --once

# 4. When the whole task is finished, stop the watcher (and installDebug once to persist changes into APK)
kill "$(cat "${TMPDIR:-/tmp}/debroid-hr.pid")" 2>/dev/null || true
```

*(See **Step 1** below for harness-specific best practices for Claude Code, Antigravity, Codex, Cursor, OpenCode, Grok Build, and others.)*

---

## 1. Core Mental Model

1. **Standalone JVMTI Watcher (Plain Text, No Daemon):** `debroid hot-reload` is independent of `debroid daemon`. Never start `debroid daemon` for hot reload, and never pipe `debroid hot-reload` output into `jq`—`stdout` is strictly **one plain-text `[STATUS]` line per event**.
2. **Keep One Watcher Alive for the Whole Task:** Startup scans only modules reachable by `<app_id>`, warms the build's own Kotlin compiler and `D8` in-process, and loads the baseline tied to the installed APK's `lastUpdateTime`. Never restart the watcher between edits.
   - **Expected Warm Reload Latency by Project Size:**
     - Small projects (1–5 modules): **~300ms–800ms**
     - Medium multi-module projects (10–50 modules): **~700ms–1.5s**
     - Large multi-module / composite `includeBuild` projects (50–300+ modules): **~1s–3s** *(the very first edit in an uncached module records that module's compiler arguments via Gradle once, then caches them in `~/.debroid/hotreload/compile-args/` for all future edits and sessions)*.
3. **Leave Fallback Enabled by Default:** Hot-swappable code edits apply in RAM preserving app state; non-hot-swappable edits (XML resources, `AndroidManifest.xml`, Gradle build/catalog files, or superclass/interface hierarchy changes on named classes) trigger automatic `install<Variant>` + app restart (`[FALLBACK_REINSTALL]`). Only pass `--no-fallback` if the user explicitly forbids app restarts.
4. **RAM Patches vs. Installed APK:** Applied bytecode lives in the running process's memory (and patch baselines are stored per device/app under `~/.debroid/hotreload/patches/`, automatically cleared when `installDebug` updates the APK). While the watcher is running, if the app crashes or restarts with a new PID, it **automatically reapplies** all session edits onto the new PID. At the end of a task, run `./gradlew :<app-module>:install<Variant>` once if the user wants changes baked into the installed APK for future cold launches.

---

## 2. Command Signature & Options

```bash
debroid hot-reload <app_id> [-d/--project-dir <path>] [-v/--variant <variant>] [--interval-ms <ms>] [--once] [--no-fallback] [--java-home <path>] [--gradle-args <args>...] [--refresh] [--verbose]
```

| Option | Default | When to Use |
| :--- | :--- | :--- |
| `<app_id>` | *(Required)* | Running debuggable Android package ID (e.g. `com.example.app` or `com.example.app.demo.debug`). |
| `-d, --project-dir <path>` | `.` | Root directory of the Android Gradle project (or umbrella composite root containing `settings.gradle(.kts)`). Always pass `-d` if your CWD is outside the project root. |
| `-v, --variant <variant>` | `debug` *(auto-inferred from `<app_id>`)* | Build variant (e.g. `debug`, `demoDebug`, `freeDebug`). Auto-resolved from `<app_id>` and build outputs in most projects; pass explicitly if ambiguous. |
| `--interval-ms <ms>` | `300` | Watcher polling slice in milliseconds (`>= 100`). Leave at default unless needed. |
| `--once` | `false` | **Synchronous barrier:** Connects to the running background watcher for `(<app_id>, <project_dir>)`, flushes pending edits immediately, waits for the pass to finish, prints its `[STATUS]` line(s), and exits. *(If called >5s after a save and the watcher already finished, it returns `[UNCHANGED] files=[] duration=0ms`—tail `$LOG` to see the completed `[RELOADED]` line.)* |
| `--no-fallback` | `false` | Disables automatic `install<Variant>` fallback on resource/manifest/hierarchy changes (emits `[ERROR] code=FALLBACK_DISABLED` instead). Leave OFF during normal feature work. |
| `--java-home <path>` | *(Auto-detected)* | Explicit JDK home for Gradle commands (also via `DEBROID_JAVA_HOME`). Auto-resolved from `gradle.properties`, `.java-version`, `.sdkmanrc`, `.tool-versions`, and wrapper compatibility. |
| `--gradle-args <args>` | *(Empty)* | Extra arguments forwarded to all Gradle invocations (discovery, argument recording, fallback compile/install), e.g. `--gradle-args="-Penv=staging --offline"`. Repeatable. |
| `--refresh` | `false` | Discards cached Gradle project layout and recorded Kotlin compiler arguments (`~/.debroid/hotreload/compile-args/`) before starting. Use when dependencies, plugins, or Gradle settings changed between sessions. |
| `--verbose` | `false` | Emits `[VERBOSE] ...` diagnostic lines (D8 jar/version, dropped classes, compiler/Gradle timings, synthetic reuse stats) to `stderr` while keeping `stdout` strictly one `[STATUS]` line per event. *(Detailed session logs are ALWAYS written to `~/.debroid/hotreload/verbose-*.log` even without `--verbose`.)* |

---

## 3. Step-by-Step Playbook (Works on Any Agent Harness)

### Step 0: Pre-Flight Check (Device, Target App, Baseline)
1. **Check connected devices:** Run `adb devices`. If **more than one** device/emulator is attached, pick one and export `ANDROID_SERIAL=<serial>` in all commands (including the watcher and `--once`).
2. **Discover `<app_id>` and `<MainActivity>`** if the app is already on screen:
   ```bash
   adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp"
   ```
   *(Example: `com.example.app.demo.debug/com.example.app.MainActivity` $\rightarrow$ `<app_id>` is `com.example.app.demo.debug`, variant is `demoDebug`.)*
3. **Ensure the installed APK matches your starting workspace:**
   - If the app is not installed yet, OR `git status` shows uncommitted code/resource edits from *before* your session that are not installed on device, install and launch it once first (`./gradlew :<app-module>:install<Variant>`).
   - If installed but not running, launch it: `adb shell am start -n <app_id>/<MainActivity>`.

### Step 1: Start One Persistent Watcher (Use Your Harness's Native Primitive)

Prefer your harness's native live-monitoring or background-terminal tool when available:

| Agent / Harness | Native Feature to Use | Exact Workflow |
| :--- | :--- | :--- |
| **Claude Code** | `Monitor` tool *(preferred)* or `Bash(run_in_background=true)` | Run `debroid hot-reload <app_id> -d <project_dir>` inside `Monitor`. Every `[STATUS]` line streams directly as an event—wait for `[WATCHING]`, then edit files normally (**do not call `--once`**). Stop the monitor at task end. |
| **Antigravity (`agy`)** | Async background command (`run_command` + `command_status`) | Start `debroid hot-reload <app_id> -d <project_dir>` in an async background command. Confirm `[WATCHING]` via `command_status`; after each edit batch either read the new status line from `command_status` or run `debroid hot-reload <app_id> -d <project_dir> --once` as an exact sync barrier. |
| **Codex** | Persistent PTY session (`exec_command` + `write_stdin`) | Start `debroid hot-reload <app_id> -d <project_dir>` in a persistent PTY session and keep its `session_id`. Wait for `[WATCHING]`; after edits, read the live PTY stream or run `--once` in a foreground command. Send Ctrl-C (`\u0003`) to the PTY session when finished. |
| **Cursor / Windsurf / Cline / Roo** | Background terminal (`is_background=true` / IDE terminal) | Start `debroid hot-reload <app_id> -d <project_dir> > "${TMPDIR:-/tmp}/debroid-hr.log" 2>&1` in a background terminal. Confirm `[WATCHING]` in the log, then run `debroid hot-reload <app_id> -d <project_dir> --once` in the foreground after each edit batch for an exact zero-polling barrier. |
| **OpenCode** | `shell(background=true)` *(notifies on exit)* | Start `debroid hot-reload <app_id> -d <project_dir> > "${TMPDIR:-/tmp}/debroid-hr.log" 2>&1` with `background=true`. Wait for `[WATCHING]` in the log, then run `debroid hot-reload <app_id> -d <project_dir> --once` in the foreground after each edit batch. |
| **Grok Build / Copilot CLI / Aider / Generic Shell** | Live stream tool if present, else POSIX `nohup` detach | If your harness has a streaming background monitor, use the Claude Code workflow above. Otherwise use the **Section 0 `nohup ... < /dev/null &` + PID file + `--once`** workflow—it works in any POSIX shell without blocking. |

> ⚠️ **Wait for `[WATCHING]` before editing any files:**
> ```text
> [WATCHING] app=com.example.app pid=12345 modules=12 interval=300ms scan=85 snapshot=22 warmup=14
> ```
> Edits saved before `[WATCHING]` appears are absorbed into the initial baseline instead of reloaded.
>
> ⚠️ **Never run `--once` standalone without an active watcher:** Starting a new watcher automatically stops any stale watcher for the same `(<app_id>, <project_dir>)`, so only one watcher runs per project/app.

### Step 2: Edit Files & Read the Single Terminal `[STATUS]` Line

Save all related `.kt` / `.java` / `.xml` files (rapid multi-file saves coalesce into one pass). Every save produces `[RELOADING]` (plus an optional dependent `[RELOADING]` line like `Foo.kt (uses what Edited.kt changed)`) followed by **exactly one terminal line**:

| Terminal Line | Meaning | Next Action |
| :--- | :--- | :--- |
| `[RELOADED] mode=... redefined=N added=M ui=<uiMode> recomposed=R state_reset=S statics_rerun=C duration=...ms compile=... dependents=... diff=... dex=... push=... apply=...` | Hot-swap succeeded! | Inspect the counters before checking the screen:<br>• **`recomposed=0`** with `ui=COMPOSE_HOT_RELOAD`: code swapped, but the edited composable is not mounted on the current screen (navigate to it).<br>• **`state_reset=0`**: Debroid recorded no Compose state resets.<br>• **`state_reset=S`** (`S >= 1`): `S` composable scopes or composition roots were reset. A normal edit can reset a changed scope or lazy list builder. Recovery from a Compose error can rebuild an affected root and clear remembered state within it, including input and scroll state.<br>• **`ui=ACTIVITY_RECREATE`**: root `Activity`, `View`, or Activity-scoped `ViewModel` changed and recreated the Activity; re-navigate if on an unsaved tab. |
| `[UNCHANGED] files=[...] duration=...ms compile=... diff=...` | Save compiled to identical executable bytecode (comments, whitespace, line shifts, or Compose group-key-only shifts). | No device update needed; continue editing. |
| `[COMPILE_ERROR] module=<mod> compile=... <File.kt:line:col> <msg>` | `kotlinc`/`javac` rejected your source code. **Watcher stays alive** on its last good baseline. | Fix (or revert) `<File.kt:line:col>` and save. |
| `[RUNTIME_ERROR] recovered <Exception>: <msg> (<File.kt:line>)` | Compose caught the exception and kept the process alive. State-driven UI updates can pause while the error is active. | Fix `<File.kt:line>`, save, and capture the updated frame with `android screen capture -o screen.png` before querying the layout. Tap a state-changing control, such as a button that opens a dialog, and verify the result on-device. |
| `[RUNTIME_ERROR] crashed (watcher will reapply edits on relaunch) <Exception>: <msg> (<File.kt:line>)` | Uncaught exception killed the app process. | Fix `<File.kt:line>` and relaunch the app (`adb shell am start ...`)—the active watcher automatically re-binds and reapplies your edits. |
| `[FALLBACK_REINSTALL] reason=<reason> files=[...] duration=...ms gradle_install=...` | Resource, manifest, build-script, or non-hot-reloadable hierarchy edit triggered full `install<Variant>` + app restart. | App state was reset; navigate back to your target screen and verify. |
| `[ERROR] code=<code> message=<msg>` | Tool or environment failure (`DEX_FAILED`, `DIFF_FAILED`, `APP_NOT_RUNNING`, `AGENT_TIMEOUT`, etc.). **Not a user syntax error**—watcher stays alive. | Follow **Section 4 (Self-Diagnosis & Troubleshooting)** for exact `code=`. |

### Step 3: Verify UI & Behavior on Device

Prefer the Android CLI for on-device verification. For an immediate redraw check after recovery, capture the rendered frame before querying the layout or interacting with the UI.

1. **Rendered frame**
   - Android CLI `android screen capture -o "${TMPDIR:-/tmp}/screen.png"`.
   - If the Android CLI is unavailable or produces an unreadable image, use `adb exec-out screencap -p > "${TMPDIR:-/tmp}/screen.png"`. If multiple displays cause a warning in the capture, list the display IDs with `adb shell dumpsys SurfaceFlinger --display-id` and use `adb exec-out screencap -p -d <display-id>` with the display showing the app.
2. **UI hierarchy, text, and bounds**
   - Android CLI `android layout` or `android layout --flat`.
   - ADB fallback
     ```bash
     adb shell uiautomator dump /sdcard/ui.xml >/dev/null && adb shell cat /sdcard/ui.xml
     ```
3. **Test interactive callbacks (`onClick`, `ViewModel` actions, toggles)**
   - Swapping an action body updates the method immediately. To trigger it, compute the center `(minX+maxX)/2, (minY+maxY)/2` from `bounds="[minX,minY][maxX,maxY]"`, run `adb shell input tap X Y`, then recheck the layout.

### Step 4: Clean Up When Finished
1. Stop the background `debroid hot-reload` process (`kill "$(cat "${TMPDIR:-/tmp}/debroid-hr.pid")"` or stop background task).
2. If you made hot-swaps and want them permanently baked into the installed APK for future cold launches, run `./gradlew :<app-module>:install<Variant>` once.

---

## 4. Self-Diagnosis & Troubleshooting Playbook

### 4.1 Three Fast Diagnostic Commands (Use Before Guessing!)
When anything behaves unexpectedly, inspect these **exact three sources** (never run `javap`/`dexdump`):

```bash
# 1. Latest debroid hot-reload session verbose log (always written automatically—even without --verbose!)
tail -n 40 "$(ls -t ~/.debroid/hotreload/verbose-*.log | head -n 1)"

# 2. On-device JVMTI native agent & crash logs
adb logcat -d -s debroid-hotreload:I AndroidRuntime:E | tail -n 40

# 3. Verify device connectivity, foreground app, and running PID
adb devices && adb shell pidof <app_id>
```

### 4.2 Interpreting Phase Timings (Why Was a Reload Slow?)
Read the breakdown on `[WATCHING]` (`scan=`, `snapshot=`, `warmup=`) and `[RELOADED]` (`compile=`, `dependents=`, `diff=`, `dex=`, `push=`, `apply=`):

| High Phase | Normal Cause | Action to Take |
| :--- | :--- | :--- |
| `scan=` (>5s) | First session on a large composite build (or after `--refresh` / `settings.gradle` edit). | Normal once; cached on disk for subsequent sessions (`scan=` drops to <100ms). |
| `compile=` (>5s) | **First edit** in an uncached module (records compiler args via Gradle once), OR a `.java` file / KSP annotation skeleton changed (requires Gradle). | Subsequent Kotlin edits in that module run in-process (`compile=` drops to 200ms–1.5s). Check `verbose-*.log` to see if Gradle ran and why. |
| `dependents=` (>1s) | A public signature, `inline` function, or `const val` changed, triggering targeted caller recompilation. | Normal; only affected caller files recompile (shown on a `[RELOADING] files=[Caller.kt (uses what Edited.kt changed)]` line). |
| `apply=` (>1s) or `AGENT_TIMEOUT` | App main thread is blocked (ANR, heavy work, or paused on a JDWP breakpoint). | Resume/detach any active JDWP session (`debroid resume` / `debroid detach`), or force-stop & relaunch app. |

### 4.3 Decision Tree: `[RELOADED]` Printed, But Screen Didn't Change
Check these in order—do not blindly re-edit:
1. **`recomposed=0`** $\rightarrow$ The edited `@Composable` is not currently rendered on screen (wrong tab/destination/dialog). Navigate to that screen first.
2. **`ui=ACTIVITY_RECREATE`** $\rightarrow$ The Activity recreated and returned to its initial screen/tab. Check UI layout and re-navigate.
3. **Edited code is inside a callback (`onClick`, `ViewModel` handler, `LaunchedEffect` keyed on unchanged value)** $\rightarrow$ Tap the control or re-trigger the event so the new method body runs.
4. **Multiple devices connected** $\rightarrow$ Run `adb devices`; ensure `ANDROID_SERIAL` points to the device you are viewing.
5. **Edited file is in an unreachable module or ignored source set (`src/test`, `src/androidTest`)** $\rightarrow$ Check `verbose-*.log` (`layout scan: total=... reachable=...`). If dependencies changed externally, restart watcher with `--refresh`.

### 4.4 Complete Error Code & Symptom Recovery Table

| Output / Error Code | Exact Cause | Immediate Fix |
| :--- | :--- | :--- |
| `code=APP_NOT_RUNNING` *(at startup)* | App is not running on the target device. | Launch it (`adb shell am start -n <app_id>/<MainActivity>`) and start the watcher. |
| `code=APP_NOT_RUNNING` *(mid-session)* | App crashed or was force-stopped. | **Do NOT restart the watcher.** Relaunch the app—the running watcher auto-detects the new PID and reapplies all session edits. |
| `code=APP_NOT_DEBUGGABLE` | App not installed, wrong flavor/suffix `<app_id>`, or release APK installed. | Verify with `adb shell pm list packages \| grep <name>`, install debug variant (`./gradlew :<app>:install<Variant>`), and retry. |
| `code=PROJECT_SCAN_FAILED` or `INVALID_JAVA_HOME` | Gradle discovery failed (wrong JDK, missing required `-P` property, or composite root mismatch). | Read the surfaced message; pass `--java-home <jdk_path>` and/or `--gradle-args="-Pkey=val"`, and ensure `-d` points to the root containing `settings.gradle(.kts)`. |
| `code=NO_APP_MODULE` | `-d` does not contain the `com.android.application` module for `<app_id>`. | Pass `-d <path/to/gradle/root>` (or umbrella composite root). |
| `code=DEX_FAILED` or `DIFF_FAILED` | Internal debroid dexing or bytecode-diff error (full message joined with ` \| `). **Not a bug in your app code.** | Do not edit app code to work around it. Inspect `verbose-*.log`; try restarting with `--refresh` if compiler args/SDK changed. Otherwise continue via fallback install and ask the user at task end whether to report the Debroid bug. |
| `code=ADB_PUSH_FAILED` or `RUN_AS_COPY_FAILED` | Device disconnected, multiple devices without `ANDROID_SERIAL`, storage full, or restricted OEM `run-as`. | Check `adb devices`, set `ANDROID_SERIAL` if >1 device, check `adb shell run-as <app_id> true`, and retry. |
| `code=UNSUPPORTED_ABI` | Target device/emulator ABI is not `arm64-v8a` or `x86_64` (e.g. 32-bit `armeabi-v7a` / `x86`). | Switch to an `arm64-v8a` or `x86_64` device/emulator, or use standard Gradle `installDebug`. |
| `code=AGENT_TIMEOUT`, `ATTACH_AGENT_FAILED`, `JVMTI_INIT_FAILED`, `MANIFEST_NOT_FOUND` | Main thread frozen (ANR or paused JDWP breakpoint) or app died mid-attach. | Check `debroid stop` / `debroid resume` if JDWP was active; check `adb logcat -d -s debroid-hotreload:I AndroidRuntime:E`; relaunch the app if hung. |
| `code=COMPOSE_NO_FRAME` | The agent applied the bytecode after a prior Compose error and could not confirm that the recomposer resumed normal frame processing. | Capture the frame as in Step 3 and inspect `adb logcat -d -s debroid-hotreload:I ComposeInternal:E`. Relaunch the app if state-driven updates remain paused. |
| `code=FALLBACK_DISABLED` | `--no-fallback` was passed on a resource/manifest/build-script/hierarchy change. | Revert the incompatible edit, or restart the watcher **without** `--no-fallback`. |
| `code=FALLBACK_FAILED` | Gradle `install<Variant>` failed during automatic fallback (resource merge, KSP/Dagger, or build error). | Read the message, fix the underlying build error (verify with `./gradlew :<app>:install<Variant>`), relaunch the app, and continue. |
| `[RUNTIME_ERROR] ... Expected the @HiltViewModel-annotated class ...` | Brand-new `@HiltViewModel` added mid-session without regenerating `:app`'s Hilt root component. | Stop watcher, run `./gradlew :<app>:install<Variant>`, relaunch app, and restart watcher. |
| Saved file, but `[RELOADING]` never appeared (or `--once` printed `[UNCHANGED] files=[]`) | File saved before `[WATCHING]`, wrong `-d`, file under `src/test`/`src/androidTest`, module unreachable, OR watcher already finished >5s before `--once` ran. | Check `tail -n 5 "$LOG"` first (reload may already be done); otherwise confirm `[WATCHING]` printed, verify module reachability in `verbose-*.log`, or restart with `--refresh`. |
| Unexpected `NullPointerException` / `NoSuchMethodError` after restarting a stopped watcher on a cold-launched app | App was force-stopped & cold-launched while the watcher was stopped (so the process runs the base APK, not previous RAM patches). | Run `./gradlew :<app>:install<Variant>`, launch the app, and start a fresh watcher. |

---

## 5. Hot-Reload-Friendly Coding Matrix (In-Place vs. Reinstall)

| Code Change | Runtime Behavior | Best Practice |
| :--- | :--- | :--- |
| **`@Composable` text, modifiers, styling, colors, lambdas** | **In-place (`COMPOSE_HOT_RELOAD`)**, `state_reset=0`, `added=0`, `statics_rerun=0`. | Freely tweak styling/copy/logic—sibling & local `remember` state stays intact. |
| **Adding/removing `@Composable` calls inside a composable** | **In-place (`COMPOSE_HOT_RELOAD`)**, resets only that composable's scope (`state_reset=1`). | Sibling composables and navigation back stack keep their state. |
| **`LazyColumn` / `LazyRow` / `LazyGrid` `item { }` or `items(...)` edits** | **In-place (`COMPOSE_HOT_RELOAD`)**. When the builder changes, Compose recreates its owning group and item subcompositions together (`state_reset>=1` when mounted). | Check the updated rows, then tap an existing row control that changes screen state. Scroll may reset with the group. |
| **`remember { ... }` / `collectAsState*()` changes** | Preserved when unchanged; auto-reset for that composable only when `remember` calls or flow sources change. | Keep existing `remember` calls in the same order when only tweaking visuals if you want local state preserved. |
| **Adding properties/params to `data class`, functions, or `ViewModel`** | **In-place (`JVMTI_STRUCTURAL_SWAP`)** + automatic caller recompilation when default values are provided. | **Give new parameters/fields default values** (e.g. `val filter: Filter = Filter.All`). Pre-existing heap instances read `0`/`false`/`null` for brand-new fields until reconstructed. |
| **`ViewModel` `init {}`, `StateFlow`, & `combine(...)` pipelines** | **In-place** + automatic `ViewModelStore` eviction (Activity, Fragment, Navigation). | Changing `combine(2 flows)` $\rightarrow$ `combine(4 flows)` hot-swaps in place and recreates active `ViewModel`s. |
| **`interface` / `sealed interface` default methods & `const val` / `inline` functions** | **In-place**; callers of changed `const val` / `inline` / signatures are automatically detected and recompiled without full Gradle builds. | Edit shared default methods, `const val`s, and `inline` utilities freely across modules. |
| **`coreLibraryDesugaring` (`java.time.*`, `java.nio.*`, JDK backports)** | **In-place**—automatically desugared with the app's own `D8` version & `minSdk`. | Use `java.time.*` freely even on `minSdk < 26`. |
| **Adding/removing abstract interface methods, or changing `superclass` / `: Interface` on a named class** | **Pre-flight `[FALLBACK_REINSTALL]`** (`INTERFACE_STRUCTURE_CHANGED`, `INTERFACE_HIERARCHY_CHANGED`, `SUPERCLASS_CHANGED`). | Batch class-hierarchy edits together so fallback `install<Variant>` runs at most once. |
| **Hilt / Dagger / KSP (`@HiltViewModel`, `@Inject`, `@AndroidEntryPoint`)** | Existing Hilt classes hot-swap in place (KSP auto-skipped when DI skeletons don't change). Brand-new `@HiltViewModel` / `@Provides` requires `:app` Hilt codegen. | Run `./gradlew :<app>:install<Variant>` once after adding a brand-new `@HiltViewModel` or DI binding. |
| **XML resources (`res/**`), `AndroidManifest.xml`, `build.gradle*`, `settings.gradle*`, `*.versions.toml`** | **Automatic `[FALLBACK_REINSTALL]`** (`RESOURCE_CHANGE` or `BUILD_CONFIG_CHANGE`, clearing cached compiler args). | Batch XML/manifest/dependency edits together before saving so fallback runs once. |

---

## 6. Strict Anti-Patterns (Never Do These)

| Don't | Do Instead |
| :--- | :--- |
| Run `javap`, `dexdump`, or inspect `.class`/`.dex`/`build/` artifacts to debug hot reload. | Read `[STATUS]` lines, `~/.debroid/hotreload/verbose-*.log`, and `adb logcat -d -s debroid-hotreload:I`. |
| Modify `build.gradle(.kts)`, compiler flags, or plugins to work around hot-reload behavior. | Pass `--java-home`, `--gradle-args`, or `--refresh` to `debroid hot-reload`. |
| Restart `debroid hot-reload` on `[COMPILE_ERROR]`, `[RUNTIME_ERROR]`, or app crash/restart. | Fix the code (and relaunch app if `crashed`); the active watcher stays warm and auto-reapplies edits. |
| Poll with `sleep N && cat hotreload.log` loops after saving files. | Use your harness's native live stream (e.g. Claude `Monitor`, Codex PTY, Antigravity `command_status`) OR run `debroid hot-reload <app_id> -d <project_dir> --once` as an exact synchronous barrier. |
| Keep a suspended JDWP breakpoint (`debroid attach --suspend` / paused `BREAKPOINT_HIT`) active while hot-reloading. | Resume (`debroid resume <session_id>`) or detach (`debroid detach <session_id>`) before saving—JVMTI `attach-agent` needs an unpaused main thread. |
| Edit app code when seeing `[ERROR] code=DEX_FAILED` or `DIFF_FAILED`. | Recognize it as a Debroid tool failure (not a user code bug); check `verbose-*.log`, retry with `--refresh` if needed, and offer to report the Debroid issue at task end. |
