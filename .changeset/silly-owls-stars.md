---
"jpm": minor
---

`jpm check` has a new check, `module-requires`: it warns about a dependency that a module with a `module-info.java` uses but does not require, and names the `requires` line to add.
