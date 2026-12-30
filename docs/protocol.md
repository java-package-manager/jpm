# jpm protocol

Status: **accepted**; `jpm api` serves the methods in `ApiServer.METHODS`. Section 8 records the decisions.

The protocol is how other programs (jpm-intellij, maven-publish, extensions, editors) ask jpm about a project.
The client `dev.jpm:jpm-api` starts the jpm on `PATH`
and talks to it; in a project that pins another version (`"jpm"`), that jpm hands `jpm api` to the pinned one.
No program bundles its own jpm.

## 1. Transport

- `jpm api` serves the protocol on stdin and stdout until its client says `exit` or closes stdin.
  When the client's process is gone or stops reading, jpm ends at once, also in the middle of a request.
- Messages are [JSON-RPC 2.0](https://www.jsonrpc.org/specification), framed as in LSP: a header
  `Content-Length: <bytes>\r\n\r\n`, then that many bytes of UTF-8 JSON. No other header is used.
- stdout carries protocol messages only. jpm's own messages go to the client as `log` notifications
  (section 4), and anything else jpm prints goes to stderr, which a client may show or ignore.
- One `jpm api` process serves one client and may answer for several projects: every request names the
  project's folder. Requests are answered in the order they arrive, except that `$/cancelRequest` and
  `exit` are handled at once.
- Paths are absolute and in the platform's own form (`C:\…` on Windows). Strings are UTF-8; JSON numbers
  that are counts or lines are integers.

## 2. Lifecycle and versions

```
client                                  jpm api
  ── initialize {protocolVersion: "1.10", client: {name, version}, logLevel?} ──▶
  ◀── {protocolVersion: "1.10", jpmVersion, methods: [...]} ─────────
  ── project/load {dir} ──▶ … any requests …
  ── shutdown ──▶   ◀── null
  ── exit (notification) ──▶   (process ends, exit code 0)
```

- `initialize` must come first. Any other request before it fails with `NotInitialized`.
- **Versions are `<major>` or `<major>.<minor>`** (`"1"` is `"1.0"`). A new major is incompatible: it may
  change or remove anything. A new minor is compatible: it only adds methods, optional params, result fields
  or notifications, or fixes bugs. A client must ignore result fields it does not know.
- jpm accepts a client whose major is the same as its own, whatever the minors. When the client's minor is
  higher than jpm's, the client may use features jpm does not have; it finds out from `methods` (and from the
  minor in the result) and must not call what is not listed.
- On a different major, `initialize` fails with `ProtocolMismatch`, and the error names both sides, for
  example: `jpm 0.12.0 speaks protocol 2.1, this client (jpm-intellij 0.8.0) speaks protocol 1.3: upgrade
  jpm-intellij`. The client jar turns this into an exception with the same text.
- maven-publish and jpm-intellij keep working with a newer jpm of the same major, so they do not have to be
  released with every jpm release, only with every major.
- `methods` lists the methods this jpm serves, so a client can tell, for example, whether checks are
  available without calling them.

## 3. Methods

The methods below; those marked with a version came with that minor. Each result type is defined in section 5.

| Method | Params | Result |
|---|---|---|
| `initialize` | `protocolVersion` (string), `client`, `logLevel?` | `protocolVersion` (string), `jpmVersion`, `methods` |
| `shutdown` | none | `null` |
| `exit` (notification) | none | |
| `project/load` | `dir`, `frozen?`, `sources?`, `compile?` (1.10) | `Project` |
| `project/classpaths` | `dir`, `modules?`, `compile?` (1.10) | `{modules: {name: Classpaths}}` |
| `project/kotlin` (1.8) | `dir`, `modules?` | `{modules: {name: KotlinLibrary}}` |
| `schema/manifest` | none | `{schema, version}` |
| `extensions/list` | `dir?` | `{extensions: [Extension]}` (1.3; options' `short` since 1.4, `settings` since 1.5) |
| `check/run` | `dir`, `checks?`, `tests?` | `{problems: [Problem], ran: [String]}` |
| `dependencies/versions` (1.1) | `keys`, `dir?`, `refresh?` | `{versions: {key: {versions: [String], latest?}}}` |
| `dependencies/resolve` (1.2) | `dependencies`, `dir?` | `{classpath: [String]}` |
| `dependencies/search` (1.2) | `query`, `limit?` | `{results: [{key, latest?}]}` |
| `jvm/list` (1.6) | none | `{jdks: [InstalledJdk]}` |
| `$/cancelRequest` (notification) | `id` | |

### `project/load`

Loads the project whose root or module folder is `dir` (or contains it), resolves its dependencies and
returns its model.

- Like `jpm install`, it writes `project.lock` when the lock is out of date, unless `frozen` is true, in
  which case an out-of-date lock is a `ProjectError`. The result's `lockfileChanged` says whether it wrote
  the lock, so a client that watches files can tell its own reload from a user's edit.
- `sources: true` downloads the sources jars of Maven dependencies and fills `Package.sources`; without it
  `sources` is set only where the jar is already cached. jpm-intellij asks for sources; maven-publish does not.
- It compiles the workspace's modules that a named module is compiled with, so that a client can compile against the
  module path it is told. With `compile: false` (1.10) it compiles nothing: an IDE compiles the modules itself, and after
  a changed dependency jpm would compile most of the workspace first. The model is the same either way. Folders that a build fills (generated sources, classes) are
  reported even when they do not exist yet.
- Code that does not compile does not make it fail, nor does a Git dependency that cannot be built: a `log` warning says what
  is missing, and the Git dependency is left out of `packages`. An
  update to a library with breaking changes thus still reaches an IDE, which can then show the errors.

### `project/classpaths`

Every classpath of the named modules (all modules when `modules` is absent): `compile`, `processor`,
`runtime`, `testCompile` and `testRuntime`, as packages in classpath order with their jars and edges, and
the module path / class path split of a named module. Nothing is downloaded beyond what `project/load`
needs. After a `project/load` of the same project, nothing is resolved again unless a `project.jsonc` or `project.lock`
changed since. `compile: false` is as in `project/load`.

### `project/kotlin`

Since protocol 1.8. What the Kotlin Multiplatform modules among the named ones (all modules when `modules` is absent) are
published as ([ADR 0033](adr/0033-publishing-kotlin-libraries.md)). A module that is built for the JVM alone is not in the
result. Unlike `project/load`, this compiles what is not up to date: a klib for each target, and the declarations of the
code that targets share. It is a `ProjectError` when that fails, or when this machine cannot build one of the targets, and
since 1.10 also when a module has bindings to C and the client said a protocol version before 1.10 in `initialize`: it
would publish a library without them.

### `schema/manifest`

The JSON Schema of `project.jsonc` this jpm reads, as a JSON object, with `version` the jpm version. Editors
that want a file write it themselves; the protocol does not write `~/.jpm/schemas`.

### `extensions/list`

What every extension declares in its manifest (Extension, section 5): the ones the project in `dir` declares, or,
without `dir`, the ones installed globally, which only `jpm x` runs ([ADR 0030](adr/0030-jpm-x.md)). Before jpm 0.36 a
project's list ended with the global ones. jpm
reads each manifest at the locked commit; it never runs an extension to list it. Protocol 1.3 changed the records to
the manifest of [ADR 0023](adr/0023-extension-manifest.md): an extension is named by its `id`, and its commands carry
their aliases, arguments, requires and `parallel`. Since 1.5 an extension that declares a settings file carries
`settings`, so an editor can give the file its schema without a `"$schema"` line ([ADR 0026](adr/0026-extension-settings.md)).

### `check/run`

Runs `jpm check` and returns its problems instead of printing them. `checks` limits it to some checks by id
(`paths`, `jpm-format:format`); `tests: false` leaves out the tests. Every check runs even when one fails, so
`problems` holds all of them and `ran` lists the checks that ran (one skipped because an earlier check failed
is not in it). Problem locations are absolute paths. What jpm prints while it runs (compiler and test output)
comes as `log` notifications.

### `dependencies/versions`

Since protocol 1.1. The versions the Maven repositories have of each `group:artifact` in `keys`, oldest first,
and `latest`, the newest that is not a prerelease or snapshot (the one `jpm add` picks). With `dir`, the
project's `"repositories"` are asked too, after Maven Central. It reads `maven-metadata.xml` as resolution does,
from the cache while it is fresh; `refresh: true` asks the repositories again. Editors use it to complete
versions and to show dependencies with newer versions. A key that is not a Maven key is an `InvalidParams`
error.

### `dependencies/resolve`

Since protocol 1.2. Resolves `dependencies`, an object of dependency keys (`group:artifact`) to versions in
any syntax the manifest takes, in a graph of their own (as a script's `"dependencies"`: they never change a
project's versions), downloads them, and returns `classpath`: the absolute paths of their jars and of everything
they need at run time, in resolution order. With `dir`, the project's `"repositories"` are asked too; without
it, Maven Central only. For tools that load a library at run time, such as jpm-format running a formatter by
name. With `dir`, keys can also be Git dependencies (`github:me/formatter`, with a tag range, `#branch` or a
commit), which jpm builds as it builds a project's; `classpath` then has what it built for them. A key that is neither a
Maven nor a Git key, a Git key without `dir`, or a missing version, is an `InvalidParams` error; a version that does
not exist is a `JpmError` with the resolver's message.

### `dependencies/search`

Since protocol 1.2. Maven packages whose coordinates match `query`, for editors that complete `group:artifact`:
a word of a group or artifact (`guava`), or a group, a colon and the start of an artifact
(`com.google.guava:gu`). With a group, the packages in jpm's download cache come first; then Maven Central's
search service (`JPM_MAVEN_SEARCH_URL`, else https://search.maven.org) adds what it finds, with the newest
version as `latest`. At most `limit` results (default 20, at most 200). When the service cannot be asked, the
cached ones are the answer; with none, it is a `JpmError`. An empty `query` is an `InvalidParams` error.

### `jvm/list`

Since protocol 1.6. Every JDK on this machine, as `jpm jvm list` shows them: the ones jpm installed, `JAVA_HOME`,
the one on `PATH`, and those in the usual folders of package managers, SDKMAN and IntelliJ (InstalledJdk,
section 5), in the order jpm finds them. Editors and tools use it to offer the JDKs jpm can run, and
jpm-intellij counts them in its usage statistics. It installs nothing and needs no project.

## 4. Notifications from jpm

| Method | Params | When |
|---|---|---|
| `log` | `level` (`error`, `warn`, `info`, `debug`, `trace`), `message` | Every message jpm's logger would print, at the level `initialize` set (`logLevel`, default `info`). Colors are never used. |
| `progress` | `request` (the request id), `title`, `done?`, `total?` | Long steps: resolving, downloads, checks. `done`/`total` are bytes or counts when known. |

## 5. Types

Field names follow `jpm info --json` where it has one, so that moving to the protocol is mostly a change of
transport. A field marked `?` may be absent; a list is never absent, only empty.

### Project

| Field | Type | From `jpm info` |
|---|---|---|
| `dir` | path | `projectDir` |
| `name` | string | `name` |
| `version` | string? | `version` |
| `workspace` | boolean | `workspace` |
| `repositories` | [string] | `repositories` |
| `scripts` | [Script] | `scripts` (the root's) |
| `modules` | [Module] | `modules` |
| `lockfileChanged` | boolean | new |

### Module

| Field | Type | From `jpm info` |
|---|---|---|
| `name`, `group?`, `version` | string | same |
| `description?`, `license?`, `url?` | string | same (maven-publish reads them) |
| `dir`, `relativeDir` | path, string | same |
| `visibility` | `public` or `internal` | same |
| `package` | `jar` or `bundle` | same |
| `layout` | `jpm`, `maven` | same |
| `main` | {name: class} | `main` |
| `folders` | Folders | `sourceDir(s)`, `resourceDir(s)`, `testDir(s)`, `testResourceDir`, `generatedSourceDir`, `excludeDirs` |
| `jar` | path | `jar` (where the build puts it) |
| `jdk` | Jdk | `java`, `javaHome`, `javaError`, `release` |
| `dependencies` | [Dependency] | `dependencies` (as declared) |
| `packages` | [Package] | `ideDependencies` (resolved, with the narrowest scope each is needed in) |
| `defines` | [Define] | `defines` |
| `scripts` | [Script] | `scripts` |
| `modulePath?` | ModuleSplit | `compileModule` (a named module's split of the compile classpath and its javac options) |
| `javacArgs` (1.7) | [string] | the manifest's `"javacArgs"`, the workspace root's before the module's own, as jpm passes them to javac |

### Folders

`sources`, `resources`, `tests`, `testResources`, `generatedSources`, `exclude`: each a list of paths.
`generatedSources` holds the folder of the defines class (Java or Kotlin, see ADR 0013 and the README).
Since 1.10, `otherClasses` and `otherTestClasses`: the folders jpm compiles the module's Kotlin, Groovy and Scala into, for
editors that compile only the Java themselves. A folder may not exist before the first build.

### KotlinLibrary

Since 1.8, a module in the result of `project/kotlin`:

| Field | Type | |
|---|---|---|
| `targets` | [Target] | what is compiled for each target |
| `fragments` | [Fragment] | the code several targets share: `commonMain`, and `nativeMain` or `wasmMain` when two or more targets of that family have sources there |

A Target has `name` (`jvm`, `linuxX64`), `konan?` (for a native target, its name in Kotlin/Native: `linux_x64`), `klib?`
(absent for the JVM, whose library is the module's `jar`), `sources` (`[{name, folders}]`, the most shared first) and
`dependencies` ([Dependency], the runtime ones). Since 1.10 it has `bindings`: the module's own bindings to C
([ADR 0036](adr/0036-bindings-to-c.md)), each `.def` file's name with the path of its klib. A Fragment has `name`, `refines` (names of the fragments it is built on),
`targets`, `klib?` (a folder with its declarations; absent when it has no sources), `sources` (paths) and `dependencies`
(those that the fragments it refines do not name).

### Jdk

`spec?` (the manifest's `"java"`), `home?` (the JDK jpm builds this module with), `release` (the bytecode
target), `error?` (why no JDK was found, for example offline with nothing installed). When `error` is set,
`home` is absent and the rest of the module is still reported.

### InstalledJdk

Since 1.6, a JDK `jvm/list` found:

| Field | Type | |
|---|---|---|
| `name` | string | what `jpm jvm list` shows and `jvm use` takes, such as `temurin-21.0.5` |
| `home` | string | the JDK's home folder |
| `version` | string | its `JAVA_VERSION`, such as `21.0.5` |
| `release` | integer | its feature release, such as `21` |
| `distribution` | string | such as `temurin`, `graalvm_community`, `openjdk` |
| `origin?` | string | who put it there, when known: `jpm`, `IntelliJ`, `SDKMAN` or `system` |
| `managed` | boolean | jpm installed it (`jvm install`), so `jvm remove` can remove it |
| `nativeImage` | boolean | it has GraalVM's `native-image` |
| `debugSymbols` | boolean | jpm added the vendor's native debug symbols (`jvm install --debug-symbols`) |
| `default` | boolean | it is the default set with `jvm use` |

### Dependency (as declared)

`key`, `kind` (`maven`, `git`, `workspace`, `gradle`, `extension`), `scope` (`runtime`, `dev`, `test`),
`spec`, `resolved?` (the locked version), `commit?`, `exclude` ([string]), `runtimeOnly`, `api`, `tests`
(booleans), and the parts of the key: `group?`, `artifact?`, `classifier?`, `module?` (a workspace module),
`host?` (a Git host).

### Package (resolved)

`id`, `kind`, `version?`, `commit?`, `scope` (`compile`, `provided`, `runtime`, `test`: the narrowest one
the package is needed in), `module?` (a workspace module's name), `jars` ([path]), `classes?` (a
workspace module's classes folder), `sources?` (path), `dependencies` ([id]).

### Classpaths

`compile`, `processor`, `runtime`, `testCompile`, `testRuntime`: each a list of `Package`, in classpath
order, without `scope` and `sources` (the classpath says where each is needed). `modulePath?`: the same as
in Module.

### ModuleSplit

`name` (the module's name, from javac's reading of `module-info.java`), `modulePath` ([path]),
`classPath` ([path]), `options` ([string]: the javac options jpm compiles the module with, as maven-publish
needs them for javadoc), `automatic` ([string], since 1.9: the names of the jars on the module path without a
`module-info.class`; javac lets them read the class path too, and a compiler that does not needs
`--add-reads <name>=ALL-UNNAMED`).

### Define

`name`, `type` (`string`, `int`, `boolean`), `value` (as that type), `class` (the generated class's
name, the same for every define of a module).

### Script

`name`, `run` (the command or file), `kind` (`java`, `sh`, `command`), `dependencies` ({key: spec}).

### Extension

Since protocol 1.3 (before, `ExtensionDescriptor`, named after the command it added). Only `extensions/list`
changed shape, and only jpm-intellij calls it, so this stays within major 1: extensions that load projects keep
working with an older jpm-api.

| Field | Type | |
|---|---|---|
| `id` | string | the extension's id, such as `java-package-manager/maven-publish` |
| `key` | string | its dependency key |
| `version?` | string | the locked or installed version |
| `source` | `project` or `global` | declared in the root `project.jsonc`, or installed with `jpm add -g` |
| `description?` | string | |
| `commands` | [Command] | |
| `after` | [string] | the built-in commands it runs after, as hooks name them (`test`, `build:release`) |
| `checks` | [{`id`, `description?`}] | the checks it adds to `jpm check` |
| `settings?` | {`file`, `schema`} | since 1.5: the settings file it reads and that file's JSON Schema (below) |

A Command is `name` (what follows `jpm`: `maven-publish`, `format check`), `description?`, `aliases` ([string]),
`arguments` ([{`name`, `argument?`, `description?`, `repeatable`, `required`}]), `options` ([{`name`, `short?`,
`argument?`, `repeatable`, `description?`}]), `requires` ([string], such as `build --bundle`) and `parallel` (boolean).
`short` (since 1.4, [ADR 0025](adr/0025-short-options.md)) is the option's short form, such as `-m`; jpm passes the
extension the long form, so a client that does not know `short` misses only the shorter spelling.
`settings` (since 1.5, [ADR 0026](adr/0026-extension-settings.md)) is absent when the extension declares none.
`file` is a file name, such as `jpm-format.jsonc`, which the extension reads in the project's root and module folders:
an editor maps every file of that name there to the schema. `schema` is the absolute path of the schema file in the
extension's checkout (jpm checks it out when it is not yet; `jpm install` warns when the extension has no such file),
or an `https://` URL when the extension names one. A client on 1.4 ignores the field, as it ignores any it does not
know. `argument` is the kind of a value: `module`, `file`, `dir` or another word. The list holds the project's extensions
in the order of its `"extensions"`, or the global ones in the order they were added.

An extension describes itself in its own `project.jsonc`, under `"extension"`; [Extensions](extensions.md#the-manifest)
has the format, which jpm checks when it reads the manifest (`run`, `requires`, `breaks` and `resolve` are not part
of this record: they are for jpm, not for IDEs).

### Problem

The one shape for everything that is wrong: check results, and the `data` of every error.

| Field | Type | |
|---|---|---|
| `severity` | `error` or `warning` | |
| `message` | string | what is wrong |
| `location?` | {`file`: path, `line?`: integer (1-based), `column?`: integer (1-based)} | where |
| `hint?` | string | what to do next |
| `check?` | string | the check that found it, such as `jpm/unused-dependency` or `format/JavaFormat` |

This is the `JpmException` of today (message, location, hint) plus a severity and a check id. SARIF and
JUnit XML output of `jpm check` are made from the same records.

## 6. Errors

Errors are JSON-RPC errors. `data` is a `Problem` whenever jpm can say where and what to do.

| Code | Name | When |
|---|---|---|
| -32700, -32600, -32601, -32602 | JSON-RPC's own | unreadable JSON, not a request, unknown method, wrong params |
| -32001 | `ProtocolMismatch` | `initialize` with another major protocol version; `message` names both versions |
| -32002 | `NotInitialized` | a request before `initialize` |
| -32003 | `ProjectError` | what jpm reports as an error on the command line: a bad manifest, an out-of-date lock with `frozen`, a dependency that cannot be resolved; `data` is the Problem |
| -32800 | `Cancelled` | the client sent `$/cancelRequest` for it |

An unexpected failure inside jpm is `-32603` (internal error) with the exception's text, and the stack
trace as a `log` at level `debug`.

## 7. The client

The `api` module of jpm's repository, `dev.jpm.api`, holds the types above as records, the JSON reader and
writer (`dev.jpm.api.json.Jsonc`) and a client:

It is published as `dev.jpm:jpm-api` to `https://repo.thenextlvl.net/releases` with every jpm release:

```jsonc
"repositories": ["https://repo.thenextlvl.net/releases"],
"runtime": { "dev.jpm:jpm-api": "^0.12.0" }
```

```java
try (JpmClient jpm = JpmClient.start()) {            // finds the global jpm, starts `jpm api`, initializes
    Project p = jpm.load(Path.of("."), LoadOptions.sources());
    for (Module m : p.modules()) { ... }
}
```

- `JpmClient.start()` finds the global jpm: `JPM_EXE` when set, then `$JPM_HOME/bin/jpm`, `~/.jpm/bin/jpm`,
  then `jpm` on PATH. When there is none it throws `JpmNotInstalled`, which jpm-intellij answers by
  offering to install jpm (it never bundles one).
- Each method is a blocking call; `log` and `progress` go to listeners the caller can register.
- The module has no dependencies and targets the Java of the oldest IDE jpm-intellij supports (Java 21
  today).

## 8. Decisions

Reviewed and accepted:

1. **One `jpm api` process per client**, not a shared daemon: jpm-intellij keeps one per IDE window,
   maven-publish starts one per run. A daemon would bring locking and lifetime questions.
2. **No push notifications on change** in the first release: clients watch files and call `project/load`
   again; `lockfileChanged` tells a client's own reload from a user's edit.
3. **`<major>.<minor>` versions** (section 2): the same major is compatible, a minor only adds or fixes.
   This is the one exception to "no compatibility before 1.0": the protocol is what other programs build on.
4. **`schema/manifest` returns the schema itself**; jpm-intellij writes it where IntelliJ wants it.
5. **Names follow `jpm info`**, except `packages` (was `ideDependencies`), `folders` and `jdk`, which group
   fields.
