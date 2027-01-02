# Building

`jpm build` calls the selected JDK's `javac`, with `--release` only when it is newer than the module's
target (so an API added later is a compile error, not a runtime crash). On a JDK of the target version
`--release` changes nothing, and leaving it out lets `javacArgs` open the JDK's own modules, e.g.
`["--add-exports", "jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED"]`, which javac refuses together
with `--release`. Per module, a hash of the classpath, define values, JDK and
flags decides whether to reuse output. Per file, changed sources are recompiled; when a class's public
signature changes, every source that refers to it is recompiled too, and a change to a compile-time
constant rebuilds the module (javac inlines constants without leaving a reference). A workspace module
that depends on another is compiled against that module's classes, and follows them one by one: a changed
public signature or constant there recompiles the sources that see it, a changed method body, private
member or resource recompiles nothing. Modules that do not need each other are compiled at the same time,
up to eight at once, so `jpm build` compiles all modules up to the next
[hook](manifest.md#hooks) before it packages them. An annotation processor that does not declare itself
[incremental](https://docs.gradle.org/current/userguide/java_plugin.html#sec:incremental_annotation_processing)
makes every change a full compile of the module, but only once the module uses an annotation it handles.
Dev dependencies are the annotation processor path; the sources processors
generate are compiled with the rest, and the files they write next to the classes (such as
`velocity-plugin.json` or `META-INF/services` entries) go into the jar, through [`filter`](manifest.md#filter)
like resources, so `@Plugin(version = "${version}")` gets the module's version. Jars are [reproducible](#reproducible-builds).

A dependency compiled for a newer Java than the JDK that builds fails the build before javac runs, since
javac cannot read its classes: the error names the dependency, the Java it needs, and how it comes in, and
the fix is a newer `"java"` or a version of the dependency built for the older Java. Annotation processors
(dev dependencies with a `META-INF/services/javax.annotation.processing.Processor`) and what only they
bring in are held to the same JDK. A dependency that is newer than the module's target but not than the
JDK compiles: a runtime dependency (`runtimeOnly` included) is then a warning, since the module ships it
and it fails to load on the older Javas the target allows; a dev dependency, which the platform provides
at run time (such as a server API), and test dependencies are not reported. The check reads the class
files of each jar (not `META-INF/versions/` or `module-info.class`), and runs again only when a jar, the
target or the JDK changes. What a jar needs is kept in `~/.jpm/cache`, by its checksum, so each jar is read once.

Several jpm processes can work in one project at the same time, such as `jpm test` in one terminal and `jpm check` in
another: one builds, and the others print `Waiting for another jpm` until it is done, then use what it built. Only
building waits. Tests, `jpm start` and `jpm dev` hold nobody up while they run
([ADR 0031](adr/0031-build-locks.md)). A jpm that is killed frees the lock. One that hangs keeps it, and the message
names its process id, so that you can stop it.

**Defines** generate `BuildConfig` (in the main class's package, or `defineClass`) with `NAME`,
`VERSION` and one typed constant per define. Values come from the consumer (for libraries), the env
variable, the literal value, then the default. Libraries may declare defines without a value; a missing
or mistyped value fails with the library, variable, type and the exact snippet to add.

**Env files** load like Bun: `.env`, then `.env.development` (`dev`, `test`, `run`) or
`.env.production` (`build`, `start`), then `.env.local`, which overrides the other files. Variables
already set in the process environment win over all files, so CI secrets are never shadowed.

**Patches.** `jpm patch <dep>` unpacks the Git checkout or the Maven sources jar into
`.cache/patch/<name>` as a Git repo; `jpm patch --commit <dep>` writes the diff to `patches/` and
records it in the manifest. Git dependencies are patched before they are built. For Maven jars only the
changed classes are recompiled and swapped in. If a patch no longer applies, the build fails. A patch
can also be an object, `{ "file": "patches/x.patch", "dependencies": { "net.kyori:adventure-api": "5.2.0" },
"release": 25 }`: `dependencies` are compile-only for the patched classes (resolved and locked with the
project, never on anyone's classpath), and `release` compiles them for a newer Java than the library's
own bytecode level. Modular jars are patched as their module (`--patch-module`), so a patch can change
`module-info.java` and use package-private members.

## Java modules

A module with `src/module-info.java` (or `src/main/java/module-info.java` in the Maven layout) builds
and runs as a named module, with nothing to configure:

- **Compiling:** dependencies that are modules (they have a `module-info.class` or an
  `Automatic-Module-Name`), and any jar whose automatic module name your `module-info.java`
  `requires`, go on the module path. Everything else stays on the class path, which the module can
  read. `requires static` fits `dev` dependencies such as annotations. A named module is always compiled
  as a whole; the per-module cache still skips it when nothing changed.
- **Running:** `jpm start` and `jpm dev` start it with `-m <module>/<main>`, so `provides`, `uses`,
  exports and encapsulation behave as declared; resources in `src/assets/` are part of the module.
- Tests compile and run on the class path, so they can reach internal packages. `java -jar` and
  bundles also use the class path, where the JDK ignores `module-info`.

## Kotlin

A module with Kotlin sources names the Kotlin version, and depends on the standard library like on any library:

```jsonc
{
  "name": "my-app",
  "kotlin": "2.2.20",
  "runtime": { "org.jetbrains.kotlin:kotlin-stdlib": "2.2.20" },
  "test": { "org.jetbrains.kotlin:kotlin-test-junit5": "2.2.20" }
}
```

`.kt` files go beside the `.java` files in `src/` (and `test/`); in the Maven layout, `src/main/kotlin` and
`src/test/kotlin` are source folders too. kotlinc (`org.jetbrains.kotlin:kotlin-compiler-embeddable` of that
version, resolved on its own like any tool) compiles first, seeing the Java sources and the defines class, so
the two languages can use each other; javac then compiles the Java against its output. Tests see the module's
`internal` declarations. A module's Kotlin is compiled per file: a changed file is
compiled again, then the files that use a class whose bytes changed, until nothing more changes (so an
`inline` function's callers get its new body). The module is compiled as a whole when the classpath or a
setting changes, a file is removed, the module has Java sources too, a changed file has top-level
declarations (kotlinc lists them in the module's `.kotlin_module`), or another file has the same name. A module with Kotlin sources only gets its defines class as Kotlin (an `object` with `const val`s,
which Java code reads as static final fields), so it needs no Java at all.

Compiler plugins and flags:

```jsonc
"kotlin": {
  "version": "2.2.20",
  "plugins": ["allopen", "serialization", "com.example:my-plugin:1.0"],   // Kotlin's own by name
  "args": ["-Xjsr305=strict", "-P", "plugin:org.jetbrains.kotlin.allopen:annotation=my.Open", "-J-Xmx2g"]
}
```

`plugins` are Maven coordinates (`group:artifact`, with the Kotlin version, or `group:artifact:version`) or the
names of Kotlin's own: `assignment`, `sam-with-receiver`, `allopen`, `noarg`, `serialization`, `lombok`,
`power-assert`, `parcelize`, `atomicfu`, `js-plain-objects`, `compose`. `-J` entries in `args` go to the JVM
running kotlinc. Workspace modules inherit `kotlin` from the root.

### Kotlin Multiplatform

`"targets"` says which platforms a module is built for; without it, the JVM alone. The JVM's part of a module is
built, run, tested and published like any other; `jpm build` puts the rest into `dist/<artifactName>-<target>/`:

```jsonc
"kotlin": {
  "version": "2.4.20",
  "targets": {
    "jvm": { "test": { "org.jetbrains.kotlin:kotlin-test-junit5": "2.4.20" } },
    "js": { "runtime": { "org.jetbrains.kotlinx:kotlinx-browser": "0.5.0" } },
    "wasmJs": {},
    "linuxX64": { "main": "com.example.main" }
  }
},
"runtime": {                                                    // for every target, each in its variant for it
  "org.jetbrains.kotlin:kotlin-stdlib": "2.4.20",
  "org.jetbrains.kotlinx:kotlinx-coroutines-core": "1.10.2"
}
```

| Target | What `jpm build` writes |
| --- | --- |
| `js` | `<artifactName>.mjs`, an ES module with everything it needs, which calls `main()` when Node.js or a browser loads it |
| `wasmJs` | `<artifactName>.wasm` and `<artifactName>.mjs`, which loads it in a browser or Node.js |
| `wasmWasi` | `<artifactName>.wasm` for hosts with the WebAssembly System Interface, and a loader for Node.js |
| `linuxX64`, `linuxArm64`, `macosX64`, `macosArm64`, `mingwX64`, and those of iOS, tvOS, watchOS and `androidNative` | the program `<artifactName>` when the target names a `"main"` function, else the library `<artifactName>.klib` |

Every target compiles `src/`, where the `expect` declarations go, and the folders of its own: `src-<target>`, and
before it `src-native` for the Kotlin/Native targets and `src-wasm` for the two of WebAssembly (`src/commonMain/kotlin`,
`src/nativeMain/kotlin`, `src/linuxX64Main/kotlin` in the `maven` layout). Resources are in `assets` in each. Tests
are in the same folders of `test`; see [Running and testing](running-and-testing.md#kotlin-multiplatform).

Kotlin 2.5 compiles `wasmWasi` to WebAssembly's new exception handling, which Node.js 24 only has behind a flag:
run the program with `node --experimental-wasm-exnref` there. `jpm test` sets it itself.

- **Kotlin/Native** has a compiler of its own for every Kotlin version, about 220 MB, which jpm downloads from the
  project's repositories into `~/.jpm/kotlin-native` when a native target is first built. That compiler downloads
  LLVM and system libraries (about 1 GB on Linux) from JetBrains into `~/.jpm/konan`, or into the folder that
  `KONAN_DATA_DIR` names, such as the `~/.konan` that Gradle uses. It runs on Linux and Windows on x64 and on macOS, and builds
  for other systems too, but for Apple's only on macOS: elsewhere jpm says that it left them out. Bindings to C that a
  library brings (cinterop) are locked and linked with it.
- **Bindings to a C library** of your own come from a [`.def` file](https://kotlinlang.org/docs/native-definition-file.html)
  in a source folder: `src-native/curl.def` for all native targets, `src-linuxX64/curl.def` for one (in the `maven` layout
  also `src/nativeInterop/cinterop`). There is nothing to add to `project.jsonc`. Paths in the file start in the
  module's folder, and its own folder is searched for headers and static libraries. The bindings are in the module's
  programs and tests, in those of the workspace modules that use it, and next to the library in `dist/`
  ([ADR 0036](adr/0036-bindings-to-c.md)).

  ```
  headers = curl/curl.h
  linkerOpts.linux = -L/usr/lib/x86_64-linux-gnu -lcurl
  package = curl
  ```
- **npm packages** that the libraries for `js` and `wasmJs` use are installed with `npm`, without running their install
  scripts, into `node_modules` next to the program. Only those the linked program imports are. Their versions are
  locked in `project.<target>.npm-lock.json`, which belongs in version control; `jpm build --frozen` installs exactly
  that. Without npm on `PATH`, jpm says what to install.
- **Publishing:** maven-publish 0.10 and newer publishes a module for all of its targets, as Gradle does, so projects built
  with either can use it for theirs: `<name>` with the declarations of the shared code, and `<name>-jvm`, `<name>-js`,
  `<name>-linuxx64` and so on with the code. A module with a target for Apple's systems is published from macOS.
- `jpm start`, `jpm dev` and bundles are for the JVM.

## Groovy and Scala

`"groovy": "4.0.24"` or `"scala": "3.5.2"` (Scala 2.13 works too) compiles the module's `.groovy` or `.scala`
sources, in its source folders (and `src/main/groovy` or `src/main/scala`, with the test folders to match, in
the `maven` layout), before javac. groovyc compiles jointly with the Java sources, and the Scala compiler
reads them, so Java and the other language can use each other's classes. The compiler is downloaded from
Maven Central like any tool; the runtime library is an ordinary dependency, and jpm says which to add when
it is missing (`org.apache.groovy:groovy`, before Groovy 4 `org.codehaus.groovy:groovy`;
`org.scala-lang:scala3-library_3`, for 2.13 `org.scala-lang:scala-library`). Workspace modules inherit both
fields from the root.

```jsonc
{ "name": "app", "version": "1.0.0", "scala": "3.5.2", "runtime": { "org.scala-lang:scala3-library_3": "3.5.2" } }
```

## Gradle plugins

`gradle:api` is the Gradle API, as Gradle's `gradleApi()` gives it to plugins. Gradle publishes no API jar
for current versions, so jpm downloads the distribution of that Gradle version (`gradle-9.8.0-bin.zip` from
services.gradle.org, or `JPM_GRADLE_DISTRIBUTIONS`) once into `~/.jpm/gradle/9.8.0` and puts its jars on the
classpath: the API, the Kotlin DSL extensions, TestKit, `ProjectBuilder`, and what Gradle provides to plugins
(Groovy, the Kotlin standard library, SLF4J). The archive's SHA-256 is locked in `project.lock`.

```jsonc
{
  "name": "my-gradle-plugin",
  "dev":  { "gradle:api": "9.8.0" },   // compiled against, provided by Gradle at run time
  "test": { "gradle:api": "9.8.0" }    // ProjectBuilder and TestKit tests
}
```

For a module with `gradle:api`, jpm also does what Gradle's `java-gradle-plugin` does for tests: the test
classpath has `plugin-under-test-metadata.properties`, so TestKit's `GradleRunner.withPluginClasspath()` runs
the plugin under test, and the test JVM gets the `--add-opens` options Gradle gives its own test workers. TestKit
runs the builds on the downloaded distribution. Plugin descriptors (`META-INF/gradle-plugins/<id>.properties`)
are ordinary resources. Plugins written in Kotlin with the `kotlin-dsl` conventions use the `assignment` and
`sam-with-receiver` compiler plugins with Gradle's annotations:

```jsonc
"kotlin": {
  "version": "2.4.10",   // the Kotlin that Gradle 9.8 embeds
  "plugins": ["sam-with-receiver", "assignment"],
  "args": [
    "-jvm-default=no-compatibility", "-Xjsr305=strict", "-Xsam-conversions=class",
    "-P", "plugin:org.jetbrains.kotlin.samWithReceiver:annotation=org.gradle.api.HasImplicitReceiver",
    "-P", "plugin:org.jetbrains.kotlin.assignment:annotation=org.gradle.api.SupportsKotlinAssignmentOverloading"
  ]
},
"exclude": ["org.jetbrains.kotlin", "org.slf4j"]   // Gradle provides them: keep them out of the plugin's bundle
```

A shaded plugin jar is a flat bundle with `"relocate"` (see below). maven-publish does not write Gradle plugin
marker artifacts or publish to the Gradle Plugin Portal.

## Bundles (jar-in-jar isolation)

For a module without a `main`, such as a plugin that a server loads, or with `jpm build --flat`, the bundle
is one flat jar instead: the module's classes and resources with those of every runtime dependency merged
in, the first copy of a file winning except service files (`META-INF/services/*`), which are joined. `dev`
dependencies stay out, as the platform provides them. `"relocate": { "org.yaml.snakeyaml": "com.example.shaded.snakeyaml" }`
moves packages to new names in it, as Shadow does: class references, descriptors, string constants naming
classes or resources, multi-release entries and service files are rewritten (names computed at run time are
not).

`"minify": true` removes the dependency classes nothing in the flat bundle refers to, as Shadow's `minimize()`
does. jpm follows the class references (constant pool, descriptors and signatures, string constants naming a
class) from the module's own classes, its `main` classes, and every class it keeps; a service implementation
stays while its service interface does, or always for an interface of the JDK, and service files lose the
lines of removed classes. Resources are kept, and so are the classes of the project's own workspace modules
(an `api` module may be used by others). To choose what may go, give an object instead:

```jsonc
"minify": { "exclude": ["com.google.code.gson:gson", "org.example.plugins"] }  // remove from all but these
"minify": { "include": ["com.google.guava:guava"] }                            // remove only from these
```

An entry with a colon is a dependency (`group:artifact`, `group:*`), one without a Java package and its
subpackages, by its name before `"relocate"`. With both lists, `include` is ignored, and the build and
`jpm check` warn. A class loaded by a name computed at run time (reflection, a plugin loader) is not seen:
keep its package or dependency with `exclude`.

For a module with a `main`, `jpm build --bundle` (or `"package": "bundle"`) writes `dist/<name>-<version>-bundle.jar`, which runs
with `java -jar`. Nothing is shaded: the app and every dependency stay untouched jars inside it.

- The app and its dependencies load in a **shared** class loader whose parent is the JDK.
- Each **internal** implementation module (an `internal` workspace module pulled in by a `public` one,
  locally or from Git) gets its own **isolated** loader. It checks its own jars first, holding the
  module and the dependencies only it uses. The API module's packages and the JDK always come from the
  shared loader, so types match on both sides.
- The context class loader sees every isolated module, so registries that look implementations up by
  name (`ServiceLoader`, `Class.forName(name, true, contextLoader)`) find them, while the registry
  classes themselves stay in the shared loader.
- jpm generates the launcher and class loaders, compiled for the module's target (Java 8 or newer).
  Nested jars are unpacked once into a cache directory named after the bundle's contents
  (`$JPM_BUNDLE_CACHE`, or the temp directory).

Isolation controls what each part of the program can see: the app cannot reach an implementation's
private dependencies, and an implementation's dependencies never leak onto the app's classpath. Versions
are still resolved once for the whole graph, so an isolated module cannot use a different version of a
package that the app also uses.

## Reproducible builds

The same sources and `project.lock` give byte-identical jars and bundles (flat and jar-in-jar), whatever the
folder, time zone, language or operating system they are built on. Entries are written in name order, each
with the time 1980-02-01 00:00, stored as it is rather than converted with the machine's time zone. The
manifest holds only what `project.jsonc` and `project.lock` say (`Main-Class`, the name and the version, and a
Git dependency's commit): no build time, user or JDK. jpm compresses the entries itself, since the JDKs of
different vendors come with different zlibs, which write other bytes. `sha256sum dist/*.jar` after two builds gives the
same lines.

The bytes also depend on the tools that make them, so a build that has to match one made elsewhere uses
the same ones:

- the JDK: `"java": "21"` takes the newest JDK 21 that is installed, and javac of another vendor or update
  may write other bytes. An exact version, such as `"java": "temurin-21.0.5"`, makes every machine use the
  same one;
- jpm itself (`"jpm"` pins it). A jpm that writes jars differently writes the jars it keeps between
  builds again;
- the Kotlin, Groovy and Scala versions, which `project.jsonc` names, and annotation processors and build
  scripts, which must not write the time or the machine into what they generate;
- the sources: Git on Windows turns line endings into CRLF unless `.gitattributes` says otherwise
  (`* text=auto eol=lf`), and a resource with other line endings is another file.

Native binaries (`jpm build --native`) are not reproducible: native-image does not promise that.

## Native builds

`jpm build --native` builds the jar, then runs native-image from a GraalVM of the
project's Java version (any installed GraalVM-based JDK, else GraalVM Community, installed) and writes
`dist/<name>`. Extra flags go in `"nativeArgs"`. `jpm start --trace` runs the app under the tracing
agent and merges what it records into `src/assets/META-INF/native-image/<group>/<name>/`, which ships in the
jar and is picked up by native-image automatically. `jpm test --trace` does the same for a test run, so the
tests' coverage of reflection, resources and proxies goes into the configuration too; what JUnit itself does
and what is done to the test classes is filtered out, since the configuration is for the application.
