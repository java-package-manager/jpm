# 0033. What a Kotlin Multiplatform library is published as

Status: accepted

## Context

A module with several `kotlin.targets` was built and tested for all of them, but only its jar could be published. Users of
such a library need its klib for each of their targets, and code that they share between targets needs declarations to
compile against that hold for all of those targets.

## Decision

- **The layout is Gradle's.** `group:name` has the shared declarations and a `.module` file that names one component for each
  target (`name-jvm`, `name-linuxx64`), as the Kotlin Gradle plugin publishes it. Gradle and jpm both read exactly that
  already, and there is no other format that a Gradle project could use.
- **jpm compiles, maven-publish packages.** The klibs and the shared declarations need the compiler, the resolved graph and
  the build's caches, which jpm has; coordinates, POMs, signatures and uploads are the extension's. `project/kotlin` of the
  protocol hands over the first.
- **They are compiled when asked for, not by `jpm build`.** The shared declarations are a compilation of their own that a
  program never uses.
- **Shared code is compiled against shared declarations.** Of each library, a fragment sees the source sets that all of the
  fragment's targets have, from the library's metadata jar, as Gradle has it. Compiling against one target's klib
  instead would be simpler, but writes that target's types where the library has an `expect` declaration.
- **`nativeMain` and `wasmMain` are fragments when two or more targets have them.** Kotlin does the same: code of a single
  target needs no shared declarations.
- **Every target or none.** A library whose published targets depend on the machine it was published from would break its
  users at random, so a module with a target this machine cannot build is not published.

## Consequences

The metadata jars of libraries are not in `project.lock`; they are checked against the SHA-256 in the library's `.module`
file, and only the declarations written for others depend on them. `src-native` is compiled against the system libraries of
its first native target, since commonizing those of several (`platform.posix` for Linux and macOS alike) is a tool of the
Kotlin Gradle plugin; shared declarations whose types differ between systems are therefore those of that target.
