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
key in `"extensions"` is an error, with its file and line. An extension that declares its file and the file's schema
(`"settings"`, below) gets the schema applied in editors that ask jpm, such as jpm-intellij, without a `"$schema"`
line.

`jpm add github:java-package-manager/maven-publish` writes the declaration: jpm sees that it is an extension from
the `"extension"` block in its manifest. `jpm install` resolves each declared extension in a graph of its own,
so its libraries never move the project's versions, and pins it in `project.lock` under `"extensions"`; CI
needs no other step to run `jpm publish`. `jpm update` moves extensions within their versions like any
dependency, and `jpm update --latest` past them, rewriting `"extensions"`; both take an extension by its artifact
(`jpm update maven-publish`) as well as by its key. `jpm update --extensions` updates only the project's extensions
and their own packages, never its dependencies, and `jpm update --check` (with `--extensions` too) only reports what
`jpm update` would do. `jpm remove maven-publish` takes it out again.

`jpm` runs only the extensions the project declares, so a project behaves the same on every machine.

## Running without a project

`jpm x` runs extensions that the project does not declare, in a project or anywhere else
([ADR 0030](adr/0030-jpm-x.md)). `jpmx` is the same command under a shorter name.

```sh
jpm add -g format                     # installs jpm-format for `jpm x`
jpm x format check                    # runs the installed one
jpm x format@0.20.0 check             # runs that version once
jpm x github:owner/repo --help        # runs any extension once
```

- **Global extensions**: `jpm add -g <dep>` installs one in `~/.jpm/global/<id>`; `jpm update -g` and `jpm remove -g`
  manage those, by id, by the last part of the id or by dependency key. `jpm update -g --check` only reports: each
  global extension with the newer release `jpm update -g` would install, and a newer one outside its range, which
  `jpm update -g --latest <name>` moves to. `jpm x <command>` runs their commands and aliases, and nothing else uses
  them: plain `jpm` does not run their commands, `after` runs, checks or language servers. The one exception is
  [dependencies from extensions](dependencies.md#dependencies-from-extensions), which a global one provides when the
  project declares no extension that does.
- **Once**: `jpm x <extension>[@version]` runs an extension that is not installed. Without a version it is the newest
  release. The words after it are one of the extension's commands, or else the arguments of its main command: the one
  named like the extension (`lint` for `me/lint` or `me/jpm-lint`), or its only one. A [known
  extension](#known-extensions) that is not installed also runs by its name alone (`jpm x format`). What it downloads
  is a cache (`jpm cache clean x`), and a `"native"` extension is not built natively for it: it runs the binary of its
  release, or the JVM.
- In a project, `jpm format` runs the version the project declares and `jpm x format` the global one, or the newest.
- An extension says where it can be used with `"scope"` ([below](#the-manifest)): `jpm add -g` and `jpm x` refuse one for
  projects only, such as one that publishes the project, and say to add it to the project.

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
        "--module": { "argument": "module", "repeatable": true, "short": "-m", "description": "Publish only this module" },
        "--dry-run": { "short": "-n", "description": "Show what would be uploaded" }
      }
    }
  },
  "after": { "test": ["java:dev.example.Verify"] },     // runs after a built-in command succeeded
  "resolve": ["java:dev.example.Resolve"],              // makes its ext: dependencies
  "checks": { "config": { "description": "maven-publish.jsonc and the POMs are valid", "run": ["java:dev.jpm.mavenpublish.Main", "--check-config"] } },
  "native": false,                                      // build its java: runs natively on install (below)
  "scope": "project",                                   // where it can be used: "project", "global" or "any" (below)
  "settings": { "file": "maven-publish.jsonc", "schema": "maven-publish.schema.json" }  // its settings file (below)
}
```

- **`run`** is a list of strings. `java:<class>` runs that class of the extension with its classpath and a JDK, as
  extensions always ran. `release:<asset>` runs a program from the extension's GitHub release, whatever language it
  is written in (see [Programs in other languages](#programs-in-other-languages)). Otherwise the first element is a file of the extension (from its own source root, for a
  script or a prebuilt binary; `{os}` becomes `linux`, `macos` or `windows`, `{arch}` `x64` or `arm64`, and `.exe`
  is added on Windows when the file without it does not exist), or else a program on `PATH`. The rest is passed as
  it is, then the call's own arguments and options. A binary needs no knowledge of jpm: `run` maps the jpm command
  onto its own command line.
- **Commands** are unique among a project's extensions, and among the global ones, and are never a built-in command or
  anyone's alias: two extensions that want `jpm lint` cannot be installed together, and `jpm add`, `jpm install` and
  `jpm add -g` say so with both ids. Names are lowercase letters, digits and `-`; a word after a command that names
  one of its subcommands is the subcommand, never an argument (`jpm format test` runs `format test`, `jpm format
  ./test` passes the folder).
- **Arguments and options**: jpm checks every call against them before anything runs: an unknown option, a missing
  value, a repeated option that is not `"repeatable"`, too many arguments or a missing required one exit with 2.
  `"argument"` names the kind of a value: `module` (completed with the workspace's modules), `file`, `dir`, or any
  other word, shown as the value's name. Everything after `--` is passed on unchecked.
- **Short forms** ([ADR 0025](adr/0025-short-options.md)): `"short": "-m"` lets a call give `-m value` (or
  `-m=value`) for `--module value`, and `-n` for the flag `--dry-run`. A short form is `-` and one letter or digit,
  unique among the command's options, and never `-h`, which is jpm's help; several flags in one word (`-mn`) are not
  split. jpm passes the extension the long form, always, so an extension never parses short forms. Help shows
  `-m, --module <module>`, and completion offers short forms after a single `-`.
- **`requires`**: built-in commands (with options only) that run once before the call, however many actions require
  them, with their options combined: `build` and `build --bundle` run as `build --bundle`. Options that cannot be
  combined (`build --profile a` and `build --profile b`) are an error in the manifests, which `jpm add` and
  `jpm install` report. A caller that runs the command several times in a row sets `JPM_SKIP_REQUIRES=1` for all calls
  but the first.
- **`after`**: what runs after a built-in command succeeded, by its name as [hooks](building.md) take it (`build`,
  `test`, `install`, `start`, or with a profile `build:release`), after the project's own post hooks. Its failure fails
  the command, as a hook's does.
- **`resolve`**: see [Dependencies from extensions](dependencies.md#dependencies-from-extensions).
- **`native`**: see [Native extensions](#native-extensions) and [Binaries from releases](#binaries-from-releases).
- **`scope`** ([ADR 0030](adr/0030-jpm-x.md)): where the extension can be used. `"project"`: only in a project that
  declares it, as one that publishes the project from its own settings file; `jpm add -g` and `jpm x` refuse it.
  `"global"`: only with `jpm add -g` and `jpm x`; a project cannot declare it. `"any"`, the default: both, for one that
  needs no project or works either way.
- **`settings`** ([ADR 0026](adr/0026-extension-settings.md)): the settings file the extension reads and the file's
  JSON Schema, so editors that ask jpm give the file its schema without a `"$schema"` line. `file` is a file name, not
  a path: the extension reads it in the project's root or a module's folder. `schema` is a path in the extension,
  relative to its `project.jsonc` and inside it (with `/` between folders, no `..`), or an `https://` URL. jpm gives
  editors the absolute path of the schema in the installed extension (`extensions/list`), so it always matches the
  extension's version, and `jpm install`, `jpm add` and `jpm add -g` warn when the extension has no such file. An
  extension with a settings file must also declare a check that validates it (a dry run of the settings), so that
  `jpm check`, and CI with it, finds a bad file before a command that reads it runs; those commands warn when an
  extension with `"settings"` declares no `"checks"` at all.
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

The actions run one after another in the order of `"extensions"` (with `jpm x`, in the order the global ones were
added). All of them run, and the call exits 1 when any failed. `--fail-fast` stops at the first failure;
`--parallel` runs them at the same time when every action declares `"parallel": true`, and prints each one's output
as a block. jpm prints `Running jpm <command> (<id>)` before an action's first line of output. An action that has
nothing to do for the call exits 0 without output. When no action did anything, jpm says so and exits 3.

Exit code 3 always means nothing to do: jpm uses it for nothing else, and an extension must not exit 3 for anything
else either. A program that calls jpm, such as `jpm changeset publish`, tells "done" (0) from "nothing to do" (3)
by it. Programs that jpm only runs for you (a script, `jpm start`) keep their own exit codes.

An extension whose command, or one of its options, declares `"breaks"` with the id of another extension on the same
alias is left out of that alias; its own command still runs it. When two extensions declare one option in
different shapes (one with a value, one without) and neither declared it, the one added later is left out the same
way, and the warning says that this is probably unintended and should be reported to its author, who can declare
`"breaks": ["<id>"]`. A short form works on an alias when every action that declares it means the same option by
it; when two extensions mean different options by one short form, the one added later is left out in the same way.
jpm warns about a left-out extension once, when the set of actions on an alias changes; it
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

A `java:<class>` run, natively or on the JVM, also gets `JPM_EXTENSION_CLASSPATH`, the extension's runtime classpath
(its jar and its dependencies, joined with the platform's path separator, `:` or `;`), exactly the one jpm starts the
class with on the JVM, `JPM_EXTENSION_JAVA`, the `java` of the JDK jpm starts it with, and `JPM_JAVA_HOME`, the home
of the extension's own JDK (the one its `"java"` names, when it is installed; else the JDK of `JPM_EXTENSION_JAVA`).
A script, a binary of the extension or a `release:` program that a `"run"` names gets none of them.

Every run gets `JPM_EXTENSION_CACHE`, the extension's own folder for what is worth keeping between runs, also in CI:
`~/.jpm/extension-cache/<id>`, the same for all its versions. The extension creates it, and must work when it is empty.
CI caches `~/.jpm/extension-cache` as a whole, as [setup-jpm](https://github.com/java-package-manager/setup-jpm) does,
so files that are only needed to make others belong somewhere else. `jpm cache size` shows it, and
`jpm cache clean extension-cache` deletes it ([ADR 0037](adr/0037-one-folder-for-extension-caches.md)).

IDEs get the manifests through the protocol (`extensions/list`, see [protocol.md](protocol.md#extension)), so they
show an extension's commands without running it. To write one, start from
[jpm-extension-template](https://github.com/java-package-manager/jpm-extension-template).

## Native extensions

An extension written in Java starts a JVM on every call, which is most of the time of a quick command such as
`jpm format` on save. With `"native": true` in its `"extension"` block, jpm builds a native binary of every distinct
class its `java:<class>` runs name (its commands, its checks, its `after` and its `resolve`) when the extension is
installed or updated: `jpm install`, `jpm add` and `jpm update` for a project's extensions, `jpm add -g` and
`jpm update -g` for global ones. It uses native-image from a GraalVM of the extension's own `"java"`, installed when
missing as for [`jpm build --native`](building.md#native-builds), the extension's runtime classpath, and the
`"nativeArgs"` of the extension's own manifest, which native-image gets as for `jpm build --native` (such as
`--add-modules=jdk.compiler`; it runs in a temporary folder, so they name no relative paths). A
`java:<class>` run then starts that binary with the same arguments, environment and folder instead of the JVM;
nothing else changes. jpm never builds on a call: a call runs a binary that is there, or the JVM.

Only an extension's author should set it, because native-image needs to know what the code reaches by reflection,
resources and proxies. The extension must ship that reachability metadata in its jar, under
`src/assets/META-INF/native-image/`, which `jpm start --trace` (and `jpm test --trace`) record by running it under the
tracing agent. jpm never builds an extension natively that does not declare it.

Building takes a minute or more and several GB of memory per class. A build that fails, or a platform without a
GraalVM, leaves the extension on the JVM with one warning, which is not repeated for the same version, GraalVM and
platform; a command never fails because its extension could not be built natively. The binaries are a cache, not
part of `project.lock` (native-image is not reproducible): they are kept in `~/.jpm/native` by extension id, commit,
GraalVM, operating system, architecture and `"nativeArgs"`, and built again when one of those changes.
`jpm cache clean native` deletes them. `JPM_NATIVE_EXTENSIONS=0` turns native builds off, for machines where building
costs more than it saves, such as CI without a cache: nothing is built, no GraalVM is installed for them, and every
call runs the JVM ([ADR 0024](adr/0024-native-extensions.md)).

Some work may still need a JVM, such as loading classes at run time. A native binary has no jar next to it, so jpm
tells it how it would have run on the JVM: `JPM_EXTENSION_CLASSPATH`, `JPM_EXTENSION_JAVA` and `JPM_JAVA_HOME` (see
[Running](#running)) are set for a native run too, and `"$JPM_EXTENSION_JAVA" -cp "$JPM_EXTENSION_CLASSPATH"
<class> ...` starts the extension's class, or another class of it, on a JVM. When the classpath cannot be had on a
native run (its jar can no longer be built, say), the binary runs without these variables rather than not at all.

## Binaries from releases

Building natively on every machine is slow, so an extension's author can publish the binaries instead, and jpm
downloads them ([ADR 0028](adr/0028-extension-binaries-from-releases.md)). When it installs or updates a
`"native": true` extension from `github:` that is locked to a tag, jpm looks in that tag's GitHub release for a binary
of each class for this platform. When the release has one, jpm downloads it, checks it against the release's
`SHA256SUMS`, as `jpm upgrade` does for jpm, and runs it instead of building one; the extension is then built from
source only for the classpath its binary gets (`JPM_EXTENSION_CLASSPATH`, on the first call that needs it). When the
release has no `SHA256SUMS`, or it lists no binary for the platform, jpm builds the class natively from source as above.

- A binary that does not match its `SHA256SUMS` line is deleted and never run, and the install fails, naming the
  class and both checksums; nothing is built in its place. Tell the extension's author; `JPM_EXTENSION_BINARIES=0`
  builds it from source meanwhile.
- A release that cannot be reached leaves the class to be built from source, with one warning. Offline, jpm uses a
  binary downloaded before, or builds from source.
- Downloaded binaries are kept in `~/.jpm/native` with the built ones, by extension id, locked commit and the binary's
  SHA-256, and a call runs a downloaded binary rather than a built one. Once a binary is there for the locked commit,
  jpm does not ask the release again.
- `JPM_EXTENSION_BINARIES=0` builds every class from source: jpm downloads nothing, and a call does not run a binary
  downloaded before. `JPM_NATIVE_EXTENSIONS=0` turns off both downloads and builds.

To publish binaries, an extension's author attaches them to the GitHub release of each version's tag, with a
`SHA256SUMS` file in `sha256sum`'s format (`<sha256>  <asset>` per line), as jpm's own releases have:

- `<name>-<os>-<arch>` for an extension whose `java:` runs (its commands, checks, `after` and `resolve`) name one
  class, with `<name>` the last part of its id: `jpm-format-linux-x64` for `java-package-manager/jpm-format`;
- `<name>-<class>-<os>-<arch>` for each class of an extension whose runs name several, with the fully qualified
  class: `fakeserver-fake.Resolve-macos-arm64`;
- `<os>` is `linux`, `macos` or `windows`, `<arch>` is `x64` or `arm64`, as `{os}` and `{arch}` in a `"run"`, and a
  Windows binary ends in `.exe` (`jpm-format-windows-x64.exe`).

A platform without an asset is built from source, so a release need not have every platform. Build each binary as
jpm would, with `jpm build --native` and the extension's `"nativeArgs"`, on the platform it is for; the binary gets
the same arguments, environment and folder as a binary jpm builds.

## Programs in other languages

An extension need not be written for the JVM. One in Rust, Go or another language that compiles to a program names the
file of its GitHub release that jpm runs, and has no sources jpm needs to build
([ADR 0035](adr/0035-programs-from-releases.md)):

```jsonc
{
  "name": "tool",
  "version": "1.2.0",
  "extension": {
    "id": "me/tool",
    "commands": {
      "tool": { "description": "Check the sources", "run": ["release:tool-{os}-{arch}", "check"] }
    }
  }
}
```

`{os}` becomes `linux`, `macos` or `windows`, `{arch}` `x64` or `arm64`, and `.exe` is added on Windows. Attach the
programs under those names (`tool-linux-x64`, `tool-windows-x64.exe`), not packed in an archive, to the GitHub release
of the version's tag, with a `SHA256SUMS` file as [above](#binaries-from-releases). `"native"` is not needed.

jpm downloads the program for its platform when it installs or updates the extension, or on the first call when it is
not there, checks it against `SHA256SUMS`, and keeps it in `~/.jpm/native`. As there is nothing to run instead:

- a program that does not match its `SHA256SUMS` line is deleted and never run, and the install or the call fails;
- when the release has no program for the platform, cannot be reached or has no `SHA256SUMS`, the install warns and
  goes on, and a call fails and says why;
- the extension must be from `github:` and locked to a tag, not to a branch or a commit;
- `JPM_EXTENSION_BINARIES=0` makes such a call fail; `JPM_NATIVE_EXTENSIONS=0` changes nothing for it.

## Known extensions

These extensions can be added by their name: `jpm add maven-publish` declares
`github:java-package-manager/maven-publish` (`jpm add maven-publish@^0.7` with a version range, `jpm add -g format`
for `jpm x`). Running one that is not installed, such as `jpm format`, says how to add it, and an empty alias
such as `jpm publish` names the known extensions on it. Any other extension is added by its dependency.

<!-- known: generated from KnownExtensions, `JPM_UPDATE_EXPECTED=1 bin/jpm test dev.jpm.DocsTest` rewrites it -->

| Name | Extension | Aliases | |
|---|---|---|---|
| `jpm changeset` | [github:java-package-manager/jpm-changeset](https://github.com/java-package-manager/jpm-changeset) |  | Record changes as changeset files, then bump versions, write changelogs and publish |
| `jpm format` | [github:java-package-manager/jpm-format](https://github.com/java-package-manager/jpm-format) |  | Format and lint Java code: an IntelliJ-style formatter, IntelliJ's inspections and custom rules |
| `jpm maven-publish` | [github:java-package-manager/maven-publish](https://github.com/java-package-manager/maven-publish) | `jpm publish` | Publish jpm modules to Maven repositories and Maven Central |
| `jpm mc-publish` | [github:java-package-manager/mc-publish](https://github.com/java-package-manager/mc-publish) | `jpm publish` | Publish Minecraft plugins and mods to Modrinth, Hangar, CurseForge and GitHub |

<!-- /known -->
