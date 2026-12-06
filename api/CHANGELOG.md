# jpm-api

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
