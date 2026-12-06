# Extensions

An extension adds commands to jpm, runs after built-in commands, adds checks to `jpm check`, or provides
dependencies. It describes all of that in the `"extension"` block of its own `project.jsonc`, which jpm reads when it
installs it ([ADR 0023](adr/0023-extension-manifest.md)); there is no other way to be an extension.

A project declares the extensions it uses in its root `project.jsonc`, by Git dependency key with their versions,
and nothing else:

```jsonc
"extensions": {
  "github:java-package-manager/maven-publish": "^0.7",
  "github:java-package-manager/mc-publish": "^0.4"
}
```

An extension reads its settings from its own files, never from `project.jsonc`: maven-publish from
`maven-publish.jsonc`, jpm-format from `jpm-format.jsonc`, jpm-changeset from `jpm-changeset.jsonc`. Any other
key in `"extensions"` is an error, with its file and line.

`jpm add github:java-package-manager/maven-publish` writes the declaration: jpm sees that it is an extension from
the `"extension"` block in its manifest. `jpm install` resolves each declared extension in a graph of its own,
so its libraries never move the project's versions, and pins it in `project.lock` under `"extensions"`; CI
needs no other step to run `jpm publish`. `jpm update` moves extensions within their versions like any
dependency, and `jpm update --latest` past them, rewriting `"extensions"`; both take an extension by its artifact
(`jpm update maven-publish`) as well as by its key. `jpm update --extensions` updates only the project's extensions
and their own packages, never its dependencies, and `jpm update --check` (with `--extensions` too) only reports what
`jpm update` would do. `jpm remove maven-publish` takes it out again.

`jpm add -g <dep>` installs an extension for every project, in `~/.jpm/global/<id>`; `jpm update -g` and
`jpm remove -g` manage those, by id, by the last part of the id or by dependency key. `jpm update -g --check` only
reports: each global extension with the newer release `jpm update -g` would install, and a newer one outside its
range, which `jpm update -g --latest <name>` moves to. A global and a project extension with the same id are one
extension: inside the project, the project's version wins.

## The manifest

```jsonc
"extension": {
  "id": "java-package-manager/maven-publish",          // required, unique: <owner>/<name>
  "description": "Publish jpm modules to Maven repositories and Maven Central",
  "commands": {
    "maven-publish": {                                  // what follows `jpm`; a subcommand is "format check"
      "description": "Publish every module with a group",
      "run": ["java:dev.jpm.mavenpublish.Main"],        // what jpm runs, then the call's arguments and options
      "requires": ["build"],                            // built-in commands that run first, such as "build --bundle"
      "aliases": ["publish"],                           // other names, which other extensions may share
      "parallel": false,                                // may run at the same time as others on an alias
      "breaks": ["someone/other-publish"],              // ids it must not share an alias with
      "arguments": [{ "name": "repository", "argument": "name", "required": false }],
      "options": {
        "--module": { "argument": "module", "repeatable": true, "description": "Publish only this module" },
        "--dry-run": { "description": "Show what would be uploaded" }
      }
    }
  },
  "after": { "test": ["java:dev.example.Verify"] },     // runs after a built-in command succeeded
  "resolve": ["java:dev.example.Resolve"],              // makes its ext: dependencies
  "checks": { "pom": { "description": "The POM has what Maven Central requires", "run": ["java:dev.jpm.mavenpublish.Main", "--check-pom"] } }
}
```

- **`run`** is a list of strings. `java:<class>` runs that class of the extension with its classpath and a JDK, as
  extensions always ran. Otherwise the first element is a file of the extension (from its own source root, for a
  script or a prebuilt binary; `{os}` becomes `linux`, `macos` or `windows`, `{arch}` `x64` or `arm64`, and `.exe`
  is added on Windows when the file without it does not exist), or else a program on `PATH`. The rest is passed as
  it is, then the call's own arguments and options. A binary needs no knowledge of jpm: `run` maps the jpm command
  onto its own command line.
- **Commands** are unique among every installed extension, global or project, and are never a built-in command or
  anyone's alias: two extensions that want `jpm lint` cannot be installed together, and `jpm add`, `jpm install` and
  `jpm add -g` say so with both ids. Names are lowercase letters, digits and `-`; a word after a command that names
  one of its subcommands is the subcommand, never an argument (`jpm format test` runs `format test`, `jpm format
  ./test` passes the folder).
- **Arguments and options**: jpm checks every call against them before anything runs: an unknown option, a missing
  value, a repeated option that is not `"repeatable"`, too many arguments or a missing required one exit with 2.
  `"argument"` names the kind of a value: `module` (completed with the workspace's modules), `file`, `dir`, or any
  other word, shown as the value's name. Everything after `--` is passed on unchecked.
- **`requires`**: built-in commands (with options only) that run once before the call, however many actions require
  them, with their options combined: `build` and `build --bundle` run as `build --bundle`. Options that cannot be
  combined (`build --profile a` and `build --profile b`) are an error in the manifests, which `jpm add` and
  `jpm install` report.
- **`after`**: what runs after a built-in command succeeded, by its name as [hooks](building.md) take it (`build`,
  `test`, `install`, `start`, or with a profile `build:release`), after the project's own post hooks. Its failure fails
  the command, as a hook's does.
- **`resolve`**: see [Dependencies from extensions](dependencies.md#dependencies-from-extensions).
- **`checks`** add to `jpm check`, under the id `<last part of the extension's id>:<check>`. A check runs its `run`
  (by default the first command's `run` followed by `check <id>`) with `JPM_CHECK_PROBLEMS` naming a file for the
  problems it finds (a JSON array of `{severity, message, file?, line?, hint?}`, paths relative to the project); a
  non-zero exit fails the check.

`jpm <command> --help` prints a command's or an alias's usage, from the manifests, and exits 0; when nothing provides
it, it exits 127 like any unknown command. That is how a program asks whether anything is on an alias.

## Aliases

Several extensions may take one alias: `jpm publish` runs maven-publish and mc-publish alike. An alias takes options
only, since arguments without a flag cannot be split between extensions. A call is checked against the options of
every action on it, and each action gets only the options it declared.

The actions run one after another, the project's in the order of `"extensions"`, then the global ones in the order
they were added. All of them run, and the call exits 1 when any failed. `--fail-fast` stops at the first failure;
`--parallel` runs them at the same time when every action declares `"parallel": true`, and prints each one's output
as a block. jpm prints `Running jpm <command> (<id>)` before an action's first line of output. An action that has
nothing to do for the call exits 0 without output, and when no action did anything, jpm says so.

An extension whose command, or one of its options, declares `"breaks"` with the id of another extension on the same
alias is left out of that alias; its own command still runs it. When two extensions declare one option in
different shapes (one with a value, one without) and neither declared it, the one added later is left out the same
way, and the warning says that this is probably unintended and should be reported to its author, who can declare
`"breaks": ["<id>"]`. jpm warns about a left-out extension once, when the set of actions on an alias changes; it
remembers the last set per project in `.cache/aliases.json`.

## Running

An extension from Git is built from source with the JDK its own `"java"` names, installed if missing, so
it builds the same in every project, whatever the project's `"java"`; without `"java"` it is built with the
project's JDK. This lets an extension use `"javacArgs"` such as `--add-exports jdk.compiler/...`, which javac
refuses with the `--release` that building on a newer JDK would need.

jpm runs an extension in the folder it was called from, with `JPM_EXE` (the jpm to call back),
`JPM_PROJECT_DIR`, `JPM_MODULE_DIR`, `JPM_MANIFEST`, `JPM_NAME`, `JPM_VERSION` and `JPM_CONFIG` (the module's
manifest as JSON), and `JPM_COLOR` and `JPM_VERBOSE`. An extension never needs to know which name it was called by:
each command declares its own `"run"`, and an alias runs its command's `"run"` unchanged. An extension prints the
way jpm does with jpm's logger, `dev.jpm.api.log.Log` in `dev.jpm:jpm-api`: it reads those two variables, colors
errors red, warnings orange and debug messages yellow, and in GitHub Actions turns errors and warnings into
annotations (`Log.error(message, file, line)`).

IDEs get the manifests through the protocol (`extensions/list`, see [protocol.md](protocol.md#extension)), so they
show an extension's commands without running it. To write one, start from
[jpm-extension-template](https://github.com/java-package-manager/jpm-extension-template).

## Known extensions

These extensions can be added by their name: `jpm add maven-publish` declares
`github:java-package-manager/maven-publish` (`jpm add maven-publish@^0.7` with a version range, `jpm add -g format`
for every project). Running one that is not installed, such as `jpm format`, says how to add it, and an empty alias
such as `jpm publish` names the known extensions on it. Any other extension is added by its dependency.

<!-- known: generated from KnownExtensions, `JPM_UPDATE_EXPECTED=1 bin/jpm test dev.jpm.DocsTest` rewrites it -->

| Name | Extension | Aliases | |
|---|---|---|---|
| `jpm changeset` | [github:java-package-manager/jpm-changeset](https://github.com/java-package-manager/jpm-changeset) |  | Record changes as changeset files, then bump versions, write changelogs and publish |
| `jpm format` | [github:java-package-manager/jpm-format](https://github.com/java-package-manager/jpm-format) |  | Format and lint Java code: an IntelliJ-style formatter, IntelliJ's inspections and custom rules |
| `jpm maven-publish` | [github:java-package-manager/maven-publish](https://github.com/java-package-manager/maven-publish) | `jpm publish` | Publish jpm modules to Maven repositories and Maven Central |
| `jpm mc-publish` | [github:java-package-manager/mc-publish](https://github.com/java-package-manager/mc-publish) | `jpm publish` | Publish Minecraft plugins and mods to Modrinth, Hangar, CurseForge and GitHub |

<!-- /known -->
