# Development

Collet is a Clojure CLI workspace resolved by Kmono 4.12.3. Shared root-only
`tools.build` behavior lives under `build/`, reusable unpublished test fixtures
live in `test-fixtures/`, and each public or deployable package declares its
artifact contract in its own `deps.edn` under `:collet/artifact`.

For actions that read, transform or write datasets, see the
[batch streaming developer guide](batch-streaming.md). It covers cursor
lifetimes, schema propagation, memory budgets and cross-package tests.

## Prerequisites

- JDK 25 or newer. CI runs on JDK 25. Java 25 is the new minimum supported
  version, which is a compatibility break from previous releases.
- Clojure CLI.
- Babashka.
- Node.js 22 and npm for the bundled Workbench in `collet-app`.
- zprint is pinned by the repository and runs through `bb fmt:check` and
  `bb fmt:fix`; no standalone formatter installation is required.
- `clj-paren-repair` for the agent Clojure workflow.
- `clj-nrepl-eval` is the preferred eval client; the repository includes a
  Babashka fallback when it is unavailable.
- Docker for PostgreSQL, MySQL, LocalStack, application/CLI startup, and image
  integration tests.

The workspace pins Kmono and its CLI to 4.12.3, Kaven to 1.0.0, and
`tools.build` to 0.10.14.

The root `:dev` alias loads the patched LLM SDK from a pinned GitHub commit.
Run `bb dev:llm-sdk` to prepare the local Maven snapshot before LLM package
tests, Workbench catalogue generation, or artifact builds that use the LLM
package. See [the SDK release gate](./llm-and-sparql.md#sdk-development-dependency).

## Source and published dependencies

Internal dependencies in the root and package `deps.edn` files are top-level
`:local/root` entries. They make a checkout immediately editable and ensure tests
and uberjars use the source currently on disk. Kmono resolves the package graph and
replaces each internal local root with that package's exact Maven coordinate and
version only when a publishable POM is generated. A generated POM therefore never
contains `:local/root`, and an external consumer continues to use ordinary
`:mvn/version` dependencies.

Do not edit generated POMs or introduce internal Maven pins into source `deps.edn`
files. Versions are derived from package tags; there is no source version file,
manual version-bump command, or supported `bb version` task.

A genuinely new package may declare `:initial-release? true` in its artifact
contract to use the workspace bootstrap version before its first tag exists.
Add `:initial-version "0.3.0"` to start at another version.
Once tagged, ordinary Kmono version resolution takes precedence. An untagged
existing package without this declaration remains an error. This declaration
does not create a tag or publish an artifact.

## Repository commands

Run build, workspace, verification, and release commands from the repository root:

| Command | Behavior |
|---|---|
| `clojure -M:dev:nrepl` | Starts a loopback-only worktree nREPL with project-scoped reload tooling. |
| `bb fmt:check [--file <path>] [--root <path>]` | Checks Clojure and EDN formatting using `.zprint.edn`; defaults to the repository. |
| `bb fmt:fix [--file <path>] [--root <path>]` | Formats Clojure and EDN files in place; defaults to the repository. |
| `bb kmono query` | Prints Kmono's resolved package graph. Additional Kmono query arguments may follow. |
| `bb test:unit` | Runs build-tool tests once and every package in a separate JVM, excluding `^:integration` tests; Docker is not required. |
| `bb test:integration` | Builds app/CLI outputs, then runs only integration tests in integration-bearing packages; Docker is required. |
| `bb test` | Runs the complete unit and integration suite; Docker is intentionally required. |
| `bb test:module <module>` | Runs one package's complete `:test` alias in its own JVM; Docker may be required. Cognitect test-runner options may follow the module. |
| `bb workbench:prepare` | Writes generated action catalogues and the compatibility manifest under the ignored `target/workbench-knowledge/`. Run before source startup and regenerate and restart after action metadata or package versions change. |
| `bb build [module]` | Builds one package and its dependencies, or every package, in dependency order. |
| `bb install [module]` | Installs one publishable package and its dependencies, or all publishable packages, into the local Maven repository. |
| `bb verify` | Builds artifacts and checks their public POM coordinates/internal dependency versions, namespace entries, executable entrypoints, CLI archive layout/modes, and Vega golden output. |
| `bb release:plan` | Prints the read-only independent-version plan for every changed package. |
| `bb release` | Tests, verifies, builds, publishes, and tags every changed package. |

Package selectors are directory names such as `collet-core`,
`collet-action-http`, `collet-actions`, `collet-app`, and `collet-cli`. Package-local
`clojure -M:test` remains useful while developing one module; the table above is the
supported repository orchestration contract.

`action/defaction` accepts the same declaration as `defn` and registers the
function under its qualified name as a keyword. Supply `::action/type` in the
attribute map to use a different action type. Use `::action/multifn` for a
lifecycle hook such as `action/prep`. With `::action/factory? true`, the
function receives the action spec and returns the runtime handler.

The build reads the function Var's docstring, Malli schema, and
`::action/catalogue` metadata in the package's `:catalogue-namespaces`.
Registrations with `::action/catalogue` supply one entry per action type.
The macro preserves literal catalogue maps as EDN data. Use an expression
such as `(assoc {...} :params-schema schema)` to compute a catalogue map.
The generator adds the action type to each example and writes the catalogue
resources for the package and Workbench JARs.

Always invoke the formatter through `bb fmt:check` or `bb fmt:fix`. This uses
the pinned Clojure formatter even on macOS, where `/usr/bin/zprint` is an
unrelated system diagnostic command. Editor integrations should invoke
`fmt:fix` rather than clojure-lsp formatting, which is cljfmt-based.

Agent-driven Clojure work is REPL-first. See the
[REPL workflow](./repl-workflow.md) for worktree isolation, port discovery,
evaluation clients, project-scoped `(user/reload)`, parenthesis repair, and
sandbox recovery.

## Build outputs

Library packages produce `target/<artifact>-<version>.jar` with Clojure sources,
runtime resources, `LICENSE`, Maven metadata, and a publishable POM.
In addition:

- `bb build collet-app` preserves `collet-app/target/collet.jar` and main namespace
  `collet.main`.
- `bb build collet-cli` preserves `collet-cli/target/collet.pod.jar`, main namespace
  `pod.collet.core`, and `collet-cli/target/collet-cli.tar.gz`.
- `docker build -f collet-app/Dockerfile -t collet .` builds the runtime image from
  the repository-root context. Release images must also receive the exact app/core
  versions and revision described in the [deployment guide](../collet-app/deploy.md).

Build outputs and tests use package-local `target` and temporary directories. Tests
create and remove their own fixtures; no pre-existing `tmp` directory is required.

## Branch names

Create branches from an up-to-date `main` using this form:

```text
<kind>/<issue-number>-<short-description>
```

Use lowercase kebab-case and keep the description short enough to scan in GitHub.
Use one of these kinds:

| Kind | Use for | Example |
|---|---|---|
| `feature` | New user-visible behavior | `feature/43-modular-action-artifacts` |
| `fix` | Bug fixes | `fix/118-odata-pagination` |
| `docs` | Documentation-only changes | `docs/122-release-recovery` |
| `test` | Test-only changes | `test/96-http-retry` |
| `refactor` | Internal restructuring with no behavior change | `refactor/81-action-registration` |
| `ci` | CI and automation changes | `ci/77-jdk-25-cache` |
| `chore` | Maintenance that does not fit another kind | `chore/update-testcontainers` |

Include the GitHub issue number when the work has one. For small untracked
maintenance, omit only the number, as in `chore/update-testcontainers`. Tool-managed
branches may use the tool's required prefix while keeping the same issue-and-summary
shape, for example `codex/43-deps-modules`.

For example, start issue #43 and publish its branch with:

```bash
git switch main
git pull --ff-only origin main
git switch -c feature/43-modular-action-artifacts
git push -u origin feature/43-modular-action-artifacts
```

Keep one logical change per branch and open its pull request against `main`. Do not
reuse a merged branch for later work; update `main` and create a new branch instead.
The branch kind is for navigation only: Kmono determines release versions from
the resulting Git commit messages, not from the branch name.

### Pull request titles and Kmono versions

When a pull request is squash-merged, its final title becomes the squash commit's
subject and therefore controls Kmono's version calculation. Before merging, edit the
title to describe the release impact. If the repository uses rebase or merge commits
instead, Kmono reads the commit messages that actually land on `main`; the live pull
request title has no special meaning by itself.

Assuming the changed package's latest tag is `1.2.3`, these squash-merge titles
produce the following results:

| Pull request title | Package changes | Kmono result |
|---|---|---|
| `fix: handle an empty HTTP response` | Runtime source or resources | Patch release `1.2.4` |
| `feat: add OAuth bearer-token support` | Runtime source or resources | Minor release `1.3.0` |
| `feat!: replace the pipeline configuration schema` | Breaking runtime/API change | Major release `2.0.0` |
| `docs: explain HTTP authentication` | Markdown only | No release; Markdown is ignored |
| `test: cover retry exhaustion` | Files under `test/` only | No release; test changes are ignored |
| `docs: explain HTTP authentication` | Runtime source also changed | `bb release:plan` fails because the runtime change has no release-producing title |

For a major release, putting `!` before the colon is the clearest title form:
`fix!: remove a deprecated action option`, `feat!: change the pipeline API`, or
`refactor!: replace the action registration contract`. A conventional commit with a
`BREAKING CHANGE:` footer also produces a major release, but that footer must be
present in the final squash commit message; it is not inferred from the pull request
description.

Below `1.0.0`, a breaking change produces a minor release instead, so `0.2.8`
becomes `0.3.0`.

When several release-producing commits have accumulated since a package's latest
tag, the highest change wins. Starting from `1.2.3`, a `fix:` followed by a `feat:`
produces `1.3.0`; adding any `!` or `BREAKING CHANGE:` commit produces `2.0.0`.

Kmono also patches unchanged dependent packages whose generated POMs must point to
the new exact dependency version. For example, if `io.velio/collet-action-lucene` is
at `0.4.1` and a pull request titled `feat: add fuzzy Lucene queries` changes it,
Kmono plans `collet-action-lucene` `0.5.0`. If `io.velio/collet-actions` is at
`0.7.2`, it is automatically planned at `0.7.3` even when that aggregate's source
was untouched. A dependent with its own `feat:` or breaking change receives that
higher bump instead of only the automatic patch.

The first modular release is the exception: when no Kmono package tags exist, every
package is bootstrapped at `0.2.8`. Title-based increments apply after those initial
package tags have been created. Always run `bb release:plan` before merging or
releasing to confirm the exact affected packages and versions.

## How task outputs are published

A task output that another task needs, or that is marked `:keep-state`, is saved
as an artifact. The order matters:

1. Write the payload to a staging directory on the same filesystem as the final
   one.
2. Force it to disk, calculate its checksum and counts, then write the manifest
   and validate both.
3. Move the directory to its final place in one atomic step.
4. Complete the task in the Store, which saves the reference to the artifact.

Only the saved reference makes an output visible to other tasks. A crash before
step 3 can leave staging files. A crash between steps 3 and 4 can leave a
finished artifact that nothing refers to. Neither can be read by a pipeline.
Cleaning them up is tracked in
[#53](https://github.com/velio-io/collet/issues/53).

When a run ends, the Store releases its artifacts first and the files are deleted
afterwards. Artifacts marked `:keep-state` stay until their Context closes. Files
that a pipeline writes to its own destination are never cleaned up.

A retry can run an action again. Actions that change another system must be safe
to repeat.

## Changing a package

Keep runtime implementation and package-specific tests/resources in the owning
directory. Put reusable, unpublished test fixtures in `test-fixtures`. When changing
dependencies or package boundaries:

1. Add or update the owning package's top-level dependency in `deps.edn`. Use
   `:local/root` for another workspace package and `:mvn/version` for an external
   library.
2. Update that package's `:collet/artifact` metadata when its namespaces, kind,
   publishability, main namespace, or exceptional output contract changes.
3. Use a conventional commit that describes a publishable change: `fix:` for a
   patch, `feat:` for a minor, or `!`/`BREAKING CHANGE:` for a major release.
4. Run `bb test:module <module>`, then `bb test:unit`.
5. Run Docker integrations when affected and finish with `bb verify` and
   `bb release:plan`.

Package Markdown, tests, test resources, sample configs, and development files do
not publish. A meaningful package change without a release-producing commit makes
release planning fail with guidance; use the correct conventional commit or
squash-merge PR title rather than assigning a version manually. Root build and CI
files are development-only inputs and do not select package releases. If a root
metadata or packaging change is intended to alter a published artifact, include its
owning package metadata in the same release-producing commit.

See [module migration](./module-migration.md) for artifact boundaries and
[releasing](./releasing.md) for independent versions, publication, and recovery.
