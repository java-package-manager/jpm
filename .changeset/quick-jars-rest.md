---
"jpm": patch
---

Projects with many `ext:` dependencies load faster: the jars of an extension are read once, not for every dependency that has them, and like other jars only when they changed.
