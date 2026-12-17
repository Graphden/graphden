# Graphden

[![CI](https://github.com/Graphden/graphden/actions/workflows/checks.yml/badge.svg)](https://github.com/Graphden/graphden/actions/workflows/checks.yml)
[![Clojure](https://img.shields.io/badge/Clojure-1.12-blue.svg)](https://clojure.org/)
[![License](https://img.shields.io/badge/license-AGPL--3.0-blue.svg)](LICENSE)

**Graphden makes software something your whole team can see — and your
AI can safely change.** It is a functional programming environment where
the program is a typed graph in a database — not text in files — and the
runtime executes that graph directly, hot-reloads it, branches it, and
multi-tenants it.

Graphden stores functions, input types and bindings as versioned rows.
You can bind part of a record in the editor, see which fields remain
open and supply those fields for a single run. The compiler checks
types and effects against the selected branch.

![The Graphden editor: the app.server.web-server fn-def as a graph — typed slots (handler, port 1..65535), bound refs, and the inspector showing parent, return type, and the tracked effect set](docs/editor-screenshot.png)

<sub>The editor showing this repo's own application root: `web-server`
is a fn-def over `http-server`, its `handler` slot typed
`(request)→ring-response`, its effect set tracked in the inspector.
[Try it live — no sign-up.](https://app.graphden.dev/?demo=1)</sub>

---

## Why this exists

Text-in-files is a great substrate for humans and a *hostile* one for
everything else. Version control, branching, hot-reload, multi-tenancy,
type/effect analysis, and safe automated editing are all bolted on top of
files with external tooling. Graphden's bet is to make the program a
**typed graph in a database**, so those become properties of the
substrate instead of surrounding machinery:

- **The program is data.** A function is rows, not a string. Every
  composition is structurally valid by construction — whole classes of
  syntax and shape errors are unrepresentable.
- **Versioning, branching, and merge are storage features**, not a
  parallel git checkout. Branch a project, diff it, merge it with
  conflict detection — of the code itself.
- **Types, effects, and secrets are first-class graph metadata.** Every
  input field carries a type; every fn carries its tracked effects
  (`db`/`io`/`network`/`time`/…); values marked `[:secret T]` are tracked
  through the graph and hidden at execution sinks. The editor shows you
  all of it while you build.
- **Hot-reload is native.** Edit a fn and the compiled registry
  delta-recompiles the affected closures — no redeploy.
- **Multi-tenant by construction.** The org is the isolation boundary,
  enforced in storage (RLS) and in the executor shard. The open core ships
  the *seams* for this; the tenant-isolation *policy* that fills them is an
  optional addon (`graphden-tenancy`, proprietary — see
  [TENANCY_SEAM.md](docs/TENANCY_SEAM.md)). Without it a self-hosted
  instance is single-org.

**Why now:** free-form text is a poor target for *machine-authored*
software — a model easily emits structurally- or semantically-invalid
code. A typed, effect-annotated, structurally-constrained graph is a
better target, because the structure itself is the guardrail. And as
models write more code while humans read less of it, *reviewing* a change
starts to matter more than writing it. The wager: a typed,
effect-annotated **graph diff is easier to review than a text diff** —
stated plainly as a bet the project now has to test in the market, not a
proven fact.

**Who it's for — three tiers, and AI as one of them.** The substrate
stratifies into roles that compose over the same graph: **package
authors** (experts) write the base-fn impls and typed `fns.edn` that
wrap an integration — Telegram, Google Sheets, Postgres — designing
narrow types and a clean public surface; **composers** (semi-technical)
install those packages and wire them by *type-matching* without reading
the impls; and **end-user surfaces** turn a graph's free arguments into
an embeddable form. The composer tier is exactly the task an LLM does
well — type-guided composition over a constrained, labelled block set —
so an AI can plausibly stand in for it while a human reviews the
resulting graph diff. See
[PHILOSOPHY § The three-tier ecosystem](docs/PHILOSOPHY.md#the-three-tier-ecosystem).

**Why this isn't the visual-programming graveyard:** Scratch and its
lineage failed trying to render `if`/`for`/`while` as blocks — a forced
visual metaphor bolted onto a fundamentally textual, imperative structure.
Graphden instead visualizes a **homoiconic, composition-first substrate —
Lisp, which is already close to an AST** — so the graph *is* the natural
shape of the program, not a costume on top of it. And unlike read-only
"see your code as a graph" viewers, the graph here is the thing you
**edit, diff, and merge**: authorship and review share one surface.

**What this is not:** a claim that visual programming beats text for all
work. It's a bet on a specific niche — internal tools, low-ops backends,
and multi-tenant SaaS where branch-per-tenant, hot-reload, and
effect-gating *are* the product. It's an experimental platform, not a
finished one; see [ROADMAP.md](docs/ROADMAP.md) for what's shipped vs
planned, and [FAQ.md](docs/FAQ.md) for the sharp objections and their
honest answers.

---

## Bind part of a record

The [profile lesson](docs/tutorial/43-structured-input.md) takes a record
with three text fields. On an installation with the structured input
lessons enabled, import this graph into a writable branch with
`POST /api/import/graph?target=main` and content type `application/edn`.
Replace `main` with the branch name if needed.

```clojure
{:fns [{:namespace "people.records" :name :ada-profile
        :parent :lessons.structured-input/lesson-profile
        :bind {:profile {:name [:value "Ada"]}}}]}
```

Select `people.records/ada-profile` and open **Structured inputs**. Under **Bound
inputs**, you can edit or remove `profile.name`. **Run** asks for the
remaining fields. Enter `42` for `id` and `ada@example.test` for `email`.
The function returns the complete record.

```json
{"id":"42","name":"Ada","email":"ada@example.test"}
```

The next run can use a different email. The saved name stays in place
until you edit or remove its binding. To [bind the entire profile](docs/tutorial/46-whole-record-binding.md),
remove the name binding first. A whole record and one of its fields
cannot occupy the same input at once.

See [optional fields and defaults](docs/tutorial/45-optional-input-default.md)
and the [structured input storage guide](docs/STRUCTURED_INPUT_STORAGE.md)
for more on editing, importing and versioning inputs.

---

## Quick start

### Run it

The whole stack runs in Docker (Graphden + its Postgres + a tenant
Postgres + OpenBao secrets). Building the image needs the Clojure
toolchain on the host — **Java 21+, Clojure 1.12+,
[Babashka](https://github.com/babashka/babashka), Docker**. First
[provision the database and configure the structured package release](docs/DEPLOYMENT.md#structured-package-release).
Then build the uberjar and image and start the stack with

```bash
bb rebuild
```

Then open the editor at **<http://localhost:9002>**.

Auth is **off by default** (`AUTH_TOKEN` is empty, so the editor is open
— fine for local evaluation). To require a token, set `AUTH_TOKEN=…` in
`.env` (copy `.env.example`) and `bb rebuild`. Full env-var reference,
the `docker compose` / production options, and the RLS/non-superuser DB
setup are in [DEPLOYMENT.md](docs/DEPLOYMENT.md).

> **Note:** no prebuilt image is published yet, so `docker compose up`
> alone won't stand up a clean clone — the executor image is built from a
> jar that `bb rebuild` (or `clojure -T:build uber && docker build …`,
> see DEPLOYMENT.md) produces first. The `mathx` external package it
> pulls is a public repo, so the build needs no credentials.

### Develop

```bash
bb repl        # REPL with the dev profile
bb test        # Run the test suite (uses testcontainers for Postgres)
bb ci          # Full CI: lint (fail-fast) then unit tests; --since <ref> diff-scopes it (coverage: bb coverage)
bb check       # Clojure linters only (clj-kondo / splint / cljstyle)
bb fix         # Auto-fix Clojure formatting
```

After a backend change, `bb rebuild` then `bb verify` (per-section
frontend/packages/backend hash check against `/version`). Linters mostly
self-install on first run; `npm install` once for the JS/CSS set. See
[DEPLOYMENT.md](docs/DEPLOYMENT.md) for the full toolchain and prereqs.

---

## Architecture at a glance

Three layers, each depending only on the one below:

```text
┌──────────────────────────────────────────────────────────────┐
│  EXECUTOR      compile graph → in-memory registry of         │
│                closures; execute; type-check; effect-track   │
├──────────────────────────────────────────────────────────────┤
│  STORAGE       StorageCRUD / ExecutionGraph / Constraints    │
│                Postgres backend · VersionedStorage decorator │
│                · RemoteStorage (BYO executor over HTTP)      │
├──────────────────────────────────────────────────────────────┤
│  DATA SCHEMA   fn / slot / fn-slot / input-binding           │
│                branch and version history                    │
└──────────────────────────────────────────────────────────────┘
```

For structured functions, the executor reads an authorized snapshot,
checks the input bindings and compiles the graph. Each invocation gets
its own values for the open fields. See the [runtime guide](docs/STRUCTURED_INPUT_RUNTIME.md)
and [architecture overview](docs/ARCHITECTURE.md).

### Source layout (`src/graphden/`)

| Area | Namespaces |
|------|-----------|
| Executor | `executor/` (compile pipeline, registry, composition), `executor_runtime/` (`-main`) |
| Structured inputs | `input/` (type analysis, remaining fields, binding commands, execution) |
| CRUD & API | `crud/` (entities, branches, secrets, type-check, fn-execution) |
| Types | `types/` (subtype/unify/narrow, checker) |
| Schema | `schema/` (protocol, malli, graph, versioned, fields) |
| Storage | `storage/` (protocol, postgres, `remote/` for BYO) |
| Versioning | `versioning/` (storage decorator, merge protection) |
| Platform | `tenancy/`, `auth/`, `services/`, `layout/`, `system/`, `clients/` |
| Packages | `packages/` (loader for `resources/packages/`) |

Base functions and fn-defs live under `resources/packages/{pkg}/{module}/`
as `fns.edn` (declarations) + `impls.clj` (Clojure impls); dependencies in
`package.edn` drive load order. See [PACKAGES.md](docs/PACKAGES.md).

---

## Documentation

Start with the **[documentation index](docs/README.md)** — a reader-oriented
map (evaluate → learn → operate → reference). Contributors working *on* the
codebase can also follow the per-topic engineering map in
[CLAUDE.md](CLAUDE.md), which additionally indexes the internal design records.

| Document | For |
|----------|-----|
| [PHILOSOPHY.md](docs/PHILOSOPHY.md) | Design principles and rationale |
| [ARCHITECTURE.md](docs/ARCHITECTURE.md) | Data model, execution model, examples |
| [PACKAGES.md](docs/PACKAGES.md) | Writing base-fns and fn-defs |
| [TYPES.md](docs/TYPES.md) | The type system |
| [Structured inputs](docs/STRUCTURED_INPUT_STORAGE.md#editing-function-inputs) | Bind, rename, edit and run a function |
| [VERSIONING.md](docs/VERSIONING.md) | Branches, diff, merge |
| [SCALING.md](docs/SCALING.md) · [DEPLOYMENT.md](docs/DEPLOYMENT.md) | Fleet, ops, deploy |
| [ROADMAP.md](docs/ROADMAP.md) | What's shipped vs planned |
| [tutorial/](docs/tutorial/) | Step-by-step lessons for new users |

---

## Community

- **Website** — [graphden.dev](https://graphden.dev)
- [X / Twitter](https://x.com/graphdendev) · [Bluesky](https://bsky.app/profile/graphden.dev) · [LinkedIn](https://www.linkedin.com/company/graphden) · [YouTube](https://www.youtube.com/@Graphdendev)
- [Discord](https://discord.gg/UDC4pZFvp) · [Telegram](https://t.me/graphden)

---

## License

GNU Affero General Public License v3.0 (AGPL-3.0) — see [LICENSE](LICENSE)
and [NOTICE](NOTICE). Copyright (c) 2026 Artem Markov.

- **Packages and embedded surfaces are yours.** Loading a package into
  Graphden or embedding a Graphden-generated form in your own site does not
  make it a covered work — see the
  [Package and Embedding Exception](LICENSE-EXCEPTIONS.md) for the exact
  permission and the seams it deliberately does not cover.
- **The name is not the code.** "Graphden" is a trademark; forks and hosted
  services need their own name — see [TRADEMARKS.md](TRADEMARKS.md).
- **Contributions** are accepted under the [CLA](CLA.md), enforced by a bot
  on every pull request — see [CONTRIBUTING.md](CONTRIBUTING.md).
- **Commercial licensing** for organisations that cannot accept the AGPL:
  [COMMERCIAL.md](COMMERCIAL.md), licensing@graphden.dev.
- **Support** — community and paid lanes: [SUPPORT.md](SUPPORT.md).

The multi-tenant cloud policy layer (`graphden-tenancy`) and the cloud
control plane (`graphden-cloud`) are separate proprietary works and are not
part of this repository.

## Funding

The open-source project is funded through its
[Open Collective](https://opencollective.com/graphden) — donations and
grants, spent only on the open-source work (contributor time at a
published rate; the ledger is public). The hosted cloud is a separate,
self-funded activity: a donation never buys a cloud tier, and cloud revenue
never flows through the collective. Russian-speaking supporters can use
[Boosty](https://boosty.to/graphden). How each source is used is written
down in [docs/PLANS.md](docs/PLANS.md#funding).
