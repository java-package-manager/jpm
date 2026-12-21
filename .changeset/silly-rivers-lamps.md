---
"jpm": patch
---

`jpm build` says `Unchanged dist/app-1.0.0.jar` when there was nothing to do, instead of nothing, and `jpm test` in a workspace ends with the modules whose tests failed and the command that runs just those again.
