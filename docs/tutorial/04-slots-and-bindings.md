# Lesson 04 — Slots and bindings at the data level

**Goal** — Read a saved input binding and explain why editing one field
can leave another field with the same name untouched.

**Concepts introduced** — input type, slot, membership, scope, target path,
binding identity and binding version.

## Why four entities instead of one

| Entity | Job |
|---|---|
| `fn` | Represents a function or a type. A function's `input-type-fn-id` points to the record describing its input. |
| `slot` | Identifies a named field and its type. |
| `fn-slot` | Includes a slot in a declaration at a particular position. |
| `input-binding` | Identifies a setting or expression at a particular occurrence of a field on a function. |

The branch determines which version of a binding you read. Editing the
expression can change its version while keeping its identity.

## Walking through one fn

Take the direct child from lesson 01.

```edn
[{:namespace "tutorial.labels"
  :name :greeting
  :parent :core.strings/str-upper
  :bind {:string [:value "hello"]}}]
```

1. The parent supplies an input record with a text field called `string`.
2. The child uses the same input type. Its binding belongs to `greeting`.
3. The **scope path** is empty because this is the child's own input.
   The **target path** contains the field ID for `string`.
4. The visible version of the binding supplies the literal text `hello`.

Now picture two addresses in a contact record. Both might use exactly
the same address type. The paths `sender.address.city` and
`recipient.address.city` still differ at the first step. Binding one
does nothing to the other. Similarly, a scope path distinguishes two
uses of a referenced function in the same graph.

A list can also be one value at a single path. See
[Lesson 06](06-lists.md) for lists built from several expressions.

## When does a fn own its OWN slot?

A declaration introduces a field by including it in its input type.
A child that simply binds an inherited field needs no new slot for it.
To tell what the child changed, look at its bindings as well as the
declared fields.

## Renames — when the name has to change

Suppose the caller should supply `profile.display-name` for the
existing field `profile.name`. Use **Rename** on the open field and
enter `display-name` as the new last component. Read the resulting
contract before making another edit. The public path changes while
the underlying field keeps its identity. Another user of that record
can continue to expose `name`.

## Type overrides — narrowing without renaming

Where **Constraints** is available, the type selector offers compatible
types. A narrower type restricts which values the field accepts. For
example, a nonblank text constraint rules out an empty string. The
field can keep its name. See [Lesson 08](08-types.md) for refinements.

## Try it

[Open the demo with lesson 04 selected](https://app.graphden.dev/?demo=1&tutorial=04).
The guided exercise uses two children of `core.strings/str-upper`.
Extend it as `tutorial-a`, bind `alpha` to `string` and run to get `ALPHA`.
Return to the parent and extend it again as `tutorial-b`. Bind `beta`
and check for `BETA`. Edit that binding to `gamma`, run to get `GAMMA`,
then remove the binding on `tutorial-b`. Run `tutorial-a` again. Its
own binding still produces `ALPHA`.

For an exercise with nested inputs, use the template from
[Lesson 43](43-structured-input.md) if it is installed.

1. Extend `lessons.structured-input/lesson-profile` on your scratch
   branch. Give the child a fresh name.
2. Expand **Remaining inputs → profile**. Choose **Rename** beside
   `name`, enter `display-name` and confirm.
3. Bind `Ada` at `profile.display-name`. Check that `profile.id` and
   `profile.email` are still open.
4. Under **Bound inputs**, choose **Edit** beside the saved field.
   Replace `Ada` with `Bea` and save. Check the original template
   still exposes `profile.name`.

### Going further

In MCP, use `describe-fn` to read the current view. With
`configure-input`, preview an edit using the binding ID. When applying
the edit, include the preview's `expected-state` and `expected-version`.
If the preview is stale, reread the function. Compare the binding ID
and version before and after the edit.

## What we glossed over

A binding can refer to a function whose own input is partly open.
Next we'll see which fields that leaves for the caller.

## Next

[Lesson 05 — Free arguments](05-free-arguments.md)
