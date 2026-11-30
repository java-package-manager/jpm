---
"jpm": patch
---

`jpm start` and `jpm dev`: every module on the module path reads the class path, not only the one with main, so a workspace module using a non-modular dependency no longer fails with IllegalAccessError
