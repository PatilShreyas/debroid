# Hot reload lazy-list resets: guidelines

Adding an item to a `LazyColumn` now reloads cleanly: 2 classes redefined, 1 added, the new row on screen, and
throwing from it and fixing it both work. But the reload breaks the screen in a way the terminal line doesn't show.
After it, buttons in that list that change state on the screen stop working. A button that should open a dialog does
nothing, and keeps doing nothing on every later save, until the app restarts.

This page gives the evidence, where it comes from, a fix that keeps state and handlers consistent, and how to test
it. It was measured on `4a5219f`; `c6cb142` doesn't touch the reset code described below.

- [The numbers](#the-numbers)
- [Why the buttons stop working](#why-the-buttons-stop-working)
- [1. Recreate the group through Compose, not slot by slot](#1-recreate-the-group-through-compose-not-slot-by-slot)
- [2. Reset only what the builder needs](#2-reset-only-what-the-builder-needs)
- [3. Make the test press a button](#3-make-the-test-press-a-button)
- [How to verify](#how-to-verify)

---

## The numbers

Measured on a composite build (`includeBuild`) whose app reaches 105 modules, AGP 8.13 (D8 8.13.19), Kotlin 2.1.10,
on an arm64 emulator with JDK 21, with the APK installed fresh before each run.

The screen is a `LazyColumn` of buttons. Each button's `onClick` sets a flag held by the screen
(`var showStoreDialog by remember { mutableStateOf(false) }`), and `if (showStoreDialog) StoreDialog(...)` shows the
dialog. The test taps one button and checks that its dialog opens, then closes it with the dialog's own Cancel button.

| Step | Result |
|---|---|
| Fresh install, no watcher | dialog opens |
| Watcher attached, no saves | dialog opens |
| Change a literal in the top app bar | `[RELOADED] redefined=4`; dialog opens |
| Add `item { Text("new") }` at the top of the `LazyColumn` | `[RELOADED] mode=JVMTI_STRUCTURAL_SWAP redefined=2 added=1 state_reset=1`, new row on screen; ❌ **dialog doesn't open** |
| Tap again | ❌ dialog doesn't open |
| Change a literal inside the new item | `[RELOADED] redefined=1`, new text on screen; ❌ dialog doesn't open |

It reproduced three times out of three, on two fresh installs. A second button on the same screen behaved the same
way. A button that navigates to another screen still worked, because it doesn't depend on the screen's state.

For comparison, a pipeline that recreates the group through Compose (section 1) left the dialog working after the
same edit, on the same build. It reported 4 composables reset.

## Why the buttons stop working

When a changed lambda is a lazy-layout builder, debroid resets the composable that creates it, because the list keeps
the old builder instance otherwise. The agent does that by editing the slot table in place. On the list-item save it
logged:

```
I debroid-hotreload: Reset remember state slots for scope group 239
I debroid-hotreload: Bashed 38 UI child group(s) in SlotTable.groups
```

In `hotreload_agent.cpp`, for a group in `reset_remember_scope_groups`:

- Every slot in that group that isn't a recompose scope or a `CompositionLocalMap` is overwritten with
  `Composer.Empty`. That includes the `MutableState` objects behind `remember { mutableStateOf(...) }`.
- The child groups' keys are then changed ("bashed"), so Compose treats them as new on the next composition.

On the next frame the screen's composable runs `remember` again and gets **new** `MutableState` objects. It reads
`showStoreDialog` from the new one.

But the click handlers aren't all rebuilt. Each `LazyColumn` item is composed in its own subcomposition, with its own
slot table, which this pass doesn't touch. The items whose content didn't change keep their `onClick` lambdas. Those
lambdas captured the **old** `MutableState` when they were created. A tap writes `true` to an object nothing reads any
more, so the dialog never shows.

This is my reading of the code and the log; I haven't stepped through it on the device. It fits every observation:

- only state-changing buttons break;
- a later save doesn't help, because it doesn't recreate the items;
- a restart fixes it.

The terminal can't tell: the reload applied, the screen redrew, and `state_reset=1` was expected for this edit.

## 1. Recreate the group through Compose, not slot by slot

Compose already has an operation that drops a group and composes it again from scratch:
`HotReloader.invalidateGroupsWithKey(key)` (internal, in `androidx.compose.runtime`). It disposes the group, including
its `remember` values, its effects and any subcompositions under it, such as lazy items. Then it composes it with the
current code. New state and the lambdas that capture it are created in the same pass, so they agree.

**What to change.**

1. For each group that must be reset (a lazy-layout builder's creator, or a composable whose slot layout changed),
   call `invalidateGroupsWithKey` with **the key the running code gives that group**. That's the key in the running
   slot table, not the one in the new class file. Section 1 of the precision work already maps new group keys back to
   the running ones, so this key is available.
2. Drop the in-place path for these groups: don't overwrite their slots with `Composer.Empty`, and don't change their
   children's keys. Keep the in-place slot clearing only for what it was built for: stale cached lambda instances in
   groups whose state is kept.
3. Do the recreation **before** the forced recomposition of everything else, so the frame after the reload draws the
   recreated group and the redefined code together.
4. Count `state_reset` as the number of groups recreated, as today.

`invalidateGroupsWithKey` is already called in the agent, with `-3` as a key that names no group, to switch the
Recomposer into hot-reload mode. So the same method lookup works here.

**Trade-off.** Recreating the group loses its state, scroll position included. That's no change from today, where the
reset already loses it. Today it's lost inconsistently, which is the bug.

## 2. Reset only what the builder needs

Today the reset covers the whole composable that creates the builder. In this case, that was the entire screen, with
every dialog flag on it. That's the cost section 1 keeps. To lower it later, without bringing the bug back:

- If the composable that creates the builder is the screen itself, look for a smaller group to recreate: the
  `LazyColumn` call's own group, keyed by the running code.
- Only take the smaller group if recreating it also recreates the builder instance. Compose remembers the builder
  inside the lazy layout's own groups, so the `LazyColumn` group qualifies; a sibling group doesn't.
- Never fall back to clearing slots by hand to save state. A smaller in-place reset has the same mismatch between new
  state and old lambdas.

This is an optimization. Ship section 1 first.

## 3. Make the test press a button

Every earlier check of this edit read the screen and saw the new row, so it passed. The bug is only visible when
something on the screen is used after the reload. Add an interaction to the reload tests:

- After a save that resets state (`state_reset>=1`), tap a button whose handler changes state held by the reset
  composable, and check the result on screen (a dialog, a toggle, a counter).
- Do the same after a later save that doesn't reset state, to check that nothing stays broken.
- In unit tests of the reset path, assert that the composable's state objects and the lambdas that write to them are
  the same instances after the reset. That means both new, or both kept, never one of each.

## How to verify

Run against a large multi-module app with a fresh install and one watcher. The screen should have a `LazyColumn`
whose items hold buttons that change the screen's own state.

| # | Action | Expected |
|---|---|---|
| 1 | Tap a button that opens a dialog, then close it | dialog opens |
| 2 | Add an `item { Text("new") }` at the top of the `LazyColumn` | `[RELOADED] state_reset>=1`, new row on screen |
| 3 | Tap the same button | dialog opens |
| 4 | Tap a different button in the same list | its dialog opens |
| 5 | Change a literal inside the new item | `[RELOADED] state_reset=0`, new text on screen |
| 6 | Tap the button again | dialog opens |
| 7 | Remove the new item | `[RELOADED]`, row gone |
| 8 | Tap the button again | dialog opens |

Then run the saves from the earlier guides again, reading the screen after each one, to check that nothing else
regressed.
