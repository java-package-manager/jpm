---
"jpm": minor
---

`jpm test` and `jpm check` run tests in several JVMs at the same time: one for each workspace module, and more for a module whose tests take much longer than the others'. The output is still one module after another. Tests that share something outside their JVM, such as a port or a database, can now get in each other's way: `"splitTests": false` keeps a module's test classes in one JVM, and `"testJobs": 1` in the workspace root runs all tests one after another as before
