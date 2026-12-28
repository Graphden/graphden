# Lesson 02 — Reading a card

**Goal** — Follow an operation back to its parent, find the source of a
value and work out which inputs a caller can supply.

**Concepts introduced** — card, ancestor rows, levels, closed cards,
hover preview, descriptions and provenance.

## The card is the fn's ancestry

The top row names the selected function. Read down the card to see
where its behavior comes from. For example, the `one-plus-one` you made
in lesson 01 has a short chain.

```text
one-plus-one      supplies nums
add               sums the numbers
```

A row can have two parents. [Lesson 03](03-parents-and-inheritance.md)
shows how to read that case.

## What the canvas draws when you open a fn

Separate three questions as you read a card.

- **Which operation runs?** Follow the parent rows.
- **Where does a value come from?** A binding can hold a literal or
  refer to another function. A reference can lead to another card.
- **What can I supply?** Open **Structured inputs**. Check **Remaining
  inputs** and **Bound inputs**. Expand a record to see individual
  paths. A binding can fill one field while leaving its siblings open.

In lesson 01, `one-plus-one` has a list value saved at `nums`. The
installed `add` still has a free `nums` field. Select each function in
turn to compare them.

## Unfolding: rows are levels

Point at an ancestor row to preview its contribution. Click the row
to keep it unfolded, then click a shallower row to fold back. On a
row with two parents, inspect each parent separately. An inherited
value belongs to the ancestor that supplied it. Unfolding a row changes
what you see without changing the saved input.

## Opening a closed card

A function displayed as a reference can start folded. Open it to
inspect its own parent chain. For example, the `quiet` declaration
from lesson 01 uses `greeting` for its text. Following that reference
takes you to the uppercase operation. Following the parent of `quiet`
takes you to the lowercase operation.

You can also use **Peek** where offered to inspect a function while
keeping your place on the canvas
([Lesson 20](20-explorer-and-inspector.md)).

## Descriptions live at three levels

| Level | Question to ask |
|---|---|
| Namespace | What do these functions have in common? |
| Function | What does this operation do? |
| Input field | What should I supply here? |

Look for the information icon in the Explorer and read the selected
function's Inspector. A field description belongs with the field
declaration. For instance, this fragment of the installed `str-upper`
declaration explains both the type and the purpose of its only input.

```edn
{:input {:string {:type :text :description "String to upper-case."}}}
```

## Try it

[Open the demo with lesson 02 selected](https://app.graphden.dev/?demo=1&tutorial=02).
The following reading exercise needs no edits.

1. Find `health` in `app.routes`. Its description identifies the
   `GET /health` endpoint.
2. Find its parent `get-route`. Inspect the parent to see where the
   HTTP method comes from.
3. Look for the literal path `"/health"` and the reference to
   `app.server/_health-handler`. Which one would you follow to find
   out how the response gets built?
4. Find `_health-handler` in the Explorer. Read the parent rows and
   compare the function's description with the route's description.

## What we glossed over

- A reference can expose more inputs. See [Lesson 05](05-free-arguments.md).
- For inheritance and field identity, see [Lesson 03](03-parents-and-inheritance.md)
  and [Lesson 04](04-slots-and-bindings.md).
- For the rest of the Inspector, see [Lesson 20](20-explorer-and-inspector.md).

## Next

[Lesson 03 — Parents and inheritance](03-parents-and-inheritance.md)
