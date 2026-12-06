---
"jpm": minor
"jpm-api": minor
---

An extension may declare its settings file and that file's JSON Schema, `"settings": { "file": "jpm-format.jsonc", "schema": "jpm-format.schema.json" }` in its `"extension"` block (ADR 0026): `file` is a file name read in a project or module folder, `schema` a path inside the extension or an `https://` URL. The protocol is 1.5: `extensions/list` gives each extension's `settings`, with the schema as the absolute path of the file in the installed extension, so editors map the file to its schema without a `"$schema"` line; jpm-api's `Extension` has it as `settings` (`Extension.Settings(file, schema)`, null without), and its constructor without it stays. `jpm install`, `jpm add` and `jpm add -g` warn when an extension declares a schema file it does not have
