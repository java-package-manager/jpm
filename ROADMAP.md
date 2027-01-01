# Roadmap

What is still to come for jpm, in this order. An item is removed in the commit that finishes it; what has
shipped is in [CHANGELOG.md](cli/CHANGELOG.md) and [docs/](docs). jpm-format and jpm-intellij have roadmaps of
their own (*Other projects*).

## Documentation

- [ ] A docs site built from `docs/` (optional, once `docs/` has been stable for a release).

## Extensions

- [ ] `ext:` dependencies come from the extensions the project declares in `"extensions"`, at the version in
      `project.lock`, instead of only from global ones: a clone and CI build without `jpm add -g`.
- [ ] Resolve `ext:` dependencies in parallel: `ExtensionDeps` runs one extension process at a time, under one lock for
      all of them, so a workspace with many Minecraft versions from mc-build makes them one by one.

## Other projects

- jpm-format: [ROADMAP.md](https://github.com/java-package-manager/jpm-format/blob/main/ROADMAP.md)
  (IntelliJ parity in formatting and lint, the native binary).
- jpm-intellij: [ROADMAP.md](https://github.com/java-package-manager/jpm-intellij/blob/main/ROADMAP.md).

## Last: Renovate

- [ ] A native Renovate manager for `project.jsonc` (Maven coordinates, `github:` dependencies, Gradle
      plugins, `"java"`) that keeps comments and formatting and updates `project.lock` with `jpm install`,
      contributed upstream, used on the jpm repositories, and documented as the supported way to keep jpm
      projects up to date. No regex-manager preset in between. It comes after everything above.
