# Lesson 16 — Effects and the `:secret` type-marker

**Goal**: by the end of this lesson you understand how effects
get declared and propagate, what `:expects-effects` is for, and
how the `:secret` type-marker prevents secret values from
leaking into non-secret sinks.

**Concepts introduced**: `effect category`, `:effects` (computed),
`:expects-effects` (declared), `effect drift`, `:secret` type-
marker, `taint propagation`, `return-type-rule`, `executor hide
on :secret`.

## The ten effect categories

```text
:db        Reads or writes a database
:network   Outbound HTTP / TCP
:io        Disk / filesystem
:env       Reads OS environment variables
:time      Reads wall-clock time
:random    Non-deterministic input
:process   Spawns supervised background work (service-eligibility marker)
:state     Mutates in-graph state (`:swap` / `:reset` on a `:cell` / `:atom`)
:raw-sql   Arbitrary SQL bypassing org-scoped storage (cloud-blocked)
:cross-org Runs a fn in another org's context (platform-only)
```

External `web.sql` operations declare both `:db` and `:network`.
Raw SQL against Graphden's own storage additionally requires `:raw-sql`.

`:cross-org` is a **platform-only** category: it's declarable (so the
checker admits and propagates it), but every tenant `:allowed-effects`
set forbids it — a tenant graph that references it gets
`:execution/forbidden-effect`. On a self-hosted single-tenant install
it's inert. So for tenant authoring you work with the first nine; the
tenth exists for the cloud platform router.

Each category is a single keyword. Effects are EXPLICIT — there's
no "effectful? true" generic flag. If you write
`:effects #{:do}`, the validator rejects: `:do` isn't in the
vocabulary.

Why so few? Because each category corresponds to a real
property a caller might care about:

- "is this pure?" → check `:effects` is empty
- "does this hit the DB?" → check `:effects` contains `:db`
- "can this fn be a service?" → check it has `:process`

The category set is closed by design (see [docs/TYPES.md
§ Effect Categories](../TYPES.md#effect-categories)).

Effect declarations describe behavior; they do not grant permission to
perform it. The runtime's allowed-effects policy can reject an operation.
Source access, execute permission and backend support are separate checks;
see [where a callable runs](09-higher-order-functions.md#where-a-callable-runs).

## Where effects come from

Base functions declare their input and effects in package source.
Compare two installed functions.

| Function | Input | Effects |
|---|---|---|
| `storage.pg/pg-query` | `:hsql`, a HoneySQL map | `#{:db :raw-sql}` |
| `core.system/digest-hex` | `:algorithm` and `:s`, both text | Pure |

A composed function inherits behavior from its parent and the functions
it invokes. Open `core.system/sha256-hex`. Its parent is `digest-hex`
and its `:bind` map reads `{:algorithm [:value "SHA-256"]}`. This
binding supplies a constant and leaves `:s` open. No new effect enters
the calculation.

Compare that with a query whose input comes from a function reading
the clock. Along with `:db` and `:raw-sql`, the calculation needs
`:time`. Check the effect chips before running an unfamiliar graph.

## `:expects-effects` — the author's contract

An author can record an expected set of effects on a function. For a
query that touches only the database and raw SQL layer the expected
set would be `#{:db :raw-sql}`. An explicit empty set `#{}` claims
purity. Leaving the contract unspecified makes no such claim.

The type-checker compares declared vs computed and surfaces
DRIFT:

- **Computed ⊃ declared** — the fn produces an effect the
  author didn't expect. Likely a bug (a hidden ref pulled in
  something). Editor draws a red outline on the drift chip.
- **Computed ⊂ declared** — declared an effect that never
  actually fires. Harmless but stale; editor draws the chip as
  a ghost (outlined).

`:expects-effects` is OPTIONAL. Most fn-defs don't bother — the
computed set is enough. The cases where you'd add it:

- A library-boundary fn-def where you want the contract pinned
  (so a future ref-edit doesn't silently add a network call).
- A service-eligible fn where `:process` MUST be present (the
  service-create guard asserts this from rich-types).

## Editing the contract from the card (✎)

You don't have to touch `fns.edn` to manage `:expects-effects` —
the Inspector's Overview **Effects** row is a button on a fn you own
(and, with *Details* on — Settings → Appearance → Graph cards — the
effects strip at the bottom of the card carries the same `✎` pencil).
Clicking either opens a small server-rendered form:

- Two radio modes: **no contract** ("Drift checker is off for
  this fn") and **explicit contract** ("Drift checker compares
  computed effects against the ticked set").
- Under them, one checkbox per declarable category — the full
  canonical set of ten, including `:process`, `:state`, `:raw-sql`,
  and the platform-only `:cross-org` (inert for tenant graphs).
  The checkboxes stay disabled until you pick *explicit
  contract*.
- **Pinned purity**: pick *explicit contract* and tick NOTHING.
  That saves an EMPTY declared set — "I assert this fn is
  pure" — so any effect that later creeps in via a ref edit
  lights up as drift.

Save writes the fn row's `:expects-effects`; switching back to
*no contract* and saving clears it (the drift checker turns
off). The checkbox roster comes from the same server-side set
that sync-time validation accepts, so the form can never offer
an undeclarable category.

### Try it

1. Select a pure function you own, such as a child of `str-upper`, and
   open its **Effects** row where editing is available.
2. Pick *explicit contract*, tick nothing and save. This records a
   claim of purity.
3. For a harmless example of drift, reopen the contract, add `:time`
   and save. A literal string still reads no clock, so the declared
   effect is unused.
4. Clear the extra category. An explicit empty set keeps the purity
   check active. Pick *no contract* if you want to disable it.

## Effect propagation through HOFs

A higher-order function can invoke a callback with effects. For example,
mapping a database write over a collection requires permission to write
even if the iterator itself is pure. Inspect both the callback type and
the effective set of the enclosing graph.

Some callbacks must be pure. In `core.concurrency/swap` the `:func`
input has type `[:fn {:current a} a #{}]`. A callback that performs a
database write cannot satisfy this contract. The update may be retried,
as Lesson 12 explains.

## The `:secret` type-marker

The `:secret` marker wraps a type. In the package declaration of
`web.vault/secret-leaf`, `:input` contains an `:in` field with type
`[:secret :text]`. Its return type carries the same marker. The
`:network` effect describes the vault read separately.

`[:secret :text]` is a structural type (lesson 08). Its key
property is **asymmetric subtyping**:

- `:text` ⊆ `[:secret :text]` — a plain text VALUE
  flows into a secret slot (the slot wraps the value with
  taint).
- `[:secret :text]` ⊄ `:text` — a secret value REFUSES to
  flow into a plain text slot. Sync-time type-check rejects.

The asymmetry is the security property. Once a value is
secret-tainted, it can ONLY land in slots that are also
typed `[:secret …]`. Plain `:text` sinks (like a log statement
or a response body) are sync-time errors.

> **Deliberately exempt from Error Tolerance.** Ordinary type
> mismatches save anyway with a recorded diagnostic and only
> refuse to execute (Lessons 04 / 08). Secret-flow violations are
> a SECURITY class and keep the hard save-time reject: the write
> is rolled back and the API answers 400 — the guarantee must not
> depend on the derived diagnostics store. [docs/SECRETS.md](../SECRETS.md)
> has the flow-protection rules in full.

### Per-base-fn `:taint-propagate?`

For base-fns that handle user data (e.g. `:str`,
`:get`), taint propagation is a declarative FLAG at the
impl-side registration — `:taint-propagate? true` — applied
centrally by the type-checker: if ANY input carries `[:secret T]`
(or any hide-result marker), the return is lifted into the
marker too. So `(str "Hello " username)` where
`username` is secret produces a secret string. Base-fns whose
RETURN is inherently secret (`:vault-get`) simply declare
`[:secret :text]` as their return type.

The flags live in each base-fn's `impls.clj` map (see
`docs/SECRETS.md` § Propagation for the audit of which base-fns
propagate). You don't write them; library authors do. As a
fn-def author, you just see the chip turn `[:secret :text]` and
know "this value is now tainted."

## The executor hides secret returns

When a fn's return type is `[:secret T]`, `/api/execute` redacts
the result at the sink (`redact-outcome`): the value is replaced
with `nil` and a `tainted?` flag is set. The succeeded response is:

```json
{
  "status": "succeeded",
  "result": null,
  "tainted?": true
}
```

(A persisted row stores `:result null` and an `:error-data {:reason
:tainted}` sidecar.) There is no `result-hidden` / `result-type`
key — the value simply never leaves the server. The editor's
result pane renders the redacted body as a **Result hidden** notice
with a 🔒 in place of a value; a persisted row stores `:result null`,
so the Runs list has nothing to preview for it either.

This applies AT THE BOUNDARY (HTTP response). Within the
graph, the input and return types determine where sensitive values
can flow.

## When to reach for a secret

The rule of thumb: **anything you would hate to see in a Run result,
a log line, a branch diff or an exported package is a secret** — a
database password, an API token, a signing key, a DSN with a
password inside. The graph then holds only a *vault path*; the
value lives in OpenBao and reaches the executor at run time. Plain
per-environment configuration — a port, a base URL, a schedule —
is not sensitive; give it a literal (and pin it to its branch with
📍, lesson 23) rather than a vault entry.

Use the administrator's secret workflow for a secret input. Do not
paste a credential into an ordinary text binding, a Run form, a
description or package source. A field declared as `[:secret :text]`
records the sensitivity of the data. A field name alone cannot do
that. A consumer must accept the marked type or have a checked rule
for propagating the marker.

On the hosted cloud every organization's secrets live under its own
vault prefix, `org/<org-id>/` — the card shows the full path, and a
path outside your prefix is refused (403). Reading a bound secret at
run time records `:network`, so it works on a plan that allows network
access — the plans that also have somewhere to send it.

## The admin secrets UX

The **Secrets** rows in the explorer (toggle the **secrets**
filter) are the canonical admin flow:

1. Admin turns on the `🔒 secrets` lens and clicks **🔒 New secret**
   beside the chips.
2. Form asks for name, namespace, path, value, description.
3. On submission, the administrator's operation stores the value in
   OpenBao. The graph receives a function derived from
   `web.vault/secret-leaf`. Its input binding identifies the vault
   resolver and stores the path.
4. Other functions can reference that leaf where their contracts
   permit sensitive data. The executor resolves the path at run time.

Treat the secret as branch-specific. Confirm that the destination
branch has its own authorized binding before running a consumer. A
failed lookup returns a generic hint without exposing the value,
path or original exception.

## Try it

> Prefer to be shown? This lesson exists as a guided in-editor tour:
> [open the demo with the tour running](https://app.graphden.dev/?demo=1&tutorial=16)
> (no sign-up), or pick “Interactive tutorial” in the editor's
> account menu.

1. Find `:current-time-ms` in the editor. The Inspector's **Effects**
   row shows ONE chip: `:time`. Click the chip — the explainer
   popover gives the plain-English description.
   Open **Run** and check the warning before acknowledging the time
   effect. Execution also requires permission on the server. Inspect
   `web.sql/sql-exec` to see the secret type on its password field.
   Leave the credentials empty and the SQL operation unexecuted.

2. Open `core.system/sha256-hex`. Locate the fixed algorithm and the
   remaining `:s` input. Compare its computed effects with those of
   `current-time-ms`. The algorithm is data, so it adds no effect.
3. Inspect the declaration of `web.vault/secret-leaf` and compare
   `[:secret :text]` with a plain text field. Predict what happens
   when a plain text consumer receives a sensitive value. Without a
   checked propagation rule that connection is invalid.
4. Compare `str`, which propagates sensitivity. A concatenation that
   includes a secret stays sensitive even when the other parts are
   public. You can reason about this from the signatures without
   creating a credential or reading any vault data.

## What we glossed over

- **Effect drift logging at execute time** — the runtime ALSO
  observes which effects actually fired and logs drift against
  the declared set. So `:expects-effects #{}` for a fn that
  hits the network at runtime gets a drift log entry, not just
  the editor red outline.
- **`:effects #{:do}` and other invalid tags** — the validator
  rejects unknown categories at sync time. See `types.check`.
- **Taint-flow audit** — which base-fns currently propagate
  taint vs which don't (and why). See [docs/SECRETS.md](../SECRETS.md).

## Next

[Lesson 17 — Tests: the `tests` namespace](17-tests.md)
