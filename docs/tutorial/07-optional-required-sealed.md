# Lesson 07 — Optional, required and sealed

**Goal** — Decide what you may leave out of a run, what a binding
already supplies and what a descendant can change.

**Concepts introduced** — omission, default, explicit null, required
input, saved value and seal.

## Three decisions that live beside a value

| Question | Where to look |
|---|---|
| Can I leave this field out of a run? | The remaining input and its `required-now?` flag |
| Does the function already supply it? | **Bound inputs** and the source of the binding |
| May a descendant configure it? | Inherited values and constraints, including seals |

## Optional

An optional field can be omitted. When a default is declared, omission
lets that default apply. If the field's type also accepts null, you
have another choice. You can explicitly pass null. An empty string,
`false` and an empty list are values in their own right.

For example, the optional label in [Lesson 45](45-optional-input-default.md)
accepts both text and null. Omitting it produces `text: automatic`.
Supplying null produces `explicit nil`. Typing the four letters
`null` in a text box supplies text.

## Required — a one-way ratchet

An optional field can become required in a more specific declaration.
A descendant cannot relax an inherited requirement. When you have
permission to configure an open input, look for **Require this input**
in **Constraints**.

A field can be required by the operation and already satisfied by a
binding. **Run** asks for the values still missing. A nested field can
also become required once you start filling an optional record. Check
the remaining input again after binding part of a record.

## Final values

A saved binding at `profile.name` supplies the name on each run.
The caller can still supply the open siblings `profile.id` and
`profile.email`. A binding for the whole `profile` would overlap the
one for `profile.name`. Remove the leaf binding first if you want to
switch to a single record value.

Use **Edit** or **Remove** on a binding you own. If an ancestor
supplies a fixed value, start from an ancestor that leaves the field
open to make a different variation.

## Sealed — final before the value

A seal limits what descendants may bind. You can seal an open field
so that a caller still supplies it at Run. For example, a template
might require a fresh customer name for each invocation. The seal
itself supplies no name.

## Reading the badge

Use the card's field indicators as a starting point. Open **Structured
inputs** to check the path and its current status. Where offered,
**Constraints** shows local choices including **Require this input**,
**Seal against descendants** and a type constraint. Check inherited
rules on the parent too.

## Try it

[Open the demo with lesson 07 selected](https://app.graphden.dev/?demo=1&tutorial=07).
Extend `core.strings/subs` as `tutorial-cut`. Bind `graphden` to
`string` and `5` to `start`. Leave `end` empty at Run and check for
`den`. Under **Structured inputs**, open **Constraints** beside `end`,
check **Require this input** and save. Run with `7` as the end index
to get `de`. The end index is exclusive. Reopen the constraints,
keep the requirement, check **Seal against descendants** and save.
The caller still supplies the end index.

If your editor offers the structured lessons, try these two exercises
on separate scratch branches.

1. Extend `optionalinput.structured/optional-label` and open **Run**.
   Leave **Supply label** unchecked and run. Check for `text: automatic`.
2. Check **Supply label**, then **Use null**. Run again and check for
   `explicit nil`. The field stays open after both runs.
3. Under **Remaining inputs**, bind `label` using **Use null**.
   Run without providing a label. The saved null now supplies it.
4. Under **Bound inputs**, remove that binding. Omit the label at
   Run to recover the default.
5. On a fresh child of `lessons.structured-input/lesson-profile`,
   expand **profile**. Choose **Constraints** beside **name**, check
   **Seal against descendants** and save. Reopen the constraints to
   inspect the setting. Clear the check box and save to undo the seal.

## What we glossed over

Lesson 08 covers the type restrictions on a value. Lesson 15 explains
the Run form. Lesson 43 shows how to combine a saved field with values
you supply once.

## Next

[Lesson 08 — Types](08-types.md)
