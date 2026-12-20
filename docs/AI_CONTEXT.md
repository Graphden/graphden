# Graphden authoring through MCP

Code is a graph in a database. Build a function by choosing an installed
parent and binding parts of its input. A primitive supplies an implementation.
A composition reuses an implementation and declares how to obtain its inputs.
The editor, API and MCP tools operate on the same graph.

## Make a proposal on a branch

1. Use `list-namespaces` and `search-fns` to find a parent. Check its
   namespace and name with `read-fn`. Use `describe-fn` for the computed
   contract, effects and run eligibility. A short name can be ambiguous.
2. Use `create-branch` before the first write. Pick a task-specific name
   such as `ai/labels`. Supply that branch on subsequent reads and writes.
   Keep the human's main branch untouched. Use `list-branches` to resume.
3. Pass the branch and an EDN string in `fn-defs` to `upsert-fn-defs`.
   Use your own namespace. Preserve platform definitions and existing
   user edits. Treat a conflict as a reason to reread the target.
4. Describe the new function on that branch. Check the remaining input,
   unread bindings and effects. Execute only when the intended effects are
   authorized. Run the branch tests, then inspect `diff-branch` before
   handing the proposal to the reviewer.

## Create a function

For a direct child of an installed function, send a vector of named
declarations. The parent is a qualified keyword. The namespace is a
string. Include a `:bind` map even when you leave every field open.

```clojure
[{:namespace "demo.labels"
  :name :greeting
  :parent :core.strings/str-upper
  :bind {:string [:value "hello"]}}]
```

The function inherits the input type of `str-upper`. The string is bound,
so executing `greeting` with no additional fields returns `"HELLO"`.
Use `{:bind {}}` instead if the caller should supply the string. If the
server returns multiple function IDs, identify your declaration by
namespace and name. Generated descriptors can have their own IDs.

An unchanged proposal can be retried. To change one saved value use
`configure-input`. Replaying an older declaration over a local change
can produce a conflict. An exported V2 composition may carry a full
`:input` contract and a vector of binding pairs. Keep that representation
intact when replaying it. It preserves paths through JSON storage.

## Read and bind a structured input

A function has one input type. Its remaining input describes the values
still available to a caller. Binding one leaf of a record can leave its
siblings open. A reference can introduce requirements from another
function. Read the resulting contract after each change.

| Intent | Direct-child EDN |
|---|---|
| Bind a literal string | `:string [:value "hello"]` |
| Bind a literal keyword | `:tag [:value :active]` |
| Supply an explicit null, where allowed | `:else [:value nil]` |
| Use a compatible named result | `:string [:ref :demo.labels/greeting]` |
| Leave a field open | Omit its key from `:bind` |

A literal record is one value. A nested map of expressions binds the
individual fields. Choose one writer for each occurrence. A parent record
binding and a binding beneath it overlap. For example, with the structured
input lesson installed, this proposal leaves the profile email open.

```clojure
[{:namespace "people.records"
  :name :ada
  :parent :lessons.structured-input/lesson-profile
  :bind {:profile {:id [:value "1"] :name [:value "Ada"]}}}]
```

Use the names returned by `describe-fn` on your branch. In
`structured-input`, check each field's `required-now?` flag. Missing,
explicit null, false and an empty collection have distinct meanings.
Respect inherited bindings, terminal fields and closed lists. If an
ancestor fixes the value you want to vary, start from a parent that
leaves it open.

## Preview and apply an edit

Send JSON arguments to `configure-input`. Replace the placeholder with
the actual function UUID from your branch.

```json
{
  "branch": "ai/labels",
  "phase": "preview",
  "action": "bind",
  "fn-id": "<function UUID>",
  "path": ["profile", "email"],
  "value": "ada@example.org"
}
```

| Action | What to send with the branch, phase and function ID |
|---|---|
| `bind` | Current path and either `value` or `ref-fn-id` |
| `edit` | Existing `binding-id` and the replacement value or reference |
| `remove` | Existing `binding-id` |
| `rename` | Current path and `new-name` for its last component |

Check the preview. If it succeeds and matches the intended change, repeat
the command with phase `apply` and the returned `expected-state`. For Edit
and Remove also copy `expected-version`. Check `committed`, then read the
branch again. A stale preview requires a new read and preview. Preserve
any intervening edits. Use the returned binding ID for later operations.
A display name can change while the binding identity stays the same.

## Verify the result

- Use `execute-fn` with the remaining input. For an unexpected result,
  request `trace: true` only if repeating the effects is safe. A lazy
  branch can skip an expression completely.
- Keep reusable functions named. Use a short name within a meaningful
  namespace. A leading underscore identifies a private helper.
- A graph test is a function in a namespace containing the segment
  `tests`, such as `demo.tests`. Supply all required input and use an
  assertion to check the result. A test passes if it completes without
  throwing. Run `run-tests` on the working branch and check failures.
- On hosted installations the organization and actor determine permitted
  effects. Check execution rights, allowed network access and service
  eligibility before running a graph. Never include credentials in a
  declaration, test fixture or trace shared with a reviewer.
