# 0029. Versions of dev dependencies per workspace module

Status: accepted

## Context

A workspace resolves one graph and one version per package, so its modules compile and run against the same
libraries. Plugins for a platform often have a module per version of another plugin they integrate with
(`fancy-holograms-v2`, `fancy-holograms-v3`): each compiles against one version, as a `dev` dependency, and the
server provides the one that is installed. With one graph, no version satisfies both modules and resolution fails.
`"isolated": true` gives a module its own graph, but nothing can depend on an isolated module and it cannot depend
on workspace modules, and the plugin module depends on both.

## Decision

- **Only dev dependencies that are not `"api"`.** They are on that module's compile classpath only: never on another
  module's (an `"api"` one is) and never at run time, so a different version in each module changes nothing that
  ships.
- **Only when the shared graph has no version for them.** Resolution first tries one graph. When no version of a
  package satisfies every request, the modules whose own dev dependencies lead to it leave those dependencies out of
  the shared graph and resolve them on their own (`Graph.ownDev`, `"dev"` in `project.lock`, by module), and the rest
  is resolved again. Workspaces that resolve today resolve as before, and the lockfile does not change for them.
- **Narrow.** Only the dev dependencies that lead to the conflict move out, and their own resolution prefers the
  shared versions, so the rest of a module's dev dependencies (the platform's API) stay shared.
- **Never for a package that ships.** When any module has the package on its runtime classpath, a module compiled
  against another version would fail at run time, so the conflict stays an error, with a hint that says why.
- **A module's classpaths come from its own view:** the shared graph with its own versions laid over it
  (`Graph.forModule`). The builder for such a module is its own (`Builder.forModule`), and compiling a workspace
  dependency always goes to the builder that owns that module.

## Consequences

`jpm why` and `jpm info` read each module's view, so they show a version per module. A conflict among runtime
dependencies still fails, as do conflicts that come through `"api"` dev dependencies.
