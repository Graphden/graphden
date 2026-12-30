# Lesson 15 — Executing a fn: free-arg form, history, cancel

**Goal**: by the end of this lesson you can click `▶` on any
fn-card, supply its free arguments, inspect the result, replay
from history, and cancel a running execution.

**Concepts introduced**: `execute`, `free-arg form`, `effect-gate`,
`persist toggle`, `execute history`, `repeat`, `cancel`, `retention`.

## Two modes — one-shot vs supervised

Lesson 35 introduces SERVICES — fns graphden keeps running
forever. This lesson is about the OTHER mode: one-shot
execution. You click `▶`, the fn runs, you see the result, the
runtime moves on. No supervision, no restart.

Run paths:

| Path | When to use |
|---|---|
| `▶ Run` in the row's `⋯` actions popover | Interactive — you click + view the result |
| The Inspector's **Runs** tab (right panel) | The selected fn's own run history, live — there's no separate Run page; running is always the ▶ action, history lives here |
| `POST /api/execute` | Programmatic — scripts / curl / other services |
| Internal calls (refs in fn-graph) | Happens automatically when one fn refs another at runtime |

`▶` and `/api/execute` are the same code path; the button just
builds the request body for you.

## The free-arg form

Run asks for the **remaining input** of the selected function. A saved
binding supplies its field on every call. If you bind one field of a
record, the form can still ask for its siblings. A function reference
can also introduce fields of its own.

- Text fields accept plain text. Use Shift+Enter for another line.
- Numbers and booleans have typed controls. Choosing `false` supplies a
  value, even when the field is optional.
- Expand a nested record to supply its fields. In a JSON list field,
  enter an array such as `[2, 2]`. An empty array `[]` is a value.
- Use **Use null** only when the field accepts it. Omitting a field
  lets a default apply, while supplying null explicitly can replace it.
- A callable input can offer a function picker. Use a compatible
  reference when the form offers one.

The form checks the supplied input before submitting and focuses the
field that needs attention. The server checks the request again. If the
form says **No remaining inputs**, you can run without entering data.
**Structured inputs are unavailable for this function** means the
editor cannot build a Run form for the selected function.

### Try it

1. Open `core.strings/str-len` and choose **▶ Run**.
2. In the Inspector's **Runs** tab enter `hello` in `string` and run.
   The result is `5`.
3. Run again with `world!`. The result is `6`. Open **Bindings** and
   check that `string` is still open. Running with a value never saves
   a binding to the graph.

## Typed result representations

The result pane doesn't always print text — it first asks *what
type* the result is and picks a representation:

- A **numeric series** (`[:list :numeric]` — ints or floats)
  renders as an inline **sparkline** with a value-count caption
  instead of a bullet list.
- A **list of records** (keyword-keyed maps — a storage query, an
  API selection) renders as a **table**: columns from the first
  record's keys, a visible row-count caption.
- A fn whose return type is **`:hiccup-node`** (a component — a
  form, a card, anything you'd normally insert into a page)
  renders as a **Component preview**: the markup, live, inside a
  fully sandboxed frame (no scripts, no access to your session).
  You see what the component looks like without inserting it
  anywhere.
- Everything else falls back to the shape panes you'll see below
  (list bullets / record table / scalar).

The dispatch runs on the fn's declared or inferred return type —
the same type you see in the inspector's RETURNS strip — with the
runtime value's shape as a fallback, so even an untyped sketch
returning `[3 1 4]` sparklines.

### Try it

1. Open `:range` (core.collections) and click `▶`. Set `end` to
   `12`, leave `start`/`step` at their defaults.
2. Run. Instead of twelve bullet rows you get a rising sparkline
   and the caption `12 values`.
3. On a self-hosted installation, open `/preview` to see your own
   components. Use `/preview?all=1` to include installed components.
4. Compare a component that can render immediately with one that still
   needs input. The gallery can render a pure component with all its
   required values supplied.
5. Where **Component preview** is available in Run, inspect the
   sandboxed markup before opening an interactive page.
6. **Self-host only:** the preview caption also carries **"Open
   interactive preview ↗"** — it opens `/preview?fn-id=…` in a new
   tab, where the component runs as a REAL page: htmx swaps fire,
   forms submit, custom scripts run. An effectful component first
   shows a confirm page mirroring the Run gate. (On multi-tenant
   cloud this link is hidden and the route answers 403 — live
   org-authored scripts must not run on the editor origin; that's
   what the apps domain is for.)

Representations are themselves graph code: the type→repr table is
the `:_value-repr-registry` fn-def (`app.reprs` namespace), each
repr a pure `value → hiccup` fn-def whose output is sanitized
before the editor inlines it. On a self-hosted deployment an admin
extends the system by adding a repr fn-def plus one registry row —
no server change. (On cloud the shipped registry is read-only for
tenants.)

## The effect gate

Every fn carries a set of effects it transitively touches
(computed from the impl + propagation through refs) — one keyword
per category, `:db`, `:network`, `:env` and the rest; lesson 16
lists all ten and explains where they come from.

When you open the Run pane for a fn with EFFECTS, it shows
a warning banner — `side effects:` followed by one chip per
category — plus a confirm checkbox:

```text
side effects: [network] [db]
[ ] I understand this will produce side effects
[Run]   ← disabled until the box is ticked
```

The gate prevents accidental side effects: Run stays disabled
until you tick the acknowledgement. For pure fns (no effects
in the registry) neither the banner nor the checkbox appears —
the pane opens straight to the form (or the "No remaining
inputs" note) with Run enabled.

## The type-error gate

A function with unresolved type diagnostics can be refused at submit.
Open **Bindings** and compare the expected type with the value or
reference. Correct the input and run again. A separate check happens
when you save a binding. If the preview rejects the proposed value,
the existing binding stays in place. See Lesson 19 for the difference
between a rejected edit and a stored diagnostic.

## The persist toggle

By default, PURE runs are not stored: the result shows in the
pane and that is all — no row is written, so there is nothing to
come back to after a reload. Tick the `Save to history` checkbox
in the pane and the run writes a `:fn-execution` row.

Effectful runs don't get a choice: the checkbox comes
pre-ticked and locked (*"Automatically saved — runs that
produce side effects are always persisted for audit trail"*).
A saved run records the selected function version and the supplied inputs.

- `:fn-version-id` identifies the version that ran. Later edits leave
  that historical link intact.
- Each supplied field has a `:fn-execution-arg` row. A literal list can
  be stored as one value. A saved function reference identifies the
  specific function version used for that execution.
- `:result` (capped at 5 MB; an oversize result is stored as `nil`
  with `:result-truncated? true`)
- `:effects` (the actual effect set the runtime saw, NOT the
  declared one — drift between the two surfaces in the editor)
- `:error` (capped at 4 KB) + `:error-data` (64 KB) on failure

Persisted executions show up in the runs list under the form
(see below), survive restarts, and are swept by retention (below).

## The history list

The Runs tab doubles as this fn's history: below the form sits
the list of its PERSISTED runs (a run without `Save to history`
leaves no row, so it never appears there). Each row shows:

- The args used
- The status (`succeeded` / `failed` / `cancelled` / `pending` —
  a still-running persisted row is `pending` until it resolves)
- The result (truncated to a one-liner)
- **Repeat** for reusable input. The editor checks the function, branch,
  graph version and current form before restoring values. A failed run,
  a sensitive result or a saved function reference can prevent reuse.

History is per fn, for the version the current branch resolves —
the one `▶` would run now. `Save to history` is what decides
whether a pure run gets a row at all — effectful runs are always
there.

## Cancel

Long-running executions (an `:http-get` that hangs, a
`:sleep` for 30 minutes) can be cancelled:

- From the Run pane during the run — a `Cancel` button appears
  while the run is pending.
- Programmatically — `POST /api/execute/<id>/cancel` (below).

Cancel sets a flag the executor checks at each ref boundary
(`*cancel-check*`) and requests interruption of the running future.
Cancellation is best-effort: an interruptible wait can stop, while an
implementation or external operation may finish before observing it.
Cancellation does not undo completed database writes, network requests or
other effects. Any transaction rollback or external-work cleanup belongs
to the operation that provides it.

## Programmatic execute

```bash
curl -X POST http://localhost:9002/api/execute \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $AUTH_TOKEN" \
  -d '{"fn-name": "str-len", "args": {"string": "hello"}}'
```

Returns immediately with `{:execution-id "..." :status "pending"}`
when the fn is long-running; for fast fns the response carries
the result directly.

Set `EXECUTION_ID` to the returned execution UUID, then poll status:

```bash
curl "http://localhost:9002/api/execute/$EXECUTION_ID" \
  -H "Authorization: Bearer $AUTH_TOKEN"
```

Cancel:

```bash
curl -X POST "http://localhost:9002/api/execute/$EXECUTION_ID/cancel" \
  -H "Authorization: Bearer $AUTH_TOKEN"
```

The shape of `:result` mirrors the in-memory return value —
JSON-encoded.

## Retention — what gets swept

Persisted rows are not kept forever. An hourly sweep deletes
`succeeded` and `cancelled` runs after **7 days** and `failed`
runs after **30 days**; a row stuck in `pending` for over an hour
is flipped to `cancelled` first and then follows the 7-day rule.

Two consequences:

1. Only persisted runs appear in the Runs tab — a pure run
   without `Save to history` leaves no row, so there is nothing
   to `Repeat` later.
2. Cancel needs a pending row. A run that outlives the inline
   wait is written as `pending` (whether or not you ticked the
   box) and hands back its id — that id is what the `Cancel`
   button and `/cancel` act on.

## Try it (the persist + history loop)

> Prefer to be shown? This lesson exists as a guided in-editor tour:
> [open the demo with the tour running](https://app.graphden.dev/?demo=1&tutorial=15)
> (no sign-up), or pick “Interactive tutorial” in the editor's
> account menu.

1. Run `core.strings/str-len` with `hello` in `string`. Leave
   **Save to history** unchecked. Check for `5`. The runs list stays
   unchanged.
2. Open **Run options**, check **Save to history**, replace `hello`
   with `graphden` and run again. Check for `8`.
3. Find the saved execution in the Runs tab and expand it.
   **Repeat** fills the form with the saved input.
4. After the tour, reload the page and reopen the same function on
   the same branch to check which execution was saved.

## Tracing an execution

The Run pane also has a `Trace path` checkbox (and, behind it,
`+ capture values`): the run records which fns it traversed, and
optionally what each returned. That is lesson 18's subject — the
canvas highlight, the step-through call tree, and the capture caps.

## What we glossed over

- **Branch-aware execution** — the active branch picks which
  version of the fn-graph runs. Lesson 23 covers branches.
- **Service-mode execution** — fns marked as services run
  forever, supervised by graphden. Lesson 35.
- **HOF call shape** — how internal refs get their free args
  bound at compile time vs call time. Lesson 09.

## Next

[Lesson 16 — Effects and the `:secret` type-marker](16-effects-and-secrets.md)
