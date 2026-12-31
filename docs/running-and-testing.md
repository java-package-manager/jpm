# Running and testing

`jpm start` builds and runs `main` with the production env; `jpm dev` runs it with the development env and
reloads code as you change it; `jpm test` runs the tests.

## Tests

Tests run on the JUnit Platform console launcher matching the resolved platform version; any
platform engine works. A module with tests that declares no test framework in `"test"` gets JUnit 6
(`org.junit.jupiter:junit-jupiter` 6.1.3), or JUnit 5 (5.14.5) when it targets a Java older than 17,
which JUnit 6 needs. `jpm test com.example.FooTest`, `jpm test 'com.example.*'` or
`jpm test 'com.example.FooTest#bar'` select tests; `--tag <expr>` and `--exclude-tag <expr>` select
by JUnit tag (`jpm test --exclude-tag live`). In a workspace, a class runs in the modules whose tests have
it; naming a class no module has is an error. `JPM_TEST_JVM_ARGS` adds options to the JVM running the
tests, for example a coverage agent (`-javaagent:jacocoagent.jar=destfile=jacoco.exec`).
`jpm test --reports <dir>` writes JUnit XML reports (`TEST-*.xml`) for CI to show, in `<dir>/<module>` in a
workspace. `jpm test --watch` runs the tests again whenever a source, test, resource or manifest
changes, until Ctrl+C.

Tests run in several JVMs at the same time, half as many as there are processors, up to 8: each module of a workspace has
its own, and a module whose tests take much longer than the others' gets more than one. jpm remembers how long each test
class took (in `.cache/test-times`), so that starts with the second run. The output, the counts and the reports are still
one module after another, as from one JVM. Modules with a `pretest` or `posttest` hook keep their order: what comes before
the hook is finished when it runs.

Test classes that share something outside their JVM, such as a port, a file or a database, can get in each other's way.
`"splitTests": false` in a module's manifest keeps its test classes in one JVM, one after another; in the workspace root it
does so for every module. When tests of different modules share something, `"testJobs": 1` in the root runs all tests one
after another. With a debugger (`-agentlib:jdwp` in the JVM options), jpm does so by itself.

### Kotlin Multiplatform

`jpm test` runs the Kotlin tests of a module (see [Building](building.md#kotlin-multiplatform)) on every target that
this machine can run: those in `test/` on all of them, those in `test-<target>`, `test-native` and `test-wasm` on
theirs. They use `kotlin.test`, which jpm adds when the target's `"test"` does not name it; for the JVM, a test
framework is chosen as above, so `"test"` names `org.jetbrains.kotlin:kotlin-test-junit5`. Tests that only the JVM can compile belong
in `test-jvm`.

Tests for `js`, `wasmJs` and `wasmWasi` run on the Node.js on `PATH` (22 or later for WebAssembly), native ones when
the target is the machine's own. jpm warns about the targets whose tests it could not run, and fails when that is all of them. Class names,
`Class#method`, patterns and `--reports` work on all of them; tags are JUnit's, so with `--tag` only the JVM's tests
run.

## Hot reload

`jpm dev` runs the app with a small agent of jpm's. When only the module's code changes, jpm
recompiles it and redefines the classes that changed in the running JVM, so the app keeps its state; a
compile error leaves it running the code it had. The JVM can only replace method bodies, so a change that adds
or removes members, or a change to anything else (resources, the manifest, env files, other modules),
restarts the app. On JetBrains Runtime (`"java": "jetbrains-21"`), jpm adds
`-XX:+AllowEnhancedClassRedefinition`, which takes structural changes too. `jpm dev --restart` always
restarts. `jpm dev` and `jpm test --watch` ignore the temporary and backup files that editors save
through (`*.tmp`, `*~`, `*.swp`, `*.swx`, `.#*`, `#*#`).

## Scripts and hooks

Scripts run with `jpm run <name>`. `.java` scripts run on the source launcher with the runtime
classpath. A script that needs libraries of its own lists them with it:
`"generate": { "run": "scripts/Generate.java", "dependencies": { "com.google.code.gson:gson": "2.11.0" } }`;
they are resolved on their own, come first on the script's classpath and never move the project's versions
(a script that is not a `.java` file gets them in `JPM_SCRIPT_CLASSPATH`). `.sh` scripts with `sh`; anything else as an `sh -c` command, so one script in sh syntax runs on every OS.
On Windows that is the `sh` on `PATH`, else the one that comes with Git for Windows (next to `git`); a machine
with neither runs the command in `cmd /c` instead (`jpm -v run <name>` says which). Scripts and extensions get
`JPM_PROJECT_DIR`, `JPM_MODULE_DIR`, `JPM_NAME`, `JPM_VERSION`, `JPM_MANIFEST`, `JPM_CLASSES_DIR`,
`JPM_CLASSPATH`, `JPM_JAR` (after a build), `JPM_JAVA_HOME`, and `JPM_EXE` and `JPM_VERSION_OF_JPM` to
call back into the jpm running them; extensions also get `JPM_CONFIG`.
Hooks are `pre`/`post` + `build`/`test`/`start`, optionally with `:<profile>` (`build --release` is
profile `release`).

## Code generators

Code generators are scripts with `"generates": "sources"` (or `"resources"`), what Maven and Gradle do with
code-generating plugins. Before compiling, jpm runs each one into a folder of its own, `JPM_GENERATED`, and
adds that folder to the module's sources (or resources); it runs again only when a file under its `"inputs"`
or its own definition changed. For example ANTLR:

```jsonc
"scripts": {
  "parser": {
    "run": "java -cp $JPM_SCRIPT_CLASSPATH org.antlr.v4.Tool -o $JPM_GENERATED/app -package app src/grammar/Calc.g4",
    "dependencies": { "org.antlr:antlr4": "4.13.2" },
    "generates": "sources",
    "inputs": ["src/grammar"]
  }
}
```
