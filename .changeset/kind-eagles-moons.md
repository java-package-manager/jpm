---
"jpm": patch
---

Several jpm processes in one project at the same time, such as `jpm test` and `jpm check`, no longer break each other's build output: one builds while the others wait, then use what it built
