---
"jpm": patch
---

Errors say why a file, network or process operation failed ("permission denied", "the host was not found", "no space left") instead of only repeating the file's name or printing null, name the file and line for everything that is wrong in a manifest or in project.lock, and show what to do next as a hint, also with `--quiet`: the closest option, script, module or dependency for a typo, `jpm import` in a folder with a Maven or Gradle build, the login variables of a repository that refuses. `jpm test` takes class names and patterns together.
