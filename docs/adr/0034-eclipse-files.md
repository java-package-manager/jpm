# 0034. Eclipse files for editors

Status: accepted

## Context

Zed, Neovim, Helix and VS Code all use Eclipse's Java language server (jdt.ls), which knows Maven, Gradle and
Eclipse projects. In a jpm project it resolves neither libraries nor other modules. The jpm extension for VS Code can
drive that server; extensions of the other editors cannot, and all they can do is start `jpm lsp`.

## Decision

- **`jpm lsp` writes Eclipse's own files** (`.project`, `.classpath`, `.settings`, `.factorypath`) into each module's
  folder. jdt.ls reads them without any configuration. jpm's own language server does not analyze Java
  ([ADR 0001](0001-decisions-live-in-adrs.md): jpm does not read sources).
- **Only when the editor asks**, with `"eclipseFiles": true` in its `initializationOptions`. An editor with its own Java
  support, such as IntelliJ IDEA, gets no files it does not need.
- **As early as possible.** jdt.ls looks for projects once, while it starts, and does not find those that appear later,
  not even when it is told about the files. An editor starts both servers at the same time, and jdt.ls takes a few
  seconds, so jpm writes before it answers anything, first without downloading sources. When new modules come later
  than that, jpm asks the user to restart the Java server. Changes to files it knows are picked up as they are.
- **Never over somebody else's files.** `.project` says "Written by jpm"; a module whose files do not say so is left
  alone. jdt.ls rewrites the files in its own style, so what jpm wrote is kept in `.cache/eclipse/written.json`, and
  only a difference to that is written.
- **Automatic modules read the class path.** javac lets them; Eclipse's compiler only when `add-reads` says so. Without
  it, a named module that uses paper-api (automatic) sees errors about bungeecord-chat (on the class path).
- **Classes of other languages are libraries.** jdt.ls compiles Java alone, so a module's Kotlin, Groovy and Scala are in
  its class path as the folders jpm compiles them into. jpm compiles them when it starts and when one of their
  files is saved, and tells an editor that asked for it (`"otherClasses": true`) with the notification
  `jpm/classesChanged`, since jdt.ls does not watch such folders and only the editor can make it read them again.
- **The editor warns about what the build warns about.** Eclipse reports exported types that need `requires transitive`
  and automatic names by itself; javac only with `-Xlint`, so the files follow the project's `-Xlint`.
- **Not in Git.** The paths are this machine's, so the files are listed in the clone's `.git/info/exclude`, unless the
  project ignores them already. The project's own `.gitignore` is not touched.

## Consequences

Files appear in the project's folders. The extension for VS Code writes the same ones with the same marker, so both can
be used on one clone.
