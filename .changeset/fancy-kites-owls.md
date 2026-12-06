---
"jpm": patch
---

fix a workspace module not being recompiled when a module it depends on changes a constant it inlines or a signature it calls; a change to a method body there still does not recompile it
