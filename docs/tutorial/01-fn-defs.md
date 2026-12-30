# Lesson 01 — Anatomy of a fn-def

**Goal** — Write a function declaration, identify the input it inherits
and predict what happens when you run it.

**Concepts introduced** — `fn-def`, `:namespace`, `:name`, `:parent`,
`:bind`, base functions and `fns.edn`.

A **fn-def** describes a computation in the graph. A **slot** identifies
a named, typed field. A **binding** supplies a value for a field in a
particular function. See [slots and bindings](04-slots-and-bindings.md).
A **type** describes the allowed values. [Lesson 08](08-types.md) explains
how the graph represents types.

## The smallest meaningful fn-def

Here is a complete proposal for the MCP tool `upsert-fn-defs`. Pass this
vector as the EDN string in `fn-defs` on your own branch.

```edn
[{:namespace "tutorial.labels"
  :name :greeting
  :parent :core.strings/str-upper
  :bind {:string [:value "hello"]}}]
```

- **`:namespace`** and **`:name`** together give you the qualified
  reference `:tutorial.labels/greeting`. Another namespace can have its
  own `greeting`.
- **`:parent`** selects the installed uppercase function. It accepts a
  record with one text field, `string`.
- **`:bind`** tells Graphden how to fill fields. The expression
  `[:value "hello"]` supplies literal text.

Run `greeting` with an empty input record. You get `"HELLO"`. With
`:bind {}` the field would stay open and you could choose a different
string on each run.

## Where fn-defs live

The editor and MCP both work with the graph on the selected branch.
In the editor you can extend an eligible function and use **Bind**.
For MCP, start with [the authoring guide](../AI_CONTEXT.md). A direct
child proposal needs an eligible installed parent and a qualified name
for that parent.

Package authors keep declarations in
`resources/packages/<pkg>/<module>/fns.edn`. The module declares
`:input-format 2` and a namespace. A package composition can carry a full
`:input` contract and bindings at nested paths. See
[PACKAGES.md](../PACKAGES.md). Keep exported definitions intact when
round-tripping them.

## Two kinds of fn

| Kind | Where its behavior comes from | Example |
|---|---|---|
| Base function | An installed implementation with a declared input and result | `:core.strings/str-upper` |
| Composition | Parents and bindings in the graph | `:tutorial.labels/greeting` |

Being able to inspect a function does not guarantee permission to extend
it or run it. Check the actions on its card.

## A fn-def that uses a fn-def

After saving `greeting`, create a second function on the same branch.

```edn
[{:namespace "tutorial.labels"
  :name :quiet
  :parent :core.strings/str-lower
  :bind {:string [:ref :tutorial.labels/greeting]}}]
```

The parent tells you which operation runs. The reference tells you
where its text comes from. When `quiet` needs the text, Graphden
evaluates `greeting`, gets `"HELLO"` and converts it to `"hello"`.
A callable field can instead ask Graphden to prepare a function for
later use. [Lesson 09](09-higher-order-functions.md) explains the difference.

## Try it

[Open the demo with lesson 01 selected](https://app.graphden.dev/?demo=1&tutorial=01).
You can also do this exercise independently on a scratch branch with
editing enabled.

1. Create a namespace named `tutorial` in the Explorer. Find `add` under
   `core.arithmetic`. Its input has one field, `nums`, which accepts a
   list of numbers.
2. Choose **Extend** from its **⋯** menu. Name the child `one-plus-one`
   and save it in `tutorial`.
3. On the child, open **Remaining inputs**. Choose **Bind** beside
   `nums`, enter `[1, 1]` and confirm.
4. Choose **Run** on the child and submit the form. Check that the
   result is `2`.
5. To try another sum, open **Structured inputs → Bound inputs**.
   Choose **Edit** beside `nums`, change it to `[1, 2]` and save.
   Run again to get `3`.

In a direct child proposal, the first binding would be
`:bind {:nums [:value [1 1]]}`. The editor accepts the list itself as JSON.

## What we glossed over

Lesson 03 explains how a function can have several parents. Lesson 04
shows how a binding identifies a field. Lesson 06 covers the difference
between a list value and a list built from expressions.

## Next

[Lesson 02 — Reading a card](02-reading-a-card.md)
