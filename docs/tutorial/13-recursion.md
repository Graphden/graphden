# Lesson 13 — Recursion: loops without cycles

**Goal** — Trace a recursive calculation and identify where it stops,
without adding a cycle to the graph.

**Concepts**: the cycle constraint, `:fix`, the step fn, `:self` and
`:input`, the base case, `:invoke`, `*max-recursion-depth*`.

> Prefer to be shown? This lesson exists as a guided in-editor tour:
> [open the demo with the tour running](https://app.graphden.dev/?demo=1&tutorial=13)
> (no sign-up), or pick “Interactive tutorial” in the editor's
> account menu. The tour follows the branch walk explained below.

## The problem this solves

Lesson 09 covered the collection case: `map`, `filter` and friends
repeat something over a sequence you already have. This lesson is the
other kind of repetition — where the number of steps depends on what
you find as you go. Walking a parent chain until you hit a root.
Retrying until a condition holds. Flattening a nested structure.

In a normal language you would call the function from inside itself.
Evaluation dependencies must form a DAG. The per-binding write guard
rejects longer dependency cycles; sync-time topological sorting also rejects
bare self-references. Identity-only `:fn-ref` edges do not evaluate their
targets and are excluded from that rule ([CONSTRAINTS.md](../CONSTRAINTS.md)).
There is no flag that enables graph-level recursive evaluation.

That constraint is load-bearing — it is what makes the graph safe to
compile eagerly, to lay out, and to reason about — so recursion gets an
escape that does not weaken it.

## `:fix` — the escape hatch that isn't a cycle

`:fix` is a base-fn with two slots:

| slot | what it takes |
|---|---|
| `:step` | a callable — the body of the loop |
| `:input` | the value the first iteration starts from |

`:fix` invokes your step with **two call-site args**:

- `:input` — the current iteration's value;
- `:self` — a one-argument callable that re-enters the step.

The step decides, each time, whether to return a value (the base case)
or to call `:self` with the next input. No fn in the graph points at
itself: the self-reference is created at RUN time, inside `:fix`'s
impl, and the graph stays acyclic. Nothing about the cycle check is
relaxed.

If the step never reaches its base case, the depth bound
(`*max-recursion-depth*`, default 1000) stops it with
`:recursion-error/max-depth-exceeded` — a typed error, not a blown
stack.

## The shape, in one worked example

Sum `1 + 2 + … + n`. Pass the step a record with `:n` (the counter) and
`:acc` (the running total). When the counter reaches zero, return
`:acc`. Otherwise call `:self` with the counter decreased by one and the
old counter added to the total.

| Input to the step | Action |
|---|---|
| `{:n 4 :acc 0}` | Call `:self` with `{:n 3 :acc 4}` |
| `{:n 3 :acc 4}` | Call `:self` with `{:n 2 :acc 7}` |
| `{:n 2 :acc 7}` | Call `:self` with `{:n 1 :acc 9}` |
| `{:n 1 :acc 9}` | Call `:self` with `{:n 0 :acc 10}` |
| `{:n 0 :acc 10}` | Return `10` |

Both fields travel as one value. A lazy `:if` evaluates only the chosen
arm, so returning the accumulator never evaluates another recursive
call. The table shows the calculation. To see the actual graph wiring,
follow the installed example next.

## Reading a real one

Find `storage.branches/branch-chain`. It inherits `:fix` and
`:BranchChainInput`. Its input starts with a branch identifier. Two
entries in the package's `:bind` map choose the starting state and the
step.

```edn
{:input [:ref :storage.branches/_branch-chain-initial-state]
 :step [:ref :storage.branches/_branch-chain-step]}
```

The state contains `:cur`, the branch to inspect, and `:chain`, the
identifiers collected so far. `_branch-chain-step` inherits `:if`.
Read its three bindings.

```edn
{:test [:ref :storage.branches/_branch-chain-has-parent?]
 :then [:ref :storage.branches/_branch-chain-recurse]
 :else [:ref :storage.branches/_branch-chain-result]}
```

Follow `:then` to the `:invoke` child. Its binding map shows the
difference between an input supplied by the step and a function
reference.

```edn
{:func [:project [:self]]
 :arg [:ref :storage.branches/_branch-chain-next-state]}
```

The projection reads the callable from the current invocation. The
reference computes one new state. In the other arm,
`_branch-chain-result` reads `:chain` from `:input` and the walk stops.
These are package excerpts. Keep the complete input declarations and
other bindings when reading or exporting the package.

## When NOT to reach for it

- **A sequence you already have** → `:map` / `:filter` / `:reduce`
  (lesson 09). They are clearer and the layout shows the shape.
- **A long-lived loop with effects** → a service (lesson 35).
  `:loop-until-interrupted` and `:schedule` exist for "keep doing this
  until stopped"; `:fix` is for computing a value.
- **Unbounded input** → the depth bound is 1000 by default. A walk
  over something that can be arbitrarily deep needs an explicit guard
  in the step, not a bigger bound.

## Try it

1. Trace the table again with `{:n 0 :acc 7}`. The first step returns
   `7` without invoking `:self`.
2. Suppose the test compared the counter with `5` instead. Starting
   from `4`, the counter can only decrease. Identify the missing stop
   condition before running a recursive calculation.
3. In the Explorer, open `branch-chain` and find the three branches of
   `_branch-chain-step` shown above. Which branch reads `:chain`?
4. Imagine a review branch whose parent is the root. The first step
   adds the parent and moves `:cur` to the root. The second returns the
   two IDs in child-to-root order. Compare that with starting at the
   root itself.
5. For a graph you own, inspect the saved input and references with
   `describe-fn` over [MCP](../MCP_CLIENTS.md). A callable supplied by
   the step stays inside that invocation.

## Where this shows up next

- **Services** (lesson 35) — the other kind of repetition: effectful,
  supervised, and stopped by an interrupt rather than a base case.
- **Tests** (lesson 17) — a recursive fn is worth an `:assert-eq`
  covering the base case AND one recursive step; those are the two
  places this shape goes wrong.

## Next

[Lesson 14 — Live fragments: htmx from the graph](14-htmx-fragments.md)
