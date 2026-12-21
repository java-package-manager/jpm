---
"jpm": patch
---

An extension runs on the JDK its own `"java"` names, the one it is built with, instead of any JDK on the machine: one for Java 25 no longer fails with `UnsupportedClassVersionError` where the default JDK is older, and the sources and javadoc jars `jpm maven-publish` writes no longer depend on the default JDK's version. When that JDK is missing and cannot be installed, the error names the extension and the JDK.
