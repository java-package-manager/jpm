---
"jpm": patch
---

Three changes to `project.jsonc` now reach the output without `jpm clean`: another `defineClass` no longer leaves the old class in the jar, another entry point in `main` is kept when `minify` is on, and generators run again when the version changes.
