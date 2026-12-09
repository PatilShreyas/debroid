# Hot reload error recovery inside lazy items: guidelines

Recreating lazy scopes through Compose fixed the dead buttons after adding a `LazyColumn` item: the dialog opens
after the add, after a literal change inside the item, and after removing it. Every earlier save type still passes.

On `5c08c31`, fixing an exception thrown inside a lazy item could leave every state-changing button unresponsive.
The terminal reported the throw and the fix as recovered and reloaded, and the item's own text updated. Tapping
a button exposed the freeze.

This page gives the evidence, what the agent does on that path, what to log to pin the cause down, and how to test
it. It was measured on `5c08c31`.

- [Confirmed failure mode](#confirmed-failure-mode)
- [The numbers](#the-numbers)
- [What the agent does on this path](#what-the-agent-does-on-this-path)
- [1. Log the recomposer's state after recovery](#1-log-the-recomposers-state-after-recovery)
- [2. Recover a failed lazy item the way a title error recovers](#2-recover-a-failed-lazy-item-the-way-a-title-error-recovers)
- [3. Report a recovery that didn't take](#3-report-a-recovery-that-didnt-take)
- [4. Make the test press a button after every error](#4-make-the-test-press-a-button-after-every-error)
- [How to verify](#how-to-verify)

---

## Confirmed failure mode

The four-module composite sample reproduced the freeze on Compose Runtime 1.10.0-alpha04 when recovery
queued work before the failed root was restored. For a deterministic test, use two `ComposeView` roots on the same
window recomposer. In the primary root, register a `DisposableEffect` whose `onDispose` invalidates a
`RecomposeScope` captured with `currentRecomposeScope` in the sibling root. Then run the lazy-item throw and fix
below. The invalidation queues work while Compose is handling the error.

In this runtime, `resetErrorState()` can take the continuation that wakes the frame loop and leave it suspended.
The root redraws synchronously, but pending work stays queued and a row button cannot open its dialog. The agent
now resumes that continuation if Compose left it suspended and checks the affected recomposer before reporting a
successful reload. Use the Android CLI to capture the fixed frame first, then exercise both row buttons and
verify that a subsequent app-bar edit appears.

## The numbers

Same setup as the lazy-list guide: a composite build (`includeBuild`) whose app reaches 105 modules, AGP 8.13
(D8 8.13.19), Kotlin 2.1.10, an arm64 emulator, JDK 21, a fresh install and one watcher.

The screen is a `LazyColumn` of buttons. Two of them set flags held by the screen
(`var showStoreDialog by remember { mutableStateOf(false) }`) that show a dialog. The test taps a button, checks that
its dialog opens, and closes it with the dialog's Cancel button. The throw is
`item { if (true) error("boom"); Text("new") }`, and the fix removes `if (true) error("boom");`.

| Step | Result |
|---|---|
| Add `item { Text("new") }` | `[RELOADED] redefined=2 state_reset=1`, row shown; dialog opens ✅ |
| Make the item throw | `[RUNTIME_ERROR] recovered IllegalStateException: boom (ListScreen.kt:352)`; ❌ **no dialog opens, from either button** |
| Fix it | `[RELOADED] redefined=1 state_reset=1`, row shown; ❌ no dialog opens, after waiting 4 s too |
| Change a literal inside the item | `[RELOADED] state_reset=0`, new text shown; ❌ no dialog opens |
| Remove the item | `[RELOADED] state_reset=1`; ❌ no dialog opens |
| Change a literal in the top app bar | `[RELOADED] redefined=1`; ❌ **new text not shown** |
| Make the top app bar throw, then fix it | `[RUNTIME_ERROR] recovered`, then `[RELOADED] state_reset=1`; ✅ both dialogs open, all later saves fine |

It reproduced in both runs. In the first, the item was thrown and fixed twice in a row with the same result. The
same throw-and-fix in the top app bar alone, with no lazy error before it, leaves the dialogs working; that passed
twice.

So after a lazy-item error:

- saves that touch the item still reach the screen, because the agent recomposes the changed code directly;
- recomposition driven by state, such as a click that sets a flag, never happens, and neither does recomposition of
  code outside the item, such as the app bar;
- an error-and-recovery cycle somewhere else on the screen clears it.

That pattern points at the recomposer still treating itself as failed. Compose logged the throw as
`Error was captured in composition while live edit was enabled`. In that mode the recomposer keeps the failed
composition and its error, and stops scheduling ordinary frames until hot reload clears them.

## What the agent does on this path

On `5c08c31`, the fix save logged:

```
Reset 1 failed Compose root(s), recomposed 1
```

and nothing else for recovery. In `hotreload_agent.cpp`, `rebuild_failed_roots`:

1. takes the recomposer's failed compositions. Here that's the lazy item's subcomposition;
2. walks each up to its root composition with `find_composition_root`;
3. clears and resets each root through `Recomposer$HotReloadable`;
4. calls `resetErrorState`, and removes the failed children of those roots from the failed list;
5. recomposes the roots.

Because `recomposed_count` is 1, the caller skips its own `retryFailedCompositions` and `resetErrorState` branch.

On paper that leaves the recomposer clean. On the device it doesn't behave clean, and the title error, which runs the
same function, does. What differs is where the failed composition sits:

- a lazy item's subcomposition hangs off the lazy layout's `SubcomposeLayoutState`, which keeps and reuses item
  compositions outside the normal slot table;
- the root rebuild disposes and recreates the tree above it, but the lazy layout may keep the old item composition,
  or a precomposed slot for it, that still belongs to the failed state.

This is my reading of the code and the logs; I haven't inspected the recomposer on the device. Section 1 is the
measurement that settles it.

## 1. Log the recomposer's state after recovery

Before changing recovery, make it visible. After `rebuild_failed_roots` and the retry branch, log, for the recomposer
that had the error:

- `currentState` (expect `Idle` or `PendingWork`, not `Inactive` or `ShuttingDown`);
- whether `errorState` / `currentErrorOrNull` is null;
- the size of the failed-compositions list;
- `hasPendingWork`;
- for each known root, whether it still has invalid scopes or pending changes.

Log the same set once more about one second later, after the next frame. Run the throw-and-fix in the lazy item and in
the app bar and compare the two. The fields that differ are the bug.

## 2. Recover a failed lazy item the way a title error recovers

Which fix is right depends on section 1. The candidates, cheapest first:

- **Failed list not empty, or error still set.** The removal in step 4 missed the item composition, for example
  because `find_composition_root` returned a different root object, or none, for it. Remove failed compositions by
  identity after the rebuild, re-read the list, and call `resetErrorState` again while it's non-empty.
- **State `Inactive` with no error.** The recomposer's work loop wasn't woken. Follow the rebuild with
  `retryFailedCompositions` even when `recomposed_count > 0`, or with any call that re-derives the recomposer state.
  The title path probably differs here.
- **Clean recomposer, but the lazy layout still holds the failed item.** Dispose the lazy layout's item compositions
  too: request recreation of the group that creates the lazy layout, with the running key, as the lazy-builder path
  already does. Removing the item did log `Requested recreation of 1 Compose group(s)` and didn't help, so this
  matters only together with one of the two above.

Whichever applies, keep recovery in Compose's own calls, as in the lazy-scope fix. Don't edit slot tables by hand.

## 3. Report a recovery that didn't take

Once section 1 can tell, make the terminal tell. If, after a fix save, the recomposer is still failed or inactive, or
the failed list isn't empty, don't print plain `[RELOADED]`. Print `[RUNTIME_ERROR] stuck` or a warning on the reload
line, with a hint that restarting the app recovers. A reload that leaves the screen unable to react is worse than one
that says it failed.

## 4. Make the test press a button after every error

The button-tap check from the lazy-list guide caught this, but only because it ran after the fix. Add it to every
error case:

- after `[RUNTIME_ERROR] recovered`, tap a state-changing button and expect the result, or document that input is
  paused while an error is shown;
- after the fix save, tap again and expect it to work;
- run both for an error inside a lazy item and one outside, since they take different paths through Compose;
- after the fix, change a literal outside the item and check it reaches the screen. A stuck recomposer drops that too.

## How to verify

Fresh install, one watcher, a `LazyColumn` screen with buttons that change the screen's own state.

| # | Action | Expected |
|---|---|---|
| 1 | Add `item { Text("new") }`, tap a dialog button | `[RELOADED]`, row shown, dialog opens |
| 2 | Make the item throw | `[RUNTIME_ERROR] recovered` |
| 3 | Fix it | `[RELOADED]`, row shown |
| 4 | Tap the same button, then a different one | both dialogs open |
| 5 | Change a literal in the top app bar | new text shown |
| 6 | Repeat 2–5 | same results |
| 7 | Remove the item, tap the button | row gone, dialog opens |
| 8 | Make the top app bar throw, fix it, tap the button | dialog opens |

Then rerun the table in the lazy-list guide and the saves from the earlier guides, tapping a button after each one.
With the fixed row still in the source, scroll to the footer and change its text. Verify the footer updates with
`redefined=1`, then scroll back and verify the top row still renders before removing it.
