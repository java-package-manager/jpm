---
"jpm": minor
---

Breaking: `jpm outdated` is gone. `jpm update --check` reports what a project would update, extensions included: each dependency and extension with a newer version within its range, and a newer one outside it with the `jpm update --latest` that moves to it, as `jpm update -g --check` does for global extensions. It takes names and keys like `jpm update` and changes nothing
