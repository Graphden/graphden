# Lesson 09 — Higher-order functions and `:fn`-typed slots

**Goal** — Recognize when a reference supplies a computed value and
when it supplies a callable. Predict which inputs come from each call
and which ones the enclosing function supplies.

**Concepts introduced** — higher-order function (HOF), callback,
invocation input, closure capture and callable result.

## The two kinds of slot

The receiving field's type tells you how a reference is used.

- A text field expects text. A reference to an uppercase function
  supplies its result when that field is needed.
- A field of type `[:fn {:item a} b]` expects a callable. The receiving
  operation can pass it an item of type `a` and get back a `b`.

An ordinary function can become a callback without running its body.
If the referenced function itself returns a callable, the executor
evaluates that constructor to obtain the callable.

## Where a callable runs

The full callable type is `[:fn args ret effects execution]`. An
execution profile identifies a backend, such as `:jvm-server` or
`:browser-main`. A pure implementation still needs support on the
chosen backend. A browser plan also needs support for the callback
invocation. See [TYPES.md — Callable execution contracts](../TYPES.md#callable-execution-contracts).

Authority is a separate check. The current account, organization and
branch determine what you may read and execute. Declaring an effect
describes what an operation does without granting permission to do it.

The `core.system/server-call` boundary supports an explicit asynchronous
call to a checked, read-only server operation with closed configuration.
The browser receives an opaque descriptor. The server verifies the
source, permissions, context and typed input on each call. See the
[server-call contract](../../resources/packages/app/ui-preview/README.md#explicit-read-only-server-calls).

## `:map` — the canonical example

The installed `core.hof/map` takes a collection and a callable.
Here are the relevant input types from its package declaration.

```edn
{:input {:func {:type [:fn {:item a} b]}
         :coll {:type [:union :null [:list a]]}}
 :return-type [:list b]}
```

Look at the binding from the optional package example
`examples.hof/ex-upper-each`.

```edn
{:bind {:func [:ref :core.strings/str-upper]
        :coll [:list-builder
               {:tail :append-only
                :items [[:value "alpha"] [:value "beta"] [:value "gamma"]]}]}}
```

These are package fragments. The collection supplies three text
items. The callback has one open text parameter, `string`. Each
invocation supplies a new item to that parameter. The result is
`["ALPHA" "BETA" "GAMMA"]`. The caller has no extra `string` to fill.

## `:future` — non-iterating HOF

The installed `core.concurrency/future` takes a zero-argument body.
Its declaration includes these types and effect.

```edn
{:input {:body {:type [:fn {} :any]}}
 :return-type [:fn {} :null]
 :effects #{:process}}
```

It schedules the body once in a background thread and returns a
callable that can interrupt the thread. The body and the returned
stopper have different jobs. The stopper stays inside the running
program. See [Lesson 35](35-services.md) for service lifecycles.

## Invocation input: how `:request` propagates

A server prepares a handler and later invokes it for each incoming
request. The handler may delegate work to another function that reads
the request. Its input contract routes the current `request` to that
reader. Each invocation gets its own request.

A **capture** comes from the surrounding computation. For example,
a callback can compare every incoming item with a threshold chosen
when preparing the callback. The item changes on each call. The
threshold stays available throughout that mapping operation. See
[CLOSURE_CAPTURE.md](../CLOSURE_CAPTURE.md#specification) for the
parameter-selection rules.

## A function that returns a function

A constructor can return a callable that keeps its configuration.
Imagine a database operation that captures a connection configuration
and accepts a fresh query record each time it runs. Creating that
callable and executing a query are separate steps. The query's effect
and the result's secret marker still apply when the callback runs.

Configuration can vary by branch. See
[configuration and branches](23-branches.md#what-doesnt-merge-branch-local-fn-defs).
For database connections, see [external SQL pools](../TUTORIAL_API_POLL.md).

## Iterating vs one-shot

| Operation | How often the callback runs | What it receives |
|---|---|---|
| `map` | Once per collection item | The current item |
| `future` | Once in the background | No call arguments |
| HTTP handler | Once per incoming request | The current request |

The callable type tells you which inputs a single invocation accepts.
The enclosing operation decides how often to invoke it.

## Try it

[Open the demo with lesson 09 selected](https://app.graphden.dev/?demo=1&tutorial=09).
Inspect `core.hof/map` under **Declared inputs (read-only)**. Find
`coll` and `func`. Run `core.strings/str-upper` with `alpha` to see the
result of one possible callback invocation. For a real caller, find
`_account-methods-identity-rows` under `app.ui-account`. Its callback
renders one row per identity.

For a hands-on callback exercise, use
[Lesson 47](47-computed-record-and-callback.md) when your editor offers
its templates.

1. Extend `lesson-compute.structured/lesson-computed-greeting` on a
   scratch branch.
2. Under **Remaining inputs**, expand **style**. Bind **callback** to
   `lesson-compute.callback/mark-greeting`. The callback already has a
   saved mark of `!`.
3. Bind **profile** using **Choose function** and select
   `lesson-compute.builder/build-greeting-profile`. That function
   supplies a record. Its `name` field remains open.
4. Open **Run**. Supply `Ada` for the builder's name and `team` for
   the style suffix. Check for `Hello Ada! · team`.

The renderer supplies the built name to the callback. Compare the
two fields you filled in the form with the callback's `string`
parameter. The renderer takes care of that parameter on each call.

### Going further (fns.edn / MCP only)

Read `examples.hof/ex-upper-each` in the examples package when
installed. Find the callable field and the field supplying the list.
What would a change in the element type require of the callback?
See [docs/TYPES.md § Narrowing as a way of working](../TYPES.md#narrowing-as-a-way-of-working).

## What we glossed over

A callback can accept several named parameters. Inspect its contract
to find the invocation fields and captures. For the eager `map`
operation, `coll` is required. The separate `map-xf` operation builds
a transducer for use inside another computation.

## Next

[Lesson 10 — Composing pages from components](10-components-and-pages.md)
