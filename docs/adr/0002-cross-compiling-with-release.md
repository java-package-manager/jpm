# 0002. `--release` only when cross-compiling

Status: accepted

## Context

`javac --release N` compiles against the API of Java N, so a class from a newer Java is a compile error
rather than a crash at run time. On a JDK whose version is N it changes nothing (same API, same bytecode),
but javac refuses it together with options that open the JDK's own modules, such as
`--add-exports jdk.compiler/...` in `"javacArgs"`.

## Decision

- jpm passes `--release` only when the target is older than the JDK (`Compiler`). kotlinc gets
  `-Xjdk-release` under the same rule (`KotlinCompiler`).
- To use `"javacArgs"` that open JDK modules, build with a JDK of the target version.
- An extension from Git is built with the JDK its own `"java"` names (`Builder.buildJdkManifest`), so
  its author decides, and `"javacArgs"` that open JDK modules work in every project. Other Git packages
  are libraries of the project and build with the project's JDK.
- The bundle launcher is compiled for the module's target, and for at least Java 8 (`Builder`).
- `--release N` limits the JDK API, not the class files javac reads: JDK 25 with `--release 21` compiles
  against a jar of Java 25 classes, JDK 21 does not ("class file has wrong version"). So a dependency
  newer than the JDK fails the build, and one newer than the target only is a warning for runtime
  dependencies, which the module ships, and nothing for dev dependencies, which the platform provides
  (a plugin for a server targets an older Java than the server's API jar) (`Builder.checkTargets`).

- javac refuses some options together with `--release`: `--add-exports`, `--add-reads` and `--patch-module`
  of a JDK module (`java.*`, `jdk.*`), `--system` and `--upgrade-module-path`. jpm finds them in
  `"javacArgs"` before compiling and says which JDK to build with (`Compiler.refusedWithRelease`); it does
  not read javac's error text.
