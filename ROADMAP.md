# Roadmap

What is still to come for jpm, in this order. An item is removed in the commit that finishes it; what has
shipped is in [CHANGELOG.md](cli/CHANGELOG.md) and [docs/](docs). jpm-format and jpm-intellij have roadmaps of
their own (*Other projects*).

## Build

- [ ] **Reproducible builds:** jpm-publish writes sources and javadoc jars with the JDK's zlib; it can use
      `dev.jpm.api.archive.JarWriter` once a jpm-api with it is released, so those do not depend on the JDK either.

## Kotlin Multiplatform

- [ ] Publishing multiplatform libraries: a publication for each target, the metadata of the shared code, and the
      `.module` file that names them. It needs jpm-publish to take more than a module's jar.
- [ ] Bindings to C libraries (cinterop) from `.def` files, for the native targets.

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
