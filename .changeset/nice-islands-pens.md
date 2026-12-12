---
"jpm": minor
---

`jpm java` is now an alias of `jvm` and behaves exactly like it. Breaking: `jpm java use <java>` sets the default JDK outside projects, as `jvm use` does; use `jvm use --project <java>` to set "java" in the manifest. `jpm java` without a command prints the help instead of listing JDKs (`jvm list` lists them)
