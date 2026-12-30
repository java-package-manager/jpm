# Editor support

`project.jsonc` has a JSON Schema, [`cli/src/assets/dev/jpm/project.schema.json`](../cli/src/assets/dev/jpm/project.schema.json),
built into jpm and attached to every release at a stable address:

```
https://github.com/java-package-manager/jpm/releases/latest/download/project.schema.json
```

`jpm init` and `jpm import` write it into new manifests as `"$schema"`, which VS Code, IntelliJ IDEA, Zed,
Neovim (with a JSON language server) and most other editors pick up for completion, documentation on hover
and validation. Add the line to an existing manifest to get the same:

```jsonc
{
  "$schema": "https://github.com/java-package-manager/jpm/releases/latest/download/project.schema.json",
  "name": "my-app"
}
```

`releases/latest` always describes the newest jpm. To describe exactly the fields of one jpm, pin its
version; that address never changes:

```
https://github.com/java-package-manager/jpm/releases/download/0.12.0/project.schema.json
```

Editors that want the schema of the jpm they run ask it over the jpm protocol (`schema/manifest`, see
[docs/protocol.md](protocol.md)); the [IntelliJ plugin](https://github.com/java-package-manager/jpm-intellij)
does, so there every `project.jsonc` is covered without the line. Extensions'
settings are not in it: each extension reads its own file (`maven-publish.jsonc`, `jpm-format.jsonc`). An extension
that declares that file and its schema in its manifest (`"settings"`, see [Extensions](extensions.md#the-manifest))
is listed with both by `extensions/list`, the schema as an absolute path in the installed extension, so an editor that
asks jpm maps the file to its schema without a `"$schema"` line too ([ADR 0026](adr/0026-extension-settings.md)).

## Java

jpm has plugins for [IntelliJ IDEA](https://github.com/java-package-manager/jpm-intellij),
[VS Code](https://github.com/java-package-manager/jpm-vscode) and [Zed](https://github.com/java-package-manager/jpm-zed).

Editors that use Eclipse's Java language server (`jdtls`: Zed, Neovim, Helix, Emacs) know a jpm project from the files
`.project`, `.classpath` and `.settings/` in its modules' folders. `jpm lsp` keeps them up to date when the editor starts
it with these `initializationOptions`:

```json
{ "eclipseFiles": true }
```

It writes them when it starts and when a `project.jsonc` or `project.lock` changes, and lists them in the clone's
`.git/info/exclude`. Files jpm did not write stay as they are. `jdtls` looks for projects only while it starts, so
restart it when it was already running the first time, or when a module was added
([ADR 0034](adr/0034-eclipse-files.md)). A module's Kotlin, Groovy and Scala are compiled when `jpm lsp` starts and when one of
their files is saved, so its Java code sees their classes. `jdtls` does not notice by itself that such a class changed:
restart it, or let the editor refresh it. An editor that passes `"otherClasses": true` is told which folders of classes changed
in `jpm/classesChanged` (`{"folders": [path]}`), also without `eclipseFiles`, as the extension for VS Code does. Java code in a
module with a `module-info.java` does not see them, since Eclipse takes such a folder for another module. For Neovim 0.11 and later:

```lua
vim.lsp.config("jpm", {
  cmd = { "jpm", "lsp" },
  filetypes = { "json", "jsonc", "java", "kotlin" },
  root_markers = { "project.lock", "project.jsonc" },
  init_options = { eclipseFiles = true },
})
vim.lsp.enable("jpm")
```
