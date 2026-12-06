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
- The `"nativeArgs"` of the extension's own manifest go to native-image, as for `jpm build --native`: an extension
  that needs `--add-modules=jdk.compiler` or `-H:+AllowJRTFileSystem` natively declares them where its own
  `jpm build --native` reads them. They are part of the binary's key, so changed arguments build again.
- Every `java:<class>` run, native or on the JVM, gets `JPM_EXTENSION_CLASSPATH` (the runtime classpath jpm starts the
  class with on the JVM, joined with the platform's path separator) and `JPM_EXTENSION_JAVA` (the `java` it starts it
  with). Some of an extension's work must still run on a JVM (jpm-format's projects with their own rules, its Spotless
  worker), and a binary has no jar next to it to find its classpath from; without them it had to call jpm back to ask.
  Computing them on a native call costs about 1 ms of a call of 85 ms (the classpath's jars are built and resolved
  already), so jpm sets them always rather than on request. A native run whose classpath cannot be had runs without
  them instead of failing. Scripts and binaries an extension ships get neither: they are not run with its classpath.
- `JPM_NATIVE_EXTENSIONS=0` turns it off, for machines where building costs more than it saves, such as CI without a
  cache. Building takes a minute or more and several GB of memory per binary, so it happens on install and update,
  never on a call.
