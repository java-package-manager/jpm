# Roadmap

What is still to come for jpm, in this order. An item is removed in the commit that finishes it; what has
shipped is in [CHANGELOG.md](cli/CHANGELOG.md) and [docs/](docs). jpm-format and jpm-intellij have roadmaps of
their own (*Other projects*).

- [ ] Minify with exclude mode and include mode
      include: only minify a list of defined packages or dependencies
      exclude: minify everything possible except for defined packages or deps (default)
- [ ] Fail with a clear error when consuming deps with newer targets

## Fixes

- [ ] Submodule does not read its own repositories, only the repos defined in root (marked as fixme in root project.jsonc of ../protect)
- [ ] **`bin/jvm` runs as `jpm` behind jpm's java shim:** the development launcher sets `JPM_AS=jvm` and
      starts `java`; when that `java` is jpm's shim (`~/.jpm/bin/java`), the installed jpm handles the call
      itself and `bin/jvm --version` prints `jpm …`. The installed native `jvm` is not affected; setting
      `JAVA_HOME` to a real JDK works around it.
- [ ] transitive module dependencies are flagged as unused deps (run "jpm check" in ../i18n, it warns about slf4j-simple not being used even though it is required for compilation)

## Extensions

- [ ] **Native binaries of extensions from GitHub releases:** jpm builds every extension from its Git tag and
      runs a `"run"` of `java:<class>` on a JVM, and a prebuilt binary only when it is in the repository
      (`{os}`, `{arch}`). When the tag's GitHub release has a binary for the platform, jpm downloads it, checks it
      against the release's `SHA256SUMS` (as `jpm upgrade` does for jpm), and runs it with `JPM_JAVA_HOME` (the
      extension's JDK) and the classpath it builds today (jpm-format reads it as `JPM_FORMAT_CLASSPATH`, for
      what still runs on a JVM); without one it builds from source as now. jpm-format's binary works
      (java-package-manager/jpm-format#50) and becomes the default this way.

## Build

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
- [ ] **Helpful messages everywhere:** revamp every user-facing message, not only errors, to be more
      informative: progress while tests run (per test, today the bar counts modules and hides while the
      test JVM prints); what jpm is doing and why when it takes a while; summaries that say what changed
      and what to run next.

## Tests

- [ ] Audit the test classes one by one: remove tests that only check implementation details, repeat other
      tests, or exist for a bug in code that no longer exists, and merge grab-bag tests into the tests of the
      feature they cover.

## Kotlin Multiplatform

- [ ] Kotlin Multiplatform builds with targets other than the JVM.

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
