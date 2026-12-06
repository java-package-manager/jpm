---
"jpm": minor
"jpm-api": minor
---

breaking: extensions declare what they run in the `"extension"` block of their manifest (ADR 0023): an `id`, commands with `run`, `requires`, `aliases`, arguments and options, `after`, `resolve` and `checks`. jpm checks every call against them before it runs anything (exit 2), exits 127 on an unknown command, runs every extension on an alias such as `jpm publish` (with `--fail-fast` and `--parallel`), and refuses extensions whose commands clash. Global extensions move to `~/.jpm/global/<id>` without launchers, `jpm-<name>` programs on `PATH` are no longer extensions, jpm-publish is now maven-publish, and the protocol is 1.3 (the `Extension` record replaces `ExtensionDescriptor` in `extensions/list`). Extensions without an `id` must be updated
