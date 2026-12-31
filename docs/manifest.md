# project.jsonc

A project is a folder with a `project.jsonc`: JSON with comments and trailing commas. A workspace has one at its
root and one in each module (see [Workspaces](workspaces.md)).

```jsonc
{
  "name": "my-app",
  "version": "1.3.0",
  "java": "graalvm-21",   // installed automatically if missing
  "target": "17",         // bytecode target (--release), defaults to java
  "main": "com.example.App",          // or { "cli": "...", "server": "..." } → jpm start server
  "runtime": {
    "com.google.guava:guava": "[33.0,34.0)",
    "github:user/repo/api": "^1.2"
  },
  "dev":  { "org.projectlombok:lombok": "1.18.34" },
  "test": { "org.junit.jupiter:junit-jupiter": "6.1.3" },
  "define": {
    "API_URL": { "type": "string", "env": "API_URL" },
    "RETRIES": { "type": "int", "value": 3 },
    "DEBUG":   { "type": "boolean", "env": "DEBUG", "default": false },
    // values for defines declared by a dependency:
    "github:user/repo/api": { "API_KEY": "..." }
  },
  "scripts": { "format": "scripts/format.sh", "upload-mappings": "scripts/UploadMappings.java" },
  "hooks":   { "postbuild:release": "upload-mappings" },
  "patches": { "com.example:old-lib": "patches/old-lib.patch" }
}
```

Unknown fields are errors, and every error names the file and line.

Layout: `src/` with `src/assets/` (resources, copied into the jar as is), `test/` with `test/assets/` (test
resources), `scripts/`, `patches/`, `.cache/` (build cache, not committed), `dist/` (jars), `.changeset/` (reserved).

`src/assets/demo/icon.png` is `demo/icon.png` in the jar; service files go in
`src/assets/META-INF/services/`. `.java` files inside the assets folders are not compiled.

Dependencies, their versions and options are described in [Dependencies](dependencies.md).

## Every field

<!-- fields: generated from project.schema.json, `JPM_UPDATE_EXPECTED=1 bin/jpm test dev.jpm.DocsTest` rewrites it -->

### `name`

The project's name. It is the jar's name and, with "group", its Maven artifact id.

Type: a string.

### `version`

The project's version, e.g. 1.2.0 or 1.3.0-SNAPSHOT.

Type: a string.

### `group`

The Maven group id, needed to publish.

Type: a string. Workspace modules inherit it from the root.

### `description`

What the project is, for published POMs.

Type: a string.

### `license`

The license: an SPDX license id (SPDX license list 3.29.0, https://spdx.org/licenses/), or an SPDX expression such as "MIT OR Apache-2.0". Published POMs name it, and `jpm license <id>` writes the license file.

Type: one of 708 values, or a string. Workspace modules inherit it from the root.

### `url`

The project's home page, for published POMs.

Type: a string. Workspace modules inherit it from the root.

### `java`

The JDK the project builds and runs with, installed when it is missing: a major version, a distribution with a version, or an exact version. An extension's own "java" is the JDK it is built with in every project.

Workspace modules inherit it from the root.

### `jpm`

The jpm version this project runs with: a released version (0.20.0 or later), or a range in any syntax a dependency takes, such as "~0.37.0", ">=0.37.0" or "latest". A range takes jpm 0.37.0 or later, and project.lock pins the version it stands for, so everyone runs the same one; `jpm update` moves it. Any jpm installs that release into ~/.jpm/versions/<version> once and runs it for the project's commands; `jpm upgrade`, `jpm version`, `jpm jvm`, -g commands and JPM_NO_PIN=1 use the installed jpm. setup-jpm installs it in CI. Only in the workspace root.

Type: a string.

### `target`

The bytecode level (javac --release). Defaults to the major version of "java".

Workspace modules inherit it from the root.

### `main`

The class `jpm start` runs, or several named entry points (`jpm start <name>`).

Type: a string, or an object.

### `runtime`

Dependencies needed to compile and run: on the compile classpath and shipped with the project.

Type: an object.

- each entry is a string, or an object; an object has:
  - `version`: a version or range, see [Versions](dependencies.md#versions)
  - `exclude` (a list of strings): Transitive dependencies to leave out: group:artifact, group:* or group.
  - `runtimeOnly` (`true` or `false`): Only on the runtime classpath, not the compile classpath (Maven's runtime scope).

### `dev`

Compile-time-only dependencies, never shipped: annotation processors, compile-only APIs (Maven's provided).

Type: an object.

- each entry is a string, or an object; an object has:
  - `version`: a version or range, see [Versions](dependencies.md#versions)
  - `exclude` (a list of strings): Transitive dependencies to leave out: group:artifact, group:* or group.
  - `api` (`true` or `false`): Pass this dependency on to consumers' compile classpaths (Gradle's compileOnlyApi): modules and projects that depend on this one compile against it too. It is never on a runtime classpath or in a bundle; the platform provides it.

### `test`

Dependencies for the tests only.

Type: an object.

- each entry is a string, or an object; an object has:
  - `version`: a version or range, see [Versions](dependencies.md#versions)
  - `exclude` (a list of strings): Transitive dependencies to leave out: group:artifact, group:* or group.
  - `tests` (`true` or `false`): For a workspace:<module> dependency: its compiled tests too (Gradle's test fixtures), so these tests can use its test base classes and helpers. Its tests are not run here.

### `define`

Build-time constants, generated as a class (BuildConfig) next to the main class. Keys with a colon give values for the defines a dependency declares.

Type: an object.

### `defineClass`

The fully qualified name of the generated defines class. Defaults to BuildConfig in the main class's package.

Type: a string.

### `scripts`

Commands run with `jpm run <name>`: a .java file (run with the project's classpath), a .sh file, or any shell command. An object gives a script dependencies of its own, resolved apart from the project's, or makes it a code generator ("generates").

Type: an object.

- each entry is a string, or an object; an object has:
  - `run` (a string): The .java file, .sh file or shell command.
  - `dependencies` (an object): Maven dependencies of a .java script, on its classpath before the module's; other scripts get them in JPM_SCRIPT_CLASSPATH. They are resolved on their own and never change the project's versions.
  - `generates` (one of `"sources"`, `"resources"`): Makes the script a code generator: before compiling, jpm runs it into a folder of its own (JPM_GENERATED) when its inputs or its definition changed, and adds that folder to the module's sources or resources.
  - `inputs` (a list of strings): Files and folders, relative to the module, whose changes make a generator run again.

### `hooks`

Scripts to run before or after build, test, install or start; ":<profile>" limits a hook to a profile (`jpm build --release` is profile release).

Type: an object.

### `patches`

Patch files applied to the sources of a dependency, which is then rebuilt: dependency key to the path of a .patch file, or to an object with the file and options.

Type: an object.

- each entry is a string, or an object; an object has:
  - `file` (a string): The .patch file.
  - `dependencies` (an object): Compile-only dependencies of the patched classes, resolved with the project; never added to anyone's runtime classpath.
  - `release` (a whole number): Java version to compile the patched classes for; default: the library's own bytecode level. Not lower than it.

### `workspace`

The folders of the workspace's modules, each with its own project.jsonc. A workspace root lists modules only.

Type: a list of strings.

### `isolated`

A workspace module resolved in a graph of its own (its own section of project.lock): its dependencies never change the versions other modules get. Meant for tooling and code generators; no module can depend on it, and it cannot depend on workspace modules.

Type: `true` or `false`.

### `sources`

Source folders of the module, relative to it, replacing the layout's: e.g. ["src/main/java", "src/generated/java"].

Type: a list of strings.

### `resources`

Resource folders of the module, relative to it, replacing the layout's. Earlier folders win when two hold the same file.

Type: a list of strings.

### `visibility`

public modules are published; internal modules are not, and bundles isolate them in their own class loader.

Type: one of `"public"`, `"internal"`.

### `repositories`

Maven repositories to search besides Maven Central (https:// or file:// URLs). A workspace module's add to the root's, for the whole workspace.

Type: a list of strings.

### `minimumReleaseAge`

How old a version must be before jpm picks it, such as "7 days": `jpm add`, `jpm update` and ranges take the highest version that is old enough, and `jpm check` fails on a locked version that is younger, unless `releaseAgeExceptions` names it. Snapshots and Git branches are not checked. Only in the workspace root.

Type: a string.

### `releaseAgeExceptions`

Packages that may be younger than `minimumReleaseAge`, each with the one version that may, such as {"com.example:lib": "1.4.2"} to take a security fix at once. jpm never adds one; `jpm check` shows the one to add, and warns about one that is no longer needed. Only in the workspace root.

Type: an object.

### `trustedKeys`

OpenPGP keys that sign the Maven packages, by fingerprint, each with the packages it may sign: a group (`com.example`), a group with `*` (`org.apache.*`), `group:artifact`, or `*`. With it, jpm checks the `.asc` signature published next to every jar: a signed jar must be signed by a key trusted for it, and its signature must match. Packages without a signature pass. Keys are fetched by fingerprint from keys.openpgp.org (`JPM_KEYSERVER`). Only in the workspace root.

Type: an object.

### `javacArgs`

Extra arguments for javac.

Type: a list of strings. Workspace modules inherit it from the root.

### `nativeArgs`

Extra arguments for GraalVM native-image (`jpm build --native`).

Type: a list of strings. Workspace modules inherit it from the root.

### `testJvmArgs`

Options for the JVM running the tests, e.g. ["-Xmx2g", "--add-opens=java.base/java.lang=ALL-UNNAMED"]. A workspace module's come after the root's.

Type: a list of strings. Workspace modules inherit it from the root.

### `testJobs`

How many JVMs run tests at the same time, only in a workspace root or a project without modules. 1 runs all tests one after another, for tests of several modules that share something, such as a port or a database. Without it, half the processors, up to 8.

Type: a whole number.

### `splitTests`

Whether the module's test classes may run in several JVMs at the same time, which jpm does when that saves time. false runs them one after another in one JVM, for test classes that share something outside it, such as a port, a file or a database.

Type: `true` or `false`. Workspace modules inherit it from the root.

### `groovy`

The module has Groovy sources (.groovy, in the source folders; src/main/groovy and src/test/groovy in the maven layout): groovyc of this version compiles them before javac, jointly with the Java sources. The runtime library (org.apache.groovy:groovy for Groovy 4 and later, org.codehaus.groovy:groovy before) is an ordinary dependency. Workspace modules inherit it from the root.

Type: a string. Workspace modules inherit it from the root.

### `scala`

The module has Scala sources (.scala, in the source folders; src/main/scala and src/test/scala in the maven layout): the Scala compiler of this version (2.13 or 3) compiles them before javac, seeing the Java sources. The runtime library (org.scala-lang:scala3-library_3 for Scala 3, org.scala-lang:scala-library for 2.13) is an ordinary dependency. Workspace modules inherit it from the root.

Type: a string. Workspace modules inherit it from the root.

### `kotlin`

The module has Kotlin sources: kotlinc of this version compiles them (before javac, seeing the Java sources). In the maven layout, src/main/kotlin and src/test/kotlin are source folders too. The standard library, org.jetbrains.kotlin:kotlin-stdlib, is an ordinary dependency. Workspace modules inherit it from the root.

Type: a string, or an object. Workspace modules inherit it from the root.

- `version` (a string): The Kotlin version, exact, such as 2.2.20. A workspace module may leave it out when the root has one.
- `plugins` (a list of strings): Compiler plugins: group:artifact (the Kotlin version) or group:artifact:version, or the short name of one of Kotlin's own (assignment, sam-with-receiver, allopen, noarg, serialization, lombok, power-assert, parcelize, atomicfu, js-plain-objects, compose). Their options go in args as -P plugin:<id>:<option>=<value>.
- `args` (a list of strings): Extra arguments for kotlinc, e.g. -Xjsr305=strict; -J entries go to the JVM running it, e.g. -J-Xmx2g.
- `targets` (an object): The platforms a Kotlin Multiplatform module is built for; without it, the JVM alone. Every target compiles the source folder, with the expect declarations, and its own one next to it, such as src-jvm and src-js, with resources in assets in each (src/commonMain/kotlin, src/jvmMain/kotlin and src/jsMain/kotlin in the maven layout). The native targets share src-native, and wasmJs and wasmWasi share src-wasm. A .def file in the source folders of a native target is a binding to a C library (cinterop). Tests are in test, test-js and so on, and run on every target this machine can run. The module's runtime dependencies are for every target. Needs Kotlin 2.0 for a target other than the JVM. The Kotlin/Native targets are linuxX64, linuxArm64, macosX64, macosArm64, mingwX64, iosArm64, iosSimulatorArm64, iosX64, and those of tvOS, watchOS and androidNative; Apple's are built on macOS only.
  - `jvm` (an object): The JVM: built, run, tested and packaged like a module without targets. Its tests are in test and test-jvm.
    - `runtime` (an object): Dependencies of the JVM code alone, like the module's runtime.
    - `dev` (an object): Compile-time-only dependencies of the JVM code, like the module's dev, which a module with another target cannot have.
    - `test` (an object): Dependencies for the tests on the JVM only, like the module's test.
    - `args` (a list of strings): Extra arguments for kotlinc when it compiles for the JVM, after the ones for every target.
  - `js` (an object): JavaScript: jpm build links the module and its dependencies into one ES module, dist/<artifactName>-js/<artifactName>.mjs, which calls main() when Node.js or a browser loads it. npm installs the npm packages its libraries use next to it, locked in project.js.npm-lock.json. Tests run on Node.js.
    - `runtime` (an object): Dependencies of the JavaScript code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for kotlinc when it compiles and links for JavaScript, after the ones for every target, e.g. -Xes-generators.
  - `wasmJs` (an object): WebAssembly for a browser or Node.js: jpm build links the module and its dependencies into dist/<artifactName>-wasmJs/, with <artifactName>.mjs to load it. Tests run on Node.js 22 or later.
    - `runtime` (an object): Dependencies of the WebAssembly code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for kotlinc when it compiles and links for the target, after the ones for every target.
  - `wasmWasi` (an object): WebAssembly for hosts with the WebAssembly System Interface: dist/<artifactName>-wasmWasi/<artifactName>.wasm. Tests run on Node.js 22 or later.
    - `runtime` (an object): Dependencies of the WebAssembly code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for kotlinc when it compiles and links for the target, after the ones for every target.
  - `linuxX64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `linuxArm64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `macosX64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `macosArm64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `mingwX64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `iosArm64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `iosSimulatorArm64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `iosX64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `tvosArm64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `tvosSimulatorArm64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `tvosX64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `watchosArm32` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `watchosArm64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `watchosDeviceArm64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `watchosSimulatorArm64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `watchosX64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `androidNativeArm32` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `androidNativeArm64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `androidNativeX64` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.
  - `androidNativeX86` (an object): A Kotlin/Native target: jpm build writes a program or a library to dist/<artifactName>-<target>/.
    - `runtime` (an object): Dependencies of the native code alone, like the module's runtime: Kotlin Multiplatform libraries published for the target.
    - `test` (an object): Dependencies for the tests on this target. org.jetbrains.kotlin:kotlin-test is added when it is not named.
    - `args` (a list of strings): Extra arguments for the Kotlin/Native compiler when it compiles and links for the target, after the ones for every target.
    - `main` (a string): The main function of the program, such as com.example.main. Without it, jpm build writes a library, dist/<artifactName>-<target>/<artifactName>.klib.

### `exclude`

Packages left out of everything the runtime and dev dependencies bring in, like an exclusion on each of them (Gradle's configurations.all { exclude(...) }), e.g. for what the platform provides: group:artifact, group:* or group. Test dependencies are not affected. A workspace module adds its own to the root's.

Type: a list of strings. Workspace modules inherit it from the root.

### `filter`

Resources (globs relative to the resource folder, e.g. "*.properties"), and files annotation processors write next to the classes (e.g. "velocity-plugin.json"), copied with each ${name} replaced. Values, later ones winning: the module's NAME and VERSION; fields of the workspace root's project.jsonc, then the module's (nested ones dotted, e.g. ${workspace.0}); *.properties next to the root's project.jsonc, then next to the module's; then the module's define values.

Type: a list of strings.

### `relocate`

Packages moved to new names in the flat bundle (like Shadow's relocation): package to new package, e.g. {"org.yaml.snakeyaml": "com.example.shaded.snakeyaml"}. Classes, descriptors, string constants naming classes, and service files are rewritten. A workspace module's entries add to the root's, its own winning for the same package.

Type: an object. Workspace modules inherit it from the root.

### `minify`

Removes the dependency classes nothing in the flat bundle refers to (like Shadow's minimize); the project's own workspace modules keep every class. true removes from every dependency; "include" lists what may be removed, "exclude" what is always kept (with both, "include" is ignored). An entry with a colon is a dependency (group:artifact, group:*), one without a Java package and its subpackages, by its name before relocation. Classes loaded by a name computed at run time are not seen: keep them with "exclude".

Type: `true` or `false`, or an object.

- `include` (a list of strings): Dependencies (group:artifact, group:*) or packages whose unused classes are removed; nothing else is. Ignored when "exclude" is set.
- `exclude` (a list of strings): Dependencies (group:artifact, group:*) or packages that keep every class; the unused classes of all others are removed.

### `layout`

Where sources live. jpm: src/, src/assets/, test/, test/assets/. maven (or gradle): src/main/java, src/main/resources, src/test/java, src/test/resources.

Type: one of `"jpm"`, `"maven"`, `"gradle"`. Workspace modules inherit it from the root.

### `package`

What `jpm build` produces: a jar, or a bundle with the runtime dependencies (a runnable jar-in-jar with internal modules isolated when there is a main, one flat jar when there is none, as plugins need).

Type: one of `"jar"`, `"bundle"`.

### `artifactName`

The base name of the files `jpm build` writes to `dist/`: `<artifactName>-<version>.jar`, `<artifactName>-<version>-bundle.jar` and the native binary `<artifactName>`. Default: the module's name. Published coordinates and file names keep the module's name.

Type: a string.

### `extensions`

The extensions this project uses, by Git dependency key, with their versions; in the workspace root only. jpm pins each in project.lock and runs the commands its manifest declares (its "extension"). An extension reads its settings from its own files, never from project.jsonc.

Type: an object.

### `extension`

Makes this project a jpm extension and describes what it runs (ADR 0023): `jpm add` declares it in "extensions" instead of adding it as a dependency, and jpm reads this to dispatch its commands, run it after built-in commands, provide ext: dependencies and add checks, and serves it to IDEs (extensions/list) without running it.

Type: an object.

- `id` (a string): Unique id, <owner>/<name>, such as java-package-manager/maven-publish. jpm names the extension by it in messages and in "breaks"; ext:<name>/... dependencies and check ids use its last part. `jpm add -g` installs one extension per id.
- `description` (a string): What the extension does.
- `commands` (an object): Its commands, by what follows `jpm` ("maven-publish", or "format check" for a subcommand). A command's name is unique among every installed extension and is never a built-in command or an alias.
  - each entry is an object; an object has:
    - `description` (a string): What the command does, shown in `jpm <command> --help` and in IDEs.
    - `run` (a list of strings): What jpm runs, followed by the call's own arguments and options: ["java:<class>", ...] runs a class of the extension with its classpath; ["release:<asset>", ...] runs a program from its GitHub release, picked with {os} and {arch}, whatever language it is written in (ADR 0035); a path is a file of the extension (a script, or a prebuilt binary picked with {os} and {arch}; .exe is added on Windows); anything else is a program on PATH.
    - `requires` (a list of strings): Built-in commands that run first, with options only, such as "build" or "build --bundle". jpm runs each once per call, with the options of every action combined.
    - `aliases` (a list of strings): Other names for the command, which other extensions may also take: `jpm publish` runs every extension's command that has the alias "publish". An alias takes options only.
    - `parallel` (`true` or `false`): Whether it may run at the same time as the other actions on an alias (`--parallel`).
    - `breaks` (a list of strings): Ids of extensions this one must not share an alias with: when one of them is on the same alias, this one is left out of it.
    - `arguments` (a list of objects): Its arguments without a flag, in order; only through the command, never through an alias.
    - `options` (an object): Options by name ("--dry-run"). jpm checks every call against them and passes the command only what it declared. --fail-fast, --parallel and --help are jpm's own.
- `after` (an object): What it runs after a built-in command succeeded, by the command's name as hooks take it (build, test, install, start, or build:release with a profile); the value has the form of a command's "run". Its failure fails the command.
- `resolve` (a list of strings): What makes its ext:<name>/... dependencies, in the form of a command's "run": jpm appends <name> <version> and reads the JSON object it prints ({version, jars, sources?, dependencies?}).
- `checks` (an object): Checks it adds to `jpm check`, by id.
  - each entry is an object; an object has:
    - `description` (a string): What the check checks, shown in `jpm check`'s output.
    - `run` (a list of strings): What `jpm check` runs, in the form of a command's "run" (default: the first command's run followed by check <id>). A non-zero exit fails the check; problems the extension writes to the file in JPM_CHECK_PROBLEMS (a JSON array of {severity, message, file?, line?, hint?}) are reported with their locations.
- `native` (`true` or `false`): Run its java:<class> runs as native binaries, so its commands start without a JVM: the binaries its GitHub release publishes for the platform (<name>-<os>-<arch>, checked against the release's SHA256SUMS; ADR 0028), else ones built with native-image when it is installed or updated (ADR 0024). Only its author sets it: the extension must ship native-image's reachability metadata in its jar (META-INF/native-image, which `jpm start --trace` records). A failed build leaves it on the JVM with one warning; JPM_NATIVE_EXTENSIONS=0 turns native binaries off, and JPM_EXTENSION_BINARIES=0 builds them from source instead of downloading them.
- `scope` (one of `"any"`, `"project"`, `"global"`): Where it can be used (ADR 0030). "project": only in a project that declares it, such as one that publishes the project; `jpm add -g` and `jpm x` refuse it. "global": only with `jpm add -g` and `jpm x`; a project cannot declare it. "any": both, for one that needs no project or works either way.
- `lsp`: A language server that `jpm lsp`, the one server an editor starts, passes the extension's files on to. jpm starts it in the project's folder when such a file is opened, keeps it running, and starts it again when it ends unexpectedly. It speaks LSP on its stdin and stdout, with positions in UTF-16; jpm sends it each file's whole text on every change.
  - `run` (a list of strings): What starts the language server, in the form of a command's "run".
  - `files` (a list of strings): Globs of the files it is for: of the file's name (*.java), or with a / of its path in the project (config/**.yml).
  - `languages` (a list of strings): LSP language ids of the files it is for, whatever their names.
  - `features` (a list of one of `"diagnostics"`, `"formatting"`, `"rangeFormatting"`, `"codeActions"`): What jpm takes from it. Diagnostics and code actions of several extensions are combined; a file is formatted by the first extension that declares it, in the order of "extensions", then global extensions. Code actions must carry their edit (or resolve it); those that run a command are left out.
- `settings` (an object): The settings file the extension reads in a project or module folder, and that file's JSON Schema (ADR 0026). Editors that ask jpm (extensions/list) give every file of that name the schema, without a "$schema" line in it. Declare a check in "checks" that validates the file too, so jpm check finds a bad one; jpm install, jpm add and jpm add -g warn when there is no check.
  - `file` (a string): The file's name, not a path: the extension reads it in the project's root or a module's folder.
  - `schema` (a string): The file's JSON Schema: a path relative to this project.jsonc that stays inside the extension (with / between folders, no ..), or an https:// URL. jpm gives editors the absolute path of the file in the installed extension, and `jpm install` warns when the extension has no such file.
  - `affectsBuild` (`true` or `false`): Whether the file changes what a build makes. When it is not as the last build had it, the next build recommends `jpm clean`, as it does for a changed project.jsonc.

<!-- /fields -->
