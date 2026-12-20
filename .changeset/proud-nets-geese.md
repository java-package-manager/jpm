---
"jpm": patch
---

A Maven repository that fails (a server error, a rate limit, a timeout) is asked only once per run, so a repository that is down no longer costs a wait for every file
