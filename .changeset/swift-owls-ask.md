---
"jpm": minor
---

`jpm update` and `jpm update --check` ask only the server a package is locked from, with every listed repository on it, which is much faster in projects with many repositories. `jpm update <dep>` and `--latest` still ask all of them.
