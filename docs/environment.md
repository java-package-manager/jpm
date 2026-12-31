# Environment variables

| Variable | |
|---|---|
| `JPM_HOME` | Where jpm keeps its cache, JDKs and shims (default `$HOME/.jpm`) |
| `JPM_OFFLINE`, `--offline` | Use only what is cached |
| `JPM_REPO_<HOST>_USERNAME`, `_PASSWORD`, `_TOKEN` | Credentials for a Maven repository that needs them, see [Repositories](dependencies.md#repositories) |
| `JPM_MAVEN_SEARCH_URL` | The search service `dependencies/search` asks for Maven coordinates (default `https://search.maven.org`) |
| `JPM_OSV_URL` | The OSV server `jpm audit` asks (default `https://api.osv.dev`) |
| `JPM_SPDX_BASE` | Where `jpm license` downloads license texts (default `https://spdx.org/licenses`) |
| `JPM_VERBOSE`, `-v` | Show what jpm runs and downloads; `JPM_VERBOSE=2` or `-vv` shows trace messages too |
| `-q`, `--quiet` | Show only errors and warnings |
| `COLUMNS` | The terminal's width for progress bars and for wrapping `jpm audit`'s report (otherwise `stty size`, else 80). Progress bars for resolving, downloads, builds and tests show only on a terminal (not `TERM=dumb`), not with `--quiet`, and not in logs or CI |
| `--color=auto\|always\|never`, `JPM_COLOR`, `NO_COLOR`, `FORCE_COLOR` | Colored output. The first that is set decides: `--color`, `JPM_COLOR` (`1`/`always`, `0`/`never`, `auto`), `NO_COLOR` (never), `FORCE_COLOR` (always, unless `0`); otherwise jpm colors when stderr is a terminal (not `TERM=dumb`), and in the logs of CI services that show colors (GitHub and Gitea Actions, GitLab, Buildkite, CircleCI, Azure Pipelines, Drone, Travis, TeamCity). Errors are red, warnings orange (yellow where only 16 colors are known to work), debug messages yellow. Scripts and extensions get `JPM_COLOR` from jpm |
| `JPM_ANNOTATIONS` | `0` turns off GitHub annotations: in GitHub Actions (`GITHUB_ACTIONS=true`) jpm prints errors and warnings as workflow commands (`::error file=…,line=…::…`, paths relative to `GITHUB_WORKSPACE`), so they show on the run and on the pull request's lines |
| `JPM_NO_INSTALL` | Never install JDKs automatically |
| `JPM_NATIVE_EXTENSIONS` | `0` turns off native binaries of extensions: none is downloaded or built, they run on the JVM, and no GraalVM is installed for them. The binaries are kept in `~/.jpm/native` (`jpm cache clean native` deletes them, and the memory of builds that failed) |
| `JPM_EXTENSION_BINARIES` | `0` builds native extensions from source: jpm downloads no binary from an extension's release and does not run one downloaded before; a program an extension runs only from its release fails then ([Binaries from releases](extensions.md#binaries-from-releases)) |
| `JPM_RELEASE_BASE_GITHUB` | Where extensions' release binaries are downloaded from instead of `https://github.com/` (then `<owner>/<repo>/releases/download/<tag>/`), e.g. a mirror or `file:///…` for tests |
| `JPM_NO_UPDATE_CHECK` | `jpm version` does not look for a newer jpm |
| `JPM_JAVA` | JDK for the `java` shims in this shell, e.g. `21` |
| `JPM_JVM_ARGS` | JVM options for `jpm start` and `jpm dev` |
| `JPM_TEST_JOBS` | How many modules' tests run at the same time (`jpm test`, `jpm check`), before `testJobs` in the manifest; 1 runs one module after another |
| `JPM_TEST_JVM_ARGS` | JVM options for the JVM running the tests (`jpm test`), after `testJvmArgs` |
| `JPM_BUNDLE_CACHE` | Where bundles unpack their nested jars (default: the temp directory) |
| `JPM_MAVEN_CENTRAL`, `JPM_FOOJAY_URL` | Mirrors for Maven Central and the JDK index |
| `JPM_POM_JDK` | The Java version POM profiles with `<activation><jdk>` are matched against (default: the project's `"java"`, else the JDK jpm runs on) |
| `JPM_KEYSERVER` | Where `"trustedKeys"` are fetched from: the fingerprint is appended (default `https://keys.openpgp.org/vks/v1/by-fingerprint/`) |
| `HTTPS_PROXY`, `HTTP_PROXY`, `NO_PROXY` | Proxy for downloads (any case), unless the `https.proxyHost` / `http.proxyHost` system properties set one |
| `SSL_CERT_FILE`, `SSL_CERT_DIR` | Extra trusted certificates (PEM), e.g. a proxy's CA; without them the system bundle (`/etc/ssl/certs/ca-certificates.crt` and the like) is added to the built-in ones |
| `JPM_VERSION_OVERRIDE` | Every module's version, e.g. one CI computes for publishing |
| `JPM_GRADLE_DISTRIBUTIONS`, `JPM_GRADLE_VERSIONS` | Mirrors for Gradle distributions (`gradle:api`) and for the current Gradle version (`jpm update --check`) |
| `JPM_GIT_BASE_<HOST>` | Redirect a Git host, e.g. to a mirror or `file:///…` for tests. `<HOST>` is its shorthand (`GITHUB`, `GITLAB`, `CODEBERG`, `BITBUCKET`, `GITEA`, `SOURCEHUT`), or the server of a `git:` key with every character other than a letter or digit as `_` (`GIT_EXAMPLE_COM`) |
| `JPM_VERSION`, `JPM_NO_MODIFY_PATH`, `JPM_NO_SHIMS` | Install scripts: version, skip the PATH change (and with it the shell completions), skip the shims |
| `JPM_NO_COMPLETIONS` | Install scripts and `jvm setup`: leave out the tab completion for bash, zsh and fish |
| `JPM_REPO`, `JPM_INSTALL_BASE` | Install scripts, `jpm upgrade` and the pinned jpm (`"jpm"`): another GitHub repository, or another download location |
| `JPM_NO_PIN` | `1` runs commands with the installed jpm even where `project.jsonc` pins another (`"jpm"`) |
| `JPM_SKIP_REQUIRES` | `1` skips the built-in commands an extension [`requires`](extensions.md), such as `build`: for a program that calls the same extension command several times and ran them with the first call. The extension itself does not pass it on to a jpm it starts |
| `JPM_PINNED` | Set by jpm for the pinned jpm it runs, so that one does not look for a pin again |
| `JPM_EXTENSION_CLASSPATH`, `JPM_EXTENSION_JAVA`, `JPM_JAVA_HOME` | Set by jpm for an extension's `java:<class>` run, native or on the JVM: the extension's runtime classpath (joined with `:`, `;` on Windows), the `java` jpm starts it with on the JVM, and the home of the extension's own JDK (its `"java"`, else that `java`'s), so that a native extension can start a class on a JVM and find a JDK ([Native extensions](extensions.md#native-extensions)) |
