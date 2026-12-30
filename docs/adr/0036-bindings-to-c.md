# 0036. Bindings to C from the module's own `.def` files

Status: accepted

## Context

Kotlin/Native calls C through bindings that its `cinterop` tool makes from a `.def` file and headers. jpm linked those that
libraries bring ([0032](0032-kotlin-targets.md)), but a module could not have its own.

## Decision

- **A `.def` file in a source folder is a binding.** `src-native/curl.def` is made for every native target, a file in
  `src-linuxX64` for that one. The `maven` layout also reads `src/nativeInterop/cinterop`, where Gradle projects have
  them. There is no field in `project.jsonc`: the file has everything `cinterop` needs, and its options for a single
  system (`linkerOpts.linux`).
- **Its name is the binding's name**, so a target cannot have two of the same name.
- **Paths start in the module's folder**, as in Gradle. The file's own folder is searched for headers and static libraries
  too, so a small library next to it needs no paths at all.
- **The bindings go where the module's klib goes**: into its programs and tests, and into those of the workspace modules that
  use it. `jpm build` puts them next to the library in `dist/`, and `project/kotlin` hands them to maven-publish.
- **They are made again when they have to be**: when the `.def` file changes, or a header or static library in a folder it
  names that is part of the project. Headers of the system are not watched, as a C compiler's are not by jpm either.
- **A client that does not know bindings gets an error.** maven-publish before protocol 1.10 would publish a library
  that names bindings nobody can download.

## Why

- Rejected: a list in the manifest (`"cinterop": {"curl": {...}}`), as Gradle has it. It would repeat the file's name and
  options, and would need one entry for each target.
- `cinterop` prints a Java stack trace for a header it does not find. jpm shows the message alone.

## Consequences

Code in `src-native` sees the bindings of the first native target when it is compiled for other projects' shared code, as it
sees that target's system libraries ([0033](0033-publishing-kotlin-libraries.md)).
