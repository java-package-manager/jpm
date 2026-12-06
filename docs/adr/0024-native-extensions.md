# 0024. Extensions built natively on install

Status: accepted

## Context

An extension written in Java starts a JVM on every call. For quick, frequent commands, such as `jpm format` and an
IDE's format on save, the start-up is most of the time. Publishing a native binary per OS and architecture is work
an extension author should not need: jpm already builds extensions from source when it installs them, and
`jpm build --native` already installs a GraalVM and runs native-image.

## Decision

- An extension declares `"native": true` in its `"extension"` block (0023). Only its author can: the extension must
  ship native-image's configuration (reflection, resources, proxies) in its jar, which `jpm start --trace` records.
  jpm never builds an extension natively that does not declare it.
- When it installs or updates such an extension (since 0023 always from Git), jpm builds one native binary for every
  distinct `java:<class>` among its commands, checks, `after` and `resolve`, with a GraalVM of the extension's Java
  version, installed when missing, as `jpm build --native` does. A `java:<class>` run then starts that binary with
  the same arguments and environment; nothing else in the manifest changes.
- The binaries are a cache, not part of `project.lock`: native-image is not reproducible. jpm keeps them in `~/.jpm`
  by extension id and locked commit, GraalVM version, OS and architecture, and builds again, on the next install or
  update, when any of those changes.
- A native build that fails, or a platform without a GraalVM, falls back to the JVM with one warning; a command never
  fails because its extension could not be built natively.
- `JPM_NATIVE_EXTENSIONS=0` turns it off, for machines where building costs more than it saves, such as CI without a
  cache. Building takes a minute or more and several GB of memory per binary, so it happens on install and update,
  never on a call.
