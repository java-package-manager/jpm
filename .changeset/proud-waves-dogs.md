---
"jpm": minor
---

New command `jpm x` (also `jpmx`) runs extensions the project does not declare: a global one (`jpm x format check`), or any extension once (`jpm x format@0.20.0`, `jpm x github:owner/repo`). `jpm` itself now runs only the extensions the project declares, no longer global ones, and an extension says where it can be used with `"scope"`: `"project"`, `"global"` or `"any"`
