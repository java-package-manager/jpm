---
"jpm": patch
---

`jpm build` with nothing to do is about twice as fast: a jar is hashed and looked at once, and the build tools of a Git dependency are left alone when it is built already. Compilers start from an archive of their classes, recorded by the second build with a JDK
