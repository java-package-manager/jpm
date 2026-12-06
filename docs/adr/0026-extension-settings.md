# 0026. Extensions declare their settings file and its schema

Status: accepted

## Context

An extension reads its settings from its own file in the project, never from `project.jsonc`
([ADR 0023](0023-extension-manifest.md)): jpm-format from `jpm-format.jsonc`, maven-publish from
`maven-publish.jsonc`, mc-publish from `mc-publish.jsonc`, jpm-changeset from `jpm-changeset.jsonc`. Most of them ship
a JSON Schema for that file, but an editor applies it only when the file has a `"$schema"` line, which every project
has to add by hand and which points at one version of the schema. jpm-intellij already gives every `project.jsonc` the
schema of the jpm it runs by asking jpm (`schema/manifest`); it has no way to learn which other files belong to the
project's extensions, or where their schemas are.

## Decision

- An extension may declare `"settings": { "file": "jpm-format.jsonc", "schema": "jpm-format.schema.json" }` in its
  `"extension"` block. Both are required when `"settings"` is there; it is optional, and an extension has at most one
  settings file.
- `file` is a file name, never a path: letters, digits, `.`, `_` and `-`, not `project.jsonc` or `project.lock`. An
  extension reads its file in the project's root or a module's folder, so editors map every file of that name in the
  project's folders. A path (`config/lint.jsonc`) would tie editors to one folder layout; it can be allowed later
  without breaking anything, while taking it back could not.
- `schema` is a path relative to the extension's own `project.jsonc`, with `/` between folders, that stays inside the
  extension (no `..`, not absolute; `./` and empty segments are normalized away), as a `"run"` file must. The schema
  then has the version of the extension that is installed, which a URL could not promise. An `https://` URL is
  allowed too, for an extension that publishes its schema elsewhere; `http://` and other schemes are not.
- jpm checks both when it reads the manifest, with the same file-and-line errors as other manifest fields, and
  `project.schema.json` describes them.
- The protocol's `extensions/list` gives each extension's `settings`: `file`, and `schema` as the absolute path of the
  schema file in the extension's checkout (jpm checks the extension out when it is not yet) or the URL. Editors then
  need no network and no knowledge of where jpm keeps extensions. The field is new, so the protocol becomes 1.5: a
  client on 1.4 ignores it. jpm-api's `Extension` gains `settings`, a nullable `Settings(file, schema)`, as its last
  component, and keeps the constructor without it.
- jpm does not read the settings file, validate it or give its schema to anything but the protocol. `jpm install`,
  `jpm add` and `jpm add -g` warn when an extension declares a schema path its repository does not have at the locked
  commit, read from Git without checking it out, since otherwise only an editor would notice, silently.

## Settings need a check

An extension that declares `"settings"` must also declare a check (`"checks"`) that validates its settings file: a
dry run of the configuration, as maven-publish's `config` check (`--check-config`) is. Otherwise a bad file is found
only when a command reads it, at publish or run time, often after the build; with a check, `jpm check` finds it, and
CI with it. `jpm install`, `jpm add` and `jpm add -g` warn, next to the warning about a missing schema, when an
extension declares `"settings"` but no check at all. It is a warning, not a manifest error: jpm cannot know which check
reads the file, and an extension that has none yet still works.
