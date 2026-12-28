# Lesson 26 — Version history: what changed, and going back

**Goal**: read a fn's version timeline across branches, and put an
earlier version back — without leaving the editor, and without losing
the version you replaced.

**Concepts**: identity plane vs version plane, `:fn-version` row,
`⌛` history popover, *restore*, *switch to branch*, append-only
history.

> Prefer to be shown? This lesson exists as a guided in-editor tour:
> [open the demo with the tour running](https://app.graphden.dev/?demo=1&tutorial=26)
> (no sign-up), or pick “Interactive tutorial” in the editor's
> account menu.

## Every edit writes a row

Lesson 23 introduced branches; this is the other half of the same
machinery. A fn has **two planes**:

- the **identity plane** — one row, created once: the fn's `id`, its
  `parent-ids`, its namespace. This is what other fns point at, and it
  is the same row on every branch.
- the **version plane** — one row per edit, per branch, holding the
  fn's own top-level fields: `name`, `description`, `return-type`,
  `constraint`, `expects-effects`, and the `deleted-at` tombstone. This
  is what a read RESOLVES for the branch you are on.

So editing a description does not overwrite anything. It appends a
`:fn-version` row, and the branch's reads start resolving to it. The
old row is still there — which is what makes the rest of this lesson
possible.

## The ⌛ popover

Open any fn's row-actions (`⋯`) and click **⌛**. The popover lists
every version row for that fn, newest first, across **every branch** —
not just the one you are on:

```text
main    2026-08-22 09:48   restore [disabled]   second
main    2026-08-22 09:48   restore   first
feat-x  2026-08-21 17:02   switch    restore
```

Each row carries:

- **the branch it was written on**, so a fn you edited on `feat-x`
  shows both timelines in one list;
- **restore** — write this version's fn-level fields onto the branch
  you are currently on;
- **switch** — move the editor to that row's branch (only on rows
  whose branch is not the current one).

Under **field versions**, restore is disabled when the fields it would
write already match the current branch. Hover over the button to see
its scope. The field version only covers the function's own properties.
Use branch comparison to inspect another branch's composition.

Click a row to expand it: the executions recorded against that exact
version load underneath (lesson 15's history, sliced by version rather
than by fn). That is how you answer "did this break when I renamed it /
changed its declared type?" — the runs sit on either side of the edit.

Binding edits have their own history. Editing a bound field writes a
`:input-binding-version` and leaves the function's `:fn-version` unchanged.
Runs on either side of that edit can appear in the same bucket here.
See [version history](../VERSIONING.md).

## Restore is an edit, not a rewind

Under **field versions**, click **restore** on an older row with different fields. The confirm names the branch and the
timestamp you are restoring from, and says what will happen:

> This writes a new version row with the historic fn-level fields
> (description, return-type, constraint, …) on the current branch.

Read that literally. Restore does not delete the versions after the one
you picked, and it does not move a pointer backwards. It **appends** a
new version carrying the old values. Right after restoring "first" over
"second", the timeline reads:

```text
main    09:48   first     ← the restore
main    09:48   second
main    09:48   first
main    09:48            ← the create row: no description yet
```

History stays append-only, so a restore is itself undoable — restore
the row you were on before, and you are back. There is no state in
which you have lost work by pressing this button.

## What restore does NOT touch

The **field versions** action restores the description, return type,
constraint and expected effects. It leaves the function name and input
bindings alone. To undo a rename, rename the function back. To restore
a single literal, locate its path under **Bound inputs**, choose **Edit**,
enter the previous value and click **Save**.

A separate **graph revision** restore can include field membership and
the function's own input bindings. Where that action is available,
preview the changes on the current branch. Parent and namespace
relationships stay as they are. Confirming writes a new revision. If
someone edits the graph after your preview, review a fresh preview.
A missing reference or a changed secret binding can prevent the restore.
See [VERSIONING.md § Subtleties](../VERSIONING.md).

## Deletion is a version too

Deleting a fn writes a tombstone version — `deleted-at` set — rather
than removing rows. That is why the tour's cleanup dialog says "Deletes
are soft — nothing is lost for good", and why a deleted fn's name is free
again immediately (the name-collision check reads the resolved view,
not the history).

It also means the ⌛ popover is where a deleted fn's past still lives,
for as long as you can reach its id.

## Try it

1. Extend `const` (core.logic) into `tutorial-versioned` — the fn the
   tour builds — and edit its **description** twice (⋯ → `i`: `first
   draft`, then `second draft`), so the timeline has something to show.
   In the guided tour each edit advances after the named draft is saved;
   the restore advances after `first draft` is back on the fn.
2. Open ⋯ → **⌛**. Three rows: the two edits and the create.
3. Click the OLDEST row to expand it. If that version ever ran, its
   executions are listed; a version that never ran says so.
4. Click **restore** on the middle row and confirm. The Inspector's
   description changes back — and a FOURTH row appears at the top of
   the popover. Nothing was removed.
5. Bind a value on the fn (lesson 04). Under **field versions**, restore
   another description. Inspect **Bound inputs** and confirm the value
   is unchanged.

## Where this shows up next

- **Branches** (Lesson 23) — the same version rows, read through a
  different branch chain. A merge picks version rows; a `:branch-local?`
  fn's rows deliberately do not travel.
- **Runs** — the Inspector's Runs tab (lesson 15) is the same
  execution history sliced by fn; an expanded row here is it sliced by
  version.
