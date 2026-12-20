---
"jpm": minor
---

Workspace modules can compile against different versions of a dev dependency: when two modules ask for versions of a dev dependency (not "api", shipped by no module) that no one version satisfies, each resolves it on its own, in its own section of project.lock. `jpm why` and `jpm info` show each module's version.
