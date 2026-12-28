# Lesson 06 — Lists: seed, append, close

**Goal** — Save and edit a list, then recognize when a package builds
a list from separate expressions.

**Concepts introduced** — list value, item, order, list builder, seed,
append-only tail and closed tail.

## A list slot on the card

The `nums` field of `core.arithmetic/add` has type `[:list :numeric]`.
One field accepts a whole ordered collection. This direct child proposal
for MCP supplies two numbers in a single binding.

```edn
[{:namespace "tutorial.totals"
  :name :base-sum
  :parent :core.arithmetic/add
  :bind {:nums [:value [1 2]]}}]
```

Running `base-sum` with `{}` gives `3`. Both numbers belong to the same
literal. To replace the second number, edit the value of `nums`. To
supply an empty list, use `[:value []]`. Leaving the binding out would
leave the field open.

## Seed in the parent, append in the child

A package author may need some items to come from functions. A **list
builder** gives each item an expression and declares what can follow
the initial items. For example, this package binding builds a list of
three parts.

```edn
{:bind {:parts [:list-builder
                {:tail :append-only
                 :items [[:value "Hello, "]
                         [:ref :examples.free-args/_ex-greet-name-up]
                         [:value "!"]]}]}}
```

This is a fragment of `examples.free-args/ex-greet`. The middle item
computes the uppercase name. With `name` set to `Ada`, the parts are
`["Hello, " "ADA" "!"]`. The parent string operation joins them into
`"Hello, ADA!"`.

The initial items form the **seed**. An append-only continuation in a
child keeps that prefix and adds items after it. The parent's result
stays the same. In the first example, `[:value [1 2]]` is already a
complete list value. Editing that literal replaces the value on its
owner.

## Closing a list

A package builder can declare `:tail :closed`. A descendant cannot
continue that builder. This is useful when, for example, the order
and number of items in a response must stay fixed.

```edn
[:list-builder {:tail :closed
                :items [[:value "status"] [:value "body"]]}]
```

Use these builder examples to read package source. In the direct
child MCP form and the editor's JSON value field, supply a literal
list for this exercise.

## Try it

[Open the demo with lesson 06 selected](https://app.graphden.dev/?demo=1&tutorial=06).
On a scratch branch, work with a list you own.

1. Find `add` under `core.arithmetic`, choose **Extend** and save
   the child as `tutorial-base-sum`.
2. Choose **Bind** beside `nums` under **Remaining inputs**. Enter
   `[1, 2]` and confirm. Run the function and check for `3`.
3. Open **Structured inputs → Bound inputs**. Choose **Edit** beside
   `nums`. Replace the list with `[2, 0, 1]` and save.
4. Reopen **Edit** to check the order. The sum alone cannot tell you
   whether you saved `[2, 0, 1]` or `[0, 1, 2]`.
5. Change the list to `[2, 0, 1, 3]`, save and run. Expect `6`.
   Inspect the installed parent. Its `nums` field is still open.

## What we glossed over

Lesson 08 covers the element type. Lesson 09 explains how a function
can process each item. Lesson 10 shows why a list of computed items
is useful when building a page.

## Next

[Lesson 07 — Optional, required and sealed](07-optional-required-sealed.md)
