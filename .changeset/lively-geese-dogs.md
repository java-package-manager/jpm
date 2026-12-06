---
"jpm": patch
---

Tab completion works for `jvm` in fish too: `jvm setup` also writes `jvm.fish`, since fish loads completions per command and only found jvm's after a Tab on `jpm`. `jvm exec <java>` completes the programs in that JDK's `bin`, and `jvm use`, `list` and `setup` complete their own options.
