# AGENTS.md

Facts for AI agents working on jpm. The reasons behind them are in [CONTRIBUTING.md](CONTRIBUTING.md) and
[docs/adr](docs/adr); what to work on next is in [ROADMAP.md](ROADMAP.md).

## Commands

| What | Command |
|---|---|
| First build | `./bootstrap.sh` |
| Build | `bin/jpm build` |
| All local checks (run before saying a change is done) | `bin/check` |
| Format the sources (jpm-format; `jpm check` in `bin/check` fails on unformatted code and lint findings) | `bin/jpm format` |
| Unit and end-to-end tests | `bin/jpm test --exclude-tag live` |
| One test class | `bin/jpm test dev.jpm.build.BuildTest` |
| One test method | `bin/jpm test 'dev.jpm.e2e.EndToEndTest#workspace(java.nio.file.Path)'` |
| Rewrite end-to-end transcripts | `JPM_UPDATE_EXPECTED=1 bin/jpm test dev.jpm.e2e.EndToEndTest` |
| Reproducible build check (CI runs it) | `checks/reproducible.sh` |
| Ratchets | `java checks/Ratchets.java` (`--list <name>` shows the hits, `--update` lowers baselines) |
| Comments in a file | `java checks/Comments.java list <path>` |
| Update the SPDX license list | `python3 schema/spdx.py` (writes `spdx-licenses.json` and the schema's ids; CI opens a pull request weekly when SPDX has a new list) |
| Native binary | `bin/jpm build --native` (`cli/dist/jpm`) |

If `java` on PATH is jpm's shim and `bin/jpm` fails, set `JAVA_HOME` to a JDK 21.

## Where things live

- `api/`: the public API module (`dev.jpm.api`, `module-info.java` exports only it). `cli/`: jpm itself.
- `cli/src/dev/jpm/cli`: `Main`; `cli/src/dev/jpm/cli/impl`: one class per command (`*Command`), the registry `Commands` (the source of `jpm help`, the table in `docs/commands.md` and completions), shims, upgrade.
- Every area has its internal API in `dev.jpm.<area>` and its implementations in `dev.jpm.<area>.impl`.
- `cli/src/dev/jpm/resolve`: dependency resolution and `project.lock`. `cli/src/dev/jpm/maven`: repositories, POMs.
- `cli/src/dev/jpm/build`: compiling, jars, bundles, patches, scripts, the test runner.
- `cli/src/dev/jpm/toolchain`: finding and installing JDKs. `cli/src/dev/jpm/importer`: Maven and Gradle import.
- `api/src/dev/jpm/api/log`: all console output (`Log`, part of the public API for extensions). `cli/src/dev/jpm/util`: files, processes, HTTP, `JpmException`.
- `cli/src/assets/dev/jpm/project.schema.json`: the manifest schema; `schema/examples` must stay valid/invalid.
- `cli/test/dev/jpm/<area>`: unit tests. `cli/test/dev/jpm/testing`: shared helpers (`JpmHome`, `TestRepo`).
- `cli/test/dev/jpm/e2e`: end-to-end tests of the binary, run on the projects in the top-level `fixtures/`
  and compared with the transcripts in `fixtures/expected/` (see `fixtures/README.md`).
- `docs/adr`: decisions. `checks/`: ratchets, coverage, the comment tool.

## Rules that must not be broken

- No dependencies in jpm: the JDK only.
- No `//` or `/* */` comments in `api/` or `cli/` sources and tests (jpm-format's `NonJavadocComment` in `jpm check` reports them). Put decisions in `docs/adr`; Javadoc is fine on API.
- No `System.out`/`System.err` or `printStackTrace` outside `dev.jpm.api.log.Log` (`Log.stackTraceText` formats a stack trace).
- jpm never parses `.java`/`.kt` sources itself.
- Tests never use the network unless tagged `@Tag("live")`, and never touch `~/.jpm`.
- No implementation class (`dev.jpm.<area>.impl`) is used from another area (the `impl-across-areas` ratchet reads the compiled classes), and implementations have no Javadoc.
- Ratchet baselines in `checks/ratchets.properties` never go up.
- An end-to-end transcript in `fixtures/expected/` changes only for an intended behavior change, which the
  commit message names.
- Do not push, tag, or file issues without being asked. Work on a local branch and merge it into `main`.
- A commit whose files cannot affect the build, tests or a release (in practice Markdown: `ROADMAP.md`, `AGENTS.md`,
  ADRs, most of `docs/`) ends its subject with `[ci skip]`, so that pushing it starts no CI run. Not for:
  - `.changeset/*.md` and `CHANGELOG.md`, which releases are made from
  - `docs/commands.md`, `docs/manifest.md` and `docs/extensions.md`, which tests read
  - a push that also has other commits: GitHub reads only the last commit's message and would skip CI for all of them

## Done means

1. `bin/check` passes.
2. Behavior changes have tests: a unit test, and an end-to-end scenario for anything a user sees.
3. User-facing changes are in `docs/` (the page for the topic; `docs/environment.md` for environment
   variables), and in `cli/src/assets/dev/jpm/project.schema.json` for manifest fields. `docs/commands.md`
   and the field reference in `docs/manifest.md` are generated: `JPM_UPDATE_EXPECTED=1 bin/jpm test
   dev.jpm.cli.impl.CommandsTest dev.jpm.DocsTest` rewrites them. `README.md` is the short version for users.
4. The roadmap item is removed from `ROADMAP.md` if the change finishes it.
5. The commit message says what changed and why, and ends with the attribution line if one is asked for.
6. A change users notice has a changeset: `jpm changeset add --module jpm --patch -m "..."` (`--minor` for a
   feature, `--major` for a breaking change), committed with it. Never edit `"version"` or `CHANGELOG.md`
   by hand; the Version packages pull request does.
