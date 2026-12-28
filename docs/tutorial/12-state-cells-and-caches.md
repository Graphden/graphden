# Lesson 12 — State: cells, swap, and a graph-native cache

**Goal**: by the end of this lesson you can hold mutable state
*inside the graph* — a counter, an accumulator, a cache — that
survives across calls, built entirely from fn-defs with no Clojure.
You'll know when state lives for one call or for a compiled graph, and the
one scope limit to plan around.

**Concepts introduced**: `:atom`, `:cell`, `:swap`, `:reset`,
`:deref`, `:swap-conj`, per-call vs per-registry lifetime,
per-instance scope, the `:state` effect.

## Why state in a graph

Everything so far has been pure: a fn takes inputs and returns a
value. Sometimes you need to *remember* something between calls —
count requests, cache an expensive result, accumulate a log.

Graphden gives you `clojure.core`'s atom as base-fns, so the
remembering is composed in the graph and visible/editable in the
editor, instead of hidden in an impl.

| Base-fn | Clojure | What it does |
|---|---|---|
| `:atom`  | `(atom v)`      | A box holding `v`, **fresh each call** |
| `:cell`  | `(atom v)`      | A box holding `v`, **shared across calls** |
| `:deref` | `@a`            | Read the box's current value |
| `:swap`  | `(swap! a f)`   | Atomically replace the value with `(f current)` |
| `:reset` | `(reset! a v)`  | Replace the value with `v` (no read) |
| `:swap-conj` | `(swap! a conj x)` | Append `x` (a fn-def over `:swap`) |

`:atom` and `:cell` hold the same kind of box. The only difference
is **lifetime**, and it is the whole story of this lesson.

## `:atom` — one call's scratch space

An `:atom` fn-def hands back a **fresh** box on every top-level
`execute`. Within that one call, every reference to the same
`:atom` fn-def resolves to the *same* box (results are cached
within one execution) — so several steps can share it — but the
next call starts over.

That's exactly what you want for a per-request accumulator: a
transaction journal, a running total for one computation. It's the
box behind the `:try`-based rollback pattern you'll see in the CRUD
package.

## `:cell` — state that outlives the call

A `:cell` is allocated **once** and baked into the graph like a
constant (lesson 04's `:value`), so the *same* box is handed back on
every `execute`. Write to it in one call and the next call sees the
write. That's what turns three primitives into a cache.

### Try it: a hit counter

Count hits by recording one item per hit. The guided exercise linked
below uses a list cell and `core.concurrency/swap-conj`. Read its `:bind`
map first.

```edn
{:func [:ref :core.concurrency/_conj-into]}
```

The parent, `swap`, supplies the current contents of the box to the
callback. The callback also needs the item from the caller. Here is the
binding map from `_conj-into`.

```edn
{:coll [:project [:current]]
 :item [:project [:value]]}
```

The two fields arrive at different times. The caller supplies `:value`
once. A concurrent write may cause `swap` to retry the callback with a
new `:current`. Its callback type `[:fn {:current a} a #{}]` requires a
pure update, so a retry won't repeat an external action.

Trace two calls using an initially empty vector and the text `tick`.
The box holds `["tick"]` after the first call and `["tick" "tick"]` after
the second. The hit count is the length of that vector. A fresh `atom`
on each call would give you one item each time. For a real counter,
store the count itself so the box doesn't grow with every request.

### Try it: a graph-native cache

Find `response-cache-cell` in `web.http`. It inherits `cell` and starts
with `{:initial-value [:value {}]}`. Read these three `:bind` maps in
the same package. You can trace the cache without changing any live
entries.

```edn
;; _response-cache-current, a child of deref
{:a [:ref :web.http/response-cache-cell]}

;; response-cache-get, a child of get
{:coll [:ref :web.http/_response-cache-current]
 :default [:value nil]}

;; _response-cache-store, a child of reset
{:a [:ref :web.http/response-cache-cell]
 :v [:ref :web.http/_cache-updated]}
```

The lookup leaves `:key` open. An absent key returns the explicit
default `nil`. The writer replaces the contents of the **same cell**.
Open `_cache-updated` to see how it chooses between associating an entry
into the current map and starting fresh when the cache is full.

Try tracing the key `"a"` through an empty cache on paper. The first
read returns `nil`. If the writer stores `{"a" 1}`, the next read returns
`1`. The keyword `:a` would look up a different entry.

## `:swap` vs `:reset` — which write

`:swap` reads-and-writes atomically: `(f current)` can't lose a
concurrent update. `:reset` just overwrites; two callers racing can
drop one write. Use `:reset` only when a lost write is harmless —
an idempotent cache (same key always maps to the same value)
recomputes the dropped entry next time, which is why the cache above
uses it. Reach for `:swap` (or `:swap-conj`) when the update depends
on the current value and must not be lost — like the counter.

## The `:state` effect

`:swap` and `:reset` carry the `:state` effect (lesson 16): they
mutate shared state. It shows on the effect strip of anything built
on them, so a reader can see at a glance that a fn writes state and
isn't pure. `:deref` (a read) and `:cell`/`:atom` (allocation) don't.

## The one scope limit

A `:cell` lives in **one executor process**. Run several pods behind
a load balancer (lesson 35's cardinality, [SCALING.md](../SCALING.md))
and each has *its own* cell — a write on pod A is invisible to pod B.
That's fine for a cache of identical, recomputable data (the worst
case is a recompute on the other pod), but it is **not** shared
state. For state that must be consistent across pods you need an
external store (Redis, a database row) — a `:cell` won't do it.

One more rule: `:cell` is persistent only when its `:initial-value`
is a **literal** (a compile-time constant, as in the examples). Bind
it to a fn-ref and there's nothing to bake once, so it quietly
falls back to `:atom` behaviour — fresh each call.

## What we glossed over

- *How* `:cell` bakes its box once and `:atom` doesn't — the
  compile-time-value mechanism in the executor's compile pipeline.
  You don't need it to use them; it's toured in the developer code
  tour ([docs/devtour](../devtour/README.md), executor block).
- The `:try` + `:atom` transaction-journal pattern in full — see the
  CRUD package's secret/entity write units.
- Cross-branch behaviour: a `:cell`'s box is per-compiled-registry,
  so two branches with identical graphs may share one — see
  [VERSIONING.md](../VERSIONING.md).

## Next

[lesson 13 — Recursion: loops without cycles](13-recursion.md)

> Prefer to be shown? This lesson exists as a guided in-editor tour:
> [open the demo with the tour running](https://app.graphden.dev/?demo=1&tutorial=12)
> (no sign-up), or pick “Interactive tutorial” in the editor's
> account menu. The tour uses a list cell and `:swap-conj` and runs the graph twice. In the Run pane, enter `tick` in the required
> `value` field, acknowledge the side effects, then click Run again
> with the same value: one row after the first run, two after the
> second, with nothing in the graph changed in between.
