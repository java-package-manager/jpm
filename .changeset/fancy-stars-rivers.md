---
"jpm": patch
---

Loading a project for an extension or an IDE compiles the modules a named module needs up to 8 at a time, and every javac starts with less overhead: after a change to most of 57 modules it takes 9 seconds instead of 39
