---
"jpm": minor
---

`jpm build` and `jpm test` are several times faster in workspaces: modules that do not need each other are compiled at the same time and share JVMs, a change to a module recompiles only the sources of other modules that see it, and an annotation processor that a module never uses no longer makes each compile a full one. `jpm build` now prints the modules it compiled before those it packaged
