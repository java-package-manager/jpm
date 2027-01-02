# jpm-api

## 0.46.1

### Patch Changes

- The Javadoc says since which release each part of the API is there (`@since`).

## 0.46.0

## 0.45.1

## 0.45.0

## 0.44.0

## 0.43.0

## 0.42.0

### Minor Changes

- Protocol 1.10: `KotlinLibrary.Target.bindings` with the bindings to C a library is published with, and `Folders.otherClasses` and `otherTestClasses` with the classes of Kotlin, Groovy and Scala

## 0.41.0

### Patch Changes

- `JpmClient.close()` ends jpm at once when a request is still running, and never waits longer than a few seconds

## 0.40.1

## 0.40.0

## 0.39.0

## 0.38.1

## 0.38.0

## 0.37.1

## 0.37.0

### Minor Changes

- Add `dev.jpm.api.archive.JarWriter`, which writes jars whose bytes depend only on their entries, not on the JDK's zlib
- `JpmClient.kotlin` returns what a Kotlin Multiplatform library is published as: its targets with their klibs, sources and dependencies, and its shared code (protocol 1.8, `project/kotlin`)

## 0.36.2

## 0.36.1

## 0.36.0

### Patch Changes

- Document that `JpmClient.extensions(dir)` lists the extensions the project declares, and `extensions(null)` the global ones, which `jpm x` runs

## 0.35.0

### Minor Changes

- `Log.working` shows a progress line with the elapsed time for something that takes a while and has nothing to count, `Log.child` passes a child process's output on above the progress line, and `Log.interactive` says whether progress lines are drawn.

### Patch Changes

- Frames.write only waits for other writers to the same stream, no longer for every stream in the process.

## 0.34.0

## 0.33.1

## 0.33.0

## 0.32.0

### Minor Changes

- Protocol 1.7: `Module.javacArgs()`, the arguments jpm passes javac for the module (empty from an older jpm).

## 0.31.0

## 0.30.2

## 0.30.1

## 0.30.0

### Minor Changes

- Protocol 1.6: clients may call `jvm/list` (through `JpmClient.call`), which lists the JDKs on the machine.

## 0.29.2

## 0.29.1

## 0.29.0

## 0.28.0

### Minor Changes

- `jpm audit` prints a more readable report: the vulnerable packages grouped, the most severe first, each with how the project gets it (a direct dependency of a module, or which dependency pulls it in), its vulnerabilities from the most severe down (severity, OSV id and CVE, the version that fixes it, the summary) and the command that fixes them (`jpm add <package>@<version>` with the version that fixes them all, or updating the dependency that pulls it in; a fix that OSV names for the other of Guava-style `-jre` and `-android` builds is shown for the build the project has), then a one-line summary with the counts by severity and how many have a fix. Lines wrap at the terminal's width (at most 100 columns); severities are colored unless colors are off. `--json` and the exit codes are unchanged. jpm-api's `Log.width()` gives the terminal's width.

## 0.27.0

## 0.26.0

### Minor Changes

- An extension may declare its settings file and that file's JSON Schema, `"settings": { "file": "jpm-format.jsonc", "schema": "jpm-format.schema.json" }` in its `"extension"` block (ADR 0026): `file` is a file name read in a project or module folder, `schema` a path inside the extension or an `https://` URL. The protocol is 1.5: `extensions/list` gives each extension's `settings`, with the schema as the absolute path of the file in the installed extension, so editors map the file to its schema without a `"$schema"` line; jpm-api's `Extension` has it as `settings` (`Extension.Settings(file, schema)`, null without), and its constructor without it stays. `jpm install`, `jpm add` and `jpm add -g` warn when an extension declares a schema file it does not have

## 0.25.0

## 0.24.0

### Minor Changes

- An extension's option may declare a short form, `"short": "-m"` (ADR 0025): jpm accepts `-m value` and `-m=value`, passes the extension the long form, shows `-m, --module <module>` in help and completes short forms after `-`. On an alias, an extension whose short form means another option than an earlier extension's is left out, with the warning that recommends `"breaks"`. The protocol is 1.4: options in `extensions/list` carry `short`, which jpm-api's `Extension.Option` has as `shortName` (its constructor without it stays)

## 0.23.0

### Minor Changes

- breaking: extensions declare what they run in the `"extension"` block of their manifest (ADR 0023): an `id`, commands with `run`, `requires`, `aliases`, arguments and options, `after`, `resolve` and `checks`. jpm checks every call against them before it runs anything (exit 2), exits 127 on an unknown command, runs every extension on an alias such as `jpm publish` (with `--fail-fast` and `--parallel`), and refuses extensions whose commands clash. Global extensions move to `~/.jpm/global/<id>` without launchers, `jpm-<name>` programs on `PATH` are no longer extensions, jpm-publish is now maven-publish, and the protocol is 1.3 (the `Extension` record replaces `ExtensionDescriptor` in `extensions/list`). Extensions without an `id` must be updated

## 0.22.5

## 0.22.4

## 0.22.3

## 0.22.2

## 0.22.1

## 0.22.0

## 0.21.0

### Minor Changes

- Log.progress(verb, label, total) counts things, Progress.advance and item show how far it is, and Log.pause hides the progress line for a child process
- dev.jpm.api.log.Log: jpm's console output for extensions, with jpm's levels and colors (from JPM_VERBOSE and JPM_COLOR), GitHub annotations (`Log.error(message, file, line)`) and `Log.stackTraceText`

## 0.20.0

## 0.19.0

## 0.18.0

### Minor Changes

- Breaking: `Project` and `Module` no longer have `extensions()`; the protocol sends an empty "extensions" object until its next major

## 0.17.0

## 0.16.0

## 0.15.0

### Minor Changes

- Protocol 1.2: `dependencies/resolve` resolves Maven dependencies in a graph of their own, downloads them and returns their jars, for tools that load a library at run time (`JpmClient.resolve`)
- Protocol 1.2: `dependencies/search` finds Maven coordinates by name, from jpm's download cache and Maven Central's search (`JpmClient.search`), so editors can complete `group:artifact`

## 0.14.0

### Minor Changes

- `JpmClient.versions(dir, keys, refresh)` calls `dependencies/versions` (protocol 1.1); the client speaks protocol 1.1.

## 0.13.0
