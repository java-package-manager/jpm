---
"jpm": patch
---

An empty test folder no longer adds JUnit to a module: Git does not keep the folder, so `project.lock` was out of date in a clone and `--frozen` failed there.
