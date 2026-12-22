# Roadmap

What is still to come for jpm, in this order. An item is removed in the commit that finishes it; what has
shipped is in [CHANGELOG.md](cli/CHANGELOG.md) and [docs/](docs). jpm-format and jpm-intellij have roadmaps of
their own (*Other projects*).

## The project's jpm version

- [ ] `jpm update --check` also reports a newer release of the jpm that `"jpm"` in `project.jsonc` pins, next to the
      dependencies and extensions.
- [ ] `"jpm"` takes the same version syntax as a dependency: `latest`, `>=0.35.0`, `~0.20.0`, and so on, not only an
      exact version. [ADR 0020](docs/adr/0020-pinned-jpm-version.md) rules ranges out so that everyone builds with the
      same jpm, so `project.lock` has to pin the version a range resolves to, and the ADR changes with it.
- [ ] `jpm update` moves the pin, as it moves dependencies: within a range, and with `--latest` past it or from an exact
      version (`jpm update --latest jpm`). `jpm upgrade` still changes only the installed jpm, never the project's
      files; when the project pins an older version it says so and names that command.
- [ ] `jpm version` names the installed jpm and the project's, such as `jpm 0.36.0 (this project uses 0.34.0)`. In a
      project with a pin it runs the pinned jpm today, so it shows only that version and suggests `jpm upgrade`, which
      changes nothing when the installed jpm is the newest. When only the project is behind, it suggests
      `jpm update --latest jpm` instead.

## Updating dependencies

- [ ] `jpm update --latest` keeps the syntax a version is written in: `~0.35.0` becomes `~0.36.0`, not `0.36.0`. Today
      Maven dependencies and extensions get the bare version, and Git dependencies always get `^`. An exact version stays
      exact, and `"jpm"` follows the same rule once it takes ranges. It holds for every syntax in
      [dependencies.md](docs/dependencies.md), Maven's and Gradle's included, with the brackets, the bounds' kind and
      the number of parts as written. With 2.3.1 as the newest version:
      - Gradle prefixes and wildcards: `1.+` becomes `2.+`, `1.2.+` becomes `2.3.+`, `1.x` becomes `2.x`
      - ranges with two ends move as a whole: `[1.0,2.0)` becomes `[2.3,3.0)`, `[1.0,2.0[` becomes `[2.3,3.0[`,
        and `>=1.0 <2.0` becomes `>=2.3 <3.0`
      - an upper end that is included becomes the newest version: `(,1.0]` becomes `(,2.3.1]`, `[1.0]` becomes `[2.3.1]`
      - strict versions keep `!!`: `1.2.3!!` becomes `2.3.1!!`
      - a range that already reaches the newest version, such as `[1.5,)` or `+`, stays as it is

## Build

- [ ] **Reproducible builds:** CI builds twice and compares jars, bundles and published artifacts, also
      across Linux and macOS. Still to come: the contents of javadoc jars compared across platforms, not only
      between two builds (their bytes depend on each JDK's zlib); Windows, whose checkout converts line
      endings; and jars that do not depend on which build of a Java version compresses them (JDKs of the same
      version come with different zlibs).

## Kotlin Multiplatform

- [ ] Kotlin Multiplatform for WebAssembly and native targets, as further `kotlin.targets`.
- [ ] Kotlin/JS: running tests, installing the npm packages of klibs, and publishing multiplatform libraries.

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
