# Lesson 05 — Free arguments and how they propagate

**Goal** — Find the input a caller must supply after a function has
inherited fields, saved values and references.

**Concepts introduced** — free argument, remaining input, occurrence,
public name, projection and callback.

## What "free" means

A field is **free** when a caller can still supply it. An open field
may be optional. Check `required-now?` in the current contract to see
whether a run needs it ([Lesson 07](07-optional-required-sealed.md)).

## If you think in Clojure

Imagine a function taking one map and reading its `:string` key.
Saving a literal for that key specializes the function. Calling the
specialized version with `{}` still gives the operation the text it
needs. Supplying text for a single run leaves the declaration unchanged.

## Free args bubble up

Consider a function that uppercases some text and a second function
that counts the characters in the result. The counter gets a computed
string, yet the uppercase operation still needs text. Graphden tracks
the open field through that reference.

```text
caller supplies text → str-upper → str-len → count
```

Check the published input of the outer function. Its contract tells
you how to reach the original text. Two calls to the same operation
can have independent input paths even if their leaf names match.

## Declare a free arg explicitly

Give the direct child an empty binding map to leave the field open.

```edn
[{:namespace "tutorial.labels"
  :name :shout
  :parent :core.strings/str-upper
  :bind {}}]
```

For MCP, submit the next proposal on the same branch after saving
`shout`. The `string` field of `str-len` now reads the result of `shout`.

```edn
[{:namespace "tutorial.labels"
  :name :shout-length
  :parent :core.strings/str-len
  :bind {:string [:ref :tutorial.labels/shout]}}]
```

## Seeing free args in the editor

Compare **Remaining inputs** on the two functions. Check the whole path
of the text field. Under **Bound inputs**, look for the reference on
`shout-length`. Both sections can contain a field called `string` because
one field consumes the result and another supplies its input.

## Free args + HOF

A higher-order function can provide some fields each time it invokes
a callback. For example, a mapping operation supplies the current item.
Only inputs still needed from the outer caller belong in that caller's
Run form. Lesson 09 shows the distinction.

## Renaming a slot through the chain

Use **Rename** to give an open field a useful public name. In package
source a composition can describe how several occurrences relate. This
fragment comes from `examples.free-args/ex-double-greet`.

```edn
{:public-names
 {[:parts :item-0 :name] :name
  [:parts :item-2 :name] [:project [:parts :item-0 :name]]}}
```

The first occurrence exposes `name`. The second reads the same input.
Supplying `bob` once gives `BOB & BOB`. In `ex-pair-greet`, the two calls
have independent inputs called `first` and `second`. See
[the package examples](../STRUCTURED_INPUT_STORAGE.md) for both forms.

## A common gotcha — a literal keyword and a reference

The expression tag decides what happens. `[:value :active]` supplies
the keyword `:active` to a field that accepts keywords.
`[:ref :tutorial.labels/shout]` selects a named computation. The reference
must be accessible and compatible with the receiving field.

## Try it

[Open the demo with lesson 05 selected](https://app.graphden.dev/?demo=1&tutorial=05).
In the editor, run `core.strings/str-upper` with `Ada`. Extend it as
`tutorial-greeting` and bind `hello` to `string`. Running the child
now gives `HELLO` without any input. Extend the original parent again
as `tutorial-renamed`. Under **Remaining inputs**, rename `string` to
`payload`. Run with `Grace` in that field to get `GRACE`.

For a second exercise on a writable branch, try the two MCP declarations above.

1. Run `shout` with `{:string "Ada"}`. Expect `"ADA"`.
2. Read `shout-length` with `describe-fn`. Supply `Ada` at the reported
   text path in **Run**. Expect `3`.
3. Run again with `Grace`. Expect `5`. The reference stays in place
   between runs.

### Going further (fns.edn / MCP only)

Read the two greeting examples in the optional examples package. Find
the public names in each declaration. Predict how many text values a
caller supplies before checking the computed contract.

## What we glossed over

For the interaction between field types, requiredness and compatibility,
see [Lesson 07](07-optional-required-sealed.md) and [TYPES.md](../TYPES.md).

## Next

[Lesson 06 — Lists: seed, append, close](06-lists.md)
