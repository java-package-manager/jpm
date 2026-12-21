---
"jpm": patch
---

Commands run inside a workspace module whose folder is in another module's folder (`providers/citizens` next to the module `providers`) find the workspace, instead of failing with "no workspace module named ..." or making a project of its own; a pinned `"jpm"` version applies there too.
