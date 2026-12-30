# Lesson 17 — Tests: the `tests` namespace

**Goal**: by the end of this lesson you can write tests for your
fns — as ordinary fns in a `tests` namespace — run them, read their
pass/fail dots in the sidebar, and understand when graphden re-runs
them for you automatically.

**Concepts introduced**: the `tests` namespace segment, `:assert`,
`:assert-eq`, test statuses, the `tests`
filter chip with its **▶ Run all** action, the Inspector's **Test** section,
auto-run on writes.

## What a test is

There is no `test` entity and no `is-test` flag. A **test** is an
ordinary named fn that lives in a namespace whose dotted path
contains the segment `tests` — `tests.parser`, `myproj.tests`,
`myproj.tests.api` all qualify (`testsuite` does not; matching is by
segment, not substring). Names starting with `_` are the tests
namespace's private helpers, not tests.

A test **passes** when it executes without a throw. Two base-fns
give you the throw:

| Base-fn | Args | Fails when |
|---|---|---|
| `:assert` | `:value` | the value is falsy (nil / false) |
| `:assert-eq` | `:actual`, `:expected` | the two differ (Clojure `=`) |

Neither takes a message — the *test's name* is the label of the
invariant, and a failed `:assert-eq` carries both operands in its
error data.

The runner supplies no input. Bind every required field before running
the test. A default can satisfy an optional field. Check the remaining
input after adding a reference, because that reference may introduce
new requirements.

## Try it

The guided exercise reproduces the installed test's sum of `10` with
`[1, 2, 3, 4]`. The independent exercise below uses `[2, 2]` to build
a new assertion. Finish the tour and clean up its practice branch before
reusing the name `tutorial-sum`.

> Prefer to be shown? This lesson exists as a guided in-editor tour:
> [open the demo with the tour running](https://app.graphden.dev/?demo=1&tutorial=17)
> (no sign-up), or pick “Interactive tutorial” in the editor's
> account menu.

Open `core.tests/add-sums-every-number` in the Explorer. The function
inherits `assert-eq`. Follow `:actual` to the child of `add` and look
at its `:nums` binding.

```edn
{:nums [:list-builder
        {:tail :append-only
         :items [[:value 1] [:value 2] [:value 3] [:value 4]]}]}
```

The binding builds the input list in order. Compare the sum with the
test's `:expected` binding, `[:value 10]`. This is an installed test.
Inspect it without changing the package.

To try a smaller case, use a branch where you can create functions.

1. Extend `core.arithmetic/add` as `tutorial-sum`. In the Inspector's
   **Bindings** tab choose **Bind** for `nums`. Enter the JSON array
   `[2, 2]` and confirm. This supplies a whole list in one binding.
   Its EDN representation is `{:nums [:value [2 2]]}`. Run it and
   check that the result is `4`.
2. For the assertion, use a namespace with a `tests` segment, such
   as `myproj.tests`. Keep `tutorial-sum` outside it.
3. Create `two-plus-two` as a child of `core.logic/assert-eq` in that
   test namespace. Open **Bindings** and find `actual` and `expected`.
4. Where the editor offers **Choose function**, bind `actual` to
   `tutorial-sum`. Bind `expected` to the number `4`. A text value
   containing the character `4` would be a different value.
5. Check that the test has no required input left and run it.
   A passing assertion returns its actual value. A failing assertion
   reports the two operands.
6. On your own test, choose **Edit** for the saved `expected` binding,
   change it to `5` and save. Run the test to see the failure.
7. Change the expectation back to `4` and rerun. Check the result
   before trusting the status dot.

Now the surfaces:

- In the Explorer's filter bar click the **✓ tests** chip (or press
  `Space t`) — the tree
  focuses on your tests, each with a status dot: **green** passed,
  **red** failed, **grey** no recorded run for the current fn-version.
- With the ✓ tests chip on, the chip row shows **▶ Run all** — every test
  on the branch runs, and the dots update one by one as each run
  lands (the chip keeps a live signal open, so nothing needs a
  refresh). The chip's number is how many tests of YOURS the branch
  has — and, in red, how many of them failed. The platform ships its
  own self-tests too (`core.tests`, `web.tests`, …): they show under
  the tree with their dots and run one at a time from the Inspector,
  but Run all leaves them out — they are graphden's tests, not your
  project's.
- Select a test and open the Inspector's **Bindings** tab: a
  **Test** section shows the same status with the assertion's
  message on a failure, and **Run this test** runs just this one —
  the section re-renders from the run itself.

Statuses are keyed to the fn's *current version*. An edit to its own
fields creates a new version and reads "not run yet" until it runs.
The binding edit in step 7 does not create a new fn-version, so its
previous colour can remain until auto-run finishes. A status does not
prove that every dependency still matches the last run.

## Auto-run

When you edit any fn, graphden already knows — from the graph
itself — which tests depend on it (the reverse closure over ref /
parent / type edges). Those tests re-run automatically in the
background, debounced, and their dots refresh. Two deliberate limits:

- Only **pure** tests auto-run. A test whose closure declares
  effects (`:network`, `:db`, …) runs only from the Run buttons —
  nothing fires network calls just because you saved an edit.
- Big blast radii are capped (25 tests per pass) — the rest retain
  their previous status until you press Run all.

This is the graph paying rent: no file globs, no watch-mode
heuristics — the dependency edges that *are* your program select
exactly the affected tests.

## What we glossed over

- Statuses are ordinary execution rows (Lesson 15's history) with
  the standard retention sweep — successful rows expire after seven days,
  failed rows after thirty. A test returns to grey when no matching run
  remains; re-run to refresh.
- The HTTP face (`POST /api/tests/run`, `GET /api/tests/status`) and
  the auto-run internals — [TESTS.md](../TESTS.md).
