# Hot reload follow-ups: guidelines

The precision work landed. A comment now ends in `[UNCHANGED]`, a literal edit sends 1 – 4 classes instead of 10,
static initializers re-run only when they changed (1 instead of 52), and runtime errors point at the line that threw.
Two problems are left. One is a new bug: a save that fixes a runtime error reports that error again. The other was
already there: adding one item to a `LazyColumn` still sends almost every class in the file. This page explains
where each comes from, the fix, and how to tell it worked.

- [The numbers](#the-numbers)
- [1. Don't report a fixed runtime error again](#1-dont-report-a-fixed-runtime-error-again)
- [2. Pair renumbered Compose lambdas by content, not by name](#2-pair-renumbered-compose-lambdas-by-content-not-by-name)
- [Order of work](#order-of-work)
- [How to verify](#how-to-verify)

---

## The numbers

Measured on a composite build (`includeBuild`) whose app reaches 105 modules, AGP 8.13 (D8 8.13.19), Kotlin 2.1.10,
on an arm64 emulator with JDK 21, with the APK installed fresh before the watcher started. The app kept one process
for the whole run.

| # | Edit | Result |
|---|---|---|
| 1 | Change a string literal in a composable | ✅ 2.7 s, `redefined=4 statics_rerun=0` |
| 2 | Add a comment | ✅ `[UNCHANGED]` in 0.95 s |
| 3 | Add a `Text(...)` call | ✅ 1.1 s, `redefined=1 added=1` |
| 4 | Revert edit 3 | ✅ 0.8 s, `redefined=1` |
| 5 | Add an `item { }` at the top of a `LazyColumn` | ⚠️ 2.8 s, `redefined=91 added=38 state_reset=1 statics_rerun=1` |
| 6 | Throw from that item | ✅ `[RUNTIME_ERROR] recovered IllegalStateException: hr boom (ListScreen.kt:352)` |
| 7 | Remove the throw | ❌ `[RUNTIME_ERROR] recovered IllegalStateException: hr boom`, though the reload applied and nothing threw |
| 8 | Restart the watcher, change the literal again | ✅ 2.6 s, `redefined=1` |
| 9 | Three more literal saves in the list's file | ✅ 0.9 – 2.0 s, `added=0` each |
| — | Revert both files in one save | ⚠️ 3.0 s, `redefined=92 added=25` |

For edit 5, a pipeline that pairs classes by content sends 1 class redefined and 1 added on the same build.

## 1. Don't report a fixed runtime error again

**What fails.** For edit 7 the device log shows a clean reload. No exception was thrown, and the agent wrote a
result with no `runtime_error`:

```
16:38:02.234 I/debroid-hotreload: RedefineClasses succeeded for ...ComposableSingletons$ListScreenKt$lambda-1$1
16:38:02.354 I/debroid-hotreload: Wrote result to .../result.txt: status=OK mode=JVMTI_HOT_SWAP redefined=1 added=0 ...
```

The terminal still said `[RUNTIME_ERROR] recovered IllegalStateException: hr boom`. That line has no location,
unlike the agent's line for edit 6, so it came from the host's logcat scan, not from the agent.

In `HotReloadSession`, after a successful apply:

1. If the agent reports `runtimeError`, the session prints it and **returns**.
2. Otherwise it calls `checkUncaughtProcessCrash`. That reads the last 150 logcat lines, takes the latest
   `ComposeInternal` block for the pid, and reports it unless it equals `lastReportedCrashBlock`.

On edit 6 the agent caught the error, so step 2 never ran and `lastReportedCrashBlock` was never set. On edit 7 the
agent found nothing, step 2 ran, found the `ComposeInternal: java.lang.IllegalStateException: hr boom` block from
edit 6 still within the last 150 lines, and reported it as new.

This is worse than a missing error. The agent is told its fix failed, so it keeps changing code that's already
correct.

**What to change.**

- **Only read logcat written since this reload started.** Note the device time before the push (or use
  `logcat -T '<time>'`), and ignore lines before it. This fixes the bug at its root, whatever path reported the
  error before.
- **Record what was reported on every path.** When the agent's error is printed, also record the logcat block it
  matches as `lastReportedCrashBlock`, so a later scan doesn't print it again.
- **Treat the agent's answer as final while the process is alive.** The agent reads Compose's own error state after
  the frame, so a logcat `ComposeInternal` block is only news when the agent saw no error and the block is newer
  than the reload. Keep the logcat scan for crashes, where the agent can't answer because the process died.

**How to tell it worked.** Throw from a composable, save, remove the throw, save. The second save ends in
`[RELOADED]`. Then add the throw back: it is reported again, because it's a new error from a new reload.

## 2. Pair renumbered Compose lambdas by content, not by name

**What fails.** Edit 5 recompiled 127 classes and counted 117 as modified. Only 10 were dropped as unchanged.

The Compose compiler moves composable lambdas that capture nothing into a `ComposableSingletons$<File>Kt` class, as
`lambda-1`, `lambda-2`, and so on, each backed by its own `lambda-N$1` class. **The numbers follow the order of the
lambdas in the file.** Adding one `item { }` gives it a number and shifts the number of every lambda after it.

`detectAndRegisterAnonymousClassRenames` pairs each class on disk with the running class **of the same name**. After
the shift, `lambda-12$1` on disk holds the code that was in `lambda-11$1`, and so on down the file. The result:

- Pairs whose superclass and interfaces happen to match (`hasClassHierarchyChange` is false) are redefined with
  another lambda's code. That's most of `redefined=91`.
- Pairs whose hierarchy differs, for example a lambda of a different arity, are renamed to `lambda-N$1$hr<k>` and
  added. That's most of `added=38`. The `$hr` names are visible in the verbose log of the following save.
- The `ComposableSingletons` class itself changes, because its getters now point at the shifted classes.

Removing the item shifts them back, which is why the revert also sent `redefined=92 added=25`.

The verbose log of edit 5 also shows D8 synthetics added for many dialog lambdas (`kept_running=1 added=1`). Their
owners reference the shifted classes, so their content changed too. They probably go away with this fix, but check
that after making the change.

The precision work's content matching covers D8 synthetics only, so this case is still open.

**What to change.** Before `detectAndRegisterAnonymousClassRenames` pairs by name, pair the renamable classes of each
outer class (`lambda-N$1`, `$1`/`$2` anonymous classes, `$inlined$` classes) by content:

1. For each candidate on disk and each running class of the same outer class, compute a key from the normalized
   code. This is the same normalization section 1 of the precision work uses: no line numbers, no
   `sourceInformation`, positional group keys. Also normalize the names of sibling classes it mentions, so that two
   lambdas that only reference shifted siblings still match.
2. Pair each class on disk with the running class that has the same key. Add `disk name → running name` to
   `activeRenames`, so every reference in the patch points at the class the app already has. Those classes then
   don't change, and section 1's check drops them.
3. Pair what's left by name, as today. Only a class with no partner gets a `$hr` name.

After this, adding an item leaves:

- the new lambda's class, added;
- the `ComposableSingletons` class, redefined, with its `<clinit>` re-run for the new field only (this already
  works);
- the class holding the `LazyColumn` call, redefined.

**Watch for duplicates.** Two lambdas with the same code, such as two identical `item { Divider() }`, have the same
key. Pair them in file order and never map two classes on disk to one running class. Otherwise one call site ends
up calling the other's class, which is harmless while they're identical but wrong as soon as one is edited.

**How to tell it worked.**

- Adding an `item { }` at the top of a `LazyColumn`, in a file with many composable lambdas, reports `redefined<=3`
  and `added<=2`.
- `[VERBOSE]` lists the pairs it made by content (`lambda-12$1 → lambda-11$1`).
- Removing the item reports about the same, not ninety classes.
- Editing a lambda further down the file afterwards still changes what that lambda shows, which proves the pairs
  point at the right running classes.

## Order of work

1. **Section 1.** It's small, and today it gives a wrong answer after every runtime error an agent fixes.
2. **Section 2.** It cuts the largest remaining patch, and the classes left in the app by every list edit. Measure
   the D8 synthetics from edit 5 again afterwards before touching `DexSyntheticRewriter`.

## How to verify

Run against a large multi-module app with a fresh install and one watcher, with these saves in order:

| # | Edit | Expected terminal line |
|---|---|---|
| 1 | Add an `item { }` at the top of a `LazyColumn`, in a file with many composable lambdas | `[RELOADED] redefined<=3 added<=2 statics_rerun<=1`, new row on screen |
| 2 | Throw from that item | `[RUNTIME_ERROR] recovered ... (<file>:<line>)` |
| 3 | Remove the throw | `[RELOADED]` |
| 4 | Throw again | `[RUNTIME_ERROR] recovered ...` |
| 5 | Remove it again | `[RELOADED]` |
| 6 | Change a literal in a lambda near the bottom of the file | `[RELOADED] redefined=1`, the new text on screen |
| 7 | Remove the item from edit 1 | `[RELOADED] redefined<=3 added=0` |

Then run the eight saves from the earlier guides again to check that nothing regressed.
