# 0015. Running tests

Status: accepted

## Decision

- Tests run on the JUnit Platform console launcher at the version of the resolved platform engine
  (`TestRunner`). JUnit Jupiter is added when the module has tests and declares no test framework.
- The console launcher and the platform launcher it was resolved with come first on the classpath: a test
  dependency may bring an older `junit-platform-launcher` (`kotlin-test-junit5` does), which the console
  cannot run on.
- Modules that depend on the Gradle API get the JVM options Gradle gives its own test workers, because the
  Gradle runtime (ProjectBuilder, in-process builds) reflects into the JDK.
- `--tag` and `--exclude-tag` pass JUnit tag expressions to the launcher; `JPM_TEST_JVM_ARGS` adds options
  to the test JVM after `"testJvmArgs"`.
- jpm's own tests: every test gets an empty jpm home (`dev.jpm.testing.JpmHome`), tests that need the
  network are tagged `live` and run in a separate CI job, and the end-to-end tests in `dev.jpm.e2e`
  compare transcripts in `fixtures/expected/`.
- jpm's end-to-end tests (`EndToEndTest`, `ApiTest`, `ClientTest`) run their tests concurrently
  (`@Execution(CONCURRENT)`, with parallel execution on in `junit-platform.properties`): each scenario is jpm
  processes in a folder and a home of their own, so they share nothing, and the suite takes a third of the time.
  Every other test class runs one test at a time, because the jpm home (`jpm.home`) and `Log.sink` are the
  whole JVM's; `JpmHome` leaves concurrent classes alone for the same reason.
- The tests of a workspace's modules run at the same time, in a JVM for each module (`TestRunner.run`, `Exec.relay`):
  they were most of the time of `jpm test`, on one processor. Main and test classes of all modules up to the next hook are
  compiled first, so a module whose tests do not compile fails the command before any of those run.
  - The output is kept in memory and printed one module after another, that of the module whose turn it is as it comes. A
    module that has printed 16 MB before its turn waits for it.
  - The tests get an empty input when several modules run. With one job, one module or `--trace`, whose runs write into one
    configuration, they run as before, with jpm's own input and output.
  - Tests of different modules may share something outside their JVM. `"testJobs"` in the workspace root is for that. There is
    no environment variable: such a clash is the same for everyone who has the project.
- A module whose tests take longest gets several JVMs, each with some of its test classes (`TestSplit`), as long as all
  others wait for it and another JVM saves more than the 0.5 seconds it costs to start. It is on by default, since most tests
  share nothing outside their JVM; `"splitTests": false` turns it off for a module or, in the root, for all.
  - The times of the last run decide, from the JUnit XML reports, which jpm now always has written. Without them the module
    runs in one JVM, so a first run, such as one in CI without a cache, is not split.
  - The other JVMs get their classes by name; the first one still scans for tests and leaves out only these names. A class
    that is new, renamed or nested runs there, so none is left out.
  - What each JVM prints comes one after another, with one summary at the end; the number of containers in it counts the test
    engine once for each JVM. The reports become one file for each engine.
  - Tests that already run at the same time in their JVM (JUnit's parallel execution), selected classes, `--trace` and a
    debugger, which needs its port to itself, are not split.
  - Threads in one JVM would be cheaper, but test classes may share static state, which is safe in JVMs of their own.
