# Dependencies

Dependencies go in `"runtime"`, `"dev"` and `"test"`, keyed by what they are:

- `group:artifact`, or `group:artifact:classifier`: a Maven package
- `github:user/repo`, `gitlab:…`, `codeberg:…`, `bitbucket:…`, `gitea:…`, `sourcehut:~user/repo` or `git:host/user/repo`,
  with `/module` for a module of a workspace: a Git repository (see [below](#git-dependencies))
- `workspace:module`: another module of the same workspace
- `gradle:api`: the Gradle API (see [Gradle plugins](building.md#gradle-plugins))
- `ext:extension/name`: made by an extension (see [below](#dependencies-from-extensions))

## Versions

Versions can be written in Maven's, Gradle's or npm's syntax, for Maven and Git dependencies alike:

| Syntax | Examples | Means |
|---|---|---|
| exact | `1.2.3`, `=1.2.3`, `1.2.3!!` | that version (for Git dependencies a bare `1.2` is npm's `1.2.x`) |
| Maven range | `[1.0,2.0)`, `[1.5,)`, `(,1.0]`, `[1.0]`, `(,1.0],[1.2,)` | `[` `]` include the end, `(` `)` exclude it |
| Gradle range | `]1.0,2.0[`, `[1.0,2.0[` | reversed brackets exclude the end |
| Gradle prefix | `1.+`, `1.2.+`, `+` | the newest version starting with `1.`, `1.2.`, or any; as in Gradle, snapshots and pre-releases count |
| caret / tilde | `^1.2`, `^0.2.3`, `~1.2.3`, `~1` | compatible changes; `~` patch changes (minor for `~1`) |
| comparisons | `>=0.1`, `>1.0 <=2.0`, `1.0 - 2.0` | combined with spaces; a hyphen gives both ends |
| wildcards | `1.x`, `1.2.*`, `*` | any value in that position |
| alternatives | `^1 \|\| ^2` | either range |
| newest | `latest.release`, `RELEASE`, `latest.milestone`, `latest.integration`, `LATEST` | the newest release; with milestones; with snapshots too |
| strict, preferring | `[1.0,2.0)!!1.5` | that range, 1.5 when it is published |

Ranges compare versions the way Maven orders them, so qualifiers work: `^33` matches `33.4.8-jre`. A version can have
any number of parts, in every syntax: `^0.103.3.1` takes 0.103.3.1 and later below 0.104, `~1.2.3.4` stays below 1.3, and
`1.2.3.x` takes what starts with 1.2.3.
Pre-releases (alpha, beta, milestone, rc) and snapshots are only chosen when the range names one, as in
`^1.3.0-beta`, or asks for them (`latest.milestone`, `latest.integration`, Gradle's `+` versions).

Modules of a workspace share one version of each package. When several modules (or a module and a library)
ask for the same package, jpm takes the newest version that every one of the requirements would take on its
own: two modules asking for `26.4+` get the same pre-release that one of them gets alone. A version a library's
POM names is only a preference: it is used when no module of the project asks for the package itself, so a
range in the manifest always gets the newest version it allows.

A dependency is a version string, or an object with options:

```jsonc
"runtime": {
  "org.lwjgl:lwjgl:natives-linux": "3.3.4",                              // classifier: third part of the key
  "org.slf4j:slf4j-simple": { "version": "2.0.16", "runtimeOnly": true }, // on the runtime classpath only
  "com.example:lib": { "version": "1.2", "exclude": ["commons-logging:commons-logging", "org.unwanted:*"] }
},
"dev": {
  "io.papermc.paper:paper-api": { "version": "26.3.build.+", "api": true }  // consumers compile against it too
}
```

An `exclude` (`"*"` leaves out everything the dependency brings in) applies to the packages reached through
that dependency only, as in Maven: a package another dependency also brings in stays. `jpm why <dep>` shows
the paths that bring it in.

What reaches the projects and modules that depend on this one, like Gradle's configurations:

| Declared as | Gradle | Here | Consumers compile | Consumers run, bundles |
|---|---|---|---|---|
| `runtime` | `api` | compile, run | yes | yes |
| `runtime` with `"runtimeOnly": true` | `runtimeOnly` | run | no | yes |
| `dev` | `compileOnly` | compile | no | no |
| `dev` with `"api": true` | `compileOnlyApi` | compile | yes | no |

`"api": true` is for APIs a platform provides, such as a server API that consumers' code uses too. Published
with maven-publish, it is in the Gradle Module Metadata (compile only) and `provided` in the POM.

A dependency can be in both `dev` and `test`, with the same version: compiled against, run with in tests,
not shipped. Use this for a platform API that tests run against, like Gradle's `compileOnly` plus
`testImplementation`. `jpm add --dev` and `jpm add --test` keep the other entry and give it the same version.
A `runtime` dependency in `test` too is ignored there, with a warning, since tests have every runtime
dependency already. In `dev` too, it is ignored with a warning when the versions match and is an error
when they do not.

Exclusions apply to everything the dependency brings in, as in Maven. `jpm add g:a:classifier@1.0` adds a
classified jar.

A `test` dependency on a workspace module can bring that module's compiled tests too, like Gradle's test
fixtures: `"test": { "workspace:lib": { "version": "*", "tests": true } }` puts `lib`'s test classes (its base
classes and helpers) on this module's test classpaths. `lib`'s tests are not run with this module's.

## Repositories

Maven Central is always searched. Other Maven repositories go in `"repositories"`
(in a workspace, on the root manifest or a module's, which adds to the root's for the whole workspace), and `jpm add -r <url> <dependency>` adds one for you:

```sh
jpm add -r https://repo.example.dev/releases com.example:lib:1.0.0
```

`project.lock` records which repository each Maven package came from (`"repository"`, left out for Maven
Central), and jpm looks for the package there first the next time: for a new version too, then in the other
repositories on the same host (such as `/releases` and `/snapshots` of one server), and only then in the rest.
So a project with many repositories does not ask each of them for every file. `jpm check` warns about a
listed repository that no locked package comes from.

A repository that fails (a server error, a rate limit, a timeout, no connection) is not asked again for 10
minutes: jpm warns once and goes on with the others, so a repository that is down costs one wait, not one
per file, also when one command resolves the project and its extensions. The next run asks it again.

**How often jpm asks.** jpm has at most 10 connections open at a time, to Maven repositories and Git servers together.
What a repository answered is reused, by later runs too, so that resolving again and again costs no requests: the versions
that a range in a manifest can take for a day, those that `jpm add` and `jpm x` pick the newest from for 10 minutes, and a
Git repository's tags and branches for 10 minutes. What is not in a Git repository as it was fetched is looked for again
at once. `jpm update`, with `--check` too, always asks, but only the server that `project.lock` has a package from (every
repository you list on it, such as `/releases` and `/snapshots`), unless it has no version that fits. When a library
moved to another server, `jpm update <dep>` finds it: with a name, or with `--latest`, every repository is asked.

The download cache (`~/.jpm/repository`) is shared by every project, but a project uses a cached file only
if one of its own repositories serves it, so a project that resolves on your machine resolves on a fresh one
too. Next to each file, a `.from` file remembers which repositories serve it and which do not; a repository
it does not mention yet is asked once (a `HEAD` request, the file is not downloaded again). Offline, the
cache is used as it is.

A repository that needs a login reads it from the environment, never from `project.jsonc`:
`JPM_REPO_<HOST>_USERNAME` and `JPM_REPO_<HOST>_PASSWORD` (basic authentication), or `JPM_REPO_<HOST>_TOKEN`
(a bearer token), where `<HOST>` is the repository's host in upper case with every character other than a
letter or digit as `_`. For `https://repo.example.dev/releases` that is `JPM_REPO_REPO_EXAMPLE_DEV_USERNAME`
and `_PASSWORD`; for GitHub Packages (`https://maven.pkg.github.com/<owner>/<repo>`),
`JPM_REPO_MAVEN_PKG_GITHUB_COM_USERNAME` and a token as `_PASSWORD`. Credentials are sent only over HTTPS (or
to this machine), and not along a redirect to another host. A repository that answers 401 or 403 gets an
error that names the variables to set.

## Resolution

Maven and Git packages live in one graph and conflicts are settled the same way for
both: every hard constraint must hold — anything declared in a manifest, and any range anywhere — and
among the versions that satisfy them the highest wins. Plain versions inside POMs are soft. Locked
versions are kept while they still satisfy the constraints, so editing one dependency does not move
others. POMs are read with parent inheritance, property interpolation, `dependencyManagement`, imported
BOMs, exclusions, optional/provided/test scopes, relocation and profiles: a profile is active by `jdk` (the
project's `"java"`, or jpm's own when it has none), `os`, `property` (system properties, and the environment
as `env.X`) and `file` (POMs on disk only), all that it gives holding, or `activeByDefault` when no other
profile of that POM is; its properties, managed versions and dependencies apply. Changing `"java"` resolves
again, since it can change which profiles are active. For libraries published by Gradle, the
Gradle Module Metadata next to the POM decides what is needed when: `compileOnlyApi` dependencies (which
the POM lists as `compile`) are on the compile classpath only, never at run time or in bundles, and
`implementation` and `runtimeOnly` dependencies are on the runtime classpath only.
The resolver is jpm's own rather than an embedded Maven Resolver or Coursier, so that jpm has no
dependencies and builds as a native image.

For libraries published with Gradle Module Metadata, the metadata also says where a Kotlin Multiplatform
library's JVM classes are: `io.mockk:mockk` resolves to `io.mockk:mockk-jvm`, as in Gradle. For a module with other
[Kotlin targets](building.md#kotlin-multiplatform), each target is resolved on its own, with every library in its
variant for it, and has its own section in `project.lock`.

## Git dependencies

A repository is named by its host's shorthand, or by the server and path:

| Key | Repository |
|---|---|
| `github:user/repo` | `https://github.com/user/repo.git` |
| `gitlab:user/repo` | `https://gitlab.com/user/repo.git` |
| `codeberg:user/repo` | `https://codeberg.org/user/repo.git` |
| `bitbucket:user/repo` | `https://bitbucket.org/user/repo.git` |
| `gitea:user/repo` | `https://gitea.com/user/repo.git` |
| `sourcehut:~user/repo` | `https://git.sr.ht/~user/repo` |
| `git:git.example.com/user/repo` | `https://git.example.com/user/repo` |
| `git:git.example.com/group/team/repo.git` | a path of another depth ends in `.git` |
| `git:ssh://git@git.example.com/user/repo` | over SSH |

Each can be followed by `/module`. `jpm add` takes a repository's address too, such as
`jpm add https://gitlab.com/user/repo` or `jpm add git@git.example.com:user/repo.git`, with `@<version>` or `#<branch>` after
it, and writes the key.

Git dependencies go through the system `git` (so SSH keys and credential helpers work). Only
the commits that are needed are fetched, without their history, into `~/.jpm/git-commits`. Versions are ranges in any of the syntaxes above matched against tags,
exact tags, branches (`main`, or `#main` to say it is a branch; a tag of the same name wins over `main`) or
commits. A tag must match the version in that commit's manifest (when following a branch, a tag that does
not is ignored); untagged commits are versioned like `1.3.0+a1b2c3d`. The `"repositories"` a Git
dependency's manifest lists are searched too, after the project's own, for what it depends on. Git packages are built from source with the consuming project's resolved versions
and cached in `~/.jpm/builds`, keyed by commit, patch, define values, classpath and JDK. They are built with
the project's JDK; an extension is built with the JDK its own `"java"` names (see [Extensions](extensions.md)).
A repository
without a `project.jsonc` is imported from its `pom.xml` or Gradle build (see
[Importing](importing.md)); one with neither fails with a clear error.

Timestamped snapshot versions (`0.1-20240720.200737-2`) can be asked for by name, as in Gradle: they are read
from the folder of their `-SNAPSHOT` version.

## The lockfile

`project.lock` is sorted JSONC with one line per package: exact version, tag and commit
for Git (and `"ref"`, the branch or commit it was asked for by, so asking for another one is noticed), a SHA-256 for Maven jars (verified on every install) and for their POMs (`"pom"`, verified when
resolving), the repository a Maven package came from when it is not Maven Central (`"repository"`), and its
edges. It is reused as long as the declared dependencies are unchanged; `jpm install` then only reads it. `"build"` has
what each Git dependency needs only to be built, in a graph of its own. A version that nothing uses any more is not kept.

**What `jpm update` changed.** When it is done, `jpm update` lists every change once, at the end: each range
`--latest` rewrote in a manifest (`Changed`), then each package of `project.lock` that moved to another version
or commit (`Updated`), came in (`Added`) or went (`Removed`), transitive ones included; a package of an
extension, an isolated module or a module's own dev versions (see [Workspaces](workspaces.md)) says which. When
nothing moved, it says so.

`jpm update <dep>`, `jpm add` and `jpm remove` ask the network only about what they change. Every other package keeps
its locked version as long as that fits, and a locked Git dependency is not fetched, so a tag that was moved or
deleted is noticed by `jpm update`, or by updating that dependency by name.

`--latest` changes only the version: options such as `"exclude"` stay. A range that already resolves to the newest
version stays as written, so `^3.2.7` is kept when 3.2.7 is the newest. Every other one keeps the syntax it is
written in, with its brackets, operators and number of parts. With 2.3.1 as the newest version:

| Written | Becomes | |
|---|---|---|
| `1.2.3`, `=1.2.3`, `1.2.3!!`, `[1.2.3]` | `2.3.1`, `=2.3.1`, `2.3.1!!`, `[2.3.1]` | an exact version stays exact |
| `~1.2.3`, `^1.2`, `~1` | `~2.3.1`, `^2.3`, `~2` | |
| `1.+`, `1.2.+`, `1.x`, `1.2.*` | `2.+`, `2.3.+`, `2.x`, `2.3.*` | |
| `[1.0,2.0)`, `[1.0,2.0[`, `>=1.0 <2.0` | `[2.3,3.0)`, `[2.3,3.0[`, `>=2.3 <3.0` | both ends move, as far apart as they were |
| `(,1.0]`, `[1.0,2.0]`, `>=1.0 <=2.0` | `(,2.3.1]`, `[2.3,2.3.1]`, `>=2.3 <=2.3.1` | an upper end that is included becomes the newest version |
| `[1.0,2.0)!!1.5` | `[2.3,3.0)!!2.3.1` | |
| `^0.1 \|\| ^1.2`, `(,1.0],[1.2,2.0)` | `^0.1 \|\| ^2.3`, `(,1.0],[2.3,3.0)` | the last alternative moves |

A lower end that is left out, as in `(1.0.0,2.0.0)`, becomes the newest version below 2.3.1. In the rare case that a syntax
cannot name the newest version (`1.2.+` when that is `3`), it becomes that version, or `^3` for a Git dependency.

**Merge conflicts in `project.lock`.** Do not resolve them by hand: `jpm install` reads both sides of every
conflict, starts from the higher version of each package, resolves again and writes a clean lockfile.
`jpm install --frozen` fails on a lockfile with conflict markers, so CI never builds from one.

## Supply chain

**Checksums.** Every file downloaded from a Maven repository is checked against the strongest checksum the
repository sends with it or, when it sends none, publishes next to it (`.sha512`, `.sha256` or `.sha1`); one that
does not match is deleted and the install fails. A file that matches its checksum in `project.lock` needs no other. See [ADR 0017](adr/0017-checksums.md).

**Signatures.** With `"trustedKeys"` in the workspace root, jpm checks the OpenPGP signature (`.asc`) that a
Maven repository publishes next to each jar. Each key is named by its full fingerprint, with the packages it
may sign: a group, a group with `*`, `group:artifact`, or `*`.

```jsonc
"trustedKeys": {
  "BFCD 855F E7DC 80E9 1F2D 06BA 9E15 3708 47B8 D788": "com.example",
  "ABA6E444CCEEB44EE78C293B28DEA147D8ED39D9": ["org.apache.*", "com.google.guava:guava"]
}
```

A signed jar must be signed by a key that is trusted for it (or by one of its signing subkeys), and the
signature must match the jar; otherwise the install fails before `project.lock` is written, and the error
names the key that signed it. A jar without a published signature passes. Keys are fetched by fingerprint
from [keys.openpgp.org](https://keys.openpgp.org) (`JPM_KEYSERVER` names another server) into `~/.jpm/keys`;
a key that is not published there can be put in `~/.jpm/keys/<FINGERPRINT>.asc` (`gpg --armor --export`).
RSA, Ed25519 and NIST P-256/384/521 keys are supported. See [ADR 0019](adr/0019-signatures.md).

**Minimum release age.** A compromised release is usually found and pulled within days, so a project can
wait that long before it takes a new version. In the workspace root:

```jsonc
"minimumReleaseAge": "7 days",
"releaseAgeExceptions": { "com.example:lib": "1.4.2" }
```

With it, jpm takes the highest version that is old enough whenever it picks one: `jpm add` without a
version, `jpm update`, `--latest`, and ranges in manifests and POMs. When no version that fits is old enough, it
takes the newest and warns. `jpm check` fails on every locked version that is younger than the minimum (Maven
versions and Git tags, transitive ones and extensions included), however it got into `project.lock`. The only
way past it is an exception for that package and version, added by hand; the error shows the one to add, and
`jpm check` warns about one that is no longer needed. A Maven version's age comes from the `Last-Modified`
time its repository sends for the POM, a Git tag's from its date. Snapshots and Git branches and commits are
not checked. See [ADR 0018](adr/0018-minimum-release-age.md).

**Vulnerabilities.** `jpm audit` asks the [OSV](https://osv.dev) database about every locked package (Maven
packages by name and version, Git packages by commit, and the npm packages of
[Kotlin targets](building.md#kotlin-multiplatform), as `npm:<name>`) and prints the vulnerable ones, the most severe first.
Each package comes with how the project gets it (a direct dependency of a module, or which dependency pulls
it in), its vulnerabilities from the most severe down (severity, OSV id and CVE, the version that fixes it,
the summary), and what to run: `jpm add` with the version that fixes all of them, or, for a package that
another one pulls in, updating that one. A one-line summary closes the report:

```
org.springframework:spring-core 5.3.0  2 vulnerabilities
  runtime dependency of app, pulled in by org.springframework:spring-web
  HIGH      GHSA-jmp9-x22r-554x  CVE-2025-41249  no fix yet
            Spring Framework annotation detection mechanism may result in improper authorization
  MODERATE  GHSA-6gf2-pvqw-37ph  CVE-2021-22060  fixed in 5.3.14
            Log entry injection in Spring Framework
  -> update org.springframework:spring-web, or `jpm add org.springframework:spring-core@5.3.14`
     (fixes 1 of 2)

Details: https://osv.dev/<id>. `jpm audit --ignore <id>` accepts one that does not apply.
error: 2 vulnerabilities in 1 package: 1 high, 1 moderate; 1 has a fix
```

Lines wrap at the terminal's width (at most 100 columns), and severities are colored unless colors are off
(`--color=never`, `NO_COLOR`). Without findings it prints `Audited 9 packages: no known vulnerabilities`. It
exits 1 when there is one, so it can run in CI. `--ignore <id>` accepts one (an OSV id or a CVE), and `--json`
prints them as JSON. `JPM_OSV_URL` points it at another OSV server.

**SBOM.** `jpm sbom` writes a [CycloneDX](https://cyclonedx.org) 1.6 software bill of materials (JSON) for
the locked dependencies of every module: each package with its package URL, the SHA-256 from `project.lock`,
its license from its POM, and `"scope": "required"` when it ships at run time (`"excluded"` for dev and test
dependencies), and the dependency graph. The npm packages that Kotlin targets lock are components too, with the
SHA-512 and the license that npm recorded. Extensions are left out. It has no timestamp and its serial number
comes from its content, so the same lock gives the same file. `-o <file>` writes it to a file.

## Dependencies from extensions

An extension can provide dependencies that no repository has, because they are made on your machine: a Paper
server jar patched from Mojang's, code generated from a schema. `ext:<extension>/<name>` names one:

```jsonc
"dev": { "ext:paperweight/server": "26.3.build.257-stable" },   // from the extension whose id is <owner>/paperweight
"extensions": { "github:me/paperweight": "^1.0.0" }
```

`<extension>` is the last part of the id of an extension the project declares in `"extensions"` (`jpm add
<extension>`). jpm runs it in the version in `project.lock`, so a clone and CI build without installing anything else.
When the project declares none with that name, jpm takes one installed with `jpm add -g`, which every machine then
needs. To resolve the dependency, jpm runs the extension's `"resolve"` (in the form of a command's `"run"`, see [Extensions](extensions.md#the-manifest))
with `<name> <version>` appended, such as `"resolve": ["java:dev.example.paperweight.Resolve"]`. The extension
prepares what it provides, logs to stderr, and prints one JSON object:

```jsonc
{
  "version": "26.3.build.257-stable",                // the exact version; jpm asks for it again later
  "jars": ["/home/me/.jpm/extension-cache/me/paperweight/26.3.build.257-stable/paper-server.jar"],
  "sources": "/home/me/.jpm/extension-cache/me/paperweight/.../paper-server-sources.jar",   // optional, for IDEs
  "dependencies": { "io.papermc.paper:paper-api": "26.3.build.257-stable", "g:a:classifier": "1.0" }
}
```

The jars go on the classpaths of the scope the dependency is in. The dependencies are Maven packages, resolved
with the rest of the graph from the project's repositories. `project.lock` keeps the version and the SHA-256
of the jars, so an extension that makes different bytes for a locked version fails the install. jpm passes
`JPM_HOME`, `JPM_EXTENSION_CACHE` (where the extension caches), `JPM_EXE` and `JPM_OFFLINE`, and a `java:<class>` `resolve` also gets
`JPM_EXTENSION_CLASSPATH` and `JPM_EXTENSION_JAVA` ([Running](extensions.md#running)). Versions such as `latest` mean what the
extension says; once locked, the locked version is used until `jpm update`.

jpm makes up to four dependencies at the same time, each in a process of its own, so a `resolve` must allow others to
run beside it: write a file that several need under a lock, or next to its final place and then move it there.
