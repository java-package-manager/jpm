# Roadmap

What is still to come for jpm, in this order. An item is removed in the commit that finishes it; what has
shipped is in [CHANGELOG.md](cli/CHANGELOG.md) and [docs/](docs). jpm-format and jpm-intellij have roadmaps of
their own (*Other projects*).

## Updates

- [ ] Fix: `jpm update [extension]` does not change the version. `jpm update --latest` leaves
      `"github:java-package-manager/jpm-format": "0.6.0"` at 0.6.0 when 0.7.0 is out.
- [ ] `jpm update extensions (--latest|--check)` updates only the project's extensions, not its
      dependencies.
- [ ] Remove `jpm outdated` in favor of `--check`: `jpm update --check` reports what a project would update,
      as `jpm update -g --check` already does for global extensions.

## jpm version per project

- [ ] Pin jpm's version in `project.jsonc`, e.g. `"jpm": "0.6.0"` (`"version"` is the project's own version).
      jpm installs that version into a global version cache under `~/.jpm` and runs it for the project,
      as `"java"` does for the JDK, and `setup-jpm` in CI selects the pinned version.

## Extension settings

- [ ] Remove extension settings from `project.jsonc`: `"extensions"` holds only extension coordinates
      (`"github:java-package-manager/jpm-publish": "^0.2"`), and every extension reads its settings from its
      own files. jpm-format already does; jpm-publish still reads `"extensions": { "publish": { ... } }` and
      moves to a file of its own. Any key in `"extensions"` that is not a coordinate is an error, with no
      warning first and no backwards compatibility: the schema drops `publish` and the plain-name settings,
      and `docs/extensions.md` loses them.

## Windows

The end-to-end sessions run on Windows in CI, on the JVM and on the native binary (paths normalized to `/`).
Still skipped there:

- [ ] The Git and extension scenarios, which use `file://` Git bases.
- [ ] Scripts in sh syntax.
- [ ] Then the full test suite on Windows in CI, green, not only the native smoke test.

## Build

- [ ] Kotlin Multiplatform builds with targets other than the JVM.
- [ ] **Reproducible builds:** the same sources and `project.lock` give byte-identical outputs on any
      machine, not only jars: bundles, published artifacts and their POMs and checksums. CI builds twice
      and compares the outputs.
- [ ] **Incremental builds for Java and Kotlin:** only what changed is recompiled, also for modules
      with annotation processors or a `module-info.java` (today javac then compiles every source, see
      [ADR 0003](docs/adr/0003-incremental-builds.md)) and for Kotlin modules that mix in Java (today
      kotlinc then compiles everything).

## Errors and supply chain

- [ ] **Actionable errors:** every error says what went wrong, where (file and line for manifest
      errors), and what to do next; no stack traces unless `--verbose`.

## Tests

- [ ] Audit the test classes one by one: remove tests that only check implementation details, repeat other
      tests, or exist for a bug in code that no longer exists, and merge grab-bag tests into the tests of the
      feature they cover.

## Documentation

- [ ] A docs site built from `docs/` (optional, once `docs/` has been stable for a release).

## Other projects

- jpm-format: [ROADMAP.md](https://github.com/java-package-manager/jpm-format/blob/main/ROADMAP.md)
  (IntelliJ parity in formatting and lint, the native binary).
- jpm-intellij: [ROADMAP.md](https://github.com/java-package-manager/jpm-intellij/blob/main/ROADMAP.md).

## Last: Renovate

- [ ] A native Renovate manager for `project.jsonc` (Maven coordinates, `github:` dependencies, Gradle
      plugins, `"java"`) that keeps comments and formatting and updates `project.lock` with `jpm install`,
      contributed upstream, used on the jpm repositories, and documented as the supported way to keep jpm
      projects up to date. No regex-manager preset in between. It comes after everything above.
