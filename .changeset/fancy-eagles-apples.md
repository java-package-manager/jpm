---
"jpm": minor
---

`jpm api` reports each module's `javacArgs` in `project/load` (protocol 1.7), the workspace root's before the module's own, so tools that run javac on the sources (jpm-format's type-aware rules) compile them as jpm does.
