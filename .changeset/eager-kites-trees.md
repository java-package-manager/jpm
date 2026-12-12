---
"jpm": patch
---

jpm build --native and native extension builds pass --no-fallback only to GraalVM before 24: GraalVM for JDK 24 and newer have no fallback images and warned that the option is deprecated
