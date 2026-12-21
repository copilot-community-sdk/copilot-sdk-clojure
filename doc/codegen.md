# Schema-Driven Code Generation

The Clojure SDK generates portions of its `clojure.spec` registry from the
JSON Schemas distributed with the Copilot CLI instead of maintaining them by
hand. This detects changes to the native runtime's event schema. It does not
prove that every possible event is emitted or that its API is stable.

## What is generated

Source files under `src/github/copilot_sdk/generated/` are produced by the
generator in `script/codegen/`. Currently:

- `event_specs.clj` — `clojure.spec` definitions for every `SessionEvent`
  variant in `session-events.schema.json`. One spec per event variant's `data`
  payload (e.g. `::session.start-data`), one per envelope (e.g.
  `::session.start`), an aggregate `::event` spec, and an `event-types` set.
- `event_metadata.clj` — source-defined JSON paths whose keys must survive
  field-name conversion, shared by live events, history and completed turns.
- `coerce.clj` — field-level wire↔idiom coercion (e.g. ISO strings ↔
  `java.time.Instant`). Generated from `script/codegen/coercions.edn`. Used
  at runtime by the notification dispatcher, turn completion and `history` to
  bridge the wire and idiom layers (see "Wire vs idiom" below).

These files start with an `AUTO-GENERATED` banner. **Do not edit them by
hand** — your edits will be overwritten by the next `bb codegen` run.

## How it works

```
.copilot-schema-version
          |
          v
Copilot CLI GitHub Release
(SHA256SUMS.txt + linux-x64 archive)
          |
          | bb schemas:fetch
          v
schemas/session-events.schema.json
          |
          | bb codegen
          v
script/codegen/main.clj
          |
          v
src/github/copilot_sdk/generated/event_specs.clj
```

1. `.copilot-schema-version` records the Copilot CLI release used as the schema
   provenance pin. Native library selection uses
   the pinned platform classifier and its digest, not a CLI executable.
2. `bb schemas:fetch` downloads and validates the release checksum manifest
   before transferring the archive, restricts network transfers and redirects
   to HTTPS, verifies the published SHA-256 digest and
   `package/package.json` version, and discovers every portable top-level
   `package/schemas/*.json` member. It rejects non-canonical archive aliases
   and nested schema paths, requires `api.schema.json` and
   `session-events.schema.json`, strictly decodes each schema as UTF-8, and
   requires exactly one JSON object document. The fetcher writes the original
   checksummed member bytes to the staged set. When replacing `schemas/`, it
   moves the existing tree to a same-parent backup before installing the
   prepared tree, restores that backup if installation fails, and reports the
   retained backup path if rollback is blocked. Replacement preserves the
   existing POSIX owner/group/other `rwx` mode when that attribute view is
   available; ACLs and special mode bits are outside this guarantee. A new
   output directory retains the process umask-derived mode. The committed
   schemas keep builds reproducible offline.
3. `bb codegen` reads `schemas/session-events.schema.json` and writes
   `src/github/copilot_sdk/generated/event_specs.clj`.
4. The CI workflow `.github/workflows/codegen-check.yml` regenerates on every
   PR and fails if the committed output differs.

### Fetch overrides

The fetcher supports controlled mirrors and isolated test fixtures. Normal
repository updates use the defaults.

| Environment variable | Use | Constraints |
|----------------------|-----|-------------|
| `COPILOT_CLI_DOWNLOAD_BASE_URL` | Override the Copilot CLI release download root | Must use `https://` or `file://`; redirects from network requests remain HTTPS; generated provenance identifies a configured release mirror |
| `COPILOT_CLI_RELEASE_SHA256` | Supply the expected digest for a local archive | Required with `COPILOT_CLI_RELEASE_TARBALL`; rejected without it; must be a 64-character hexadecimal SHA-256 |
| `COPILOT_CLI_RELEASE_TARBALL` | Read a local Copilot CLI archive instead of downloading | Must name an existing file. The archive is copied to a private temporary snapshot before hashing and extraction; the output README and logs identify local-override provenance |
| `COPILOT_CLI_SCHEMA_OUTPUT` | Write to an isolated output directory instead of replacing `schemas/` | The path must not already exist; relative paths are normalized before creation. Only the fixed default `schemas/` destination is replaced |

Temporary-directory cleanup failures are reported as warnings on standard
error, including the path and exception type. They do not replace the fetch
result or its primary failure. A create-only output still fails if the path
appears after validation; the final move never nests the prepared schemas under
that directory.

The fetcher bounds every external artifact before parsing it: checksum
manifests may be at most 1 MiB, release archives 256 MiB, archive listings
1 MiB and 4,096 entries, package metadata 1 MiB, each schema 32 MiB, and all
extracted schemas together 256 MiB. Archive downloads stream through a
write-bounded output that never writes past the configured limit, while
`curl`'s file-size limit rejects known oversized responses earlier. Failed or
interrupted downloads terminate and reap the `curl` process tree and remove
the partial destination. Transient curl failures retry as separate attempts
only after that partial destination is removed, so bytes from failed attempts
cannot prefix a later successful response. Local overrides are copied into the
private verified snapshot through the same kind of bounded stream. Download,
archive listing, and extraction commands cap diagnostic standard error at
1 MiB; archive commands must finish within 300 seconds. Standard-output or
standard-error overflow and timeout paths gracefully terminate the process
tree, forcibly terminate non-cooperative processes, and reap them before the
fetch fails.

## Workflows

### Local development

After editing the generator or bumping the pinned schema version:

```bash
bb codegen
git diff src/github/copilot_sdk/generated/   # review changes
bb test                                       # ensure no regressions
```

### Bumping the upstream schema version

```bash
: "${COPILOT_SCHEMA_VERSION:?Set COPILOT_SCHEMA_VERSION to the target release}"
printf '%s\n' "$COPILOT_SCHEMA_VERSION" > .copilot-schema-version
bb schemas:fetch        # downloads the new version
bb codegen              # regenerate Clojure
git diff                # review the schema diff and the generated diff
bb test                 # full test suite
```

Commit `.copilot-schema-version`, `schemas/`, and the regenerated
files together.

### Detecting drift in CI

The `Codegen Check` workflow runs on every PR that touches `schemas/`,
`script/codegen/`, `src/github/copilot_sdk/generated/`, or
`.copilot-schema-version`. It runs `bb codegen` and fails if `git diff
src/github/copilot_sdk/generated/` is non-empty. It also asserts the generated
namespace loads cleanly.

## Translation rules

Currently supported JSON Schema → spec mappings:

| Schema construct      | Spec form                                  |
|-----------------------|--------------------------------------------|
| `string`              | `string?`                                  |
| `string` + `enum`     | `#{"a" "b" ...}` (set literal)             |
| `string` + `const`    | `#{"x"}`                                   |
| `integer`             | `integer?`                                 |
| `number`              | Finite JSON number predicate               |
| `boolean`             | `boolean?`                                 |
| `null`                | `nil?`                                     |
| `array`               | `(s/coll-of <items> :kind vector?)`         |
| `object` w/ properties| Recursive property validation; required and closed-key checks |
| Schema-valued `additionalProperties` | Recursive validation of dictionary values |
| Object `not: {required: [...]}` | Reject objects containing every listed key |
| `x-opaque-json`        | Recursive JSON validation and exact key preservation |
| `anyOf` (incl. `null`)| `(s/or ...)` or `(s/nilable ...)`          |
| `$ref`                | resolved (single-pass)                     |
| anything else         | `any?`                                    |

The generator emits `(s/keys :req-un [...] :opt-un [...])` for top-level
`data` payloads and event envelopes. Nested objects use structural predicates;
referenced object shapes are registered once and reused. Unsupported object
negation forms fail generation rather than silently dropping the constraint.
Opaque dictionary values remain opaque when their schema is referenced with
`$ref`, so both their field names and nested JSON keys survive live and history
conversion unchanged.

Oversized registered object shapes are split into bounded, named parts without
losing per-property validation errors. Part identifiers use a `.shape-parts`
suffix on the generated spec keyword namespace and numeric suffixes on the
shape name. They are registry entries in `event_specs.clj`, not namespaces to
require. The parent combines them with `s/and`, whose lazy references permit
canonical emission before the parts themselves.

The 8000-character source-size guard covers every generated top-level form;
automatic splitting covers only registered object shapes. Large leaf unions,
event-data specs, and envelopes require changes in their respective emitters.

Wire keys (`sessionId`, `parentId`, ...) are converted to kebab-case
(`session-id`, `parent-id`) before being emitted as spec keywords. This matches
the convention enforced at runtime by `util/wire->clj`.

## Why generated specs are strict

Generated leaf specs are inferred from the upstream JSON types — for example,
`version` is `number?` because `session-events.schema.json` declares it as
`{"type": "number"}`, even though earlier hand-written specs incorrectly
treated it as `string?`. If you encounter a "looks correct but spec rejects"
case in tests, treat the generated spec as canonical and reconcile the test or
the calling code.

## Wire vs idiom: the three-tier architecture (IMPORTANT)

The Clojure SDK exposes a deliberately Clojure-idiomatic API: timestamps are
`java.time.Instant`, enums are keywords, sets are sets. The wire is just JSON
strings and numbers. The codegen pipeline does **not** flatten these — it
reinforces the separation:

```
WIRE SHAPE          ->  COERCION         ->  IDIOM SHAPE
(generated specs)       (generated +          (hand-curated specs)
ISO strings,            curated table)         Instants, keywords, sets,
raw enum strings,                              kebab-case maps
```

| Layer | Source of truth | Drift-proof? | Caller-facing? |
|---|---|---|---|
| Wire (`github.copilot-sdk.generated.event-specs`) | upstream JSON Schema (auto) | ✅ yes | ❌ never |
| Coercion (`github.copilot-sdk.generated.coerce`)   | `coercions.edn` (auto)        | ✅ yes | ❌ internal |
| Idiom (`copilot.sdk.specs`)                 | hand-curated, deliberately Clojure-native | curator-reviewed | ✅ yes |

### Policy for contributors

1. **Generated wire specs are NEVER re-exported as idiom specs.** They validate
   raw post-`wire->clj` shape — they exist to detect drift against upstream,
   not to replace the public API surface.

2. **The Clojure-idiomatic API is preserved by the hand-written specs in
   `specs.clj`.** Use `Instant` for timestamps, keywords for enums, sets where
   sets make sense. These are the contract callers see.

3. **Adding a richer idiom spec (Instant, keyword, set) requires a coercion
   entry.** The drift-audit test
   (`test/github/copilot_sdk/codegen_test.clj :: hand-written-specs-agree-with-generated`)
   enforces this — adding a hand-written idiom spec without a matching
   coercion entry will fail the test by leaving an unregistered "drift" field.

4. **Bumping the pinned schema version requires reviewing the diff in BOTH the
   generated specs and the coercion table.** New schema properties default to
   passthrough (wire == idiom). If you want a richer Clojure type for a new
   property, add a deliberate coercion entry.

5. **The cross-validation test (`test/github/copilot_sdk/codegen_test.clj`)
   guarantees consistency.** It validates wire fixtures against generated wire
   specs, then asserts post-coercion values validate against idiom specs.

This is what makes "schema-driven" compatible with "Clojure-native" — the
schema governs the wire, the coercion governs the bridge, and the curator
governs the API.

## What is NOT generated (yet)

- RPC method names and `*Params`/`*Result` specs. The pinned `api.schema.json`
  and `runtime-contracts.schema.json` describe wire shapes, including options
  for opening sessions. Do not generate a public wrapper for every runtime
  method; the stable in-process SDK sets the scope.
- The wire-key registry in `util.clj`. The current camel↔kebab conversion via
  `camel-snake-kebab` is deterministic for every key in the events schema, so
  generating a static registry is unnecessary until non-roundtripping keys
  appear (likely with the API schema's snake_case fields).

## See also

- [`AGENTS.md`](https://github.com/copilot-community-sdk/copilot-sdk-clojure/blob/main/AGENTS.md) — guidelines for AI agents (regeneration workflow)
- [`JAVA_SDK_COMPARISON.md`](https://github.com/copilot-community-sdk/copilot-sdk-clojure/blob/main/JAVA_SDK_COMPARISON.md) — analysis of the Java SDK's
  codegen pipeline that motivated this approach
- [`script/codegen/`](https://github.com/copilot-community-sdk/copilot-sdk-clojure/tree/main/script/codegen) — generator source
- [`.copilot-schema-version`](https://github.com/copilot-community-sdk/copilot-sdk-clojure/blob/main/.copilot-schema-version) — pinned upstream version
