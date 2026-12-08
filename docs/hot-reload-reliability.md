# Hot reload reliability: guidelines

The warm compiler made the compile step fast: a saved file now compiles in about 3 s on a large composite build
instead of 30 s or more through Gradle. But a reload must also get through D8, apply in place, and say what it did,
and today the first edit still fails before it reaches the device. This page lists what stands between the current
build and a reload that works on every save, with the fix for each and how to tell it worked.

- [The numbers](#the-numbers)
- [1. Dex with the app's D8, and only with flags it accepts](#1-dex-with-the-apps-d8-and-only-with-flags-it-accepts)
- [2. Report tool failures as tool failures](#2-report-tool-failures-as-tool-failures)
- [3. End every save with one line that says what happened](#3-end-every-save-with-one-line-that-says-what-happened)
- [4. Tie saved patches to the installed app, not to file times](#4-tie-saved-patches-to-the-installed-app-not-to-file-times)
- [5. Reset lazy-layout builders that changed](#5-reset-lazy-layout-builders-that-changed)
- [6. Find the 18 s in `diff`](#6-find-the-18-s-in-diff)
- [Order of work](#order-of-work)
- [How to verify](#how-to-verify)

---

## The numbers

Measured on a composite build (`includeBuild`) whose app reaches 78 modules, AGP 8.13 (D8 8.13.19), Kotlin 2.1.10,
build-tools 34 to 37 installed, on an arm64 emulator with JDK 21. The APK was installed fresh from the workspace
before the watcher started.

| Step | Result |
|---|---|
| Watcher start | `[WATCHING] modules=78 scan=15398 snapshot=1619 warmup=295`, about 17 s |
| First edit: a string literal in a composable | `compile=15438` (32 s recording compiler arguments, once), `diff=18122`, then D8 fails after 131 ms |
| Kotlin compile of that file, warm compiler | 2.8 s, including the compiler's own warm-up |

The failure:

```
[COMPILE_ERROR] module=com.example.AppNavHostKt$AppNavHost$5 compile=15438 d8 failed for com.example.AppNavHostKt$AppNavHost$5: Error in :
Unknown option: --verbose-synthetic-names
```

The same edits, run through the pipeline these sections describe, on the same build:

| Edit | Result |
|---|---|
| String literal | 1.0 s (compile 0.5, dex 0.2, apply 0.3), 1 class redefined, state kept |
| Literal plus a new composable call | 4.4 s on the module's first edit, 1 composable's state reset |
| New item in a `LazyColumn` (structural) | 1.8 – 2.4 s, 1 class added, 5 composables reset, the rest kept |

So the target is **1 – 3 s on every save**, with the first edit in a module allowed a few seconds more.

## 1. Dex with the app's D8, and only with flags it accepts

**What fails.** `IncrementalDexCompiler.d8BaseFlags` adds `--verbose-synthetic-names` when either check passes:

- the folder holding the D8 path is build-tools 37 or later (`btMajor >= MIN_VERBOSE_SYNTHETIC_D8_MAJOR`), or
- the app's D8 version is 8.3 or later.

Both pass here. But `executeD8` runs the app's D8 jar in-process (`resolvedAppD8.d8Jar`, `builder-8.13.2.jar`), not
the build-tools one, and that jar rejects the option. The first check reads the version of one D8 and then runs
another. The second check's 8.3 cutoff is wrong.

**What to change.**

1. **Pass only flags every D8 accepts:** `--debug --file-per-class --min-api <n> --lib <android.jar> --output <dir>`,
   plus `--classpath` only below API 24 (see the previous guide). Today debroid relies on
   `--verbose-synthetic-names` to keep the names of D8's synthetic classes (desugared lambdas and the like) stable
   between patches. D8 numbers synthetics per class, so adding one lambda renumbers the others and they stop matching
   the running app. Instead of keeping those names stable, rename them after D8 runs:
   - Find every class in the patch's dex that has the `com/android/tools/r8/annotations/SynthesizedClass` annotation.
     Do this before the annotation is neutralized.
   - Give each one a fresh `$hr<n>` name, and rewrite every reference to it with dexlib2's `DexRewriter`.
   - They then always go in as new classes. The old ones stay loaded and unused.

   This works with every D8 version, and it makes the flag unnecessary. debroid already renames kotlinc's anonymous
   classes this way before D8 (`detectAndRegisterAnonymousClassRenames`), so this is the dex-level counterpart.
2. **If a flag is ever needed, gate it on the jar that will run.** Read the version from that jar's
   `r8-version.properties` (`version.version`), not from a directory name. If D8 answers `Unknown option`, retry once
   without the flag and remember that for the session, so a wrong version rule costs one retry and not every reload.
3. **Use that one D8 for every dex step:** per-class patches, new classes (`new_classes_*.dex`) and merges. The app's
   D8 is already found from the `~~D8{...}` marker in the APK (`AppD8Resolver`), so it's the only one to use.

**Why one D8 matters beyond flags.** D8 versions disagree on the access flags of the methods they keep for lambdas.
D8 8.13 keeps a lambda's body `private` and calls it through a `$r8$lambda$` bridge. D8 9.2 (build-tools 37) drops
`private` instead. A patch dexed with a different D8 than the APK's changes the modifiers of every such method, which
ART refuses to redefine. If only some steps use the wrong D8, a new class can end up calling a method that is still
`private` in the running app. That gives the `IllegalAccessError` seen earlier after adding a composable call.

**How to tell it worked.** `[VERBOSE]` shows the one D8 jar and version used for every dex call of a pass, and the
literal edit above ends in `[RELOADED]`. Test with build-tools 37 installed and an app on AGP 8.x: that combination is
where the two D8s disagree.

## 2. Report tool failures as tool failures

**What fails.** The D8 failure above came out as `[COMPILE_ERROR]`:

- `module=` held a class name, not a module.
- The message stopped at the first line (`Error in :`). The real cause was on the next line, which only reaches a
  reader who greps the verbose log.

`[COMPILE_ERROR]` tells the agent to fix its source, and there was nothing to fix.

**What to change.**

- Keep `[COMPILE_ERROR]` for errors from kotlinc and javac on the user's code, with `<File.kt:line:col> <message>`.
- Report every other failure in the pipeline (D8, diffing, dex fixups, push, agent attach) as
  `[ERROR] code=DEX_FAILED` (or `DIFF_FAILED`, `PUSH_FAILED`, and so on). Give its whole message on one line, with
  newlines joined by ` | `.
- Keep watching after any of these. The skill should tell the agent this is a debroid bug to report, not a code
  error to fix.

**How to tell it worked.** Force the old flag back on and save: the line is `[ERROR] code=DEX_FAILED ... Unknown
option: --verbose-synthetic-names`, and the next save still reloads.

## 3. End every save with one line that says what happened

An agent learns everything from the status stream, so each save should end in exactly one terminal line. That line
should say enough to decide whether the screen needs checking.

**What to add to `[RELOADED]`:**

| Field | Why |
|---|---|
| `redefined=N added=M` | How many classes changed in place and how many are new. Replaces `classes`/`new_classes`, which mix the two once dependents are recompiled. |
| `recomposed=N` | How many compositions were redrawn with the new code. `0` with `ui=COMPOSE_HOT_RELOAD` means nothing on screen changed. |
| `state_reset=N` | How many composables lost their `remember` state. The agent then knows a field it filled or a scroll position it set is gone. |
| `statics_rerun=N` | How many classes had a changed top-level `val` or companion constant re-run. |
| per-phase times | Already there. Keep them. |

**Other terminal lines:**

- `[UNCHANGED] files=[...]` for a save that compiles to the same code: whitespace, comments, or code that only
  moved. This tells an agent waiting on the save that it was seen, instead of leaving it waiting for a line that
  never comes.
- `[RUNTIME_ERROR]` on one line, with the exception class, message and first frame in app code, never cut short.
  Also say which kind of error it was:
  - `recovered`: Compose caught it and still shows the previous frame, so fixing the code and saving is enough.
  - `crashed`: the process died. Say whether the watcher will reapply the earlier edits when the app is opened again.

**How to tell it worked.** Every save in the [verification script](#how-to-verify) produces exactly one terminal line,
and the comment-only save produces `[UNCHANGED]`.

## 4. Tie saved patches to the installed app, not to file times

ART's structural redefinition can add members but never remove them. debroid already keeps every patch a superset of
what the app runs, in two places:

- at the class level, by copying removed members back in (`AdditiveClassMerger`), and
- at the dex level, by merging in members from earlier patches and the installed dex (`resolvePreviousDexMembers`).

What's left is knowing **which** code the app runs once the watcher has restarted.

**What fails.** At startup, `IncrementalDexCompiler` does three things:

- reloads earlier patches' dex from `build/tmp/debroid-hotreload/<variant>`,
- keeps only patches newer than the module's build outputs (`dexFile.lastModified() >= baselineTimestamp`), and
- takes the class-level baseline from the build outputs.

File times don't say what is installed, and that goes wrong both ways:

- **A build that doesn't reinstall** (such as `assembleDebug` or a `clean` build) makes the outputs newer. The saved
  patches are dropped while the app still runs them, so the next save is compared with code the app doesn't have.
- **A reinstall from another tool that leaves the outputs as they were** keeps the saved patches, though the app no
  longer runs them.

In both cases the class baseline is the build output, not the class that the last patch put into the app.

**What to change.**

- Save each applied patch's class files next to its dex, so the class-level diff after a restart starts from what the
  app runs.
- Record the app's install time (`dumpsys package <app_id>`, `lastUpdateTime`) with the saved patches. Keep them while
  it matches, and clear them when it changes, whatever the file times say.
- Store them per device and app, not per module output directory. Two emulators running the same app may hold
  different patches.

**How to tell it worked.**
- Add a lambda, save, remove it, save: both saves end in `[RELOADED]`.
- Stop the watcher, run `assembleDebug` without installing, start the watcher again and change a literal: it reloads
  in place without falling back.
- Then run `installDebug` and change it again: the saved patches are cleared, and that is logged.

## 5. Reset lazy-layout builders that changed

A `LazyColumn`, `LazyRow` or lazy grid runs its `content` builder once, and keeps the items it declared for as long as
that builder instance lives. Compose remembers the instance, so a patch that adds an `item { }` redefines the builder
lambda's code, but the running list never calls it again unless that group is recreated. `ClassBytecodeAnalyzer` has
no rule for lazy-layout scopes, so check this case first: if the reload reports success and the list looks the same,
this is why.

**What to change.** When a changed method is the body of a lambda that is created inside a composable and invoked
with a `LazyListScope`, `LazyGridScope` or `LazyStaggeredGridScope`, reset the group of the composable that creates
it. To find that lambda, read the third bootstrap argument of its `invokedynamic`. That group's state is lost (the
scroll position included), so count it in `state_reset`. Every other composition keeps its state.

**How to tell it worked.** Add an `item { Text("new") }` at the top of a `LazyColumn` and save. The new row shows,
`state_reset=1`, and state elsewhere on the screen is kept.

## 6. Find the 18 s in `diff`

The first pass reported `diff=18122` for one file and ten classes. Part of that may overlap with the 32 s spent
recording compiler arguments, but the class comparison itself should take milliseconds.

- Split the time into its parts in `[VERBOSE]`: loading the baseline, reading the classes, running the analysis, and
  computing dependents.
- Check that a second save of the same file reports `diff` under 100 ms.

If it doesn't, the likely causes are:

- reading the whole baseline snapshot again on every pass, or
- scanning every module's outputs when only the edited module's are needed.

## Order of work

1. **Section 1.** Nothing reloads until D8 runs, so this unblocks every other measurement.
2. **Section 2.** The next tool failure then names itself instead of looking like the user's compile error.
3. **Section 6.** With D8 fixed, warm reloads should land at 1 – 3 s. If they don't, this is the first place to look.
4. **Section 4.** This removes the `[FALLBACK_REINSTALL]`s that follow a watcher restart or a build that didn't reinstall.
5. **Sections 3 and 5.** These make the result line trustworthy and make list edits show up.

## How to verify

Run against a large multi-module app with a fresh install, one watcher, and these saves in order. Each save should
end in the line shown.

| # | Edit | Expected terminal line |
|---|---|---|
| 1 | Change a string literal in a composable | `[RELOADED] redefined=1 added=0 state_reset=0`, under 3 s warm |
| 2 | Add a comment | `[UNCHANGED]` |
| 3 | Add a `Text(...)` call to the same composable | `[RELOADED] state_reset=1` |
| 4 | Revert edit 3 | `[RELOADED]`, no fallback |
| 5 | Add an `item { }` at the top of a `LazyColumn` | `[RELOADED] added>=1 state_reset>=1`, new row on screen |
| 6 | Throw from a composable | `[RUNTIME_ERROR] recovered ...` on one line |
| 7 | Remove the throw | `[RELOADED]` |
| 8 | Stop and restart the watcher, change the literal again | `[RELOADED]`, no fallback |

Run it once with build-tools 37 installed and an AGP 8.x app, to cover section 1.
