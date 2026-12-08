# Hot reload precision: guidelines

Every save now reloads in place. D8 runs with the app's own version, lazy lists pick up new items, and warm edits
land in 1.2 – 1.7 s. What's left is precision: a reload should send only the code that changed, re-run only the
static initializers that changed, and say where an error came from. Today a comment is sent as a code change, one
new list item adds 39 classes and re-runs 52 static initializers, and a runtime error points into Compose instead
of the line that threw. This page lists each gap, where it comes from, the fix, and how to tell it worked.

- [The numbers](#the-numbers)
- [1. Compare executable code, not class bytes](#1-compare-executable-code-not-class-bytes)
- [2. Keep D8 synthetics that didn't change](#2-keep-d8-synthetics-that-didnt-change)
- [3. Re-run only the static initializers that changed](#3-re-run-only-the-static-initializers-that-changed)
- [4. Point `[RUNTIME_ERROR]` at the code that threw](#4-point-runtime_error-at-the-code-that-threw)
- [Order of work](#order-of-work)
- [How to verify](#how-to-verify)

---

## The numbers

Measured on a composite build (`includeBuild`) whose app reaches 105 modules, AGP 8.13 (D8 8.13.19), Kotlin 2.1.10,
on an arm64 emulator with JDK 21, with the APK installed fresh before the watcher started. These are the eight saves
from the [previous guide's script](hot-reload-reliability.md#how-to-verify):

| # | Edit | Result today | Achievable |
|---|---|---|---|
| 1 | Change a string literal in a composable | 2.8 s, `redefined=10 statics_rerun=1` | 1 – 4 classes redefined |
| 2 | Add a comment | `[RELOADED] redefined=8` | `[UNCHANGED]` |
| 3 | Add a `Text(...)` call | 1.4 s, `redefined=9` | 1 class redefined |
| 4 | Revert edit 3 | 1.2 s | same |
| 5 | Add an `item { }` at the top of a `LazyColumn` | 2.5 s, `added=39 state_reset=1 statics_rerun=52` | 1 class added, 1 static initializer re-run |
| 6 | Throw from that item | `[RUNTIME_ERROR] recovered ... (ComposableLambda.kt:130)` | location in the edited file |
| 7 | Remove the throw | 1.7 s | same |
| 8 | Restart the watcher, change the literal again | 4.7 s, `redefined=1` | same |

Each "achievable" figure was measured on the same build and the same edits with a pipeline that applies the rules
below. Speed is not the gap here. The numbers on the right matter because:

- every class sent costs D8 and redefinition time, and a large redefinition makes ART pause the app for longer;
- every added class stays loaded for the rest of the session, so a long session keeps growing;
- every re-run static initializer can reset a value the app built up at runtime, such as a cache or a registry.

## 1. Compare executable code, not class bytes

**What fails.** `IncrementalDexCompiler.isClassModified` treats a class as changed when its SHA-256 differs from the
one before. Class bytes change for reasons the running app can't see:

- **Line numbers.** A comment or a blank line moves every method after it, and the `LineNumberTable` changes with it.
- **Compose source information.** The `sourceInformation` strings and `traceEventStart` arguments include source
  positions.
- **Compose group keys.** The Compose compiler derives each group's key from its position in the file, so the
  `startRestartGroup` and `startReplaceGroup` constants of every composable after the edit change too.

So a comment redefined 8 classes, and a one-word literal redefined 10: every composable and lambda below the edit
in that file.

`ClassBytecodeAnalyzer.hasExecutableBytecodeChange` already ignores line tables and Compose source information. It
does this by comparing normalized instructions. But today it only runs for interfaces
(`tryHandleNonStructuralInterfaceChange`) and Hilt classes.

**What to change.**

1. Run `hasExecutableBytecodeChange` for every class whose hash changed, and drop the ones it reports as equal.
   Record their new bytes as the baseline anyway, so the next diff starts from them.
2. Teach the normalization to treat group keys as positional:
   - Map each `startRestartGroup`, `startReplaceGroup` and `startMovableGroup` key to its index in the method.
   - Two methods are equal when their keys differ only in value.
   - When such a class is sent for another reason, write the running app's keys back into it before dexing. The
     group then keeps its state, and `state_reset` stays honest.
3. If no class is left after this, end the save with `[UNCHANGED]`. `HotReloadSession` already emits that when
   `classPayloads` is empty.

**Trade-off.** If a class isn't sent because only its lines moved, stack traces from it show the old line numbers
until it changes again. That's acceptable: the code that runs is the same. If it matters later, send line-only
changes in the background after the reload line has been printed.

**How to tell it worked.**

- Adding a comment ends in `[UNCHANGED]`.
- A literal edit near the top of a long file reports `redefined` as the number of classes that hold the literal,
  usually 1.
- `[VERBOSE]` lists, for each class dropped, why it was dropped (`lines only`, `group keys only`).

## 2. Keep D8 synthetics that didn't change

**What fails.** `DexSyntheticRewriter.rewriteBatch` renames **every** class with a `SynthesizedClass` annotation in
the patch to `<name>$hr<generation>`. Each one goes in as a new class. That keeps synthetic names from colliding, and
it works with every D8. But each recompiled class brings all its D8 lambdas with it: a file with 39 lambdas adds 39
classes on every save, though only one of them changed. These classes are never unloaded.

**What to change.** Before renaming a synthetic, compare it with the one the app already runs under its D8 name.
The app's copy is in the installed dex, or in the last patch that sent it.

- **Same code (after the normalization in section 1):** drop it from the patch. The running one is still correct.
- **Different code, same shape** (same fields, methods and access flags): send it under its D8 name, as a
  redefinition.
- **Anything else, or a name the app doesn't have:** rename it to `$hr<n>` as today.

D8 numbers synthetics per owner, so adding a lambda can shift the numbers of the ones after it. Match them by their
content, not their number: hash each synthetic's normalized code and pair it with the app's synthetic that has the
same hash. Rename only the ones that don't pair up. `extractSyntheticOwner` already groups them by owner, so the
pairing stays per class.

**How to tell it worked.** Adding a `LazyColumn` item to a file with many lambdas reports `added=1` or `added=2`,
and ten saves in a row don't grow `added` by more than they changed.

## 3. Re-run only the static initializers that changed

**What fails.** One list item re-ran 52 static initializers. Two rules cause most of it:

- In the agent, every redefined class whose name contains `ComposableSingletons$` re-runs its `<clinit>`
  (`should_reinit` in `hotreload_agent.cpp`), whether it changed or not.
- In `ClassBytecodeAnalyzer.prepareStaticFieldUpdates`, every `lambda-N` field of a `ComposableSingletons` class
  counts as a changed segment (`isComposableSingletonLambda`). The `<clinit>` then re-runs even when the lambdas are
  the same.

Renamed classes from section 2 add to this. A segment whose `new` or `putstatic` names an `$hr` class differs from
the one before only in that name, so it also counts as changed.

**What to change.**

1. In the agent, re-run `<clinit>` only for classes the host lists in `reinit_clinit=`. Drop the name rule. The host
   already decides this per class.
2. In `prepareStaticFieldUpdates`, compare each `lambda-N` segment's normalized code like any other segment. Treat it
   as changed only when the lambda it creates changed, or when it creates a different class.
3. When comparing segments, map renamed class names back to their original names first, so a rename alone isn't a
   change.

**How to tell it worked.** The `LazyColumn` item reports `statics_rerun=1` (the one `ComposableSingletons` class that
holds the new lambda), and a literal edit inside a composable reports `statics_rerun=0`.

## 4. Point `[RUNTIME_ERROR]` at the code that threw

**What fails.** When the new item threw, the line said `(ComposableLambda.kt:130)`, a frame in the Compose runtime.
`format_java_throwable` picks the location in this order:

1. a frame in a redefined class;
2. a frame outside the framework packages;
3. otherwise the top frame.

Ending up at the third choice means the throwable it was given held no app frames. So check which throwable reaches
it. Compose can wrap the original exception, or attach its composition trace as a suppressed exception. In both
cases the frames of the user's code are on another throwable in the chain.

Also, `redefined_prefixes` is built from `loaded_classes` only. A frame in a class this patch **added** (such as an
`$hr` lambda) only matches through the framework filter. Once section 2 lands, most changed lambdas will be
redefined rather than added, but new composables still come in as new classes.

**What to change.**

- Walk the `getCause()` chain and `getSuppressed()` of the exception, and take the location from the first throwable
  that has a frame in app code. Keep the message of the original exception.
- Add the classes from `new_classes_*.dex` to the set of classes to match first, mapped back to their source names.
- Map `$hr` class names back to the original name in the printed location, so it reads like the source.
- If no throwable has an app frame, leave the location out rather than print a framework frame. A wrong location
  sends the agent to the wrong file.

**How to tell it worked.** `error("boom")` inside a new `LazyColumn` item reports
`[RUNTIME_ERROR] recovered IllegalStateException: boom (Screen.kt:<line of the error call>)`.

## Order of work

1. **Section 1.** It shrinks every other number. Fewer classes sent means fewer synthetics to rename and fewer
   initializers to consider.
2. **Section 3.** Each step there is small and independent, and it protects app state at runtime.
3. **Section 2.** Measure `added` after section 1. Many of the 39 may already be gone, because their owners are no
   longer sent.
4. **Section 4.** It doesn't depend on the others, but its test is easier to read once section 2 has removed most
   `$hr` names.

## How to verify

Run the eight saves from the [previous guide](hot-reload-reliability.md#how-to-verify) against a large multi-module
app with a fresh install and one watcher, with these additional checks:

| # | Edit | Expected terminal line |
|---|---|---|
| 1 | Change a string literal near the top of a long composable file | `[RELOADED] redefined<=2 statics_rerun=0` |
| 2 | Add a comment above it | `[UNCHANGED]` |
| 3 | Add a `Text(...)` call | `[RELOADED] redefined<=2 added=0`; state outside that composable is kept |
| 5 | Add an `item { }` at the top of a `LazyColumn` in a file with many lambdas | `[RELOADED] added<=2 statics_rerun<=1` |
| 6 | Throw from that item | `[RUNTIME_ERROR] recovered ... (<edited file>:<line>)` |
| 9 | Save the same file ten more times with one literal change each | `added` stays at 0 on each save |

Then type into a field on the screen, change a literal in a different composable, and check that the text is still
there. That confirms that the dropped classes and kept group keys from section 1 didn't reset state they shouldn't.
