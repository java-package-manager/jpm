---
"jpm-api": patch
---

`JpmClient.close()` ends jpm at once when a request is still running, and never waits longer than a few seconds
