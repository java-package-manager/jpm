---
"jpm": minor
---

Extensions can run natively (ADR 0024): an extension that declares `"native": true` in its `"extension"` block is built with native-image, from a GraalVM of its own Java version (installed when missing), when `jpm install`, `jpm add`, `jpm update`, `jpm add -g` or `jpm update -g` installs or updates it, one binary for every `java:<class>` it runs. Its commands, checks, `after` and `resolve` then start that binary instead of a JVM. A build that fails leaves it on the JVM with one warning, the binaries are kept in `~/.jpm/native` (`jpm cache clean native`), and `JPM_NATIVE_EXTENSIONS=0` turns native builds off
