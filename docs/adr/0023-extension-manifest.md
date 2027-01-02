# 0023. Extensions declare what they run

Status: accepted; what it says about global extensions beside a project's is replaced by [0030](0030-jpm-x.md)

## Context

An extension was a program named after its command: `jpm publish` ran the artifact `jpm-publish`, found in the
project's `"extensions"`, in `~/.jpm/bin` or on `PATH`, and every command it declared had to start with that name.
Two extensions could not answer one command, so publishing a workspace whose library goes to Maven and whose
Minecraft plugin goes to Modrinth needed two commands, and every workflow had to know which module went where.

## Decision

### The manifest

- Every extension describes itself in the `"extension"` block of its own `project.jsonc`, which jpm reads when it
  installs it. There is no other way to be an extension: `jpm-<name>` programs on `PATH` and the artifact-name rule
  are gone, with no transition period (jpm is prerelease, and every extension changes with it).
- `"id"` is required and unique, such as `java-package-manager/mc-publish`. jpm names extensions by it in messages,
  in `"breaks"`, and in the cache that remembers aliases. A global and a project extension with the same id are one
  extension: the project's version wins, as before.
- `"commands"` is optional. An extension may only add checks, run after a built-in command, or provide
  dependencies (`ext:`). Each command has:
  - `"run"`: what jpm runs, as a list of arguments, followed by the options and arguments of the call.
    `java:<class>` runs a class of the extension on its classpath with its JDK, as extensions always ran; anything
    else is a file of the extension (a script, or a prebuilt binary picked with `{os}` and `{arch}`) or a program on
    `PATH`. A binary needs no knowledge of jpm: `run` maps the jpm command onto its own command line, and jpm's
    environment variables are there for those that want the project.
  - `"description"`, `"arguments"` (without a flag) and `"options"` (`--name`, with `"argument"` naming the kind of
    value, such as `module` or `file`, `"repeatable"` and a description). jpm checks every call against them before
    anything runs, completes them, and passes an extension only what it declared.
  - `"requires"`: built-in commands that must run first, such as `"build"` or `"build --bundle"`. jpm runs each
    once per call, however many actions require it, with their options combined; options that cannot be combined
    are an error in the manifests, not at run time.
  - `"aliases"`: other names for the command, which other extensions may also take (below).
  - `"parallel": true`: it may run at the same time as other actions on an alias.
  - `"breaks"`: ids of extensions it must not share an alias with (below); options take `"breaks"` too.
- `"after"`: what it runs after a built-in command, by the command's name as a project's `hooks` take it, such as
  `{ "test": ["java:dev.example.Verify"] }` or `"build:release"`; the value has the form of `"run"`. It runs
  only when the command succeeded, and its failure fails the command, as a hook's does.
- `"resolve"`: what makes its `ext:` dependencies, in the form of `"run"`; jpm adds `<name> <version>` and reads
  the JSON it prints, as before. It runs up to four at a time, each in a process of its own: an extension has to allow
  that anyway, as two projects may build at once, and more would be too much for one that needs gigabytes of memory.
- `"checks"` stay as they were; their `"run"` takes the same form as a command's.
- A command's name is unique among every installed extension, global or project, and is never a built-in command
  or anyone's alias: two extensions that want `jpm lint` cannot be installed together, and `jpm add`, `jpm install`
  and `jpm add -g` say so with both ids. A command may have subcommands (`format check`).

### Aliases

- Several extensions may take one alias, which is how `publish` runs maven-publish and mc-publish alike. An alias
  takes options only: arguments without a flag cannot be split between extensions, so they belong to commands.
- A call checks its options against everything the actions declare, and gives each action only the options it
  declared. The actions run one after another in the order of `"extensions"`, then global extensions in the order
  they were added; all of them run, and the call fails when any failed. `--fail-fast` stops at the first failure;
  `--parallel` runs them at once when every action declares `"parallel": true`, printing each one's output as a
  block. Extensions cannot declare those two options.
- An action that has nothing to do for the call (`--module plugin` to maven-publish, for a module without a
  `"group"`) exits 0 without output. When no action did anything, jpm says so and exits 3. Exit code 3 always
  means nothing to do: jpm uses it for nothing else, and extensions must not exit 3 for anything else, so a caller
  such as jpm-changeset can tell "done" from "nothing to do" without parsing output.
- An extension whose command or option declares `"breaks"` with the id of another extension on the same alias is
  left out of that alias; its own command still works. When two extensions declare one option in different shapes
  (one with a value, one without) and neither declared it, the one added later is left out the same way, and the
  warning says this is probably unintended and should be reported to its author, who can declare
  `"breaks": ["<id>"]`.
- jpm warns about a left-out extension once, when the set of actions on an alias changes, not on every call. It
  remembers the last set per project in `.cache`, since global extensions are not in `project.lock` and the set
  differs between machines.

### Elsewhere

- An extension never needs to know which name it was called by: each command declares its own `"run"`, so one
  program with several commands gives each its own class or arguments, and an alias runs its command's `"run"`
  unchanged, so a command behaves the same under every name. jpm sets the same variables as before.
- `jpm add <name>` for a known extension and the hint for a command that is not installed use the command's name;
  `ext:<extension>/<name>` names an extension by the last part of its id, and runs its `"resolve"`.
- `jpm changeset publish` runs `jpm publish --module <name>` for every module whose version has no tag yet, then
  tags it; without anything on the `publish` alias it only tags. The extensions on the alias decide what a module
  needs, so the `"group"` no longer decides what jpm-changeset publishes.
- jpm-publish is renamed maven-publish: the repository, its settings file (`maven-publish.jsonc`), its
  environment variables (`MAVEN_PUBLISH_*`) and its package.
- The protocol's `extensions/list` describes the new manifest. Its records change shape, but only jpm-intellij calls
  it and changes with it, so the protocol becomes 1.3 rather than 2.0: every extension built against an older
  jpm-api keeps working, which lets jpm and its own extensions change without a release that neither can build.
