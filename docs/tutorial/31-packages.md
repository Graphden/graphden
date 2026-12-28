# Lesson 31 — Packages: namespaces, fns.edn, impls.clj, deps

**Goal**: read a package from its manifest through the implementation,
write a module that reuses a primitive and understand how a release
makes the package available at startup.

**Concepts introduced**: `package`, `module`, `fns.edn`,
`impls.clj`, `package.edn`, `:dependencies`, `:package-names`,
`defbase`, the `impls` map, `namespace tree`, optional package, and
an **external package pulled by git coord** (`executor-packages.edn`).

## Explore a loaded package in the editor

The interactive lesson uses the already loaded `core.strings.str-upper`.
Find it in the Explorer, extend it as `tutorial-package-upper` in the
lesson’s scratch branch, bind your child's `:string` to `package reuse`,
and Run it to obtain `PACKAGE REUSE`. Return to `str-upper`. Its `string` field
remains open. Your child reuses the package implementation; its input
belongs to your child.

This exercise does not install source files or publish a registry version.
The source-checkout exercise below teaches startup loading; lesson 32
teaches the separate registry publish/install workflow.

## What's a package

A package is a directory under `resources/packages/` that groups
related fn-defs and base-fn impls. Graphden's first-party
packages are LAYERED — each depends only on the ones below it:

| Package | What lives there | Depends on |
|---|---|---|
| `core` | Arithmetic, logic, HOF, collections, strings — the "standard library" | — |
| `storage` | Postgres + versioned/branch storage primitives | `core` |
| `web` | HTTP server, reitit routing, hiccup HTML, CRUD, Vault | `core` `storage` |
| `app-base` | The reitit route-building vocabulary (`:route`, method/auth route templates) | `core` `web` |
| `app` | The editor UI, `/api` routes, branches, services, secrets | `core` `web` `storage` `app-base` |
| `registry` | In-graph package publish / install / fork / export — **optional** | `core` `web` `storage` `app-base` |
| `mcp` | The `/mcp` JSON-RPC AI endpoint — **optional** | `core` `web` `app` |

`tenancy-admin` is a further package loaded only when the
multi-tenant addon is active. Operators can add their own packages to the
startup selection. The linked release must include that selection.

## The shape on disk

```text
resources/packages/mycorp/
├── package.edn          ; metadata + dependencies
├── auth/                ; a "module"
│   ├── fns.edn          ;   fn-defs declared in this module
│   └── impls.clj        ;   Clojure impls for the module's base-fns
└── billing/
    ├── fns.edn
    └── impls.clj
```

Two levels of grouping:

- **Package** (`mycorp/`) — what loads at startup; the unit of
  dependency.
- **Module** (`auth/`, `billing/`) — fns and their impls
  co-located; the unit of grouping by topic. Maps to a graphden
  NAMESPACE the editor's explorer shows.

## `package.edn`

```edn
{:name "mycorp"
 :version "1.0.0"
 :description "MyCorp application code"
 :dependencies ["core" "web" "app"]
 :modules ["auth" "billing"]}
```

| Key | Meaning |
|---|---|
| `:name` | Package name — a string, matches the directory |
| `:version` | Package version (semver string) |
| `:description` | Sidebar tooltip for the top-level namespace |
| `:dependencies` | Package names (strings) this one needs. The loader topo-sorts so deps load first, and pulls them TRANSITIVELY |
| `:modules` | Which subdirectories to load (strings). Order matters only if one module's `:namespace` aliases another's types |
| `:services` | Optional — a package can declare a fn to keep running (the `app` package declares `:web-server` this way). See [Lesson 35](35-services.md) |

The loader fails fast on a missing dependency.

## `fns.edn` — declaration

A module declares `:input-format 2` and its full namespace path. The
following fragment introduces one native primitive.

```edn
{:input-format 2
 :namespace "mycorp.auth"
 :description "Authentication primitives."
 :fns [{:name :hash-password
        :description "Argon2 hash of the password."
        :input {:password {:type :text} :salt {:type :text}}
        :return-type :text
        :effects #{}}]}
```

The namespace is a string and may differ from the package name.
The namespace path and function name determine the function's stable
identity. A module can move between directories and keep its identity.

The `:fns` vector can include several kinds of declarations.

- A **base function** declares its `:input` fields and `:return-type`.
  Its implementation lives in `impls.clj`.
- A **composition** names its `:parent` or `:parents`, declares its
  input and uses `:bind` to supply values or references. An unbound
  field can remain available to callers. See lessons
  [01](01-fn-defs.md)–[05](05-free-arguments.md).
- A **type declaration** defines a type other functions can share.

## `impls.clj` — Clojure code

Two parts: `defbase` fns, and an `impls` map that links each
fn-name keyword to its impl.

```clojure
(ns graphden.packages.mycorp.auth.impls
  (:require
    [graphden.executor.defbase :refer [defbase]]
    [my.lib.argon2 :as argon2]))


(defbase hash-password-fn [password salt]
  (argon2/hash password salt))          ; ONE library call — see below


(def impls
  {:hash-password {:impl hash-password-fn}})
```

Two things are required, and forgetting the second is the most
common mistake:

1. `defbase` turns a Clojure fn into a base-fn impl. Keep each
   primitive focused on one operation; express multi-step composition
   through fn-defs. Length alone does not decide the boundary: database
   transactions, cryptography and resource limits may require native
   implementation. Follow the
   [package decision matrix](../PACKAGES.md#5-base-function-vs-fn-def-decision-matrix).
2. The `impls` map (read by the loader) links the fn-def's
   `:name` keyword to the impl. Check that the implementation, declared
   input fields and result agree before building the release.

### Side note: `:effects` on base-fns

Base-fns DECLARE the effect categories they touch — `:effects #{}`
for a pure fn like the hash, `:effects #{:db :raw-sql}` for `:pg-query`.
The type-checker propagates them transitively so editor effect
strips show the full set. See [Lesson 16](16-effects-and-secrets.md).

## Sync at startup

The loader resolves the packages listed in `:package-names` and their
dependencies. A release supplies the linked declarations, their matching
installation receipt and independent digests. The executor checks the
installed graph and implementations against that release. Changing a
file on disk alone does not update a running graph. See
[provisioning a new database](../STRUCTURED_INPUT_STORAGE.md#provisioning-a-new-database-directly-from-v2).

The `registry` package provides package distribution, and `mcp` supplies
the `/mcp` endpoint. An operator can omit either from the release. See
[Lesson 32](32-distributing-packages.md) for registry operations.

## Try it

For a source-checkout exercise, first read the
[worktree contract](../../dev/wtq/AGENT.md), run
`bb wt claim tutorial-package "Build the tutorial package"`, and change to
the printed WORKTREE directory. Use it to draft a composition.

1. Create `resources/packages/mycorp/package.edn`.

   ```edn
   {:name "mycorp"
    :version "1.0.0"
    :description "MyCorp tutorial package"
    :dependencies ["core"]
    :modules ["hello"]}
   ```

2. Create `resources/packages/mycorp/hello/fns.edn`. The `string`
   declaration follows the parent in `core/strings/fns.edn`.

   ```edn
   {:input-format 2
    :namespace "mycorp.hello"
    :description "Tutorial hello functions."
    :fns [{:name :greet
           :parent :core.strings/str-upper
           :input {:string {:type :text
                            :description "String to upper-case."
                            :required true}}
           :bind {:string [:value "Hello, world!"]}}]}
   ```

3. Check the same behavior on a scratch branch in your editor. Extend
   `core.strings/str-upper`, choose **Bind** beside `string`, enter
   `Hello, world!` and confirm. **Run** needs no additional input and
   returns `HELLO, WORLD!`. Remove the binding and Run asks for a
   string again. The equivalent module change is `:bind {}`.

This exercise checks the composition. To install the source package,
include `mycorp` in the operator's release build and provision the
matching graph. The draft uses only a dependency on `core` and needs
no additional `impls.clj`.

## An external package from its own git repo

Everything above is a package **inside the main tree**. There is a
second way for a package to reach a graphden it wasn't authored in —
an **external package that lives in its own git repository** and is
pulled onto the classpath as a Clojure dependency. This is how a
**Type-2** package (one that ships its own base-fn *impls*, not just
fn-defs) travels: it is code, so it enters through the build, not
through the graph.

The moving parts, with the worked example `mathx` (a tiny package whose
whole job is one `:gcd` base-fn plus a `:gcd-with-12` fn-def):

1. **The package is its own repo.** `graphden/graphden-mathx` is a
   normal Clojure project — a `deps.edn` and a `packages/mathx/`
   resource tree (`package.edn` + `ops/fns.edn` + `ops/impls.clj`),
   exactly the on-disk shape above, just outside the main tree.

2. **The consuming graphden lists it by git coord** — in `deps.edn`
   (so it's on the classpath) and in `resources/executor-packages.edn`,
   the operator's one-file manifest of external packages:

   ```clojure
   {:packages
    [{:name "mathx"
      :lib mathx/mathx
      :coord {:git/url "https://github.com/Graphden/graphden-mathx.git"
              :git/sha "8337147…"}}]}
   ```

3. **Include the package in the release.** The build bundles the
   implementation and resources. The linked modules and installation
   must include the same version. Open the installed `mathx.ops` module
   and inspect `gcd-with-12`. Its binding `:a [:value 12]` leaves `b`
   available. Running with `b` set to `18` returns `6`.

Unlike a registry install ([Lesson 32](32-distributing-packages.md)),
this is a **rebuild-time, operator** action, not an in-editor click.
Two practical notes:

- **Dev stays offline.** While developing the package you don't want
  every `bb test` reaching for git. The `:test` / `:dev` aliases carry
  an `:override-deps` that points `mathx` at a local checkout
  (`external-packages/mathx`), so lint/test resolve the in-tree copy and
  never touch the network. Only the *build* (`bb rebuild`) uses the git
  coord.
- **A private package repo needs build-time access.** If the repo is
  private, the build host must be able to read it (an `ssh-agent`
  holding your key, or a read-only deploy key). `bb test` / `bb dev`
  don't — they use the local override. See
  [docs/DEPLOYMENT.md](../DEPLOYMENT.md) and
  [docs/PACKAGE_DISTRIBUTION.md § 5](../PACKAGE_DISTRIBUTION.md).

## What we glossed over

- **Cross-package references** — put the package in `:dependencies`.
  Use qualified names such as `:core.strings/str-upper` for parents and
  `[:ref :mycorp.hello/greet]` for named results.
- **Naming guidelines** — [docs/PACKAGES.md § Naming](../PACKAGES.md#naming-guidelines).
- **Distributing a package as data** (not on disk) — publish it
  into the graph and install it on a branch: [Lesson 32](32-distributing-packages.md).

## Next

[Lesson 32 — Distributing packages](32-distributing-packages.md):
publish a namespace into the registry, install it by reference,
update, roll back, fork.
