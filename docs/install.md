# Installing jpm

```sh
curl -fsSL https://github.com/java-package-manager/jpm/releases/latest/download/install.sh | sh      # Linux, macOS
irm https://github.com/java-package-manager/jpm/releases/latest/download/install.ps1 | iex           # Windows
```

The scripts:

- download the native binary for your platform and check it against the release's `SHA256SUMS`;
- put `jpm` and `jvm` into `~/.jpm/bin`;
- keep that folder first on your PATH: one marked line in your shell's startup file (`~/.zshrc`,
  `~/.bashrc` and on macOS `~/.bash_profile`, or `~/.profile`) sources `~/.jpm/env`, which puts it
  first and moves it back to the front before every prompt, so a JDK that something else prepends later
  cannot shadow the shims (fish gets `conf.d/jpm.fish`; Windows gets the folder in the user PATH, but
  the system PATH comes first there). `JPM_NO_MODIFY_PATH=1` skips this;
- set up tab completion for `jpm` and `jvm` in bash, zsh and fish: the scripts go into `~/.jpm/completions`,
  which `~/.jpm/env` loads in interactive bash and zsh and fish finds through `conf.d/jpm.fish`. Each Tab asks
  jpm itself, so arguments complete from where you are, not just commands and options: script names for
  `jpm run`, entry points for `jpm start`, dependencies for `jpm remove`, `update` and `why`, modules for
  `--filter` and `--module`, profiles for `--profile`, license ids for `jpm license` and `init --license`,
  check names for `jpm check`, installed JDKs for `jvm use`, `jvm remove`, `jvm home` and `jvm exec`, and
  after `jvm exec <java>` the programs in that JDK's `bin` (zsh and fish show a description next to each). `jpm upgrade` rewrites the scripts. `JPM_NO_COMPLETIONS=1` skips this (and removes them on the
  next `jvm setup`); on Windows, add `jpm completions powershell | Out-String | Invoke-Expression` to your
  `$PROFILE`;
- create `java`, `javac`, ... shims there, so `java` runs your project's JDK (see
  [JDKs and GraalVM](jdks.md)). Outside projects nothing changes until you run `jvm use`.
  `JPM_NO_SHIMS=1` skips this.

Open a new terminal afterwards. `JPM_VERSION=0.3.0` installs that version instead of the latest.

**Upgrading:** `jpm upgrade` replaces jpm with the latest release (checksum-verified, in place) and
refreshes the shims. `jpm upgrade --check` only reports; `jpm upgrade 0.3.0` installs a given version.

**Prereleases** (canaries) are versions like `0.13.0-beta.0`, released from jpm-changeset's prerelease mode.
`jpm upgrade` and the install scripts skip them; `jpm upgrade --canary` (and `JPM_VERSION=canary` for the
install scripts) installs the newest prerelease or release, whichever is newer, and `jpm upgrade` from a
prerelease moves to the release once it is out. `jpm upgrade <version>` installs a given one.

`jpm version` says when a newer release is out, and on a prerelease also when a newer prerelease is (on
stderr, after the version, so scripts reading the version are unaffected).

## One jpm version per project

`"jpm": "0.37.0"` in the workspace root's `project.jsonc` makes everyone run the project with that jpm, as
`project.lock` makes everyone build with the same dependencies. Whichever jpm you run installs that release
once into `~/.jpm/versions/0.37.0/` (from the same place as `jpm upgrade`, checksum-verified) and runs the
command with it, in any folder of the workspace.

It can also be a range, in [any syntax a dependency takes](dependencies.md#versions): `~0.37.0`, `>=0.37.0`,
`latest`. `jpm install` then pins the version it stands for in `project.lock` (`"jpm"`), so everyone still runs
the same one until someone updates it. Ranges take jpm 0.37.0 or later, the first that reads them; an exact
version can be 0.20.0 or later. The versions are the tags of jpm's repository, read with `git`; with
`JPM_INSTALL_BASE` it is the one release that mirror names in its `VERSION` file.

`jpm update` moves it like a dependency:

- `jpm update` takes the newest version in the range, `jpm update jpm` only that and nothing else.
- `jpm update --latest` goes past the range, or from an exact version to the newest; `jpm update --latest jpm`
  only for jpm. This one also works when the project's jpm is older than 0.37.0.
- `jpm update --check` reports a newer jpm next to the newer dependencies and extensions.

`jpm version` names the jpm you installed and, when it is another, the project's: `jpm 0.38.0 (this project uses
0.37.0)`. `jpm upgrade` changes only the installed one; when the project uses an older one it says how to move it.

Some commands stay with the jpm you installed, because they are about it and not about the project:
`jpm upgrade`, `jpm version`, `jpm jvm`, `jpm --version` (which prints only the installed version) and every
command with `-g`. `JPM_NO_PIN=1` runs any command with the installed jpm instead. In GitHub Actions,
[setup-jpm](https://github.com/java-package-manager/setup-jpm) installs the project's version when it is given
no `version`.

## From source

jpm has no dependencies of its own. It builds itself with a JDK 21:

```sh
./bootstrap.sh            # compiles jpm with javac, then jpm builds itself into cli/dist/ and api/dist/
export PATH="$PWD/bin:$PATH"
bin/jpm build --native    # a native binary in cli/dist/ (jpm installs GraalVM if needed)
```

On Windows use `bin\jpm.cmd` for the jar build. See [CONTRIBUTING.md](../CONTRIBUTING.md) for working on jpm.
