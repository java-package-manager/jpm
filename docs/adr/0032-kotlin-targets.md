# 0032. How Kotlin targets are built and tested

Status: accepted

## Context

`kotlin.targets` had the JVM and JavaScript. WebAssembly and native targets use other compilers, run elsewhere, and
come in families that share code. The tests of a target other than the JVM do not run on the JUnit Platform, and
libraries for JavaScript can need packages from npm.

## Decision

- **One pipeline for every target.** Sources become a klib, and the klib becomes a program with the libraries' klibs.
  What differs, the compiler and its arguments, is behind `KotlinBackend`: kotlinc for JavaScript and WebAssembly,
  konanc for native targets.
- **The compiler of Kotlin/Native is a package.** It comes from the project's repositories
  (`kotlin-native-prebuilt`), so mirrors and credentials work as for everything else. What konanc downloads itself
  (LLVM, system libraries) it goes on downloading: which versions it needs, and their checksums, are its own affair.
- **Folders for families, fixed.** `src-native` and `src-wasm` are between `src` and the target's own folder. Gradle's
  source sets form any graph; two families cover what libraries do with it, and need no configuration.
- **A native target is a library until it names a `"main"`.** konanc needs the entry point's name, and linking a
  program for a phone from a module that is a library makes no sense.
- **Bindings to C are packages with a classifier** (`group:artifact:cinterop-name`), so they are locked and verified
  like any other artifact.
- **Tests report as TeamCity messages.** Native and WASI test programs print them already; for JavaScript and
  `wasmJs`, a small script gives `kotlin.test` the `describe` and `it` it looks for and prints the same. jpm has one
  reader for all of them, and no test framework from npm is needed.
- **Tests in `test/` run on every target.** Not running them on some was a gap, not a choice. A target the machine
  cannot run is a warning, so a build on Linux does not fail for a module that has an iOS target too.
- **npm installs npm packages.** Its lockfile and integrity checks are what every tool for JavaScript knows. The lock is
  a file of npm's own per target beside `project.jsonc`, since two targets can need different packages. Install scripts are
  not run. Only what the linked program imports is installed: klibs name every package any of their code uses.

## Consequences

`jpm sbom` and `jpm audit` read the npm packages from npm's lockfiles (`NpmLock`). Tests that use JUnit in `test/` of a module with other targets
have to move to `test-jvm`. A build with a native target downloads more than a gigabyte the first time.
