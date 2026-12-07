# Hot reload performance: guidelines

`debroid hot-reload` documents **300 ms – 800 ms** per reload. On a large multi-module project it takes
**30 s – 100 s**. This page explains where that time goes and how to bring a reload down to a few seconds. Each
section says what to change, why, and how to tell it worked.

- [The numbers](#the-numbers)
- [Where the time goes](#where-the-time-goes)
- [1. Measure every phase](#1-measure-every-phase)
- [2. Take Gradle out of the save path](#2-take-gradle-out-of-the-save-path)
- [3. Recompile dependents without Gradle](#3-recompile-dependents-without-gradle)
- [4. Keep D8 to one warm call](#4-keep-d8-to-one-warm-call)
- [5. Watch only what the app runs](#5-watch-only-what-the-app-runs)
- [6. Stop the first edit from reinstalling](#6-stop-the-first-edit-from-reinstalling)
- [Order of work](#order-of-work)
- [How to verify](#how-to-verify)

---

## The numbers

Measured on a composite build (`includeBuild`) with 311 Gradle projects and `org.gradle.configuration-cache=false`,
on an arm64 emulator, with JDK 21 and the Gradle daemon warm.

| Edit | Result |
|---|---|
| String literal in a composable | 33 – 40 s, `JVMTI_HOT_SWAP` |
| First edit after an install | 25 – 31 s, `[FALLBACK_REINSTALL] reason=JVMTI_ERROR_60` or `_71` |
| A composable call added | 98 s, then `[RUNTIME_ERROR] IllegalAccessError` |

These are the Gradle commands debroid runs for that literal edit, run by hand with the same flags:

| `./gradlew :compileDebugKotlin -x :kspDebugKotlin --console=plain` | Time |
|---|---|
| No source change | 13 s: 2,337 tasks checked, none run |
| One literal changed | 18 s: 1 task run, 2,336 up to date |

So about **13 s of every reload is Gradle's fixed cost** (configuring every project and checking every upstream
task) before any code compiles. That leaves another **15 – 22 s** that nothing reports today.

A reload that skips Gradle and runs a warm compiler on the saved file alone takes **1 – 3 s** on a project this size.
That is the target.

## Where the time goes

A reload pass (`HotReloadSession` → `IncrementalDexCompiler.compileAndDex`) does this on every save:

1. `buildGradleTasksForModules` maps the changed files to tasks (`:<module>:compile<Variant>Kotlin`, plus
   `compile<Variant>JavaWithJavac` for Java).
2. `runGradleTasks` runs them through the Gradle Tooling API (`InProcessGradleRunner.tryRunTasks`), or `gradlew` if
   that fails. A warm connection saves the daemon start, but every call is still a full build: configuration, task
   graph, and an up-to-date check of every upstream task. KSP is skipped (`-x`) only when the file's annotations and
   signatures are unchanged.
3. For an edit marked as a cross-module change, it runs a **second** Gradle build over every transitive dependent
   module (`compileAndDex`, the `crossModuleChangedModules` block). This is the most likely reason the structural
   edit took 98 s.
4. `collectModifiedClasses` diffs the class output against the baseline. `packageDexPayloads` runs D8 two or three
   times (a per-class batch, sometimes a re-run, then a merge into `new_classes.dex`).
5. `JvmtiAgentInstaller.applyHotReload` pushes the dex and attaches the agent.

Only step 2 is measured so far. Steps 3 to 5 make up the unexplained 15 – 22 s.

---

## 1. Measure every phase

**Do this first.** Every later step needs a baseline, and right now `[RELOADED]` reports only a total.

- Time each phase and add the times to the event:
  ```text
  [RELOADED] mode=JVMTI_HOT_SWAP classes=1 new_classes=0 ui=COMPOSE_HOT_RELOAD duration=1840ms compile=620 dependents=0 diff=40 dex=310 push=380 apply=490
  ```
  Use the same phases for `[FALLBACK_REINSTALL]` (with `gradle_install=`) and `[COMPILE_ERROR]` (with `compile=`).
  This is the quickest way to know what to optimise, and it tells agents why a reload was slow.
- Time startup too (`[WATCHING]`): project scan, snapshot or indexing, warm-up.
- Leave verbose detail (each Gradle call and its duration, the number of class files diffed, D8 calls) to a
  `--verbose` flag or a log file in `~/.debroid/hotreload/`. The status stream should stay one line per event.

**Done when:** the phases add up to `duration`, and the literal edit above shows which phase holds the
unexplained 15 – 22 s.

## 2. Take Gradle out of the save path

This is the main change. A save should run **the module's own Kotlin compiler, already loaded, on only the saved
files**, with exactly the arguments Gradle used. Gradle runs at most once per module, to record those arguments.

### 2.1 Record the compiler arguments once per module

- The Kotlin Gradle plugin logs the compiler's full command line when run with
  `-Pkotlin.internal.compiler.arguments.log.level=warning`. Run the module's compile task once with that and
  `--rerun`. `--rerun` makes only that task run (and log) even when it is up to date; its dependencies stay up to
  date.
- Parse the logged line and keep everything except the source files and `-d`: `-classpath`, `-Xplugin=` (the Compose
  compiler and other plugins), `-P plugin:…` options, `-Xfriend-paths`, `-module-name`, `-jvm-target`, opt-ins.
  These are what make the output match Gradle's byte for byte, which the class diff and ART both depend on.
- Cache the line in `~/.debroid/hotreload/compile-args/`, keyed by project directory, task path and `--gradle-args`.
  Later sessions then start in seconds.
- In an included build the task logs its path inside that build (`:store:compileDebugKotlin` for
  `:feature:store:compileDebugKotlin`), so match the logged task by suffix.
- Record lazily: the app module at startup, any other module on its first edit there.
- **Put the class output directories back afterwards.** That Gradle run compiles the sources as they are now, so it
  would overwrite the baseline the diff compares against, and the edit would then be dropped as "no change". Copy the
  module's class directories before the run and restore them after. Gradle sees the outputs changed and recompiles
  those modules on its next real build, which is correct.

### 2.2 Keep the build's own compiler loaded

- Use the Kotlin version the module was built with. Read it from the `-Xplugin=` jar names in the recorded arguments
  (`kotlin-compose-compiler-plugin-embeddable-2.1.10.jar`). Bundling a compiler would produce different bytecode, and
  a different set of synthetic members is exactly what ART refuses (`JVMTI_ERROR_60` / `_71`).
- Resolve `kotlin-compiler-embeddable` and its runtime dependencies from the Gradle cache
  (`~/.gradle/caches/modules-2/files-2.1`) by walking their POMs, as Gradle resolved them. When an exact version is
  missing, take the newest cached one, which matches Gradle's conflict resolution.
- Load them in an isolated `URLClassLoader` whose parent is the **platform** class loader, so debroid's own Kotlin
  never mixes in. Call `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler.exec(PrintStream, String[])` reflectively. Keep
  the loader for the whole session, one per Kotlin version.
- A cold compiler costs seconds; a warm one compiles a file in under a second.

### 2.3 Compile only the saved files

Pass the saved files only, and build the classpath so the rest of the module still resolves:

1. Classes from earlier patches in this session go **first**. A second edit can then call a function the first edit
   added, and see its new signatures.
2. The recorded `-classpath`.
3. The module's own Kotlin and Java class output directories **last**, so every file not being recompiled resolves
   from Gradle's output.

Add the patch directory and the module's Kotlin output to `-Xfriend-paths` so `internal` declarations stay visible.
Keep each patch's `META-INF/*.kotlin_module` file so later compiles see top-level functions it added.

### 2.4 When Gradle is still needed

Fall back to the current Gradle path (or a reinstall) only when the recorded arguments can no longer be trusted:

- A Gradle build file, version catalog or `settings.gradle(.kts)` changed. Re-record that module's arguments, or
  reinstall if dependencies changed.
- A `.java` file changed. Compiling Java still needs Gradle, or `javac` with arguments recorded the same way.
- KSP or kapt output depends on the edit. The "skeleton" check in `InProcessGradleRunner.buildKspExclusionFlags`
  already detects this; use it to choose between the warm path and Gradle.
- Expose a `--refresh` flag that drops the cached arguments, for when someone changes dependencies or compiler
  plugins between sessions.

**Done when:** a literal edit in the app module shows `compile=` under 1.5 s, and the Gradle daemon logs no build
for it.

## 3. Recompile dependents without Gradle

The extra Gradle build over transitive dependents (step 3 above) should go.

- Decide from the **fresh bytecode**, not the module graph, whether anything outside the edited files needs
  recompiling. Only three changes reach other files: a member signature changed (callers still bind to the old
  method), an `inline` function's body changed (copies live in callers), or a `const` value changed (inlined into
  callers).
- Find the affected classes by scanning the watched modules' class outputs (patched classes first). Look for call
  sites of the old member, or for an SMAP and `$i$f$<function>` local that mark an inlined copy. Constants leave no
  bytecode reference, so find the source files that name them by text.
- Recompile only those files with the warm compiler and the arguments of **their** module (2.1), as a separate patch
  per module, and report them on their own line (for example `Foo.kt (uses what Edited.kt changed)`).
- When none of the three changes happened, which is true of nearly every UI edit, recompile nothing else.

**Done when:** a body-only or literal edit shows `dependents=0`, and a composable that gains a parameter recompiles
only the files that call it.

## 4. Keep D8 to one warm call

D8 is not the main cost today (debroid already runs it in-process and passes no `--classpath`), but it runs two or
three times per reload. Once the compile takes under a second, that starts to show.

- Run D8 once per patch with `--file-per-class`, and send one dex per class instead of merging them into
  `new_classes.dex` with a second call.
- Keep `InProcessD8Runner` warm and make sure it never falls back to a subprocess on the save path. A subprocess pays
  JVM start-up on every call.
- Keep passing no `--classpath` from API 24 up. Below API 24, D8 needs the classpath to add forwarding methods for
  interface default methods, and reading a large classpath can cost tens of seconds per patch, so add it only there.
- Use **the app's own D8 version**. The APK's dex names it (`~~D8{…"version":"8.13.19"}`); find that version in the
  Android Gradle plugin's `builder` jar in the Gradle cache, or in build-tools. D8 versions differ in the access flags
  they give lambda methods (8.13 keeps them `private`, 9.2 does not), and ART refuses to change access flags on
  redefinition. This may be behind the `IllegalAccessError` on structural edits: a new synthetic class in a separate
  dex calling a lambda method that is `private` on the running class.

## 5. Watch only what the app runs

On the measured project debroid watched all 311 modules, though the app depends on 81 of them. Every extra module
costs snapshot and indexing time at startup, and diff time when a dependents scan visits it.

- Read the app module's **compile classpath** for the installed variant. Every project dependency appears there as
  its output folder (`…/build/intermediates/…/<variant>/…`). Watch those modules and no others: build logic,
  `buildSrc`, other apps and their test fixtures cannot change the running app.
- List the build's projects once with a Gradle init script that prints them from `settingsEvaluated`, which needs no
  project configuration. Cache the list until a settings file changes.

## 6. Stop the first edit from reinstalling

Across two sessions and two screens, the **first** edit after a fresh install fell back with `JVMTI_ERROR_60` or
`_71` (a 25 – 31 s reinstall that loses state), and later edits swapped in place. To the user that is the slowest
reload of all.

- Two likely causes to check, using the phase timings and a dump of the rejected class:
  - The baseline came from Gradle's class output rather than what the device is running. A build that compiled the
    sources since the install (including debroid's own Gradle run) leaves them out of step.
  - The first compile produced a different set of synthetic members (lambda numbering, `access$` accessors) from the
    installed build, through a different compiler or D8 version or different arguments. Steps 2.1, 2.2 and 4 remove
    this source.
- Keep members the new compile dropped (`access$` accessors, `$r8$lambda$` methods), since ART refuses a
  redefinition that removes a method. Give D8's synthetic classes fresh names on every patch so they are always added
  as new classes, never redefinitions of a different lambda. Kotlin numbers lambda and `object :` classes by
  position, so rename any whose shape (interfaces or fields) changed. `AdditiveClassMerger` and the per-reload
  synthetic markers already cover part of this.

**Done when:** a text edit made straight after `installDebug` reports `[RELOADED]`, not `[FALLBACK_REINSTALL]`.

---

## Order of work

| Step | Effort | Expected effect on the literal edit |
|---|---|---|
| 1. Phase timings | Small | None yet; explains the unknown 15 – 22 s |
| 2. Warm compiler, no Gradle per save | Large | Removes 13 – 18 s; most of the gain |
| 3. Dependents from bytecode | Medium | Removes the second Gradle build on signature and structural edits |
| 6. First edit applies in place | Medium | Removes a 25 – 31 s reinstall per session |
| 4. One warm D8 call | Small | Sub-second savings once compile is fast |
| 5. Reachable modules only | Small | Faster `[WATCHING]` and dependent scans |

Expect roughly 2 s for a literal edit after steps 1 and 2, and 1 – 3 s for structural edits once steps 3 and 6 are
done. The documented 300 – 800 ms is realistic only for small projects; reword `skills/debroid-cli/references/hot-reload.md`
to give a range per project size.

## How to verify

Use one fixed benchmark, run before and after each step, on `sample-app` and on one large composite build (any
multi-module app with `includeBuild`):

1. Install the debug build, launch it, and start the watcher. Wait for `[WATCHING]`.
2. Put state on screen (type into a field, scroll a list), so a reset shows.
3. Save these edits one at a time, waiting for each result line:
   - a string literal (twice; the second is the warm number);
   - a new composable call;
   - a composable gaining a parameter that has a default value;
   - a `const val` change used by another file.
4. Record `duration` and each phase from the `[RELOADED]` lines, whether the process id stayed the same, and whether
   the on-screen state survived.

A step is done when its target phase drops and none of the four edits regresses from `[RELOADED]` to
`[FALLBACK_REINSTALL]` or `[RUNTIME_ERROR]`.
