# Structured input storage and installation

A migrated function uses a versioned input descriptor and checked input
bindings. The editor submits a preview before changing a binding. Generic
public CRUD cannot read or write these entities. Migration runs explicitly
on a stopped installation. Starting a server does not convert live data.

An upgrade keeps the original bindings for exact restore. A fresh V2
installation starts without archived bindings. Both the development and
production profiles require a pinned release. When the receipt is missing,
startup stops before registering the package implementations.

## Identity and history

`fn.input-type-fn-id` is nullable and versioned. Its target is a record type using
the existing `fn`, immutable `slot`, and ordered `fn-slot` identities. Descriptor
memberships use the existing membership version mechanism. A missing input type
means v1 authority; it does not mean a new empty input type.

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

For an inherited namespace walk the planner can generate a nil placeholder
for an omitted lookup default. A child can forward its own default at the
same address. Storage and execution both verify the generated IDs, scope
and field paths before dropping the placeholder from the effective view.
An authored nil still conflicts with a second writer.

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

## Artifact workflow

Use a stopped, isolated PostgreSQL copy. Initialize it through the ordinary schema
migration mechanism first; the stable schema UUIDs support both fresh creation
and additive upgrade. Keep its raw storage handle rather than a versioning or
tenancy wrapper. This API performs the conversion without starting the executor:

```clojure
(require '[clojure.java.io :as io]
         '[graphden.input.artifact-edn :as artifact]
         '[graphden.input.offline :as offline])

(defn save-artifact! [path data]
  (with-open [out (io/writer path :encoding "UTF-8")]
    (artifact/write-one! out data)))

;; raw-storage is the initialized storage of the isolated copy.
(def rehearsal (offline/artifact (offline/snapshot raw-storage)))
(get-in rehearsal [:plan :exceptions])
(save-artifact! "/private/rehearsal.edn" rehearsal)

(def checked (artifact/read-one (io/reader "/private/rehearsal.edn" :encoding "UTF-8")))
(offline/apply! raw-storage checked)   ; {:status :applied}
(offline/apply! raw-storage checked)   ; {:status :already-applied}
(offline/restore! raw-storage checked) ; {:status :restored}
```

Artifacts contain literal graph data and raw history; store them as private
database backups. No repository fixture should contain an operator's snapshot.
The writer streams rows directly to the file. The reader closes its input,
accepts exactly one form, rejects unknown tags and reader
evaluation, and preserves nanosecond timestamps with explicit tags.

The plan contains `:changes`, `:additions`, and `:mapping`, with source and target
fingerprints. It preserves raw branches, merge rows, tombstones, change stamps and
binding version IDs. Descriptor and membership IDs are deterministic; inherited
memberships retain their source versions. Binding identities stay shared.
`migration/binding-origin` accepts `[owner-fn-id use-path]` and a field path so
source adapters can reuse the same origins without global name lookup.
For a scalar rename with matching primitive slot types, the plan verifies the
original parent membership, the alias field, and the legacy binding. When
their branch histories have matching timestamps and change stamps, it writes
a projection at each original binding version and preserves every version
ID. The ordinary writer can also create the alias and binding at different
instants in one root-branch transaction. The migration requires matching change
ID, revision and authorship. Later membership-only position edits on that root
or a direct fork retain their own version rows, timestamps and revisions. The
binding retains its original version. This case refuses tombstones, changes to
binding policy, ambiguous ordering and merge cutoffs involving a touched branch.
A binding that also supplies a value or reference requires further evidence.

For unrevisioned scalar renames, the alias can predate its binding. The
planner accepts this order when the owner, membership and binding each have
one live version on the same root branch, with matching authorship, no
change stamps and no merges. The owner must precede the membership, and
the membership must precede the binding. This proves that the alias exists
whenever the projection is visible. The migration keeps each timestamp and
leaves missing revision numbers unset.

The editor can copy a required primitive field onto a child of a native
function. The planner checks that the original and renamed fields have
the same type and requiredness, and that the child owns the expected
slot and membership IDs. An unversioned rename keeps the original
binding ID without adding versions. On a root or a direct fork, an
empty binding can also predate its new name. In that case the planner
requires one live event each for the child, binding and membership, in
that order, on the same branch with the same author and no change stamps
or merges. It preserves the empty binding version and adds a projection
at the membership timestamp. A caller sees the original name until then.

For a scoped literal or reference without a revision, the original
reader trace must resolve to the same fields for every inheriting function.
The planner checks that every edge and dependency has one live root
version, that its stored expression agrees with that version and that
the edge and its owner existed by the writer's timestamp. A competing
writer on the same field prevents this conversion.

For a root append without revision stamps, the planner reconstructs the
empty layout at binding creation and each successive prefix at the time
its operands appeared. Each batch adds memberships and updates the signature
and tail position. Later content edits keep their original IDs and stamps.
Out-of-order positions, timestamp ties within an item's history, mixed
authorship at creation and missing versions block this conversion. The planner
reports each unresolved chain separately so one failure does not hide
other results. Any unresolved chain still blocks the entire installation.

Apply regenerates the plan, verifies its source and target checksums, and compares
the current raw graph snapshot under the ordinary semantic writer lock. Every
branch's resulting structural view is checked before commit. Any failure rolls
back the transaction. Exact target retries are no-ops. Restore requires the exact
target fingerprint and refuses to erase later edits; it restores the captured
v1 rows and removes only the added rows. Additive SQL columns and tables remain.
Snapshot capture itself assumes the database copy is stopped; apply detects a
different snapshot rather than treating it as approval to continue.

### Reusing verified package input routes

An older installation with unmerged branches can reuse input routes from
an approved conversion of the same package set. Verify the release first.
Keep the original package snapshot, its converted image and both approved
fingerprints together for planning, application and recovery. Obtain the
source fingerprint from the approved capture and the image fingerprint
from its verified release. Never take either pin from the local database or
from the migration artifact being checked.

```clojure
(require '[graphden.input.offline-package-frames :as frames])

(defn with-package-reference [f]
  (frames/with-reference (:source package-capture) image
                         {:source-fingerprint approved-source-pin
                          :image-fingerprint approved-image-pin}
                         f))

(def candidate
  (with-package-reference
    #(offline/artifact local-snapshot {:package-names local-package-names})))
```

Wrap each later call to `offline/apply!` or `offline/restore!` in the same
`with-package-reference` function. Both operations regenerate the plan.
The fingerprints in the plan record which pair was used. They grant no
authority to select files or load a package.

The planner compares namespace paths, original definitions and their stored
fields, bindings and list items. It can add input memberships, projections
and public names for matching definitions. It can connect an empty native
port to an existing public alias when the membership already existed at the
writer's original event. When the inherited name remains public, a typed
alias can instead read from that inherited field if both memberships
are present at that event and the destination is free. A writer can move
to a unique same-name native
field already present at that event, or to a generated lexical field with
a projection back to its physical address. The planner moves the address
mapping with the writer and keeps the local ID, payload and version stamp.
Nested reads introduced with new parameters must follow writers born in
the same change. A generated input with a stable history may gain precise
type information if all prior receipt entries remain in order. Only a
published field revision that explicitly allows omission can give a
previously required copied field a nil default. A nullable forwarded
alias may also use the verified package's separate optional field.
The planner derives that field from the local definition, keeps the
original field and requires the original membership to match its copy.
An implicit input can inherit the same nil default when the reader and
the declaration belong to one numbered change and both field types
carry the same published revision. For inherited aliases, the planner
checks the parent projection and the child's membership. A nested reader
can use a lexical field when it still targets the same physical port.
When the readers target different fields, the planner traces every use in
the original graph and expands list items into their constructor paths.
The resulting addresses must match the entire set of proposed readers.
An ambiguous list history blocks that reconstruction.

If a parent forwards a caller’s reference through intermediate inputs,
the planner follows the projections to the final calls. When dependencies
have changed, it compares the complete set of original reader addresses
with those calls at every root timestamp from the writer’s creation.
Each reference along the projected paths must have a single root version
already present at creation. A temporary change to any reader, a callback,
or a reader on another branch prevents this proof. For example, if two
calls read the same value today but only one read it at creation, the
planner leaves the reference unresolved.

For a reference with one receiver, the planner can check the original
reads at each root timestamp. This includes changes that were later
reverted. Before a list operand selects the receiver there must be no
reads of that reference. From the first use onward, the reader must
resolve to the same field on the same path. The planner also checks the
compiled destination and the ordered public inputs. When the operand
appeared after the original handler, a move to its scope keeps the original
version and adds a version at the operand event. An incomplete trace at
any intermediate timestamp prevents this repair.

A native function without bindings may recover a missing field revision
when the approved receipt matches the physical field and its type, and
the generated input has a single root version. The compiler checks the
result against the trusted implementation. Callers still need their own
checks. A successful native repair can expose a separate error in the
caller without reducing the number of exceptions.

Two conversions may generate different IDs for the same projection.
The planner compares them under the local ID only when each side has
one matching route, neither ID appears in authored history or a scope
path, and a single local event confirms the route. The stored ID stays
unchanged.

An installed delegate can pass a host callback through an opaque input.
The planner retains the local invocation and its argument reader. It
requires a matching published field revision, the original membership
and a closed callback type already present when the writer was created.
The generated input records its new domain at that writer's timestamp.
Earlier versions and the physical field keep their original types.

On the JVM, the invocation checks that the supplied value is a function,
validates the argument before calling it and checks the result before
returning it. Only this guarded read supplies the inferred result type.
The cache key for the opaque function stays local to the supplying cell.

For a stored query lookup, the planner derives the nullable request type,
the optional field and the projection from the local call. All three
must match the approved package. The first verified call establishes the
shared type. A child receives the inherited field once both the child and
the parent reader exist. If the child wrote to the original address
earlier, that version keeps its address. A new version records the move
at the parent change with the same writer ID and reference.
A wrapper can also supply the optional request directly to a checked
query call. Each forwarding step must match the installed call and
the approved package. The reader starts when both endpoints exist.

A function can lose a public name even when every binding already has a
valid destination. The planner also checks these functions when the list
of unresolved bindings is empty. It first selects the changes required by
independently verified callers. It can then restore a name if the function
and its dependencies need no further changes and the compiled public inputs
match the original names in order.
When the compiler groups an inherited field under a reference, the
planner follows whole-field projections back to the original input.
Every visible name must correspond to one original field. Ambiguous
paths, duplicate uses and occupied destinations block recovery. The
planner recompiles the resulting frame before accepting its names.

When a local reference changed targets, the planner compares every
original binding or list item version with its migrated version. The
identity, timestamp, author, revision, change ID and referenced function
must match for each event. Only the reference target and event metadata
may vary across versions. Public names and projected reads through a
list item start no earlier than the last change of target. Earlier
references remain untouched. Closing a list can preserve the first
reference date when both versions use the same constructor and every
operand already existed before the seal.

A standalone list with one referenced item can have no stored versions
at all. The planner checks that both functions are unversioned, that
the list has no callers and that the item and list retain their public
inputs. If a parent transforms an argument shared with the item, the
item receives the caller’s original value. For example, a button inside
a card can share the supplied attributes without inheriting the default
CSS class added by the card. The conversion creates no history for
these rows.

When a reference exposes the same name as an unused outer alias, the
planner checks for earlier writes and dependent aliases. It retains the
original field and membership. A tombstone ends the generated membership
at the reference event. Inherited copies are checked separately.

When all remaining controls come from a single record parent, the
inspector keeps that record's field order. Binding a field removes its
control without reordering the others by the order of internal reads.
For example, the remaining inputs of `resolve-fn-rows` are `identities`
followed by `branch-chain`. Bind and Rename use those same names.

The inspector can expose inputs from different operands of one generated
list. When every visible field can be traced through that list, the
inspector uses the first read of each field in operand order. This keeps
the path before the method and handler in a route. Public bind and rename
paths still use the field names.

A literal can move from a caller to a single nested reader when every
reference on that path was present at the original write. Repeated
imports of an identical map can store string keys as keywords. The
planner compares the two key sets only for matching the route. It
requires a one-to-one match, checks every projected version against
the original, and preserves the local keys and values in every version.

For callback captures, the comparison includes the original Run form's
free arguments. Each captured input must feed its original field through
the same callback and retain its required or optional status. The planner
checks the order of ordinary inputs and the order of captures separately.
This rule excludes functions with positional parameters.

A nested callback can read a field declared directly on its handler.
Storage checks that the handler declares the same field ID and that its
packed selector names the generated reader exactly once. It reconstructs
the selector operands before accepting the projection. A matching display
name alone cannot establish that connection.

The MCP dispatcher keeps its direct inputs when mounted as a POST handler.
The mount supplies the branch row, including an explicit nil when absent.
A direct caller supplies that input explicitly. The optional lookup default
remains available to direct callers.

The planner takes timestamps and authors from local events. It checks the
resulting contracts through all references, parents and resolvers, then
compiles the affected roots and checks their public inputs. A changed input
contract or an unresolved exception keeps
the affected root out of the verified set. Any remaining exception blocks
application of the entire migration.

## Restarting an installed stock graph

For a successful migration of the public main branch, prepare the installation
receipt from the checked artifact and the installer’s independently approved
source fingerprint, ordered package names, branch UUID and set of stock owner
UUIDs (including generated declarations). Use the same package names when
building the artifact. Keep the receipt private.

For the stock package set, start `bb scripts/structured_input_original.clj repl`
from the repository root for artifact generation, installation and rollback.
Each operation reconstructs the plan from the [pinned original packages](STRUCTURED_INPUT_SOURCE.md#staging-an-installed-package-set).
Run release verification and provisioning in a separate JVM.

```clojure
(require '[graphden.input.stock-catalog :as stock])
(def receipt (stock/installation-receipt checked admission))
(save-artifact! "/private/graphden-stock.edn" receipt)
(stock/installation-digest receipt)
```

For a clean, single-branch package installation, the installer may approve
all source function UUIDs and the declarations generated from that exact
snapshot in one pass. Use this only when every function in the approved
source belongs to the installation. Keep the approved UUIDs and fingerprint
independent of the database being checked.

```clojure
(def admission {:source-fingerprint approved-fingerprint
                :package-names ordered-package-names
                :branch-id approved-main-branch
                :owner-ids approved-source-ids
                :include-generated-owners? true})
```

This mode rejects missing or extra source owners, private functions, multiple
branches and ID collisions. For a database that also contains user functions,
omit the flag and provide the exact approved target package UUIDs, including
generated declarations.

For a fresh approved source snapshot, use
`(stock/prepare-installation source admission)` to compute the artifact and
receipt without writing. To apply the migration in the same pass, keep the
source snapshot and backup, then run the following against stopped storage.

```clojure
(def installation (offline/install-stock! raw-storage source admission))
(select-keys installation [:status :digest])
(save-artifact! "/private/graphden-stock.edn" (:receipt installation))
```

Save `:artifact` privately for recovery. The installer builds its own plan,
checks the database fingerprint under the writer lock and validates the
result before committing. Repeating the call with the original snapshot
and admission returns `:already-applied` if the database still matches the
target. When supplied an existing artifact, `offline/apply!` and
`stock/installation-receipt` each independently regenerate and compare the plan.

Set `GRAPHDEN_STOCK_RECEIPT` to that local file path and pin the returned
digest independently in `GRAPHDEN_STOCK_DIGEST`. Stage the matching modules
using the [source staging command](STRUCTURED_INPUT_SOURCE.md#staging-an-installed-package-set).
Set `GRAPHDEN_STRUCTURED_DIRECTORY` and `GRAPHDEN_STRUCTURED_SHA256` to
the resulting module directory and its independent pin. Both dev and prod check
the digest, resolved package order and active branch before registering runtime
implementations. The installed graph supplies the function rows, so startup
skips both package publication steps. The dev package list includes
`examples` and needs its own matching installation. A partial configuration
fails before loading package implementations. An extra base function override
also fails startup. Both application profiles require all four settings.
Unset pins stop package initialization before any legacy package source runs.

On a pinned installation, the startup message `Compiled registry built: 0 fns`
is expected. The count covers the slot compiler. Main and its branches refresh
the graph, type aliases and dependency indexes without compiling archived
slots. The executor prepares each requested root from an authorized snapshot.
Its ordered list of public field names is empty for a fully bound function.
A missing list fails with `:execution-error/missing-input-surface`. Check the
prepared root and its current input descriptor before retrying.

## Provisioning a new database directly from V2

Use this path only for a new database with an initialized schema and no graph
rows, including branches or seeded primitives. Upgrade any existing database
with the history-preserving workflow above. The release builder needs the
original package snapshot. The new database receives only V2 bindings.

For a new development installation, capture the complete package set in a
disposable PostgreSQL container. Run the [offline helper](STRUCTURED_INPUT_SOURCE.md#staging-an-installed-package-set)
from the repository root with Docker available. The destination directory must be new.

```sh
bb scripts/structured_input_original.clj capture \
  /private/capture core storage web app-base app registry mcp examples mathx
```

To exercise the writer and rollback on a disposable database, run the
same package set in rehearsal mode. Use a new directory under a private
parent. The command creates its own PostgreSQL container and never accepts
a connection to an existing installation.

```sh
bb scripts/structured_input_original.clj capture \
  --rehearse /private/rehearsal core storage web app-base app registry mcp examples mathx
```

The rehearsal installs the captured rows, checks the target digest and
history IDs against the plan, then reads `rollback.edn.gz` from disk and
restores the original rows. Expect `:status :restored` with both fingerprints
and history counts. Allow time for two plans because restore independently
validates the artifact. The backup belongs only to the disposable database.
An existing installation still needs a rehearsal on its own stopped copy.

For the default production manifest, omit `examples` from the package
list and omit `--external-package graphden examples` from staging. Keep
`mathx` last in both profiles. Match the native implementation checkout
to the version bundled in the server.

Disposable captures derive namespace UUIDs from full package paths. This
keeps the same method and middleware graph sealed identically when a
development installation adds examples. Branch IDs, history and release
digests still belong to each installation. Always verify its own pins.
Existing databases keep their original namespace IDs.

The capture uses `:package-capture? true` so string keys in package literals
survive the database round trip. Keep the compressed snapshot intact.
Restoring its rows through the ordinary legacy binding codec can turn string
keys into keywords, changing the source fingerprint. Use this capture only
for a clean package installation. Existing databases require their own raw
snapshots with all user history.

Review `/private/capture/proposal.edn` against the approved package list,
branch, owner IDs and independently verified source fingerprint. Only after
approval, save the reviewed admission as `admission.edn`. Keep the approved
source backup separately. Use the same package pin for the release build.

```sh
bb scripts/structured_input_original.clj stage-fresh \
  /private/capture/snapshot.edn.gz admission.edn /private/new-release
```

The command prepares the database image, checks the modules against the
same receipt and publishes the three outputs together in a new directory.
Store the returned pins independently of that directory.

| Output | Pin in the command report | Purpose |
| --- | --- | --- |
| `image.edn` | `:image-fingerprint` | Complete database seed including namespaces and versions |
| `receipt.edn` | `:installation-digest` | Installed public catalog without archived bindings |
| `modules/` | `:sha256` | Linked V2 package sources |

Before provisioning, verify that the three filesets belong together. Pass
the pins from the independent report and the expected packages in startup
order. For production, omit `examples` from the following command.

```sh
clojure -J-Xmx6g -M:dev:input-source-migration verify-release \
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
clojure -J-Xmx6g -M:dev:input-source-migration provision-empty \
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
(require '[graphden.input.fresh-stock :as fresh])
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

## Explicitly unsupported conversions

Any exception blocks the entire artifact. The inventory remains readable and
deterministic so a subsequent semantic adapter can resolve it. Current reports
cover list append/closed/item state requiring builders, unproved rename projections,
cross-reference inputs, multiple membership origins for one slot, historical
membership moves, historical executable/type role changes, binding trait policy,
owner mismatch, inconsistent legacy expressions, and already structured data. Invalid branch structure also fails
the transactional validation; it is never silently discarded.

Parent sets are unversioned in the v1 storage model. The conversion preserves that
model's raw identity and version information, including historical membership
tombstones; it does not invent historical parent sets that v1 never stored.

`migration/legacy-binding` is a read projection for representable top-level v2
rows only. Nested paths and projection expressions fail explicitly.
For interactive editing use the versioned commands below.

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

`graphden.input.storage-test` uses PostgreSQL and the ordinary schema/versioning
decorators. It covers fresh and repeated upgrade, inherited and concurrent prefix
conflicts, atomic merges, tombstones and branch-only identity cleanup, shared use
scopes, current-version edits, history-preserving artifact apply/restore, and
stale snapshot rejection. Pure tests cover schema mirrors, offline admission,
origin stability, safe EDN, unsupported reports and fingerprint fidelity. The
developer tour links directly to these implementation boundaries.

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
backup and the original deployment settings together. The original migration
artifact's exact target fingerprint no longer matches after the addition.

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
