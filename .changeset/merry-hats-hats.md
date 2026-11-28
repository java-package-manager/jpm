---
"jpm": minor
---

`"jpm": "0.20.0"` in the workspace root pins the jpm version a project runs with: any jpm installs that release once into ~/.jpm/versions and runs the project's commands with it. One released version, 0.20.0 or later; `jpm upgrade`, `jpm jvm`, `--version` and `-g` commands keep the installed jpm, and `JPM_NO_PIN=1` runs any command with it
