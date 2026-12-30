# Lesson 08 — Types: atomic, refinement, record, union, variant, list

**Goal** — Read an input type, identify its allowed values and find the
field to fix when a binding fails validation.

**Concepts introduced** — primitive type, refinement, record, list, union,
variant, callable, type alias and secret marker.

## Types are fn-rows

The graph stores types in the same `fn` table as executable functions.
A type row describes values. It has no executable implementation.
The `input-type-fn-id` of a structured function points to a record.
Each field has a slot whose `type-fn-id` identifies that field's type.

The EDN below shows package declarations and fragments of their input
contracts. In the editor, use the field controls to enter values. A
type such as `:text` belongs in the declaration, while a value such as
`Ada` belongs in the form.

## Primitive types

Start with `:text`, `:int`, `:numeric`, `:bool`, `:keyword`, `:uuid` and
`:null`. They distinguish values that might look similar in a form.
For example, the number `42` and the text `"42"` have different types.

Here is the input from `core.strings/str-upper`.

```edn
{:input {:string {:type :text :description "String to upper-case."}}}
```

## Refinements — "an X where P holds"

A refinement starts with a base type and adds a predicate. The installed
`port` refinement accepts integers from 1 to 65535 inclusive.

```edn
{:name :port
 :refine {:base :int
          :constraint [:and [:>= 1] [:<= 65535]]}}
```

The graph records the base with `base-fn-id` and the predicate with
`constraint`. A value such as `70000` passes the integer check and
fails the range check. The same idea distinguishes nonblank text from
arbitrary text.

## Records — `{key type}` maps

```edn
{:name :user
 :type {:id :uuid
        :name :text
        :address {:street :text :city :text}}}
```

A record declares a field for each key. The type of `address` is
another record. If a function takes a `user` field of this type, the
path `user.address.city` leads to a text field. Saving a city alone
can leave the street open.

## Lists — `[:list T]`

A list has one element type. For example, `[:list :int]` accepts
`[1 2 3]`. A single text item in `[1 "2" 3]` violates that contract.
A package may also give a list type a name.

```edn
{:name :int-list :list :int}
```

The list's `element-fn-id` points to the type of its items. The
`nums` field of `add` accepts `[:list :numeric]`.

## Unions — "one of these"

```edn
{:name :nullable-text :union [:null :text]}
```

Either null or text is valid. Whether you can omit the field is a
separate question about requiredness and defaults. A required field
of this type can accept an explicit null and still reject omission.

## Variants — tagged unions

```edn
{:name :result :variant [:ok :int :err :text]}
```

The tag selects the payload type. `{:tag :ok :value 42}` and
`{:tag :err :value "failed"}` both fit. An `:ok` result carrying text
violates the declared payload type.

## Fn-types — `[:fn args ret]`

A field can ask for a callable. In `[:fn {:item a} b]`, the caller
provides an item of type `a` and receives a result of type `b`.
The letters are type variables. [Lesson 09](09-higher-order-functions.md)
shows how they work in a mapping operation.

The longer form `[:fn args ret effects execution]` also describes effects
and supported execution backends. Omitting these parts leaves those
questions open. See [where a callable runs](09-higher-order-functions.md#where-a-callable-runs).

## `[:secret T]` — the security marker

A field of type `[:secret :text]` carries protected text. An operation
that needs ordinary text cannot silently consume that protected result.
Use the editor's secret facilities for credentials. Keep secrets out of
literal bindings, source examples and shared traces. Lesson 16 covers
secret flow in detail.

## Inline vs named

Compare two ways to specify rows in package source.

```edn
{:input {:rows {:type [:list {:id :uuid :name :text}]}}}
```

You can name the record in the module and refer to it in the input.

```edn
{:name :row :type {:id :uuid :name :text}}
```

```edn
{:input {:rows {:type [:list :row]}}}
```

A short inline shape keeps a one-off declaration easy to read. A name
helps when several functions agree on the same record.

## Try it

[Open the demo with lesson 08 selected](https://app.graphden.dev/?demo=1&tutorial=08).
The guided exercise starts with `core.strings/str-len`. Inspect its text
input and non-negative integer result. Extend it as `tutorial-typed`.
Open **Constraints** beside `string`, inspect the choices and cancel.
Clear the Explorer filter. In the `tutorial` namespace, choose
**+ → New type… → Record**. Create `tutorial-point` with fields
`x` and `y`, both of type `int`. Check the fields on the new card.

For another exercise on a writable branch, compare three different field types.

1. Find `str-upper` under `core.strings` and inspect `string`. Predict
   what a Run form should ask for.
2. Open `add` under `core.arithmetic`. Compare the type of `nums` with
   the type of a single number in it.
3. If the structured lesson templates are installed, extend
   `lessons.structured-input/lesson-profile`. Expand **Remaining inputs**
   and then **profile**. Find the type of `profile.name`.
4. Open **Constraints** beside `name`. Inspect the **Input type
   constraint** choices. If a compatible nonblank text type is
   offered, select it and save. Reopen the constraints to check the
   local rule. Use **Use declared type** to remove a local override.

If an edit fails, read the reported field path and the expected type.
A rejected preview leaves the saved value unchanged. For the Inspector
and diagnostics see [Lesson 20](20-explorer-and-inspector.md) and
[Lesson 19](19-errors-and-diagnostics.md).

## What we glossed over

A subtype can be used where its broader type is expected. For
example, a list of positive integers is a list of integers. See
[docs/TYPES.md](../TYPES.md) for subtyping and type variables.

## Next

[Lesson 09 — Higher-order functions](09-higher-order-functions.md)
