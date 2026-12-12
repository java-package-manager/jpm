---
"jpm": patch
---

A dependency compiled for a newer Java than the module's target no longer fails the build when the JDK that builds can read it: the build fails only when javac cannot (the dependency, or an annotation processor, is newer than the JDK), a runtime dependency newer than the target is a warning, and a dev dependency, which the platform provides, is fine
