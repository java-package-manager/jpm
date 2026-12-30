---
"jpm": patch
---

`jpm api` loads projects faster after a change: sources jars are downloaded eight at a time, a repository that refuses no longer makes jpm ask every other one again for what it does not have, and `"compile": false` leaves out compiling the workspace for clients that need no classes
---
"jpm-api": minor
---

`LoadOptions.compile`, `LoadOptions.forEditor()` and `JpmClient.classpaths(dir, modules, compile)`: load a project without compiling its modules, for IDEs (protocol 1.10)
