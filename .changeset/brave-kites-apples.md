---
"jpm": minor
---

jvm install <java> --debug-symbols (and jpm java install) also installs the JDK's native debug symbols next to its libraries, so gdb, lldb, perf and async-profiler can resolve the JDK's own frames; on an installed JDK it adds just them. Temurin, Semeru, SapMachine, Microsoft, Corretto and the JetBrains Runtime publish them; for other vendors jpm says so and installs the JDK alone. jvm list marks such JDKs with debug-symbols.
