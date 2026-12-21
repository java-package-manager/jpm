---
"jpm": minor
---

Incremental builds for modules with a module-info.java, with annotation processors that declare themselves incremental (as Gradle defines it, Lombok, MapStruct and AutoService among them), and for modules that mix Kotlin 2 and Java: only the sources a change affects are compiled again, and a failed build keeps the last output.
