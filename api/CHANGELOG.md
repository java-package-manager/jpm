# jpm-api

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
