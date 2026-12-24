---
"jpm": minor
---

The project's jpm: `"jpm"` in `project.jsonc` takes a range such as `~0.37.0` or `latest`, pinned in `project.lock`; `jpm update` moves it (`--latest` past the range or from an exact version, `--check` reports a newer one), and `jpm version` and `jpm upgrade` say when a project uses an older one than the installed jpm.
