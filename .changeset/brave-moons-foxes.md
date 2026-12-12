---
"jpm": patch
---

A project uses a package in the shared download cache only if one of its own repositories serves it, so a project that resolves on one machine resolves on a fresh one, and the `repositories` check of `jpm check` gives the same answer locally and on CI. Listed versions are also cached per repository instead of per position in the list.
