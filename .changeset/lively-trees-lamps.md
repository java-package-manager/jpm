---
"jpm": minor
---

`jpm test` and `jpm check` run the tests of several workspace modules at the same time, with the output still one module after another. `"testJobs": 1` in the workspace root, or `JPM_TEST_JOBS=1`, runs one module after another as before
