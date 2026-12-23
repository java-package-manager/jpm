---
"jpm": patch
---

Changing a locked Git dependency to another branch, or from a commit to a branch, takes that branch instead of keeping the old commit. `project.lock` records the branch as `"ref"`; for a lock written before, run `jpm update <dep>` once
