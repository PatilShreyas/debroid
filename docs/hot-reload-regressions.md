# Hot reload regressions: guidelines

The last round fixed what it set out to fix. A save that fixes a runtime error no longer repeats the old error, and
renumbered Compose lambdas are now paired by content, which cut a list-item patch from 117 classes to 41. But the
same round introduced two regressions that are worse than what they replaced:

- Adding an item to a `LazyColumn` now crashes the screen. Before, it applied with too many classes.
- A save that fixes a runtime error reports `[RELOADED]`, but the screen keeps showing the frame from before the error.

Both report success or a misleading error, so an agent can't tell from the terminal line what went wrong. This page
gives the evidence for each, where it comes from, the fix, and how to tell it worked.

- [The numbers](#the-numbers)
- [1. Keep every lambda field pointing at its own lambda](#1-keep-every-lambda-field-pointing-at-its-own-lambda)
- [2. Redraw after a fix that follows an error](#2-redraw-after-a-fix-that-follows-an-error)
- [Order of work](#order-of-work)
- [How to verify](#how-to-verify)

---

## The numbers

Measured on a composite build (`includeBuild`) whose app reaches 105 modules, AGP 8.13 (D8 8.13.19), Kotlin 2.1.10,
on an arm64 emulator with JDK 21. The APK was installed fresh before each run, and the app kept one process.

| # | Edit | Result |
|---|---|---|
| 1 | Change a string literal in a composable | ✅ 2.6 s, `redefined=4` |
| 2 | Add a comment | ✅ `[UNCHANGED]` |
| 3 | Add a `Text(...)` call, then revert it | ✅ about 1 s each, `redefined=1` |
| 4 | Add an `item { }` at the top of a `LazyColumn` | ❌ `[RUNTIME_ERROR] recovered ClassCastException: androidx.compose.foundation.lazy.LazyItemScopeImpl cannot be cast to androidx.compose.foundation.layout.RowScope (ListScreen.kt:435)`, and the item never shows |
| 5 | Every later save in that file | ❌ the same error each time, even after the edit is removed |
| 6 | Throw from a composable (no lazy list involved) | ✅ `[RUNTIME_ERROR] recovered IllegalStateException: hr boom (AppScreen.kt:205)` |
| 7 | Fix it and save | ⚠️ `[RELOADED] redefined=1 recomposed=14`, but the screen still shows the frame from before the throw, 3 s later |
| 8 | Save any other change | ✅ the screen catches up and shows both edits |

Edits 6 and 7 reproduced three times out of three. Line 435 in edit 4 is a `TextButton(onClick = ...) { Text("Go") }`
in a dialog, far from the list.

## 1. Keep every lambda field pointing at its own lambda

**What fails.** Edit 4 compiled, was paired and was applied:

```
[VERBOSE] paired by content: ComposableSingletons$ListScreenKt$lambda-2$1 -> ComposableSingletons$ListScreenKt$lambda-1$1
[VERBOSE] paired by content: ComposableSingletons$ListScreenKt$lambda-3$1 -> ComposableSingletons$ListScreenKt$lambda-2$1
... (76 pairs, every one shifted by one)
[VERBOSE] reload applied: mode=JVMTI_STRUCTURAL_SWAP redefined=40 added=13 recomposed=14 state_reset=1 statics_rerun=1
```

On the device, the new item went in as `lambda-1$1$hr1`. `ComposableSingletons$ListScreenKt` was structurally
redefined and its `<clinit>` re-run.

The shift itself is right. But the next frame called a `RowScope` lambda (the `Text("Go")` button content at line
435) from a `LazyItemScope` call site (the new item). So at least one `lambda-N` field, or the getter that returns it,
now hands out the wrong lambda.

The screen stays broken on every later save. The wrong objects are in static fields, and no later patch re-runs
those initializers.

**Where to look.** The repeated lambdas are the strongest lead. That file has a dozen dialogs, each with the same
`confirmButton = { TextButton(...) { Text("Go") } }` and `dismissButton = { ... Text("Cancel") }` lambdas. Those
lambdas have identical normalized content, and the crash is in one of them. Check these three places in order:

- **Duplicates in the content pairing.** `computeRenamableClassContentKey` maps every sibling reference to
  `SIBLING_RENAMABLE`, so all the "Go" lambdas share one key, and all the "Cancel" lambdas share another. If pairing
  matches same-key classes in anything but file order, one dialog's slot can get another dialog's class. Across
  dialogs that's harmless, but a slot pointing at a class of another arity or receiver type is not.
- **The name-based drop running before pairing.** Edit 4 logged `dropped ComposableSingletons$...$lambda-1$1 (lines
  only)` and about 60 more such drops, alongside the pairs. A class on disk dropped because it equals its **namesake**
  in the app was not compared with its **pair**. Pairing must happen first, and the drop check must compare each class
  with the running class it's paired with.
- **The holder's static initializer.** `prepareStaticFieldUpdates` keeps unchanged `<clinit>` segments and re-runs
  the changed ones. It compares the bytes after `activeRenames` is applied with the running bytes. With `stripHrRenames`
  and positional group keys, check that a segment counts as changed whenever its `getstatic`/`new` names a different
  running class than before. If it doesn't, the field keeps the object of its old class, which now holds the next
  lambda's code.

**What to change.**

1. **Pair first, then drop.** Build the full `disk name → running name` map before any unchanged-class check. Run
   `hasExecutableBytecodeChange` against the paired running class, not the class of the same name.
2. **Make duplicate pairing deterministic.** Among classes with the same content key, pair in file order: the
   `lambda-N` order within the same owner. Never pair two classes on disk with one running class.
3. **Check the result before applying it.** After building the patch for a `ComposableSingletons` class, simulate
   its `<clinit>` segments. For each `lambda-N` field, work out which running class its initializer instantiates and
   which segments are kept. Then compare with what the compiled class on disk wants for that field, mapped through the
   pairing. If any field would end up holding a different class, don't apply: fall back to sending the class with a
   full `<clinit>` re-run, and log the field.
4. **Add a regression test** from this case: a file with an unscoped lambda at the top, several identical
   `{ Text("Go") }` lambdas below it, and a new lambda inserted before them. Assert the field-to-class mapping of the
   patched holder, not just the class counts.

**How to tell it worked.** Adding an `item { }` at the top of a `LazyColumn`, in a file with many repeated dialog
lambdas, shows the new row. Opening any dialog in that file still shows its own buttons. The result line reports
`redefined<=3 added<=2` (redefined only the item's call site and the holder). If step 3 had to fall back, it reports
more, but never a `ClassCastException`.

## 2. Redraw after a fix that follows an error

**What fails.** For edit 7 the device log shows the class redefined and the result written, but none of the
`Cleared stale cached slot(s)` and `Called CompositionImpl.invalidateAll()` lines every other save logs:

```
I debroid-hotreload: RedefineClasses succeeded for ...ComposableSingletons$AppScreenKt$lambda-1$1
I debroid-hotreload: Wrote result to .../result.txt: status=OK mode=JVMTI_HOT_SWAP redefined=1 ... recomposed=14
```

The path for a save made while Compose holds an error is new in the last commit. In `hotreload_agent.cpp`:

1. `had_prior_compose_error` is read from Compose's error state.
2. `clearCompositionErrors()` is called straight away.
3. For each composition, `had_prior_compose_error` skips `clear_stale_lambda_slots` and
   `invalidate_single_composition`, yet sets `triggered` and adds one to `recomposed_count`.
4. The redraw is left to `retryFailedCompositions()`.

The screen doesn't change, so step 4 didn't recompose anything. The most likely reason is step 2: once the errors
are cleared, there may be no failed composition left to retry. And `recomposed=14` counts compositions that were
never invalidated, so the result line claims a redraw that didn't happen.

**What to change.**

- **Call `retryFailedCompositions()` before `clearCompositionErrors()`, not after.** Then clear only once the retry
  has run and Compose reports no new error.
- **Invalidate anyway.** After the retry, run the normal per-composition path (`clear_stale_lambda_slots` and
  `invalidate_single_composition`) for compositions that hold redefined scopes. The same code was skipped on the
  assumption that the retry covers it, and it doesn't.
- **Count only what was invalidated.** Add to `recomposed_count` only when a composition was invalidated or retried.
  Then `recomposed=0` after a fix is a visible sign that the screen didn't redraw.
- **Confirm a frame was drawn.** The agent already waits for the Recomposer's change count to move. On this path,
  treat "no new frame" as a reload that didn't take effect on screen, instead of reporting `[RELOADED]`.

**How to tell it worked.** Throw from a composable and save, then fix it and save: the fixed text is on screen
within a second, and the line is `[RELOADED]` with `recomposed>=1`. Repeat it three times in a row.

## Order of work

1. **Section 2.** It's local to one path in the agent, and today every fix after an error looks applied but isn't.
2. **Section 1.** It needs the regression test first, then pairing-before-drop, then the check on the result. Ship
   the check even if the root cause is found sooner: a wrong field mapping must never reach the device.

## How to verify

Run against a large multi-module app with a fresh install and one watcher. Read the screen after every save, not
only the terminal line:

| # | Edit | Expected terminal line | Expected screen |
|---|---|---|---|
| 1 | Add an `item { }` at the top of a `LazyColumn` in a file with many repeated dialog lambdas | `[RELOADED] redefined<=3 added<=2` | the new row |
| 2 | Open a dialog from that file | — | its own buttons |
| 3 | Throw from the new item | `[RUNTIME_ERROR] recovered ... (<file>:<line>)` | the previous frame |
| 4 | Fix it with a new label | `[RELOADED] recomposed>=1` | the new label |
| 5 | Throw and fix again | the same two lines | the new label |
| 6 | Change a literal in a lambda near the bottom of that file | `[RELOADED] redefined=1` | that text changed, the others not |
| 7 | Remove the item | `[RELOADED] added=0` | the list as installed |

Then run the saves from the earlier guides again to check that nothing else regressed.
