# Roadmap

What is still to come for jpm, in this order. An item is removed in the commit that finishes it; what has
shipped is in [CHANGELOG.md](cli/CHANGELOG.md) and [docs/](docs). jpm-format and jpm-intellij have roadmaps of
their own (*Other projects*).

## Improvements

- [ ] `jpm audit` should print a more readable output

## Fixes

- [ ] Extensions installed in both global and project scopes collide
      > error: `jpm maven-publish` is a command of both java-package-manager/maven-publish and java-package-manager/maven-publish, so they cannot be installed together
- [ ] **Tab completion for `jvm`:** completing the `jvm` command (`jvm use`, `jvm current`, `jvm exec`
      and their arguments) does not work.
- [ ] **`jpm init <name>` creates a folder:** with a name, `jpm init` always creates the project in a new
      folder of that name (`jpm init hello-world` in `~` creates `~/hello-world`), instead of a project named
      `hello-world` in the current folder.
- [ ] **Debug headers with `jvm install`:** `jvm install` also downloads the JDK's debug headers (debug
      symbols), so native debuggers and profilers can resolve the JDK's own frames.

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
