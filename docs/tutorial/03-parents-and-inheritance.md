# Lesson 03 — Parents and inheritance

**Goal** — Predict which fields a child can fill and trace an inherited
binding to the function that supplied it.

**Concepts introduced** — parent, child, ancestor, inherited binding,
multiple inheritance and shared ancestors.

## A `:parent` is a row pointer

In source, `:parent :core.strings/str-upper` identifies an operation by
namespace and name. When the declaration is saved, the graph records
the parent's ID in the child's `:parent-ids`. The child can reuse the
parent's input contract without copying its implementation.

Follow the parent to answer “What will this function do?” Follow a
reference in a binding to answer “Where does this field get its value?”

## Single inheritance — the common case

Here are two direct children for MCP on a scratch branch. Both inherit
the same text field.

```edn
[{:namespace "tutorial.labels"
  :name :open-label
  :parent :core.strings/str-upper
  :bind {}}
 {:namespace "tutorial.labels"
  :name :fixed-label
  :parent :core.strings/str-upper
  :bind {:string [:value "arrival"]}}]
```

| Child | Input at Run | Result |
|---|---|---|
| `open-label` | `{:string "gate"}` | `"GATE"` |
| `fixed-label` | `{}` | `"ARRIVAL"` |

The parent still accepts any valid text. Each child has its own set
of bindings. A saved value fills that occurrence, so the Run form for
`fixed-label` no longer asks for `string`.

To change a local binding, edit it on its owner. To create another
variation while keeping the original result, start from a function
where the field is still open.

## Multiple inheritance (MI) — when you'd use it

A package can combine independent decisions. In the installed
`web.response` module, `ok-response` supplies the HTTP status and
`json-content-type` supplies a header. The package composition
`json-ok-response` inherits both.

```text
                  json-ok-response
                  /              \
      json-content-type        ok-response
                  \              /
                    ring-response
```

This shape is called a **diamond**. Graphden visits the shared ancestor
once when assembling the input contract. The two parents contribute
different bindings to the same response. The body is still available
to the caller.

Read this as a package example. The short MCP declarations above each
select **one** eligible installed parent. Use the existing response
functions to inspect multiple inheritance.

### MI restrictions

- Different fields competing for the same input name make a path
  ambiguous.
- A shared field must have a consistent declaration along both paths.
  Incompatible declarations or overlapping writers can invalidate the
  composition. Reordering the parents is no substitute for choosing one
  source for each value.

Check the type and the reported path before editing. See
[Lesson 08](08-types.md) and [Lesson 19](19-errors-and-diagnostics.md).

## The fn-card as a chain visualizer

Start with the selected function. Read each parent row and identify
the values that parent supplies. On a row with two parents, inspect
each parent separately. The **Remaining inputs** section shows the
combined result from the caller's point of view.

## Try it

1. Open `str-upper` from `core.strings`. On a writable branch, choose
   **Extend**, name the child `tutorial-arrival` and save.
2. On the child, open **Run** and supply `gate` for `string`. Check
   that the result is `GATE`. Reopen the child. The field is still free.
3. Under **Remaining inputs**, choose **Bind** beside `string`, enter
   `arrival` and confirm. Run again. You get `ARRIVAL` without entering
   any text.
4. Return to `str-upper` and check its input. Saving the child did
   nothing to the parent's declaration.
5. Find `json-ok-response` in `web.response`. Name the two parents
   and match each one to the decision it makes.

## What we glossed over

Lesson 04 shows how paths identify individual fields. Lesson 07
distinguishes a bound value from a rule that restricts future bindings.

## Next

[Lesson 04 — Slots and bindings](04-slots-and-bindings.md)
