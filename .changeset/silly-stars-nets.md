---
"jpm": minor
---

Native extensions: the "nativeArgs" of an extension's own manifest go to native-image when jpm builds it natively (and are part of the binary's key, so changed arguments build again), and every `java:<class>` run of an extension, native or on the JVM, gets `JPM_EXTENSION_CLASSPATH` (its runtime classpath) and `JPM_EXTENSION_JAVA` (the `java` jpm runs it with), so that a native extension can start a class on a JVM.
