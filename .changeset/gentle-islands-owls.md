---
"jpm": patch
---

`jpm jvm` without a command prints its help, as `jvm` does, and `jpm jvm --version` works; the development launcher `bin/jvm` runs `jpm jvm`, so jpm's java shim no longer answers in its place
