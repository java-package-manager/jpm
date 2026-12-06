---
"jpm": patch
---

A global extension that the project also declares no longer clashes with it: `jpm add -g` and `jpm update -g` in such a project failed with "`jpm <command>` is a command of both <id> and <id>". Inside the project its own version wins.
