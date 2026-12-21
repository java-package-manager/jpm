# Roadmap

What is still to come for jpm, in this order. An item is removed in the commit that finishes it; what has
shipped is in [CHANGELOG.md](cli/CHANGELOG.md) and [docs/](docs). jpm-format and jpm-intellij have roadmaps of
their own (*Other projects*).

## Build

- [ ] **Reproducible builds:** CI builds twice and compares jars, bundles and published artifacts, also
      across Linux and macOS. Still to come: the contents of javadoc jars compared across platforms, not only
      between two builds (their bytes depend on each JDK's zlib); Windows, whose checkout converts line
      endings; and jars that do not depend on which build of a Java version compresses them (JDKs of the same
      version come with different zlibs).
- [ ] **Incremental builds for Java and Kotlin:** only what changed is recompiled, also for modules
      with annotation processors or a `module-info.java` (today javac then compiles every source, see
      [ADR 0003](docs/adr/0003-incremental-builds.md)) and for Kotlin modules that mix in Java (today
      kotlinc then compiles everything).

## Tests

- [ ] Finish the audit of the test classes: remove tests that only check implementation details, repeat other
      tests, or exist for a bug in code that no longer exists, and merge grab-bag tests into the tests of the
      feature they cover. Left: `BuildTest` (a grab-bag of env files, defines and the compiler),
      `ArtifactNameTest`, `ConfigRecordTest`, `EndToEndTest`, `LicensesTest`, `LockfileConflictTest`,
      `LogTest`, `ManifestChangeTest`, `ModuleRequiresTest`, `ModulesTest`, `PinnedJpmTest`,
      `ProjectExtensionsTest`, `ReproducibleBuildTest`, `TransientFailureTest`, `WorkspaceInheritanceTest`.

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
