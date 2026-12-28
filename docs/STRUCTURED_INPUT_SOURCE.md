# Structured package sources

Package modules declare `:input-format 2`. Both application profiles use
a pinned release. See [database provisioning](STRUCTURED_INPUT_STORAGE.md#provisioning-a-new-database-directly-from-v2)
for installation on an empty database.

## Staging an installed package set

Start with an approved release and a separate EDN manifest. The manifest maps
the complete ordered vector of package names to a map with `:directory`
(the absolute release path), `:sha256`, `:image-fingerprint` and
`:installation-digest`. Keep the manifest separate from the files it verifies.

To derive a smaller installation, pass a new output directory and the requested
package names. The command resolves dependencies and verifies the source
release before publishing the subset.

```sh
clojure -J-Xmx6g -M:dev:structured-release stage-subset \
  /private/approved.edn /private/new-release core web app
```

To stage test installations, use a checkout whose package files match the
approved release byte for byte.

```sh
bb -cp scripts -m structured-input-test-releases /private/test-sets /private/approved.edn
export GRAPHDEN_TEST_RELEASES=/private/test-sets/releases.edn
```

### Portable CI test installations

A release maintainer can package the verified test sets once for the unit,
integration, fleet, coverage and performance jobs. Use GNU tar with zstd
and a clean checkout of the matching public package sources.

```sh
bb -cp scripts -m structured-input-ci pack \
  /private/test-sets/releases.edn /private/test-sets.tar.zst
```

The archive contains test images, receipts, layouts, package declarations
and a relative inventory. The packer excludes the builder's absolute paths.
Use only fresh public stock releases. Never publish a database backup or
a release that includes tenant data or private modules.

Publish the approved archive to an immutable public HTTPS location.
Set the repository variables `GRAPHDEN_TEST_ARCHIVE_URL` and
`GRAPHDEN_TEST_ARCHIVE_SHA256` to that location and the 64-character
digest printed by the packer. Keep the digest independent of the download.
Each runner verifies it before extraction, checks the package sources
against its checkout, then writes a local manifest and the container
settings to `GITHUB_ENV`. Refresh the archive when package declarations
change.

### Application settings

Configure the application with the independent pins for its package set.

| Environment variable | Integrant setting | Value |
| --- | --- | --- |
| `GRAPHDEN_STRUCTURED_DIRECTORY` | `:app/packages :structured-directory` | Release `modules/` directory |
| `GRAPHDEN_STRUCTURED_SHA256` | `:app/packages :structured-sha256` | Layout digest returned by staging |
| `GRAPHDEN_STOCK_RECEIPT` | `:exec/base-fns :stock-receipt` | Path to the installer receipt |
| `GRAPHDEN_STOCK_DIGEST` | `:exec/base-fns :stock-digest` | Approved installation digest |

The resolved package list, including `executor-packages.edn`, must match the
installation. For example, a receipt without mathx cannot authorize a boot
with the default mathx manifest. Additional primitive modules require their
own input admissions and a matching combined installation receipt.

### Public input review

Regenerate the public input snapshot from the approved release when the
stock modules change. Use the layout digest from the separate manifest.

```sh
clojure -J-Xmx6g -M:dev:structured-release public-contracts \
  /private/release/modules "$LAYOUT_SHA256" tools/public-inputs.edn
bb public-contract-check --base "$BASE_COMMIT"
```

Commit the snapshot with the modules. Each entry binds the module bytes to
the fields owned by its public compositions. The comparison excludes inherited
fields and reports type changes for review.

### Browser source for a pinned installation

The release layout records the authored field UUIDs and the exact structural
digest for each checked composition in its signature. The digest covers the
installed function and its browser expressions, including ordered arguments.
Regenerate the layout before using the editor with a package release built
before this index was introduced.

Browser requests read V2 owners, input descriptors, constructors and operands
from the same authorized snapshot. They compare those rows with the approved
installation, resolve list order by item identity and verify the resulting
browser expressions against the pinned digest. Source authorization,
the isolated type check and the original confidentiality policy still apply.
The runtime registry stores the inferred types separately from this index.
An absent digest or a changed expression prevents export.

### Public input names in staged packages

A staged definition may expose a field from a referenced function at its
own call boundary. In this example a caller supplies `:display` once.

```clojure
{:public-names {[:left :value] :display
                [:right :value] [:project [:left :value]]}}
```

The two occurrences keep separate reference paths and the same target field
UUID. The reader at `[:right :value]` takes its value from the explicitly
named occurrence. An enclosing function can still bind the occurrences
independently. The editor keeps the public path when a value is bound.
If the value is a reference, its remaining inputs appear under that path.

## Preventing source regressions

Run `bb structured-input-release-test` to validate all package declarations
and the checks used to prepare test installations. Run `bb structured-input-module-test`
to exercise the module reader and exporter.

## Expression grammar and source edits

`graphden.input.syntax/parse-expression` accepts a resolved descriptor,
existing input scope, authoring expression and frozen identity context:

```clojure
{:user {:name "Alice" :email [:ref :lookup-email]}
 :options [:value {:ref "ordinary data"}]}
```

Maps fill declared record fields partially. Literal collections use an
explicit value wrapper; bare scalar keywords are literal values. References
are explicit and remain unevaluated. The expected field type is retained for
later value/HOF dispatch. The caller supplies binding origins and a resolved
namespace context. A global bare-name index is insufficient.

## Version 2 module reader

`graphden.input.module/parse-module-v2` accepts a module map and
`{:context-for resolver}`. The module must carry `:input-format 2`:

```clojure
{:input-format 2
 :namespace "orders"
 :fns [{:name :invoice
        :parent :invoice-template
        :bind {:customer {:name "Alice"}
               :options [:value {:ref "ordinary data"}]}}]}
```

The resolver receives each original definition with its module namespace
attached. It must provide a frozen, verified context:

| Context key | Required meaning |
| --- | --- |
| `:fn-id` | UUID from `records.ids/fn-id` for the source namespace/name |
| `:scope` | `[fn-id []]`, the definition's root input occurrence |
| `:input-type-id` | UUID matching the owner's `:input-type-fn-id` declaration |
| `:contract` | Resolved **declared** input descriptor, with UUID field identities |
| `:name->id` | Namespace-resolved keyword → UUID map, without ambiguous sentinels |
| `:binding-id` | Pure `(fn [scope field-id-path] ...)` returning the preserved origin UUID |
| `:declaration-records` | Validated declaration rows, including the owner `:fn` row |
| `:origin-ledger` | Opaque provenance map retained with the parsed definition |
| `:resolve-config-type` | Resolve a configured field's type to its canonical `:type` form and `:type-override-fn-id` UUID in the module's frozen namespace context |
