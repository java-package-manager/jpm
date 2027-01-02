# jpm

## 0.46.1

### Patch Changes

- `jpm test` runs the `wasmWasi` tests of Kotlin 2.5 on Node.js 24, which has WebAssembly's new exception handling behind a flag.

## 0.46.0

### Minor Changes

- `ext:` dependencies come from the extensions the project declares in `"extensions"`, in the version `project.lock` has, so a clone and CI build without `jpm add -g`. A global extension is used only when the project declares none with that name

### Patch Changes

- `ext:` dependencies are made up to four at a time, so projects with many of them, such as one for each Minecraft version, install and load faster
- `jpm self-update`, an undocumented alias of `jpm upgrade`, is removed: use `jpm upgrade`.
- Projects with many `ext:` dependencies load faster: the jars of an extension are read once, not for every dependency that has them, and like other jars only when they changed.

## 0.45.1

### Patch Changes

- An empty test folder no longer adds JUnit to a module: Git does not keep the folder, so `project.lock` was out of date in a clone and `--frozen` failed there.

## 0.45.0

### Minor Changes

- Extensions get a folder to cache in, `JPM_EXTENSION_CACHE` (`~/.jpm/extension-cache/<id>`), which `jpm cache` shows and CI can keep for all of them with one path.

## 0.44.0

### Minor Changes

- Git dependencies are fetched without the history of their repositories, into `~/.jpm/git-commits`: only the commits that are needed, as long as a branch or tag leads to them. Everything is cloned only when that does not work.
- `jpm update` and `jpm update --check` ask only the server a package is locked from, with every listed repository on it, which is much faster in projects with many repositories. `jpm update <dep>` and `--latest` still ask all of them.
- `project.lock` locks what Git dependencies are built with, and the repository each of those packages is in, so a first build searches no repository for them. `jpm install` does not write an up-to-date lock. `jpm add` and `jpm update` fail when they cannot lock all of it.

### Patch Changes

- Git dependencies are built up to four at a time, while the project itself compiles.
- On Windows, `jpm test` with redirected output no longer writes `?` instead of the test tree's lines when several modules are tested at the same time.
- The first build of a project with Git dependencies is faster: their commits are fetched at the same time and without the history of their repositories, what they need to be built is downloaded while the project compiles, and a package that `project.lock` says comes from a repository of a Git dependency is asked for there first.

## 0.43.0

### Minor Changes

- `jpm build` and `jpm test` are several times faster in workspaces: modules that do not need each other are compiled at the same time and share JVMs, a change to a module recompiles only the sources of other modules that see it, and an annotation processor that a module never uses no longer makes each compile a full one. `jpm build` now prints the modules it compiled before those it packaged
- `jpm test` and `jpm check` run tests in several JVMs at the same time: one for each workspace module, and more for a module whose tests take much longer than the others'. The output is still one module after another. Tests that share something outside their JVM, such as a port or a database, can now get in each other's way: `"splitTests": false` keeps a module's test classes in one JVM, and `"testJobs": 1` in the workspace root runs all tests one after another as before

### Patch Changes

- `jpm build` with nothing to do is about twice as fast: a jar is hashed and looked at once, and the build tools of a Git dependency are left alone when it is built already. Compilers start from an archive of their classes, recorded by the second build with a JDK
- A flat bundle that was built anew once is up to date again afterwards, instead of being bundled by every build
- Cached jars are hashed again only when they look changed, which makes a build with nothing to do about a third faster. `jpm install` and `--frozen` still read every jar
- The Java version each dependency was compiled for is kept in `~/.jpm`, so a clean build no longer reads every class of every jar

## 0.42.0

### Minor Changes

- `jpm lsp` compiles a module's Kotlin, Groovy and Scala when it starts and when one of their files is saved, and Eclipse's files name their classes, so the Java language server sees them
- Bindings to C libraries: a `.def` file in `src-native` or a native target's own source folder is bound with `cinterop`, and the bindings are linked into the module's programs, its tests and the modules that use it

### Patch Changes

- `jpm api` loads projects faster after a change: sources jars are downloaded eight at a time, a repository that refuses no longer makes jpm ask every other one again for what it does not have, and `"compile": false` leaves out compiling the workspace for clients that need no classes
  ---
  "jpm-api": minor
  ---
  
  `LoadOptions.compile`, `LoadOptions.forEditor()` and `JpmClient.classpaths(dir, modules, compile)`: load a project without compiling its modules, for IDEs (protocol 1.10)
- `jpm api` answers `project/classpaths` and `project/kotlin` from the last `project/load` as long as no `project.jsonc` or `project.lock` changed, instead of resolving again

## 0.41.0

### Minor Changes

- `jpm update` asks for the versions of all dependencies at once, over up to 10 connections, instead of one after another
- `jpm update --check` names the `project.jsonc` each outdated dependency is in, and no longer calls a dependency up to date that has a newer version outside its range
- Git dependencies on any host: `bitbucket:`, `gitea:` and `sourcehut:` next to `github:`, `gitlab:` and `codeberg:`, `git:git.example.com/user/repo` for any other server, over SSH too, and `jpm add https://gitlab.com/user/repo` takes a repository's address
- npm ranges take versions with any number of parts, such as `^0.103.3.1`

### Patch Changes

- Cloning and fetching Git repositories prints no lines of its own: the progress line names the repository
- What Git repositories and `jpm add` learn about versions is reused for 10 minutes, so that resolving over and over neither runs into rate limits nor fetches again; `jpm update` still asks every time
- An IDE can load a project whose code does not compile, for example after a library update with breaking changes, with its new dependencies
- A pinned jpm, an extension or a JDK tool no longer keeps running when the jpm that started it is ended, and `jpm api` ends when its client is gone

## 0.40.1

### Patch Changes

- Loading a project for an extension or an IDE compiles the modules a named module needs up to 8 at a time, and every javac starts with less overhead: after a change to most of 57 modules it takes 9 seconds instead of 39

## 0.40.0

### Minor Changes

- `JPM_SKIP_REQUIRES=1` skips the commands an extension requires, for callers that run its command several times

### Patch Changes

- Resolve what a Git dependency needs only to be built once per commit, ask repositories for a module's versions in parallel, and remember for a day which do not have it

## 0.39.0

### Minor Changes

- Extensions need not be written for the JVM: `"run": ["release:tool-{os}-{arch}"]` runs the program the GitHub release of the extension has for the platform, checked against its `SHA256SUMS`

## 0.38.1

### Patch Changes

- `jpm import --static` leaves out every dependency and repository of a Gradle `buildscript {}` block, however long the block is
- `jpm upgrade` and `jvm setup` on Windows replace and remove only their own shims: jpm knows them by their content, not by their size
- TestKit finds a Gradle plugin under test whose path has characters outside ASCII

## 0.38.0

### Minor Changes

- `jpm lsp` tells Eclipse's Java language server, which Zed, Neovim and Helix use, about the project: with `"eclipseFiles": true` in the editor's `initializationOptions`, it keeps `.project` and `.classpath` up to date

## 0.37.1

### Patch Changes

- `jpm publish` lets maven-publish 0.10 and newer publish modules with several Kotlin targets, which 0.37.0 still refused, and names the update when an older one is installed

## 0.37.0

### Minor Changes

- `jpm audit` and `jpm sbom` include the npm packages that Kotlin targets lock
- `project/kotlin` in the protocol builds what a Kotlin Multiplatform library is published as: the klib of every target, and the compiled declarations of the code that targets share. maven-publish 0.10 publishes such libraries with it
- Jars and bundles no longer depend on which vendor's JDK builds them: jpm compresses them itself, instead of with the zlib of the JDK
- The project's jpm: `"jpm"` in `project.jsonc` takes a range such as `~0.37.0` or `latest`, pinned in `project.lock`; `jpm update` moves it (`--latest` past the range or from an exact version, `--check` reports a newer one), and `jpm version` and `jpm upgrade` say when a project uses an older one than the installed jpm.
- `jpm update --latest` keeps the syntax a version is written in: `~1.2` becomes `~2.3`, `[1.0,2.0)` becomes `[2.3,3.0)`, `1.+` becomes `2.+`.
- Build Kotlin Multiplatform modules for WebAssembly (`wasmJs`, `wasmWasi`) and Kotlin/Native (`linuxX64`, `macosArm64`, `mingwX64`, `iosArm64` and the others) as further `kotlin.targets`, run the tests of a module on every target the machine can run, and install the npm packages that its libraries use. Tests in `test/` now run on every target: those only the JVM can compile belong in `test-jvm`

### Patch Changes

- Commands that download nothing start more than twice as fast, and `jpm check` finds unused dependencies several times faster
- Resolving for the first time makes less than a third of the requests and is about eight times faster: jpm uses the checksums that Maven Central and other repositories send with a file instead of asking for each, and loads POMs in parallel

## 0.36.2

### Patch Changes

- Changing a locked Git dependency to another branch, or from a commit to a branch, takes that branch instead of keeping the old commit. `project.lock` records the branch as `"ref"`; for a lock written before, run `jpm update <dep>` once

## 0.36.1

### Patch Changes

- `jpm update <dep>`, `jpm add` and `jpm remove` no longer fetch the Git dependencies they do not change, and say what they update instead of `Resolving dependencies`

## 0.36.0

### Minor Changes

- New command `jpm x` (also `jpmx`) runs extensions the project does not declare: a global one (`jpm x format check`), or any extension once (`jpm x format@0.20.0`, `jpm x github:owner/repo`). `jpm` itself now runs only the extensions the project declares, no longer global ones, and an extension says where it can be used with `"scope"`: `"project"`, `"global"` or `"any"`

### Patch Changes

- Several jpm processes in one project at the same time, such as `jpm test` and `jpm check`, no longer break each other's build output: one builds while the others wait, then use what it built
- Fewer requests to Maven repositories: a download that matches its checksum in `project.lock` no longer asks for the published one as well
- `jpm lsp` starts the language servers of extensions whose dependencies are in a repository only the extension names

## 0.35.0

### Minor Changes

- On a terminal, `jpm test` shows how far it is, test by test, below the output of the tests: how many are done, how many failed and which one runs now. Cloning, unpacking, compiling before the tests, reading a Gradle build and `jpm audit` say what they do and for how long. In logs and CI the output has no such lines.
- `"artifactName"` in `project.jsonc` sets the base name of the files in `dist/`: the jar, the bundle and the native binary. Published coordinates and file names keep the module's name.
- Incremental builds for modules with a module-info.java, with annotation processors that declare themselves incremental (as Gradle defines it, Lombok, MapStruct and AutoService among them), and for modules that mix Kotlin 2 and Java: only the sources a change affects are compiled again, and a failed build keeps the last output.
- Editors get a language server from jpm: `jpm lsp` shows the problems of `project.jsonc` while you type, completes its fields, values and cached dependency versions, and explains fields on hover.
- `jpm license <id>` warns about placeholders jpm does not fill in, such as `[SOFTWARE NAME]`, and `jpm check` about any left in the license file, such as `<year>` or `{fullname}`; those in the instructions of the Apache License and the GPL are left alone.
- `jpm check` has a new check, `module-requires`: it warns about a dependency that a module with a `module-info.java` uses but does not require, and names the `requires` line to add.
- Kotlin Multiplatform modules can be built for JavaScript: `"kotlin": { "version": "2.5.0", "targets": { "jvm": {}, "js": {} } }` compiles `src` for both targets, `src-jvm` and `src-js` for one, and links `dist/<name>-js/<name>.mjs`
- Extensions can declare a language server (`"lsp"` in their manifest) with the files it is for and what it does: diagnostics, formatting, range formatting or code actions. `jpm lsp` starts it when such a file is opened and passes its results on to the editor.
- The first build after a change to `project.jsonc` recommends `jpm clean`, in case something in the output is not up to date. An extension's settings file counts too when its manifest says `"affectsBuild": true` in `"settings"`.

### Patch Changes

- Scripts that jpm runs while it serves a protocol on its stdin (`jpm api`, `jpm lsp`) get an empty input instead of reading the protocol's messages.
- Commands run inside a workspace module whose folder is in another module's folder (`providers/citizens` next to the module `providers`) find the workspace, instead of failing with "no workspace module named ..." or making a project of its own; a pinned `"jpm"` version applies there too.
- Three changes to `project.jsonc` now reach the output without `jpm clean`: another `defineClass` no longer leaves the old class in the jar, another entry point in `main` is kept when `minify` is on, and generators run again when the version changes.
- Errors say why a file, network or process operation failed ("permission denied", "the host was not found", "no space left") instead of only repeating the file's name or printing null, name the file and line for everything that is wrong in a manifest or in project.lock, and show what to do next as a hint, also with `--quiet`: the closest option, script, module or dependency for a typo, `jpm import` in a folder with a Maven or Gradle build, the login variables of a repository that refuses. `jpm test` takes class names and patterns together.
- Builds give the same bytes in every language: in a locale with digits of its own, bundles named their nested jars with those, and in a Turkish one, the generated class of a module with an `I` in its name landed in another package.
- An extension runs on the JDK its own `"java"` names, the one it is built with, instead of any JDK on the machine: one for Java 25 no longer fails with `UnsupportedClassVersionError` where the default JDK is older, and the sources and javadoc jars `jpm maven-publish` writes no longer depend on the default JDK's version. When that JDK is missing and cannot be installed, the error names the extension and the JDK.
- `jpm build` says `Unchanged dist/app-1.0.0.jar` when there was nothing to do, instead of nothing, and `jpm test` in a workspace ends with the modules whose tests failed and the command that runs just those again.

## 0.34.0

### Minor Changes

- Tests without a declared test framework get JUnit 6 (6.1.3) instead of JUnit 5; modules targeting a Java older than 17 keep JUnit 5 (5.14.5).

### Patch Changes

- `jpm license <id>` says when it changed nothing.
- Modules of a workspace that ask for the same package with a range that takes pre-releases, such as `26.4+`, now resolve to the version each would get alone instead of failing with a conflict; and a range in the manifest gets the newest version it allows, no longer held back by a version a library's POM prefers (`jpm update` no longer moves such a package to an older build).

## 0.33.1

### Patch Changes

- A Maven repository that fails is skipped for 10 minutes by every resolution of the command, so `jpm add` and `jpm install` with extensions ask it, and warn about it, only once

## 0.33.0

### Minor Changes

- Workspace modules can compile against different versions of a dev dependency: when two modules ask for versions of a dev dependency (not "api", shipped by no module) that no one version satisfies, each resolves it on its own, in its own section of project.lock. `jpm why` and `jpm info` show each module's version.

### Patch Changes

- A Maven repository that fails (a server error, a rate limit, a timeout) is asked only once per run, so a repository that is down no longer costs a wait for every file

## 0.32.0

### Minor Changes

- `jpm api` reports each module's `javacArgs` in `project/load` (protocol 1.7), the workspace root's before the module's own, so tools that run javac on the sources (jpm-format's type-aware rules) compile them as jpm does.

## 0.31.0

### Minor Changes

- An alias call where no extension had anything to do (such as `jpm publish --module <name>` for a module that nothing publishes) now exits 3 instead of 0. Exit code 3 always means nothing to do, so callers such as `jpm changeset publish` can tell it from a release.

## 0.30.2

### Patch Changes

- "filter" now also replaces placeholders in the files annotation processors write next to the classes, such as Velocity's velocity-plugin.json

## 0.30.1

### Patch Changes

- Workspace modules inherit the root's `relocate`: its entries add to a module's own, the module's winning for the same package.
- Files that annotation processors write next to the classes, such as Velocity's velocity-plugin.json, are now kept and packaged into the jar instead of being dropped.

## 0.30.0

### Minor Changes

- `jpm api` serves `jvm/list` (protocol 1.6): every JDK `jpm jvm list` shows, with its home, version, distribution, origin, and whether it has `native-image`, jpm's debug symbols, or is the default. Editors no longer have to read `jvm list`'s output.

## 0.29.2

### Patch Changes

- A project uses a package in the shared download cache only if one of its own repositories serves it, so a project that resolves on one machine resolves on a fresh one, and the `repositories` check of `jpm check` gives the same answer locally and on CI. Listed versions are also cached per repository instead of per position in the list.

## 0.29.1

### Patch Changes

- A dependency compiled for a newer Java than the module's target no longer fails the build when the JDK that builds can read it: the build fails only when javac cannot (the dependency, or an annotation processor, is newer than the JDK), a runtime dependency newer than the target is a warning, and a dev dependency, which the platform provides, is fine
- jpm build --native and native extension builds pass --no-fallback only to GraalVM before 24: GraalVM for JDK 24 and newer have no fallback images and warned that the option is deprecated

## 0.29.0

### Minor Changes

- Native extensions run the binaries their GitHub release publishes for the platform (<name>-<os>-<arch>, checked against the release's SHA256SUMS) instead of building them with native-image on every machine; a binary that does not match fails the install, a release without one is built from source as before, and JPM_EXTENSION_BINARIES=0 always builds from source. A java: run of an extension also gets JPM_JAVA_HOME, its own JDK.
- A build fails with a clear error when a dependency is compiled for a newer Java than the module's target (runtimeOnly dependencies included), or an annotation processor for a newer Java than the JDK that builds, naming the dependency, how it comes in, and what to change
- `jpm java` is now an alias of `jvm` and behaves exactly like it. Breaking: `jpm java use <java>` sets the default JDK outside projects, as `jvm use` does; use `jvm use --project <java>` to set "java" in the manifest. `jpm java` without a command prints the help instead of listing JDKs (`jvm list` lists them)
- "minify" removes the dependency classes nothing in a flat bundle refers to; "include" limits it to some dependencies or packages, "exclude" keeps some (with both, include is ignored and jpm warns)

### Patch Changes

- `jpm check` no longer reports a dependency as unused when another dependency needs it and nothing else brings it in, and names the package to depend on when an unused dependency is the only one bringing in something that is needed (such as slf4j-api through slf4j-simple)
- `jpm jvm` without a command prints its help, as `jvm` does, and `jpm jvm --version` works; the development launcher `bin/jvm` runs `jpm jvm`, so jpm's java shim no longer answers in its place
- `jpm why` no longer shows paths that a dependency's `exclude` leaves out
- The unused-dependency hint says "runtime" instead of "run time"
- A workspace module's "repositories" are used: they add to the root's for the whole workspace, instead of being ignored

## 0.28.0

### Minor Changes

- `jpm init <name>` creates the project in a new folder `<name>` (a path like `apps/hello` creates the folders; the project is named after the last) instead of in the current folder; the folder may exist only if it is empty. `jpm init` without a name still creates the project in the current folder.
- jvm install <java> --debug-symbols (and jpm java install) also installs the JDK's native debug symbols next to its libraries, so gdb, lldb, perf and async-profiler can resolve the JDK's own frames; on an installed JDK it adds just them. Temurin, Semeru, SapMachine, Microsoft, Corretto and the JetBrains Runtime publish them; for other vendors jpm says so and installs the JDK alone. jvm list marks such JDKs with debug-symbols.
- `jpm audit` prints a more readable report: the vulnerable packages grouped, the most severe first, each with how the project gets it (a direct dependency of a module, or which dependency pulls it in), its vulnerabilities from the most severe down (severity, OSV id and CVE, the version that fixes it, the summary) and the command that fixes them (`jpm add <package>@<version>` with the version that fixes them all, or updating the dependency that pulls it in; a fix that OSV names for the other of Guava-style `-jre` and `-android` builds is shown for the build the project has), then a one-line summary with the counts by severity and how many have a fix. Lines wrap at the terminal's width (at most 100 columns); severities are colored unless colors are off. `--json` and the exit codes are unchanged. jpm-api's `Log.width()` gives the terminal's width.

### Patch Changes

- Tab completion works for `jvm` in fish too: `jvm setup` also writes `jvm.fish`, since fish loads completions per command and only found jvm's after a Tab on `jpm`. `jvm exec <java>` completes the programs in that JDK's `bin`, and `jvm use`, `list` and `setup` complete their own options.
- A global extension that the project also declares no longer clashes with it: `jpm add -g` and `jpm update -g` in such a project failed with "`jpm <command>` is a command of both <id> and <id>". Inside the project its own version wins.

## 0.27.0

### Minor Changes

- Extensions that declare a settings file should declare a check that validates it, so jpm check finds a bad file (ADR 0026): jpm install, jpm add and jpm add -g warn when an extension declares "settings" but no "checks".

## 0.26.0

### Minor Changes

- An extension may declare its settings file and that file's JSON Schema, `"settings": { "file": "jpm-format.jsonc", "schema": "jpm-format.schema.json" }` in its `"extension"` block (ADR 0026): `file` is a file name read in a project or module folder, `schema` a path inside the extension or an `https://` URL. The protocol is 1.5: `extensions/list` gives each extension's `settings`, with the schema as the absolute path of the file in the installed extension, so editors map the file to its schema without a `"$schema"` line; jpm-api's `Extension` has it as `settings` (`Extension.Settings(file, schema)`, null without), and its constructor without it stays. `jpm install`, `jpm add` and `jpm add -g` warn when an extension declares a schema file it does not have

## 0.25.0

### Minor Changes

- Native extensions: the "nativeArgs" of an extension's own manifest go to native-image when jpm builds it natively (and are part of the binary's key, so changed arguments build again), and every `java:<class>` run of an extension, native or on the JVM, gets `JPM_EXTENSION_CLASSPATH` (its runtime classpath) and `JPM_EXTENSION_JAVA` (the `java` jpm runs it with), so that a native extension can start a class on a JVM.

## 0.24.0

### Minor Changes

- An extension's option may declare a short form, `"short": "-m"` (ADR 0025): jpm accepts `-m value` and `-m=value`, passes the extension the long form, shows `-m, --module <module>` in help and completes short forms after `-`. On an alias, an extension whose short form means another option than an earlier extension's is left out, with the warning that recommends `"breaks"`. The protocol is 1.4: options in `extensions/list` carry `short`, which jpm-api's `Extension.Option` has as `shortName` (its constructor without it stays)
- Extensions can run natively (ADR 0024): an extension that declares `"native": true` in its `"extension"` block is built with native-image, from a GraalVM of its own Java version (installed when missing), when `jpm install`, `jpm add`, `jpm update`, `jpm add -g` or `jpm update -g` installs or updates it, one binary for every `java:<class>` it runs. Its commands, checks, `after` and `resolve` then start that binary instead of a JVM. A build that fails leaves it on the JVM with one warning, the binaries are kept in `~/.jpm/native` (`jpm cache clean native`), and `JPM_NATIVE_EXTENSIONS=0` turns native builds off

## 0.23.0

### Minor Changes

- breaking: extensions declare what they run in the `"extension"` block of their manifest (ADR 0023): an `id`, commands with `run`, `requires`, `aliases`, arguments and options, `after`, `resolve` and `checks`. jpm checks every call against them before it runs anything (exit 2), exits 127 on an unknown command, runs every extension on an alias such as `jpm publish` (with `--fail-fast` and `--parallel`), and refuses extensions whose commands clash. Global extensions move to `~/.jpm/global/<id>` without launchers, `jpm-<name>` programs on `PATH` are no longer extensions, jpm-publish is now maven-publish, and the protocol is 1.3 (the `Extension` record replaces `ExtensionDescriptor` in `extensions/list`). Extensions without an `id` must be updated

### Patch Changes

- fix a workspace module not being recompiled when a module it depends on changes a constant it inlines or a signature it calls; a change to a method body there still does not recompile it

## 0.22.5

### Patch Changes

- fix `jpm update --latest` removing options such as `"exclude"` from dependencies, and rewriting ranges that already resolve to the newest version

## 0.22.4

### Patch Changes

- fix downloads of the same file at the same time failing on Windows

## 0.22.3

### Patch Changes

- fix downloads of the same file at the same time failing with "Could not read ... .sha1.download" or "Could not write ... .from"

## 0.22.2

### Patch Changes

- A GPL-3.0 license file is no longer detected as AGPL-3.0

## 0.22.1

### Patch Changes

- `jpm start` and `jpm dev`: every module on the module path reads the class path, not only the one with main, so a workspace module using a non-modular dependency no longer fails with IllegalAccessError
- Git dependencies built with Gradle are imported again by each jpm version, so a fixed importer replaces a broken cached import; repositories in a `publishing` block and URLs the build computes (`$channel`) are no longer used to download dependencies.

## 0.22.0

### Minor Changes

- `jpm update` lists exactly what changed at the end: each range `--latest` rewrote, then each package that was updated, added or removed, extensions and isolated modules included, instead of a list per graph mixed into the output

### Patch Changes

- jpm dev no longer restarts the app when an editor saves through a temporary or backup file next to a source file, and jpm test --watch no longer runs the tests again for one
- Jars and bundles are the same bytes in every time zone: entry times no longer move with the machine's time zone. Jars an older jpm kept between builds, Git dependencies' included, are built again once.

## 0.21.0

### Minor Changes

- Progress bars on the terminal while jpm resolves dependencies, downloads packages and builds or tests the modules of a workspace
- On Windows, scripts run in sh like everywhere else: the sh on PATH, else the one that comes with Git for Windows, so a script in sh syntax works on every OS. Without either they still run in cmd /c
- Tab completion completes arguments, not just commands and options: script names, entry points, dependencies, modules, profiles, license ids, check names and installed JDKs, with descriptions in zsh and fish. `jvm` completes too.
- In GitHub Actions, errors and warnings are annotations on their file and line (`JPM_ANNOTATIONS=0` turns them off), and jpm colors its output in the logs of CI services that show colors; errors are red across the whole line, warnings orange, debug messages yellow

### Patch Changes

- `jvm list` lines up its columns, shows where each JDK came from (jpm, IntelliJ, SDKMAN, system) and names GraalVM the way you type it; `jvm remove` takes a folder name or path, says which tool installed a JDK it will not remove, and suggests the closest name for a typo
- The error for a "jpm" range gives the first version that can be pinned as its example
- On Windows, a script whose command has a character no path may hold, such as ", runs instead of failing with "unexpected failure: InvalidPathException"

## 0.20.0

### Minor Changes

- `"jpm": "0.20.0"` in the workspace root pins the jpm version a project runs with: any jpm installs that release once into ~/.jpm/versions and runs the project's commands with it. One released version, 0.20.0 or later; `jpm upgrade`, `jpm jvm`, `--version` and `-g` commands keep the installed jpm, and `JPM_NO_PIN=1` runs any command with it

## 0.19.0

### Minor Changes

- Breaking: `jpm outdated` is gone. `jpm update --check` reports what a project would update, extensions included: each dependency and extension with a newer version within its range, and a newer one outside it with the `jpm update --latest` that moves to it, as `jpm update -g --check` does for global extensions. It takes names and keys like `jpm update` and changes nothing
- `jpm update --extensions` updates only the project's extensions, with their own packages, and leaves its dependencies as locked; with `--latest` it moves only the extensions past their versions, and with `--check` it reports only on them

### Patch Changes

- `jpm update --latest` moves the project's extensions past their versions too, rewriting "extensions", and `jpm update` takes an extension by its name (`jpm update format`) as well as by its key

## 0.18.0

### Minor Changes

- Breaking: "extensions" in project.jsonc declares extensions only. Any other key, such as "publish": { ... }, is an error: extensions read their settings from their own files (jpm-publish.jsonc, jpm-format.jsonc, jpm-changeset.jsonc). The warning about settings for undeclared extensions is gone, the schema no longer describes jpm-publish's settings, `jpm import` writes Spotless's settings to jpm-format.jsonc (with "java" for the formatter, as jpm-format 0.8 reads), and `jpm remove` drops an "extensions" object it empties

## 0.17.0

### Minor Changes

- `jpm update -g --check` reports the updates of global extensions without installing them

## 0.16.0

### Minor Changes

- The installer and `jvm setup` now set up tab completion for jpm in bash, zsh and fish, and `jpm upgrade` keeps it current. `JPM_NO_COMPLETIONS=1` leaves it out.

## 0.15.0

### Minor Changes

- Protocol 1.2: `dependencies/resolve` takes Git dependency keys too when it is given the project's `dir`, and builds them, so tools can load a library from a Git repository (jpm-format's formatters from Git)
- Kotlin compiles per file: a change recompiles the file and the files that use its classes, instead of the module
- Known extensions: `jpm add publish`, `jpm add format` and `jpm add changeset` (also with `-g`, `@<version>` or `#<branch>`) add jpm's own extensions by name, and running one that is not installed says how to add it
- Signatures: with `"trustedKeys"` (key fingerprints and the packages each may sign) in the workspace root, `jpm install` checks the OpenPGP signature published next to every jar: a signed jar must be signed by a trusted key and match its signature
- `project.lock` records the repository each Maven package came from, and jpm looks there first, then on the same host, then in the other repositories, so it asks fewer repositories for every file; `jpm check` warns about a listed repository no locked package comes from
- Protocol 1.2: `dependencies/resolve` resolves Maven dependencies in a graph of their own, downloads them and returns their jars, for tools that load a library at run time (`JpmClient.resolve`)
- `jpm import` translates Spotless (`spotless-maven-plugin`, Gradle's `spotless { }`) into jpm-format's settings: the Java formatter, unused imports, import order and license header, and the steps for other files as `"files"`
- Protocol 1.2: `dependencies/search` finds Maven coordinates by name, from jpm's download cache and Maven Central's search (`JpmClient.search`), so editors can complete `group:artifact`
- A minimum release age: `"minimumReleaseAge"` in the workspace root makes jpm pick only versions at least that old, and `jpm check` fails on a younger locked version unless `"releaseAgeExceptions"` names it.

### Patch Changes

- `jpm check` warns about a `"filter"` glob that matches no resource, and fails on one that is not a glob.

## 0.14.0

### Minor Changes

- Protocol 1.1: `dependencies/versions` gives the versions the Maven repositories have of each dependency and the newest release, for editors to complete versions and show updates.
- Hot reload: `jpm dev` redefines the classes a code change touches in the running JVM instead of restarting it (method bodies on any JDK, structural changes too on JetBrains Runtime), and restarts when that is not possible; `jpm dev --restart` always restarts.
- `jpm doctor` checks the machine (PATH order, shims, shell setup, JDKs and the default one, jpm's home and caches, whether the Maven repositories answer) and says what to fix; it exits 1 on an error.
- Private Maven repositories: credentials come from `JPM_REPO_<HOST>_USERNAME` and `_PASSWORD`, or `_TOKEN`, sent only over HTTPS and never along a redirect to another host; a 401 or 403 names the variables to set.
- Groovy and Scala sources: `"groovy"` and `"scala"` set the compiler version for a module's .groovy and .scala sources, compiled before javac and together with the Java sources (src/main/groovy and src/main/scala in the maven layout).
- Code generators: a script with `"generates": "sources"` or `"resources"` runs before compiling into its own folder (`JPM_GENERATED`), again only when its `"inputs"` change, and that folder joins the module's sources or resources; scripts that are not .java files get their dependencies in `JPM_SCRIPT_CLASSPATH`.
- `jpm test --reports <dir>` writes JUnit XML reports for CI, one folder per module in a workspace.
- `jpm sbom` writes a CycloneDX 1.6 software bill of materials (JSON) for the locked dependencies: package URLs, SHA-256 hashes from project.lock, licenses from POMs, whether each package ships at run time, and the dependency graph; the same lock gives the same file. `-o <file>` writes it to a file.
- `jpm test --trace` runs the tests under the native-image tracing agent and merges what they use into the configuration `jpm build --native` reads, leaving out what JUnit and the test classes do.
- Workspace-wide commands: `jpm run -r <script>` runs a script in every workspace module that has it, in build order; `--filter <pattern>` (like pnpm's: names and globs, `./folders`, `pattern...` with dependencies, `...pattern` with dependents, `!pattern` to leave out) picks modules for `jpm run`, `jpm build` and `jpm test`.
- POM profiles: profiles activated by `jdk` (the project's "java"), `os`, `property`, `file` or `activeByDefault` add their properties, managed versions and dependencies when POMs are read; changing "java" resolves again.
- Licenses: `jpm license <SPDX id>` sets "license" and writes LICENSE from SPDX's text (`jpm init --license` too); the schema lists every SPDX id; `jpm import` takes the license from the POM or the license file; `jpm check` reports ids that are not on the SPDX list and a "license" that does not match the license file.
- `jpm install` resolves merge conflicts in project.lock: it reads both sides, starts from the higher version of each package and resolves again; `--frozen` fails on a lockfile with conflict markers.
- `jpm cache size` shows how much space each of jpm's caches uses; `jpm cache clean [cache...]` deletes them (all, or the ones named), keeping installed JDKs, global extensions and shims.
- Extensions from Git are built with the JDK their own "java" names, so an extension whose "javacArgs" open JDK modules (such as jpm-format) builds in projects on any JDK
- Checksums: every file downloaded from a Maven repository is checked against the checksum the repository publishes (.sha512, .sha256 or .sha1), and project.lock pins each package's POM too ("pom"), so a POM that changed under a locked version fails.
- `jpm test --watch` runs the tests again whenever a source, test, resource or manifest changes.
- `jpm audit` reports the locked dependencies with known vulnerabilities from the OSV database (id and CVE, severity, the version that fixes it, and how the project gets the package), and exits 1 when there are any; `--ignore <id>` accepts one, `--json` prints them as JSON.

### Patch Changes

- CI runs the end-to-end tests on Windows too, on the JVM and on the native binary.
- The documentation moved into docs/: a page per topic, with the command reference generated from the command registry and the manifest field reference from the schema.
- On Windows, jpm deletes read-only files when it cleans up a folder, such as the Git objects of a `jpm patch` checkout, so `jpm patch --commit` no longer fails there.
- The project.jsonc schema describes every field, so editors show documentation on hover for all of them.
- `jpm init` and `jpm import` add .cache/, dist/ and .env.local to an existing .gitignore (one an IDE created, say) instead of leaving it without them.
- `jpm audit` sends each package to OSV with its fields in a fixed order, so the same lock always gives the same request.
- The README is for users now: what jpm is, installing, five minutes with it, the everyday commands, and links into docs/.

## 0.13.0

### Minor Changes

- `jpm upgrade --canary` installs the newest prerelease (such as 0.13.0-beta.0 from jpm-changeset's prerelease mode) or release, whichever is newer; a jpm on a prerelease hears about newer prereleases. jpm no longer builds a canary of every commit.

### Patch Changes

- Git dependencies follow a repository that moved: jpm's mirrors in ~/.jpm/git fetch from the URL the dependency names now (or JPM_GIT_BASE_<HOST>), not the one they were first cloned from.
- Updated dependencies: jpm-api@0.13.0
