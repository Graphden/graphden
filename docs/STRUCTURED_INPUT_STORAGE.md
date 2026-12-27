# Structured input storage and installation

Functions use versioned input descriptors and checked bindings. The editor
previews a binding before writing it. Both application profiles require
[a pinned release](STRUCTURED_INPUT_SOURCE.md#staging-an-installed-package-set).
Startup verifies the release before registering package implementations.

## Identity and history

`fn.input-type-fn-id` is nullable and versioned. Its target is a record type using
the existing `fn`, immutable `slot`, and ordered `fn-slot` identities. Descriptor
memberships use the existing membership version mechanism. A callable
with an empty input still has a descriptor.

`input-binding` and `input-binding-version` are separate additive entities. The
identity carries `org-id`; its mirrored data carries the owner `fn-id`,
`scope-path`, `target-path`, expression and field metadata. Both paths are JSONB
vectors of UUIDs, normalized to UUID values after reading. Names are presentation
labels and never identify fields or reference uses.

- `target-path` contains declared slot IDs; `[]` addresses the whole input.
- `scope-path` contains reference binding IDs and distinguishes separate uses of
  one shared definition. It never clones the target definition or its bindings.
- `expression-kind` is `value`, `ref`, `projection`, or null for metadata only.
  A value uses `value-present=true`, including an explicit null literal. Refs
  carry `ref-fn-id`; projections carry source scope and field paths.
- `required`, `terminal`, `description`, and `type-override-fn-id` retain field
  metadata independently of whether the binding occupies the field.

A value, ref or projection occupies its entire addressed subtree. Ancestor and
descendant writes conflict; sibling writes compose. Reusing one shared binding
origin deduplicates; another binding ID at the same path conflicts, even when its
value is equal. Metadata alone does not occupy a field. Terminal inherited
metadata prevents descendant overrides.

Public names are checked across inherited fields. An unrelated rename can
coexist with a local port replacing its same-name parent port when both
memberships have canonical identities, the source link matches, the type
and required flag agree and the parent port has no default or writer.
Renaming a third field to that name still fails.

Offline singular and bulk writes validate the resulting branch view under one
conservative advisory lock for all structured bindings. Merge validation occurs
inside the merge transaction and rolls back conflicting merges. Replacement and
removal through `graphden.input.storage` require the current version ID under the
same lock. Tombstones, branch resolution, merge cutoffs and branch deletion reuse
the versioning machinery. JSONB path references retain slot and binding identities
during reclamation. Legacy function cleanup conservatively retains owners and
targets referenced by v2 rows until those rows are explicitly removed.

The storage validator checks scope paths, record membership and occupancy
among resolved rows. The input checker follows each reference, accounts
for its bound fields, checks callable contracts and derives the remaining
input. An editor or MCP command goes through both layers. The checker
can reject a structurally valid row when its value has the wrong type or
its reference introduces a dependency cycle.

## Provisioning a new database directly from V2

Use a verified release directory and the independent pins issued for it.

| Output | Pin in the command report | Purpose |
| --- | --- | --- |
| `image.edn` | `:image-fingerprint` | Complete database seed including namespaces and versions |
| `receipt.edn` | `:installation-digest` | Installed public catalog without archived bindings |
| `modules/` | `:sha256` | Linked V2 package sources |

Before provisioning, verify that the three filesets belong together. Pass
the pins from the independent report and the expected packages in startup
order. For production, omit `examples` from the following command.

```sh
clojure -J-Xmx6g -M:dev:structured-release verify-release \
  /private/new-release "$LAYOUT_SHA256" "$IMAGE_FINGERPRINT" "$INSTALLATION_DIGEST" \
  core storage web app-base app registry mcp examples mathx
```

The check resolves the image’s main branch in memory, compares its rows with
the receipt, links the module files and compares the resulting graph with
the same receipt. It also checks the identities and completeness of the
type signatures for compositions and type declarations before installation.
Native implementation checks run at startup. Offline verification requires
no database credentials. Success returns
`:status :verified` and a module count. A mismatch stops the command before
any database connection. Keep the verified directory unchanged during installation.

For a **new empty PostgreSQL schema**, stop the executor and set
`GRAPHDEN_JDBC_URL`, `GRAPHDEN_DB_USER` and `GRAPHDEN_DB_PASSWORD`
in the command environment. The command has no connection defaults.
The local Compose database uses port `GD_PORT_PG` (default 5435)
on the host. Supply `IMAGE_FINGERPRINT` from the independent report.

```sh
clojure -J-Xmx6g -M:dev:structured-release provision-empty \
  /private/new-release/image.edn "$IMAGE_FINGERPRINT"
```

This checks the image before connecting, initializes the schema and
installs the image before the server creates any branches or traits.
If the initial schema creation succeeded but a later step failed, inspect
the database before retrying. The command refuses an existing schema with
tables, views or sequences.

For an already initialized empty graph, call the installer directly
before creating a main branch. Supply `approved-image-fingerprint` from
the saved report.

```clojure
(require '[clojure.java.io :as io]
         '[graphden.input.artifact-edn :as artifact]
         '[graphden.input.fresh-stock :as fresh])
(def image (artifact/read-one (io/reader "/private/new-release/image.edn" :encoding "UTF-8")))
(fresh/install! raw-storage image approved-image-fingerprint)
```

The installer locks the graph, refuses existing data, writes the preserved
identities and versions, and compares the stored image and resolved input
graph before committing. A second installation attempt fails. Start the
application with the four release settings above.

## Transferring a graph between pinned installations

Whole-graph export keeps user definitions editable. It represents the installed
packages as dependencies. Each portable package name carries its function UUID
and the digest of the complete installed graph, including private helpers.

```clojure
{:namespace "app.example" :name :example :input-format 2
 :installed {:id #uuid "00000000-0000-0000-0000-000000000001" :graph "<graph digest>"}}
```

Install matching packages on the destination before importing. Both sides
verify the resolved rows against their own installation receipt, including
the archived bindings retained for restore. The graph digest excludes the
local branch UUID. Import checks the complete set of supplied package
references before skipping those functions. A changed body, duplicate
reference or incompatible installation fails verification before writes.

## Reading the installed examples

In a development release, open `modules/external-packages/examples/resources/packages/examples/`.
The following excerpts are from the linked V2 files. Leave the pinned files
unchanged when trying the examples.

In `basics/fns.edn`, `ex-status-keyword` returns the literal keyword `:ok`
through `:bind {:value [:value :ok]}`. The length example uses
`:bind {:string [:ref :examples.basics/ex-greeting]}`. It calls the greeting
function and counts the 15 characters in its result.

In `free-args/fns.edn`, `ex-double-greet` uses the same uppercase function
twice. The list positions distinguish the two calls.

```clojure
{:bind {:parts [:list-builder
                {:tail :append-only
                 :items [[:ref :examples.free-args/_ex-greet-name-up]
                         [:value " & "]
                         [:ref :examples.free-args/_ex-greet-name-up]]}]}
 :public-names {[:parts :item-0 :name] :name
                [:parts :item-2 :name] [:project [:parts :item-0 :name]]}}
```

The first call exposes `:name`. The second reads that same input, so
`{:name "bob"}` produces `"BOB & BOB"`. Compare `ex-pair-greet`, which
exposes the two positions independently as `:first` and `:second`.
Passing `{:first "a" :second "b"}` produces `"A meets B"`.

Two nested calls can also read a single public argument through different
fields. For example, `{[:left :value] :display, [:right :key] [:project [:left :value]]}`
exposes `:display` when you call the function directly. The second field must
accept the first field’s type. Each field keeps its own ID. An enclosing
function can still bind the two nested calls independently.

## Editing function inputs

Select a function in the editor. **Remaining inputs** shows the fields
available to bind, including optional fields. Expand a record to work on
its children. Binding the whole record occupies every child. Binding one
child leaves its siblings available and prevents binding the whole record
until you remove the child binding. A dictionary is a single value.

The inspector's **Bindings** tab shows the same fields as the selected
card. Under **Bound inputs**, check the full path before choosing **Edit**.
For example, `sender.name` and `recipient.name` can use the same record
type and even reference the same function. The canvas draws a separate
connection for each visible use. Editing one leaves the other intact.

A read-only card can show the paths and types of bound fields without
showing their values. If the editor cannot check the complete input,
**Direct inputs (read-only)** lists the visible paths it can verify from
the declaration. **Bound value** means a saved literal exists. **Function
reference** means the field points to a function. Neither label grants
permission to edit or run the function.

**Declared inputs (read-only)** appears when the public field types are
known but a value check must wait for a read. Expand a function type to
inspect its arguments and result. For a field narrowed directly on a
child, the arrow beside its type can show the override and link back
to the parent declaration. Edit a binding from the card or inspector.
A wire label never edits the inherited slot.

Open the card details and select the arrow next to a computed return
type to see the rule, result and input types when available. For example,
`app.common/health-status` uses `assoc` to produce a record with `status`
and `timestamp`. The explanation omits the saved values.

On a pinned installation, start with **Extend** on an eligible native
function. The server checks its installed implementation, live input
schema, effects and your branch permissions. Edit the new child. Installed
package functions remain read-only. You can also extend an unconfigured
child that inherits the same input schema and has no bindings of its own.

Some functions infer the result type from their inputs. For example, extend
`const` and bind a string to `value` to get a text result. For `coalesce`,
configure both `value` and `default`. The editor checks whether **Run** can
accept the remaining inputs and return the result after each change.

1. Choose **Rename** on an available field to change the label callers use.
   Renaming preserves the field UUID. Inside a record, use the displayed
   field names when entering the complete value.
2. Choose **Bind** to supply a literal or a compatible function reference.
   Binding and running are separate actions.
3. Open **Structured inputs** to inspect occupied fields. Use **Edit** to
   replace a value without changing its binding ID, or **Remove** to free
   the field. A second bind at an occupied path fails, even for an equal value.
4. Reload the selected function to see its stored state. **Run** requires
   values for all remaining required fields. Optional fields can stay absent.
   An explicit null is a supplied value and must satisfy the field type.

For a record with a UUID field `id`, a keyword field `method` and a
`[:map :text :text]` field `headers`, choose **JSON** and enter the
record as an object.

```json
{
  "id": "6a028374-0382-44f7-90fd-837a5635b820",
  "method": ":get",
  "headers": {"Content-Type": "text/plain"}
}
```

The editor keeps `id` as a UUID, `method` as a keyword and `Content-Type`
as a text key. Editing a stored value and repeating a run use the field
type to reconstruct the draft. If a dictionary accepts arbitrary keys,
the same spelling can identify a keyword and a string. Keep **Tagged JSON**
to distinguish them. For example, `["map", [[["string", "name"], ["int", 1]]]]`
contains a single text key. To use a keyword instead, replace
`["string", "name"]` with `["keyword", null, "name"]`.

For `[:list :keyword]`, enter `[":get", ":api/post", ":get"]`. Run keeps
the order and repeated values. Repeat restores the same array. For a list
of records, enter an array of objects like the one above.

For a list of records with a UUID and a `:float` or `:numeric` field,
enter the fraction as a JSON number, for example
`[{"id":"6a028374-0382-44f7-90fd-837a5635b820","ratio":1.25}]`.
When reopening stored values, the editor keeps **Tagged JSON** for
single-precision floats, integral doubles and negative zero so that
editing another field preserves the original number type and sign.
Bind, Edit and Run reject JSON numbers that round from a fraction to an
integer in the browser. For example, `1e-500` would silently become zero.
Numbers inside quoted strings keep their original spelling.

When list elements need tags, Run wraps the encoded vector in an object
with a single `tagged-list` key. The server recognizes this object only
when every non-null alternative is a list. A bare array such as
`["vector", []]` always remains ordinary list data.

For a field of type `[:set :keyword]`, choose **Set (JSON array)** and
enter `[":red", ":theme/blue"]`. Bind, Edit and Run encode the array as
a set of keywords. Repeat restores the array. Use `[]` for the empty set.
The editor rejects `[":red", "red"]` because both spellings produce the
same keyword. Use **Tagged JSON** when the declared type leaves the
element type ambiguous.

A reference can expose its own fields below the bound path. **Has
configured inputs** means other bindings depend on that particular use
of the reference. Remove those nested bindings before replacing or
removing the reference. The server checks for dependent bindings across
the branch, including ones outside the selected subtree. If a change
would orphan a binding, the reference stays in place.

After a successful edit the editor refreshes its namespace tree, selected
subtree and type information. A saved edit retains the binding ID and
advances the version. If another edit wins the race between preview and
apply, refresh the function and review the current value before retrying.

For example, the following whole-graph definition creates a child of the
installed arithmetic function. Its public input name is `amount`. The
binding uses the declared name `number`. Running it returns `17`.

```clojure
{:namespace "people.records" :name :round :parent :core.arithmetic/floor
 :bind {:number [:value 17.75]}
 :configure {[:number] {:public-name "amount"}}}
```

## Editor input snapshot

The graph subtree response can include `structured-input` for the selected
function. The server resolves branch versions and source permissions in one
snapshot. The projection includes visible fields, types and requiredness.
Only eligible fields receive `bind-path` or `rename-path`. Incomplete analysis
can make editing unavailable.

For authorized edits, occupied entries include the path, binding ID and
version. The editor can prefill supported literals and reference targets.
Hidden fields and concealed types stay out of the projection. A reference
with scoped bindings cannot be replaced as a simple reference.

When the checked input is read-only, `bound-fields` contains visible paths
and types. An unavailable input may instead include `direct-inputs` with
a display label and a kind (`value` or `ref`). The editor uses these labels
only for display. The server checks direct references in a bounded read,
including both endpoints, before adding them to the viewer's graph.
The subtree response excludes these traversal rows from `bindings`.

## Finding consumers

After binding a function reference, open the target function's **Used by**
section. The caller appears under **Referenced by** with the leaf field name.
A resolver appears under **Resolver in**. A record type used as a function's
input appears under **Input type of**. Repeated reads of the same target by
the same caller at a field with the same name collapse into one entry.

The Explorer's dependency filters use the same visible calls. A hidden
implementation contributes no binding links to these results. Uninstalling
a package checks branch consumers independently, including structured
references and input types.

## Migrating shared component inputs

A component can read one argument in many places. The installer compares
the original argument readers with the resolved projection paths at each
revision before creating a shared field. When the only child already
forwards those reads, the installer can reuse its field or forward its
private value to the new public field. The child's own writer stays in
place. The installer checks the child's input signature after the change.

A projected union of shallow records can require a different record shape
in each branch. The selected branch validates its record on demand. A
value valid for a sibling branch can still fail at that read.

## Preview and apply

Authenticated clients send a JSON command to
`POST /api/structured-input/preview`, then repeat the command with the
returned `expected-state` at `POST /api/structured-input/apply`. Include
`expected-version` for edits and removals.

| Action | Command data |
| --- | --- |
| `bind` | Function ID, field path and literal or reference |
| `rename` | Function ID, field path and new name |
| `edit` | Function ID, binding ID and replacement |
| `remove` | Function ID and binding ID |

Both phases recheck branch access and the target. A stale preview or version
returns HTTP 409. Refresh before retrying. The writer locks the graph before
taking binding locks. A failed edit rolls back. Two edits on the same branch
cannot consume the same version. Separate branches can each edit an inherited
version while it remains current on that branch.

MCP uses the same commands with an explicit working branch and phase.
The stock `configure-input` route reads the command outcome to choose a
response and to populate its body. The compiler compares all three checked
uses, including the refusal path, against the same request and native writer.
The Ring handler gives each invocation a fresh cache. A second request with
the same arguments must pass the version checks again. An override of an
individual parser request would invalidate the comparison, so the handler
rejects it before writing.
The server rejects a client-supplied `offline?` flag. Generic CRUD cannot
directly write structured binding rows.

## Verification

The storage integration tests cover prefix conflicts, branch merges, versioned
edits, tombstones and concurrent writes. The fresh installation tests check
the stored fingerprint and reject an occupied target.

### Enabling interactive lessons 43 to 47

For a local server that loads packages at startup, set the following
environment variable before starting Graphden.

```sh
export GRAPHDEN_ADDON_CONFIGS=system-structured-lessons.edn
```

This optional configuration adds four packages. It pins the six structured
modules to their source digests and native implementation IDs. Sign in,
open the editor tour and select an available lesson. The catalogue checks
branch creation, template access and Run permissions for the current user.
Lesson 47 also checks access to its builder and callback.

The fragment sets both `:extra-package-names` and `:primitive-inputs`.
If another fragment sets these vectors, combine the entries in one config
because the last vector replaces earlier values. On a pinned installation
the receipt must cover the exact package list. Adding this fragment to
an existing eight-package receipt will fail startup.

To extend a pinned local installation, stop the application and back up the
database and receipt first. Use the same classpath and the versioned storage
for the installed main branch. Supply the original digest from deployment
configuration independently of the receipt file.

```clojure
(require '[graphden.packages.structured-lessons :as lessons])
(def original (artifact/read-one (io/reader "/private/graphden-stock.edn" :encoding "UTF-8")))
(def extended
  (lessons/install! main-storage original approved-digest
                    {:structured-directory (System/getenv "GRAPHDEN_STRUCTURED_DIRECTORY")
                     :structured-sha256 (System/getenv "GRAPHDEN_STRUCTURED_SHA256")}))
(save-artifact! "/private/graphden-lessons.edn" (:receipt extended))
(:digest extended)
```

Set `GRAPHDEN_STOCK_RECEIPT` to the new file and `GRAPHDEN_STOCK_DIGEST`
to the returned digest. Keep the approved stock directory and layout pin.
Enable the fragment above and start the application.
The installer adds only the lesson namespaces and definitions in one
transaction. Startup verifies the checked modules and reuses the original
routing catalog. An existing lesson namespace or function ID blocks a
second installation. To roll back, restore the pre-installation database
backup and the original deployment settings together.

### Checking the installed editor in Chromium

For a complete development release, run the following command in a fresh
JVM. Supply the three independent pins returned by `stage-fresh`. Docker,
the Node dependencies in `tools/browser-test` and Chromium are required.
Set `GD_LESSON_CHROMIUM` if you use a system Chromium executable.

```sh
clojure -J-Xmx6g -M:dev -m graphden.packages.structured-editor-smoke \
  /private/new-release "$LAYOUT_SHA256" "$IMAGE_FINGERPRINT" "$INSTALLATION_DIGEST"
```

The runner first checks that Playwright can launch Chromium before
allocating the test database. To check just the browser, run
`node tools/browser-test/fixtures/structured-installed-editor.js --preflight`.
The runner then creates a disposable PostgreSQL database, installs the image
and four lesson packages, then executes the installed examples using their
qualified function IDs. The checks cover literal and reference bindings,
shared and renamed inputs, higher-order functions and lazy branches.
The runner starts a loopback server with a random token and imports the
sample below. It runs the Chromium scenario, reads back
the stored bindings and exercises MCP preview and apply on another branch.
A successful run ends with `:status :passed`. The original release files
remain unchanged.

### Running the browser fixture against an existing disposable server

Use a disposable local installation with the lessons package and an empty
`people.records` namespace. The scenario changes bindings and writes execution
history. Import this graph into main using `POST /api/import/graph?target=main`
with content type `application/edn`.

```clojure
{:fns [{:namespace "people.records" :name :ada
        :parent :lessons.structured-input/lesson-profile
        :bind {:profile {:id [:value "1"] :name [:value "Ada"]
                         :email [:value "a@example.org"]}}}]}
```

Install Playwright in `tools/browser-test` and provide the instance token in
`GD_BROWSER_FIXTURE_TOKEN`. Set `GD_LESSON_CHROMIUM` to an existing Chromium
executable if needed. From the repository root, pass the loopback origin
and the function UUID returned by the import.

```sh
node tools/browser-test/fixtures/structured-installed-editor.js \
  http://127.0.0.1:8080 2b1cfe62-0271-5a29-9312-e1394ea7cc3c
```

The test opens the real editor, removes the three nested bindings, renames
two fields, binds the whole record and edits it twice across a reload.
The second edit uses the inspector's Bindings tab. The test checks that
focus returns to the Edit button after the inspector refreshes.
It checks binding identity, version changes, the inline result and persisted
execution history. The printed binding and execution UUIDs allow independent
storage checks. Set `GD_BROWSER_TRACE=1` for HTTP status and path logging.
