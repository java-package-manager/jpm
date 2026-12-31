---
"jpm": minor
---

`project.lock` locks what Git dependencies are built with, and the repository each of those packages is in, so a first build searches no repository for them. `jpm install` does not write an up-to-date lock. `jpm add` and `jpm update` fail when they cannot lock all of it.
