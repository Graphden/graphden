# Structured input runtime

The JVM compiler uses the record views in `graphden.input.runtime` for
checked named invocations. `graphden.input.compile/compile-boot-stored`
prepares installed functions from an authorized snapshot and trusted native
signatures. The fixture compiler below exercises record views independently.
Run these tests on the JVM because Babashka cannot create the
`APersistentMap` and `AMapEntry` proxy subclasses used here.

## Installed calls and branches

For an installed application, the executor refreshes graph rows, type aliases
and dependency indexes without building slot closures. A prepared root
publishes an ordered vector of public field names. Name validation, direct
calls and higher-order calls use that same vector. A fully bound root
publishes `[]`. Missing metadata on a prepared root raises
`:execution-error/missing-input-surface` before an old closure can run.

On a fork, the editor compares installed rows against the inherited package
catalog. It reads personal inputs and checks permissions on the selected
branch. A change to a field descriptor on one branch can invalidate that
branch’s configuration while the original configuration remains valid on
main. Server calls from the browser also check the current target, authorized
snapshot and permitted effects before execution.

## Cells and record lookup

`field-cell` wraps an explicit resolver with the existing executor
`runtime/thunk`. Each cell computes at most once, including concurrent reads
and failures. Allocate cells inside each invocation. Reuse the same cell for
projections of one producer; do not share cells across independent calls,
branches or compiled global constants.

`value-cell` wraps an opaque value. It never interprets a map, keyword,
callable, delay or other `IDeref` as an expression. `record-view` takes a map
from field names to explicit cells. A nested record is an explicitly supplied
record-view value, not a recursive reinterpretation of a dictionary.
Field names, including newly associated fields, must be keywords, matching
declared record descriptors. Other dictionary key domains stay ordinary opaque
maps. This prevents a custom value key from running code when a cache token
is hashed; invalid field names are rejected before hashing them.

```clojure
(let [user (record-view {:name (field-cell load-name)
                         :email (field-cell load-email)})]
  (get user :name)) ; load-email is not called
```

The view extends Clojure's `APersistentMap`. Its map entries extend `AMapEntry`
with deferred value access. Entries must remain lazy too: otherwise `keys`
would compute values merely by creating ordinary `[key value]` pairs.

| Operation | Value consumption |
| --- | --- |
| `get`, keyword lookup, `get-in`, destructuring | Only requested fields |
| `contains?`, `count`, `keys`, entry `key` | No field values |
| `assoc`, `dissoc`, `with-meta`, `empty` | Preserve untouched cells without reading them |
| Entry `val`/`nth 1`, `vals`, `reduce-kv` | Requested entry values; reduced traversal stops |
| Equality, map hashing, `into {}`, printing, serialization | Ordinary map value consumption |

Persistent modifications create another view; the original remains unchanged.
The inherited Java Map surface is immutable. Nil, false and missing keys retain
ordinary map distinctions. A base implementation sees values on lookup,
including ordinary callable values, rather than compiler-created delays.

## Cache identity is separate from value equality

`cache-token` returns the view's field-name → cell-identity map. Hashing or
comparing it does not run cells. Views using the same cells have the same
token; metadata is irrelevant. Replacing/removing a field changes only that
part of the token. Independent equal computations intentionally have distinct
tokens, preserving their origins rather than deduplicating by shape.

This token is a foundation seam, **not** a replacement for the current
compiler's cache key. Ordinary value-equal arguments must keep their existing
sharing. `compile-eager/fa-key-for-cache` currently projects free arguments,
then `call-with-cache` hashes that map. A lazy record value cannot simply be
inserted there: ordinary map hashing would read its fields. Compiler wiring
must use raw occurrence cells/tokens before exposing lookup views to impls,
and prove sharing for repeated refs, captures and projections. Arbitrary
containers holding a view must not bypass that separation.

## Consumption boundaries

`materialize-record` explicitly converts record views to ordinary maps,
recursing only into other explicit record views. Literal dictionaries,
sequences, functions and caller-provided delays remain opaque. It is not a
general JSON coercion or an untrusted-data size limiter. Streaming serializers
may read the map directly and keep their existing byte/depth budgets.

`diagnostic-summary` returns only kind and field count. Diagnostics must use
this instead of printing or serializing a deferred record. In particular,
`compile-eager/render-captured-value` admits bounded eager data and fully
realized Clojure sequences before calling the streaming JSON size counter.
Capture checks each known sequence segment before reading it. Deferred values
receive the existing truncated-value marker without being realized.

Escaping results also need an explicit policy: consume server/JSON output
while its execution/snapshot context is valid. Do not capture every dynamic
binding with a blanket `bound-fn`: long-lived HOF handlers must enter fresh
request scopes, following the existing request-call-cache and capture rules.
The record foundation neither captures dynamic request identity nor selects
reference dispatch. The fixture compiler consumes checked dispatch below.

## Checked-plan fixture compiler

`graphden.input.compile/compile-checked` returns the existing executor closure
ABI `(fn [address-values ctx])`. Its options contain a frozen analysis context
and an explicit resolved base implementation table:

```clojure
{:context frozen-context
 :implementations {target-id {:base-fn-id base-id
                              :impl resolved-base-function
                              :root-entry frozen-rich-signature
                              :argument-paths {:base-argument [field-id]}}}}
```

Input analysis does not resolve a composed function's base implementation.
The caller supplies that mapping; public field renames do not change the base
ABI. The frozen root entry's argument names must match the ABI paths.
`:compile-time-value?` and nonempty `:lazy-seq-args` require separate lowering
and are explicitly rejected. `compile-named` marks its closure as accepting the
original named input. The ordinary `compile-runtime/execute` entry point
passes that map to the checked surface router. Authorization, effect and cancellation guards still apply.
Dependencies that use the shared cache enter `call-with-cache` through
`compile-eager/invoke-compiled`, preserving tracing, always-fresh policy and
target-ID-based effect eviction. For a callback whose checked plan delegates
memoization to its own field cells, a fresh dependency call goes directly
through `compile-eager/traced-call`. It skips building the unused cache key.
Constant reads shared across invocations still use the shared cache.
As with the existing executor, the compiled registry and active rich-type
registry must refer to the same snapshot. Tests bind an isolated rich-type
registry for trace policy; compilation never publishes it globally. Missing
registry entries retain the existing fail-closed hidden trace behavior.

`input.ir/lower-checked` requires checked recursive coverage and the same
snapshot ID. It lowers literals, identity refs, evaluated refs, callable
producers, structural records, exact-address projections and derived input
routes. Free leaf addresses remain invocation parameters. Whole record inputs,
projection into an opaque producer's descendant, sequence builders and container
obligations require separate lowering. Supported primitive `:value-type` and
`:field-read` obligations run through the existing validator inside the once-cell,
which also memoizes failures. A checked list literal or evaluated reference
can use the list validator when the consumer's union admits any list.

`input.frame/instantiate` allocates and freezes the outer cell table before any
field can execute. A base implementation receives a plain map of outer
runtime thunks. This extra boundary is intentional: `defbase` resolves an outer
thunk exactly once, so an Atom, Delay or marked callable returned by a reference
is passed through unchanged. Nested structured records remain lookup views.
Optional absence, explicit nil and false are distinct.
Verified legacy renames with an optional `:any` source and an `:any`
destination preserve the original native argument key and supply nil when the
caller omits the alias. Ordinary projections to a required field require their
source.

### Synchronous graph callbacks

A checked graph-callable binding in the root scope can reference a callback
with parameters and captures routed by stable address. The compiler
uses the existing `tagged-callable` to preserve zero-argument, positional and
named-map invocation shapes, trace frames and callable identity. Each callback
invocation allocates its own cells. Reads of captured fields share the original
outer cells, which remain lazy when the callable is created. Input presence and
validation are checked separately for the callback. Its memo keys include a fresh
invocation token so two calls with equal arguments still evaluate their own local
references. Multiple reads of a callback-local field share its once-cell.

An exposed scalar capture keeps its address under the callback's input path.
For example, `{:style {:callback {:mark "!"}}}` supplies the mark to the
enclosing invocation. The callback receives its own call arguments separately.
The checked lowering allocates the mark cell in the outer frame so every call
within that invocation sees the same value. The caller cannot replace the mark
through the callback's parameter map.

On the JVM, a callback with one record parameter receives the record as its
positional argument. Each declared field routes to the callback's own cells.
An omitted optional record stays absent. Supplying that record, including an
empty map, requires its mandatory fields. An explicit nil remains present at a
nullable leaf. If the caller supplies a graph record, routing retains its
field cells without reading unused leaves. The checked browser plan uses
the same field layout for a single positional record parameter.

The callback and its unforced local cells can run on the originating thread while
the enclosing execution is active. Deferred or worker-thread invocation, nested
graph callbacks and unproven captures fail closed.
The package adapter checks the authored callable shape against its exact
anonymous type row, including inherited fields. It keeps a list return when the
legacy parser confirms its sequence FK and the frozen implementation signature
matches the source. The package regression uses the shipped eager `core.hof/map`
and `core.strings/str-upper` in a prepared composition and compares both compiler
paths through the regular executor.

### Dependency memo keys

Memo keys are built without field reads, relative to the target being memoized.
Known eager literal/parameter values retain value equality, with their field
guard type. Computations inside that target's scope subtree use authored binding
ID, target and transitive input keys. Their fresh cell addresses are not a call
specialization: otherwise two uses of one named parent containing its own
reference would repeat the parent's effect. Computed captures outside the target
subtree use the actual source cell's invocation-local identity. Replacing that
identity with only an authored binding ID would reuse a stale capture when two
root executions share a request cache. A child's capture can therefore be local
to its parent's memo key and external to its own key.
Scoped overrides change actual input keys; the use path is not a blanket cache
partition. The fixture refuses unknown/lazy input key shapes or inputs exceeding
the eager-data admission budget instead of silently replacing equality with a
fresh identity and repeating effects. Supporting additional external value
domains requires an explicit key representation.

A detached callback with a checked request dictionary uses the identity of
the dictionary cell. It computes individual input keys on demand, so a
request only pays for the paths it uses. Other detached inputs still pass
the eager key checks before execution.

For a pinned installation, the route compiler uses the checked IR and
the implementation signatures present at boot. Archived bindings remain
available for restore. Both full and incremental eager compilation exclude
functions with a structured input descriptor in that installation.

## Fixture lesson

The loopback lesson fixture binds `profile.name` through the authenticated
structured-input command routes. The graph subtree then gives the lesson
the remaining `id` and `email` fields. Run uses `compile-named` on the
branch's authorized read snapshot, with an explicit pure fixture
implementation and an invocation-local registry. The normal execute guard
and named-input checks still apply. The lesson is available from tests.

```sh
GD_STRUCTURED_INPUT_PLAYWRIGHT=1 bb wt test :integration \
  --focus graphden.crud.structured-input-lesson-test
```

The browser invocation requires the worktree's Playwright installation and
Chromium. Set `GD_LESSON_CHROMIUM` to use an existing Chromium binary.
Without the Playwright flag the same test verifies the Ring and PostgreSQL
path directly.

## Browser plans

`graphden.input.browser/export-closed` lowers the same checked IR as the JVM
compiler into browser format 2. Each stable field address gets one invocation
memo entry. A projection reads that same entry, and each record field carries
a deferred expression. The browser uses its existing Map semantics for
presence, lookup, iteration and encoding.

The offline exporter takes a fully authorized frozen source closure and checks
the visibility of each lowered target and base implementation again. It emits
only known pure browser primitives and shares browser codec limits.
`export-named` adds a nested residual input descriptor and uses the same
presence rules as the JVM. It accepts wire-compatible primitives, their
unions, typed lists and dictionaries. Values and their member types are
checked when read. A dictionary is one leaf value and has no bindable keys. Deferred validation of a computed primitive
field uses the same value-read boundary. Unsupported types and container
obligations fail during export. A checked callback with zero or one leaf
parameter gets fresh local cells and reads captured cells through the
enclosing frame. It stops accepting calls and unforced local reads when the
enclosing browser execution returns. Closed structured graphs use browser format 2.

## Verification

`graphden.input.runtime-test` exercises ordinary `defbase` lookup, nested
destructuring, opaque literals, persistent map operations, symmetric equality
and Clojure/Java hashes, entry access, serialization, nonforcing memo tokens,
shared producers, separate invocations, cached failures and concurrent reads.
Run it through `bb wt test --focus graphden.input.runtime-test`. The native
landing gate and later JVM/browser differential execution remain required.
