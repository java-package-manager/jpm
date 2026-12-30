---
"jpm": patch
---

`jpm api` answers `project/classpaths` and `project/kotlin` from the last `project/load` as long as no `project.jsonc` or `project.lock` changed, instead of resolving again
