# Lesson 19 — When something breaks, and when it just repeats: the problem filters

**Goal**: know where to look when a run fails, when an edit doesn't
type-check, and when a composition already exists somewhere else —
and know why those are three different kinds of problem.

**Concepts**: the Explorer's **✕ failed**, **⚠ type errors** and
**⚐ lint** filters (with counts on the chip, the namespace and the
fn), the Inspector's **Runs** / **Bindings** / **Lint** details,
runtime failure vs static diagnostic vs lint finding, rejected input
edits, marking a finding as not an issue.

> Prefer to be shown? This lesson exists as a guided in-editor tour:
> [open the demo with the tour running](https://app.graphden.dev/?demo=1&tutorial=19)
> (no sign-up), or pick “Interactive tutorial” in the editor's
> account menu.

## Three kinds of wrong

Graphden separates them on purpose, and each has its own filter chip:

| | **✕ failed** | **⚠ type errors** | **⚐ lint** |
|---|---|---|---|
| What it marks | fns with runs that FAILED and are still unresolved | fns with edits that don't type-check | fn-defs that duplicate one another, private fn-defs nothing uses |
| When a mark appears | at run time | at write time | whenever the graph changes |
| Scope | the branch you are on (plus its ancestors), last 7 days | the branch you are on, right now | the branch you are on, right now |
| Cleared by | fixing the fn, a clean re-run, or ✕ (dismiss) | fixing the binding | removing the copy, or **Not an issue** |
| Detail in the Inspector | **Runs** — message and ✕ | **Bindings** — the message under the argument | **Lint** — the finding, Not an issue / Restore |

A failed run means execution was attempted and threw. It may already
have produced side effects. A recorded type diagnostic describes a
problem in the saved graph. You can also see an error **before** a
binding is saved. When an input preview refuses an edit, the graph
keeps its previous value and the attempted edit creates no failed run.

A lint finding is neither: nothing failed and nothing is mistyped —
the graph simply already contains what you just built, or holds a
private helper that no longer earns its place. It is advice, so it is
the one list where you get to disagree.

All three are **filter chips** in the Explorer (Lesson 20): click a chip
and the tree narrows to the fns involved, each namespace row counting
what is inside it and each fn row carrying its own mark — so the tree
answers *where*, and the Inspector, on the selected fn, answers *what*.

## ✕ failed — what failed and is still your problem

The **✕ failed** chip (`Space x`; `Space y` and `Space w` are the other
two) focuses the tree on fns with recent failed runs
that are still **unresolved** on the branch you are on; the chip
counts the runs, a namespace row shows `✕ 3`, the fn row `✕1`. Select
the fn and the Inspector's **Runs** tab opens with its unresolved
failures at the top:

```text
Unresolved failures
✕ Dismiss  2026-08-22 09:49:35   Malformed JSON.   ← dismiss · when · the message
7d: 4 runs · 1 failed · avg 12 ms                  ← the usual history follows
```

It is a worklist, not a permanent scar — a failure leaves it as soon
as any of these happens:

- **You fix the fn.** A failure is pinned to the exact version that
  ran. Save a new version (or, on a branch, override the fn) and the
  old failure is not your code any more — the row disappears on its
  own.
- **A clean re-run.** If the same version later runs to success (the
  failure was transient — a network blip, a bad input), the failure
  clears without an edit.
- **You dismiss it.** **✕ Dismiss** on the row in the Runs tab (or
  **✕ Dismiss all**, the button that appears under the chips while the
  ✕ failed chip is on) acknowledges the failure and hides it everywhere; the
  audit row itself stays for its retention window.

Failures follow branches the way code does: a branch **sees its
ancestors' failures** (it resolves the same broken version they ran),
but sibling branches never see each other's, and a parent never sees a
run that happened only on a child.

Three more things worth knowing about that list:

**It only counts runs you asked to keep.** A transient run — the plain
▶ with "Save to history" unticked (lesson 15) — leaves no audit row, so
a failure you did not persist never reaches the ✕ failed filter. Effectful runs
persist by themselves; pure ones are yours to keep.

**The mark is where you work.** The `✕1` sits on the fn's row and on
its card title on the canvas; selecting it puts the failure's message
and the bindings that produced it side by side.

**The message is already safe to read.** Error text and data are
redacted and scrubbed when the audit row is written, not when it is
displayed — so a secret that flowed into an exception (lesson 16) is
not sitting in the Inspector waiting to be shown to a teammate.

## ⚠ type errors — what the checker recorded

The **⚠ type errors** chip focuses on functions with diagnostics
recorded for the current branch. Select a marked function and look
for the affected field in **Bindings**. Compare the expected type,
the supplied value and the path. Two nested fields can have the same
name, so follow the full path.

For example, a port expects an integer in range. The text `"oops"`
cannot satisfy that contract. The input editor can reject a proposed
value before it reaches storage. Correct the draft in that case.
Refreshing the type-error filter won't show a draft that never saved.

If the problem is already in the graph, find the binding that supplies
the field. An inherited value may require a change at the owner.
After the correction, check the fresh diagnostic and the remaining
inputs before running the function.

## ⚐ lint — what the graph already has

The **⚐ lint** chip is the graph's own reviewer. It reads the branch
the way the package loader reads `fns.edn` — every fn-def as parents
plus bindings, with names and descriptions stripped — and marks a few
things; select a marked fn and the Inspector's **Lint** section shows
the finding with the other fns involved as links:

- **duplicate-definition** — two or more named fn-defs with the same
  parent and the same bindings. The same definition, written twice.
- **duplicate-after-expansion** — the same graph once the private
  `_`-helpers are inlined: you split it into different helpers, or
  spread it over two namespaces, but it computes the same thing.
- **unreferenced-private** — a `_`-private fn-def that nothing
  references any more.
- **unreachable-private** — a `_`-private fn-def that only dead code
  still references: the rest of the cluster behind an unreferenced
  one, so deleting the head does not reveal a new mark each round.
- **shadowed-override** — a fn re-binds an argument to exactly what it
  already inherits. The binding changes nothing and hides where the
  value really comes from; drop it.
- **fan-in-extract-parent** — two or more fns inherit the same parent
  and bind the same values, differing elsewhere. Lesson 03's move:
  extract a parent that binds the shared part and inherit it.
- **deep-hierarchy** — a fn eight or more levels of inheritance above
  its base-fn; each level should name a concept, or be flattened.

Small coincidences are not shown. Two accessors that both read
`:id` off a row are the normal way to give each code path its own
child (lesson 05); a duplicate is a finding only when the shared
structure carries at least three bound values — a copied graph, not
a habit. Below that line the lint says nothing at all: a mark you
should not act on would be a wrong recommendation.

```text
Lint
duplicate-definition   tutorial-short-label  tutorial-prefix   ← rule · the fns, as links
                       2 fn-defs are the same definition (3 bound values)
                       [ Not an issue ]                          ← your say
```

The fix is lesson 03's move: keep one definition and let the other
place inherit or reference it. But sometimes the copy is deliberate —
two branches of an `if` that must stay separate entities, a
transitional state mid-refactor. Click **Not an issue** and the mark
goes away, and stays away until the group changes (a third copy
appears, say) or you **Restore** it — the section keeps the hidden
entries that name the fn.

That decision is not kept in some setting: it is written **into the
graph**, as a root fn named `lint-suppressions` — a `:const` whose
value is the list of findings you dismissed. It is versioned with the
branch, merges with it, and you can open it on the canvas and edit or
delete it like any other fn. Nothing in graphden's diagnostics is
stored state except what you explicitly said.

## The filter next door

Tests are the fourth problem-style filter — **✓ tests** (lesson 17) — and the trace
tree with the «catch next request» trap (lesson 18) live on the
**Runs** tab. Nothing sits under the canvas: every diagnostic is a
filter chip in the Explorer and a section in the Inspector.

The ✕ failed filter answers *what broke and where*, the trace tree *why*, ⚐
*where this already is*. In that order, most of the time.

## Try it

1. On a working branch, create a child of `core.strings/subs` with its
   input open. The equivalent direct-child declaration for
   `upsert-fn-defs` is below. Use a namespace you can write.

   ```edn
   [{:name :tutorial-slice
     :namespace "tutorial.diagnostics"
     :parent :core.strings/subs
     :bind {}}]
   ```

2. Choose **▶ Run**, enter `abc` in `string` and `5` in `start`.
   Leave `end` out and tick **Save to history**. Run the function.
   Both inputs have the right type, but index 5 exceeds the length
   of this particular string.
3. Click **✕ failed** and look for `tutorial-slice`. Select it to
   inspect the failed run in **Runs**. The saved graph still has
   its original open fields.
4. Run the same version again with `abc` and `1`. Save this run too.
   The result is `bc`. Check the filter again. The successful run
   resolves the earlier failure for this version.
5. Try a rejected edit separately. Extend `core.strings/subs` as
   `tutorial-prefix`. In **Bindings**, choose **Bind** for `start`.
   Try a non-number. The integer field requires a valid number.
   Cancel and confirm that the field is still open.
6. Bind `start` to `0` and `end` to `5`. Bind `string` to `Graphden`
   and run. The end index is exclusive, so the result is `Graph`.
7. Make the same definition again under another name. If you prefer
   MCP, the following vector creates both functions on a fresh
   branch. Use it **instead of** creating them by hand.

   ```edn
   [{:namespace "tutorial.diagnostics" :name :tutorial-prefix
     :parent :core.strings/subs
     :bind {:string [:value "Graphden"] :start [:value 0] :end [:value 5]}}
    {:namespace "tutorial.diagnostics" :name :tutorial-short-label
     :parent :core.strings/subs
     :bind {:string [:value "Graphden"] :start [:value 0] :end [:value 5]}}]
   ```

8. Click **⚐ lint**. Look for `duplicate-definition` in the Inspector
   and follow its links. You supplied three identical values to the
   same parent. The two names make one duplicate group.
9. Delete `tutorial-short-label` if you no longer need it. If you
   deliberately want to keep both, choose **Not an issue**. The
   Inspector offers **Restore** to bring the finding back.

## Report a problem

When what broke is the editor itself, the account menu has a
**Report a problem** row. It opens a small form — category (Bug /
Idea / Question), a description, an optional email for follow-up —
plus a checklist of what travels with it, each item yours to untick:
build and environment (the frontend and server version hashes, the
browser), the recent console errors, and off by default your current
location (instance URL, branch, open fn) and, when signed in, which
fns failed recently and how often (names and counts, no error text). Nothing is sent until you press **Send**.
The report goes to the intake URL this instance announces — the
official graphden intake unless the operator pointed it elsewhere or
switched the row off — and lands as a row in that instance's
`feedback_reports` table, from where the built-in alerter pings the
operator's channel ([MONITORING.md § 3b](../MONITORING.md)).

## Organization → Monitoring

How often things break is not a filter: it is a report. The account
menu's **Organization** surface has a **Monitoring** section — your
org's last seven days as headline totals, a per-day trend table and
the busiest fns, every number a usage rollup (run counts and
durations only, never args, results or error bodies; kept for 90
days). It is the same source the `7d: N runs · M failed · avg K ms`
strip in the Runs tab reads per fn, and the one lesson 37's plan
ceilings are measured against ([MONITORING.md § 1](../MONITORING.md)).

## Where this shows up next

- **Tests** (lesson 17) — a failing test is a failed run like any
  other, so the ✕ failed filter marks it too, with its assertion message in
  the Runs tab.
- **Debugging** (lesson 18) — from a failed row, the next question is
  usually "which node threw?", which is what the trace tree answers.
- **Plans** (lesson 37) — the same audit rows feed the usage counters;
  a plan's retention is what decides how far back the ✕ failed filter can look.
- **Packages** (lesson 31) — the same lint runs over graphden's own
  package corpus in CI (`bb graph-lint`); the rules and their
  calibration are in [GRAPH_LINT.md](../GRAPH_LINT.md).
