# Roadmap

What is still to come for jpm, in this order. An item is removed in the commit that finishes it; what has
shipped is in [CHANGELOG.md](cli/CHANGELOG.md) and [docs/](docs). jpm-format and jpm-intellij have roadmaps of
their own (*Other projects*).

- [ ] warn when an unnamed but used dependency isnt marked as required in a module info
- [ ] warn for undefined variables in licenses (e.g.: {year} {project} {name of author} {fullname})
- [ ] provide own lsp for jpm where extensions can hook into and provide their own lsp endpoints (specifically for jpm-format)
- [ ] tell the user when `jpm license <license>` changed nothing
- [ ] workspace dependencies show as unknown when resolving from submodules
- [ ] reproducible dependency resolution (e.g.: two modules that depend on another require the same dep and target 26.4+ which resolves to a release candidate and is therefore not stable, they should still be able to compile since both resolve the same version)
- [ ] update handling seems quite inconsistent

      ❯ jpm update
         Resolving dependencies
          Fetching https://github.com/java-package-manager/jpm-changeset.git
          Fetching https://github.com/java-package-manager/jpm-format.git
          Fetching https://github.com/java-package-manager/maven-publish.git
          Fetching https://github.com/java-package-manager/mc-publish.git
           Updated io.papermc.paper:paper-api 26.4.1.build.76-alpha -> 26.4.1.build.75-alpha
            Locked project.lock: 1 updated

## Build

- [ ] **Reproducible builds:** the same sources and `project.lock` give byte-identical outputs on any
      machine, not only jars: bundles, published artifacts and their POMs and checksums. CI builds twice
      and compares the outputs.
- [ ] **Incremental builds for Java and Kotlin:** only what changed is recompiled, also for modules
      with annotation processors or a `module-info.java` (today javac then compiles every source, see
      [ADR 0003](docs/adr/0003-incremental-builds.md)) and for Kotlin modules that mix in Java (today
      kotlinc then compiles everything).
- [ ] when the project.jsonc hash changes (or any config for any extension that opts into it)
      after jpm builds the project, it should recommend cleaning the cache so no change goes unapplied unnoticed
- [ ] add project.jsonc option to rename the artifact base name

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
